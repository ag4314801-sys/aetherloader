package com.aetherloader.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * ASM bytecode post-processor that eliminates JVM Instrumentation#retransformClasses
 * schema-change errors ("attempted to add a method/field").
 *
 * Compares the Mixin-transformed ClassNode against the original pristine ClassNode:
 *  - Extracts any newly added Mixin methods (handler$..., @Unique) and newly added fields
 *    into a companion trampoline class:
 *      com.aetherloader.trampoline.<TargetSimpleName>$Trampoline_<counter>
 *  - Rewrites INVOKESPECIAL / INVOKEVIRTUAL / GETFIELD / PUTFIELD references to those
 *    moved members into INVOKESTATIC / GETSTATIC / PUTSTATIC on the trampoline class.
 *  - Keeps the target Minecraft class's exact original field & method signatures intact
 *    (only method bodies change), so retransformClasses succeeds without
 *    UnsupportedOperationException.
 */
public final class LiveMixinTrampolineRewriter {

    private static final AtomicInteger TRAMPOLINE_COUNTER = new AtomicInteger(0);

    public record RewriteResult(
        byte[] retransformedTargetBytes,
        String trampolineClassName,
        int movedMethods,
        int movedFields
    ) {}

    private record MovedMethod(String newName, String staticDesc) {}
    private record MovedField(String name, String desc, boolean isStatic, String getterName, String setterName) {}

    private LiveMixinTrampolineRewriter() {}

    public static RewriteResult rewriteIfSchemaChanged(
        byte[] pristineBytes,
        byte[] mixinTransformedBytes,
        ClassLoader targetLoader,
        Path trampolineDir,
        LiveMixinInjector injector,
        RuntimeModEngine engine
    ) throws Exception {
        ClassNode origNode = new ClassNode();
        new ClassReader(pristineBytes).accept(origNode, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);

        ClassNode modNode = new ClassNode();
        new ClassReader(mixinTransformedBytes).accept(modNode, 0);

        String targetOwner = modNode.name;
        Set<String> origMethodKeys = new HashSet<>();
        for (MethodNode m : origNode.methods) {
            origMethodKeys.add(m.name + m.desc);
        }
        Set<String> origFieldKeys = new HashSet<>();
        for (FieldNode f : origNode.fields) {
            origFieldKeys.add(f.name + ":" + f.desc);
        }

        List<MethodNode> addedMethods = new ArrayList<>();
        for (MethodNode m : modNode.methods) {
            if (!origMethodKeys.contains(m.name + m.desc)) {
                addedMethods.add(m);
            }
        }
        List<FieldNode> addedFields = new ArrayList<>();
        for (FieldNode f : modNode.fields) {
            if (!origFieldKeys.contains(f.name + ":" + f.desc)) {
                addedFields.add(f);
            }
        }

        // No schema change: return Mixin bytes as-is
        if (addedMethods.isEmpty() && addedFields.isEmpty()) {
            return new RewriteResult(mixinTransformedBytes, null, 0, 0);
        }

        String simpleName = targetOwner.contains("/")
            ? targetOwner.substring(targetOwner.lastIndexOf('/') + 1)
            : targetOwner;
        String safeSimple = simpleName.replaceAll("[^A-Za-z0-9_$]", "_");
        String trampolineInternal = "com/aetherloader/trampoline/" + safeSimple
            + "$Trampoline_" + TRAMPOLINE_COUNTER.incrementAndGet();

        ClassNode trampoline = new ClassNode();
        trampoline.version = Math.max(modNode.version, Opcodes.V17);
        trampoline.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER;
        trampoline.name = trampolineInternal;
        trampoline.superName = "java/lang/Object";

        // 1. Move added fields into trampoline class
        Map<String, MovedField> movedFieldMap = new HashMap<>();
        int fieldIdx = 0;
        for (FieldNode fn : addedFields) {
            boolean isStatic = (fn.access & Opcodes.ACC_STATIC) != 0;
            String getter = "$get_" + fieldIdx + "_" + fn.name;
            String setter = "$set_" + fieldIdx + "_" + fn.name;
            fieldIdx++;

            FieldNode movedFn = new FieldNode(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                fn.name,
                fn.desc,
                fn.signature,
                fn.value
            );
            trampoline.fields.add(movedFn);

            if (!isStatic) {
                trampoline.methods.add(createFieldGetter(trampolineInternal, getter, fn.name, fn.desc));
                trampoline.methods.add(createFieldSetter(trampolineInternal, setter, fn.name, fn.desc));
            }
            movedFieldMap.put(fn.name + ":" + fn.desc, new MovedField(fn.name, fn.desc, isStatic, getter, setter));
        }
        modNode.fields.removeAll(addedFields);

        // 2. Move added methods into trampoline class as public static
        Map<String, MovedMethod> movedMethodMap = new HashMap<>();
        for (MethodNode mn : addedMethods) {
            boolean isStatic = (mn.access & Opcodes.ACC_STATIC) != 0;
            String origKey = mn.name + mn.desc;
            String staticDesc = isStatic
                ? mn.desc
                : "(L" + targetOwner + ";" + mn.desc.substring(1);

            mn.access = (mn.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED | Opcodes.ACC_FINAL))
                | Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
            mn.desc = staticDesc;

            movedMethodMap.put(origKey, new MovedMethod(mn.name, staticDesc));
            trampoline.methods.add(mn);
        }
        modNode.methods.removeAll(addedMethods);

