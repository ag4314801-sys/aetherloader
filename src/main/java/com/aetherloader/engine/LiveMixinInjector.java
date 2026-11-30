package com.aetherloader.engine;

import com.aetherloader.agent.ZeroFlagAgentAttacher;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Live SpongePowered Mixin weaver and JVM class retransformer for ModSwitcher 1.2.1.
 *
 * - Recursively extracts & loads nested Jar-in-Jar (META-INF/jars/*.jar) libraries into KnotClassLoader.
 * - Unlocks SpongePowered Mixin's frozen post-startup MixinProcessor (lock / locked -> false).
 * - Invokes onLoad(IMixinService, name, Phase.DEFAULT) on both Config and MixinConfig so
 *   ReferenceMapper loads *-refmap.json from KnotClassLoader and populates Intermediary targets.
 * - Directly promotes newly prepared MixinConfig instances into MixinProcessor.configs and
 *   includes a direct MixinProcessor#applyMixins(env, name, classNode) fallback if transformClassBytes
 *   skips post-startup weaving.
 * - Runs LiveMixinTrampolineRewriter so added handler$ methods and fields bypass JVM retransformClasses
 *   schema-change restrictions cleanly with zero heap bloat for unrelated classes.
 */
public final class LiveMixinInjector {

    private static final Logger LOGGER = LoggerFactory.getLogger("ModSwitcher");
    private static final Pattern INTERNAL_CLASS_PATTERN =
        Pattern.compile("(net/minecraft/[A-Za-z0-9_$/]+|com/mojang/[A-Za-z0-9_$/]+)");

    public record MixinInjectionHandle(
        String modId,
        List<String> configNames,
        List<Class<?>> retransformedClasses,
        int retransformedCount,
        int mutatedBytecodeCount
    ) {}

    private final RuntimeModEngine engine;
    private final Path trampolineDir;
    private final Path nestedLibsDir;
    private final Set<Path> classpathAddedJars = ConcurrentHashMap.newKeySet();
    private final Map<String, MixinInjectionHandle> activeMixinHandles = new ConcurrentHashMap<>();
    private final Map<String, byte[]> pristineClassBytes = new ConcurrentHashMap<>();
    private final Set<String> restoreVanillaInternalNames = ConcurrentHashMap.newKeySet();
    private final Set<String> liveWeaveInternalNames = ConcurrentHashMap.newKeySet();
    private final AtomicInteger lastBatchMutatedCount = new AtomicInteger(0);
    private volatile boolean transformerInstalled = false;

    public LiveMixinInjector(RuntimeModEngine engine) {
        this.engine = engine;
        Path modSwitcherDir = FabricLoader.getInstance().getGameDir().resolve("modswitcher");
        this.trampolineDir = modSwitcherDir.resolve("trampolines");
        this.nestedLibsDir = modSwitcherDir.resolve("nested-libs");
    }

    /**
     * Appends {@code jarPath} onto Fabric's active FabricLauncherBase / KnotClassLoader,
     * then extracts any nested Jar-in-Jar entries (META-INF/jars/*.jar) into
     * .minecraft/modswitcher/nested-libs/ and recursively adds each extracted JAR.
     */
    public boolean addJarToFabricClasspath(Path jarPath) {
        if (jarPath == null || !Files.isRegularFile(jarPath)) {
            return false;
        }
        Path normalized = jarPath.toAbsolutePath().normalize();
        boolean added;

        if (classpathAddedJars.add(normalized)) {
            added = appendSingleJarToClasspath(normalized);
            extractAndLoadNestedJars(normalized);
        } else {
            added = true;
        }
        return added;
    }

    private boolean appendSingleJarToClasspath(Path jarPath) {
        try {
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

    private void extractAndLoadNestedJars(Path jarPath) {
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            List<Path> extractedNested = new ArrayList<>();

            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String entryName = entry.getName();
                if (!entryName.startsWith("META-INF/jars/") || !entryName.endsWith(".jar")) {
                    continue;
                }

                String nestedFileName = entryName.substring("META-INF/jars/".length()).replace('/', '_');
                if (nestedFileName.isBlank()) {
                    continue;
                }

                Files.createDirectories(nestedLibsDir);
                Path dest = nestedLibsDir.resolve(nestedFileName);
                long expectedSize = entry.getSize();
                boolean needsExtract = !Files.isRegularFile(dest)
                    || (expectedSize >= 0 && Files.size(dest) != expectedSize);

                if (needsExtract) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                extractedNested.add(dest);
            }

            for (Path nestedJar : extractedNested) {
                if (addJarToFabricClasspath(nestedJar)) {
                    engine.log(RuntimeModEngine.LogLevel.INFO,
                        "Loaded nested Jar-in-Jar library: " + nestedJar.getFileName());
                }
            }
        } catch (IOException e) {
            LOGGER.debug("[ModSwitcher] Nested JAR scan skipped for {}: {}", jarPath.getFileName(), e.getMessage());
        }
    }

    public MixinInjectionHandle injectMixins(ScannedModInfo mod) {
        if (mod.mixins().isEmpty()) {
            return new MixinInjectionHandle(mod.id(), Collections.emptyList(), Collections.emptyList(), 0, 0);
        }

        Instrumentation inst = ZeroFlagAgentAttacher.getInstrumentation();
        if (inst == null) {
            engine.log(RuntimeModEngine.LogLevel.WARN,
                "Instrumentation unavailable; Mixin configs for " + mod.name() + " could not be retransformed live.");
            return new MixinInjectionHandle(mod.id(), Collections.emptyList(), Collections.emptyList(), 0, 0);
        }

        ensureTransformerInstalled(inst);
        addJarToFabricClasspath(mod.jarPath());

        List<String> registeredConfigs = new ArrayList<>();
        Set<String> candidateTargets = new LinkedHashSet<>();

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

        // Bind IMixinService & ReferenceMapper in DEFAULT phase, unlock MixinProcessor, and harvest Intermediary targets
        Set<String> resolvedFromConfigs = forceMixinProcessorActivateConfigs(new HashSet<>(registeredConfigs));
        engine.log(RuntimeModEngine.LogLevel.INFO,
            "Resolved Mixin targets for " + mod.name() + ": " + resolvedFromConfigs);
        candidateTargets.addAll(resolvedFromConfigs);

        for (String dotted : candidateTargets) {
            resetStaleClassInfo(dotted.replace('.', '/'), dotted);
        }

        List<Class<?>> toRetransform = matchLoadedModifiableClasses(inst, candidateTargets);
        List<Class<?>> retransformed = new ArrayList<>();
        lastBatchMutatedCount.set(0);

        if (!toRetransform.isEmpty()) {
            for (Class<?> clazz : toRetransform) {
                String internalName = clazz.getName().replace('.', '/');
                restoreVanillaInternalNames.remove(internalName);
                liveWeaveInternalNames.add(internalName);
            }
            try {
                for (Class<?> clazz : toRetransform) {
                    try {
                        inst.retransformClasses(clazz);
                        retransformed.add(clazz);
                    } catch (Throwable perClassErr) {
                        engine.log(RuntimeModEngine.LogLevel.ERROR,
                            "Retransform failed for " + clazz.getSimpleName() + ": "
                                + perClassErr.getClass().getSimpleName() + ": " + perClassErr.getMessage());
                    }
                }
            } finally {
                for (Class<?> clazz : toRetransform) {
                    liveWeaveInternalNames.remove(clazz.getName().replace('.', '/'));
                }
            }
        }

        int mutated = lastBatchMutatedCount.get();
        if (!retransformed.isEmpty()) {
            engine.log(RuntimeModEngine.LogLevel.SUCCESS,
                "Retransformed " + retransformed.size() + " class(es) for " + mod.name()
                    + " (" + mutated + " bytecode-patched live).");
        }

        MixinInjectionHandle handle = new MixinInjectionHandle(
            mod.id(),
            List.copyOf(registeredConfigs),
            List.copyOf(retransformed),
            retransformed.size(),
            mutated
        );
        activeMixinHandles.put(mod.id(), handle);
        return handle;
    }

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
                pristineClassBytes.remove(internalName);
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
            final LiveMixinInjector self = this;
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

                    // Strict fast-path exit: ZERO clones or allocations for unrelated classes
                    boolean restoring = restoreVanillaInternalNames.contains(className);
                    boolean weaving = liveWeaveInternalNames.contains(className);
                    if (!restoring && !weaving) {
                        return null;
                    }

                    if (restoring) {
                        byte[] pristine = pristineClassBytes.get(className);
                        return pristine != null ? pristine : null;
                    }

                    // Snapshot pristine original bytes ONLY for actively targeted classes
                    byte[] pristine = pristineClassBytes.computeIfAbsent(className, k -> classfileBuffer.clone());

                    try {
                        MixinEnvironment env = MixinEnvironment.getEnvironment(MixinEnvironment.Phase.DEFAULT);
                        Object activeTransformer = env.getActiveTransformer();
                        if (activeTransformer == null) {
                            activeTransformer = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
                        }
                        if (!(activeTransformer instanceof IMixinTransformer mixinTransformer)) {
                            return null;
                        }

                        String dotted = className.replace('/', '.');
                        byte[] transformed = mixinTransformer.transformClassBytes(dotted, dotted, classfileBuffer);
                        boolean changed = isBytecodeMutated(classfileBuffer, transformed);

                        // Fallback 1: reset stale ClassInfo and call internal transformClass(env, dotted, bytes)
                        if (!changed) {
                            resetStaleClassInfo(className, dotted);
                            byte[] retry = invokeInternalTransformClass(activeTransformer, env, dotted, classfileBuffer);
                            if (isBytecodeMutated(classfileBuffer, retry)) {
                                transformed = retry;
                                changed = true;
                            }
                        }

                        // Fallback 2: directly invoke MixinProcessor#applyMixins(env, dotted, ClassNode)
                        if (!changed) {
                            resetStaleClassInfo(className, dotted);
                            byte[] applied = invokeProcessorApplyMixins(activeTransformer, env, dotted, classfileBuffer);
                            if (isBytecodeMutated(classfileBuffer, applied)) {
                                transformed = applied;
                                changed = true;
                            }
                        }

                        String simple = className.contains("/")
                            ? className.substring(className.lastIndexOf('/') + 1)
                            : className;

                        if (!changed) {
                            engine.log(RuntimeModEngine.LogLevel.INFO,
                                "Retransformed " + simple + " (no Mixin delta: " + classfileBuffer.length + " B)");
                            return null;
                        }

                        // Bypass JVM retransformClasses schema-change limit via ASM trampoline extraction
                        LiveMixinTrampolineRewriter.RewriteResult rewritten =
                            LiveMixinTrampolineRewriter.rewriteIfSchemaChanged(
                                pristine,
                                transformed,
                                loader,
                                trampolineDir,
                                self,
                                engine
                            );

                        byte[] finalBytes = rewritten.retransformedTargetBytes();
                        lastBatchMutatedCount.incrementAndGet();
                        int delta = finalBytes.length - classfileBuffer.length;
                        engine.log(RuntimeModEngine.LogLevel.SUCCESS,
                            "Weaved Mixin into " + simple + " (" + classfileBuffer.length
                                + " -> " + finalBytes.length + " B, " + (delta >= 0 ? "+" : "") + delta + " B"
                                + (rewritten.trampolineClassName() != null
                                    ? ", trampoline +" + rewritten.movedMethods() + "m/" + rewritten.movedFields() + "f"
                                    : "")
                                + ")");
                        return finalBytes;
                    } catch (Throwable t) {
                        engine.log(RuntimeModEngine.LogLevel.ERROR,
                            "Mixin transform error on " + className + ": "
                                + t.getClass().getSimpleName() + ": " + t.getMessage());
                        LOGGER.warn("[ModSwitcher] Mixin transform failed for {}", className, t);
                        return null;
                    }
                }
            }, true);
            transformerInstalled = true;
        }
    }

    private static boolean isBytecodeMutated(byte[] original, byte[] transformed) {
        if (transformed == null || transformed == original) {
            return false;
        }
        return transformed.length != original.length || !Arrays.equals(original, transformed);
    }

    private static void resetStaleClassInfo(String internalName, String dottedName) {
        try {
            Class<?> classInfoClass = Class.forName("org.spongepowered.asm.mixin.transformer.ClassInfo");
            try {
                Method fromCache = classInfoClass.getDeclaredMethod("fromCache", String.class);
                fromCache.setAccessible(true);
                Object ci = fromCache.invoke(null, internalName);
                if (ci == null) {
                    ci = fromCache.invoke(null, dottedName);
                }
                if (ci != null) {
                    Method reset = findDeclaredMethod(ci.getClass(), "reset");
                    if (reset != null) {
                        reset.setAccessible(true);
                        reset.invoke(ci);
                    }
                }
            } catch (Throwable ignored) {}

            Field cacheField = findDeclaredField(classInfoClass, "cache");
            if (cacheField != null) {
                cacheField.setAccessible(true);
                Object cacheObj = cacheField.get(null);
                if (cacheObj instanceof Map<?, ?> map) {
                    map.remove(internalName);
                    map.remove(dottedName);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static byte[] invokeInternalTransformClass(
        Object transformer,
        MixinEnvironment env,
        String dottedName,
        byte[] classfileBuffer
    ) {
        try {
            Method m = findDeclaredMethod(transformer.getClass(), "transformClass",
                MixinEnvironment.class, String.class, byte[].class);
            if (m != null) {
                m.setAccessible(true);
                Object res = m.invoke(transformer, env, dottedName, classfileBuffer);
                if (res instanceof byte[] bytes) {
                    return bytes;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Direct fallback invoking MixinProcessor#applyMixins(MixinEnvironment, String, ClassNode)
     * in case MixinTransformer's outer wrapper skips post-startup transformations.
     */
    private static byte[] invokeProcessorApplyMixins(
        Object transformer,
        MixinEnvironment env,
        String dottedName,
        byte[] classfileBuffer
    ) {
        try {
            Field procField = findDeclaredField(transformer.getClass(), "processor");
            if (procField == null) {
                return null;
            }
            procField.setAccessible(true);
            Object processor = procField.get(transformer);
            if (processor == null) {
                return null;
            }
            unlockMixinProcessor(processor);

            Method applyMixins = findDeclaredMethod(processor.getClass(), "applyMixins",
                MixinEnvironment.class, String.class, ClassNode.class);
            if (applyMixins == null) {
                return null;
            }
            applyMixins.setAccessible(true);

            ClassNode node = new ClassNode();
            new ClassReader(classfileBuffer).accept(node, 0);
            Object applied = applyMixins.invoke(processor, env, dottedName, node);
            if (Boolean.TRUE.equals(applied)) {
                ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
                node.accept(cw);
                return cw.toByteArray();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @SuppressWarnings("unchecked")
    private Set<String> forceMixinProcessorActivateConfigs(Set<String> targetConfigNames) {
        Set<String> resolvedTargets = new LinkedHashSet<>();
        try {
            MixinEnvironment defaultEnv = MixinEnvironment.getEnvironment(MixinEnvironment.Phase.DEFAULT);
            Object service = Class.forName("org.spongepowered.asm.service.MixinService")
                .getMethod("getService").invoke(null);

            Object transformer = defaultEnv.getActiveTransformer();
            if (transformer == null) {
                transformer = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
            }
            if (transformer == null) {
                return resolvedTargets;
            }

            Field procField = findDeclaredField(transformer.getClass(), "processor");
            if (procField == null) {
                return resolvedTargets;
            }
            procField.setAccessible(true);
            Object processor = procField.get(transformer);
            if (processor == null) {
                return resolvedTargets;
            }

            Field extField = findDeclaredField(processor.getClass(), "extensions");
            Object extensions = null;
            if (extField != null) {
                extField.setAccessible(true);
                extensions = extField.get(processor);
            }

            // 1. Unlock SpongePowered Mixin's frozen post-startup MixinProcessor (lock / locked -> false)
            unlockMixinProcessor(processor);

            // 2. Initialize every matching Config & inner MixinConfig via onLoad(IMixinService, String, MixinEnvironment)
            List<Object> preparedInnerConfigs = new ArrayList<>();
            Set<Config> globalConfigs = Mixins.getConfigs();
            if (globalConfigs != null) {
                for (Config cfg : globalConfigs) {
                    String name = cfg.getName();
                    if (name == null || !targetConfigNames.contains(name)) {
                        continue;
                    }
                    invokeConfigOnLoad(cfg, service, name, defaultEnv);
                    Object innerMixinConfig = cfg.getConfig();
                    if (innerMixinConfig != null) {
                        invokeConfigOnLoad(innerMixinConfig, service, name, defaultEnv);
                        alignConfigEnvironment(innerMixinConfig, defaultEnv);
                        invokeConfigLifecycle(innerMixinConfig, extensions);
                        collectTargetsFromMixinConfig(innerMixinConfig, resolvedTargets);
                        preparedInnerConfigs.add(innerMixinConfig);
                    }
                }
            }

            // 3. Run selectConfigs and prepareConfigs on MixinProcessor for DEFAULT phase
            for (Method m : processor.getClass().getDeclaredMethods()) {
                if ("selectConfigs".equals(m.getName()) && m.getParameterCount() == 1) {
                    m.setAccessible(true);
                    m.invoke(processor, defaultEnv);
                }
            }
            for (Method m : processor.getClass().getDeclaredMethods()) {
                if ("prepareConfigs".equals(m.getName())) {
                    m.setAccessible(true);
                    if (m.getParameterCount() == 2 && extensions != null) {
                        m.invoke(processor, defaultEnv, extensions);
                    } else if (m.getParameterCount() == 1) {
                        m.invoke(processor, defaultEnv);
                    }
                }
            }

            // 4. Promote pendingConfigs -> active configs and guarantee all prepared inner MixinConfigs are active
            Field pendingField = findDeclaredField(processor.getClass(), "pendingConfigs");
            Field activeField = findDeclaredField(processor.getClass(), "configs");
            if (activeField != null) {
                activeField.setAccessible(true);
                Object activeObj = activeField.get(processor);
                if (activeObj instanceof Collection<?> activeCol) {
                    Collection<Object> activeMutable = (Collection<Object>) activeCol;

                    if (pendingField != null) {
                        pendingField.setAccessible(true);
                        Object pendingObj = pendingField.get(processor);
                        if (pendingObj instanceof Collection<?> pendingCol) {
                            Iterator<?> it = pendingCol.iterator();
                            while (it.hasNext()) {
                                Object mc = it.next();
                                String cfgName = extractConfigName(mc);
                                if (cfgName != null && targetConfigNames.contains(cfgName)) {
                                    alignConfigEnvironment(mc, defaultEnv);
                                    invokeConfigLifecycle(mc, extensions);
                                    collectTargetsFromMixinConfig(mc, resolvedTargets);
                                    it.remove();
                                    if (!activeMutable.contains(mc)) {
                                        activeMutable.add(mc);
                                    }
                                    engine.log(RuntimeModEngine.LogLevel.INFO,
                                        "Activated MixinConfig '" + cfgName + "' with Intermediary refmap.");
                                }
                            }
                        }
                    }

                    for (Object mc : preparedInnerConfigs) {
                        collectTargetsFromMixinConfig(mc, resolvedTargets);
                        if (!activeMutable.contains(mc)) {
                            activeMutable.add(mc);
                            engine.log(RuntimeModEngine.LogLevel.INFO,
                                "Registered MixinConfig '" + extractConfigName(mc) + "' into MixinProcessor.configs.");
                        }
                    }
                }
            }
        } catch (Throwable t) {
            engine.log(RuntimeModEngine.LogLevel.WARN, "MixinConfig refmap bind note: " + t.getMessage());
        }
        return resolvedTargets;
    }

    private static void unlockMixinProcessor(Object processor) {
        if (processor == null) {
            return;
        }
        Class<?> cur = processor.getClass();
        while (cur != null) {
            for (Field f : cur.getDeclaredFields()) {
                String fname = f.getName().toLowerCase();
                if ((f.getType() == boolean.class || f.getType() == Boolean.class)
                    && (fname.equals("lock") || fname.equals("locked") || fname.contains("lock"))) {
                    try {
                        f.setAccessible(true);
                        f.set(processor, false);
                    } catch (Throwable ignored) {}
                }
            }
            cur = cur.getSuperclass();
        }
    }

    private static void alignConfigEnvironment(Object mixinConfig, MixinEnvironment targetEnv) {
        if (mixinConfig == null || targetEnv == null) {
            return;
        }
        try {
            Field envField = findDeclaredField(mixinConfig.getClass(), "env");
            if (envField != null) {
                envField.setAccessible(true);
                envField.set(mixinConfig, targetEnv);
            }
        } catch (Throwable ignored) {}
    }

    private static void invokeConfigOnLoad(Object targetObj, Object service, String name, MixinEnvironment env) {
        if (targetObj == null) {
            return;
        }
        Class<?> cur = targetObj.getClass();
        while (cur != null) {
            for (Method m : cur.getDeclaredMethods()) {
                if ("onLoad".equals(m.getName()) && m.getParameterCount() == 3) {
                    try {
                        m.setAccessible(true);
                        m.invoke(targetObj, service, name, env);
                        return;
                    } catch (Throwable ignored) {}
                }
            }
            cur = cur.getSuperclass();
        }
    }

    private static void collectTargetsFromMixinConfig(Object mixinConfig, Set<String> out) {
        if (mixinConfig == null) {
            return;
        }
        try {
            Field mappingField = findDeclaredField(mixinConfig.getClass(), "mixinMapping");
            if (mappingField != null) {
                mappingField.setAccessible(true);
                Object mapObj = mappingField.get(mixinConfig);
                if (mapObj instanceof Map<?, ?> map) {
                    for (Object key : map.keySet()) {
                        if (key instanceof String internalTarget && !internalTarget.isBlank()) {
                            out.add(internalTarget.replace('/', '.'));
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void invokeConfigLifecycle(Object mixinConfig, Object extensions) {
        if (mixinConfig == null) {
            return;
        }
        try {
            Method onSelect = findDeclaredMethod(mixinConfig.getClass(), "onSelect");
            if (onSelect != null) {
                onSelect.setAccessible(true);
                onSelect.invoke(mixinConfig);
            }
        } catch (Throwable ignored) {}

        try {
            for (Method m : mixinConfig.getClass().getDeclaredMethods()) {
                if ("prepare".equals(m.getName())) {
                    m.setAccessible(true);
                    if (m.getParameterCount() == 1 && extensions != null) {
                        m.invoke(mixinConfig, extensions);
                        break;
                    } else if (m.getParameterCount() == 0) {
                        m.invoke(mixinConfig);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            Method postInit = findDeclaredMethod(mixinConfig.getClass(), "postInitialise");
            if (postInit != null) {
                postInit.setAccessible(true);
                postInit.invoke(mixinConfig);
            }
        } catch (Throwable ignored) {}
    }

    private void removeConfigsFromMixinProcessor(Set<String> configNames) {
        if (configNames.isEmpty()) {
            return;
        }
        try {
            Set<Config> globalConfigs = Mixins.getConfigs();
            if (globalConfigs != null) {
                globalConfigs.removeIf(cfg -> configNames.contains(cfg.getName()));
            }
        } catch (Throwable ignored) {}

        try {
            MixinEnvironment defaultEnv = MixinEnvironment.getEnvironment(MixinEnvironment.Phase.DEFAULT);
            Object transformer = defaultEnv.getActiveTransformer();
            if (transformer == null) {
                transformer = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
            }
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
                JsonElement parsed = JsonParser.parseReader(r);
                if (parsed == null || !parsed.isJsonObject()) {
                    return targets;
                }
                root = parsed.getAsJsonObject();
            }

            String pkg = root.has("package") && root.get("package").isJsonPrimitive()
                ? root.get("package").getAsString().replace('.', '/')
                : "";

            List<String> explicitTargets = new ArrayList<>();
            collectStringArray(root, "target", explicitTargets);
            collectStringArray(root, "targets", explicitTargets);
            for (String t : explicitTargets) {
                targets.add(t.replace('/', '.'));
            }

            List<String> mixinClasses = new ArrayList<>();
            collectStringArray(root, "mixins", mixinClasses);
            collectStringArray(root, "client", mixinClasses);

            if (root.has("refmap") && root.get("refmap").isJsonPrimitive()) {
                String refmapName = root.get("refmap").getAsString();
                ZipEntry refEntry = zip.getEntry(refmapName);
                if (refEntry != null) {
                    try (InputStream in = zip.getInputStream(refEntry);
                         InputStreamReader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                        JsonElement refEl = JsonParser.parseReader(r);
                        if (refEl != null && refEl.isJsonObject()) {
                            collectTargetsFromRefmap(refEl.getAsJsonObject(), targets);
                        }
                    } catch (Exception ignored) {}
                }
            }

            for (String relMixin : mixinClasses) {
                String entryName = (pkg.isEmpty() ? "" : pkg + "/") + relMixin.replace('.', '/') + ".class";
                ZipEntry classEntry = zip.getEntry(entryName);
                if (classEntry == null) {
                    continue;
                }
                scanSingleMixinClassTargets(zip, classEntry, targets);
            }
        } catch (Exception e) {
            LOGGER.debug("[ModSwitcher] Target scan warning for {}: {}", mixinConfigName, e.getMessage());
        }
        return targets;
    }

    private static void scanSingleMixinClassTargets(ZipFile zip, ZipEntry classEntry, Set<String> out) {
        try (InputStream in = zip.getInputStream(classEntry)) {
            byte[] bytes = in.readNBytes(49152);
            String raw = new String(bytes, StandardCharsets.ISO_8859_1);
            Matcher matcher = INTERNAL_CLASS_PATTERN.matcher(raw);
            while (matcher.find()) {
                String candidate = matcher.group(1).replace('/', '.');
                if (!candidate.contains("$$")) {
                    out.add(candidate);
                }
            }
        } catch (IOException ignored) {}
    }

    private static void collectTargetsFromRefmap(JsonObject refJson, Set<String> out) {
        collectTargetsFromMappingObject(refJson.get("mappings"), out);
        JsonElement dataEl = refJson.get("data");
        if (dataEl != null && dataEl.isJsonObject()) {
            for (Map.Entry<String, JsonElement> nsEntry : dataEl.getAsJsonObject().entrySet()) {
                collectTargetsFromMappingObject(nsEntry.getValue(), out);
            }
        }
    }

    private static void collectTargetsFromMappingObject(JsonElement mappingsEl, Set<String> out) {
        if (mappingsEl == null || !mappingsEl.isJsonObject()) {
            return;
        }
        for (Map.Entry<String, JsonElement> mixinEntry : mappingsEl.getAsJsonObject().entrySet()) {
            if (!mixinEntry.getValue().isJsonObject()) {
                continue;
            }
            for (Map.Entry<String, JsonElement> ref : mixinEntry.getValue().getAsJsonObject().entrySet()) {
                if (!ref.getValue().isJsonPrimitive()) {
                    continue;
                }
                String mapped = ref.getValue().getAsString();
                Matcher m = INTERNAL_CLASS_PATTERN.matcher(mapped);
                while (m.find()) {
                    String cls = m.group(1).replace('/', '.');
                    if (!cls.contains("$$")) {
                        out.add(cls);
                    }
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
        JsonElement arrEl = obj.get(key);
        if (arrEl == null || !arrEl.isJsonArray()) {
            return;
        }
        JsonArray arr = arrEl.getAsJsonArray();
        for (JsonElement el : arr) {
            if (el != null && el.isJsonPrimitive()) {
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
