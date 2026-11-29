package com.aetherloader.engine;

public enum ModCompatibility {
    LIVE_COMPATIBLE(
        "LIVE",
        0xFF10B981,
        0x2E10B981,
        "Pure-Java client utility or event mod; safe to inject & toggle instantly."
    ),
    WORLD_RELOAD_REQUIRED(
        "WORLD RELOAD",
        0xFFF59E0B,
        0x2EF59E0B,
        "Registers client commands, keybinds, or world listeners; rejoin world for full effect."
    ),
    RESTART_REQUIRED(
        "RESTART REQ",
        0xFFEF4444,
        0x2EEF4444,
        "Patches core rendering/engine classes via Mixins or Access Wideners; requires restart."
    );

    private final String badgeLabel;
    private final int badgeTextArgb;
    private final int badgeBgArgb;
    private final String summary;

    ModCompatibility(String badgeLabel, int badgeTextArgb, int badgeBgArgb, String summary) {
        this.badgeLabel = badgeLabel;
        this.badgeTextArgb = badgeTextArgb;
        this.badgeBgArgb = badgeBgArgb;
        this.summary = summary;
    }

    public String badgeLabel() {
        return badgeLabel;
    }

    public int badgeTextArgb() {
        return badgeTextArgb;
    }

    public int badgeBgArgb() {
        return badgeBgArgb;
    }

    public String summary() {
        return summary;
    }
}
