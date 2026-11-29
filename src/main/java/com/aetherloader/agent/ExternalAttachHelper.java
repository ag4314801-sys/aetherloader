package com.aetherloader.agent;

import java.lang.reflect.Method;

/**
 * Ephemeral out-of-process helper executed in a short-lived external Java subprocess
 * by ZeroFlagAgentAttacher. Attaches to the running Minecraft JVM PID via
 * com.sun.tools.attach.VirtualMachine and loads runtime-agent.jar with zero flags.
 */
public final class ExternalAttachHelper {

    private ExternalAttachHelper() {}

    public static void main(String[] args) {
        if (args.length < 2) {
            System.err.println("Usage: ExternalAttachHelper <pid> <agentJarPath> [agentArgs]");
            System.exit(2);
            return;
        }

        String pid = args[0];
        String agentJarPath = args[1];
        String agentArgs = args.length >= 3 ? args[2] : "ZERO_FLAG_EXTERNAL";

        Object vm = null;
        try {
            Class<?> vmClass = Class.forName("com.sun.tools.attach.VirtualMachine");
            Method attachMethod = vmClass.getMethod("attach", String.class);
            Method loadAgentMethod = vmClass.getMethod("loadAgent", String.class, String.class);
            Method detachMethod = vmClass.getMethod("detach");

            vm = attachMethod.invoke(null, pid);
            loadAgentMethod.invoke(vm, agentJarPath, agentArgs);
            detachMethod.invoke(vm);
            vm = null;
            System.out.println("MODSWITCHER_ATTACH_OK");
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.err.println("MODSWITCHER_ATTACH_ERR: " + cause.getClass().getName() + ": " + cause.getMessage());
            System.exit(1);
        } finally {
            if (vm != null) {
                try {
                    vm.getClass().getMethod("detach").invoke(vm);
                } catch (Throwable ignored) {}
            }
        }
    }
}
