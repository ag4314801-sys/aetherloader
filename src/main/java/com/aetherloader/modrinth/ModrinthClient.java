package com.aetherloader.modrinth;

import com.aetherloader.agent.ZeroFlagAgentAttacher;
import com.aetherloader.engine.ModCompatibility;
import com.aetherloader.engine.ModMetadataAnalyzer;
import com.aetherloader.engine.RuntimeModEngine;
import com.aetherloader.engine.ScannedModInfo;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.MinecraftClient;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Asynchronous Modrinth v2 REST API client targeting Minecraft 1.21.11 Fabric.
 * Automatically downloads and injects fabric-language-kotlin and silk-all into
 * KnotClassLoader so Kotlin mods (such as VeinMiner) hot-swap live in /hotmods.
 */
public final class ModrinthClient {

    private static final String API_BASE = "https://api.modrinth.com/v2";
    private static final String TARGET_MC_VERSION = "1.21.11";
    private static final String USER_AGENT = "ModSwitcher/1.2.0 (minecraft-fabric-1.21.11)";
    private static final String FLK_PROJECT_ID = "Ha28R6CL";
    private static final String SILK_SLUG = "silk";

    private static final Map<String, String> KNOWN_MODRINTH_TO_FABRIC_ID = Map.of(
        "P7dR8mSH", "fabric-api",
        FLK_PROJECT_ID, "fabric-language-kotlin",
        "1eAoo2KR", "yet_another_config_lib_v3",
        "9s6osm5g", "cloth-config",
        "lhGA9TYQ", "architectury",
        "GcWjdA9I", "malilib",
        "ccKDOlHs", "owo"
    );

    public enum CategoryFilter {
        ALL("All", null),
        CLIENT("Client", "client_side:required"),
        UTILITY("Utility", "categories:utility"),
        OPTIMIZATION("Optimization", "categories:optimization"),
        LIBRARY("Library", "categories:library");

        private final String label;
        private final String facet;

        CategoryFilter(String label, String facet) {
            this.label = label;
            this.facet = facet;
        }

        public String label() {
            return label;
        }

        public String facet() {
            return facet;
        }
    }

    private final HttpClient httpClient;
    private final ExecutorService ioExecutor;

