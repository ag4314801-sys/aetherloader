package com.aetherloader.engine;

import com.aetherloader.AetherLoaderClient;
import com.aetherloader.agent.ZeroFlagAgentAttacher;
import com.aetherloader.modrinth.ModrinthClient;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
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
 * Standalone runtime Fabric mod & Mixin injection engine for ModSwitcher 1.2.
 * Automatically extracts nested Jar-in-Jar libraries, loads fabric-language-kotlin and
 * silk-all into KnotClassLoader, invokes KotlinAdapter#create for Kotlin singletons,
 * weaves Mixins live, and refreshes F3 / HUD caches immediately after injection.
 */
public final class RuntimeModEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger("ModSwitcher");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_LOG_ENTRIES = 300;

    private static final List<String> KOTLIN_ADAPTER_CLASSES = List.of(
        "net.fabricmc.loader.impl.language.kotlin.KotlinAdapter",
        "net.fabricmc.language.kotlin.KotlinAdapter"
    );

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

    public record InjectionResult(
        boolean success,
        String message,
        boolean worldReloadRecommended,
        boolean restartRequired,
        int retransformedClasses
    ) {
        public InjectionResult(boolean success, String message, boolean worldReloadRecommended, boolean restartRequired) {
            this(success, message, worldReloadRecommended, restartRequired, 0);
        }
    }

    private final Path gameDir;
    private final Path hotModsDir;
    private final Path standardModsDir;
    private final Path configDir;
    private final LiveMixinInjector mixinInjector;

    private final Map<String, LoadedHotMod> activeHotMods = new ConcurrentHashMap<>();
    private final Set<String> pendingRestartMods = ConcurrentHashMap.newKeySet();
    private final Deque<LogEntry> diagnosticsLog = new ConcurrentLinkedDeque<>();

    private volatile ScannedModInfo pendingWorldReloadMod = null;
    private volatile boolean watcherRunning = false;
    private volatile long lastDirectoryChangeMs = System.currentTimeMillis();
    private Thread watcherThread;

    public RuntimeModEngine() {
        this.gameDir = FabricLoader.getInstance().getGameDir();
        this.hotModsDir = gameDir.resolve("hotmods");
        this.standardModsDir = gameDir.resolve("mods");
        this.configDir = gameDir.resolve("config");
        this.mixinInjector = new LiveMixinInjector(this);

        ensureDirectories();
        startDirectoryWatcher();
        log(LogLevel.INFO, "ModSwitcher 1.2 RuntimeModEngine initialized. Watching /hotmods, /mods, and /config.");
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

    public LiveMixinInjector getMixinInjector() {
        return mixinInjector;
    }

    public long getLastDirectoryChangeMs() {
        return lastDirectoryChangeMs;
    }

    public ScannedModInfo getPendingWorldReloadMod() {
        return pendingWorldReloadMod;
    }

    public boolean isWorldReloadPending() {
        return pendingWorldReloadMod != null;
    }

    public void clearPendingWorldReloadMod() {
        this.pendingWorldReloadMod = null;
    }

    public Set<String> getPendingRestartMods() {
        return Collections.unmodifiableSet(pendingRestartMods);
    }

    public boolean isHotModLoaded(String modId) {
        return modId != null && activeHotMods.containsKey(modId);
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
            case ERROR -> LOGGER.error("[ModSwitcher] {}", message);
            case WARN -> LOGGER.warn("[ModSwitcher] {}", message);
            default -> LOGGER.info("[ModSwitcher] {}", message);
        }
    }

    public ModContainer findModContainer(String modId) {
        if (modId == null || modId.isBlank()) {
            return null;
        }
        return FabricLoader.getInstance().getModContainer(modId).orElse(null);
    }

    /**
     * Ensures fabric-language-kotlin (and silk-all when requested) are present and
     * injected into Fabric's KnotClassLoader (including nested META-INF/jars/*.jar).
     */
    public void ensureKotlinRuntimeLoaded(boolean includeSilk) {
        if (resolveKotlinAdapterClass(Thread.currentThread().getContextClassLoader()) == null) {
            Path localFlk = findLocalJarByKeyword("fabric-language-kotlin");
            if (localFlk != null) {
                mixinInjector.addJarToFabricClasspath(localFlk);
                log(LogLevel.INFO, "Injected local " + localFlk.getFileName() + " into KnotClassLoader.");
            } else {
                ModrinthClient modrinth = AetherLoaderClient.getModrinthClient();
                if (modrinth != null) {
                    log(LogLevel.INFO, "Downloading fabric-language-kotlin for live KotlinAdapter support...");
                    modrinth.downloadAndInjectFabricLanguageKotlin(this);
                }
            }
        }

        if (includeSilk && findModContainer("silk-all") == null && findModContainer("silk-core") == null) {
            Path localSilk = findLocalJarByKeyword("silk");
            if (localSilk != null) {
                mixinInjector.addJarToFabricClasspath(localSilk);
                log(LogLevel.INFO, "Injected local " + localSilk.getFileName() + " into KnotClassLoader.");
            } else {
                ModrinthClient modrinth = AetherLoaderClient.getModrinthClient();
                if (modrinth != null) {
                    log(LogLevel.INFO, "Downloading silk-all dependency into KnotClassLoader...");
                    modrinth.downloadAndInjectSilk(this);
                }
            }
        }
    }

    private Path findLocalJarByKeyword(String keyword) {
        for (Path dir : List.of(hotModsDir, standardModsDir)) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> stream = Files.list(dir)) {
                Path match = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString().toLowerCase();
                        return n.endsWith(".jar") && n.contains(keyword);
                    })
                    .findFirst()
                    .orElse(null);
                if (match != null) {
                    return match;
                }
            } catch (IOException ignored) {}
        }
        return null;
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

    public synchronized InjectionResult loadHotMod(ScannedModInfo mod) {
        if (mod == null) {
            return new InjectionResult(false, "Invalid mod descriptor.", false, false);
        }
        if (activeHotMods.containsKey(mod.id())) {
            return new InjectionResult(true, mod.name() + " is already active!", false, false);
        }
        if (findModContainer(mod.id()) != null) {
            String msg = mod.name() + " (" + mod.id() + ") is already loaded by Fabric Loader.";
            log(LogLevel.WARN, msg);
            return new InjectionResult(true, msg, false, false);
        }
        if (mod.compatibility() == ModCompatibility.RESTART_REQUIRED) {
            routeToStandardMods(mod, mod.name() + " (" + mod.version() + ")");
            String msg = mod.name() + " is a core engine mod. Moved to /mods — click Clean Exit to apply.";
            log(LogLevel.WARN, msg);
            return new InjectionResult(false, msg, false, true);
        }

        if (mod.hasMixins() && ZeroFlagAgentAttacher.isStandardFallbackMode()) {
            routeToStandardMods(mod, mod.name() + " [Mixin]");
            String msg = "Standard Mode: moved " + mod.name() + " to /mods. Click Clean Exit to apply.";
            log(LogLevel.WARN, msg);
            return new InjectionResult(true, msg, false, true);
        }

        MinecraftClient client = MinecraftClient.getInstance();
        if (mod.compatibility() == ModCompatibility.WORLD_RELOAD && WorldReloadBridge.canSaveAndRejoin(client)) {
            pendingWorldReloadMod = mod;
            String msg = mod.name() + " ready! Click 'Save & Apply Now' to reload world & inject cleanly.";
            log(LogLevel.INFO, msg);
            return new InjectionResult(true, msg, true, false);
        }

        return loadHotModImmediate(mod);
    }

    public synchronized InjectionResult loadHotModImmediate(ScannedModInfo mod) {
        if (mod == null) {
            return new InjectionResult(false, "Invalid mod descriptor.", false, false);
        }
        if (activeHotMods.containsKey(mod.id())) {
            return new InjectionResult(true, mod.name() + " is already active!", false, false);
        }

        if (mod.hasMixins() && ZeroFlagAgentAttacher.isStandardFallbackMode()) {
            routeToStandardMods(mod, mod.name() + " [Mixin]");
            String msg = "Standard Mode: moved " + mod.name() + " to /mods. Click Clean Exit to apply.";
            log(LogLevel.WARN, msg);
            return new InjectionResult(true, msg, false, true);
        }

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
        List<KeyBinding> newlyAddedKeys;
        int retransformedCount = 0;

        try {
            ScannedModInfo freshInfo = ModMetadataAnalyzer.analyze(targetJar);

            // 1. Live-load fabric-language-kotlin (and silk-all if declared) into KnotClassLoader first
            if (freshInfo.requiresKotlinAdapter() || freshInfo.dependsOnSilk()) {
                ensureKotlinRuntimeLoaded(freshInfo.dependsOnSilk());
            }

            // 2. Append target mod JAR AND all nested META-INF/jars/*.jar libraries to KnotClassLoader
            mixinInjector.addJarToFabricClasspath(targetJar);

            // 3. Weave & retransform Mixins live with Intermediary refmap binding
            if (freshInfo.hasMixins()) {
                LiveMixinInjector.MixinInjectionHandle handle = mixinInjector.injectMixins(freshInfo);
                retransformedCount = handle.retransformedCount();
            }

            // 4. Create isolated URLClassLoader parented to Fabric's knot classloader
            ClassLoader knotParent = Thread.currentThread().getContextClassLoader();
            if (knotParent == null) {
                knotParent = RuntimeModEngine.class.getClassLoader();
            }
            classLoader = new IsolatedModClassLoader(freshInfo.id(), targetJar, knotParent);

            ModContainer container = findModContainer(freshInfo.id());
            if (container == null) {
                container = findModContainer(AetherLoaderClient.MOD_ID);
            }

            log(LogLevel.INFO, "Injecting " + freshInfo.name() + " v" + freshInfo.version() + " (" + freshInfo.id() + ")...");

            // 5. Invoke main entrypoints (with live KotlinAdapter support)
            for (ScannedModInfo.EntrypointSpec ep : freshInfo.mainEntrypoints()) {
                Object instance = instantiateEntrypoint(classLoader, container, ep, ModInitializer.class);
                createdEntrypoints.add(instance);
                if (instance instanceof ModInitializer initializer) {
                    initializer.onInitialize();
                } else {
                    invokeMethodIfPresent(instance, "onInitialize");
                }
            }

            // 6. Invoke client entrypoints (with live KotlinAdapter support)
            for (ScannedModInfo.EntrypointSpec ep : freshInfo.clientEntrypoints()) {
                Object instance = instantiateEntrypoint(classLoader, container, ep, ClientModInitializer.class);
                createdEntrypoints.add(instance);
                if (instance instanceof ClientModInitializer clientInitializer) {
                    clientInitializer.onInitializeClient();
                } else {
                    invokeMethodIfPresent(instance, "onInitializeClient");
                }
            }

            // 7. Bridge newly registered KeyBindings into GameOptions#allKeys
            newlyAddedKeys = RuntimeKeybindBridge.registerNewKeybindings(keybindSnapshot);

            LoadedHotMod loaded = new LoadedHotMod(freshInfo, classLoader, createdEntrypoints, newlyAddedKeys);
            activeHotMods.put(freshInfo.id(), loaded);

            // 8. Auto-refresh F3 / HUD caches immediately after Mixin injection
            if (freshInfo.hasMixins()) {
                refreshHudAndDebugCaches();
            }

            boolean needsWorldReload = freshInfo.compatibility() == ModCompatibility.WORLD_RELOAD;
            if (needsWorldReload && WorldReloadBridge.canSaveAndRejoin(MinecraftClient.getInstance())) {
                pendingWorldReloadMod = freshInfo;
            }

            String summary;
            if (retransformedCount > 0) {
                summary = "Hot-swapped " + freshInfo.name() + " (" + retransformedCount + " class"
                    + (retransformedCount == 1 ? "" : "es") + " retransformed live!)";
            } else if (freshInfo.hasMixins()) {
                summary = "Hot-swapped " + freshInfo.name() + " (" + freshInfo.mixins().size() + " mixin config(s) armed live!)";
            } else {
                summary = freshInfo.name() + " active!"
                    + (newlyAddedKeys.isEmpty() ? "" : " (+" + newlyAddedKeys.size() + " keybind)");
            }
            log(LogLevel.SUCCESS, summary);
            return new InjectionResult(true, summary, needsWorldReload, false, retransformedCount);

        } catch (Throwable t) {
            rollbackFailedLoad(mod.id(), mod.name(), classLoader, createdEntrypoints, keybindSnapshot);
            Throwable root = t.getCause() != null ? t.getCause() : t;
            String errMsg = "Sandbox rolled back " + mod.name() + ": "
                + root.getClass().getSimpleName() + ": " + root.getMessage();
            log(LogLevel.ERROR, errMsg);
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            LOGGER.error("Rollback stacktrace for {}:\n{}", mod.id(), sw);
            return new InjectionResult(false, errMsg, false, false, 0);
        }
    }

    /**
     * Schedules a client-thread refresh that reflectively clears client.inGameHud.getDebugHud()
     * so F3 and HUD mods (Better Vanilla F3, AppleSkin, etc.) redraw immediately in-game.
     */
    private void refreshHudAndDebugCaches() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null) {
            return;
        }
        client.execute(() -> {
            try {
                if (client.inGameHud == null) {
                    return;
                }
                Object debugHud = client.inGameHud.getDebugHud();
                if (debugHud != null) {
                    for (Method m : debugHud.getClass().getMethods()) {
                        if ("clear".equals(m.getName()) && m.getParameterCount() == 0) {
                            m.setAccessible(true);
                            m.invoke(debugHud);
                            log(LogLevel.INFO, "Refreshed InGameHud & DebugHud (F3) caches live.");
                            return;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        });
    }

    private <T> Object instantiateEntrypoint(
        ClassLoader loader,
        ModContainer modContainer,
        ScannedModInfo.EntrypointSpec spec,
        Class<T> targetInterface
    ) throws Exception {
        if (spec.isKotlin()) {
            Object adapted = tryCreateViaKotlinAdapter(loader, modContainer, spec.value(), targetInterface);
            if (adapted != null) {
                return adapted;
            }
        }

        String className = spec.value().contains("::")
            ? spec.value().substring(0, spec.value().indexOf("::"))
            : spec.value();
        Class<?> clazz = Class.forName(className, true, loader);

        try {
            Field instanceField = clazz.getField("INSTANCE");
            Object singleton = instanceField.get(null);
            if (singleton != null) {
                return singleton;
            }
        } catch (NoSuchFieldException ignored) {}

        var ctor = clazz.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    private <T> Object tryCreateViaKotlinAdapter(
        ClassLoader loader,
        ModContainer modContainer,
        String value,
        Class<T> targetInterface
    ) {
        Class<?> adapterClass = resolveKotlinAdapterClass(loader);
        if (adapterClass == null) {
            return null;
        }
        try {
            var ctor = adapterClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object adapter = ctor.newInstance();
            Method createMethod = adapterClass.getMethod("create", ModContainer.class, String.class, Class.class);
            Object result = createMethod.invoke(adapter, modContainer, value, targetInterface);
            if (result != null) {
                log(LogLevel.INFO, "Initialized Kotlin entrypoint '" + value + "' via " + adapterClass.getSimpleName() + ".");
            }
            return result;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log(LogLevel.WARN, "KotlinAdapter#create fallback for " + value + ": " + cause.getMessage());
            return null;
        }
    }

    private static Class<?> resolveKotlinAdapterClass(ClassLoader loader) {
        for (String name : KOTLIN_ADAPTER_CLASSES) {
            try {
                return Class.forName(name, true, loader);
            } catch (ClassNotFoundException ignored) {}
            try {
                return Class.forName(name, true, Thread.currentThread().getContextClassLoader());
            } catch (ClassNotFoundException ignored) {}
        }
        return null;
    }

    private void routeToStandardMods(ScannedModInfo mod, String pendingLabel) {
        try {
            if (mod.jarPath() != null && Files.isRegularFile(mod.jarPath())) {
                Path parent = mod.jarPath().getParent();
                if (parent == null || !parent.toAbsolutePath().normalize().equals(standardModsDir.toAbsolutePath().normalize())) {
                    Path target = standardModsDir.resolve(mod.jarPath().getFileName());
                    Files.move(mod.jarPath(), target, StandardCopyOption.REPLACE_EXISTING);
                    lastDirectoryChangeMs = System.currentTimeMillis();
                }
            }
        } catch (IOException e) {
            log(LogLevel.WARN, "Could not move " + mod.fileName() + " to /mods: " + e.getMessage());
        }
        pendingRestartMods.add(pendingLabel);
    }

    public synchronized InjectionResult unloadHotMod(String modId) {
        LoadedHotMod loaded = activeHotMods.remove(modId);
        if (loaded == null) {
            return new InjectionResult(false, "Mod is not currently active.", false, false);
        }

        log(LogLevel.INFO, "Unloading " + loaded.info().name() + " (" + modId + ")...");

        for (Object instance : loaded.entrypointInstances()) {
            try {
                invokeMethodIfPresent(instance, "onShutdown");
            } catch (Throwable t) {
                log(LogLevel.WARN, "onShutdown() error in " + modId + ": " + t.getMessage());
            }
        }

        int restored = mixinInjector.unloadMixins(modId);
        RuntimeKeybindBridge.unregisterKeybindings(loaded.registeredKeyBindings());

        try {
            loaded.classLoader().close();
        } catch (IOException e) {
            log(LogLevel.WARN, "Error closing URLClassLoader for " + modId + ": " + e.getMessage());
        }

        if (pendingWorldReloadMod != null && modId.equals(pendingWorldReloadMod.id())) {
            pendingWorldReloadMod = null;
        }

        if (restored > 0) {
            refreshHudAndDebugCaches();
        }

        System.gc();
        String msg = restored > 0
            ? "Unloaded " + loaded.info().name() + " (" + restored + " class" + (restored == 1 ? "" : "es") + " restored to vanilla!)"
            : "Unloaded " + loaded.info().name() + " cleanly.";
        log(LogLevel.SUCCESS, msg);
        return new InjectionResult(true, msg, false, false, restored);
    }

    public InjectionResult toggleHotMod(ScannedModInfo mod) {
        if (isHotModLoaded(mod.id())) {
            return unloadHotMod(mod.id());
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
            if ("modswitcher".equalsIgnoreCase(mod.id()) || "aetherloader".equalsIgnoreCase(mod.id())) {
                continue;
            }
            if (mod.enabled() != enable) {
                if (toggleStandardMod(mod)) {
                    changed++;
                }
            }
        }
        return changed;
    }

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
            boolean standardModeMixin = preScan.hasMixins() && ZeroFlagAgentAttacher.isStandardFallbackMode();
            boolean routeToStandard = !toHotMods
                || preScan.compatibility() == ModCompatibility.RESTART_REQUIRED
                || standardModeMixin;

            Path destDir = routeToStandard ? standardModsDir : hotModsDir;
            Path destFile = destDir.resolve(fileName);
            Files.copy(sourceJar, destFile, StandardCopyOption.REPLACE_EXISTING);
            lastDirectoryChangeMs = System.currentTimeMillis();

            ScannedModInfo imported = ModMetadataAnalyzer.analyze(destFile);
            if (standardModeMixin) {
                pendingRestartMods.add(imported.name() + " [Mixin]");
                String msg = "Standard Mode: placed " + imported.name() + " in /mods. Click Clean Exit to apply.";
                log(LogLevel.WARN, msg);
                return new InjectionResult(true, msg, false, true);
            }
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

    public boolean triggerSingleplayerRejoin(MinecraftClient client) {
        return WorldReloadBridge.saveInjectAndRejoin(client, this, pendingWorldReloadMod);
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
        String modId,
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
            mixinInjector.unloadMixins(modId);
        } catch (Throwable ignored) {}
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
        }, "ModSwitcher-DirWatcher");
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