        // 3. Rewrite references inside remaining target methods AND inside moved trampoline methods
        for (MethodNode m : modNode.methods) {
            rewriteMethodInstructions(m, targetOwner, trampolineInternal, movedMethodMap, movedFieldMap);
        }
        for (MethodNode m : trampoline.methods) {
            rewriteMethodInstructions(m, targetOwner, trampolineInternal, movedMethodMap, movedFieldMap);
        }

        // 4. Emit and load trampoline class into target ClassLoader (KnotClassLoader)
        ClassWriter trampWriter = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        trampoline.accept(trampWriter);
        byte[] trampolineBytes = trampWriter.toByteArray();
        String trampolineDotted = trampolineInternal.replace('/', '.');
        defineTrampolineClass(trampolineDotted, trampolineInternal, trampolineBytes, targetLoader, trampolineDir, injector);

        // 5. Emit schema-clean target class bytes (exact original fields & method signatures)
        ClassWriter targetWriter = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        modNode.accept(targetWriter);
        byte[] cleanTargetBytes = targetWriter.toByteArray();

        if (engine != null) {
            engine.log(RuntimeModEngine.LogLevel.INFO,
                "Extracted " + addedMethods.size() + " method(s) & " + addedFields.size()
                    + " field(s) from " + simpleName + " into " + trampolineDotted);
        }

