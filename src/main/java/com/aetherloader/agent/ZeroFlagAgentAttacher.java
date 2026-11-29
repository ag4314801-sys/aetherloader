package com.aetherloader.agent;

import com.aetherloader.engine.RuntimeModEngine;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
 * Automatically attaches JVM Instrumentation with zero manual launcher flags.
 * 1. Builds .minecraft/modswitcher/runtime-agent.jar containing LiveInstrumentAgent & ExternalAttachHelper.
 * 2. Tries ByteBuddyAgent.install() if present on classpath.
 * 3. Falls back to spawning a short-lived external Java subprocess that attaches via
 *    com.sun.tools.attach.VirtualMachine.attach(pid).loadAgent(agentJarPath), bypassing
 *    Java 21's in-process self-attach restriction cleanly.
 */
public final class ZeroFlagAgentAttacher {

    private static final Logger LOGGER = LoggerFactory.getLogger("ModSwitcher");

    private static volatile String lastStatusMessage = "Not initialized";
    private static volatile boolean attachAttempted = false;

    private ZeroFlagAgentAttacher() {}

    /**
     * Resolves the live Instrumentation handle across both KnotClassLoader and the JVM
     * System ClassLoader (where VirtualMachine.loadAgent loads Agent-Class).
     */
    public static Instrumentation getInstrumentation() {
        if (LiveInstrumentAgent.INSTRUMENTATION != null) {
            return LiveInstrumentAgent.INSTRUMENTATION;
        }
        try {
            ClassLoader sys = ClassLoader.getSystemClassLoader();
            Class<?> agentClass = Class.forName("com.aetherloader.agent.LiveInstrumentAgent", false, sys);
            Field f = agentClass.getField("INSTRUMENTATION");
            Object val = f.get(null);
            if (val instanceof Instrumentation inst) {
                LiveInstrumentAgent.INSTRUMENTATION = inst;
                return inst;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static boolean isAttached() {
        return getInstrumentation() != null;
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

    public static String getStatusBanner() {
        Instrumentation inst = getInstrumentation();
        if (inst != null) {
            return "ACTIVE - Zero-Flag Attach Ready (" + getAttachMode()
                + (inst.isRetransformClassesSupported() ? ", Retransform ON" : "") + ")";
        }
        return "INACTIVE - " + lastStatusMessage;
    }

    public static synchronized boolean ensureAttached(RuntimeModEngine engine) {
        if (isAttached()) {
            lastStatusMessage = "Instrumentation already active (" + getAttachMode() + ")";
            return true;
        }
        attachAttempted = true;

        // 1. Try ByteBuddyAgent.install() reflectively if available on classpath
        if (tryByteBuddyAgent(engine)) {
            return true;
        }

        // 2. Generate runtime-agent.jar and attach via external Java 21 subprocess
        Path workDir = FabricLoader.getInstance().getGameDir().resolve("modswitcher");
        Path agentJar = workDir.resolve("runtime-agent.jar");
        Path markerFile = workDir.resolve("agent-status.txt");

        try {
            Files.createDirectories(workDir);
            Files.deleteIfExists(markerFile);
            buildRuntimeAgentJar(agentJar);
            if (engine != null) {
                engine.log(RuntimeModEngine.LogLevel.INFO,
                    "Generated runtime agent JAR at " + workDir.getFileName() + "/runtime-agent.jar");
            }
        } catch (Exception e) {
            lastStatusMessage = "Failed to build runtime-agent.jar: " + e.getMessage();
            log(engine, RuntimeModEngine.LogLevel.ERROR, lastStatusMessage);
            return false;
        }

        return spawnExternalAttachSubprocess(agentJar, markerFile, engine);
    }

    private static boolean tryByteBuddyAgent(RuntimeModEngine engine) {
        try {
            Class<?> bbClass = Class.forName("net.bytebuddy.agent.ByteBuddyAgent");
            Method install = bbClass.getMethod("install");
            Object result = install.invoke(null);
            if (result instanceof Instrumentation inst) {
                LiveInstrumentAgent.INSTRUMENTATION = inst;
                LiveInstrumentAgent.ATTACH_MODE = "BYTEBUDDY";
                lastStatusMessage = "Attached via ByteBuddyAgent";
                log(engine, RuntimeModEngine.LogLevel.SUCCESS,
                    "Zero-flag JVM Instrumentation attached via ByteBuddyAgent.");
                return true;
            }
        } catch (Throwable ignored) {
            // ByteBuddyAgent not present or self-attach blocked on Java 21 -> proceed to external helper
        }
        return false;
    }

    private static boolean spawnExternalAttachSubprocess(Path agentJar, Path markerFile, RuntimeModEngine engine) {
        String pid = String.valueOf(ProcessHandle.current().pid());
        Path javaBin = resolveJavaExecutable();
        if (!Files.isRegularFile(javaBin)) {
            lastStatusMessage = "Java executable not found at " + javaBin;
            log(engine, RuntimeModEngine.LogLevel.ERROR, lastStatusMessage);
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
            boolean finished = proc.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                lastStatusMessage = "External attach helper timed out after 10s.";
                log(engine, RuntimeModEngine.LogLevel.ERROR, lastStatusMessage);
                return false;
            }

            if (proc.exitValue() == 0 && isAttached()) {
                lastStatusMessage = "Attached out-of-process to PID " + pid;
                log(engine, RuntimeModEngine.LogLevel.SUCCESS,
                    "Zero-flag JVM Instrumentation ACTIVE (PID " + pid + ", retransformClasses ready).");
                return true;
            }

            String outStr = output.toString().trim();
            lastStatusMessage = "External attach failed (exit " + proc.exitValue() + "): "
                + (outStr.isEmpty() ? "no output" : outStr);
            log(engine, RuntimeModEngine.LogLevel.WARN, lastStatusMessage);
            return false;
        } catch (Exception e) {
            lastStatusMessage = "Subprocess attach error: " + e.getMessage();
            log(engine, RuntimeModEngine.LogLevel.ERROR, lastStatusMessage);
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
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path bin = Path.of(javaHome, "bin", windows ? "java.exe" : "java");
        if (Files.isRegularFile(bin)) {
            return bin;
        }
        return Path.of(javaHome, "bin", windows ? "javaw.exe" : "java");
    }

    private static void log(RuntimeModEngine engine, RuntimeModEngine.LogLevel level, String msg) {
        if (engine != null) {
            engine.log(level, msg);
        } else {
            LOGGER.info("[ModSwitcher] {}", msg);
        }
    }

    public static boolean wasAttachAttempted() {
        return attachAttempted;
    }
}
