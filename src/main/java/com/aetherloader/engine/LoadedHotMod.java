package com.aetherloader.engine;

import net.minecraft.client.option.KeyBinding;

import java.time.Instant;
import java.util.List;

public final class LoadedHotMod {
    private final ScannedModInfo info;
    private final IsolatedModClassLoader classLoader;
    private final List<Object> entrypointInstances;
    private final List<KeyBinding> registeredKeyBindings;
    private final Instant loadedAt;

    public LoadedHotMod(
        ScannedModInfo info,
        IsolatedModClassLoader classLoader,
        List<Object> entrypointInstances,
        List<KeyBinding> registeredKeyBindings
    ) {
        this.info = info;
        this.classLoader = classLoader;
        this.entrypointInstances = List.copyOf(entrypointInstances);
        this.registeredKeyBindings = List.copyOf(registeredKeyBindings);
        this.loadedAt = Instant.now();
    }

    public ScannedModInfo info() {
        return info;
    }

    public IsolatedModClassLoader classLoader() {
        return classLoader;
    }

    public List<Object> entrypointInstances() {
        return entrypointInstances;
    }

    public List<KeyBinding> registeredKeyBindings() {
        return registeredKeyBindings;
    }

    public Instant loadedAt() {
        return loadedAt;
    }
}
