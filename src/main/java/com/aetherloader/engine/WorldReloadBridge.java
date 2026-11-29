package com.aetherloader.engine;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.screen.world.SelectWorldScreen;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.WorldSavePath;

/**
 * Handles seamless Save & Apply Now for WORLD_RELOAD mods (such as JEI, REI, Waystones,
 * or ModMenu) in singleplayer: saves the active integrated world, disconnects cleanly,
 * injects the mod + its Mixins/entrypoints, and automatically reloads the same world save
 * without closing Minecraft.
 */
public final class WorldReloadBridge {

    private WorldReloadBridge() {}

    public static boolean canSaveAndRejoin(MinecraftClient client) {
        return client != null && client.isIntegratedServerRunning() && client.getServer() != null;
    }

    /**
     * Saves the active singleplayer world, disconnects, optionally injects {@code pendingMod},
     * and immediately reloads the same world save.
     */
    public static boolean saveInjectAndRejoin(
        MinecraftClient client,
        RuntimeModEngine engine,
        ScannedModInfo pendingMod
    ) {
        if (!canSaveAndRejoin(client)) {
            engine.log(RuntimeModEngine.LogLevel.WARN,
                "Save & Apply Now is available while playing a singleplayer world.");
            return false;
        }

        IntegratedServer server = client.getServer();
        String levelDirName = server.getSavePath(WorldSavePath.ROOT).getParent().getFileName().toString();
        engine.log(RuntimeModEngine.LogLevel.INFO,
            "WorldReloadBridge: saving '" + levelDirName + "'"
                + (pendingMod != null ? " to apply " + pendingMod.name() : "") + "...");
        engine.clearPendingWorldReloadMod();

        client.execute(() -> {
            try {
                client.disconnectWithSavingScreen();
                TitleScreen titleScreen = new TitleScreen();
                client.setScreen(titleScreen);

                if (pendingMod != null && !engine.isHotModLoaded(pendingMod.id())) {
                    engine.loadHotModImmediate(pendingMod);
                }

                client.createIntegratedServerLoader().start(
                    levelDirName,
                    () -> client.setScreen(new SelectWorldScreen(titleScreen))
                );
            } catch (Throwable t) {
                engine.log(RuntimeModEngine.LogLevel.ERROR,
                    "WorldReloadBridge failed to rejoin '" + levelDirName + "': " + t.getMessage());
                client.setScreen(new SelectWorldScreen(new TitleScreen()));
            }
        });
        return true;
    }
}