    public ModrinthClient() {
        this.ioExecutor = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r, "ModSwitcher-Modrinth");
            t.setDaemon(true);
            return t;
        });
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .executor(ioExecutor)
            .build();
    }

    public Path downloadAndInjectFabricLanguageKotlin(RuntimeModEngine engine) {
        return downloadAndInjectLibraryByProjectId(FLK_PROJECT_ID, "Fabric Language Kotlin",
            "fabric-language-kotlin-1.21.11.jar", engine);
    }

    public Path downloadAndInjectSilk(RuntimeModEngine engine) {
        return downloadAndInjectLibraryByProjectId(SILK_SLUG, "Silk",
            "silk-all-1.21.11.jar", engine);
    }

    private Path downloadAndInjectLibraryByProjectId(
        String projectIdOrSlug,
        String displayName,
        String fallbackFileName,
        RuntimeModEngine engine
    ) {
        try {
            JsonObject versionObj = fetchLatest12111Version(projectIdOrSlug).orElse(null);
            if (versionObj == null) {
                engine.log(RuntimeModEngine.LogLevel.WARN,
                    "No 1.21.11 Fabric build found for " + displayName + " on Modrinth.");
                return null;
            }
            JsonObject primaryFile = selectPrimaryJar(versionObj).orElse(null);
            if (primaryFile == null) {
                return null;
            }
            String fileUrl = str(primaryFile, "url", "");
            String fileName = str(primaryFile, "filename", fallbackFileName);
            if (fileUrl.isBlank()) {
                return null;
            }
            Path destPath = engine.getHotModsDir().resolve(fileName);
            if (!Files.isRegularFile(destPath)) {
                Path tempFile = Files.createTempFile("modswitcher-lib-", ".jar");
                try {
                    downloadFile(fileUrl, tempFile);
                    Files.move(tempFile, destPath, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tempFile);
                }
            }
            engine.getMixinInjector().addJarToFabricClasspath(destPath);
            engine.log(RuntimeModEngine.LogLevel.SUCCESS,
                "Downloaded & injected " + displayName + " into KnotClassLoader live.");
            return destPath;
        } catch (Exception e) {
            engine.log(RuntimeModEngine.LogLevel.WARN,
                "Could not auto-download " + displayName + ": " + e.getMessage());
            return null;
        }
    }

    public CompletableFuture<List<ModrinthProject>> searchProjects(String query, CategoryFilter filter, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                List<String> facetGroups = new ArrayList<>();
                facetGroups.add("[\"versions:" + TARGET_MC_VERSION + "\"]");
                facetGroups.add("[\"categories:fabric\"]");
                facetGroups.add("[\"project_type:mod\"]");

                if (filter == CategoryFilter.CLIENT) {
                    facetGroups.add("[\"client_side:required\",\"client_side:optional\"]");
                } else if (filter != null && filter.facet() != null) {
                    facetGroups.add("[\"" + filter.facet() + "\"]");
                }

                String facetsJson = "[" + String.join(",", facetGroups) + "]";
                String url = API_BASE + "/search?query=" + encode(query == null ? "" : query.trim())
                    + "&facets=" + encode(facetsJson)
                    + "&limit=" + Math.max(1, Math.min(limit, 40))
                    + "&index=relevance";

                String body = getJson(url);
                JsonObject root = parseJsonObject(body)
                    .orElseThrow(() -> new IllegalStateException("Missing dependency or metadata"));
                JsonArray hits = Optional.ofNullable(root.get("hits"))
                    .filter(JsonElement::isJsonArray)
                    .map(JsonElement::getAsJsonArray)
                    .orElse(null);

                List<ModrinthProject> results = new ArrayList<>();
                if (hits != null) {
                    for (JsonElement el : hits) {
                        if (el == null || !el.isJsonObject()) {
                            continue;
                        }
                        JsonObject o = el.getAsJsonObject();
                        List<String> cats = new ArrayList<>();
                        JsonElement catsEl = o.get("categories");
                        if (catsEl != null && catsEl.isJsonArray()) {
                            for (JsonElement c : catsEl.getAsJsonArray()) {
                                if (c != null && c.isJsonPrimitive()) {
                                    cats.add(c.getAsString());
                                }
                            }
                        }
                        long downloads = Optional.ofNullable(o.get("downloads"))
                            .filter(JsonElement::isJsonPrimitive)
                            .map(JsonElement::getAsLong)
                            .orElse(0L);
                        results.add(new ModrinthProject(
                            str(o, "project_id", ""),
                            str(o, "slug", ""),
                            str(o, "title", "Unnamed Mod"),
                            str(o, "author", "Unknown"),
                            str(o, "description", ""),
                            str(o, "icon_url", ""),
                            downloads,
                            cats,
                            str(o, "client_side", "unknown")
                        ));
                    }
                }
                return results;
            } catch (Exception e) {
                throw new RuntimeException("Modrinth search failed: " + e.getMessage(), e);
            }
        }, ioExecutor);
    }

    public CompletableFuture<RuntimeModEngine.InjectionResult> installAndApply(
        ModrinthProject project,
        RuntimeModEngine engine,
        boolean autoInject,
        Consumer<String> progressCallback
    ) {
        return CompletableFuture.supplyAsync(() -> {
            Set<String> visitedProjects = new HashSet<>();
            List<String> injectedDependencies = new ArrayList<>();
            try {
                RuntimeModEngine.InjectionResult res = installRecursive(
                    project.projectId(),
                    project.title(),
                    false,
                    engine,
                    autoInject,
                    visitedProjects,
                    injectedDependencies,
                    progressCallback
                );
                if (res.success() && !injectedDependencies.isEmpty() && !res.restartRequired() && !res.worldReloadRecommended()) {
                    String combined = project.title() + " + " + String.join(" + ", injectedDependencies) + " active!";
                    engine.log(RuntimeModEngine.LogLevel.SUCCESS, combined);
                    return new RuntimeModEngine.InjectionResult(true, combined, false, false, res.retransformedClasses());
                }
                return res;
            } catch (Exception e) {
                engine.log(RuntimeModEngine.LogLevel.ERROR, "Install failed for " + project.title() + ": " + e.getMessage());
                return new RuntimeModEngine.InjectionResult(false, "Install failed: " + e.getMessage(), false, false);
            }
        }, ioExecutor);
    }

    private RuntimeModEngine.InjectionResult installRecursive(
        String projectId,
        String displayName,
        boolean isDependency,
        RuntimeModEngine engine,
        boolean autoInject,
        Set<String> visitedProjects,
        List<String> injectedDependencies,
        Consumer<String> progress
    ) throws Exception {
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalStateException("Missing dependency or metadata");
        }
        if (!visitedProjects.add(projectId)) {
            return new RuntimeModEngine.InjectionResult(true, "Already processed " + displayName, false, false);
        }

        progress.accept("Resolving 1.21.11 Fabric build for " + displayName + "...");
        JsonObject versionObj = fetchLatest12111Version(projectId).orElse(null);
        if (versionObj == null) {
            return new RuntimeModEngine.InjectionResult(
                false,
                "No Minecraft " + TARGET_MC_VERSION + " Fabric version found for " + displayName,
                false,
                false
            );
        }

        JsonElement depsEl = versionObj.get("dependencies");
        if (depsEl != null && depsEl.isJsonArray()) {
            for (JsonElement depEl : depsEl.getAsJsonArray()) {
                if (depEl == null || !depEl.isJsonObject()) {
                    continue;
                }
                JsonObject dep = depEl.getAsJsonObject();
                String depType = str(dep, "dependency_type", "");
                if (!"required".equalsIgnoreCase(depType)) {
                    continue;
                }
                String depProjectId = str(dep, "project_id", "");
                if (depProjectId.isEmpty() || visitedProjects.contains(depProjectId)) {
                    continue;
                }
                if (isProjectAlreadyInstalled(depProjectId, engine)) {
                    continue;
                }
                String depTitle = fetchProjectTitle(depProjectId);
                engine.log(RuntimeModEngine.LogLevel.INFO,
                    "Auto-resolving required dependency " + depTitle + " for " + displayName + "...");
                progress.accept("Installing dependency " + depTitle + "...");
                RuntimeModEngine.InjectionResult depRes = installRecursive(
                    depProjectId, depTitle, true, engine, true, visitedProjects, injectedDependencies, progress
                );
                if (depRes.success() && !depRes.restartRequired()) {
                    injectedDependencies.add(depTitle);
                }
            }
        }

        JsonObject primaryFile = selectPrimaryJar(versionObj)
            .orElseThrow(() -> new IllegalStateException("Missing dependency or metadata"));

        String fileUrl = str(primaryFile, "url", "");
        if (fileUrl.isBlank()) {
            throw new IllegalStateException("Missing dependency or metadata");
        }
        String fileName = str(primaryFile, "filename", displayName.replaceAll("[^a-zA-Z0-9._-]", "_") + ".jar");
        if (!fileName.endsWith(".jar")) {
            fileName += ".jar";
        }

        progress.accept("Downloading " + fileName + "...");
        Path tempFile = Files.createTempFile("modswitcher-", ".jar");
        try {
            downloadFile(fileUrl, tempFile);
            ScannedModInfo scanned = ModMetadataAnalyzer.analyze(tempFile);

            if (engine.findModContainer(scanned.id()) != null || engine.isHotModLoaded(scanned.id())) {
                Files.deleteIfExists(tempFile);
                return new RuntimeModEngine.InjectionResult(true, scanned.name() + " is already active.", false, false);
            }

            boolean isFlk = "fabric-language-kotlin".equalsIgnoreCase(scanned.id()) || FLK_PROJECT_ID.equals(projectId);
            if (isFlk) {
                Path destPath = engine.getHotModsDir().resolve(fileName);
                Files.move(tempFile, destPath, StandardCopyOption.REPLACE_EXISTING);
                engine.getMixinInjector().addJarToFabricClasspath(destPath);
                engine.log(RuntimeModEngine.LogLevel.SUCCESS,
                    "Injected Fabric Language Kotlin into KnotClassLoader live.");
                return new RuntimeModEngine.InjectionResult(true, "Fabric Language Kotlin injected live!", false, false);
            }

            if (scanned.requiresKotlinAdapter()) {
                if (!isProjectAlreadyInstalled(FLK_PROJECT_ID, engine) && !visitedProjects.contains(FLK_PROJECT_ID)) {
                    progress.accept("Injecting Fabric Language Kotlin...");
                    Path flkPath = downloadAndInjectFabricLanguageKotlin(engine);
                    if (flkPath != null) {
                        injectedDependencies.add("Fabric Language Kotlin");
                    }
                } else {
                    engine.ensureKotlinRuntimeLoaded(false);
                }
            }

            if (scanned.dependsOnSilk()) {
                if (engine.findModContainer("silk-all") == null && engine.findModContainer("silk-core") == null) {
                    progress.accept("Injecting Silk dependency...");
                    Path silkPath = downloadAndInjectSilk(engine);
                    if (silkPath != null) {
                        injectedDependencies.add("Silk");
                    }
                }
            }

            boolean isCore = scanned.compatibility() == ModCompatibility.RESTART_REQUIRED;
            boolean standardModeMixin = scanned.hasMixins() && ZeroFlagAgentAttacher.isStandardFallbackMode();
            Path destDir = (isCore || standardModeMixin) ? engine.getStandardModsDir() : engine.getHotModsDir();
            Path destPath = destDir.resolve(fileName);
            Files.move(tempFile, destPath, StandardCopyOption.REPLACE_EXISTING);

            ScannedModInfo installedInfo = ModMetadataAnalyzer.analyze(destPath);
            if (standardModeMixin) {
                String msg = "Standard Mode: saved " + installedInfo.name() + " to /mods. Click Clean Exit to apply.";
                engine.log(RuntimeModEngine.LogLevel.WARN, msg);
                return new RuntimeModEngine.InjectionResult(true, msg, false, true);
            }
            if (isCore) {
                engine.log(RuntimeModEngine.LogLevel.WARN,
                    "Installed " + installedInfo.name() + " into /mods (Core engine mod — restart required).");
                return new RuntimeModEngine.InjectionResult(
                    true,
                    "Downloaded " + installedInfo.name() + " to /mods (restart required).",
                    false,
                    true
                );
            }

            engine.log(RuntimeModEngine.LogLevel.SUCCESS, "Downloaded " + installedInfo.name() + " into /hotmods.");
            if (autoInject) {
                progress.accept("Live-injecting " + installedInfo.name() + "...");
                CompletableFuture<RuntimeModEngine.InjectionResult> injectFuture = new CompletableFuture<>();
                MinecraftClient client = MinecraftClient.getInstance();
                if (client != null) {
                    client.execute(() -> {
                        RuntimeModEngine.InjectionResult r = isDependency
                            ? engine.loadHotModImmediate(installedInfo)
                            : engine.loadHotMod(installedInfo);
                        injectFuture.complete(r);
                    });
                    return injectFuture.join();
                }
                return isDependency ? engine.loadHotModImmediate(installedInfo) : engine.loadHotMod(installedInfo);
            }
            return new RuntimeModEngine.InjectionResult(true, "Downloaded " + installedInfo.name() + " to /hotmods.", false, false);
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    private boolean isProjectAlreadyInstalled(String depProjectId, RuntimeModEngine engine) {
        String mappedId = KNOWN_MODRINTH_TO_FABRIC_ID.get(depProjectId);
        if (mappedId != null && (engine.findModContainer(mappedId) != null || engine.isHotModLoaded(mappedId))) {
            return true;
        }
        try {
            String projJson = getJson(API_BASE + "/project/" + encode(depProjectId));
            JsonObject proj = parseJsonObject(projJson).orElse(null);
            if (proj == null) {
                return false;
            }
            String slug = str(proj, "slug", "").toLowerCase();
            if (!slug.isEmpty()) {
                String alt = slug.replace('-', '_');
                if (engine.findModContainer(slug) != null
                    || engine.findModContainer(alt) != null
                    || engine.isHotModLoaded(slug)
                    || engine.isHotModLoaded(alt)) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private String fetchProjectTitle(String projectId) {
        try {
            String projJson = getJson(API_BASE + "/project/" + encode(projectId));
            return parseJsonObject(projJson)
                .map(obj -> str(obj, "title", projectId))
                .orElse(projectId);
        } catch (Exception ignored) {
            return projectId;
        }
    }

    private Optional<JsonObject> fetchLatest12111Version(String projectId) throws IOException, InterruptedException {
        String url = API_BASE + "/project/" + encode(projectId)
            + "/version?loaders=" + encode("[\"fabric\"]")
            + "&game_versions=" + encode("[\"" + TARGET_MC_VERSION + "\"]");
        String body = getJson(url);
        JsonElement parsed = JsonParser.parseString(body);
        if (parsed == null || !parsed.isJsonArray()) {
            return Optional.empty();
        }
        JsonArray arr = parsed.getAsJsonArray();
        if (arr.isEmpty() || !arr.get(0).isJsonObject()) {
            return Optional.empty();
        }
        return Optional.of(arr.get(0).getAsJsonObject());
    }

    private Optional<JsonObject> selectPrimaryJar(JsonObject versionObj) {
        JsonElement filesEl = versionObj.get("files");
        if (filesEl == null || !filesEl.isJsonArray()) {
            return Optional.empty();
        }
        JsonObject fallback = null;
        for (JsonElement el : filesEl.getAsJsonArray()) {
            if (el == null || !el.isJsonObject()) {
                continue;
            }
            JsonObject f = el.getAsJsonObject();
            String fn = str(f, "filename", "");
            if (fn.endsWith(".jar")) {
                JsonElement primEl = f.get("primary");
                if (primEl != null && primEl.isJsonPrimitive() && primEl.getAsBoolean()) {
                    return Optional.of(f);
                }
                if (fallback == null) {
                    fallback = f;
                }
            }
        }
        return Optional.ofNullable(fallback);
    }

    private static Optional<JsonObject> parseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonElement el = JsonParser.parseString(raw);
            return (el != null && el.isJsonObject()) ? Optional.of(el.getAsJsonObject()) : Optional.empty();
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private String getJson(String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .timeout(Duration.ofSeconds(15))
            .GET()
            .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("HTTP " + resp.statusCode() + " from Modrinth API");
        }
        return resp.body();
    }

    private void downloadFile(String url, Path dest) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("User-Agent", USER_AGENT)
            .timeout(Duration.ofSeconds(45))
            .GET()
            .build();
        HttpResponse<Path> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofFile(dest));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("HTTP " + resp.statusCode() + " downloading mod JAR");
        }
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String str(JsonObject obj, String key, String fallback) {
        if (obj == null) {
            return fallback;
        }
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonPrimitive()) {
            return el.getAsString();
        }
        return fallback;
    }

    public void shutdown() {
        ioExecutor.shutdownNow();
    }
}
