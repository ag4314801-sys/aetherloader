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
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Inspects any Fabric mod JAR (or .jar.disabled) to parse fabric.mod.json and
 * classify runtime injection compatibility without loading the mod's classes.
 */
public final class ModMetadataAnalyzer {

    private static final Set<String> KNOWN_CORE_MODS = Set.of(
        "sodium", "iris", "lithium", "indium", "vulkanmod", "nvidium",
        "c2me", "ferritecore", "immediatelyfast", "entityculling",
        "fabric-api", "fabricloader", "quilt_loader", "optifabric",
        "replaymod", "distanthorizons", "physicsmod"
    );

    private static final List<String> WORLD_RELOAD_SIGNATURES = List.of(
        "ClientCommandRegistrationCallback",
        "CommandRegistrationCallback",
        "ClientPlayConnectionEvents",
        "ClientWorldEvents",
        "KeyBindingHelper",
        "EntityRendererRegistry",
        "BlockRenderLayerMap"
    );

    private ModMetadataAnalyzer() {}

    public static ScannedModInfo analyze(Path jarPath) {
        String fileName = jarPath.getFileName().toString();
        boolean enabled = fileName.endsWith(".jar");
        long fileSize = 0L;
        try {
            fileSize = Files.size(jarPath);
        } catch (IOException ignored) {}

        String fallbackId = stripExtension(fileName).toLowerCase().replaceAll("[^a-z0-9_\\-]", "_");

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
                    fileSize
                );
            }

            JsonObject root;
            try (InputStream in = zip.getInputStream(modJsonEntry);
                 InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                root = JsonParser.parseReader(reader).getAsJsonObject();
            }

            String id = getString(root, "id", fallbackId);
            String name = getString(root, "name", id);
            String version = getString(root, "version", "0.0.0");
            String description = getString(root, "description", "No description provided.");
            String iconPath = extractIcon(root);
            Map<String, String> depends = extractDepends(root);
            List<String> clientEntrypoints = extractEntrypoints(root, "client");
            List<String> mainEntrypoints = extractEntrypoints(root, "main");
            List<String> mixins = extractMixins(root);
            boolean hasAccessWidener = root.has("accessWidener") && !root.get("accessWidener").isJsonNull();

            ModCompatibility compatibility;
            String reason;

            if (KNOWN_CORE_MODS.contains(id.toLowerCase())) {
                compatibility = ModCompatibility.RESTART_REQUIRED;
                reason = "Core engine / rendering mod (" + id + ") requires game launch";
            } else if (!mixins.isEmpty()) {
                compatibility = ModCompatibility.RESTART_REQUIRED;
                reason = "Declares " + mixins.size() + " Mixin config(s): " + String.join(", ", mixins);
            } else if (hasAccessWidener) {
                compatibility = ModCompatibility.RESTART_REQUIRED;
                reason = "Uses a Fabric Access Widener that transforms classes at launch";
            } else if (clientEntrypoints.isEmpty() && mainEntrypoints.isEmpty()) {
                compatibility = ModCompatibility.RESTART_REQUIRED;
                reason = "Library or resource-only mod with no runtime entrypoints";
            } else {
                String worldReloadHit = scanForWorldReloadHooks(zip);
                if (worldReloadHit != null) {
                    compatibility = ModCompatibility.WORLD_RELOAD_REQUIRED;
                    reason = "Uses " + worldReloadHit + "; rejoin world to fully register";
                } else {
                    compatibility = ModCompatibility.LIVE_COMPATIBLE;
                    reason = "Pure-Java entrypoints with zero Mixins; instant hot-injection supported";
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
                fileSize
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
                fileSize
            );
        }
    }

    /**
     * Scans raw class bytecode UTF-8 constant pool strings for known command/world/keybind hooks
     * without loading any classes into the JVM.
     */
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
        if (!root.has("icon") || root.get("icon").isJsonNull()) {
            return null;
        }
        JsonElement icon = root.get("icon");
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
        if (!root.has("depends") || !root.get("depends").isJsonObject()) {
            return Collections.emptyMap();
        }
        Map<String, String> map = new LinkedHashMap<>();
        JsonObject deps = root.getAsJsonObject("depends");
        for (Map.Entry<String, JsonElement> entry : deps.entrySet()) {
            if (entry.getValue().isJsonPrimitive()) {
                map.put(entry.getKey(), entry.getValue().getAsString());
            } else {
                map.put(entry.getKey(), entry.getValue().toString());
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static List<String> extractEntrypoints(JsonObject root, String key) {
        if (!root.has("entrypoints") || !root.get("entrypoints").isJsonObject()) {
            return Collections.emptyList();
        }
        JsonObject epObj = root.getAsJsonObject("entrypoints");
        if (!epObj.has(key) || !epObj.get(key).isJsonArray()) {
            return Collections.emptyList();
        }
        List<String> list = new ArrayList<>();
        JsonArray arr = epObj.getAsJsonArray(key);
        for (JsonElement el : arr) {
            if (el.isJsonPrimitive()) {
                list.add(el.getAsString());
            } else if (el.isJsonObject() && el.getAsJsonObject().has("value")) {
                list.add(el.getAsJsonObject().get("value").getAsString());
            }
        }
        return Collections.unmodifiableList(list);
    }

    private static List<String> extractMixins(JsonObject root) {
        if (!root.has("mixins") || !root.get("mixins").isJsonArray()) {
            return Collections.emptyList();
        }
        List<String> list = new ArrayList<>();
        for (JsonElement el : root.getAsJsonArray("mixins")) {
            if (el.isJsonPrimitive()) {
                list.add(el.getAsString());
            } else if (el.isJsonObject() && el.getAsJsonObject().has("config")) {
                list.add(el.getAsJsonObject().get("config").getAsString());
            }
        }
        return Collections.unmodifiableList(list);
    }

    private static String getString(JsonObject obj, String key, String fallback) {
        if (obj.has(key) && obj.get(key).isJsonPrimitive()) {
            return obj.get(key).getAsString();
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
