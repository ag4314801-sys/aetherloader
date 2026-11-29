package com.aetherloader.agent;

import com.aetherloader.engine.RuntimeModEngine;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * Automatically attaches JVM Instrumentation once at startup (never retries in any background loop
 * once attached or in STANDARD_FALLBACK):
 * 1. Prioritizes in-process ByteBuddyAgent.install() FIRST.
 * 2. Only falls back to spawning ProcessBuilder (ExternalAttachHelper) if ByteBuddyAgent.install()
 *    throws AND the OS is not Android.
 * 3. If both fail, enters STANDARD_FALLBACK cleanly.
 */
public final class ZeroFlagAgentAttacher {

    public enum AttachState {
        PENDING,
        ATTACHED,
        STANDARD_FALLBACK
    }

    public static final String STANDARD_MODE_BANNER =
        "Standard Mode (Add -javaagent or -XX:+EnableDynamicAgentLoading)";

    private static final Logger LOGGER = LoggerFactory.getLogger("ModSwitcher");

    private static volatile AttachState attachState = AttachState.PENDING;
    private static volatile boolean initialAttemptCompleted = false;
    private static volatile String lastFailureDetail = "";

    private ZeroFlagAgentAttacher() {}

    public static boolean isAndroid() {
        String vendor = System.getProperty("java.vendor", "").toLowerCase(Locale.ROOT);
        return vendor.contains("android") || new File("/system/build.prop").exists();
    }

