package net.notenoughminecraft.fastdfu.dfu;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;

/**
 * In-memory Java 25 {@code java.lang.classfile} agent optimizing hot DFU bottlenecks without
 * touching any Mojang/library jar on disk.
 *
 * <p>Transforms three immutable DFU AST classes:
 * <ol>
 *   <li>{@code com/mojang/datafixers/functions/Fold}: caches {@code cap(rewriteResult).evalCached()}
 *       on a {@code volatile} instance field {@code fastdfu$resolved} and adds lock-free
 *       {@code Map.get()} pre-checks before {@code HMAP_CACHE.computeIfAbsent} and
 *       {@code HMAP_APPLY_CACHE.computeIfAbsent}. Also adds a 1-slot {@code {ops, fn}} cache on
 *       {@code lambda$eval$0(DynamicOps)}.</li>
 *   <li>{@code com/mojang/datafixers/functions/Comp}: adds a 1-slot {@code {ops, Function[]}}
 *       lazily populated array cache inside {@code lambda$eval$1(DynamicOps, Object)} so
 *       composed DFU pipelines avoid repeated {@code PointFree.evalCached()},
 *       {@code apply(ops)}, and capturing lambda allocations while remaining 100% safe against
 *       recursive {@code Fold} cycles.</li>
 *   <li>{@code com/mojang/datafixers/functions/Apply}: adds a 1-slot {@code {ops, result}} cache
 *       on {@code lambda$eval$0(DynamicOps)} so pure combinator applications are evaluated once
 *       per {@code DynamicOps} instead of on every chunk/entity/item node.</li>
 * </ol>
 */
public final class DfuPatchAgent {
    private static final String FOLD_INTERNAL = "com/mojang/datafixers/functions/Fold";
    private static final String COMP_INTERNAL = "com/mojang/datafixers/functions/Comp";
    private static final String APPLY_INTERNAL = "com/mojang/datafixers/functions/Apply";

    private static volatile boolean foldPatched;
    private static volatile boolean compPatched;
    private static volatile boolean applyPatched;
    private static volatile boolean transformerInstalled;
    private static volatile Instrumentation instrumentation;

    private static final ClassDesc CD_FOLD = ClassDesc.ofInternalName(FOLD_INTERNAL);
    private static final ClassDesc CD_COMP = ClassDesc.ofInternalName(COMP_INTERNAL);
    private static final ClassDesc CD_APPLY = ClassDesc.ofInternalName(APPLY_INTERNAL);
    private static final ClassDesc CD_HMAP_KEY = ClassDesc.ofInternalName("com/mojang/datafixers/functions/Fold$HmapCacheKey");
    private static final ClassDesc CD_REC_POINT = ClassDesc.ofInternalName("com/mojang/datafixers/types/templates/RecursivePoint$RecursivePointType");
    private static final ClassDesc CD_REC_FAMILY = ClassDesc.ofInternalName("com/mojang/datafixers/types/families/RecursiveTypeFamily");
    private static final ClassDesc CD_ALGEBRA = ClassDesc.ofInternalName("com/mojang/datafixers/types/families/Algebra");
    private static final ClassDesc CD_REWRITE_RESULT = ClassDesc.ofInternalName("com/mojang/datafixers/RewriteResult");
    private static final ClassDesc CD_POINT_FREE = ClassDesc.ofInternalName("com/mojang/datafixers/functions/PointFree");
    private static final ClassDesc CD_POINT_FREE_ARR = ClassDesc.ofDescriptor("[Lcom/mojang/datafixers/functions/PointFree;");
    private static final ClassDesc CD_PAIR = ClassDesc.ofInternalName("com/mojang/datafixers/util/Pair");
    private static final ClassDesc CD_DYNAMIC_OPS = ClassDesc.ofInternalName("com/mojang/serialization/DynamicOps");
    private static final ClassDesc CD_MAP = ClassDesc.ofInternalName("java/util/Map");
    private static final ClassDesc CD_FUNCTION = ClassDesc.ofInternalName("java/util/function/Function");
    private static final ClassDesc CD_FUNCTION_ARR = ClassDesc.ofDescriptor("[Ljava/util/function/Function;");
    private static final ClassDesc CD_INT_FUNCTION = ClassDesc.ofInternalName("java/util/function/IntFunction");
    private static final ClassDesc CD_INTEGER = ClassDesc.ofInternalName("java/lang/Integer");
    private static final ClassDesc CD_OBJECT = ClassDesc.ofInternalName("java/lang/Object");
    private static final ClassDesc CD_OBJECT_ARR = ClassDesc.ofDescriptor("[Ljava/lang/Object;");

