package com.aetherloader.engine;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.screen.world.SelectWorldScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.WorldSavePath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.stream.Stream;

/**
 * Standalone runtime Fabric mod injection engine.
 * Manages .minecraft/hotmods, .minecraft/mods, and .minecraft/config, loads compatible
 * Fabric mods via isolated URLClassLoaders inside a crash-safe sandbox, bridges runtime
 * KeyBindings into GameOptions#allKeys, and supports live unloading.
 */
public final class RuntimeModEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger("AetherLoader");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_LOG_ENTRIES = 250;

    public enum LogLevel {
        INFO(0xFF94A3B8),
        SUCCESS(0xFF10B981),
        WARN(0xFFF59E0B),
        ERROR(0xFFEF4444);

        private final int colorArgb;

        LogLevel(int colorArgb) {
            this.colorArgb = colorArgb;
        }

        public int colorArgb() {
            return colorArgb;
        }
    }

    public record LogEntry(String timestamp, LogLevel level, String message) {}

    public record InjectionResult(boolean success, String message, boolean worldReloadRecommended, boolean restartRequired) {}

    private final Path gameDir;
    private final Path hotModsDir;
    private final Path standardModsDir;
    private final Path configDir;

    private final Map<String, LoadedHotMod> activeHotMods = new ConcurrentHashMap<>();
    private final Set<String> pendingRestartMods = ConcurrentHashMap.newKeySet();
    private final Deque<LogEntry> diagnosticsLog = new ConcurrentLinkedDeque<>();

    private volatile boolean worldReloadPending = false;
    private volatile boolean watcherRunning = false;
    private volatile long lastDirectoryChangeMs = System.currentTimeMillis();
    private Thread watcherThread;

    public RuntimeModEngine() {
        this.gameDir = FabricLoader.getInstance().getGameDir();
        this.hotModsDir = gameDir.resolve("hotmods");
        this.standardModsDir = gameDir.resolve("mods");
        this.configDir = gameDir.resolve("config");

        ensureDirectories();
        startDirectoryWatcher();
        log(LogLevel.INFO, "RuntimeModEngine initialized. Watching /hotmods, /mods, and /config.");
    }

    private void ensureDirectories() {
        try {
            Files.createDirectories(hotModsDir);
            Files.createDirectories(standardModsDir);
            Files.createDirectories(configDir);
        } catch (IOException e) {
            log(LogLevel.ERROR, "Failed to create managed directories: " + e.getMessage());
        }
    }

    public Path getHotModsDir() {
        return hotModsDir;
    }

    public Path getStandardModsDir() {
        return standardModsDir;
    }

    public Path getConfigDir() {
        return configDir;
    }

    public long getLastDirectoryChangeMs() {
        return lastDirectoryChangeMs;
    }

    public boolean isWorldReloadPending() {
        return worldReloadPending;
    }

    public void clearWorldReloadPending() {
        this.worldReloadPending = false;
    }

    public Set<String> getPendingRestartMods() {
        return Collections.unmodifiableSet(pendingRestartMods);
    }

    public boolean isHotModLoaded(String modId) {
        return activeHotMods.containsKey(modId);
    }

    public Map<String, LoadedHotMod> getActiveHotMods() {
        return Collections.unmodifiableMap(activeHotMods);
    }

    public List<LogEntry> getDiagnosticsLog() {
        return new ArrayList<>(diagnosticsLog);
    }

    public void clearDiagnosticsLog() {
        diagnosticsLog.clear();
        log(LogLevel.INFO, "Diagnostics log cleared.");
    }

    public void log(LogLevel level, String message) {
        String ts = LocalTime.now().format(TIME_FMT);
        diagnosticsLog.addFirst(new LogEntry(ts, level, message));
        while (diagnosticsLog.size() > MAX_LOG_ENTRIES) {
            diagnosticsLog.removeLast();
        }
        switch (level) {
            case ERROR -> LOGGER.error("[AetherLoader] {}", message);
            case WARN -> LOGGER.warn("[AetherLoader] {}", message);
            default -> LOGGER.info("[AetherLoader] {}", message);
        }
    }

    public List<ScannedModInfo> scanHotMods() {
        return scanModDirectory(hotModsDir);
    }

    public List<ScannedModInfo> scanStandardMods() {
        return scanModDirectory(standardModsDir);
    }

    public List<Path> scanConfigFiles() {
        if (!Files.isDirectory(configDir)) {
            return Collections.emptyList();
        }
        List<Path> results = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(configDir, 2)) {
            stream.filter(Files::isRegularFile)
                .filter(p -> {
                    String n = p.getFileName().toString().toLowerCase();
                    return n.endsWith(".json") || n.endsWith(".json5") || n.endsWith(".toml") || n.endsWith(".properties");
                })
                .sorted(Comparator.comparing(p -> configDir.relativize(p).toString().toLowerCase()))
                .forEach(results::add);
        } catch (IOException e) {
            log(LogLevel.WARN, "Error scanning /config directory: " + e.getMessage());
        }
        return results;
    }

    private List<ScannedModInfo> scanModDirectory(Path dir) {
        if (!Files.isDirectory(dir)) {
            return Collections.emptyList();
        }
        List<ScannedModInfo> mods = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile)
                .filter(p -> {
                    String n = p.getFileName().toString().toLowerCase();
                    return n.endsWith(".jar") || n.endsWith(".jar.disabled");
                })
                .map(ModMetadataAnalyzer::analyze)
                .sorted(Comparator.comparing(m -> m.name().toLowerCase()))
                .forEach(mods::add);
        } catch (IOException e) {
            log(LogLevel.ERROR, "Failed to scan " + dir.getFileName() + ": " + e.getMessage());
        }
        return mods;
    }

    /**
     * Loads and initializes a compatible Fabric mod at runtime inside an isolated
     * URLClassLoader with full crash-rollback protection.
     */
    public synchronized InjectionResult loadHotMod(ScannedModInfo mod) {
        if (mod == null) {
            return new InjectionResult(false, "Invalid mod descriptor.", false, false);
        }
        if (activeHotMods.containsKey(mod.id())) {
            return new InjectionResult(true, mod.name() + " is already active.", false, false);
        }
        if (FabricLoader.getInstance().isModLoaded(mod.id())) {
            String msg = mod.name() + " (" + mod.id() + ") is already loaded by Fabric Loader at startup.";
            log(LogLevel.WARN, msg);
            return new InjectionResult(false, msg, false, false);
        }
        if (mod.compatibility() == ModCompatibility.RESTART_REQUIRED) {
            pendingRestartMods.add(mod.name() + " (" + mod.version() + ")");
            String msg = mod.name() + " requires a restart (" + mod.compatibilityReason() + "). Queued for next launch.";
            log(LogLevel.WARN, msg);
            return new InjectionResult(false, msg, false, true);
        }

        // Ensure file is enabled (.jar) before opening URLClassLoader
        Path targetJar = mod.jarPath();
        if (!mod.enabled() && targetJar.getFileName().toString().endsWith(".jar.disabled")) {
            try {
                Path enabledPath = targetJar.resolveSibling(
                    targetJar.getFileName().toString().replace(".jar.disabled", ".jar")
                );
                Files.move(targetJar, enabledPath, StandardCopyOption.REPLACE_EXISTING);
                targetJar = enabledPath;
            } catch (IOException e) {
                log(LogLevel.ERROR, "Could not rename " + mod.fileName() + ": " + e.getMessage());
                return new InjectionResult(false, "Failed to enable JAR file: " + e.getMessage(), false, false);
            }
        }

        IsolatedModClassLoader classLoader = null;
        List<Object> createdEntrypoints = new ArrayList<>();
        Set<String> keybindSnapshot = RuntimeKeybindBridge.snapshotKeyIds();
        List<KeyBinding> newlyAddedKeys = Collections.emptyList();

        try {
            ClassLoader knotParent = Thread.currentThread().getContextClassLoader();
            if (knotParent == null) {
                knotParent = RuntimeModEngine.class.getClassLoader();
            }
            classLoader = new IsolatedModClassLoader(mod.id(), targetJar, knotParent);

            log(LogLevel.INFO, "Injecting " + mod.name() + " v" + mod.version() + " (" + mod.id() + ")...");

            // Invoke main entrypoints first
            for (String epClassName : mod.mainEntrypoints()) {
                Object instance = instantiateEntrypoint(classLoader, epClassName);
                createdEntrypoints.add(instance);
                if (instance instanceof ModInitializer initializer) {
                    initializer.onInitialize();
                } else {
                    invokeMethodIfPresent(instance, "onInitialize");
                }
            }

            // Invoke client entrypoints
            for (String epClassName : mod.clientEntrypoints()) {
                Object instance = instantiateEntrypoint(classLoader, epClassName);
                createdEntrypoints.add(instance);
                if (instance instanceof ClientModInitializer clientInitializer) {
                    clientInitializer.onInitializeClient();
                } else {
                    invokeMethodIfPresent(instance, "onInitializeClient");
                }
            }

            // Bridge any newly registered KeyBindings into live GameOptions#allKeys
            newlyAddedKeys = RuntimeKeybindBridge.registerNewKeybindings(keybindSnapshot);

            ScannedModInfo updatedInfo = ModMetadataAnalyzer.analyze(targetJar);
            LoadedHotMod loaded = new LoadedHotMod(updatedInfo, classLoader, createdEntrypoints, newlyAddedKeys);
            activeHotMods.put(mod.id(), loaded);

            boolean needsWorldReload = mod.compatibility() == ModCompatibility.WORLD_RELOAD_REQUIRED;
            if (needsWorldReload) {
                worldReloadPending = true;
            }

            String summary = "Injected " + mod.name() + " live"
                + (newlyAddedKeys.isEmpty() ? "" : " (+" + newlyAddedKeys.size() + " keybind)")
                + (needsWorldReload ? " — world reload recommended." : ".");
            log(LogLevel.SUCCESS, summary);
            return new InjectionResult(true, summary, needsWorldReload, false);

        } catch (Throwable t) {
            // Crash rollback: clean up any partial state so Minecraft never crashes
            rollbackFailedLoad(mod.name(), classLoader, createdEntrypoints, keybindSnapshot);
            String errMsg = "Sandbox caught error loading " + mod.name() + ": "
                + t.getClass().getSimpleName() + ": " + t.getMessage();
            log(LogLevel.ERROR, errMsg);
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            LOGGER.error("Rollback stacktrace for {}:\n{}", mod.id(), sw);
            return new InjectionResult(false, errMsg, false, false);
        }
    }

    /**
     * Unloads an active runtime mod: invokes optional onShutdown(), removes its keybinds,
     * closes its IsolatedModClassLoader, and hints garbage collection.
     */
    public synchronized boolean unloadHotMod(String modId) {
        LoadedHotMod loaded = activeHotMods.remove(modId);
        if (loaded == null) {
            return false;
        }

        log(LogLevel.INFO, "Unloading " + loaded.info().name() + " (" + modId + ")...");

        for (Object instance : loaded.entrypointInstances()) {
            try {
                invokeMethodIfPresent(instance, "onShutdown");
            } catch (Throwable t) {
                log(LogLevel.WARN, "onShutdown() error in " + modId + ": " + t.getMessage());
            }
        }

        RuntimeKeybindBridge.unregisterKeybindings(loaded.registeredKeyBindings());

        try {
            loaded.classLoader().close();
        } catch (IOException e) {
            log(LogLevel.WARN, "Error closing URLClassLoader for " + modId + ": " + e.getMessage());
        }

        System.gc();
        log(LogLevel.SUCCESS, "Unloaded " + loaded.info().name() + " cleanly.");
        return true;
    }

    public InjectionResult toggleHotMod(ScannedModInfo mod) {
        if (isHotModLoaded(mod.id())) {
            unloadHotMod(mod.id());
            return new InjectionResult(true, "Unloaded " + mod.name(), false, false);
        }
        return loadHotMod(mod);
    }

    public boolean moveHotModToStandard(ScannedModInfo mod) {
        if (isHotModLoaded(mod.id())) {
            unloadHotMod(mod.id());
        }
        try {
            Path target = standardModsDir.resolve(mod.jarPath().getFileName());
            Files.move(mod.jarPath(), target, StandardCopyOption.REPLACE_EXISTING);
            pendingRestartMods.add(mod.name() + " (" + mod.version() + ")");
            lastDirectoryChangeMs = System.currentTimeMillis();
            log(LogLevel.SUCCESS, "Moved " + mod.name() + " to /mods (applies on next launch).");
            return true;
        } catch (IOException e) {
            log(LogLevel.ERROR, "Failed to move " + mod.fileName() + " to /mods: " + e.getMessage());
            return false;
        }
    }

    public boolean toggleStandardMod(ScannedModInfo mod) {
        Path src = mod.jarPath();
        String name = src.getFileName().toString();
        Path dst;
        boolean enabling;
        if (name.endsWith(".jar.disabled")) {
            dst = src.resolveSibling(name.substring(0, name.length() - ".disabled".length()));
            enabling = true;
        } else if (name.endsWith(".jar")) {
            dst = src.resolveSibling(name + ".disabled");
            enabling = false;
        } else {
            return false;
        }

        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
            pendingRestartMods.add(mod.name() + (enabling ? " [Enabled]" : " [Disabled]"));
            lastDirectoryChangeMs = System.currentTimeMillis();
            log(LogLevel.INFO, (enabling ? "Enabled " : "Disabled ") + mod.name() + " in /mods (restart required).");
            return true;
        } catch (IOException e) {
            log(LogLevel.ERROR, "Failed to toggle " + name + ": " + e.getMessage());
            return false;
        }
    }

    public int setAllStandardModsEnabled(boolean enable) {
        int changed = 0;
        for (ScannedModInfo mod : scanStandardMods()) {
            if ("aetherloader".equalsIgnoreCase(mod.id())) {
                continue; // Never disable self in bulk toggle
            }
            if (mod.enabled() != enable) {
                if (toggleStandardMod(mod)) {
                    changed++;
                }
            }
        }
        return changed;
    }

    /**
     * Imports a local .jar file from anywhere on the PC into /hotmods or /mods.
     */
    public InjectionResult importJar(Path sourceJar, boolean toHotMods, boolean autoInject) {
        if (sourceJar == null || !Files.isRegularFile(sourceJar)) {
            return new InjectionResult(false, "Selected file does not exist.", false, false);
        }
        String fileName = sourceJar.getFileName().toString();
        if (!fileName.toLowerCase().endsWith(".jar")) {
            return new InjectionResult(false, "Only .jar files can be imported.", false, false);
        }

        try {
            ScannedModInfo preScan = ModMetadataAnalyzer.analyze(sourceJar);
            boolean routeToStandard = !toHotMods || preScan.compatibility() == ModCompatibility.RESTART_REQUIRED;
            Path destDir = routeToStandard ? standardModsDir : hotModsDir;
            Path destFile = destDir.resolve(fileName);
            Files.copy(sourceJar, destFile, StandardCopyOption.REPLACE_EXISTING);
            lastDirectoryChangeMs = System.currentTimeMillis();

            ScannedModInfo imported = ModMetadataAnalyzer.analyze(destFile);
            if (routeToStandard) {
                pendingRestartMods.add(imported.name() + " (" + imported.version() + ")");
                String msg = "Imported " + imported.name() + " into /mods (restart required to apply).";
                log(LogLevel.WARN, msg);
                return new InjectionResult(true, msg, false, true);
            }

            log(LogLevel.SUCCESS, "Imported " + imported.name() + " into /hotmods.");
            if (autoInject) {
                return loadHotMod(imported);
            }
            return new InjectionResult(true, "Imported " + imported.name() + " into /hotmods.", false, false);
        } catch (IOException e) {
            log(LogLevel.ERROR, "Failed to import " + fileName + ": " + e.getMessage());
            return new InjectionResult(false, "Import failed: " + e.getMessage(), false, false);
        }
    }

    /**
     * Saves and rejoins the active singleplayer world without closing Minecraft,
     * allowing newly injected client commands and world listeners to bind cleanly.
     */
    public boolean triggerSingleplayerRejoin(MinecraftClient client) {
        if (client == null || !client.isIntegratedServerRunning()) {
            log(LogLevel.WARN, "Quick world rejoin is only available in singleplayer worlds.");
            return false;
        }
        IntegratedServer server = client.getServer();
        if (server == null) {
            return false;
        }
        String levelDirName = server.getSavePath(WorldSavePath.ROOT).getParent().getFileName().toString();
        log(LogLevel.INFO, "Saving and rejoining singleplayer world '" + levelDirName + "'...");
        worldReloadPending = false;

        client.execute(() -> {
            try {
                client.disconnectWithSavingScreen();
                TitleScreen titleScreen = new TitleScreen();
                client.setScreen(titleScreen);
                client.createIntegratedServerLoader().start(levelDirName, () -> client.setScreen(new SelectWorldScreen(titleScreen)));
            } catch (Throwable t) {
                log(LogLevel.ERROR, "World rejoin encountered an error: " + t.getMessage());
                client.setScreen(new SelectWorldScreen(new TitleScreen()));
            }
        });
        return true;
    }

    private Object instantiateEntrypoint(ClassLoader loader, String entrypointSpec) throws Exception {
        String className = entrypointSpec.contains("::")
            ? entrypointSpec.substring(0, entrypointSpec.indexOf("::"))
            : entrypointSpec;
        Class<?> clazz = Class.forName(className, true, loader);
        var ctor = clazz.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    private void invokeMethodIfPresent(Object instance, String methodName) throws Exception {
        for (Method m : instance.getClass().getMethods()) {
            if (m.getName().equals(methodName) && m.getParameterCount() == 0) {
                m.setAccessible(true);
                m.invoke(instance);
                return;
            }
        }
    }

    private void rollbackFailedLoad(
        String modName,
        IsolatedModClassLoader classLoader,
        List<Object> partialInstances,
        Set<String> keybindSnapshot
    ) {
        for (Object inst : partialInstances) {
            try {
                invokeMethodIfPresent(inst, "onShutdown");
            } catch (Throwable ignored) {}
        }
        try {
            List<KeyBinding> leakedKeys = RuntimeKeybindBridge.registerNewKeybindings(keybindSnapshot);
            if (!leakedKeys.isEmpty()) {
                RuntimeKeybindBridge.unregisterKeybindings(leakedKeys);
            }
        } catch (Throwable ignored) {}
        if (classLoader != null) {
            try {
                classLoader.close();
            } catch (IOException ignored) {}
        }
        log(LogLevel.WARN, "Rolled back partial state for " + modName + ".");
    }

    private void startDirectoryWatcher() {
        watcherRunning = true;
        watcherThread = new Thread(() -> {
            try (WatchService watchService = FileSystems.getDefault().newWatchService()) {
                hotModsDir.register(watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_DELETE,
                    StandardWatchEventKinds.ENTRY_MODIFY);
                standardModsDir.register(watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_DELETE,
                    StandardWatchEventKinds.ENTRY_MODIFY);
                configDir.register(watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_DELETE,
                    StandardWatchEventKinds.ENTRY_MODIFY);

                while (watcherRunning) {
                    WatchKey key = watchService.take();
                    for (WatchEvent<?> ignored : key.pollEvents()) {
                        lastDirectoryChangeMs = System.currentTimeMillis();
                    }
                    if (!key.reset()) {
                        break;
                    }
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                LOGGER.warn("Directory watcher stopped: {}", e.getMessage());
            }
        }, "AetherLoader-DirWatcher");
        watcherThread.setDaemon(true);
        watcherThread.start();
    }

    public void shutdown() {
        watcherRunning = false;
        if (watcherThread != null) {
            watcherThread.interrupt();
        }
        for (String id : new ArrayList<>(activeHotMods.keySet())) {
            unloadHotMod(id);
        }
    }
}
