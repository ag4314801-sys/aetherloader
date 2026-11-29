package com.aetherloader.engine;

import com.aetherloader.agent.ZeroFlagAgentAttacher;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.transformer.Config;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Live SpongePowered Mixin weaver and JVM class retransformer for ModSwitcher 1.2.
 *
 * - Adds mod JARs to Fabric's active KnotClassLoader / FabricLauncherBase URL path.
 * - Registers .mixins.json configs via Mixins.addConfiguration(...) and forces the active
 *   IMixinTransformer / MixinProcessor to select & prepare them at runtime.
 * - Extracts target Minecraft/Fabric classes from .mixins.json + refmap + mixin bytecode,
 *   captures clean original vanilla bytes, and calls Instrumentation#retransformClasses(...).
 * - On Live Toggle OFF, removes the mod's MixinConfig(s) and retransforms the affected
 *   classes back to their clean unpatched vanilla bytecode.
 */
public final class LiveMixinInjector {

    private static final Logger LOGGER = LoggerFactory.getLogger("ModSwitcher");
    private static final Pattern INTERNAL_CLASS_PATTERN = Pattern.compile("(net/minecraft/[A-Za-z0-9_$/]+|com/mojang/[A-Za-z0-9_$/]+)");

    public record MixinInjectionHandle(
        String modId,
        List<String> configNames,
        List<Class<?>> retransformedClasses,
        int retransformedCount
    ) {}

    private final RuntimeModEngine engine;
    private final Map<String, MixinInjectionHandle> activeMixinHandles = new ConcurrentHashMap<>();
    private final Map<String, byte[]> pristineClassBytes = new ConcurrentHashMap<>();
    private final Set<String> restoreVanillaInternalNames = ConcurrentHashMap.newKeySet();
    private final Set<String> liveWeaveInternalNames = ConcurrentHashMap.newKeySet();
    private volatile boolean transformerInstalled = false;

    public LiveMixinInjector(RuntimeModEngine engine) {
        this.engine = engine;
    }

    /**
     * Appends a mod JAR onto Fabric's active KnotClassLoader / FabricLauncherBase classpath
     * so SpongePowered Mixin and Fabric entrypoints can resolve classes, .mixins.json, and refmaps.
     */
    public boolean addJarToFabricClasspath(Path jarPath) {
        try {
            // 1. Try FabricLauncherBase.getLauncher().addToClassPath(Path)
            try {
                Class<?> launcherBase = Class.forName("net.fabricmc.loader.impl.launch.FabricLauncherBase");
                Object launcher = launcherBase.getMethod("getLauncher").invoke(null);
                if (launcher != null) {
                    Method addPath = launcher.getClass().getMethod("addToClassPath", Path.class, String[].class);
                    addPath.invoke(launcher, jarPath, new String[0]);
                    return true;
                }
            } catch (Throwable ignored) {
                try {
                    Class<?> launcherBase = Class.forName("net.fabricmc.loader.impl.launch.FabricLauncherBase");
                    Object launcher = launcherBase.getMethod("getLauncher").invoke(null);
                    if (launcher != null) {
                        Method addPath = launcher.getClass().getMethod("addToClassPath", Path.class);
                        addPath.invoke(launcher, jarPath);
                        return true;
                    }
                } catch (Throwable ignored2) {}
            }

            // 2. Fallback: reflective addURL(URL) on KnotClassLoader / URLClassLoader
            URL jarUrl = jarPath.toUri().toURL();
            ClassLoader cl = Thread.currentThread().getContextClassLoader();
            while (cl != null) {
                for (String methodName : List.of("addUrlFwd", "addURL")) {
                    try {
                        Method m = findDeclaredMethod(cl.getClass(), methodName, URL.class);
                        if (m != null) {
                            m.setAccessible(true);
                            m.invoke(cl, jarUrl);
                            return true;
                        }
                    } catch (Throwable ignored) {}
                }
                cl = cl.getParent();
            }
        } catch (Throwable t) {
            engine.log(RuntimeModEngine.LogLevel.WARN,
                "Could not append " + jarPath.getFileName() + " to KnotClassLoader: " + t.getMessage());
        }
        return false;
    }

