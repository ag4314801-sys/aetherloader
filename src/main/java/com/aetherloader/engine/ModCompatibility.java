package com.aetherloader.engine;

public enum ModCompatibility {
    LIVE_COMPATIBLE(
        "LIVE",
        0xFF10B981,
        0x2E10B981,
        "Pure-Java client utility or event mod; safe to inject & toggle instantly."
    ),
    LIVE_MIXIN(
        "LIVE MIXIN",
        0xFF06B6D4,
        0x2E06B6D4,
        "Standard Mixin mod; weaves & retransforms classes live with instant Toggle OFF."
    ),
    WORLD_RELOAD(
        "WORLD RELOAD",
        0xFFF59E0B,
        0x2EF59E0B,
        "Registers items, recipes, commands, or world hooks; Save & Apply Now reloads world."
    ),
    RESTART_REQUIRED(
        "RESTART REQ",
        0xFFEF4444,
        0x2EEF4444,
        "Early pre-launch / OpenGL / ASM core engine mod; requires full game restart."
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
