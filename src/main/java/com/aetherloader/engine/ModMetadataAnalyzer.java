package com.aetherloader.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Inspects any Fabric mod JAR (or .jar.disabled) to parse fabric.mod.json and
 * classify ModSwitcher 1.2 compatibility. Kotlin mods (including mods declaring
 * "adapter": "kotlin" or depending on fabric-language-kotlin / silk-all) are
 * classified as LIVE_MIXIN so they stay in /hotmods and hot-swap live.
 */
public final class ModMetadataAnalyzer {

    private static final Set<String> HARD_BLOCKED_CORE_MODS = Set.of(
        "sodium",
        "iris",
        "lithium",
        "vulkanmod",
        "fabric-api",
        "modernfix",
        "c2me",
        "immediatelyfast"
    );

    private static final Set<String> KNOWN_LIVE_MIXIN_MODS = Set.of(
        "entityculling",
        "veinminer",
        "zoomify",
        "appleskin",
        "3dskinlayers",
        "skinlayers3d",
        "betterf3",
        "litematica",
        "minihud",
        "tweakeroo",
        "freecam",
        "gammautils",
        "fullbright",
        "shulkerboxtooltip",
        "mousetweaks",
        "jade",
        "wthit",
        "xaerominimap",
        "xaeroworldmap",
        "journeymap"
    );

    private static final Set<String> KNOWN_WORLD_RELOAD_MODS = Set.of(
        "jei",
        "roughlyenoughitems",
        "rei",
        "emi",
        "waystones",
        "modmenu"
    );

    private static final List<String> WORLD_RELOAD_SIGNATURES = List.of(
        "ClientCommandRegistrationCallback",
        "CommandRegistrationCallback",
        "ItemGroupEvents",
        "CreativeModeTab",
        "Registries;ITEM",
        "Registries;BLOCK",
        "RecipeSerializer"
    );

    private ModMetadataAnalyzer() {}

    public static ScannedModInfo analyze(Path jarPath) {
        String fileName = jarPath.getFileName().toString();
        boolean enabled = fileName.endsWith(".jar");
        long fileSize = 0L;
        try {
            fileSize = Files.size(jarPath);
        } catch (IOException ignored) {}

        String fallbackId = stripExtension(fileName).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_\\-]", "_");

        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            ZipEntry modJsonEntry = zip.getEntry("fabric.mod.json");
            if (modJsonEntry == null) {
                return new ScannedModInfo(
                    fallbackId,
                    stripExtension(fileName),
                    "unknown",
                    "Not a standard Fabric mod (missing fabric.mod.json).",
                    null,
                    Collections.emptyMap(),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    ModCompatibility.RESTART_REQUIRED,
                    "Missing fabric.mod.json descriptor",
                    jarPath,
                    enabled,
                    fileSize,
                    false
                );
            }

            JsonObject root;
            try (InputStream in = zip.getInputStream(modJsonEntry);
                 InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                JsonElement parsed = JsonParser.parseReader(reader);
                root = (parsed != null && parsed.isJsonObject()) ? parsed.getAsJsonObject() : new JsonObject();
            }

            String id = getString(root, "id", fallbackId);
            String idLower = id.toLowerCase(Locale.ROOT);
            String name = getString(root, "name", id);
            String version = getString(root, "version", "0.0.0");
            String description = getString(root, "description", "No description provided.");
            String iconPath = extractIcon(root);
            Map<String, String> depends = extractDepends(root);
            List<ScannedModInfo.EntrypointSpec> clientEntrypoints = extractEntrypoints(root, "client");
            List<ScannedModInfo.EntrypointSpec> mainEntrypoints = extractEntrypoints(root, "main");
            List<String> mixins = extractMixins(root);
            boolean requiresKotlin = detectKotlinAdapterRequirement(clientEntrypoints, mainEntrypoints, depends);

            ModCompatibility compatibility;
            String reason;

            if (HARD_BLOCKED_CORE_MODS.contains(idLower)) {
                compatibility = ModCompatibility.RESTART_REQUIRED;
                reason = "Core pre-launch / OpenGL / ASM engine mod (" + id + ") requires game launch";
            } else if (KNOWN_WORLD_RELOAD_MODS.contains(idLower)) {
                compatibility = ModCompatibility.WORLD_RELOAD;
                reason = "Registers inventory/recipe/world menus (" + id + "); Save & Apply Now supported";
            } else if (KNOWN_LIVE_MIXIN_MODS.contains(idLower) || requiresKotlin) {
                compatibility = ModCompatibility.LIVE_MIXIN;
                reason = requiresKotlin
                    ? "Live Kotlin + Mixin hot-swap (auto-loads fabric-language-kotlin)"
                    : "Verified live Mixin hot-swap (" + mixins.size() + " mixin config(s))";
            } else {
                String worldReloadHit = scanForWorldReloadHooks(zip);
                if (worldReloadHit != null) {
                    compatibility = ModCompatibility.WORLD_RELOAD;
                    reason = "Registers " + worldReloadHit + "; Save & Apply Now reloads world cleanly";
                } else if (!mixins.isEmpty()) {
                    compatibility = ModCompatibility.LIVE_MIXIN;
                    reason = "Runtime Mixin weaving (" + mixins.size() + " config(s): " + String.join(", ", mixins) + ")";
                } else {
                    compatibility = ModCompatibility.LIVE_COMPATIBLE;
                    reason = "Pure-Java Fabric mod; instant live injection & toggle supported";
                }
            }