    public static Instrumentation getInstrumentation() {
        if (LiveInstrumentAgent.INSTRUMENTATION != null) {
            attachState = AttachState.ATTACHED;
            return LiveInstrumentAgent.INSTRUMENTATION;
        }
        try {
            ClassLoader sys = ClassLoader.getSystemClassLoader();
            Class<?> agentClass = Class.forName("com.aetherloader.agent.LiveInstrumentAgent", false, sys);
            Field f = agentClass.getField("INSTRUMENTATION");
            Object val = f.get(null);
            if (val instanceof Instrumentation inst) {
                LiveInstrumentAgent.INSTRUMENTATION = inst;
                attachState = AttachState.ATTACHED;
                return inst;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static boolean isAttached() {
        return getInstrumentation() != null;
    }

    public static AttachState getAttachState() {
        if (getInstrumentation() != null) {
            return AttachState.ATTACHED;
        }
        return attachState;
    }

    public static boolean isStandardFallbackMode() {
        return getAttachState() == AttachState.STANDARD_FALLBACK;
    }

    public static String getAttachMode() {
        try {
            ClassLoader sys = ClassLoader.getSystemClassLoader();
            Class<?> agentClass = Class.forName("com.aetherloader.agent.LiveInstrumentAgent", false, sys);
            Object val = agentClass.getField("ATTACH_MODE").get(null);
            if (val instanceof String s && !s.isBlank() && !"UNATTACHED".equals(s)) {
                return s;
            }
        } catch (Throwable ignored) {}
        return LiveInstrumentAgent.ATTACH_MODE;
    }

    public static String getSidebarBadgeText() {
        return switch (getAttachState()) {
            case ATTACHED -> "Zero-Flag Agent ON";
            case STANDARD_FALLBACK -> "Standard Mode";
            case PENDING -> "Agent Pending";
        };
    }

    public static String getStatusBanner() {
        Instrumentation inst = getInstrumentation();
        if (inst != null) {
            return "ACTIVE - Zero-Flag Attach Ready (" + getAttachMode()
                + (inst.isRetransformClassesSupported() ? ", Retransform ON" : "") + ")";
        }
        if (attachState == AttachState.STANDARD_FALLBACK) {
            return STANDARD_MODE_BANNER;
        }
        return "Attaching zero-flag JVM agent...";
    }

    /**
     * Runs at most once automatically. Once ATTACHED or STANDARD_FALLBACK is reached,
     * subsequent automatic calls return immediately with zero overhead.
     */
    public static synchronized boolean ensureAttached(RuntimeModEngine engine) {
        if (isAttached()) {
            attachState = AttachState.ATTACHED;
            initialAttemptCompleted = true;
            return true;
        }
        if (initialAttemptCompleted || attachState == AttachState.STANDARD_FALLBACK) {
            return false;
        }
        return attemptAttachInternal(engine);
    }

    /**
     * Explicit user-triggered retry from Settings & Logs UI.
     */
    public static synchronized boolean retryAttach(RuntimeModEngine engine) {
        if (isAttached()) {
            attachState = AttachState.ATTACHED;
            return true;
        }
        initialAttemptCompleted = false;
        return attemptAttachInternal(engine);
    }

    private static boolean attemptAttachInternal(RuntimeModEngine engine) {
        attachState = AttachState.PENDING;

        // 1. Prioritize in-process ByteBuddyAgent.install() FIRST
        try {
            Instrumentation inst = ByteBuddyAgent.install();
            if (inst != null) {
                LiveInstrumentAgent.INSTRUMENTATION = inst;
                LiveInstrumentAgent.ATTACH_MODE = "BYTEBUDDY_IN_PROCESS";
                attachState = AttachState.ATTACHED;
                initialAttemptCompleted = true;
                log(engine, RuntimeModEngine.LogLevel.SUCCESS,
                    "JVM Instrumentation ACTIVE in-process via ByteBuddyAgent.install() (retransformClasses ready).");
                return true;
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            lastFailureDetail = "ByteBuddyAgent.install() failed: "
                + cause.getClass().getSimpleName() + ": " + cause.getMessage();
            log(engine, RuntimeModEngine.LogLevel.INFO, lastFailureDetail);
        }

        // 2. Skip external ProcessBuilder on Android
        if (isAndroid()) {
            return enterStandardFallback(engine, "Android JVM detected; skipped external ProcessBuilder attach");
        }

        // 3. Desktop fallback: generate runtime-agent.jar and attach via external Java subprocess
        Path workDir = FabricLoader.getInstance().getGameDir().resolve("modswitcher");
        Path agentJar = workDir.resolve("runtime-agent.jar");
        Path markerFile = workDir.resolve("agent-status.txt");

        try {
            Files.createDirectories(workDir);
            Files.deleteIfExists(markerFile);
            buildRuntimeAgentJar(agentJar);
            log(engine, RuntimeModEngine.LogLevel.INFO,
                "Generated runtime agent JAR at " + workDir.getFileName() + "/runtime-agent.jar");
        } catch (Exception e) {
            return enterStandardFallback(engine, "Failed to build runtime-agent.jar: " + e.getMessage());
        }

        if (spawnExternalAttachSubprocess(agentJar, markerFile, engine)) {
            attachState = AttachState.ATTACHED;
            initialAttemptCompleted = true;
            return true;
        }

        return enterStandardFallback(engine, lastFailureDetail);
    }

    private static boolean enterStandardFallback(RuntimeModEngine engine, String reason) {
        attachState = AttachState.STANDARD_FALLBACK;
        initialAttemptCompleted = true;
        lastFailureDetail = reason != null ? reason : "Restricted JVM blocked dynamic attach";
        log(engine, RuntimeModEngine.LogLevel.WARN,
            STANDARD_MODE_BANNER + " — Mixin mods will route cleanly to /mods with 1-click Clean Exit."
                + (lastFailureDetail.isBlank() ? "" : " (" + lastFailureDetail + ")"));
        return false;
    }

    private static boolean spawnExternalAttachSubprocess(Path agentJar, Path markerFile, RuntimeModEngine engine) {
        String pid = String.valueOf(ProcessHandle.current().pid());
        Path javaBin = resolveJavaExecutable();
        if (javaBin == null || !Files.isRegularFile(javaBin)) {
            lastFailureDetail = "External Java binary unavailable on this JVM/launcher";
            return false;
        }

        String agentArgs = "ZERO_FLAG_EXTERNAL|" + markerFile.toAbsolutePath();
        ProcessBuilder pb = new ProcessBuilder(
            javaBin.toString(),
            "-Xmx64m",
            "-cp",
            agentJar.toAbsolutePath().toString(),
            "com.aetherloader.agent.ExternalAttachHelper",
            pid,
            agentJar.toAbsolutePath().toString(),
            agentArgs
        );
        pb.redirectErrorStream(true);

        try {
            log(engine, RuntimeModEngine.LogLevel.INFO,
                "Spawning external Java helper to attach Instrumentation to PID " + pid + " (zero flags)...");
            Process proc = pb.start();
            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append(' ');
                }
            }
            boolean finished = proc.waitFor(8, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                lastFailureDetail = "External attach helper timed out after 8s";
                return false;
            }

            if (proc.exitValue() == 0 && isAttached()) {
                log(engine, RuntimeModEngine.LogLevel.SUCCESS,
                    "Zero-flag JVM Instrumentation ACTIVE (PID " + pid + ", retransformClasses ready).");
                return true;
            }

            String outStr = output.toString().trim();
            lastFailureDetail = "External attach blocked (exit " + proc.exitValue() + ")"
                + (outStr.isEmpty() ? "" : ": " + outStr);
            return false;
        } catch (Throwable t) {
            lastFailureDetail = "Subprocess attach unavailable: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            return false;
        }
    }

    private static void buildRuntimeAgentJar(Path targetJar) throws IOException {
        Manifest manifest = new Manifest();
        Attributes attrs = manifest.getMainAttributes();
        attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attrs.putValue("Agent-Class", "com.aetherloader.agent.LiveInstrumentAgent");
        attrs.putValue("Premain-Class", "com.aetherloader.agent.LiveInstrumentAgent");
        attrs.putValue("Can-Retransform-Classes", "true");
        attrs.putValue("Can-Redefine-Classes", "true");

        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(targetJar), manifest)) {
            writeClassToJar(jos, LiveInstrumentAgent.class);
            writeClassToJar(jos, ExternalAttachHelper.class);
        }
    }

    private static void writeClassToJar(JarOutputStream jos, Class<?> clazz) throws IOException {
        String resourceName = clazz.getName().replace('.', '/') + ".class";
        ClassLoader cl = clazz.getClassLoader();
        if (cl == null) {
            cl = Thread.currentThread().getContextClassLoader();
        }
        try (InputStream in = cl.getResourceAsStream(resourceName)) {
            if (in == null) {
                throw new IOException("Could not locate class bytecode resource: " + resourceName);
            }
            jos.putNextEntry(new JarEntry(resourceName));
            in.transferTo(jos);
            jos.closeEntry();
        }
    }

    private static Path resolveJavaExecutable() {
        String javaHome = System.getProperty("java.home", "");
        if (javaHome.isBlank()) {
            return null;
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path bin = Path.of(javaHome, "bin", windows ? "java.exe" : "java");
        if (Files.isRegularFile(bin)) {
            return bin;
        }
        Path alt = Path.of(javaHome, "bin", windows ? "javaw.exe" : "java");
        return Files.isRegularFile(alt) ? alt : null;
    }

    private static void log(RuntimeModEngine engine, RuntimeModEngine.LogLevel level, String msg) {
        if (engine != null) {
            engine.log(level, msg);
        } else {
            LOGGER.info("[ModSwitcher] {}", msg);
        }
    }
}