    private static final String RESOLVED_FIELD = "fastdfu$resolved";
    private static final String RESOLVE_METHOD = "fastdfu$resolve";
    private static final String ENTRY_FIELD = "fastdfu$entry";

    private DfuPatchAgent() {
    }

    public static boolean isFoldPatched() {
        return foldPatched || isLoadedClassPatched("com.mojang.datafixers.functions.Fold");
    }

    public static boolean isCompPatched() {
        return compPatched || isLoadedClassPatched("com.mojang.datafixers.functions.Comp");
    }

    public static boolean isApplyPatched() {
        return applyPatched || isLoadedClassPatched("com.mojang.datafixers.functions.Apply");
    }

    public static boolean isTransformerInstalled() {
        return transformerInstalled;
    }

    public static boolean isPatchTarget(String binaryName) {
        return "com.mojang.datafixers.functions.Fold".equals(binaryName)
                || "com.mojang.datafixers.functions.Comp".equals(binaryName)
                || "com.mojang.datafixers.functions.Apply".equals(binaryName);
    }

    public static byte[] transformClassBytes(String internalClassName, byte[] classfileBuffer) {
        if ("false".equalsIgnoreCase(System.getProperty("fastdfu.patchDfu", "true"))) {
            return null;
        }
        return transformInternal(internalClassName, classfileBuffer);
    }

