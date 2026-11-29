package com.aetherloader.engine;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.GameOptions;
import net.minecraft.client.option.KeyBinding;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Dynamically synchronizes KeyBindings created during runtime mod injection into
 * Minecraft's live GameOptions#allKeys array and rebuilds KeyBinding lookup maps.
 */
public final class RuntimeKeybindBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("AetherLoader");

    private RuntimeKeybindBridge() {}

    /**
     * Captures a snapshot of currently known KeyBinding IDs from KeyBinding's static registry.
     */
    @SuppressWarnings("unchecked")
    public static Set<String> snapshotKeyIds() {
        Map<String, KeyBinding> map = findKeysByIdMap();
        if (map == null) {
            return Collections.emptySet();
        }
        return new HashSet<>(map.keySet());
    }

    /**
     * Detects any KeyBindings newly added since {@code beforeSnapshot}, appends them to
     * {@code GameOptions#allKeys}, and invokes {@code KeyBinding.updateKeysByCode()}.
     */
    public static List<KeyBinding> registerNewKeybindings(Set<String> beforeSnapshot) {
        Map<String, KeyBinding> map = findKeysByIdMap();
        if (map == null) {
            return Collections.emptyList();
        }

        List<KeyBinding> newlyAdded = new ArrayList<>();
        for (Map.Entry<String, KeyBinding> entry : map.entrySet()) {
            if (!beforeSnapshot.contains(entry.getKey())) {
                newlyAdded.add(entry.getValue());
            }
        }

        if (newlyAdded.isEmpty()) {
            return Collections.emptyList();
        }

        MinecraftClient client = MinecraftClient.getInstance();
        if (client != null && client.options != null) {
            appendToAllKeys(client.options, newlyAdded);
        }
        KeyBinding.updateKeysByCode();
        LOGGER.info("Registered {} runtime keybinding(s) into GameOptions#allKeys", newlyAdded.size());
        return newlyAdded;
    }

    /**
     * Removes keybindings previously registered by an unloaded hot-mod from
     * GameOptions#allKeys and KeyBinding's static lookup map, then rebuilds lookup maps.
     */
    public static void unregisterKeybindings(List<KeyBinding> keyBindings) {
        if (keyBindings == null || keyBindings.isEmpty()) {
            return;
        }
        Map<String, KeyBinding> map = findKeysByIdMap();
        if (map != null) {
            for (KeyBinding kb : keyBindings) {
                map.remove(kb.getId());
            }
        }

        MinecraftClient client = MinecraftClient.getInstance();
        if (client != null && client.options != null) {
            removeFromAllKeys(client.options, keyBindings);
        }
        KeyBinding.updateKeysByCode();
    }

    private static void appendToAllKeys(GameOptions options, List<KeyBinding> toAdd) {
        try {
            Field allKeysField = findAllKeysField();
            if (allKeysField == null) {
                return;
            }
            KeyBinding[] current = (KeyBinding[]) allKeysField.get(options);
            List<KeyBinding> merged = new ArrayList<>(Arrays.asList(current));
            for (KeyBinding kb : toAdd) {
                if (!merged.contains(kb)) {
                    merged.add(kb);
                }
            }
            allKeysField.set(options, merged.toArray(new KeyBinding[0]));
        } catch (Throwable t) {
            LOGGER.warn("Unable to update GameOptions#allKeys dynamically: {}", t.getMessage());
        }
    }

    private static void removeFromAllKeys(GameOptions options, List<KeyBinding> toRemove) {
        try {
            Field allKeysField = findAllKeysField();
            if (allKeysField == null) {
                return;
            }
            KeyBinding[] current = (KeyBinding[]) allKeysField.get(options);
            List<KeyBinding> filtered = new ArrayList<>(current.length);
            for (KeyBinding kb : current) {
                if (!toRemove.contains(kb)) {
                    filtered.add(kb);
                }
            }
            allKeysField.set(options, filtered.toArray(new KeyBinding[0]));
        } catch (Throwable t) {
            LOGGER.warn("Unable to prune GameOptions#allKeys on unload: {}", t.getMessage());
        }
    }

    private static Field findAllKeysField() {
        for (Field f : GameOptions.class.getDeclaredFields()) {
            if (f.getType() == KeyBinding[].class) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, KeyBinding> findKeysByIdMap() {
        try {
            for (Field f : KeyBinding.class.getDeclaredFields()) {
                if (Map.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object val = f.get(null);
                    if (val instanceof Map<?, ?> m) {
                        if (m.isEmpty()) {
                            continue;
                        }
                        Map.Entry<?, ?> sample = m.entrySet().iterator().next();
                        if (sample.getKey() instanceof String && sample.getValue() instanceof KeyBinding) {
                            return (Map<String, KeyBinding>) m;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("Could not inspect KeyBinding static registry: {}", t.getMessage());
        }
        return null;
    }
}
