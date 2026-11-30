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
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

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
 * schema-change errors ("attempted to add a method/field") AND prevents IllegalAccessError
 * or VerifyError when moved Mixin handler$ methods access private/protected @Shadow fields,
 * methods, or super-calls on the target Minecraft class.
 */
public final class LiveMixinTrampolineRewriter {

    private static final String REFLECTIVE_ACCESS_OWNER = "com/aetherloader/engine/LiveMixinReflectiveAccess";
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
        String targetSuper = modNode.superName;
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

        // 3. Rewrite calls inside target class (only calls to moved methods/fields)
        for (MethodNode m : modNode.methods) {
            rewriteMethodInstructions(m, targetOwner, targetSuper, trampolineInternal, movedMethodMap, movedFieldMap, false);
        }
        // 4. Rewrite calls inside trampoline class (moved members, @Shadow accesses, and super calls)
        for (MethodNode m : trampoline.methods) {
            rewriteMethodInstructions(m, targetOwner, targetSuper, trampolineInternal, movedMethodMap, movedFieldMap, true);
        }

        // 5. Emit and load trampoline class into target ClassLoader (safe COMPUTE_FRAMES fallback)
        byte[] trampolineBytes = emitClassBytesSafe(trampoline, targetLoader);
        String trampolineDotted = trampolineInternal.replace('/', '.');
        defineTrampolineClass(trampolineDotted, trampolineInternal, trampolineBytes, targetLoader, trampolineDir, injector);

        // 6. Emit schema-clean target class bytes (exact original fields & method signatures)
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

