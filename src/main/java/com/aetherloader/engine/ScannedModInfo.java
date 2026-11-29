package com.aetherloader.engine;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public record ScannedModInfo(
    String id,
    String name,
    String version,
    String description,
    String iconPath,
    Map<String, String> depends,
    List<EntrypointSpec> clientEntrypoints,
    List<EntrypointSpec> mainEntrypoints,
    List<String> mixins,
    ModCompatibility compatibility,
    String compatibilityReason,
    Path jarPath,
    boolean enabled,
    long fileSizeBytes,
    boolean requiresKotlinAdapter
) {
    public record EntrypointSpec(String adapter, String value) {
        public boolean isKotlin() {
            return "kotlin".equalsIgnoreCase(adapter);
        }
    }

    public String fileName() {
        return jarPath.getFileName().toString();
    }

    public boolean canHotLoad() {
        return compatibility != ModCompatibility.RESTART_REQUIRED;
    }

    public boolean hasMixins() {
        return mixins != null && !mixins.isEmpty();
    }

    public boolean dependsOnSilk() {
        return depends != null && (depends.containsKey("silk-all") || depends.containsKey("silk-core"));
    }
}