            return new ScannedModInfo(
                id,
                name,
                version,
                description,
                iconPath,
                depends,
                clientEntrypoints,
                mainEntrypoints,
                mixins,
                compatibility,
                reason,
                jarPath,
                enabled,
                fileSize,
                requiresKotlin
            );
        } catch (Exception e) {
            return new ScannedModInfo(
                fallbackId,
                stripExtension(fileName),
                "error",
                "Failed to parse JAR metadata: " + e.getMessage(),
                null,
                Collections.emptyMap(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                ModCompatibility.RESTART_REQUIRED,
                "Archive read error: " + e.getClass().getSimpleName(),
                jarPath,
                enabled,
                fileSize,
                false
            );
        }
    }

    private static boolean detectKotlinAdapterRequirement(
        List<ScannedModInfo.EntrypointSpec> clientEntrypoints,
        List<ScannedModInfo.EntrypointSpec> mainEntrypoints,
        Map<String, String> depends
    ) {
        if (depends.containsKey("fabric-language-kotlin") || depends.containsKey("silk-all")) {
            return true;
        }
        for (ScannedModInfo.EntrypointSpec ep : clientEntrypoints) {
            if (ep.isKotlin()) {
                return true;
            }
        }
        for (ScannedModInfo.EntrypointSpec ep : mainEntrypoints) {
            if (ep.isKotlin()) {
                return true;
            }
        }
        return false;
    }

    private static String scanForWorldReloadHooks(ZipFile zip) {
        Enumeration<? extends ZipEntry> entries = zip.entries();
        int scannedClasses = 0;
        while (entries.hasMoreElements() && scannedClasses < 250) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory() || !entry.getName().endsWith(".class")) {
                continue;
            }
            scannedClasses++;
            try (InputStream in = zip.getInputStream(entry)) {
                byte[] bytes = in.readNBytes(65536);
                String raw = new String(bytes, StandardCharsets.ISO_8859_1);
                for (String sig : WORLD_RELOAD_SIGNATURES) {
                    if (raw.contains(sig)) {
                        return sig;
                    }
                }
            } catch (IOException ignored) {}
        }
        return null;
    }

    private static String extractIcon(JsonObject root) {
        JsonElement icon = Optional.ofNullable(root.get("icon")).orElse(null);
        if (icon == null || icon.isJsonNull()) {
            return null;
        }
        if (icon.isJsonPrimitive()) {
            return icon.getAsString();
        }
        if (icon.isJsonObject()) {
            JsonObject obj = icon.getAsJsonObject();
            String best = null;
            for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
                if (e.getValue().isJsonPrimitive()) {
                    best = e.getValue().getAsString();
                }
            }
            return best;
        }
        return null;
    }

    private static Map<String, String> extractDepends(JsonObject root) {
        JsonElement depsEl = Optional.ofNullable(root.get("depends")).orElse(null);
        if (depsEl == null || !depsEl.isJsonObject()) {
            return Collections.emptyMap();
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : depsEl.getAsJsonObject().entrySet()) {
            if (entry.getValue().isJsonPrimitive()) {
                map.put(entry.getKey(), entry.getValue().getAsString());
            } else {
                map.put(entry.getKey(), entry.getValue().toString());
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static List<ScannedModInfo.EntrypointSpec> extractEntrypoints(JsonObject root, String key) {
        JsonElement epRoot = Optional.ofNullable(root.get("entrypoints")).orElse(null);
        if (epRoot == null || !epRoot.isJsonObject()) {
            return Collections.emptyList();
        }
        JsonElement arrEl = Optional.ofNullable(epRoot.getAsJsonObject().get(key)).orElse(null);
        if (arrEl == null || !arrEl.isJsonArray()) {
            return Collections.emptyList();
        }
        List<ScannedModInfo.EntrypointSpec> list = new ArrayList<>();
        JsonArray arr = arrEl.getAsJsonArray();
        for (JsonElement el : arr) {
            if (el.isJsonPrimitive()) {
                list.add(new ScannedModInfo.EntrypointSpec("default", el.getAsString()));
            } else if (el.isJsonObject()) {
                JsonObject obj = el.getAsJsonObject();
                String adapter = getString(obj, "adapter", "default");
                String val = getString(obj, "value", "");
                if (!val.isBlank()) {
                    list.add(new ScannedModInfo.EntrypointSpec(adapter, val));
                }
            }
        }
        return Collections.unmodifiableList(list);
    }

    private static List<String> extractMixins(JsonObject root) {
        JsonElement mixinsEl = Optional.ofNullable(root.get("mixins")).orElse(null);
        if (mixinsEl == null || !mixinsEl.isJsonArray()) {
            return Collections.emptyList();
        }
        List<String> list = new ArrayList<>();
        for (JsonElement el : mixinsEl.getAsJsonArray()) {
            if (el.isJsonPrimitive()) {
                list.add(el.getAsString());
            } else if (el.isJsonObject()) {
                String cfg = getString(el.getAsJsonObject(), "config", "");
                if (!cfg.isBlank()) {
                    list.add(cfg);
                }
            }
        }
        return Collections.unmodifiableList(list);
    }

    private static String getString(JsonObject obj, String key, String fallback) {
        if (obj == null) {
            return fallback;
        }
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonPrimitive()) {
            return el.getAsString();
        }
        return fallback;
    }

    private static String stripExtension(String fileName) {
        if (fileName.endsWith(".jar.disabled")) {
            return fileName.substring(0, fileName.length() - ".jar.disabled".length());
        }
        if (fileName.endsWith(".jar")) {
            return fileName.substring(0, fileName.length() - ".jar".length());
        }
        return fileName;
    }
}