    /**
     * Registers all .mixins.json configs declared by {@code mod} and retransforms their
     * already-loaded Minecraft/Fabric target classes live.
     */
    public MixinInjectionHandle injectMixins(ScannedModInfo mod) {
        if (mod.mixins().isEmpty()) {
            return new MixinInjectionHandle(mod.id(), Collections.emptyList(), Collections.emptyList(), 0);
        }

        Instrumentation inst = ZeroFlagAgentAttacher.getInstrumentation();
        if (inst == null) {
            ZeroFlagAgentAttacher.ensureAttached(engine);
            inst = ZeroFlagAgentAttacher.getInstrumentation();
        }
        if (inst == null) {
            engine.log(RuntimeModEngine.LogLevel.WARN,
                "Instrumentation unavailable; Mixin configs for " + mod.name() + " could not be retransformed live.");
            return new MixinInjectionHandle(mod.id(), Collections.emptyList(), Collections.emptyList(), 0);
        }

        ensureTransformerInstalled(inst);
        addJarToFabricClasspath(mod.jarPath());

        List<String> registeredConfigs = new ArrayList<>();
        Set<String> candidateTargets = new LinkedHashSet<>();

        // 1. Parse each .mixins.json inside the JAR to collect target class names
        for (String configName : mod.mixins()) {
            candidateTargets.addAll(extractTargetClassesFromJar(mod.jarPath(), configName));
            try {
                Mixins.addConfiguration(configName);
                registeredConfigs.add(configName);
                engine.log(RuntimeModEngine.LogLevel.INFO,
                    "Registered Mixin config '" + configName + "' for " + mod.name());
            } catch (Throwable t) {
                engine.log(RuntimeModEngine.LogLevel.WARN,
                    "Mixins.addConfiguration failed for " + configName + ": " + t.getMessage());
            }
        }

        // 2. Force SpongePowered Mixin's active IMixinTransformer to select & prepare new configs
        forceMixinProcessorSelectConfigs();

        // 3. Match candidate target classes against currently loaded JVM classes
        List<Class<?>> toRetransform = matchLoadedModifiableClasses(inst, candidateTargets);
        List<Class<?>> retransformed = new ArrayList<>();

        if (!toRetransform.isEmpty()) {
            for (Class<?> clazz : toRetransform) {
                String internalName = clazz.getName().replace('.', '/');
                restoreVanillaInternalNames.remove(internalName);
                liveWeaveInternalNames.add(internalName);
            }
            try {
                Class<?>[] batch = toRetransform.toArray(new Class<?>[0]);
                inst.retransformClasses(batch);
                Collections.addAll(retransformed, batch);
                engine.log(RuntimeModEngine.LogLevel.SUCCESS,
                    "Retransformed " + retransformed.size() + " class(es) live for " + mod.name() + ".");
            } catch (Throwable t) {
                engine.log(RuntimeModEngine.LogLevel.WARN,
                    "Batch retransform failed for " + mod.name() + " (" + t.getMessage() + "); retrying per-class...");
                for (Class<?> clazz : toRetransform) {
                    try {
                        inst.retransformClasses(clazz);
                        retransformed.add(clazz);
                    } catch (Throwable perClassErr) {
                        engine.log(RuntimeModEngine.LogLevel.WARN,
                            "Skipped unmodifiable class " + clazz.getSimpleName() + ": " + perClassErr.getMessage());
                    }
                }
            } finally {
                for (Class<?> clazz : toRetransform) {
                    liveWeaveInternalNames.remove(clazz.getName().replace('.', '/'));
                }
            }
        }

        MixinInjectionHandle handle = new MixinInjectionHandle(
            mod.id(),
            List.copyOf(registeredConfigs),
            List.copyOf(retransformed),
            retransformed.size()
        );
        activeMixinHandles.put(mod.id(), handle);
        return handle;
    }

    /**
     * Live Toggle OFF: removes the mod's MixinConfig(s) from SpongePowered Mixin and
     * retransforms affected classes back to their clean unpatched vanilla bytecode.
     */
    public int unloadMixins(String modId) {
        MixinInjectionHandle handle = activeMixinHandles.remove(modId);
        if (handle == null) {
            return 0;
        }

        Set<String> cfgSet = new HashSet<>(handle.configNames());
        removeConfigsFromMixinProcessor(cfgSet);

        Instrumentation inst = ZeroFlagAgentAttacher.getInstrumentation();
        if (inst == null || handle.retransformedClasses().isEmpty()) {
            return 0;
        }

        List<Class<?>> restored = new ArrayList<>();
        for (Class<?> clazz : handle.retransformedClasses()) {
            if (!inst.isModifiableClass(clazz)) {
                continue;
            }
            String internalName = clazz.getName().replace('.', '/');
            restoreVanillaInternalNames.add(internalName);
            try {
                inst.retransformClasses(clazz);
                restored.add(clazz);
            } catch (Throwable t) {
                engine.log(RuntimeModEngine.LogLevel.WARN,
                    "Could not restore vanilla bytecode for " + clazz.getSimpleName() + ": " + t.getMessage());
            } finally {
                restoreVanillaInternalNames.remove(internalName);
            }
        }

        if (!restored.isEmpty()) {
            engine.log(RuntimeModEngine.LogLevel.SUCCESS,
                "Restored clean unpatched vanilla bytecode for " + restored.size() + " class(es) (" + modId + ").");
        }
        return restored.size();
    }