    private static boolean isLoadedClassPatched(String binaryName) {
        Instrumentation inst = instrumentation;
        if (inst == null) {
            return false;
        }
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (binaryName.equals(c.getName())) {
                try {
                    c.getDeclaredField(ENTRY_FIELD);
                    return true;
                } catch (NoSuchFieldException ignored) {
                    return false;
                }
            }
        }
        return false;
    }

    public static void premain(String agentArgs, Instrumentation inst) {
        instrumentation = inst;
        boolean enabled = !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchDfu", "true"));
        if (agentArgs != null && (agentArgs.equalsIgnoreCase("off") || agentArgs.equalsIgnoreCase("false"))) {
            enabled = false;
        }
        if (!enabled) {
            return;
        }
        inst.addTransformer(new DfuTransformer(), false);
        transformerInstalled = true;
    }

    private static byte[] transformInternal(String className, byte[] classfileBuffer) {
        try {
            if (FOLD_INTERNAL.equals(className)) {
                byte[] patched = patchFold(classfileBuffer);
                foldPatched = true;
                return patched;
            }
            if (COMP_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchComp", "true"))) {
                byte[] patched = patchComp(classfileBuffer);
                compPatched = true;
                return patched;
            }
            if (APPLY_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchApply", "true"))) {
                byte[] patched = patchApply(classfileBuffer);
                applyPatched = true;
                return patched;
            }
        } catch (Throwable t) {
            System.err.println("WARNING: FastDFU failed to patch " + className + ", using stock: " + t);
            t.printStackTrace(System.err);
        }
        return null;
    }

    private static final class DfuTransformer implements ClassFileTransformer {
        @Override
        public byte[] transform(
                Module module,
                ClassLoader loader,
                String className,
                Class<?> classBeingRedefined,
                ProtectionDomain protectionDomain,
                byte[] classfileBuffer) {
            return transformInternal(className, classfileBuffer);
        }
    }

    static byte[] patchFold(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        List<InvokeDynamicInstruction> indys = new ArrayList<>();
        for (MethodModel m : model.methods()) {
            if (m.methodName().stringValue().equals("lambda$eval$1")) {
                CodeModel code = m.code().orElseThrow();
                for (CodeElement el : code) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        indys.add(indy);
                    }
                }
            }
        }
        if (indys.size() != 2) {
            throw new IllegalStateException("Expected 2 invokedynamic instructions in Fold.lambda$eval$1, found " + indys.size());
        }
        InvokeDynamicInstruction indyHmapFactory = indys.get(0);
        InvokeDynamicInstruction indyApplyFactory = indys.get(1);

        MethodTypeDesc foldEval0Desc = MethodTypeDesc.of(CD_FUNCTION, CD_DYNAMIC_OPS);
        ClassTransform foldTransform = ClassTransform.dropping(
                ce -> isMethod(ce, "lambda$eval$0", foldEval0Desc))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withField(
                            RESOLVED_FIELD,
                            CD_FUNCTION,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);
                    addEntryField(cb);

                    // private Function fastdfu$resolve()
                    cb.withMethodBody(
                            RESOLVE_METHOD,
                            MethodTypeDesc.of(CD_FUNCTION),
                            ClassFile.ACC_PRIVATE,
                            code -> {
                                Label hmapHit = code.newLabel();
                                Label applyHit = code.newLabel();

                                code.aload(0);
                                code.getfield(CD_FOLD, "aType", CD_REC_POINT);
                                code.invokevirtual(CD_REC_POINT, "family", MethodTypeDesc.of(CD_REC_FAMILY));
                                code.astore(1);

                                code.aload(0);
                                code.getfield(CD_FOLD, "bType", CD_REC_POINT);
                                code.invokevirtual(CD_REC_POINT, "family", MethodTypeDesc.of(CD_REC_FAMILY));
                                code.astore(2);

                                code.new_(CD_HMAP_KEY);
                                code.dup();
                                code.aload(1);
                                code.aload(2);
                                code.aload(0);
                                code.getfield(CD_FOLD, "algebra", CD_ALGEBRA);
                                code.invokespecial(CD_HMAP_KEY, "<init>",
                                        MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_REC_FAMILY, CD_REC_FAMILY, CD_ALGEBRA));
                                code.astore(3);

                                code.getstatic(CD_FOLD, "HMAP_CACHE", CD_MAP);
                                code.aload(3);
                                code.invokeinterface(CD_MAP, "get", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.checkcast(CD_INT_FUNCTION);
                                code.astore(4);

                                code.aload(4);
                                code.ifnonnull(hmapHit);
                                code.getstatic(CD_FOLD, "HMAP_CACHE", CD_MAP);
                                code.aload(3);
                                code.invokedynamic(indyHmapFactory.invokedynamic());
                                code.invokeinterface(CD_MAP, "computeIfAbsent",
                                        MethodTypeDesc.of(CD_OBJECT, CD_OBJECT, CD_FUNCTION));
                                code.checkcast(CD_INT_FUNCTION);
                                code.astore(4);

                                code.labelBinding(hmapHit);

                                code.aload(4);
                                code.aload(0);
                                code.getfield(CD_FOLD, "index", ClassDesc.ofDescriptor("I"));
                                code.invokestatic(CD_INTEGER, "valueOf", MethodTypeDesc.of(CD_INTEGER, ClassDesc.ofDescriptor("I")));
                                code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                                code.astore(5);

                                code.getstatic(CD_FOLD, "HMAP_APPLY_CACHE", CD_MAP);
                                code.aload(5);
                                code.invokeinterface(CD_MAP, "get", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.checkcast(CD_REWRITE_RESULT);
                                code.astore(6);

                                code.aload(6);
                                code.ifnonnull(applyHit);
                                code.getstatic(CD_FOLD, "HMAP_APPLY_CACHE", CD_MAP);
                                code.aload(5);
                                code.invokedynamic(indyApplyFactory.invokedynamic());
                                code.invokeinterface(CD_MAP, "computeIfAbsent",
                                        MethodTypeDesc.of(CD_OBJECT, CD_OBJECT, CD_FUNCTION));
                                code.checkcast(CD_REWRITE_RESULT);
                                code.astore(6);

                                code.labelBinding(applyHit);

                                code.aload(0);
                                code.aload(6);
                                code.invokespecial(CD_FOLD, "cap", MethodTypeDesc.of(CD_POINT_FREE, CD_REWRITE_RESULT));
                                code.invokevirtual(CD_POINT_FREE, "evalCached", MethodTypeDesc.of(CD_FUNCTION));
                                code.areturn();
                            });

                    // private Function lambda$eval$0(DynamicOps ops)
                    cb.withMethodBody(
                            "lambda$eval$0",
                            foldEval0Desc,
                            ClassFile.ACC_PRIVATE,
                            code -> {
                                final int opsSlot = 1;
                                final int entrySlot = 2;
                                final int fnSlot = 3;
                                final int resSlot = 4;
                                Label entryMiss = code.newLabel();
                                Label resolvedHit = code.newLabel();

                                emitEntryLookup(code, CD_FOLD, opsSlot, entrySlot, entryMiss);
                                code.checkcast(CD_FUNCTION);
                                code.areturn();

                                code.labelBinding(entryMiss);
                                code.aload(0);
                                code.getfield(CD_FOLD, RESOLVED_FIELD, CD_FUNCTION);
                                code.astore(fnSlot);
                                code.aload(fnSlot);
                                code.ifnonnull(resolvedHit);
                                code.aload(0);
                                code.invokespecial(CD_FOLD, RESOLVE_METHOD, MethodTypeDesc.of(CD_FUNCTION));
                                code.astore(fnSlot);
                                code.aload(0);
                                code.aload(fnSlot);
                                code.putfield(CD_FOLD, RESOLVED_FIELD, CD_FUNCTION);

                                code.labelBinding(resolvedHit);
                                code.aload(fnSlot);
                                code.aload(opsSlot);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.checkcast(CD_FUNCTION);
                                code.astore(resSlot);

                                emitEntryStore(code, CD_FOLD, opsSlot, resSlot);
                                code.aload(resSlot);
                                code.areturn();
                            });
                }));
        return cf.transformClass(model, foldTransform);
    }

    static byte[] patchComp(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc compEval1Desc = MethodTypeDesc.of(CD_OBJECT, CD_DYNAMIC_OPS, CD_OBJECT);
        ClassTransform compTransform = ClassTransform.dropping(
                ce -> isMethod(ce, "lambda$eval$1", compEval1Desc))
                .andThen(ClassTransform.endHandler(cb -> {
                    addEntryField(cb);

                    // private Object lambda$eval$1(DynamicOps ops, Object input)
                    cb.withMethodBody(
                            "lambda$eval$1",
                            compEval1Desc,
                            ClassFile.ACC_PRIVATE,
                            code -> {
                                final int opsSlot = 1;
                                final int inputSlot = 2;
                                final int entrySlot = 3;
                                final int compiledSlot = 4;
                                final int curSlot = 5;
                                final int idxSlot = 6;
                                final int fnSlot = 7;
                                Label cacheMiss = code.newLabel();
                                Label haveCompiled = code.newLabel();
                                Label loopStart = code.newLabel();
                                Label loopDone = code.newLabel();
                                Label fnReady = code.newLabel();

                                emitEntryLookup(code, CD_COMP, opsSlot, entrySlot, cacheMiss);
                                code.checkcast(CD_FUNCTION_ARR);
                                code.astore(compiledSlot);
                                code.goto_(haveCompiled);

                                code.labelBinding(cacheMiss);
                                code.aload(0);
                                code.getfield(CD_COMP, "functions", CD_POINT_FREE_ARR);
                                code.arraylength();
                                code.anewarray(CD_FUNCTION);
                                code.astore(compiledSlot);
                                emitEntryStore(code, CD_COMP, opsSlot, compiledSlot);

                                code.labelBinding(haveCompiled);
                                code.aload(inputSlot);
                                code.astore(curSlot);
                                code.aload(compiledSlot);
                                code.arraylength();
                                code.iconst_1();
                                code.isub();
                                code.istore(idxSlot);

                                code.labelBinding(loopStart);
                                code.iload(idxSlot);
                                code.iflt(loopDone);

                                code.aload(compiledSlot);
                                code.iload(idxSlot);
                                code.aaload();
                                code.astore(fnSlot);
                                code.aload(fnSlot);
                                code.ifnonnull(fnReady);

                                code.aload(0);
                                code.getfield(CD_COMP, "functions", CD_POINT_FREE_ARR);
                                code.iload(idxSlot);
                                code.aaload();
                                code.invokevirtual(CD_POINT_FREE, "evalCached", MethodTypeDesc.of(CD_FUNCTION));
                                code.aload(opsSlot);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.checkcast(CD_FUNCTION);
                                code.astore(fnSlot);
                                code.aload(compiledSlot);
                                code.iload(idxSlot);
                                code.aload(fnSlot);
                                code.aastore();

                                code.labelBinding(fnReady);
                                code.aload(fnSlot);
                                code.aload(curSlot);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.astore(curSlot);
                                code.iinc(idxSlot, -1);
                                code.goto_(loopStart);

                                code.labelBinding(loopDone);
                                code.aload(curSlot);
                                code.areturn();
                            });
                }));
        return cf.transformClass(model, compTransform);
    }

    static byte[] patchApply(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc applyEval0Desc = MethodTypeDesc.of(CD_OBJECT, CD_DYNAMIC_OPS);
        ClassTransform applyTransform = ClassTransform.dropping(
                ce -> isMethod(ce, "lambda$eval$0", applyEval0Desc))
                .andThen(ClassTransform.endHandler(cb -> {
                    addEntryField(cb);

                    // private Object lambda$eval$0(DynamicOps ops)
                    cb.withMethodBody(
                            "lambda$eval$0",
                            applyEval0Desc,
                            ClassFile.ACC_PRIVATE,
                            code -> {
                                final int opsSlot = 1;
                                final int entrySlot = 2;
                                final int resSlot = 3;
                                Label cacheMiss = code.newLabel();

                                emitEntryLookup(code, CD_APPLY, opsSlot, entrySlot, cacheMiss);
                                code.areturn();

                                code.labelBinding(cacheMiss);
                                // Object res = ((Function) this.func.evalCached().apply(ops)).apply(this.arg.evalCached().apply(ops));
                                code.aload(0);
                                code.getfield(CD_APPLY, "func", CD_POINT_FREE);
                                code.invokevirtual(CD_POINT_FREE, "evalCached", MethodTypeDesc.of(CD_FUNCTION));
                                code.aload(opsSlot);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.checkcast(CD_FUNCTION);
                                code.aload(0);
                                code.getfield(CD_APPLY, "arg", CD_POINT_FREE);
                                code.invokevirtual(CD_POINT_FREE, "evalCached", MethodTypeDesc.of(CD_FUNCTION));
                                code.aload(opsSlot);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.astore(resSlot);

                                emitEntryStore(code, CD_APPLY, opsSlot, resSlot);
                                code.aload(resSlot);
                                code.areturn();
                            });
                }));
        return cf.transformClass(model, applyTransform);
    }

    private static boolean isMethod(Object element, String name, MethodTypeDesc desc) {
        return element instanceof MethodModel mm
                && mm.methodName().stringValue().equals(name)
                && mm.methodType().stringValue().equals(desc.descriptorString());
    }

    private static void addEntryField(ClassBuilder cb) {
        cb.withField(
                ENTRY_FIELD,
                CD_OBJECT_ARR,
                ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);
    }

    /**
     * Emits {@code Object[] entry = this.fastdfu$entry; if (entry == null || entry[0] != ops) goto miss; load entry[1];}.
     */
    private static void emitEntryLookup(
            CodeBuilder code, ClassDesc owner, int opsSlot, int entrySlot, Label missLabel) {
        code.aload(0);
        code.getfield(owner, ENTRY_FIELD, CD_OBJECT_ARR);
        code.astore(entrySlot);
        code.aload(entrySlot);
        code.ifnull(missLabel);
        code.aload(entrySlot);
        code.iconst_0();
        code.aaload();
        code.aload(opsSlot);
        code.if_acmpne(missLabel);
        code.aload(entrySlot);
        code.iconst_1();
        code.aaload();
    }

    /**
     * Emits {@code this.fastdfu$entry = new Object[] { ops, value };}.
     */
    private static void emitEntryStore(CodeBuilder code, ClassDesc owner, int opsSlot, int valueSlot) {
        code.aload(0);
        code.iconst_2();
        code.anewarray(CD_OBJECT);
        code.dup();
        code.iconst_0();
        code.aload(opsSlot);
        code.aastore();
        code.dup();
        code.iconst_1();
        code.aload(valueSlot);
        code.aastore();
        code.putfield(owner, ENTRY_FIELD, CD_OBJECT_ARR);
    }
}
