package com.aetherloader.modrinth;

import com.aetherloader.engine.ModCompatibility;
import com.aetherloader.engine.ModMetadataAnalyzer;
import com.aetherloader.engine.RuntimeModEngine;
import com.aetherloader.engine.ScannedModInfo;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Asynchronous Modrinth v2 REST API client targeting Minecraft 1.21.11 Fabric.
 * Supports searching, category filtering, automatic dependency resolution & live
 * dependency-ordered auto-injection (e.g. fabric-language-kotlin, yet_another_config_lib_v3,
 * cloth-config) before injecting the target mod.
 */
public final class ModrinthClient {

    private static final String API_BASE = "https://api.modrinth.com/v2";
    private static final String TARGET_MC_VERSION = "1.21.11";
    private static final String USER_AGENT = "ModSwitcher/1.2.0 (minecraft-fabric-1.21.11)";

    private static final Map<String, String> KNOWN_MODRINTH_TO_FABRIC_ID = Map.of(
        "P7dR8mSH", "fabric-api",
        "Ha28R6CL", "fabric-language-kotlin",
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
                JsonObject root = JsonParser.parseString(body).getAsJsonObject();
                JsonArray hits = root.getAsJsonArray("hits");
                List<ModrinthProject> results = new ArrayList<>();
                if (hits != null) {
                    for (JsonElement el : hits) {
                        JsonObject o = el.getAsJsonObject();
                        List<String> cats = new ArrayList<>();
                        if (o.has("categories") && o.get("categories").isJsonArray()) {
                            for (JsonElement c : o.getAsJsonArray("categories")) {
                                cats.add(c.getAsString());
                            }
                        }
                        results.add(new ModrinthProject(
                            str(o, "project_id", ""),
                            str(o, "slug", ""),
                            str(o, "title", "Unnamed Mod"),
                            str(o, "author", "Unknown"),
                            str(o, "description", ""),
                            str(o, "icon_url", ""),
                            o.has("downloads") ? o.get("downloads").getAsLong() : 0L,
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

    /**
     * Resolves required dependencies in dependency order, downloads & live-injects them first,
     * then downloads and live-injects the requested mod.
     */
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
        if (!visitedProjects.add(projectId)) {
            return new RuntimeModEngine.InjectionResult(true, "Already processed " + displayName, false, false);
        }

        progress.accept("Resolving 1.21.11 Fabric build for " + displayName + "...");
        JsonObject versionObj = fetchLatest12111Version(projectId);
        if (versionObj == null) {
            return new RuntimeModEngine.InjectionResult(
                false,
                "No Minecraft " + TARGET_MC_VERSION + " Fabric version found for " + displayName,
                false,
                false
            );
        }

        // 1. Resolve & live-inject required dependencies FIRST (depth-first dependency order)
        if (versionObj.has("dependencies") && versionObj.get("dependencies").isJsonArray()) {
            for (JsonElement depEl : versionObj.getAsJsonArray("dependencies")) {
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

        // 2. Pick primary .jar file
        JsonObject primaryFile = selectPrimaryJar(versionObj);
        if (primaryFile == null) {
            return new RuntimeModEngine.InjectionResult(false, "No downloadable JAR file found for " + displayName, false, false);
        }

        String fileUrl = str(primaryFile, "url", "");
        String fileName = str(primaryFile, "filename", displayName.replaceAll("[^a-zA-Z0-9._-]", "_") + ".jar");
        if (!fileName.endsWith(".jar")) {
            fileName += ".jar";
        }

        progress.accept("Downloading " + fileName + "...");
        Path tempFile = Files.createTempFile("modswitcher-", ".jar");
        try {
            downloadFile(fileUrl, tempFile);
            ScannedModInfo scanned = ModMetadataAnalyzer.analyze(tempFile);

            if (FabricLoader.getInstance().isModLoaded(scanned.id()) || engine.isHotModLoaded(scanned.id())) {
                Files.deleteIfExists(tempFile);
                return new RuntimeModEngine.InjectionResult(true, scanned.name() + " is already active.", false, false);
            }

            boolean isCore = scanned.compatibility() == ModCompatibility.RESTART_REQUIRED;
            Path destDir = isCore ? engine.getStandardModsDir() : engine.getHotModsDir();
            Path destPath = destDir.resolve(fileName);
            Files.move(tempFile, destPath, StandardCopyOption.REPLACE_EXISTING);

            ScannedModInfo installedInfo = ModMetadataAnalyzer.analyze(destPath);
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
        if (mappedId != null && (FabricLoader.getInstance().isModLoaded(mappedId) || engine.isHotModLoaded(mappedId))) {
            return true;
        }
        try {
            String projJson = getJson(API_BASE + "/project/" + encode(depProjectId));
            JsonObject proj = JsonParser.parseString(projJson).getAsJsonObject();
            String slug = str(proj, "slug", "").toLowerCase();
            if (!slug.isEmpty()) {
                String alt = slug.replace('-', '_');
                if (FabricLoader.getInstance().isModLoaded(slug)
                    || FabricLoader.getInstance().isModLoaded(alt)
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
            JsonObject proj = JsonParser.parseString(projJson).getAsJsonObject();
            return str(proj, "title", projectId);
        } catch (Exception ignored) {
            return projectId;
        }
    }

    private JsonObject fetchLatest12111Version(String projectId) throws IOException, InterruptedException {
        String url = API_BASE + "/project/" + encode(projectId)
            + "/version?loaders=" + encode("[\"fabric\"]")
            + "&game_versions=" + encode("[\"" + TARGET_MC_VERSION + "\"]");
        String body = getJson(url);
        JsonArray arr = JsonParser.parseString(body).getAsJsonArray();
        if (arr == null || arr.isEmpty()) {
            return null;
        }
        return arr.get(0).getAsJsonObject();
    }

    private JsonObject selectPrimaryJar(JsonObject versionObj) {
        if (!versionObj.has("files") || !versionObj.get("files").isJsonArray()) {
            return null;
        }
        JsonArray files = versionObj.getAsJsonArray("files");
        JsonObject fallback = null;
        for (JsonElement el : files) {
            JsonObject f = el.getAsJsonObject();
            String fn = str(f, "filename", "");
            if (fn.endsWith(".jar")) {
                if (f.has("primary") && f.get("primary").getAsBoolean()) {
                    return f;
                }
                if (fallback == null) {
                    fallback = f;
                }
            }
        }
        return fallback;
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
        if (obj.has(key) && obj.get(key).isJsonPrimitive()) {
            return obj.get(key).getAsString();
        }
        return fallback;
    }

    public void shutdown() {
        ioExecutor.shutdownNow();
    }
}
