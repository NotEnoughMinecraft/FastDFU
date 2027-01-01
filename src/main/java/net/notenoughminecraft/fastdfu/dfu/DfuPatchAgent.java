package net.notenoughminecraft.fastdfu.dfu;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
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

    public static boolean isAllPatched() {
        return isFoldPatched() && isCompPatched() && isApplyPatched();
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

        ClassTransform foldTransform = ClassTransform.dropping(
                ce -> ce instanceof MethodModel mm && mm.methodName().stringValue().equals("lambda$eval$0"))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withField(
                            RESOLVED_FIELD,
                            CD_FUNCTION,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);
                    cb.withField(
                            ENTRY_FIELD,
                            CD_OBJECT_ARR,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);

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
                            MethodTypeDesc.of(CD_FUNCTION, CD_DYNAMIC_OPS),
                            ClassFile.ACC_PRIVATE,
                            code -> {
                                Label entryMiss = code.newLabel();
                                Label resolvedHit = code.newLabel();

                                // Object[] entry = this.fastdfu$entry;
                                // if (entry != null && entry[0] == ops) return (Function) entry[1];
                                code.aload(0);
                                code.getfield(CD_FOLD, ENTRY_FIELD, CD_OBJECT_ARR);
                                code.astore(2);
                                code.aload(2);
                                code.ifnull(entryMiss);
                                code.aload(2);
                                code.iconst_0();
                                code.aaload();
                                code.aload(1);
                                code.if_acmpne(entryMiss);
                                code.aload(2);
                                code.iconst_1();
                                code.aaload();
                                code.checkcast(CD_FUNCTION);
                                code.areturn();

                                code.labelBinding(entryMiss);
                                // Function fn = this.fastdfu$resolved;
                                code.aload(0);
                                code.getfield(CD_FOLD, RESOLVED_FIELD, CD_FUNCTION);
                                code.astore(3);
                                code.aload(3);
                                code.ifnonnull(resolvedHit);
                                code.aload(0);
                                code.invokespecial(CD_FOLD, RESOLVE_METHOD, MethodTypeDesc.of(CD_FUNCTION));
                                code.astore(3);
                                code.aload(0);
                                code.aload(3);
                                code.putfield(CD_FOLD, RESOLVED_FIELD, CD_FUNCTION);

                                code.labelBinding(resolvedHit);
                                // Function res = (Function) fn.apply(ops);
                                code.aload(3);
                                code.aload(1);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.checkcast(CD_FUNCTION);
                                code.astore(4);

                                // this.fastdfu$entry = new Object[] { ops, res };
                                code.aload(0);
                                code.iconst_2();
                                code.anewarray(CD_OBJECT);
                                code.dup();
                                code.iconst_0();
                                code.aload(1);
                                code.aastore();
                                code.dup();
                                code.iconst_1();
                                code.aload(4);
                                code.aastore();
                                code.putfield(CD_FOLD, ENTRY_FIELD, CD_OBJECT_ARR);

                                code.aload(4);
                                code.areturn();
                            });
                }));
        return cf.transformClass(model, foldTransform);
    }

    static byte[] patchComp(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        ClassTransform compTransform = ClassTransform.dropping(
                ce -> ce instanceof MethodModel mm && mm.methodName().stringValue().equals("lambda$eval$1"))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withField(
                            ENTRY_FIELD,
                            CD_OBJECT_ARR,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);

                    // private Object lambda$eval$1(DynamicOps ops, Object input)
                    cb.withMethodBody(
                            "lambda$eval$1",
                            MethodTypeDesc.of(CD_OBJECT, CD_DYNAMIC_OPS, CD_OBJECT),
                            ClassFile.ACC_PRIVATE,
                            code -> {
                                Label cacheMiss = code.newLabel();
                                Label haveCompiled = code.newLabel();
                                Label loopStart = code.newLabel();
                                Label loopDone = code.newLabel();
                                Label fnReady = code.newLabel();

                                // Object[] entry = this.fastdfu$entry;
                                code.aload(0);
                                code.getfield(CD_COMP, ENTRY_FIELD, CD_OBJECT_ARR);
                                code.astore(3);
                                // if (entry != null && entry[0] == ops) compiled = (Function[]) entry[1];
                                code.aload(3);
                                code.ifnull(cacheMiss);
                                code.aload(3);
                                code.iconst_0();
                                code.aaload();
                                code.aload(1);
                                code.if_acmpne(cacheMiss);
                                code.aload(3);
                                code.iconst_1();
                                code.aaload();
                                code.checkcast(CD_FUNCTION_ARR);
                                code.astore(4);
                                code.goto_(haveCompiled);

                                // else { compiled = new Function[this.functions.length]; this.fastdfu$entry = new Object[]{ops, compiled}; }
                                code.labelBinding(cacheMiss);
                                code.aload(0);
                                code.getfield(CD_COMP, "functions", CD_POINT_FREE_ARR);
                                code.arraylength();
                                code.anewarray(CD_FUNCTION);
                                code.astore(4);
                                code.aload(0);
                                code.iconst_2();
                                code.anewarray(CD_OBJECT);
                                code.dup();
                                code.iconst_0();
                                code.aload(1);
                                code.aastore();
                                code.dup();
                                code.iconst_1();
                                code.aload(4);
                                code.aastore();
                                code.putfield(CD_COMP, ENTRY_FIELD, CD_OBJECT_ARR);

                                code.labelBinding(haveCompiled);
                                // Object cur = input;
                                code.aload(2);
                                code.astore(5);
                                // int i = compiled.length - 1;
                                code.aload(4);
                                code.arraylength();
                                code.iconst_1();
                                code.isub();
                                code.istore(6);

                                code.labelBinding(loopStart);
                                code.iload(6);
                                code.iflt(loopDone);

                                // Function fn = compiled[i];
                                code.aload(4);
                                code.iload(6);
                                code.aaload();
                                code.astore(7);
                                code.aload(7);
                                code.ifnonnull(fnReady);

                                // fn = (Function) this.functions[i].evalCached().apply(ops);
                                code.aload(0);
                                code.getfield(CD_COMP, "functions", CD_POINT_FREE_ARR);
                                code.iload(6);
                                code.aaload();
                                code.invokevirtual(CD_POINT_FREE, "evalCached", MethodTypeDesc.of(CD_FUNCTION));
                                code.aload(1);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.checkcast(CD_FUNCTION);
                                code.astore(7);
                                // compiled[i] = fn;
                                code.aload(4);
                                code.iload(6);
                                code.aload(7);
                                code.aastore();

                                code.labelBinding(fnReady);
                                // cur = fn.apply(cur);
                                code.aload(7);
                                code.aload(5);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.astore(5);
                                code.iinc(6, -1);
                                code.goto_(loopStart);

                                code.labelBinding(loopDone);
                                code.aload(5);
                                code.areturn();
                            });
                }));
        return cf.transformClass(model, compTransform);
    }

    static byte[] patchApply(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        ClassTransform applyTransform = ClassTransform.dropping(
                ce -> ce instanceof MethodModel mm && mm.methodName().stringValue().equals("lambda$eval$0"))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withField(
                            ENTRY_FIELD,
                            CD_OBJECT_ARR,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);

                    // private Object lambda$eval$0(DynamicOps ops)
                    cb.withMethodBody(
                            "lambda$eval$0",
                            MethodTypeDesc.of(CD_OBJECT, CD_DYNAMIC_OPS),
                            ClassFile.ACC_PRIVATE,
                            code -> {
                                Label cacheMiss = code.newLabel();

                                // Object[] entry = this.fastdfu$entry;
                                // if (entry != null && entry[0] == ops) return entry[1];
                                code.aload(0);
                                code.getfield(CD_APPLY, ENTRY_FIELD, CD_OBJECT_ARR);
                                code.astore(2);
                                code.aload(2);
                                code.ifnull(cacheMiss);
                                code.aload(2);
                                code.iconst_0();
                                code.aaload();
                                code.aload(1);
                                code.if_acmpne(cacheMiss);
                                code.aload(2);
                                code.iconst_1();
                                code.aaload();
                                code.areturn();

                                code.labelBinding(cacheMiss);
                                // Object res = ((Function) this.func.evalCached().apply(ops)).apply(this.arg.evalCached().apply(ops));
                                code.aload(0);
                                code.getfield(CD_APPLY, "func", CD_POINT_FREE);
                                code.invokevirtual(CD_POINT_FREE, "evalCached", MethodTypeDesc.of(CD_FUNCTION));
                                code.aload(1);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.checkcast(CD_FUNCTION);
                                code.aload(0);
                                code.getfield(CD_APPLY, "arg", CD_POINT_FREE);
                                code.invokevirtual(CD_POINT_FREE, "evalCached", MethodTypeDesc.of(CD_FUNCTION));
                                code.aload(1);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.astore(3);

                                // this.fastdfu$entry = new Object[] { ops, res };
                                code.aload(0);
                                code.iconst_2();
                                code.anewarray(CD_OBJECT);
                                code.dup();
                                code.iconst_0();
                                code.aload(1);
                                code.aastore();
                                code.dup();
                                code.iconst_1();
                                code.aload(3);
                                code.aastore();
                                code.putfield(CD_APPLY, ENTRY_FIELD, CD_OBJECT_ARR);

                                code.aload(3);
                                code.areturn();
                            });
                }));
        return cf.transformClass(model, applyTransform);
    }
}