    private void ensureTransformerInstalled(Instrumentation inst) {
        if (transformerInstalled) {
            return;
        }
        synchronized (this) {
            if (transformerInstalled) {
                return;
            }
            inst.addTransformer(new ClassFileTransformer() {
                @Override
                public byte[] transform(
                    ClassLoader loader,
                    String className,
                    Class<?> classBeingRedefined,
                    ProtectionDomain protectionDomain,
                    byte[] classfileBuffer
                ) {
                    if (className == null || classfileBuffer == null) {
                        return null;
                    }
                    // Capture pristine pre-injection bytecode on first touch
                    pristineClassBytes.putIfAbsent(className, classfileBuffer.clone());

                    // Live Toggle OFF -> restore clean vanilla bytecode
                    if (restoreVanillaInternalNames.contains(className)) {
                        byte[] pristine = pristineClassBytes.get(className);
                        return pristine != null ? pristine : null;
                    }

                    // Live Toggle ON -> delegate through SpongePowered Mixin's active IMixinTransformer
                    if (liveWeaveInternalNames.contains(className)) {
                        try {
                            Object transformer = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
                            if (transformer instanceof IMixinTransformer mixinTransformer) {
                                String dotted = className.replace('/', '.');
                                byte[] transformed = mixinTransformer.transformClassBytes(dotted, dotted, classfileBuffer);
                                if (transformed != null) {
                                    return transformed;
                                }
                            }
                        } catch (Throwable t) {
                            LOGGER.warn("[ModSwitcher] Mixin transform failed for {}: {}", className, t.getMessage());
                        }
                    }
                    return null;
                }
            }, true);
            transformerInstalled = true;
        }
    }

