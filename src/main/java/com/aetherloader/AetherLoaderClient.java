package com.aetherloader;

import com.aetherloader.agent.ZeroFlagAgentAttacher;
import com.aetherloader.config.AetherConfig;
import com.aetherloader.engine.RuntimeModEngine;
import com.aetherloader.engine.ScannedModInfo;
import com.aetherloader.gui.AetherLoaderScreen;
import com.aetherloader.modrinth.ModrinthClient;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.util.concurrent.CompletableFuture;

public final class AetherLoaderClient implements ClientModInitializer {

    public static final String MOD_ID = "modswitcher";
    public static final String MOD_VERSION = "1.2.1";
    public static final KeyBinding.Category KEY_CATEGORY = KeyBinding.Category.create(Identifier.of("aetherloader", "general"));

    private static KeyBinding openGuiKey;
    private static AetherConfig config;
    private static RuntimeModEngine engine;
    private static ModrinthClient modrinthClient;

    @Override
    public void onInitializeClient() {
        engine = new RuntimeModEngine();
        config = AetherConfig.load(engine.getConfigDir());
        modrinthClient = new ModrinthClient();

        // Automatically attach zero-flag out-of-process JVM Instrumentation asynchronously
        // so client startup never stalls while runtime-agent.jar attaches.
        CompletableFuture.runAsync(() -> ZeroFlagAgentAttacher.ensureAttached(engine));

        openGuiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
            "key.aetherloader.open",
            InputUtil.Type.KEYSYM,
            GLFW.GLFW_KEY_RIGHT_SHIFT,
            KEY_CATEGORY
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openGuiKey.wasPressed()) {
                openScreen(client);
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("modswitcher")
                .executes(ctx -> {
                    MinecraftClient client = MinecraftClient.getInstance();
                    client.execute(() -> openScreen(client));
                    return 1;
                }));
            dispatcher.register(ClientCommandManager.literal("aetherloader")
                .executes(ctx -> {
                    MinecraftClient client = MinecraftClient.getInstance();
                    client.execute(() -> openScreen(client));
                    return 1;
                }));
        });

        ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
            if (config.isAutoLoadHotModsOnStartup()) {
                for (ScannedModInfo mod : engine.scanHotMods()) {
                    if (mod.enabled() && mod.canHotLoad()) {
                        engine.loadHotModImmediate(mod);
                    }
                }
            }
        });

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            engine.shutdown();
            modrinthClient.shutdown();
        });
    }

    public static void openScreen(MinecraftClient client) {
        if (client == null) {
            return;
        }
        if (client.currentScreen instanceof AetherLoaderScreen) {
            client.setScreen(null);
        } else {
            client.setScreen(new AetherLoaderScreen(client.currentScreen));
        }
    }

    public static KeyBinding getOpenGuiKey() {
        return openGuiKey;
    }

    public static AetherConfig getConfig() {
        return config;
    }

    public static RuntimeModEngine getEngine() {
        return engine;
    }

    public static ModrinthClient getModrinthClient() {
        return modrinthClient;
    }
}
