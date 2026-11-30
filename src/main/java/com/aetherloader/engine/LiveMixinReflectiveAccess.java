package com.aetherloader.engine;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-speed cached reflective bridge used by ASM-extracted Mixin trampoline classes
 * (com.aetherloader.trampoline.*) to read/write private/protected/package-private
 * @Shadow fields and invoke private/protected/package-private @Shadow methods on
 * target Minecraft classes without throwing IllegalAccessError.
 */
public final class LiveMixinReflectiveAccess {

    private static final Map<String, Field> FIELD_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Method> METHOD_CACHE = new ConcurrentHashMap<>();

    private LiveMixinReflectiveAccess() {}

    public static Object getField(Object instance, String ownerInternal, String fieldName) {
        try {
            Field f = resolveField(ownerInternal, fieldName);
            return f.get(instance);
        } catch (Throwable t) {
            throw new RuntimeException("Trampoline getField failed: " + ownerInternal + "." + fieldName, t);
        }
    }

    public static void setField(Object instance, String ownerInternal, String fieldName, Object value) {
        try {
            Field f = resolveField(ownerInternal, fieldName);
            f.set(instance, value);
        } catch (Throwable t) {
            throw new RuntimeException("Trampoline setField failed: " + ownerInternal + "." + fieldName, t);
        }
    }

    public static Object invokeMethod(
        Object instance,
        String ownerInternal,
        String methodName,
        String methodDesc,
        Object[] args
    ) {
        try {
            Method m = resolveMethod(ownerInternal, methodName, methodDesc);
            return m.invoke(instance, args);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException("Trampoline invokeMethod failed: " + ownerInternal + "." + methodName + methodDesc, cause);
        }
    }

    private static Class<?> loadTargetClass(String dottedName) throws ClassNotFoundException {
        ClassLoader ctx = Thread.currentThread().getContextClassLoader();
        if (ctx != null) {
            try {
                return Class.forName(dottedName, false, ctx);
            } catch (ClassNotFoundException ignored) {}
        }
        return Class.forName(dottedName, false, LiveMixinReflectiveAccess.class.getClassLoader());
    }

    private static Field resolveField(String ownerInternal, String fieldName) throws Exception {
        String key = ownerInternal + "#" + fieldName;
        Field cached = FIELD_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        Class<?> clazz = loadTargetClass(ownerInternal.replace('/', '.'));
        Class<?> cur = clazz;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                f.setAccessible(true);
                FIELD_CACHE.put(key, f);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchFieldException(ownerInternal + "." + fieldName);
    }

    private static Method resolveMethod(String ownerInternal, String methodName, String methodDesc) throws Exception {
        String key = ownerInternal + "#" + methodName + methodDesc;
        Method cached = METHOD_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        Class<?> clazz = loadTargetClass(ownerInternal.replace('/', '.'));
        Class<?>[] paramTypes = parseParamTypes(methodDesc, clazz.getClassLoader());

        Class<?> cur = clazz;
        while (cur != null) {
            try {
                Method m = cur.getDeclaredMethod(methodName, paramTypes);
                m.setAccessible(true);
                METHOD_CACHE.put(key, m);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchMethodException(ownerInternal + "." + methodName + methodDesc);
    }

    private static Class<?>[] parseParamTypes(String methodDesc, ClassLoader cl) throws ClassNotFoundException {
        org.objectweb.asm.Type[] asmTypes = org.objectweb.asm.Type.getArgumentTypes(methodDesc);
        Class<?>[] classes = new Class<?>[asmTypes.length];
        for (int i = 0; i < asmTypes.length; i++) {
            classes[i] = toJavaClass(asmTypes[i], cl);
        }
        return classes;
    }

    private static Class<?> toJavaClass(org.objectweb.asm.Type t, ClassLoader cl) throws ClassNotFoundException {
        return switch (t.getSort()) {
            case org.objectweb.asm.Type.BOOLEAN -> boolean.class;
            case org.objectweb.asm.Type.BYTE -> byte.class;
            case org.objectweb.asm.Type.CHAR -> char.class;
            case org.objectweb.asm.Type.SHORT -> short.class;
            case org.objectweb.asm.Type.INT -> int.class;
            case org.objectweb.asm.Type.LONG -> long.class;
            case org.objectweb.asm.Type.FLOAT -> float.class;
            case org.objectweb.asm.Type.DOUBLE -> double.class;
            case org.objectweb.asm.Type.VOID -> void.class;
            case org.objectweb.asm.Type.ARRAY -> Class.forName(t.getDescriptor().replace('/', '.'), false, cl);
            default -> Class.forName(t.getClassName(), false, cl);
        };
    }
}
