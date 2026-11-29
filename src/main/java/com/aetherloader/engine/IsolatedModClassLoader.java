package com.aetherloader.engine;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Isolated URLClassLoader parented to Fabric's knot classloader so dynamically
 * loaded mods can access Minecraft & Fabric API classes while remaining cleanly
 * unloadable when toggled off.
 */
public final class IsolatedModClassLoader extends URLClassLoader {

    private final String modId;
    private final Path jarPath;
    private final Set<String> loadedClasses = ConcurrentHashMap.newKeySet();

    public IsolatedModClassLoader(String modId, Path jarPath, ClassLoader parent) throws IOException {
        super("aetherloader-" + modId, new URL[]{jarPath.toUri().toURL()}, parent);
        this.modId = modId;
        this.jarPath = jarPath;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        Class<?> clazz = super.findClass(name);
        loadedClasses.add(name);
        return clazz;
    }

    public String getModId() {
        return modId;
    }

    public Path getJarPath() {
        return jarPath;
    }

    public Set<String> getLoadedClasses() {
        return Collections.unmodifiableSet(loadedClasses);
    }

    @Override
    public void close() throws IOException {
        loadedClasses.clear();
        super.close();
    }
}