    private void forceMixinProcessorSelectConfigs() {
        try {
            MixinEnvironment env = MixinEnvironment.getCurrentEnvironment();
            Object transformer = env.getActiveTransformer();
            if (transformer == null) {
                return;
            }
            Field procField = findDeclaredField(transformer.getClass(), "processor");
            if (procField == null) {
                return;
            }
            procField.setAccessible(true);
            Object processor = procField.get(transformer);
            if (processor == null) {
                return;
            }

            // Invoke selectConfigs(MixinEnvironment) and prepareConfigs(MixinEnvironment, Extensions)
            for (Method m : processor.getClass().getDeclaredMethods()) {
                if ("selectConfigs".equals(m.getName()) && m.getParameterCount() == 1) {
                    m.setAccessible(true);
                    m.invoke(processor, env);
                }
            }
            Field extField = findDeclaredField(processor.getClass(), "extensions");
            Object extensions = null;
            if (extField != null) {
                extField.setAccessible(true);
                extensions = extField.get(processor);
            }
            for (Method m : processor.getClass().getDeclaredMethods()) {
                if ("prepareConfigs".equals(m.getName())) {
                    m.setAccessible(true);
                    if (m.getParameterCount() == 2 && extensions != null) {
                        m.invoke(processor, env, extensions);
                    } else if (m.getParameterCount() == 1) {
                        m.invoke(processor, env);
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("[ModSwitcher] MixinProcessor refresh note: {}", t.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private void removeConfigsFromMixinProcessor(Set<String> configNames) {
        if (configNames.isEmpty()) {
            return;
        }
        try {
            // Remove from Mixins.getConfigs()
            Set<Config> globalConfigs = Mixins.getConfigs();
            if (globalConfigs != null) {
                globalConfigs.removeIf(cfg -> configNames.contains(cfg.getName()));
            }
        } catch (Throwable ignored) {}

        try {
            Object transformer = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
            if (transformer == null) {
                return;
            }
            Field procField = findDeclaredField(transformer.getClass(), "processor");
            if (procField == null) {
                return;
            }
            procField.setAccessible(true);
            Object processor = procField.get(transformer);
            if (processor == null) {
                return;
            }
            for (String fieldName : List.of("configs", "pendingConfigs")) {
                Field f = findDeclaredField(processor.getClass(), fieldName);
                if (f != null) {
                    f.setAccessible(true);
                    Object val = f.get(processor);
                    if (val instanceof Collection<?> col) {
                        Iterator<?> it = col.iterator();
                        while (it.hasNext()) {
                            Object item = it.next();
                            String name = extractConfigName(item);
                            if (name != null && configNames.contains(name)) {
                                it.remove();
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("[ModSwitcher] Config removal note: {}", t.getMessage());
        }
    }

    private static String extractConfigName(Object cfgObj) {
        if (cfgObj == null) {
            return null;
        }
        try {
            Method m = cfgObj.getClass().getMethod("getName");
            Object res = m.invoke(cfgObj);
            return res != null ? res.toString() : null;
        } catch (Throwable ignored) {
            return cfgObj.toString();
        }
    }

    /**
     * Parses a .mixins.json descriptor (package, mixins, client, refmap) and scans the
     * declared mixin .class entries for target Minecraft/Fabric class names.
     */
    private Set<String> extractTargetClassesFromJar(Path jarPath, String mixinConfigName) {
        Set<String> targets = new LinkedHashSet<>();
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            ZipEntry cfgEntry = zip.getEntry(mixinConfigName);
            if (cfgEntry == null) {
                return targets;
            }
            JsonObject root;
            try (InputStream in = zip.getInputStream(cfgEntry);
                 InputStreamReader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                root = JsonParser.parseReader(r).getAsJsonObject();
            }

            String pkg = root.has("package") ? root.get("package").getAsString().replace('.', '/') : "";
            List<String> mixinClasses = new ArrayList<>();
            collectStringArray(root, "mixins", mixinClasses);
            collectStringArray(root, "client", mixinClasses);

            // 1. Inspect refmap if present (maps mixin class -> intermediary target class names)
            if (root.has("refmap") && root.get("refmap").isJsonPrimitive()) {
                String refmapName = root.get("refmap").getAsString();
                ZipEntry refEntry = zip.getEntry(refmapName);
                if (refEntry != null) {
                    try (InputStream in = zip.getInputStream(refEntry);
                         InputStreamReader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                        JsonObject refJson = JsonParser.parseReader(r).getAsJsonObject();
                        collectTargetsFromRefmap(refJson, targets);
                    } catch (Exception ignored) {}
                }
            }

            // 2. Scan each declared mixin .class file's constant pool for net/minecraft/... targets
            for (String relMixin : mixinClasses) {
                String entryName = (pkg.isEmpty() ? "" : pkg + "/") + relMixin.replace('.', '/') + ".class";
                ZipEntry classEntry = zip.getEntry(entryName);
                if (classEntry == null) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(classEntry)) {
                    byte[] bytes = in.readNBytes(65536);
                    String raw = new String(bytes, StandardCharsets.ISO_8859_1);
                    Matcher matcher = INTERNAL_CLASS_PATTERN.matcher(raw);
                    while (matcher.find()) {
                        String candidate = matcher.group(1).replace('/', '.');
                        if (!candidate.contains("$$")) {
                            targets.add(candidate);
                        }
                    }
                } catch (IOException ignored) {}
            }
        } catch (Exception e) {
            LOGGER.debug("[ModSwitcher] Target scan warning for {}: {}", mixinConfigName, e.getMessage());
        }
        return targets;
    }

    private static void collectTargetsFromRefmap(JsonObject refJson, Set<String> out) {
        if (!refJson.has("mappings") || !refJson.get("mappings").isJsonObject()) {
            return;
        }
        JsonObject mappings = refJson.getAsJsonObject("mappings");
        for (Map.Entry<String, JsonElement> mixinEntry : mappings.entrySet()) {
            if (!mixinEntry.getValue().isJsonObject()) {
                continue;
            }
            for (Map.Entry<String, JsonElement> ref : mixinEntry.getValue().getAsJsonObject().entrySet()) {
                if (!ref.getValue().isJsonPrimitive()) {
                    continue;
                }
                String mapped = ref.getValue().getAsString();
                // Extract leading Lnet/minecraft/class_XXXX;
                if (mapped.startsWith("L") && mapped.contains(";")) {
                    String cls = mapped.substring(1, mapped.indexOf(';')).replace('/', '.');
                    out.add(cls);
                }
            }
        }
    }

    private static List<Class<?>> matchLoadedModifiableClasses(Instrumentation inst, Set<String> candidateNames) {
        if (candidateNames.isEmpty()) {
            return Collections.emptyList();
        }
        List<Class<?>> matched = new ArrayList<>();
        Class<?>[] loaded = inst.getAllLoadedClasses();
        for (Class<?> clazz : loaded) {
            if (clazz == null || clazz.isInterface() || clazz.isArray() || clazz.isPrimitive()) {
                continue;
            }
            String name = clazz.getName();
            if (candidateNames.contains(name) && inst.isModifiableClass(clazz)) {
                matched.add(clazz);
            }
        }
        return matched;
    }

    private static void collectStringArray(JsonObject obj, String key, List<String> out) {
        if (!obj.has(key) || !obj.get(key).isJsonArray()) {
            return;
        }
        JsonArray arr = obj.getAsJsonArray(key);
        for (JsonElement el : arr) {
            if (el.isJsonPrimitive()) {
                out.add(el.getAsString());
            }
        }
    }

    private static Field findDeclaredField(Class<?> clazz, String name) {
        Class<?> cur = clazz;
        while (cur != null) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static Method findDeclaredMethod(Class<?> clazz, String name, Class<?>... params) {
        Class<?> cur = clazz;
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }
}
