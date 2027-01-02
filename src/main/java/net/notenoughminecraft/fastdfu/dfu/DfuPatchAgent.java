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
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodHandleDesc;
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
    private static final String FIELD_FINDER_INTERNAL = "com/mojang/datafixers/FieldFinder";
    private static final String NAMED_CHOICE_FINDER_INTERNAL = "com/mojang/datafixers/NamedChoiceFinder";
    private static final String TAGGED_CHOICE_INTERNAL = "com/mojang/datafixers/types/templates/TaggedChoice";
    private static final String TYPED_OPTIC_INTERNAL = "com/mojang/datafixers/TypedOptic";
    private static final String EITHER_INTERNAL = "com/mojang/datafixers/util/Either";
    private static final String FUNCTION_TYPE_INSTANCE_INTERNAL = "com/mojang/datafixers/FunctionType$Instance";
    private static final String INJ_TAGGED_INTERNAL = "com/mojang/datafixers/optics/InjTagged";
    private static final String INJ1_INTERNAL = "com/mojang/datafixers/optics/Inj1";
    private static final String INJ2_INTERNAL = "com/mojang/datafixers/optics/Inj2";
    private static final String PROJ1_INTERNAL = "com/mojang/datafixers/optics/Proj1";
    private static final String PROJ2_INTERNAL = "com/mojang/datafixers/optics/Proj2";

    private static volatile boolean foldPatched;
    private static volatile boolean compPatched;
    private static volatile boolean applyPatched;
    private static volatile boolean fieldFinderPatched;
    private static volatile boolean namedChoiceFinderPatched;
    private static volatile boolean taggedChoicePatched;
    private static volatile boolean typedOpticPatched;
    private static volatile boolean eitherPatched;
    private static volatile boolean functionTypeInstancePatched;
    private static volatile boolean injTaggedPatched;
    private static volatile boolean inj1Patched;
    private static volatile boolean inj2Patched;
    private static volatile boolean proj1Patched;
    private static volatile boolean proj2Patched;
    private static volatile boolean transformerInstalled;
    private static volatile Instrumentation instrumentation;

    private static final ClassDesc CD_AGENT = ClassDesc.ofInternalName("net/notenoughminecraft/fastdfu/dfu/DfuPatchAgent");
    private static final ClassDesc CD_FOLD = ClassDesc.ofInternalName(FOLD_INTERNAL);
    private static final ClassDesc CD_COMP = ClassDesc.ofInternalName(COMP_INTERNAL);
    private static final ClassDesc CD_APPLY = ClassDesc.ofInternalName(APPLY_INTERNAL);
    private static final ClassDesc CD_FIELD_FINDER = ClassDesc.ofInternalName(FIELD_FINDER_INTERNAL);
    private static final ClassDesc CD_FIELD_FINDER_MATCHER = ClassDesc.ofInternalName("com/mojang/datafixers/FieldFinder$Matcher");
    private static final ClassDesc CD_NAMED_CHOICE_FINDER = ClassDesc.ofInternalName(NAMED_CHOICE_FINDER_INTERNAL);
    private static final ClassDesc CD_NAMED_CHOICE_MATCHER = ClassDesc.ofInternalName("com/mojang/datafixers/NamedChoiceFinder$Matcher");
    private static final ClassDesc CD_TAGGED_CHOICE = ClassDesc.ofInternalName(TAGGED_CHOICE_INTERNAL);
    private static final ClassDesc CD_TYPED_OPTIC = ClassDesc.ofInternalName(TYPED_OPTIC_INTERNAL);
    private static final ClassDesc CD_TYPE_TOKEN = ClassDesc.ofInternalName("com/google/common/reflect/TypeToken");
    private static final ClassDesc CD_OPTIONAL = ClassDesc.ofInternalName("java/util/Optional");
    private static final ClassDesc CD_COLLECTION = ClassDesc.ofInternalName("java/util/Collection");
    private static final ClassDesc CD_ITERATOR = ClassDesc.ofInternalName("java/util/Iterator");
    private static final ClassDesc CD_EITHER_LEFT = ClassDesc.ofInternalName("com/mojang/datafixers/util/Either$Left");
    private static final ClassDesc CD_EITHER_RIGHT = ClassDesc.ofInternalName("com/mojang/datafixers/util/Either$Right");
    private static final ClassDesc CD_FUNCTION_TYPE = ClassDesc.ofInternalName("com/mojang/datafixers/FunctionType");
    private static final ClassDesc CD_FUNCTION_TYPE_INSTANCE = ClassDesc.ofInternalName(FUNCTION_TYPE_INSTANCE_INTERNAL);
    private static final ClassDesc CD_OPTICS = ClassDesc.ofInternalName("com/mojang/datafixers/optics/Optics");
    private static final ClassDesc CD_APP = ClassDesc.ofInternalName("com/mojang/datafixers/kinds/App");
    private static final ClassDesc CD_APP2 = ClassDesc.ofInternalName("com/mojang/datafixers/kinds/App2");
    private static final ClassDesc CD_PRISM = ClassDesc.ofInternalName("com/mojang/datafixers/optics/Prism");
    private static final ClassDesc CD_LENS = ClassDesc.ofInternalName("com/mojang/datafixers/optics/Lens");
    private static final ClassDesc CD_INJ_TAGGED = ClassDesc.ofInternalName(INJ_TAGGED_INTERNAL);
    private static final ClassDesc CD_INJ1 = ClassDesc.ofInternalName(INJ1_INTERNAL);
    private static final ClassDesc CD_INJ2 = ClassDesc.ofInternalName(INJ2_INTERNAL);
    private static final ClassDesc CD_PROJ1 = ClassDesc.ofInternalName(PROJ1_INTERNAL);
    private static final ClassDesc CD_PROJ2 = ClassDesc.ofInternalName(PROJ2_INTERNAL);
    private static final ClassDesc CD_OBJECTS = ClassDesc.ofInternalName("java/util/Objects");
    private static final ClassDesc CD_TYPE = ClassDesc.ofInternalName("com/mojang/datafixers/types/Type");
    private static final ClassDesc CD_TYPE_MATCHER = ClassDesc.ofInternalName("com/mojang/datafixers/types/Type$TypeMatcher");
    private static final ClassDesc CD_EITHER = ClassDesc.ofInternalName(EITHER_INTERNAL);
    private static final ClassDesc CD_STRING = ClassDesc.ofInternalName("java/lang/String");
    private static final ClassDesc CD_O2O_MAP = ClassDesc.ofInternalName("it/unimi/dsi/fastutil/objects/Object2ObjectMap");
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
    private static final String HASH_FIELD = "fastdfu$hashCode";

    // Fixed-size, lock-free thread-local 2-way cache for OpticFinder.findType() results.
    // Avoids recomputing Type.findType(), TypedOptic.compose(), and String.format() on every chunk/entity.
    private static final int FINDER_BUCKETS = 2048;
    private static final int FINDER_MASK = FINDER_BUCKETS - 1;
    private static final ThreadLocal<FinderCache> FINDER_CACHE = ThreadLocal.withInitial(FinderCache::new);

    // Fixed-size, lock-free thread-local cache for (bound TypeToken, target TypeToken) subtype checks.
    private static final int SUBTYPE_BUCKETS = 256;
    private static final int SUBTYPE_MASK = SUBTYPE_BUCKETS - 1;
    private static final ThreadLocal<SubtypeCache> SUBTYPE_CACHE = ThreadLocal.withInitial(SubtypeCache::new);

    private static final class FinderEntry {
        Object sourceType;
        Object fieldType;
        Object resultType;
        String name;
        int kind;
        boolean recurse;
        Object result;
    }

    private static final class FinderCache {
        final FinderEntry[] way0 = new FinderEntry[FINDER_BUCKETS];
        final FinderEntry[] way1 = new FinderEntry[FINDER_BUCKETS];

        private static int bucketIndex(Object sourceType, int kind, String name, Object ft, Object fr, boolean recurse) {
            int h = System.identityHashCode(sourceType);
            h ^= System.identityHashCode(ft) * 0x9e3779b9;
            h ^= System.identityHashCode(fr) * 0x85ebca6b;
            if (name != null) {
                h ^= name.hashCode() * 0xc2b2ae35;
            }
            h ^= (kind << 1) | (recurse ? 1 : 0);
            h ^= h >>> 16;
            return h & FINDER_MASK;
        }

        private static boolean matches(
                FinderEntry e, Object sourceType, int kind, String name, Object ft, Object fr, boolean recurse) {
            return e != null
                    && e.sourceType == sourceType
                    && e.fieldType == ft
                    && e.resultType == fr
                    && e.kind == kind
                    && e.recurse == recurse
                    && (e.name == name || (e.name != null && e.name.equals(name)));
        }

        Object get(Object sourceType, int kind, String name, Object ft, Object fr, boolean recurse) {
            int idx = bucketIndex(sourceType, kind, name, ft, fr, recurse);
            FinderEntry e0 = way0[idx];
            if (matches(e0, sourceType, kind, name, ft, fr, recurse)) {
                return e0.result;
            }
            FinderEntry e1 = way1[idx];
            if (matches(e1, sourceType, kind, name, ft, fr, recurse)) {
                way0[idx] = e1;
                way1[idx] = e0;
                return e1.result;
            }
            return null;
        }

        void put(Object sourceType, int kind, String name, Object ft, Object fr, boolean recurse, Object result) {
            if (result == null) {
                return;
            }
            int idx = bucketIndex(sourceType, kind, name, ft, fr, recurse);
            FinderEntry e0 = way0[idx];
            if (matches(e0, sourceType, kind, name, ft, fr, recurse)) {
                return;
            }
            FinderEntry entry = way1[idx];
            if (entry == null) {
                entry = new FinderEntry();
            }
            entry.sourceType = sourceType;
            entry.fieldType = ft;
            entry.resultType = fr;
            entry.name = name;
            entry.kind = kind;
            entry.recurse = recurse;
            entry.result = result;
            way0[idx] = entry;
            way1[idx] = e0;
        }
    }

    private static final class SubtypeEntry {
        Object sub;
        Object sup;
        byte result; // -1 empty, 0 false, 1 true
    }

    private static final class SubtypeCache {
        final SubtypeEntry[] table = new SubtypeEntry[SUBTYPE_BUCKETS];

        private static int bucketIndex(Object sub, Object sup) {
            int h = System.identityHashCode(sub) ^ (System.identityHashCode(sup) * 0x9e3779b9);
            h ^= h >>> 16;
            return h & SUBTYPE_MASK;
        }

        int get(Object sub, Object sup) {
            SubtypeEntry e = table[bucketIndex(sub, sup)];
            return (e != null && e.sub == sub && e.sup == sup) ? e.result : -1;
        }

        void put(Object sub, Object sup, boolean res) {
            int idx = bucketIndex(sub, sup);
            SubtypeEntry e = table[idx];
            if (e == null) {
                e = new SubtypeEntry();
                table[idx] = e;
            }
            e.sub = sub;
            e.sup = sup;
            e.result = (byte) (res ? 1 : 0);
        }
    }

    /** Called from patched {@code FieldFinder} and {@code NamedChoiceFinder} bytecode. */
    public static Object getFinderCache(
            Object sourceType, int kind, String name, Object fieldType, Object resultType, boolean recurse) {
        return FINDER_CACHE.get().get(sourceType, kind, name, fieldType, resultType, recurse);
    }

    /** Called from patched {@code FieldFinder} and {@code NamedChoiceFinder} bytecode. */
    public static void putFinderCache(
            Object sourceType, int kind, String name, Object fieldType, Object resultType, boolean recurse, Object result) {
        FINDER_CACHE.get().put(sourceType, kind, name, fieldType, resultType, recurse, result);
    }

    /** Called from patched {@code TypedOptic.instanceOf(Collection, TypeToken)} bytecode. */
    public static int getSubtypeCache(Object sub, Object sup) {
        return SUBTYPE_CACHE.get().get(sub, sup);
    }

    /** Called from patched {@code TypedOptic.instanceOf(Collection, TypeToken)} bytecode. */
    public static void putSubtypeCache(Object sub, Object sup, boolean result) {
        SUBTYPE_CACHE.get().put(sub, sup, result);
    }

    /** Called from patched {@code FunctionType$Instance.lambda$dimap$0} bytecode. */
    public static java.util.function.Function<Object, Object> dimap(
            java.util.function.Function<Object, Object> pre,
            java.util.function.Function<Object, Object> fn,
            java.util.function.Function<Object, Object> post) {
        java.util.function.Function<Object, Object> id = java.util.function.Function.identity();
        if (pre == id && post == id) {
            return fn;
        }
        if (pre == id) {
            return x -> post.apply(fn.apply(x));
        }
        if (post == id) {
            return x -> fn.apply(pre.apply(x));
        }
        return x -> post.apply(fn.apply(pre.apply(x)));
    }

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

    public static boolean isFieldFinderPatched() {
        return fieldFinderPatched;
    }

    public static boolean isNamedChoiceFinderPatched() {
        return namedChoiceFinderPatched;
    }

    public static boolean isTaggedChoicePatched() {
        return taggedChoicePatched;
    }

    public static boolean isTypedOpticPatched() {
        return typedOpticPatched;
    }

    public static boolean isEitherPatched() {
        return eitherPatched;
    }

    public static boolean isFunctionTypeInstancePatched() {
        return functionTypeInstancePatched;
    }

    public static boolean isInjTaggedPatched() {
        return injTaggedPatched;
    }

    public static boolean isInj1Patched() {
        return inj1Patched;
    }

    public static boolean isInj2Patched() {
        return inj2Patched;
    }

    public static boolean isProj1Patched() {
        return proj1Patched;
    }

    public static boolean isProj2Patched() {
        return proj2Patched;
    }

    public static boolean isTransformerInstalled() {
        return transformerInstalled;
    }

    public static boolean isPatchTarget(String binaryName) {
        return "com.mojang.datafixers.functions.Fold".equals(binaryName)
                || "com.mojang.datafixers.functions.Comp".equals(binaryName)
                || "com.mojang.datafixers.functions.Apply".equals(binaryName)
                || "com.mojang.datafixers.FieldFinder".equals(binaryName)
                || "com.mojang.datafixers.NamedChoiceFinder".equals(binaryName)
                || "com.mojang.datafixers.types.templates.TaggedChoice".equals(binaryName)
                || "com.mojang.datafixers.TypedOptic".equals(binaryName)
                || "com.mojang.datafixers.util.Either".equals(binaryName)
                || "com.mojang.datafixers.FunctionType$Instance".equals(binaryName)
                || "com.mojang.datafixers.optics.InjTagged".equals(binaryName)
                || "com.mojang.datafixers.optics.Inj1".equals(binaryName)
                || "com.mojang.datafixers.optics.Inj2".equals(binaryName)
                || "com.mojang.datafixers.optics.Proj1".equals(binaryName)
                || "com.mojang.datafixers.optics.Proj2".equals(binaryName);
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
            if (FIELD_FINDER_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchFinder", "true"))) {
                byte[] patched = patchOpticFinder(classfileBuffer, CD_FIELD_FINDER, CD_FIELD_FINDER_MATCHER, 0);
                fieldFinderPatched = true;
                return patched;
            }
            if (NAMED_CHOICE_FINDER_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchFinder", "true"))) {
                byte[] patched = patchOpticFinder(classfileBuffer, CD_NAMED_CHOICE_FINDER, CD_NAMED_CHOICE_MATCHER, 1);
                namedChoiceFinderPatched = true;
                return patched;
            }
            if (TAGGED_CHOICE_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchTaggedChoice", "true"))) {
                byte[] patched = patchTaggedChoice(classfileBuffer);
                taggedChoicePatched = true;
                return patched;
            }
            if (TYPED_OPTIC_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchTypedOptic", "true"))) {
                byte[] patched = patchTypedOptic(classfileBuffer);
                typedOpticPatched = true;
                return patched;
            }
            if (EITHER_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchEither", "true"))) {
                byte[] patched = patchEither(classfileBuffer);
                eitherPatched = true;
                return patched;
            }
            if (FUNCTION_TYPE_INSTANCE_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchFuncType", "true"))) {
                byte[] patched = patchFunctionTypeInstance(classfileBuffer);
                functionTypeInstancePatched = true;
                return patched;
            }
            if (INJ_TAGGED_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchInjTagged", "true"))) {
                byte[] patched = patchInjTagged(classfileBuffer);
                injTaggedPatched = true;
                return patched;
            }
            if (INJ1_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchInj", "true"))) {
                byte[] patched = patchInj(classfileBuffer, CD_INJ1, "mapLeft");
                inj1Patched = true;
                return patched;
            }
            if (INJ2_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchInj", "true"))) {
                byte[] patched = patchInj(classfileBuffer, CD_INJ2, "mapRight");
                inj2Patched = true;
                return patched;
            }
            if (PROJ1_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchProj", "true"))) {
                byte[] patched = patchProj(classfileBuffer, CD_PROJ1, true);
                proj1Patched = true;
                return patched;
            }
            if (PROJ2_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchProj", "true"))) {
                byte[] patched = patchProj(classfileBuffer, CD_PROJ2, false);
                proj2Patched = true;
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

    static byte[] patchOpticFinder(
            byte[] classBytes, ClassDesc owner, ClassDesc matcherClass, int kind) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc findTypeDesc = MethodTypeDesc.of(CD_EITHER, CD_TYPE, CD_TYPE, ClassDesc.ofDescriptor("Z"));
        MethodTypeDesc getCacheDesc = MethodTypeDesc.of(
                CD_OBJECT, CD_OBJECT, ClassDesc.ofDescriptor("I"), CD_STRING, CD_OBJECT, CD_OBJECT, ClassDesc.ofDescriptor("Z"));
        MethodTypeDesc putCacheDesc = MethodTypeDesc.of(
                ClassDesc.ofDescriptor("V"), CD_OBJECT, ClassDesc.ofDescriptor("I"), CD_STRING, CD_OBJECT, CD_OBJECT, ClassDesc.ofDescriptor("Z"), CD_OBJECT);
        MethodTypeDesc matcherInitDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_STRING, CD_TYPE, CD_TYPE);
        MethodTypeDesc findTypeCachedDesc = MethodTypeDesc.of(CD_EITHER, CD_TYPE, CD_TYPE, CD_TYPE_MATCHER, ClassDesc.ofDescriptor("Z"));

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "findType", findTypeDesc))
                .andThen(ClassTransform.endHandler(cb -> cb.withMethodBody(
                        "findType",
                        findTypeDesc,
                        ClassFile.ACC_PUBLIC,
                        code -> {
                            final int sourceTypeSlot = 1;
                            final int resultTypeSlot = 2;
                            final int recurseSlot = 3;
                            final int cachedSlot = 4;
                            Label miss = code.newLabel();

                            code.aload(sourceTypeSlot);
                            code.ldc(kind);
                            code.aload(0);
                            code.getfield(owner, "name", CD_STRING);
                            code.aload(0);
                            code.getfield(owner, "type", CD_TYPE);
                            code.aload(resultTypeSlot);
                            code.iload(recurseSlot);
                            code.invokestatic(CD_AGENT, "getFinderCache", getCacheDesc);
                            code.astore(cachedSlot);

                            code.aload(cachedSlot);
                            code.ifnull(miss);
                            code.aload(cachedSlot);
                            code.checkcast(CD_EITHER);
                            code.areturn();

                            code.labelBinding(miss);
                            code.aload(sourceTypeSlot);
                            code.aload(0);
                            code.getfield(owner, "type", CD_TYPE);
                            code.aload(resultTypeSlot);
                            code.new_(matcherClass);
                            code.dup();
                            code.aload(0);
                            code.getfield(owner, "name", CD_STRING);
                            code.aload(0);
                            code.getfield(owner, "type", CD_TYPE);
                            code.aload(resultTypeSlot);
                            code.invokespecial(matcherClass, "<init>", matcherInitDesc);
                            code.iload(recurseSlot);
                            code.invokevirtual(CD_TYPE, "findTypeCached", findTypeCachedDesc);
                            code.astore(cachedSlot);

                            code.aload(sourceTypeSlot);
                            code.ldc(kind);
                            code.aload(0);
                            code.getfield(owner, "name", CD_STRING);
                            code.aload(0);
                            code.getfield(owner, "type", CD_TYPE);
                            code.aload(resultTypeSlot);
                            code.iload(recurseSlot);
                            code.aload(cachedSlot);
                            code.invokestatic(CD_AGENT, "putFinderCache", putCacheDesc);

                            code.aload(cachedSlot);
                            code.checkcast(CD_EITHER);
                            code.areturn();
                        })));
        return cf.transformClass(model, transform);
    }

    static byte[] patchTaggedChoice(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc hashCodeDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("I"));
        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "hashCode", hashCodeDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withField(
                            HASH_FIELD,
                            ClassDesc.ofDescriptor("I"),
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_TRANSIENT);
                    cb.withMethodBody(
                            "hashCode",
                            hashCodeDesc,
                            ClassFile.ACC_PUBLIC,
                            code -> {
                                Label compute = code.newLabel();
                                code.aload(0);
                                code.getfield(CD_TAGGED_CHOICE, HASH_FIELD, ClassDesc.ofDescriptor("I"));
                                code.istore(1);
                                code.iload(1);
                                code.ifeq(compute);
                                code.iload(1);
                                code.ireturn();

                                code.labelBinding(compute);
                                code.aload(0);
                                code.getfield(CD_TAGGED_CHOICE, "name", CD_STRING);
                                code.invokevirtual(CD_STRING, "hashCode", hashCodeDesc);
                                code.bipush(31);
                                code.imul();
                                code.aload(0);
                                code.getfield(CD_TAGGED_CHOICE, "keyType", CD_TYPE);
                                code.invokevirtual(CD_OBJECT, "hashCode", hashCodeDesc);
                                code.iadd();
                                code.bipush(31);
                                code.imul();
                                code.aload(0);
                                code.getfield(CD_TAGGED_CHOICE, "templates", CD_O2O_MAP);
                                code.invokeinterface(CD_O2O_MAP, "hashCode", hashCodeDesc);
                                code.iadd();
                                code.istore(1);
                                code.aload(0);
                                code.iload(1);
                                code.putfield(CD_TAGGED_CHOICE, HASH_FIELD, ClassDesc.ofDescriptor("I"));
                                code.iload(1);
                                code.ireturn();
                            });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchTypedOptic(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc upCastDesc = MethodTypeDesc.of(CD_OPTIONAL, CD_TYPE_TOKEN);
        MethodTypeDesc instanceOfDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_COLLECTION, CD_TYPE_TOKEN);
        MethodTypeDesc getSubDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("I"), CD_OBJECT, CD_OBJECT);
        MethodTypeDesc putSubDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_OBJECT, CD_OBJECT, ClassDesc.ofDescriptor("Z"));
        MethodTypeDesc isSuperDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_TYPE_TOKEN);
        ClassDesc cdObjArray = CD_OBJECT.arrayType();

        ClassTransform transform = ((ClassTransform) (cb, ce) -> {
            if (isMethod(ce, "upCast", upCastDesc)) {
                MethodModel orig = (MethodModel) ce;
                cb.withMethod(
                        "fastdfu$upCastSlow",
                        upCastDesc,
                        ClassFile.ACC_PRIVATE,
                        mb -> mb.transformCode(orig.code().orElseThrow(), (code, el) -> code.with(el)));
                cb.withMethodBody(
                        "upCast",
                        upCastDesc,
                        ClassFile.ACC_PUBLIC,
                        code -> {
                            final int tokenSlot = 1;
                            final int slotLocal = 2;
                            final int resLocal = 3;
                            Label miss = code.newLabel();

                            code.aload(0);
                            code.getfield(CD_TYPED_OPTIC, "fastdfu$upCastSlot", cdObjArray);
                            code.astore(slotLocal);
                            code.aload(slotLocal);
                            code.ifnull(miss);
                            code.aload(slotLocal);
                            code.iconst_0();
                            code.aaload();
                            code.aload(tokenSlot);
                            code.if_acmpne(miss);
                            code.aload(slotLocal);
                            code.iconst_1();
                            code.aaload();
                            code.checkcast(CD_OPTIONAL);
                            code.areturn();

                            code.labelBinding(miss);
                            code.aload(0);
                            code.aload(tokenSlot);
                            code.invokespecial(CD_TYPED_OPTIC, "fastdfu$upCastSlow", upCastDesc);
                            code.astore(resLocal);
                            code.iconst_2();
                            code.anewarray(CD_OBJECT);
                            code.dup();
                            code.iconst_0();
                            code.aload(tokenSlot);
                            code.aastore();
                            code.dup();
                            code.iconst_1();
                            code.aload(resLocal);
                            code.aastore();
                            code.astore(slotLocal);
                            code.aload(0);
                            code.aload(slotLocal);
                            code.putfield(CD_TYPED_OPTIC, "fastdfu$upCastSlot", cdObjArray);
                            code.aload(resLocal);
                            code.areturn();
                        });
                return;
            }
            if (isMethod(ce, "instanceOf", instanceOfDesc)) {
                cb.withMethodBody(
                        "instanceOf",
                        instanceOfDesc,
                        ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                        code -> {
                            final int boundsSlot = 0;
                            final int targetSlot = 1;
                            final int itSlot = 2;
                            final int boundSlot = 3;
                            final int cachedSlot = 4;
                            Label loop = code.newLabel();
                            Label doneTrue = code.newLabel();
                            Label miss = code.newLabel();
                            Label checkRes = code.newLabel();
                            Label retFalse = code.newLabel();

                            code.aload(boundsSlot);
                            code.invokeinterface(CD_COLLECTION, "iterator", MethodTypeDesc.of(CD_ITERATOR));
                            code.astore(itSlot);
                            code.labelBinding(loop);
                            code.aload(itSlot);
                            code.invokeinterface(CD_ITERATOR, "hasNext", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z")));
                            code.ifeq(doneTrue);
                            code.aload(itSlot);
                            code.invokeinterface(CD_ITERATOR, "next", MethodTypeDesc.of(CD_OBJECT));
                            code.checkcast(CD_TYPE_TOKEN);
                            code.astore(boundSlot);

                            code.aload(boundSlot);
                            code.aload(targetSlot);
                            code.if_acmpeq(loop);

                            code.aload(boundSlot);
                            code.aload(targetSlot);
                            code.invokestatic(CD_AGENT, "getSubtypeCache", getSubDesc);
                            code.istore(cachedSlot);
                            code.iload(cachedSlot);
                            code.iflt(miss);
                            code.iload(cachedSlot);
                            code.ifeq(retFalse);
                            code.goto_(loop);

                            code.labelBinding(miss);
                            code.aload(boundSlot);
                            code.aload(targetSlot);
                            code.invokevirtual(CD_TYPE_TOKEN, "isSupertypeOf", isSuperDesc);
                            code.istore(cachedSlot);
                            code.aload(boundSlot);
                            code.aload(targetSlot);
                            code.iload(cachedSlot);
                            code.invokestatic(CD_AGENT, "putSubtypeCache", putSubDesc);
                            code.labelBinding(checkRes);
                            code.iload(cachedSlot);
                            code.ifne(loop);

                            code.labelBinding(retFalse);
                            code.iconst_0();
                            code.ireturn();

                            code.labelBinding(doneTrue);
                            code.iconst_1();
                            code.ireturn();
                        });
                return;
            }
            cb.with(ce);
        }).andThen(ClassTransform.endHandler(cb -> {
            cb.withField(
                    "fastdfu$upCastSlot",
                    cdObjArray,
                    ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);
        }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchEither(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc mapDesc = MethodTypeDesc.of(CD_EITHER, CD_FUNCTION);
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc initDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_OBJECT);

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "mapLeft", mapDesc) || isMethod(ce, "mapRight", mapDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    // public Either mapLeft(Function fn)
                    cb.withMethodBody("mapLeft", mapDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label notLeft = code.newLabel();
                        Label unchanged = code.newLabel();
                        code.aload(0);
                        code.instanceOf(CD_EITHER_LEFT);
                        code.ifeq(notLeft);
                        code.aload(0);
                        code.checkcast(CD_EITHER_LEFT);
                        code.getfield(CD_EITHER_LEFT, "value", CD_OBJECT);
                        code.astore(2);
                        code.aload(1);
                        code.aload(2);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.astore(3);
                        code.aload(3);
                        code.aload(2);
                        code.if_acmpeq(unchanged);
                        code.new_(CD_EITHER_LEFT);
                        code.dup();
                        code.aload(3);
                        code.invokespecial(CD_EITHER_LEFT, "<init>", initDesc);
                        code.areturn();
                        code.labelBinding(unchanged);
                        code.labelBinding(notLeft);
                        code.aload(0);
                        code.areturn();
                    });

                    // public Either mapRight(Function fn)
                    cb.withMethodBody("mapRight", mapDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label notRight = code.newLabel();
                        Label unchanged = code.newLabel();
                        code.aload(0);
                        code.instanceOf(CD_EITHER_RIGHT);
                        code.ifeq(notRight);
                        code.aload(0);
                        code.checkcast(CD_EITHER_RIGHT);
                        code.getfield(CD_EITHER_RIGHT, "value", CD_OBJECT);
                        code.astore(2);
                        code.aload(1);
                        code.aload(2);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.astore(3);
                        code.aload(3);
                        code.aload(2);
                        code.if_acmpeq(unchanged);
                        code.new_(CD_EITHER_RIGHT);
                        code.dup();
                        code.aload(3);
                        code.invokespecial(CD_EITHER_RIGHT, "<init>", initDesc);
                        code.areturn();
                        code.labelBinding(unchanged);
                        code.labelBinding(notRight);
                        code.aload(0);
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchFunctionTypeInstance(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc dimapDesc = MethodTypeDesc.of(CD_APP2, CD_FUNCTION, CD_FUNCTION, CD_APP2);
        MethodTypeDesc pairStepDesc = MethodTypeDesc.of(CD_PAIR, CD_APP2, CD_PAIR);
        MethodTypeDesc getFuncDesc = MethodTypeDesc.of(CD_FUNCTION, CD_APP2);
        MethodTypeDesc createDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION);
        MethodTypeDesc agentDimapDesc = MethodTypeDesc.of(CD_FUNCTION, CD_FUNCTION, CD_FUNCTION, CD_FUNCTION);
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc objGetterDesc = MethodTypeDesc.of(CD_OBJECT);
        MethodTypeDesc pairOfDesc = MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT);

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "lambda$dimap$0", dimapDesc)
                        || isMethod(ce, "lambda$first$0", pairStepDesc)
                        || isMethod(ce, "lambda$second$0", pairStepDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    // private static App2 lambda$dimap$0(Function post, Function pre, App2 app)
                    cb.withMethodBody("lambda$dimap$0", dimapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(1);
                        code.aload(2);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.aload(0);
                        code.invokestatic(CD_AGENT, "dimap", agentDimapDesc);
                        code.invokestatic(CD_FUNCTION_TYPE, "create", createDesc, true);
                        code.areturn();
                    });

                    // private static Pair lambda$first$0(App2 app, Pair pair)
                    cb.withMethodBody("lambda$first$0", pairStepDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        Label unchanged = code.newLabel();
                        code.aload(1);
                        code.invokevirtual(CD_PAIR, "getFirst", objGetterDesc);
                        code.astore(2);
                        code.aload(0);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.aload(2);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.astore(3);
                        code.aload(3);
                        code.aload(2);
                        code.if_acmpeq(unchanged);
                        code.aload(3);
                        code.aload(1);
                        code.invokevirtual(CD_PAIR, "getSecond", objGetterDesc);
                        code.invokestatic(CD_PAIR, "of", pairOfDesc);
                        code.areturn();
                        code.labelBinding(unchanged);
                        code.aload(1);
                        code.areturn();
                    });

                    // private static Pair lambda$second$0(App2 app, Pair pair)
                    cb.withMethodBody("lambda$second$0", pairStepDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        Label unchanged = code.newLabel();
                        code.aload(1);
                        code.invokevirtual(CD_PAIR, "getSecond", objGetterDesc);
                        code.astore(2);
                        code.aload(0);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.aload(2);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.astore(3);
                        code.aload(3);
                        code.aload(2);
                        code.if_acmpeq(unchanged);
                        code.aload(1);
                        code.invokevirtual(CD_PAIR, "getFirst", objGetterDesc);
                        code.aload(3);
                        code.invokestatic(CD_PAIR, "of", pairOfDesc);
                        code.areturn();
                        code.labelBinding(unchanged);
                        code.aload(1);
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchInjTagged(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc evalFtDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_APP);
        MethodTypeDesc evalFnDesc = MethodTypeDesc.of(CD_FUNCTION, CD_APP);
        MethodTypeDesc getFuncDesc = MethodTypeDesc.of(CD_FUNCTION, CD_APP2);
        MethodTypeDesc createDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION);
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc objGetterDesc = MethodTypeDesc.of(CD_OBJECT);
        MethodTypeDesc pairOfDesc = MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT);
        MethodTypeDesc eqDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_OBJECT, CD_OBJECT);
        MethodTypeDesc wrapDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT, CD_OBJECT);
        MethodTypeDesc applyPairDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT, CD_FUNCTION, CD_OBJECT);

        DirectMethodHandleDesc bsm = ConstantDescs.ofCallsiteBootstrap(
                ClassDesc.ofInternalName("java/lang/invoke/LambdaMetafactory"),
                "metafactory",
                ConstantDescs.CD_CallSite,
                ConstantDescs.CD_MethodType,
                ConstantDescs.CD_MethodHandle,
                ConstantDescs.CD_MethodType);

        DynamicCallSiteDesc wrapCallSite = DynamicCallSiteDesc.of(
                bsm,
                "apply",
                MethodTypeDesc.of(CD_FUNCTION, CD_OBJECT),
                applyDesc,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, CD_INJ_TAGGED, "fastdfu$wrapApp", wrapDesc),
                applyDesc);

        DynamicCallSiteDesc pairCallSite = DynamicCallSiteDesc.of(
                bsm,
                "apply",
                MethodTypeDesc.of(CD_FUNCTION, CD_OBJECT, CD_FUNCTION),
                applyDesc,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, CD_INJ_TAGGED, "fastdfu$applyPair", applyPairDesc),
                applyDesc);

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "eval", evalFtDesc) || isMethod(ce, "eval", evalFnDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    // private static Object fastdfu$applyPair(Object key, Function fn, Object input)
                    cb.withMethodBody("fastdfu$applyPair", applyPairDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        Label mismatch = code.newLabel();
                        Label allocPair = code.newLabel();
                        code.aload(2);
                        code.checkcast(CD_PAIR);
                        code.astore(3);
                        code.aload(3);
                        code.invokevirtual(CD_PAIR, "getFirst", objGetterDesc);
                        code.astore(4);
                        code.aload(0);
                        code.aload(4);
                        code.invokestatic(CD_OBJECTS, "equals", eqDesc);
                        code.ifeq(mismatch);

                        code.aload(3);
                        code.invokevirtual(CD_PAIR, "getSecond", objGetterDesc);
                        code.astore(5);
                        code.aload(1);
                        code.aload(5);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.astore(6);
                        code.aload(4);
                        code.aload(0);
                        code.if_acmpne(allocPair);
                        code.aload(6);
                        code.aload(5);
                        code.if_acmpne(allocPair);
                        code.aload(3);
                        code.areturn();

                        code.labelBinding(allocPair);
                        code.aload(0);
                        code.aload(6);
                        code.invokestatic(CD_PAIR, "of", pairOfDesc);
                        code.areturn();

                        code.labelBinding(mismatch);
                        code.aload(3);
                        code.areturn();
                    });

                    // private static Object fastdfu$wrapApp(Object key, Object app)
                    cb.withMethodBody("fastdfu$wrapApp", wrapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.checkcast(CD_APP2);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.invokedynamic(pairCallSite);
                        code.invokestatic(CD_FUNCTION_TYPE, "create", createDesc, true);
                        code.areturn();
                    });

                    // public FunctionType eval(App prof)
                    cb.withMethodBody("eval", evalFtDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label fallback = code.newLabel();
                        code.aload(1);
                        code.instanceOf(CD_FUNCTION_TYPE_INSTANCE);
                        code.ifeq(fallback);
                        code.aload(0);
                        code.getfield(CD_INJ_TAGGED, "key", CD_OBJECT);
                        code.invokedynamic(wrapCallSite);
                        code.invokestatic(CD_FUNCTION_TYPE, "create", createDesc, true);
                        code.areturn();

                        code.labelBinding(fallback);
                        code.aload(0);
                        code.aload(1);
                        code.invokespecial(CD_PRISM, "eval", evalFtDesc, true);
                        code.areturn();
                    });

                    // public Function eval(App prof) (bridge)
                    cb.withMethodBody("eval", evalFnDesc, ClassFile.ACC_PUBLIC | ClassFile.ACC_BRIDGE | ClassFile.ACC_SYNTHETIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.invokevirtual(CD_INJ_TAGGED, "eval", evalFtDesc);
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchInj(byte[] classBytes, ClassDesc owner, String eitherMapMethod) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc evalFtDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_APP);
        MethodTypeDesc evalFnDesc = MethodTypeDesc.of(CD_FUNCTION, CD_APP);
        MethodTypeDesc getFuncDesc = MethodTypeDesc.of(CD_FUNCTION, CD_APP2);
        MethodTypeDesc createDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION);
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc eitherMapDesc = MethodTypeDesc.of(CD_EITHER, CD_FUNCTION);
        MethodTypeDesc applyEitherDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION, CD_OBJECT);

        DirectMethodHandleDesc bsm = ConstantDescs.ofCallsiteBootstrap(
                ClassDesc.ofInternalName("java/lang/invoke/LambdaMetafactory"),
                "metafactory",
                ConstantDescs.CD_CallSite,
                ConstantDescs.CD_MethodType,
                ConstantDescs.CD_MethodHandle,
                ConstantDescs.CD_MethodType);

        DynamicCallSiteDesc wrapCallSite = DynamicCallSiteDesc.of(
                bsm,
                "apply",
                MethodTypeDesc.of(CD_FUNCTION),
                applyDesc,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, owner, "fastdfu$wrapApp", applyDesc),
                applyDesc);

        DynamicCallSiteDesc eitherCallSite = DynamicCallSiteDesc.of(
                bsm,
                "apply",
                MethodTypeDesc.of(CD_FUNCTION, CD_FUNCTION),
                applyDesc,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, owner, "fastdfu$applyEither", applyEitherDesc),
                applyDesc);

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "eval", evalFtDesc) || isMethod(ce, "eval", evalFnDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withMethodBody("fastdfu$applyEither", applyEitherDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(1);
                        code.checkcast(CD_EITHER);
                        code.aload(0);
                        code.invokevirtual(CD_EITHER, eitherMapMethod, eitherMapDesc);
                        code.areturn();
                    });

                    cb.withMethodBody("fastdfu$wrapApp", applyDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.checkcast(CD_APP2);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.invokedynamic(eitherCallSite);
                        code.invokestatic(CD_FUNCTION_TYPE, "create", createDesc, true);
                        code.areturn();
                    });

                    cb.withMethodBody("eval", evalFtDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label fallback = code.newLabel();
                        code.aload(1);
                        code.instanceOf(CD_FUNCTION_TYPE_INSTANCE);
                        code.ifeq(fallback);
                        code.invokedynamic(wrapCallSite);
                        code.invokestatic(CD_FUNCTION_TYPE, "create", createDesc, true);
                        code.areturn();

                        code.labelBinding(fallback);
                        code.aload(0);
                        code.aload(1);
                        code.invokespecial(CD_PRISM, "eval", evalFtDesc, true);
                        code.areturn();
                    });

                    cb.withMethodBody("eval", evalFnDesc, ClassFile.ACC_PUBLIC | ClassFile.ACC_BRIDGE | ClassFile.ACC_SYNTHETIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.invokevirtual(owner, "eval", evalFtDesc);
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchProj(byte[] classBytes, ClassDesc owner, boolean first) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc evalFtDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_APP);
        MethodTypeDesc evalFnDesc = MethodTypeDesc.of(CD_FUNCTION, CD_APP);
        MethodTypeDesc updateDesc = MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_PAIR);
        MethodTypeDesc getFuncDesc = MethodTypeDesc.of(CD_FUNCTION, CD_APP2);
        MethodTypeDesc createDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION);
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc objGetterDesc = MethodTypeDesc.of(CD_OBJECT);
        MethodTypeDesc pairOfDesc = MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT);
        MethodTypeDesc applyPairDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION, CD_OBJECT);

        DirectMethodHandleDesc bsm = ConstantDescs.ofCallsiteBootstrap(
                ClassDesc.ofInternalName("java/lang/invoke/LambdaMetafactory"),
                "metafactory",
                ConstantDescs.CD_CallSite,
                ConstantDescs.CD_MethodType,
                ConstantDescs.CD_MethodHandle,
                ConstantDescs.CD_MethodType);

        DynamicCallSiteDesc wrapCallSite = DynamicCallSiteDesc.of(
                bsm,
                "apply",
                MethodTypeDesc.of(CD_FUNCTION),
                applyDesc,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, owner, "fastdfu$wrapApp", applyDesc),
                applyDesc);

        DynamicCallSiteDesc pairCallSite = DynamicCallSiteDesc.of(
                bsm,
                "apply",
                MethodTypeDesc.of(CD_FUNCTION, CD_FUNCTION),
                applyDesc,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, owner, "fastdfu$applyPair", applyPairDesc),
                applyDesc);

        String targetGetter = first ? "getFirst" : "getSecond";
        String otherGetter = first ? "getSecond" : "getFirst";

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "eval", evalFtDesc)
                        || isMethod(ce, "eval", evalFnDesc)
                        || isMethod(ce, "update", updateDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    // public Pair update(Object newVal, Pair pair) — skip Pair alloc if unchanged.
                    cb.withMethodBody("update", updateDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label alloc = code.newLabel();
                        code.aload(2);
                        code.invokevirtual(CD_PAIR, targetGetter, objGetterDesc);
                        code.aload(1);
                        code.if_acmpne(alloc);
                        code.aload(2);
                        code.areturn();

                        code.labelBinding(alloc);
                        if (first) {
                            code.aload(1);
                            code.aload(2);
                            code.invokevirtual(CD_PAIR, otherGetter, objGetterDesc);
                        } else {
                            code.aload(2);
                            code.invokevirtual(CD_PAIR, otherGetter, objGetterDesc);
                            code.aload(1);
                        }
                        code.invokestatic(CD_PAIR, "of", pairOfDesc);
                        code.areturn();
                    });

                    cb.withMethodBody("fastdfu$applyPair", applyPairDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        Label unchanged = code.newLabel();
                        code.aload(1);
                        code.checkcast(CD_PAIR);
                        code.astore(2);
                        code.aload(2);
                        code.invokevirtual(CD_PAIR, targetGetter, objGetterDesc);
                        code.astore(3);
                        code.aload(0);
                        code.aload(3);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.astore(4);
                        code.aload(4);
                        code.aload(3);
                        code.if_acmpeq(unchanged);
                        if (first) {
                            code.aload(4);
                            code.aload(2);
                            code.invokevirtual(CD_PAIR, otherGetter, objGetterDesc);
                        } else {
                            code.aload(2);
                            code.invokevirtual(CD_PAIR, otherGetter, objGetterDesc);
                            code.aload(4);
                        }
                        code.invokestatic(CD_PAIR, "of", pairOfDesc);
                        code.areturn();

                        code.labelBinding(unchanged);
                        code.aload(2);
                        code.areturn();
                    });

                    cb.withMethodBody("fastdfu$wrapApp", applyDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.checkcast(CD_APP2);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.invokedynamic(pairCallSite);
                        code.invokestatic(CD_FUNCTION_TYPE, "create", createDesc, true);
                        code.areturn();
                    });

                    cb.withMethodBody("eval", evalFtDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label fallback = code.newLabel();
                        code.aload(1);
                        code.instanceOf(CD_FUNCTION_TYPE_INSTANCE);
                        code.ifeq(fallback);
                        code.invokedynamic(wrapCallSite);
                        code.invokestatic(CD_FUNCTION_TYPE, "create", createDesc, true);
                        code.areturn();

                        code.labelBinding(fallback);
                        code.aload(0);
                        code.aload(1);
                        code.invokespecial(CD_LENS, "eval", evalFtDesc, true);
                        code.areturn();
                    });

                    cb.withMethodBody("eval", evalFnDesc, ClassFile.ACC_PUBLIC | ClassFile.ACC_BRIDGE | ClassFile.ACC_SYNTHETIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.invokevirtual(owner, "eval", evalFtDesc);
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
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