    private static byte[] emitClassBytesSafe(ClassNode node, ClassLoader targetLoader) {
        try {
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected ClassLoader getClassLoader() {
                    return targetLoader != null ? targetLoader : Thread.currentThread().getContextClassLoader();
                }
            };
            node.accept(cw);
            return cw.toByteArray();
        } catch (Throwable ignored) {
            ClassWriter fallback = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(fallback);
            return fallback.toByteArray();
        }
    }

    private static void rewriteMethodInstructions(
        MethodNode method,
        String targetOwner,
        String targetSuper,
        String trampolineInternal,
        Map<String, MovedMethod> movedMethods,
        Map<String, MovedField> movedFields,
        boolean insideTrampoline
    ) {
        if (method.instructions == null) {
            return;
        }
        AbstractInsnNode[] snapshot = method.instructions.toArray();
        int nextTempLocal = Math.max(method.maxLocals, Type.getArgumentsAndReturnSizes(method.desc) >> 2) + 4;

        for (AbstractInsnNode insn : snapshot) {
            if (insn instanceof MethodInsnNode minsn) {
                if (targetOwner.equals(minsn.owner)) {
                    MovedMethod moved = movedMethods.get(minsn.name + minsn.desc);
                    if (moved != null) {
                        minsn.setOpcode(Opcodes.INVOKESTATIC);
                        minsn.owner = trampolineInternal;
                        minsn.name = moved.newName();
                        minsn.desc = moved.staticDesc();
                        minsn.itf = false;
                    } else if (insideTrampoline && !"<init>".equals(minsn.name) && !"<clinit>".equals(minsn.name)) {
                        nextTempLocal = rewriteTargetMethodToReflective(method, minsn, targetOwner, nextTempLocal);
                    }
                } else if (insideTrampoline
                    && minsn.getOpcode() == Opcodes.INVOKESPECIAL
                    && !"<init>".equals(minsn.name)
                    && targetSuper != null
                    && targetSuper.equals(minsn.owner)) {
                    // Prevent VerifyError on super-class INVOKESPECIAL inside static trampoline
                    nextTempLocal = rewriteTargetMethodToReflective(method, minsn, targetSuper, nextTempLocal);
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
                    } else if (op == Opcodes.PUTFIELD) {
                        MethodInsnNode call = new MethodInsnNode(
                            Opcodes.INVOKESTATIC,
                            trampolineInternal,
                            moved.setterName(),
                            "(Ljava/lang/Object;" + moved.desc() + ")V",
                            false
                        );
                        method.instructions.set(finsn, call);
                    }
                } else if (insideTrampoline) {
                    nextTempLocal = rewriteTargetFieldToReflective(method, finsn, targetOwner, nextTempLocal);
                }
            }
        }
        method.maxLocals = Math.max(method.maxLocals, nextTempLocal + 4);
    }

    private static int rewriteTargetFieldToReflective(
        MethodNode method,
        FieldInsnNode finsn,
        String targetOwner,
        int tempLocal
    ) {
        int op = finsn.getOpcode();
        Type fieldType = Type.getType(finsn.desc);
        InsnList rep = new InsnList();

        if (op == Opcodes.GETSTATIC) {
            rep.add(new InsnNode(Opcodes.ACONST_NULL));
            rep.add(new LdcInsnNode(targetOwner));
            rep.add(new LdcInsnNode(finsn.name));
            rep.add(new MethodInsnNode(Opcodes.INVOKESTATIC, REFLECTIVE_ACCESS_OWNER, "getField",
                "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", false));
            emitUnboxOrCast(rep, fieldType);
        } else if (op == Opcodes.GETFIELD) {
            rep.add(new LdcInsnNode(targetOwner));
            rep.add(new LdcInsnNode(finsn.name));
            rep.add(new MethodInsnNode(Opcodes.INVOKESTATIC, REFLECTIVE_ACCESS_OWNER, "getField",
                "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", false));
            emitUnboxOrCast(rep, fieldType);
        } else if (op == Opcodes.PUTSTATIC) {
            emitBoxIfPrimitive(rep, fieldType);
            int valSlot = tempLocal;
            tempLocal += 1;
            rep.add(new VarInsnNode(Opcodes.ASTORE, valSlot));
            rep.add(new InsnNode(Opcodes.ACONST_NULL));
            rep.add(new LdcInsnNode(targetOwner));
            rep.add(new LdcInsnNode(finsn.name));
            rep.add(new VarInsnNode(Opcodes.ALOAD, valSlot));
            rep.add(new MethodInsnNode(Opcodes.INVOKESTATIC, REFLECTIVE_ACCESS_OWNER, "setField",
                "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V", false));
        } else if (op == Opcodes.PUTFIELD) {
            emitBoxIfPrimitive(rep, fieldType);
            int valSlot = tempLocal;
            int instSlot = tempLocal + 1;
            tempLocal += 2;
            rep.add(new VarInsnNode(Opcodes.ASTORE, valSlot));
            rep.add(new VarInsnNode(Opcodes.ASTORE, instSlot));
            rep.add(new VarInsnNode(Opcodes.ALOAD, instSlot));
            rep.add(new LdcInsnNode(targetOwner));
            rep.add(new LdcInsnNode(finsn.name));
            rep.add(new VarInsnNode(Opcodes.ALOAD, valSlot));
            rep.add(new MethodInsnNode(Opcodes.INVOKESTATIC, REFLECTIVE_ACCESS_OWNER, "setField",
                "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V", false));
        }

        method.instructions.insertBefore(finsn, rep);
        method.instructions.remove(finsn);
        return tempLocal;
    }

    private static int rewriteTargetMethodToReflective(
        MethodNode method,
        MethodInsnNode minsn,
        String targetOwner,
        int tempLocal
    ) {
        boolean isStatic = minsn.getOpcode() == Opcodes.INVOKESTATIC;
        Type[] argTypes = Type.getArgumentTypes(minsn.desc);
        Type retType = Type.getReturnType(minsn.desc);

        InsnList rep = new InsnList();
        int[] argSlots = new int[argTypes.length];
        for (int i = argTypes.length - 1; i >= 0; i--) {
            emitBoxIfPrimitive(rep, argTypes[i]);
            argSlots[i] = tempLocal++;
            rep.add(new VarInsnNode(Opcodes.ASTORE, argSlots[i]));
        }

        int instSlot = -1;
        if (!isStatic) {
            instSlot = tempLocal++;
            rep.add(new VarInsnNode(Opcodes.ASTORE, instSlot));
        }

        if (isStatic) {
            rep.add(new InsnNode(Opcodes.ACONST_NULL));
        } else {
            rep.add(new VarInsnNode(Opcodes.ALOAD, instSlot));
        }
        rep.add(new LdcInsnNode(targetOwner));
        rep.add(new LdcInsnNode(minsn.name));
        rep.add(new LdcInsnNode(minsn.desc));

        pushInt(rep, argTypes.length);
        rep.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
        for (int i = 0; i < argTypes.length; i++) {
            rep.add(new InsnNode(Opcodes.DUP));
            pushInt(rep, i);
            rep.add(new VarInsnNode(Opcodes.ALOAD, argSlots[i]));
            rep.add(new InsnNode(Opcodes.AASTORE));
        }

        rep.add(new MethodInsnNode(Opcodes.INVOKESTATIC, REFLECTIVE_ACCESS_OWNER, "invokeMethod",
            "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;",
            false));

        if (retType.getSort() == Type.VOID) {
            rep.add(new InsnNode(Opcodes.POP));
        } else {
            emitUnboxOrCast(rep, retType);
        }

        method.instructions.insertBefore(minsn, rep);
        method.instructions.remove(minsn);
        return tempLocal;
    }

    private static void pushInt(InsnList insns, int val) {
        if (val >= -1 && val <= 5) {
            insns.add(new InsnNode(Opcodes.ICONST_0 + val));
        } else if (val >= Byte.MIN_VALUE && val <= Byte.MAX_VALUE) {
            insns.add(new IntInsnNode(Opcodes.BIPUSH, val));
        } else {
            insns.add(new IntInsnNode(Opcodes.SIPUSH, val));
        }
    }

    private static void emitBoxIfPrimitive(InsnList insns, Type t) {
        switch (t.getSort()) {
            case Type.BOOLEAN -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false));
            case Type.BYTE -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", false));
            case Type.CHAR -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Character", "valueOf", "(C)Ljava/lang/Character;", false));
            case Type.SHORT -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", false));
            case Type.INT -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
            case Type.LONG -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false));
            case Type.FLOAT -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false));
            case Type.DOUBLE -> insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false));
            default -> {}
        }
    }

    private static void emitUnboxOrCast(InsnList insns, Type t) {
        switch (t.getSort()) {
            case Type.BOOLEAN -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Boolean"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false));
            }
            case Type.BYTE -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "byteValue", "()B", false));
            }
            case Type.CHAR -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Character"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Character", "charValue", "()C", false));
            }
            case Type.SHORT -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "shortValue", "()S", false));
            }
            case Type.INT -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "intValue", "()I", false));
            }
            case Type.LONG -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "longValue", "()J", false));
            }
            case Type.FLOAT -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "floatValue", "()F", false));
            }
            case Type.DOUBLE -> {
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Number"));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Number", "doubleValue", "()D", false));
            }
            case Type.ARRAY -> insns.add(new TypeInsnNode(Opcodes.CHECKCAST, t.getDescriptor()));
            case Type.OBJECT -> {
                if (!"java/lang/Object".equals(t.getInternalName())) {
                    insns.add(new TypeInsnNode(Opcodes.CHECKCAST, t.getInternalName()));
                }
            }
            default -> {}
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

    private static void defineTrampolineClass(
        String dottedName,
        String internalName,
        byte[] bytes,
        ClassLoader targetLoader,
        Path trampolineDir,
        LiveMixinInjector injector
    ) throws Exception {
        ClassLoader cl = targetLoader != null ? targetLoader : Thread.currentThread().getContextClassLoader();

        try {
            Method define = ClassLoader.class.getDeclaredMethod("defineClass", String.class, byte[].class, int.class, int.class);
            define.setAccessible(true);
            define.invoke(cl, dottedName, bytes, 0, bytes.length);
            return;
        } catch (Throwable ignored) {}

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