        return new RewriteResult(cleanTargetBytes, trampolineDotted, addedMethods.size(), addedFields.size());
    }

    private static void rewriteMethodInstructions(
        MethodNode method,
        String targetOwner,
        String trampolineInternal,
        Map<String, MovedMethod> movedMethods,
        Map<String, MovedField> movedFields
    ) {
        if (method.instructions == null) {
            return;
        }
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode minsn && targetOwner.equals(minsn.owner)) {
                MovedMethod moved = movedMethods.get(minsn.name + minsn.desc);
                if (moved != null) {
                    minsn.setOpcode(Opcodes.INVOKESTATIC);
                    minsn.owner = trampolineInternal;
                    minsn.name = moved.newName();
                    minsn.desc = moved.staticDesc();
                    minsn.itf = false;
                }
            } else if (insn instanceof FieldInsnNode finsn && targetOwner.equals(finsn.owner)) {
                MovedField moved = movedFields.get(finsn.name + ":" + finsn.desc);
                if (moved != null) {
                    int op = finsn.getOpcode();
                    if (op == Opcodes.GETSTATIC || op == Opcodes.PUTSTATIC) {
                        finsn.owner = trampolineInternal;
                    } else if (op == Opcodes.GETFIELD) {
                        MethodInsnNode call = new MethodInsnNode(
                            Opcodes.INVOKESTATIC,
                            trampolineInternal,
                            moved.getterName(),
                            "(Ljava/lang/Object;)" + moved.desc(),
                            false
                        );
                        method.instructions.set(finsn, call);
                        insn = call;
                    } else if (op == Opcodes.PUTFIELD) {
                        MethodInsnNode call = new MethodInsnNode(
                            Opcodes.INVOKESTATIC,
                            trampolineInternal,
                            moved.setterName(),
                            "(Ljava/lang/Object;" + moved.desc() + ")V",
                            false
                        );
                        method.instructions.set(finsn, call);
                        insn = call;
                    }
                }
            }
        }
    }

    private static MethodNode createFieldGetter(String owner, String methodName, String fieldName, String fieldDesc) {
        MethodNode mn = new MethodNode(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
            methodName,
            "(Ljava/lang/Object;)" + fieldDesc,
            null,
            null
        );
        InsnList insns = mn.instructions;
        insns.add(new FieldInsnNode(Opcodes.GETSTATIC, owner, fieldName, fieldDesc));
        insns.add(new InsnNode(Type.getType(fieldDesc).getOpcode(Opcodes.IRETURN)));
        mn.maxStack = 2;
        mn.maxLocals = 1;
        return mn;
    }

    private static MethodNode createFieldSetter(String owner, String methodName, String fieldName, String fieldDesc) {
        MethodNode mn = new MethodNode(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
            methodName,
            "(Ljava/lang/Object;" + fieldDesc + ")V",
            null,
            null
        );
        InsnList insns = mn.instructions;
        Type t = Type.getType(fieldDesc);
        insns.add(new VarInsnNode(t.getOpcode(Opcodes.ILOAD), 1));
        insns.add(new FieldInsnNode(Opcodes.PUTSTATIC, owner, fieldName, fieldDesc));
        insns.add(new InsnNode(Opcodes.RETURN));
        mn.maxStack = t.getSize();
        mn.maxLocals = 1 + t.getSize();
        return mn;
    }

    /**
     * Defines the companion trampoline class into KnotClassLoader without requiring
     * --add-opens flags: tries reflective ClassLoader#defineClass first, and falls back
     * to writing a tiny trampoline JAR and appending it via addJarToFabricClasspath.
     */
    private static void defineTrampolineClass(
        String dottedName,
        String internalName,
        byte[] bytes,
        ClassLoader targetLoader,
        Path trampolineDir,
        LiveMixinInjector injector
    ) throws Exception {
        ClassLoader cl = targetLoader != null ? targetLoader : Thread.currentThread().getContextClassLoader();

        // 1. Try reflective defineClass if accessible
        try {
            Method define = ClassLoader.class.getDeclaredMethod("defineClass", String.class, byte[].class, int.class, int.class);
            define.setAccessible(true);
            define.invoke(cl, dottedName, bytes, 0, bytes.length);
            return;
        } catch (Throwable ignored) {
            // Expected on Java 21 without --add-opens -> use zero-flag trampoline JAR fallback
        }

        // 2. Zero-flag fallback: write single-class JAR and append to KnotClassLoader
        Files.createDirectories(trampolineDir);
        Path jarFile = trampolineDir.resolve(dottedName.substring(dottedName.lastIndexOf('.') + 1) + ".jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile))) {
            jos.putNextEntry(new JarEntry(internalName + ".class"));
            jos.write(bytes);
            jos.closeEntry();
        }
        injector.addJarToFabricClasspath(jarFile);
        Class.forName(dottedName, false, cl);
    }
}
