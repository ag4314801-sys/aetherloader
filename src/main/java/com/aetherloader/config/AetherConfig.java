package com.aetherloader.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class AetherConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("AetherLoader");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public enum AccentTheme {
        CYAN_PULSE("Cyan Pulse", 0xFF00E5FF, 0xFF00B8D4, 0x3300E5FF),
        VIOLET_NEBULA("Violet Nebula", 0xFFA855F7, 0xFF7C3AED, 0x33A855F7),
        EMERALD_FLUX("Emerald Flux", 0xFF10B981, 0xFF059669, 0x3310B981),
        AMBER_GLOW("Amber Glow", 0xFFF59E0B, 0xFFD97706, 0x33F59E0B);

        private final String displayName;
        private final int primaryArgb;
        private final int secondaryArgb;
        private final int glowArgb;

        AccentTheme(String displayName, int primaryArgb, int secondaryArgb, int glowArgb) {
            this.displayName = displayName;
            this.primaryArgb = primaryArgb;
            this.secondaryArgb = secondaryArgb;
            this.glowArgb = glowArgb;
        }

        public String displayName() {
            return displayName;
        }

        public int primary() {
            return primaryArgb;
        }

        public int secondary() {
            return secondaryArgb;
        }

        public int glow() {
            return glowArgb;
        }
    }

    private String accentTheme = AccentTheme.CYAN_PULSE.name();
    private boolean autoInjectOnInstall = true;
    private boolean autoLoadHotModsOnStartup = false;

    private transient Path configPath;

    public static AetherConfig load(Path configDir) {
        Path file = configDir.resolve("aetherloader.json");
        AetherConfig cfg = new AetherConfig();
        if (Files.isRegularFile(file)) {
            try {
                String json = Files.readString(file, StandardCharsets.UTF_8);
                AetherConfig parsed = GSON.fromJson(json, AetherConfig.class);
                if (parsed != null) {
                    cfg = parsed;
                }
            } catch (Exception e) {
                LOGGER.warn("Failed to read AetherLoader config, using defaults: {}", e.getMessage());
            }
        }
        cfg.configPath = file;
        cfg.save();
        return cfg;
    }

    public void save() {
        if (configPath == null) {
            return;
        }
        try {
            Files.createDirectories(configPath.getParent());
            Files.writeString(configPath, GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("Failed to save AetherLoader config", e);
        }
    }

    public AccentTheme getTheme() {
        try {
            return AccentTheme.valueOf(accentTheme);
        } catch (Exception e) {
            return AccentTheme.CYAN_PULSE;
        }
    }

    public void setTheme(AccentTheme theme) {
        this.accentTheme = theme.name();
        save();
    }

    public boolean isAutoInjectOnInstall() {
        return autoInjectOnInstall;
    }

    public void setAutoInjectOnInstall(boolean autoInjectOnInstall) {
        this.autoInjectOnInstall = autoInjectOnInstall;
        save();
    }

    public boolean isAutoLoadHotModsOnStartup() {
        return autoLoadHotModsOnStartup;
    }

    public void setAutoLoadHotModsOnStartup(boolean autoLoadHotModsOnStartup) {
        this.autoLoadHotModsOnStartup = autoLoadHotModsOnStartup;
        save();
    }
}
