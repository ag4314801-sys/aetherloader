package com.aetherloader.agent;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/**
 * Lightweight JVM Instrumentation agent dynamically loaded out-of-process by
 * ZeroFlagAgentAttacher so ModSwitcher can retransform classes live with zero
 * user launcher flags.
 */
public final class LiveInstrumentAgent {

    public static volatile Instrumentation INSTRUMENTATION;
    public static volatile String ATTACH_MODE = "UNATTACHED";
    public static volatile long ATTACHED_AT_MS = 0L;

    private LiveInstrumentAgent() {}

    public static void premain(String args, Instrumentation inst) {
        install(args != null && !args.isBlank() ? args : "PREMAIN", inst);
    }

    public static void agentmain(String args, Instrumentation inst) {
        install(args != null && !args.isBlank() ? args : "ZERO_FLAG_EXTERNAL", inst);
    }

    private static void install(String args, Instrumentation inst) {
        INSTRUMENTATION = inst;
        ATTACHED_AT_MS = System.currentTimeMillis();

        String mode = args;
        String markerPath = null;
        if (args != null && args.contains("|")) {
            int sep = args.indexOf('|');
            mode = args.substring(0, sep);
            markerPath = args.substring(sep + 1);
        }
        ATTACH_MODE = mode;

        if (markerPath != null && !markerPath.isBlank()) {
            try {
                Path p = Path.of(markerPath);
                if (p.getParent() != null) {
                    Files.createDirectories(p.getParent());
                }
                String payload = "status=ACTIVE\nmode=" + mode
                    + "\nretransform=" + inst.isRetransformClassesSupported()
                    + "\nredefine=" + inst.isRedefineClassesSupported()
                    + "\ntimestamp=" + Instant.now() + "\n";
                Files.writeString(p, payload, StandardCharsets.UTF_8);
            } catch (IOException ignored) {}
        }
    }
}
