package com.aetherloader.modrinth;

import java.util.List;

public record ModrinthProject(
    String projectId,
    String slug,
    String title,
    String author,
    String description,
    String iconUrl,
    long downloads,
    List<String> categories,
    String clientSide
) {
    public String formattedDownloads() {
        if (downloads >= 1_000_000) {
            return String.format("%.1fM", downloads / 1_000_000.0);
        }
        if (downloads >= 1_000) {
            return String.format("%.1fK", downloads / 1_000.0);
        }
        return Long.toString(downloads);
    }
}
