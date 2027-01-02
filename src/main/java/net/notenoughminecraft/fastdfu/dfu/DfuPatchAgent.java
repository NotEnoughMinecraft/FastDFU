package net.notenoughminecraft.fastdfu.dfu;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LineNumber;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.StackInstruction;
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
    private static final String FIELD_FINDER_MATCHER_INTERNAL = "com/mojang/datafixers/FieldFinder$Matcher";
    private static final String NAMED_CHOICE_FINDER_INTERNAL = "com/mojang/datafixers/NamedChoiceFinder";
    private static final String NAMED_CHOICE_MATCHER_INTERNAL = "com/mojang/datafixers/NamedChoiceFinder$Matcher";
    private static final String TAGGED_CHOICE_INTERNAL = "com/mojang/datafixers/types/templates/TaggedChoice";
    private static final String TYPED_OPTIC_INTERNAL = "com/mojang/datafixers/TypedOptic";
    private static final String EITHER_INTERNAL = "com/mojang/datafixers/util/Either";
    private static final String FUNCTION_TYPE_INTERNAL = "com/mojang/datafixers/FunctionType";
    private static final String FUNCTION_TYPE_INSTANCE_INTERNAL = "com/mojang/datafixers/FunctionType$Instance";
    private static final String TYPED_INTERNAL = "com/mojang/datafixers/Typed";
    private static final String TRAVERSAL_INST1_INTERNAL = "com/mojang/datafixers/optics/Traversal$Instance$1";
    private static final String LIST_TRAVERSAL_INTERNAL = "com/mojang/datafixers/optics/ListTraversal";
    private static final String PAIR_INSTANCE_INTERNAL = "com/mojang/datafixers/util/Pair$Instance";
    private static final String LIST_CODEC_DECODER_STATE_INTERNAL = "com/mojang/serialization/codecs/ListCodec$DecoderState";
    private static final String PAIR_CODEC_INTERNAL = "com/mojang/serialization/codecs/PairCodec";
    private static final String EITHER_CODEC_INTERNAL = "com/mojang/serialization/codecs/EitherCodec";
    private static final String MAP_CODEC_CODEC_INTERNAL = "com/mojang/serialization/MapCodec$MapCodecCodec";
    private static final String NAMED_TYPE_CODEC_INTERNAL = "com/mojang/datafixers/types/templates/Named$NamedType$1";
    private static final String OPTICS_INTERNAL = "com/mojang/datafixers/optics/Optics";
    private static final String ADAPTER_INTERNAL = "com/mojang/datafixers/optics/Adapter";
    private static final String COMPOSITION_OPTIC_INTERNAL = "com/mojang/datafixers/optics/Optic$CompositionOptic";
    private static final String DYNAMIC_INTERNAL = "com/mojang/serialization/Dynamic";
    private static final String INJ_TAGGED_INTERNAL = "com/mojang/datafixers/optics/InjTagged";
    private static final String INJ1_INTERNAL = "com/mojang/datafixers/optics/Inj1";
    private static final String INJ2_INTERNAL = "com/mojang/datafixers/optics/Inj2";
    private static final String PROJ1_INTERNAL = "com/mojang/datafixers/optics/Proj1";
    private static final String PROJ2_INTERNAL = "com/mojang/datafixers/optics/Proj2";

    private static volatile boolean foldPatched;
    private static volatile boolean compPatched;
    private static volatile boolean applyPatched;
    private static volatile boolean fieldFinderPatched;
    private static volatile boolean fieldFinderMatcherPatched;
    private static volatile boolean namedChoiceFinderPatched;
    private static volatile boolean namedChoiceMatcherPatched;
    private static volatile boolean taggedChoicePatched;
    private static volatile boolean typedOpticPatched;
    private static volatile boolean eitherPatched;
    private static volatile boolean functionTypePatched;
    private static volatile boolean functionTypeInstancePatched;
    private static volatile boolean typedPatched;
    private static volatile boolean traversalInstance1Patched;
    private static volatile boolean listTraversalPatched;
    private static volatile boolean pairInstancePatched;
    private static volatile boolean listCodecDecoderStatePatched;
    private static volatile boolean pairCodecPatched;
    private static volatile boolean eitherCodecPatched;
    private static volatile boolean mapCodecCodecPatched;
    private static volatile boolean namedTypeCodecPatched;
    private static volatile boolean opticsClassPatched;
    private static volatile boolean adapterPatched;
    private static volatile boolean compositionOpticPatched;
    private static volatile boolean dynamicPatched;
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
    private static final ClassDesc CD_FIELD_FINDER_MATCHER = ClassDesc.ofInternalName(FIELD_FINDER_MATCHER_INTERNAL);
    private static final ClassDesc CD_NAMED_CHOICE_FINDER = ClassDesc.ofInternalName(NAMED_CHOICE_FINDER_INTERNAL);
    private static final ClassDesc CD_NAMED_CHOICE_MATCHER = ClassDesc.ofInternalName(NAMED_CHOICE_MATCHER_INTERNAL);
    private static final ClassDesc CD_TAGGED_CHOICE = ClassDesc.ofInternalName(TAGGED_CHOICE_INTERNAL);
    private static final ClassDesc CD_TYPED_OPTIC = ClassDesc.ofInternalName(TYPED_OPTIC_INTERNAL);
    private static final ClassDesc CD_TYPED_OPTIC_ELEMENT = ClassDesc.ofInternalName("com/mojang/datafixers/TypedOptic$Element");
    private static final ClassDesc CD_TYPED = ClassDesc.ofInternalName(TYPED_INTERNAL);
    private static final ClassDesc CD_TYPE_TOKEN = ClassDesc.ofInternalName("com/google/common/reflect/TypeToken");
    private static final ClassDesc CD_OPTIONAL = ClassDesc.ofInternalName("java/util/Optional");
    private static final ClassDesc CD_COLLECTION = ClassDesc.ofInternalName("java/util/Collection");
    private static final ClassDesc CD_LIST = ClassDesc.ofInternalName("java/util/List");
    private static final ClassDesc CD_ARRAY_LIST = ClassDesc.ofInternalName("java/util/ArrayList");
    private static final ClassDesc CD_SET = ClassDesc.ofInternalName("java/util/Set");
    private static final ClassDesc CD_ITERATOR = ClassDesc.ofInternalName("java/util/Iterator");
    private static final ClassDesc CD_IMMUTABLE_LIST = ClassDesc.ofInternalName("com/google/common/collect/ImmutableList");
    private static final ClassDesc CD_IMMUTABLE_LIST_BUILDER = ClassDesc.ofInternalName("com/google/common/collect/ImmutableList$Builder");
    private static final ClassDesc CD_EITHER_LEFT = ClassDesc.ofInternalName("com/mojang/datafixers/util/Either$Left");
    private static final ClassDesc CD_EITHER_RIGHT = ClassDesc.ofInternalName("com/mojang/datafixers/util/Either$Right");
    private static final ClassDesc CD_FUNCTION_TYPE = ClassDesc.ofInternalName(FUNCTION_TYPE_INTERNAL);
    private static final ClassDesc CD_FUNCTION_TYPE_INSTANCE = ClassDesc.ofInternalName(FUNCTION_TYPE_INSTANCE_INTERNAL);
    private static final ClassDesc CD_OPTIC = ClassDesc.ofInternalName("com/mojang/datafixers/optics/Optic");
    private static final ClassDesc CD_COMPOSITION_OPTIC = ClassDesc.ofInternalName(COMPOSITION_OPTIC_INTERNAL);
    private static final ClassDesc CD_ADAPTER = ClassDesc.ofInternalName(ADAPTER_INTERNAL);
    private static final ClassDesc CD_PROFUNCTOR = ClassDesc.ofInternalName("com/mojang/datafixers/optics/profunctors/Profunctor");
    private static final ClassDesc CD_TRAVERSAL = ClassDesc.ofInternalName("com/mojang/datafixers/optics/Traversal");
    private static final ClassDesc CD_TRAVERSAL_INSTANCE = ClassDesc.ofInternalName("com/mojang/datafixers/optics/Traversal$Instance");
    private static final ClassDesc CD_OPTICS_1 = ClassDesc.ofInternalName("com/mojang/datafixers/optics/Optics$1");
    private static final ClassDesc CD_TRAVERSAL_INST1 = ClassDesc.ofInternalName(TRAVERSAL_INST1_INTERNAL);
    private static final ClassDesc CD_LIST_TRAVERSAL = ClassDesc.ofInternalName(LIST_TRAVERSAL_INTERNAL);
    private static final ClassDesc CD_WANDER = ClassDesc.ofInternalName("com/mojang/datafixers/optics/Wander");
    private static final ClassDesc CD_APPLICATIVE = ClassDesc.ofInternalName("com/mojang/datafixers/kinds/Applicative");
    private static final ClassDesc CD_IDF = ClassDesc.ofInternalName("com/mojang/datafixers/kinds/IdF");
    private static final ClassDesc CD_IDF_INSTANCE = ClassDesc.ofInternalName("com/mojang/datafixers/kinds/IdF$Instance");
    private static final ClassDesc CD_FORGET = ClassDesc.ofInternalName("com/mojang/datafixers/optics/Forget");
    private static final ClassDesc CD_FORGET_OPT = ClassDesc.ofInternalName("com/mojang/datafixers/optics/ForgetOpt");
    private static final ClassDesc CD_REFORGET_C = ClassDesc.ofInternalName("com/mojang/datafixers/optics/ReForgetC");
    private static final ClassDesc CD_FORGET_INSTANCE = ClassDesc.ofInternalName("com/mojang/datafixers/optics/Forget$Instance");
    private static final ClassDesc CD_FORGET_OPT_INSTANCE = ClassDesc.ofInternalName("com/mojang/datafixers/optics/ForgetOpt$Instance");
    private static final ClassDesc CD_REFORGET_C_INSTANCE = ClassDesc.ofInternalName("com/mojang/datafixers/optics/ReForgetC$Instance");
    private static final ClassDesc CD_PAIR_INSTANCE = ClassDesc.ofInternalName(PAIR_INSTANCE_INTERNAL);
    private static final ClassDesc CD_OPTICS = ClassDesc.ofInternalName(OPTICS_INTERNAL);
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
    private static final ClassDesc CD_SYSTEM = ClassDesc.ofInternalName("java/lang/System");
    private static final ClassDesc CD_TYPE = ClassDesc.ofInternalName("com/mojang/datafixers/types/Type");
    private static final ClassDesc CD_TYPE_MATCHER = ClassDesc.ofInternalName("com/mojang/datafixers/types/Type$TypeMatcher");
    private static final ClassDesc CD_NAMED_TYPE = ClassDesc.ofInternalName("com/mojang/datafixers/types/templates/Named$NamedType");
    private static final ClassDesc CD_NAMED_TYPE_CODEC = ClassDesc.ofInternalName(NAMED_TYPE_CODEC_INTERNAL);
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
    private static final ClassDesc CD_DYNAMIC = ClassDesc.ofInternalName(DYNAMIC_INTERNAL);
    private static final ClassDesc CD_OPTIONAL_DYNAMIC = ClassDesc.ofInternalName("com/mojang/serialization/OptionalDynamic");
    private static final ClassDesc CD_MAP_LIKE = ClassDesc.ofInternalName("com/mojang/serialization/MapLike");
    private static final ClassDesc CD_MAP_CODEC = ClassDesc.ofInternalName("com/mojang/serialization/MapCodec");
    private static final ClassDesc CD_MAP_CODEC_CODEC = ClassDesc.ofInternalName(MAP_CODEC_CODEC_INTERNAL);
    private static final ClassDesc CD_CODEC = ClassDesc.ofInternalName("com/mojang/serialization/Codec");
    private static final ClassDesc CD_DATA_RESULT = ClassDesc.ofInternalName("com/mojang/serialization/DataResult");
    private static final ClassDesc CD_DATA_RESULT_SUCCESS = ClassDesc.ofInternalName("com/mojang/serialization/DataResult$Success");
    private static final ClassDesc CD_LIFECYCLE = ClassDesc.ofInternalName("com/mojang/serialization/Lifecycle");
    private static final ClassDesc CD_UNIT = ClassDesc.ofInternalName("com/mojang/datafixers/util/Unit");
    private static final ClassDesc CD_LIST_CODEC = ClassDesc.ofInternalName("com/mojang/serialization/codecs/ListCodec");
    private static final ClassDesc CD_LIST_CODEC_DECODER_STATE = ClassDesc.ofInternalName(LIST_CODEC_DECODER_STATE_INTERNAL);
    private static final ClassDesc CD_PAIR_CODEC = ClassDesc.ofInternalName(PAIR_CODEC_INTERNAL);
    private static final ClassDesc CD_EITHER_CODEC = ClassDesc.ofInternalName(EITHER_CODEC_INTERNAL);
    private static final ClassDesc CD_STREAM = ClassDesc.ofInternalName("java/util/stream/Stream");
    private static final ClassDesc CD_STREAM_BUILDER = ClassDesc.ofInternalName("java/util/stream/Stream$Builder");
    private static final ClassDesc CD_MAP = ClassDesc.ofInternalName("java/util/Map");
    private static final ClassDesc CD_FUNCTION = ClassDesc.ofInternalName("java/util/function/Function");
    private static final ClassDesc CD_BI_FUNCTION = ClassDesc.ofInternalName("java/util/function/BiFunction");
    private static final ClassDesc CD_SUPPLIER = ClassDesc.ofInternalName("java/util/function/Supplier");
    private static final ClassDesc CD_FUNCTION_ARR = ClassDesc.ofDescriptor("[Ljava/util/function/Function;");
    private static final ClassDesc CD_INT_FUNCTION = ClassDesc.ofInternalName("java/util/function/IntFunction");
    private static final ClassDesc CD_INTEGER = ClassDesc.ofInternalName("java/lang/Integer");
    private static final ClassDesc CD_OBJECT = ClassDesc.ofInternalName("java/lang/Object");
    private static final ClassDesc CD_OBJECT_ARR = ClassDesc.ofDescriptor("[Ljava/lang/Object;");

    private static final String RESOLVED_FIELD = "fastdfu$resolved";
    private static final String RESOLVE_METHOD = "fastdfu$resolve";
    private static final String ENTRY_FIELD = "fastdfu$entry";
    private static final String HASH_FIELD = "fastdfu$hashCode";
    private static final int UPCAST_MAX_SLOTS = 12; // 24 elements: {token0, opt0, ...}
    private static final int COMP_OPTIC_CACHE_MAX_LEN = 16; // 8 elements: {prof0, fn0, ...}

    private static final DirectMethodHandleDesc LAMBDA_BSM = ConstantDescs.ofCallsiteBootstrap(
            ClassDesc.ofInternalName("java/lang/invoke/LambdaMetafactory"),
            "metafactory",
            ConstantDescs.CD_CallSite,
            ConstantDescs.CD_MethodType,
            ConstantDescs.CD_MethodHandle,
            ConstantDescs.CD_MethodType);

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

    /**
     * Fast {@code %s}-only replacement for {@link String#format(String, Object[])} called from patched
     * {@code FieldFinder$Matcher} and {@code NamedChoiceFinder$Matcher}. Falls back to {@link String#format}
     * for any other format specifier so output is 100% identical.
     */
    public static String fastFormat(String fmt, Object[] args) {
        if (fmt == null || args == null) {
            return String.format(fmt, args);
        }
        int len = fmt.length();
        int first = fmt.indexOf('%');
        if (first < 0) {
            return fmt;
        }
        StringBuilder sb = new StringBuilder(len + 64);
        int pos = 0;
        int argIdx = 0;
        int idx = first;
        while (idx >= 0) {
            if (idx + 1 >= len || fmt.charAt(idx + 1) != 's' || argIdx >= args.length) {
                return String.format(fmt, args);
            }
            sb.append(fmt, pos, idx);
            sb.append(String.valueOf(args[argIdx++]));
            pos = idx + 2;
            idx = fmt.indexOf('%', pos);
        }
        sb.append(fmt, pos, len);
        return sb.toString();
    }

    /**
     * Copy-on-write append/evict for small immutable {@code {key0, val0, ...}} cache arrays published
     * via a single {@code volatile} reference. Never mutates {@code old}.
     */
    public static Object[] putCowSlot(Object[] old, Object key, Object value, int maxArrayLen) {
        if (old == null) {
            return new Object[] { key, value };
        }
        int len = old.length;
        if (len < maxArrayLen) {
            Object[] next = new Object[len + 2];
            System.arraycopy(old, 0, next, 0, len);
            next[len] = key;
            next[len + 1] = value;
            return next;
        }
        Object[] next = new Object[maxArrayLen];
        System.arraycopy(old, 2, next, 0, maxArrayLen - 2);
        next[maxArrayLen - 2] = key;
        next[maxArrayLen - 1] = value;
        return next;
    }

    /**
     * Copy-on-write append/evict for small immutable {@code {k1, k2, val, ...}} cache arrays published
     * via a single {@code volatile} reference. Never mutates {@code old}.
     */
    public static Object[] putCowTriple(Object[] old, Object key1, Object key2, Object value, int maxArrayLen) {
        if (old == null) {
            return new Object[] { key1, key2, value };
        }
        int len = old.length;
        if (len < maxArrayLen) {
            Object[] next = new Object[len + 3];
            System.arraycopy(old, 0, next, 0, len);
            next[len] = key1;
            next[len + 1] = key2;
            next[len + 2] = value;
            return next;
        }
        Object[] next = new Object[maxArrayLen];
        System.arraycopy(old, 3, next, 0, maxArrayLen - 3);
        next[maxArrayLen - 3] = key1;
        next[maxArrayLen - 2] = key2;
        next[maxArrayLen - 1] = value;
        return next;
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

    public static boolean isFieldFinderMatcherPatched() {
        return fieldFinderMatcherPatched;
    }

    public static boolean isNamedChoiceFinderPatched() {
        return namedChoiceFinderPatched;
    }

    public static boolean isNamedChoiceMatcherPatched() {
        return namedChoiceMatcherPatched;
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

    public static boolean isFunctionTypePatched() {
        return functionTypePatched;
    }

    public static boolean isFunctionTypeInstancePatched() {
        return functionTypeInstancePatched;
    }

    public static boolean isTypedPatched() {
        return typedPatched;
    }

    public static boolean isTraversalInstance1Patched() {
        return traversalInstance1Patched;
    }

    public static boolean isListTraversalPatched() {
        return listTraversalPatched;
    }

    public static boolean isPairInstancePatched() {
        return pairInstancePatched;
    }

    public static boolean isListCodecDecoderStatePatched() {
        return listCodecDecoderStatePatched;
    }

    public static boolean isPairCodecPatched() {
        return pairCodecPatched;
    }

    public static boolean isEitherCodecPatched() {
        return eitherCodecPatched;
    }

    public static boolean isMapCodecCodecPatched() {
        return mapCodecCodecPatched;
    }

    public static boolean isNamedTypeCodecPatched() {
        return namedTypeCodecPatched;
    }

    public static boolean isOpticsClassPatched() {
        return opticsClassPatched;
    }

    public static boolean isAdapterPatched() {
        return adapterPatched;
    }

    public static boolean isCompositionOpticPatched() {
        return compositionOpticPatched;
    }

    public static boolean isDynamicPatched() {
        return dynamicPatched;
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
                || "com.mojang.datafixers.FieldFinder$Matcher".equals(binaryName)
                || "com.mojang.datafixers.NamedChoiceFinder".equals(binaryName)
                || "com.mojang.datafixers.NamedChoiceFinder$Matcher".equals(binaryName)
                || "com.mojang.datafixers.types.templates.TaggedChoice".equals(binaryName)
                || "com.mojang.datafixers.TypedOptic".equals(binaryName)
                || "com.mojang.datafixers.util.Either".equals(binaryName)
                || "com.mojang.datafixers.FunctionType".equals(binaryName)
                || "com.mojang.datafixers.FunctionType$Instance".equals(binaryName)
                || "com.mojang.datafixers.Typed".equals(binaryName)
                || "com.mojang.datafixers.optics.Traversal$Instance$1".equals(binaryName)
                || "com.mojang.datafixers.optics.ListTraversal".equals(binaryName)
                || "com.mojang.datafixers.util.Pair$Instance".equals(binaryName)
                || "com.mojang.serialization.codecs.ListCodec$DecoderState".equals(binaryName)
                || "com.mojang.serialization.codecs.PairCodec".equals(binaryName)
                || "com.mojang.serialization.codecs.EitherCodec".equals(binaryName)
                || "com.mojang.serialization.MapCodec$MapCodecCodec".equals(binaryName)
                || "com.mojang.datafixers.types.templates.Named$NamedType$1".equals(binaryName)
                || "com.mojang.datafixers.optics.Optics".equals(binaryName)
                || "com.mojang.datafixers.optics.Adapter".equals(binaryName)
                || "com.mojang.datafixers.optics.Optic$CompositionOptic".equals(binaryName)
                || "com.mojang.serialization.Dynamic".equals(binaryName)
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
            if (FIELD_FINDER_MATCHER_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchFinder", "true"))) {
                byte[] patched = patchStringFormat(classfileBuffer);
                fieldFinderMatcherPatched = true;
                return patched;
            }
            if (NAMED_CHOICE_FINDER_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchFinder", "true"))) {
                byte[] patched = patchOpticFinder(classfileBuffer, CD_NAMED_CHOICE_FINDER, CD_NAMED_CHOICE_MATCHER, 1);
                namedChoiceFinderPatched = true;
                return patched;
            }
            if (NAMED_CHOICE_MATCHER_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchFinder", "true"))) {
                byte[] patched = patchStringFormat(classfileBuffer);
                namedChoiceMatcherPatched = true;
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
            if (FUNCTION_TYPE_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchFuncType", "true"))) {
                byte[] patched = patchFunctionType(classfileBuffer);
                functionTypePatched = true;
                return patched;
            }
            if (FUNCTION_TYPE_INSTANCE_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchFuncType", "true"))) {
                byte[] patched = patchFunctionTypeInstance(classfileBuffer);
                functionTypeInstancePatched = true;
                return patched;
            }
            if (TYPED_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchTyped", "true"))) {
                byte[] patched = patchTyped(classfileBuffer);
                typedPatched = true;
                return patched;
            }
            if (TRAVERSAL_INST1_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchTraversal", "true"))) {
                byte[] patched = patchTraversalInstance1(classfileBuffer);
                traversalInstance1Patched = true;
                return patched;
            }
            if (LIST_TRAVERSAL_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchTraversal", "true"))) {
                byte[] patched = patchListTraversal(classfileBuffer);
                listTraversalPatched = true;
                return patched;
            }
            if (PAIR_INSTANCE_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchTraversal", "true"))) {
                byte[] patched = patchPairInstance(classfileBuffer);
                pairInstancePatched = true;
                return patched;
            }
            if (LIST_CODEC_DECODER_STATE_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchListCodec", "true"))) {
                byte[] patched = patchListCodecDecoderState(classfileBuffer);
                listCodecDecoderStatePatched = true;
                return patched;
            }
            if (PAIR_CODEC_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchPairCodec", "true"))) {
                byte[] patched = patchPairCodec(classfileBuffer);
                pairCodecPatched = true;
                return patched;
            }
            if (EITHER_CODEC_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchEitherCodec", "true"))) {
                byte[] patched = patchEitherCodec(classfileBuffer);
                eitherCodecPatched = true;
                return patched;
            }
            if (MAP_CODEC_CODEC_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchMapCodec", "true"))) {
                byte[] patched = patchMapCodecCodec(classfileBuffer);
                mapCodecCodecPatched = true;
                return patched;
            }
            if (NAMED_TYPE_CODEC_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchNamedType", "true"))) {
                byte[] patched = patchNamedTypeCodec(classfileBuffer);
                namedTypeCodecPatched = true;
                return patched;
            }
            if (OPTICS_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchOptics", "true"))) {
                byte[] patched = patchOpticsClass(classfileBuffer);
                opticsClassPatched = true;
                return patched;
            }
            if (ADAPTER_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchOptics", "true"))) {
                byte[] patched = patchAdapter(classfileBuffer);
                adapterPatched = true;
                return patched;
            }
            if (COMPOSITION_OPTIC_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchOptics", "true"))) {
                byte[] patched = patchCompositionOptic(classfileBuffer);
                compositionOpticPatched = true;
                return patched;
            }
            if (DYNAMIC_INTERNAL.equals(className)
                    && !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchDynamic", "true"))) {
                byte[] patched = patchDynamic(classfileBuffer);
                dynamicPatched = true;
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

        MethodTypeDesc compEval0Desc = MethodTypeDesc.of(CD_FUNCTION, CD_DYNAMIC_OPS);
        MethodTypeDesc compEval1Desc = MethodTypeDesc.of(CD_OBJECT, CD_DYNAMIC_OPS, CD_OBJECT);
        MethodTypeDesc flattenDesc = MethodTypeDesc.of(CD_POINT_FREE_ARR, CD_POINT_FREE_ARR);
        MethodTypeDesc appendFlatDesc = MethodTypeDesc.of(
                ClassDesc.ofDescriptor("V"), CD_POINT_FREE_ARR, CD_LIST, ClassDesc.ofDescriptor("I"));
        MethodTypeDesc pairForDesc = MethodTypeDesc.of(CD_OBJECT_ARR, CD_DYNAMIC_OPS);
        MethodTypeDesc applyImplDesc = MethodTypeDesc.of(CD_OBJECT, CD_POINT_FREE_ARR, CD_FUNCTION_ARR, CD_DYNAMIC_OPS, CD_OBJECT);
        DynamicCallSiteDesc applyCS = ftCallSite(CD_COMP, "fastdfu$apply", applyImplDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_POINT_FREE_ARR, CD_FUNCTION_ARR, CD_DYNAMIC_OPS));

        ClassTransform compTransform = ClassTransform.dropping(
                ce -> isMethod(ce, "lambda$eval$0", compEval0Desc)
                        || isMethod(ce, "lambda$eval$1", compEval1Desc))
                .andThen(ClassTransform.endHandler(cb -> {
                    addEntryField(cb);

                    // private static void fastdfu$appendFlat(PointFree[] src, List out, int depth)
                    cb.withMethodBody(
                            "fastdfu$appendFlat",
                            appendFlatDesc,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
                            code -> {
                                Label loopStart = code.newLabel();
                                Label loopDone = code.newLabel();
                                Label addLeaf = code.newLabel();
                                Label next = code.newLabel();

                                code.iconst_0();
                                code.istore(3);
                                code.labelBinding(loopStart);
                                code.iload(3);
                                code.aload(0);
                                code.arraylength();
                                code.if_icmpge(loopDone);

                                code.aload(0);
                                code.iload(3);
                                code.aaload();
                                code.astore(4);
                                code.aload(4);
                                code.instanceOf(CD_COMP);
                                code.ifeq(addLeaf);
                                code.iload(2);
                                code.ldc(16);
                                code.if_icmpge(addLeaf);

                                code.aload(4);
                                code.checkcast(CD_COMP);
                                code.getfield(CD_COMP, "functions", CD_POINT_FREE_ARR);
                                code.aload(1);
                                code.iload(2);
                                code.iconst_1();
                                code.iadd();
                                code.invokestatic(CD_COMP, "fastdfu$appendFlat", appendFlatDesc);
                                code.goto_(next);

                                code.labelBinding(addLeaf);
                                code.aload(1);
                                code.aload(4);
                                code.invokeinterface(CD_LIST, "add", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_OBJECT));
                                code.pop();

                                code.labelBinding(next);
                                code.iinc(3, 1);
                                code.goto_(loopStart);

                                code.labelBinding(loopDone);
                                code.return_();
                            });

                    // private static PointFree[] fastdfu$flatten(PointFree[] src)
                    cb.withMethodBody(
                            "fastdfu$flatten",
                            flattenDesc,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
                            code -> {
                                Label scanLoop = code.newLabel();
                                Label foundNested = code.newLabel();
                                Label noNested = code.newLabel();

                                code.iconst_0();
                                code.istore(1);
                                code.labelBinding(scanLoop);
                                code.iload(1);
                                code.aload(0);
                                code.arraylength();
                                code.if_icmpge(noNested);
                                code.aload(0);
                                code.iload(1);
                                code.aaload();
                                code.instanceOf(CD_COMP);
                                code.ifne(foundNested);
                                code.iinc(1, 1);
                                code.goto_(scanLoop);

                                code.labelBinding(noNested);
                                code.aload(0);
                                code.areturn();

                                code.labelBinding(foundNested);
                                code.new_(CD_ARRAY_LIST);
                                code.dup();
                                code.aload(0);
                                code.arraylength();
                                code.iconst_4();
                                code.iadd();
                                code.invokespecial(CD_ARRAY_LIST, "<init>", MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), ClassDesc.ofDescriptor("I")));
                                code.astore(2);
                                code.aload(0);
                                code.aload(2);
                                code.iconst_0();
                                code.invokestatic(CD_COMP, "fastdfu$appendFlat", appendFlatDesc);
                                code.aload(2);
                                code.aload(2);
                                code.invokevirtual(CD_ARRAY_LIST, "size", MethodTypeDesc.of(ClassDesc.ofDescriptor("I")));
                                code.anewarray(CD_POINT_FREE);
                                code.invokevirtual(CD_ARRAY_LIST, "toArray", MethodTypeDesc.of(CD_OBJECT_ARR, CD_OBJECT_ARR));
                                code.checkcast(CD_POINT_FREE_ARR);
                                code.areturn();
                            });

                    // private Object[] fastdfu$pairFor(DynamicOps ops) -> {flat PointFree[], compiled Function[]}
                    cb.withMethodBody(
                            "fastdfu$pairFor",
                            pairForDesc,
                            ClassFile.ACC_PRIVATE,
                            code -> {
                                final int opsSlot = 1;
                                final int entrySlot = 2;
                                final int flatSlot = 3;
                                final int compiledSlot = 4;
                                final int pairSlot = 5;
                                Label cacheMiss = code.newLabel();

                                emitEntryLookup(code, CD_COMP, opsSlot, entrySlot, cacheMiss);
                                code.checkcast(CD_OBJECT_ARR);
                                code.areturn();

                                code.labelBinding(cacheMiss);
                                code.aload(0);
                                code.getfield(CD_COMP, "functions", CD_POINT_FREE_ARR);
                                code.invokestatic(CD_COMP, "fastdfu$flatten", flattenDesc);
                                code.astore(flatSlot);
                                code.aload(flatSlot);
                                code.arraylength();
                                code.anewarray(CD_FUNCTION);
                                code.astore(compiledSlot);
                                code.iconst_2();
                                code.anewarray(CD_OBJECT);
                                code.dup();
                                code.iconst_0();
                                code.aload(flatSlot);
                                code.aastore();
                                code.dup();
                                code.iconst_1();
                                code.aload(compiledSlot);
                                code.aastore();
                                code.astore(pairSlot);
                                emitEntryStore(code, CD_COMP, opsSlot, pairSlot);
                                code.aload(pairSlot);
                                code.areturn();
                            });

                    // private static Object fastdfu$apply(PointFree[] flat, Function[] compiled, DynamicOps ops, Object input)
                    cb.withMethodBody(
                            "fastdfu$apply",
                            applyImplDesc,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
                            code -> {
                                final int flatSlot = 0;
                                final int compiledSlot = 1;
                                final int opsSlot = 2;
                                final int inputSlot = 3;
                                final int curSlot = 4;
                                final int idxSlot = 5;
                                final int fnSlot = 6;
                                Label loopStart = code.newLabel();
                                Label loopDone = code.newLabel();
                                Label fnReady = code.newLabel();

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

                                code.aload(flatSlot);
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

                    // private Function lambda$eval$0(DynamicOps ops) — returns FunctionType directly.
                    cb.withMethodBody(
                            "lambda$eval$0",
                            compEval0Desc,
                            ClassFile.ACC_PRIVATE,
                            code -> {
                                code.aload(0);
                                code.aload(1);
                                code.invokespecial(CD_COMP, "fastdfu$pairFor", pairForDesc);
                                code.astore(2);
                                code.aload(2);
                                code.iconst_0();
                                code.aaload();
                                code.checkcast(CD_POINT_FREE_ARR);
                                code.aload(2);
                                code.iconst_1();
                                code.aaload();
                                code.checkcast(CD_FUNCTION_ARR);
                                code.aload(1);
                                code.invokedynamic(applyCS);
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
        MethodTypeDesc applyOpticDesc = MethodTypeDesc.of(CD_APP2, CD_TYPE_TOKEN, CD_APP, CD_APP2);
        MethodTypeDesc canonicalInitDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_SET, CD_LIST);
        MethodTypeDesc elemGetterDesc = MethodTypeDesc.of(CD_TYPED_OPTIC_ELEMENT);
        MethodTypeDesc instanceOfDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_COLLECTION, CD_TYPE_TOKEN);
        MethodTypeDesc getSubDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("I"), CD_OBJECT, CD_OBJECT);
        MethodTypeDesc putSubDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_OBJECT, CD_OBJECT, ClassDesc.ofDescriptor("Z"));
        MethodTypeDesc isSuperDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_TYPE_TOKEN);
        MethodTypeDesc putCowDesc = MethodTypeDesc.of(
                CD_OBJECT_ARR, CD_OBJECT_ARR, CD_OBJECT, CD_OBJECT, ClassDesc.ofDescriptor("I"));
        final int maxArrayLen = UPCAST_MAX_SLOTS * 2;
        final boolean useCompAppliedCache = !"false".equalsIgnoreCase(System.getProperty("fastdfu.patchOptics", "true"));

        InvokeDynamicInstruction applyErrIndyInstr = null;
        if (useCompAppliedCache) {
            for (MethodModel m : model.methods()) {
                if (m.methodName().stringValue().equals("apply")
                        && m.methodType().stringValue().equals(applyOpticDesc.descriptorString())) {
                    for (CodeElement el : m.code().orElseThrow()) {
                        if (el instanceof InvokeDynamicInstruction indy) {
                            applyErrIndyInstr = indy;
                            break;
                        }
                    }
                }
            }
        }
        final DynamicCallSiteDesc origApplyErrIndy = applyErrIndyInstr != null ? applyErrIndyInstr.invokedynamic().asSymbol() : null;

        ClassTransform transform = ((ClassTransform) (cb, ce) -> {
            if (origApplyErrIndy != null && isMethod(ce, "apply", applyOpticDesc)) {
                cb.withMethodBody("apply", applyOpticDesc, ClassFile.ACC_PUBLIC, code -> {
                    Label notComp = code.newLabel();
                    code.aload(0);
                    code.aload(1);
                    code.invokevirtual(CD_TYPED_OPTIC, "upCast", upCastDesc);
                    code.invokedynamic(origApplyErrIndy);
                    code.invokevirtual(CD_OPTIONAL, "orElseThrow", MethodTypeDesc.of(CD_OBJECT, CD_SUPPLIER));
                    code.checkcast(CD_OPTIC);
                    code.astore(4);

                    code.aload(4);
                    code.instanceOf(CD_COMPOSITION_OPTIC);
                    code.ifeq(notComp);
                    code.aload(4);
                    code.checkcast(CD_COMPOSITION_OPTIC);
                    code.aload(2);
                    code.aload(3);
                    code.invokevirtual(CD_COMPOSITION_OPTIC, "fastdfu$evalAndApply",
                            MethodTypeDesc.of(CD_APP2, CD_APP, CD_APP2));
                    code.areturn();

                    code.labelBinding(notComp);
                    code.aload(4);
                    code.aload(2);
                    code.invokeinterface(CD_OPTIC, "eval", MethodTypeDesc.of(CD_FUNCTION, CD_APP));
                    code.aload(3);
                    code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                    code.checkcast(CD_APP2);
                    code.areturn();
                });
                return;
            }
            if (isMethod(ce, "<init>", canonicalInitDesc)) {
                MethodModel orig = (MethodModel) ce;
                cb.transformMethod(orig, (mb, me) -> {
                    if (me instanceof CodeModel cm) {
                        mb.transformCode(cm, (code, el) -> {
                            if (el instanceof java.lang.classfile.instruction.ReturnInstruction) {
                                int sizeSlot = code.allocateLocal(TypeKind.INT);
                                Label empty = code.newLabel();
                                Label done = code.newLabel();
                                code.aload(2);
                                code.ifnull(empty);
                                code.aload(2);
                                code.invokeinterface(CD_LIST, "size", MethodTypeDesc.of(ClassDesc.ofDescriptor("I")));
                                code.istore(sizeSlot);
                                code.iload(sizeSlot);
                                code.ifeq(empty);
                                code.aload(0);
                                code.aload(2);
                                code.iconst_0();
                                code.invokeinterface(CD_LIST, "get", MethodTypeDesc.of(CD_OBJECT, ClassDesc.ofDescriptor("I")));
                                code.checkcast(CD_TYPED_OPTIC_ELEMENT);
                                code.putfield(CD_TYPED_OPTIC, "fastdfu$first", CD_TYPED_OPTIC_ELEMENT);
                                code.aload(0);
                                code.aload(2);
                                code.iload(sizeSlot);
                                code.iconst_1();
                                code.isub();
                                code.invokeinterface(CD_LIST, "get", MethodTypeDesc.of(CD_OBJECT, ClassDesc.ofDescriptor("I")));
                                code.checkcast(CD_TYPED_OPTIC_ELEMENT);
                                code.putfield(CD_TYPED_OPTIC, "fastdfu$last", CD_TYPED_OPTIC_ELEMENT);
                                code.goto_(done);

                                code.labelBinding(empty);
                                code.aload(0);
                                code.aconst_null();
                                code.putfield(CD_TYPED_OPTIC, "fastdfu$first", CD_TYPED_OPTIC_ELEMENT);
                                code.aload(0);
                                code.aconst_null();
                                code.putfield(CD_TYPED_OPTIC, "fastdfu$last", CD_TYPED_OPTIC_ELEMENT);
                                code.labelBinding(done);
                            }
                            code.with(el);
                        });
                    } else {
                        mb.with(me);
                    }
                });
                return;
            }
            if (isMethod(ce, "outermostElement", elemGetterDesc)) {
                cb.withMethodBody("outermostElement", elemGetterDesc, ClassFile.ACC_PRIVATE, code -> {
                    Label fallback = code.newLabel();
                    code.aload(0);
                    code.getfield(CD_TYPED_OPTIC, "fastdfu$first", CD_TYPED_OPTIC_ELEMENT);
                    code.dup();
                    code.ifnull(fallback);
                    code.areturn();
                    code.labelBinding(fallback);
                    code.pop();
                    code.aload(0);
                    code.getfield(CD_TYPED_OPTIC, "elements", CD_LIST);
                    code.iconst_0();
                    code.invokeinterface(CD_LIST, "get", MethodTypeDesc.of(CD_OBJECT, ClassDesc.ofDescriptor("I")));
                    code.checkcast(CD_TYPED_OPTIC_ELEMENT);
                    code.areturn();
                });
                return;
            }
            if (isMethod(ce, "innermostElement", elemGetterDesc)) {
                cb.withMethodBody("innermostElement", elemGetterDesc, ClassFile.ACC_PRIVATE, code -> {
                    Label fallback = code.newLabel();
                    code.aload(0);
                    code.getfield(CD_TYPED_OPTIC, "fastdfu$last", CD_TYPED_OPTIC_ELEMENT);
                    code.dup();
                    code.ifnull(fallback);
                    code.areturn();
                    code.labelBinding(fallback);
                    code.pop();
                    code.aload(0);
                    code.getfield(CD_TYPED_OPTIC, "elements", CD_LIST);
                    code.dup();
                    code.invokeinterface(CD_LIST, "size", MethodTypeDesc.of(ClassDesc.ofDescriptor("I")));
                    code.iconst_1();
                    code.isub();
                    code.invokeinterface(CD_LIST, "get", MethodTypeDesc.of(CD_OBJECT, ClassDesc.ofDescriptor("I")));
                    code.checkcast(CD_TYPED_OPTIC_ELEMENT);
                    code.areturn();
                });
                return;
            }
            if (isMethod(ce, "upCast", upCastDesc)) {
                // Zero-stream slow path: mirrors stock upCast without Collection.stream()/Collectors.toList().
                cb.withMethodBody(
                        "fastdfu$upCastSlow",
                        upCastDesc,
                        ClassFile.ACC_PRIVATE,
                        code -> {
                            final int tokenSlot = 1;
                            final int elemsSlot = 2;
                            final int sizeSlot = 3;
                            final int listSlot = 4;
                            final int idxSlot = 5;
                            Label notSingle = code.newLabel();
                            Label loopStart = code.newLabel();
                            Label loopDone = code.newLabel();

                            code.aload(0);
                            code.getfield(CD_TYPED_OPTIC, "bounds", CD_SET);
                            code.aload(tokenSlot);
                            code.invokestatic(CD_TYPED_OPTIC, "instanceOf", instanceOfDesc);
                            Label matched = code.newLabel();
                            code.ifne(matched);
                            code.invokestatic(CD_OPTIONAL, "empty", MethodTypeDesc.of(CD_OPTIONAL));
                            code.areturn();

                            code.labelBinding(matched);
                            code.aload(0);
                            code.getfield(CD_TYPED_OPTIC, "elements", CD_LIST);
                            code.astore(elemsSlot);
                            code.aload(elemsSlot);
                            code.invokeinterface(CD_LIST, "size", MethodTypeDesc.of(ClassDesc.ofDescriptor("I")));
                            code.istore(sizeSlot);
                            code.iload(sizeSlot);
                            code.iconst_1();
                            code.if_icmpne(notSingle);

                            code.aload(elemsSlot);
                            code.iconst_0();
                            code.invokeinterface(CD_LIST, "get", MethodTypeDesc.of(CD_OBJECT, ClassDesc.ofDescriptor("I")));
                            code.checkcast(CD_TYPED_OPTIC_ELEMENT);
                            code.invokevirtual(CD_TYPED_OPTIC_ELEMENT, "optic", MethodTypeDesc.of(CD_OPTIC));
                            code.invokestatic(CD_OPTIONAL, "of", MethodTypeDesc.of(CD_OPTIONAL, CD_OBJECT));
                            code.areturn();

                            code.labelBinding(notSingle);
                            code.new_(CD_ARRAY_LIST);
                            code.dup();
                            code.iload(sizeSlot);
                            code.invokespecial(CD_ARRAY_LIST, "<init>", MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), ClassDesc.ofDescriptor("I")));
                            code.astore(listSlot);
                            code.iconst_0();
                            code.istore(idxSlot);

                            code.labelBinding(loopStart);
                            code.iload(idxSlot);
                            code.iload(sizeSlot);
                            code.if_icmpge(loopDone);
                            code.aload(listSlot);
                            code.aload(elemsSlot);
                            code.iload(idxSlot);
                            code.invokeinterface(CD_LIST, "get", MethodTypeDesc.of(CD_OBJECT, ClassDesc.ofDescriptor("I")));
                            code.checkcast(CD_TYPED_OPTIC_ELEMENT);
                            code.invokevirtual(CD_TYPED_OPTIC_ELEMENT, "optic", MethodTypeDesc.of(CD_OPTIC));
                            code.invokevirtual(CD_ARRAY_LIST, "add", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_OBJECT));
                            code.pop();
                            code.iinc(idxSlot, 1);
                            code.goto_(loopStart);

                            code.labelBinding(loopDone);
                            code.new_(CD_COMPOSITION_OPTIC);
                            code.dup();
                            code.aload(listSlot);
                            code.invokespecial(CD_COMPOSITION_OPTIC, "<init>", MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_LIST));
                            code.invokestatic(CD_OPTIONAL, "of", MethodTypeDesc.of(CD_OPTIONAL, CD_OBJECT));
                            code.areturn();
                        });

                // Copy-on-write immutable multi-slot cache {tok0, res0, ...} published via single volatile field.
                cb.withMethodBody(
                        "upCast",
                        upCastDesc,
                        ClassFile.ACC_PUBLIC,
                        code -> {
                            final int tokenSlot = 1;
                            final int slotLocal = 2;
                            final int idxLocal = 3;
                            final int resLocal = 4;
                            Label scanLoop = code.newLabel();
                            Label nextPair = code.newLabel();
                            Label miss = code.newLabel();

                            code.aload(0);
                            code.getfield(CD_TYPED_OPTIC, "fastdfu$upCastSlot", CD_OBJECT_ARR);
                            code.astore(slotLocal);
                            code.aload(slotLocal);
                            code.ifnull(miss);

                            code.iconst_0();
                            code.istore(idxLocal);
                            code.labelBinding(scanLoop);
                            code.iload(idxLocal);
                            code.aload(slotLocal);
                            code.arraylength();
                            code.if_icmpge(miss);

                            code.aload(slotLocal);
                            code.iload(idxLocal);
                            code.aaload();
                            code.aload(tokenSlot);
                            code.if_acmpne(nextPair);
                            code.aload(slotLocal);
                            code.iload(idxLocal);
                            code.iconst_1();
                            code.iadd();
                            code.aaload();
                            code.checkcast(CD_OPTIONAL);
                            code.areturn();

                            code.labelBinding(nextPair);
                            code.iinc(idxLocal, 2);
                            code.goto_(scanLoop);

                            code.labelBinding(miss);
                            code.aload(0);
                            code.aload(tokenSlot);
                            code.invokespecial(CD_TYPED_OPTIC, "fastdfu$upCastSlow", upCastDesc);
                            code.astore(resLocal);

                            code.aload(0);
                            code.aload(slotLocal);
                            code.aload(tokenSlot);
                            code.aload(resLocal);
                            code.ldc(maxArrayLen);
                            code.invokestatic(CD_AGENT, "putCowSlot", putCowDesc);
                            code.putfield(CD_TYPED_OPTIC, "fastdfu$upCastSlot", CD_OBJECT_ARR);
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
                    CD_OBJECT_ARR,
                    ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);
            cb.withField(
                    "fastdfu$first",
                    CD_TYPED_OPTIC_ELEMENT,
                    ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL | ClassFile.ACC_TRANSIENT);
            cb.withField(
                    "fastdfu$last",
                    CD_TYPED_OPTIC_ELEMENT,
                    ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL | ClassFile.ACC_TRANSIENT);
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

    static byte[] patchFunctionType(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc createDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION);
        InvokeDynamicInstruction wrapIndy = null;
        for (MethodModel m : model.methods()) {
            if (m.methodName().stringValue().equals("create")
                    && m.methodType().stringValue().equals(createDesc.descriptorString())) {
                for (CodeElement el : m.code().orElseThrow()) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        wrapIndy = indy;
                        break;
                    }
                }
            }
        }
        if (wrapIndy == null) {
            throw new IllegalStateException("Expected invokedynamic in FunctionType.create");
        }
        final DynamicCallSiteDesc origWrap = wrapIndy.invokedynamic().asSymbol();

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "create", createDesc))
                .andThen(ClassTransform.endHandler(cb -> cb.withMethodBody(
                        "create",
                        createDesc,
                        ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                        code -> {
                            Label wrap = code.newLabel();
                            code.aload(0);
                            code.invokestatic(CD_OBJECTS, "requireNonNull", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                            code.pop();
                            code.aload(0);
                            code.instanceOf(CD_FUNCTION_TYPE);
                            code.ifeq(wrap);
                            code.aload(0);
                            code.checkcast(CD_FUNCTION_TYPE);
                            code.areturn();

                            code.labelBinding(wrap);
                            code.aload(0);
                            code.invokedynamic(origWrap);
                            code.areturn();
                        })));
        return cf.transformClass(model, transform);
    }

    static byte[] patchFunctionTypeInstance(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc dimapDesc = MethodTypeDesc.of(CD_APP2, CD_FUNCTION, CD_FUNCTION, CD_APP2);
        MethodTypeDesc app2UnaryDesc = MethodTypeDesc.of(CD_APP2, CD_APP2);
        MethodTypeDesc wanderMethodDesc = MethodTypeDesc.of(CD_APP2, CD_WANDER, CD_APP2);
        MethodTypeDesc pairStepDesc = MethodTypeDesc.of(CD_PAIR, CD_APP2, CD_PAIR);
        MethodTypeDesc eitherStepDesc = MethodTypeDesc.of(CD_EITHER, CD_APP2, CD_EITHER);
        MethodTypeDesc oldWander0Desc = MethodTypeDesc.of(CD_OBJECT, CD_WANDER, CD_APP2, CD_OBJECT);
        MethodTypeDesc oldWander1Desc = MethodTypeDesc.of(CD_APP, CD_APP2, CD_OBJECT);
        MethodTypeDesc getFuncDesc = MethodTypeDesc.of(CD_FUNCTION, CD_APP2);
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc objGetterDesc = MethodTypeDesc.of(CD_OBJECT);
        MethodTypeDesc pairOfDesc = MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT);
        MethodTypeDesc eitherMapDesc = MethodTypeDesc.of(CD_EITHER, CD_FUNCTION);
        MethodTypeDesc fnUnaryDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION, CD_OBJECT);
        MethodTypeDesc fnBinaryDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION, CD_FUNCTION, CD_OBJECT);
        MethodTypeDesc fnTernaryDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION, CD_FUNCTION, CD_FUNCTION, CD_OBJECT);
        MethodTypeDesc ftUnaryDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION_TYPE, CD_OBJECT);

        DynamicCallSiteDesc dimapPostCS = ftCallSite(CD_FUNCTION_TYPE_INSTANCE, "fastdfu$dimapPost", fnBinaryDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION, CD_FUNCTION));
        DynamicCallSiteDesc dimapPreCS = ftCallSite(CD_FUNCTION_TYPE_INSTANCE, "fastdfu$dimapPre", fnBinaryDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION, CD_FUNCTION));
        DynamicCallSiteDesc dimapBothCS = ftCallSite(CD_FUNCTION_TYPE_INSTANCE, "fastdfu$dimapBoth", fnTernaryDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION, CD_FUNCTION, CD_FUNCTION));
        DynamicCallSiteDesc firstCS = ftCallSite(CD_FUNCTION_TYPE_INSTANCE, "fastdfu$applyFirst", fnUnaryDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION));
        DynamicCallSiteDesc secondCS = ftCallSite(CD_FUNCTION_TYPE_INSTANCE, "fastdfu$applySecond", fnUnaryDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION));
        DynamicCallSiteDesc leftCS = ftCallSite(CD_FUNCTION_TYPE_INSTANCE, "fastdfu$applyLeft", fnUnaryDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION));
        DynamicCallSiteDesc rightCS = ftCallSite(CD_FUNCTION_TYPE_INSTANCE, "fastdfu$applyRight", fnUnaryDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION));
        DynamicCallSiteDesc liftIdFCS = ftCallSite(CD_FUNCTION_TYPE_INSTANCE, "fastdfu$liftIdF", fnUnaryDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION));
        DynamicCallSiteDesc wanderCS = ftCallSite(CD_FUNCTION_TYPE_INSTANCE, "fastdfu$applyWander", ftUnaryDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION_TYPE));

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "lambda$dimap$0", dimapDesc)
                        || isMethod(ce, "first", app2UnaryDesc)
                        || isMethod(ce, "second", app2UnaryDesc)
                        || isMethod(ce, "left", app2UnaryDesc)
                        || isMethod(ce, "right", app2UnaryDesc)
                        || isMethod(ce, "wander", wanderMethodDesc)
                        || isMethod(ce, "lambda$first$0", pairStepDesc)
                        || isMethod(ce, "lambda$second$0", pairStepDesc)
                        || isMethod(ce, "lambda$left$0", eitherStepDesc)
                        || isMethod(ce, "lambda$right$0", eitherStepDesc)
                        || isMethod(ce, "lambda$wander$0", oldWander0Desc)
                        || isMethod(ce, "lambda$wander$1", oldWander1Desc))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withMethodBody("fastdfu$dimapPost", fnBinaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.aload(2);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$dimapPre", fnBinaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.aload(2);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$dimapBoth", fnTernaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.aload(2);
                        code.aload(3);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$applyFirst", fnUnaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        Label unchanged = code.newLabel();
                        code.aload(1);
                        code.checkcast(CD_PAIR);
                        code.astore(2);
                        code.aload(2);
                        code.invokevirtual(CD_PAIR, "getFirst", objGetterDesc);
                        code.astore(3);
                        code.aload(0);
                        code.aload(3);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.astore(4);
                        code.aload(4);
                        code.aload(3);
                        code.if_acmpeq(unchanged);
                        code.aload(4);
                        code.aload(2);
                        code.invokevirtual(CD_PAIR, "getSecond", objGetterDesc);
                        code.invokestatic(CD_PAIR, "of", pairOfDesc);
                        code.areturn();
                        code.labelBinding(unchanged);
                        code.aload(2);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$applySecond", fnUnaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        Label unchanged = code.newLabel();
                        code.aload(1);
                        code.checkcast(CD_PAIR);
                        code.astore(2);
                        code.aload(2);
                        code.invokevirtual(CD_PAIR, "getSecond", objGetterDesc);
                        code.astore(3);
                        code.aload(0);
                        code.aload(3);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.astore(4);
                        code.aload(4);
                        code.aload(3);
                        code.if_acmpeq(unchanged);
                        code.aload(2);
                        code.invokevirtual(CD_PAIR, "getFirst", objGetterDesc);
                        code.aload(4);
                        code.invokestatic(CD_PAIR, "of", pairOfDesc);
                        code.areturn();
                        code.labelBinding(unchanged);
                        code.aload(2);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$applyLeft", fnUnaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(1);
                        code.checkcast(CD_EITHER);
                        code.aload(0);
                        code.invokevirtual(CD_EITHER, "mapLeft", eitherMapDesc);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$applyRight", fnUnaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(1);
                        code.checkcast(CD_EITHER);
                        code.aload(0);
                        code.invokevirtual(CD_EITHER, "mapRight", eitherMapDesc);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$liftIdF", fnUnaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokestatic(CD_IDF, "create", MethodTypeDesc.of(CD_IDF, CD_OBJECT));
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$applyWander", ftUnaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.invokeinterface(CD_FUNCTION_TYPE, "apply", applyDesc);
                        code.checkcast(CD_APP);
                        code.invokestatic(CD_IDF, "get", MethodTypeDesc.of(CD_OBJECT, CD_APP));
                        code.areturn();
                    });

                    // private static App2 lambda$dimap$0(Function post, Function pre, App2 app)
                    cb.withMethodBody("lambda$dimap$0", dimapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        Label notBothId = code.newLabel();
                        Label notPreId = code.newLabel();
                        Label notPostId = code.newLabel();

                        code.aload(2);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.astore(3);
                        code.invokestatic(CD_FUNCTION, "identity", MethodTypeDesc.of(CD_FUNCTION), true);
                        code.astore(4);

                        code.aload(1);
                        code.aload(4);
                        code.if_acmpne(notBothId);
                        code.aload(0);
                        code.aload(4);
                        code.if_acmpne(notPostId);
                        code.aload(3);
                        code.checkcast(CD_FUNCTION_TYPE);
                        code.areturn();

                        code.labelBinding(notPostId);
                        code.aload(0);
                        code.aload(3);
                        code.invokedynamic(dimapPostCS);
                        code.areturn();

                        code.labelBinding(notBothId);
                        code.aload(0);
                        code.aload(4);
                        code.if_acmpne(notPreId);
                        code.aload(3);
                        code.aload(1);
                        code.invokedynamic(dimapPreCS);
                        code.areturn();

                        code.labelBinding(notPreId);
                        code.aload(0);
                        code.aload(3);
                        code.aload(1);
                        code.invokedynamic(dimapBothCS);
                        code.areturn();
                    });

                    // public App2 first(App2 app)
                    cb.withMethodBody("first", app2UnaryDesc, ClassFile.ACC_PUBLIC, code -> {
                        code.aload(1);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.invokedynamic(firstCS);
                        code.areturn();
                    });

                    // public App2 second(App2 app)
                    cb.withMethodBody("second", app2UnaryDesc, ClassFile.ACC_PUBLIC, code -> {
                        code.aload(1);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.invokedynamic(secondCS);
                        code.areturn();
                    });

                    // public App2 left(App2 app)
                    cb.withMethodBody("left", app2UnaryDesc, ClassFile.ACC_PUBLIC, code -> {
                        code.aload(1);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.invokedynamic(leftCS);
                        code.areturn();
                    });

                    // public App2 right(App2 app)
                    cb.withMethodBody("right", app2UnaryDesc, ClassFile.ACC_PUBLIC, code -> {
                        code.aload(1);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.invokedynamic(rightCS);
                        code.areturn();
                    });

                    // public App2 wander(Wander wander, App2 app) — hoist Optics.getFunc and wander.wander once.
                    cb.withMethodBody("wander", wanderMethodDesc, ClassFile.ACC_PUBLIC, code -> {
                        code.aload(2);
                        code.invokestatic(CD_OPTICS, "getFunc", getFuncDesc);
                        code.invokedynamic(liftIdFCS);
                        code.astore(3);
                        code.aload(1);
                        code.getstatic(CD_IDF_INSTANCE, "INSTANCE", CD_IDF_INSTANCE);
                        code.aload(3);
                        code.invokeinterface(CD_WANDER, "wander",
                                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_APPLICATIVE, CD_FUNCTION_TYPE));
                        code.invokedynamic(wanderCS);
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
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc objGetterDesc = MethodTypeDesc.of(CD_OBJECT);
        MethodTypeDesc pairOfDesc = MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT);
        MethodTypeDesc eqDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_OBJECT, CD_OBJECT);
        MethodTypeDesc wrapDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT, CD_OBJECT);
        MethodTypeDesc applyPairDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT, CD_FUNCTION, CD_OBJECT);

        DynamicCallSiteDesc wrapCallSite = ftCallSite(CD_INJ_TAGGED, "fastdfu$wrapApp", wrapDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_OBJECT));
        DynamicCallSiteDesc pairCallSite = ftCallSite(CD_INJ_TAGGED, "fastdfu$applyPair", applyPairDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_OBJECT, CD_FUNCTION));

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "eval", evalFtDesc) || isMethod(ce, "eval", evalFnDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    // private static Object fastdfu$applyPair(Object key, Function fn, Object input)
                    cb.withMethodBody("fastdfu$applyPair", applyPairDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        Label keyMatched = code.newLabel();
                        Label mismatch = code.newLabel();
                        Label allocPair = code.newLabel();
                        code.aload(2);
                        code.checkcast(CD_PAIR);
                        code.astore(3);
                        code.aload(3);
                        code.invokevirtual(CD_PAIR, "getFirst", objGetterDesc);
                        code.astore(4);
                        // Identity fast path before Objects.equals (51.7% of all Objects.equals samples in JFR).
                        code.aload(0);
                        code.aload(4);
                        code.if_acmpeq(keyMatched);
                        code.aload(0);
                        code.aload(4);
                        code.invokestatic(CD_OBJECTS, "equals", eqDesc);
                        code.ifeq(mismatch);

                        code.labelBinding(keyMatched);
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
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc eitherMapDesc = MethodTypeDesc.of(CD_EITHER, CD_FUNCTION);
        MethodTypeDesc applyEitherDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION, CD_OBJECT);

        DynamicCallSiteDesc wrapCallSite = ftCallSite(owner, "fastdfu$wrapApp", applyDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE));
        DynamicCallSiteDesc eitherCallSite = ftCallSite(owner, "fastdfu$applyEither", applyEitherDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION));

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
                        code.areturn();
                    });

                    cb.withMethodBody("eval", evalFtDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label fallback = code.newLabel();
                        code.aload(1);
                        code.instanceOf(CD_FUNCTION_TYPE_INSTANCE);
                        code.ifeq(fallback);
                        code.invokedynamic(wrapCallSite);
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
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc objGetterDesc = MethodTypeDesc.of(CD_OBJECT);
        MethodTypeDesc pairOfDesc = MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT);
        MethodTypeDesc applyPairDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION, CD_OBJECT);

        DynamicCallSiteDesc wrapCallSite = ftCallSite(owner, "fastdfu$wrapApp", applyDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE));
        DynamicCallSiteDesc pairCallSite = ftCallSite(owner, "fastdfu$applyPair", applyPairDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION));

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
                        code.areturn();
                    });

                    cb.withMethodBody("eval", evalFtDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label fallback = code.newLabel();
                        code.aload(1);
                        code.instanceOf(CD_FUNCTION_TYPE_INSTANCE);
                        code.ifeq(fallback);
                        code.invokedynamic(wrapCallSite);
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

    static byte[] patchTyped(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        for (MethodModel m : model.methods()) {
            if (m.methodName().stringValue().equals("<clinit>")) {
                throw new IllegalStateException("Unexpected existing <clinit> in Typed");
            }
        }

        final String[] ttOwners = {
            "com/mojang/datafixers/Typed$1",
            "com/mojang/datafixers/Typed$2",
            "com/mojang/datafixers/Typed$3",
            "com/mojang/datafixers/Typed$4",
            "com/mojang/datafixers/Typed$5",
            "com/mojang/datafixers/Typed$6"
        };
        final String[] ttFields = {
            "fastdfu$tt1", "fastdfu$tt2", "fastdfu$tt3",
            "fastdfu$tt4", "fastdfu$tt5", "fastdfu$tt6"
        };
        final String[] profOwners = {
            "com/mojang/datafixers/optics/Forget$Instance",
            "com/mojang/datafixers/optics/ForgetOpt$Instance",
            "com/mojang/datafixers/optics/ReForgetC$Instance"
        };
        final String[] profFields = {
            "fastdfu$forgetInst", "fastdfu$forgetOptInst", "fastdfu$reForgetCInst"
        };
        final ClassDesc[] profDescs = {
            CD_FORGET_INSTANCE, CD_FORGET_OPT_INSTANCE, CD_REFORGET_C_INSTANCE
        };
        final MethodTypeDesc typedInitDesc = MethodTypeDesc.of(
                ClassDesc.ofDescriptor("V"),
                ClassDesc.ofInternalName("com/mojang/datafixers/types/Type"),
                CD_DYNAMIC_OPS,
                CD_OBJECT);
        final MethodTypeDesc ttInitDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_TYPED);
        final MethodTypeDesc emptyInitDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"));
        final MethodTypeDesc optOfDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        final DynamicCallSiteDesc optOfCS = ftCallSite(CD_TYPED, "fastdfu$optOf", optOfDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE));
        final int[] replaced = {0};

        ClassTransform transform = ((ClassTransform) (cb, ce) -> {
            if (ce instanceof MethodModel mm && mm.code().isPresent()) {
                cb.transformMethod(mm, (mb, me) -> {
                    if (me instanceof CodeModel cm) {
                        mb.transformCode(cm, new TypedAllocTransform(ttOwners, ttFields, profOwners, profFields, profDescs, replaced));
                    } else {
                        mb.with(me);
                    }
                });
                return;
            }
            cb.with(ce);
        }).andThen(ClassTransform.endHandler(cb -> {
            int acc = ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL;
            for (String f : ttFields) {
                cb.withField(f, CD_TYPE_TOKEN, acc);
            }
            for (int i = 0; i < profFields.length; i++) {
                cb.withField(profFields[i], profDescs[i], acc);
            }
            cb.withField("fastdfu$idForget", CD_FORGET, acc);
            cb.withField("fastdfu$idForgetOpt", CD_FORGET_OPT, acc);
            cb.withField("fastdfu$idReForgetC", CD_REFORGET_C, acc);
            cb.withMethodBody("fastdfu$optOf", optOfDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                code.aload(0);
                code.invokestatic(CD_OPTIONAL, "of", MethodTypeDesc.of(CD_OPTIONAL, CD_OBJECT));
                code.areturn();
            });
            cb.withMethodBody("<clinit>", emptyInitDesc, ClassFile.ACC_STATIC, code -> {
                // Typed$1..$6 constructors only requireNonNull(this$0) and never read its fields.
                code.new_(CD_TYPED);
                code.dup();
                code.aconst_null();
                code.aconst_null();
                code.aconst_null();
                code.invokespecial(CD_TYPED, "<init>", typedInitDesc);
                code.astore(0);
                for (int i = 0; i < ttOwners.length; i++) {
                    ClassDesc ttClass = ClassDesc.ofInternalName(ttOwners[i]);
                    code.new_(ttClass);
                    code.dup();
                    code.aload(0);
                    code.invokespecial(ttClass, "<init>", ttInitDesc);
                    code.putstatic(CD_TYPED, ttFields[i], CD_TYPE_TOKEN);
                }
                for (int i = 0; i < profDescs.length; i++) {
                    code.new_(profDescs[i]);
                    code.dup();
                    code.invokespecial(profDescs[i], "<init>", emptyInitDesc);
                    code.putstatic(CD_TYPED, profFields[i], profDescs[i]);
                }
                code.invokestatic(CD_FUNCTION, "identity", MethodTypeDesc.of(CD_FUNCTION), true);
                code.invokestatic(CD_OPTICS, "forget", MethodTypeDesc.of(CD_FORGET, CD_FUNCTION));
                code.putstatic(CD_TYPED, "fastdfu$idForget", CD_FORGET);

                code.invokedynamic(optOfCS);
                code.invokestatic(CD_OPTICS, "forgetOpt", MethodTypeDesc.of(CD_FORGET_OPT, CD_FUNCTION));
                code.putstatic(CD_TYPED, "fastdfu$idForgetOpt", CD_FORGET_OPT);

                code.ldc("set");
                code.invokestatic(CD_FUNCTION, "identity", MethodTypeDesc.of(CD_FUNCTION), true);
                code.invokestatic(CD_EITHER, "left", MethodTypeDesc.of(CD_EITHER, CD_OBJECT));
                code.invokestatic(CD_OPTICS, "reForgetC", MethodTypeDesc.of(CD_REFORGET_C, CD_STRING, CD_EITHER));
                code.putstatic(CD_TYPED, "fastdfu$idReForgetC", CD_REFORGET_C);
                code.return_();
            });
        }));
        byte[] out = cf.transformClass(model, transform);
        if (replaced[0] == 0) {
            throw new IllegalStateException("No Typed$1..$6 or profunctor instance allocations matched in Typed");
        }
        return out;
    }

    private static final class TypedAllocTransform implements java.lang.classfile.CodeTransform {
        private static final int KIND_TT = 0;
        private static final int KIND_PROF = 1;
        private static final int KIND_FORGET = 2;
        private static final int KIND_FORGET_OPT = 3;
        private static final int KIND_REFORGET_C = 4;

        private final String[] ttOwners;
        private final String[] ttFields;
        private final String[] profOwners;
        private final String[] profFields;
        private final ClassDesc[] profDescs;
        private final int[] replaced;
        private final List<CodeElement> buf = new ArrayList<>(6);
        private int state; // 0=idle
        private int kind;
        private int matchIdx;
        private String matchOwner;

        TypedAllocTransform(
                String[] ttOwners, String[] ttFields,
                String[] profOwners, String[] profFields, ClassDesc[] profDescs,
                int[] replaced) {
            this.ttOwners = ttOwners;
            this.ttFields = ttFields;
            this.profOwners = profOwners;
            this.profFields = profFields;
            this.profDescs = profDescs;
            this.replaced = replaced;
        }

        @Override
        public void accept(CodeBuilder code, CodeElement el) {
            if (state == 0) {
                tryStart(code, el);
                return;
            }
            if (el instanceof LineNumber) {
                buf.add(el);
                return;
            }
            if (kind == KIND_TT) {
                if (state == 1 && el instanceof StackInstruction si && si.opcode() == Opcode.DUP) {
                    buf.add(el);
                    state = 2;
                    return;
                }
                if (state == 2 && el instanceof LoadInstruction li
                        && li.typeKind() == TypeKind.REFERENCE && li.slot() == 0) {
                    buf.add(el);
                    state = 3;
                    return;
                }
                if (state == 3 && el instanceof InvokeInstruction ii
                        && ii.opcode() == Opcode.INVOKESPECIAL
                        && ii.owner().asInternalName().equals(matchOwner)
                        && ii.name().stringValue().equals("<init>")
                        && ii.type().stringValue().equals("(Lcom/mojang/datafixers/Typed;)V")) {
                    emitBufferedLines(code);
                    code.getstatic(CD_TYPED, ttFields[matchIdx], CD_TYPE_TOKEN);
                    replaced[0]++;
                    reset();
                    return;
                }
            } else if (kind == KIND_PROF) {
                if (state == 1 && el instanceof StackInstruction si && si.opcode() == Opcode.DUP) {
                    buf.add(el);
                    state = 2;
                    return;
                }
                if (state == 2 && el instanceof InvokeInstruction ii
                        && ii.opcode() == Opcode.INVOKESPECIAL
                        && ii.owner().asInternalName().equals(matchOwner)
                        && ii.name().stringValue().equals("<init>")
                        && ii.type().stringValue().equals("()V")) {
                    emitBufferedLines(code);
                    code.getstatic(CD_TYPED, profFields[matchIdx], profDescs[matchIdx]);
                    replaced[0]++;
                    reset();
                    return;
                }
            } else if (kind == KIND_FORGET) {
                if (state == 1 && el instanceof InvokeInstruction ii
                        && ii.opcode() == Opcode.INVOKESTATIC
                        && ii.owner().asInternalName().equals(OPTICS_INTERNAL)
                        && ii.name().stringValue().equals("forget")
                        && ii.type().stringValue().equals("(Ljava/util/function/Function;)Lcom/mojang/datafixers/optics/Forget;")) {
                    emitBufferedLines(code);
                    code.getstatic(CD_TYPED, "fastdfu$idForget", CD_FORGET);
                    replaced[0]++;
                    reset();
                    return;
                }
            } else if (kind == KIND_FORGET_OPT) {
                if (state == 1 && el instanceof InvokeInstruction ii
                        && ii.opcode() == Opcode.INVOKESTATIC
                        && ii.owner().asInternalName().equals(OPTICS_INTERNAL)
                        && ii.name().stringValue().equals("forgetOpt")
                        && ii.type().stringValue().equals("(Ljava/util/function/Function;)Lcom/mojang/datafixers/optics/ForgetOpt;")) {
                    emitBufferedLines(code);
                    code.getstatic(CD_TYPED, "fastdfu$idForgetOpt", CD_FORGET_OPT);
                    replaced[0]++;
                    reset();
                    return;
                }
            } else if (kind == KIND_REFORGET_C) {
                if (state == 1 && isFunctionIdentity(el)) {
                    buf.add(el);
                    state = 2;
                    return;
                }
                if (state == 2 && el instanceof InvokeInstruction ii
                        && ii.opcode() == Opcode.INVOKESTATIC
                        && ii.owner().asInternalName().equals(EITHER_INTERNAL)
                        && ii.name().stringValue().equals("left")
                        && ii.type().stringValue().equals("(Ljava/lang/Object;)Lcom/mojang/datafixers/util/Either;")) {
                    buf.add(el);
                    state = 3;
                    return;
                }
                if (state == 3 && el instanceof InvokeInstruction ii
                        && ii.opcode() == Opcode.INVOKESTATIC
                        && ii.owner().asInternalName().equals(OPTICS_INTERNAL)
                        && ii.name().stringValue().equals("reForgetC")
                        && ii.type().stringValue().equals("(Ljava/lang/String;Lcom/mojang/datafixers/util/Either;)Lcom/mojang/datafixers/optics/ReForgetC;")) {
                    emitBufferedLines(code);
                    code.getstatic(CD_TYPED, "fastdfu$idReForgetC", CD_REFORGET_C);
                    replaced[0]++;
                    reset();
                    return;
                }
            }
            flush(code);
            tryStart(code, el);
        }

        @Override
        public void atEnd(CodeBuilder code) {
            flush(code);
        }

        private void tryStart(CodeBuilder code, CodeElement el) {
            if (el instanceof NewObjectInstruction ni) {
                String owner = ni.className().asInternalName();
                int ttIdx = indexOf(ttOwners, owner);
                if (ttIdx >= 0) {
                    buf.add(el);
                    state = 1;
                    kind = KIND_TT;
                    matchIdx = ttIdx;
                    matchOwner = owner;
                    return;
                }
                int profIdx = indexOf(profOwners, owner);
                if (profIdx >= 0) {
                    buf.add(el);
                    state = 1;
                    kind = KIND_PROF;
                    matchIdx = profIdx;
                    matchOwner = owner;
                    return;
                }
            }
            if (isFunctionIdentity(el)) {
                buf.add(el);
                state = 1;
                kind = KIND_FORGET;
                return;
            }
            if (isOptionalOfIndy(el)) {
                buf.add(el);
                state = 1;
                kind = KIND_FORGET_OPT;
                return;
            }
            if (el instanceof java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction lci
                    && "set".equals(lci.constantValue())) {
                buf.add(el);
                state = 1;
                kind = KIND_REFORGET_C;
                return;
            }
            code.with(el);
        }

        private static boolean isFunctionIdentity(CodeElement el) {
            return el instanceof InvokeInstruction ii
                    && ii.opcode() == Opcode.INVOKESTATIC
                    && ii.owner().asInternalName().equals("java/util/function/Function")
                    && ii.name().stringValue().equals("identity")
                    && ii.type().stringValue().equals("()Ljava/util/function/Function;");
        }

        private static boolean isOptionalOfIndy(CodeElement el) {
            if (!(el instanceof InvokeDynamicInstruction indy)) {
                return false;
            }
            if (!indy.name().stringValue().equals("apply")
                    || !indy.type().stringValue().equals("()Ljava/util/function/Function;")) {
                return false;
            }
            var args = indy.bootstrapArgs();
            return args.size() >= 2
                    && args.get(1) instanceof DirectMethodHandleDesc dmh
                    && dmh.owner().descriptorString().equals("Ljava/util/Optional;")
                    && dmh.methodName().equals("of");
        }

        private void emitBufferedLines(CodeBuilder code) {
            for (CodeElement b : buf) {
                if (b instanceof LineNumber) {
                    code.with(b);
                }
            }
        }

        private void flush(CodeBuilder code) {
            for (CodeElement b : buf) {
                code.with(b);
            }
            reset();
        }

        private void reset() {
            buf.clear();
            state = 0;
            matchOwner = null;
        }
    }

    private static int indexOf(String[] arr, String target) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equals(target)) {
                return i;
            }
        }
        return -1;
    }

    static byte[] patchTraversalInstance1(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc wanderDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_APPLICATIVE, CD_FUNCTION_TYPE);
        MethodTypeDesc oldLambdaDesc = MethodTypeDesc.of(
                CD_APP, CD_APPLICATIVE, CD_FUNCTION, CD_APP2, CD_FUNCTION_TYPE, CD_FUNCTION, CD_OBJECT);
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc idfPostDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION, CD_FUNCTION_TYPE, CD_OBJECT);
        MethodTypeDesc idfPreDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION_TYPE, CD_FUNCTION, CD_OBJECT);
        MethodTypeDesc idfBothDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION, CD_FUNCTION_TYPE, CD_FUNCTION, CD_OBJECT);
        MethodTypeDesc mapPostDesc = MethodTypeDesc.of(CD_OBJECT, CD_APPLICATIVE, CD_FUNCTION, CD_FUNCTION_TYPE, CD_OBJECT);
        MethodTypeDesc mapBothDesc = MethodTypeDesc.of(CD_OBJECT, CD_APPLICATIVE, CD_FUNCTION, CD_FUNCTION_TYPE, CD_FUNCTION, CD_OBJECT);

        DynamicCallSiteDesc idfPostCS = ftCallSite(CD_TRAVERSAL_INST1, "fastdfu$idfPost", idfPostDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION, CD_FUNCTION_TYPE));
        DynamicCallSiteDesc idfPreCS = ftCallSite(CD_TRAVERSAL_INST1, "fastdfu$idfPre", idfPreDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION_TYPE, CD_FUNCTION));
        DynamicCallSiteDesc idfBothCS = ftCallSite(CD_TRAVERSAL_INST1, "fastdfu$idfBoth", idfBothDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION, CD_FUNCTION_TYPE, CD_FUNCTION));
        DynamicCallSiteDesc mapPostCS = ftCallSite(CD_TRAVERSAL_INST1, "fastdfu$mapPost", mapPostDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_APPLICATIVE, CD_FUNCTION, CD_FUNCTION_TYPE));
        DynamicCallSiteDesc mapBothCS = ftCallSite(CD_TRAVERSAL_INST1, "fastdfu$mapBoth", mapBothDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_APPLICATIVE, CD_FUNCTION, CD_FUNCTION_TYPE, CD_FUNCTION));

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "wander", wanderDesc) || isMethod(ce, "lambda$wander$0", oldLambdaDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withMethodBody("fastdfu$idfPost", idfPostDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.aload(2);
                        code.invokeinterface(CD_FUNCTION_TYPE, "apply", applyDesc);
                        code.checkcast(CD_APP);
                        code.invokestatic(CD_IDF, "get", MethodTypeDesc.of(CD_OBJECT, CD_APP));
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokestatic(CD_IDF, "create", MethodTypeDesc.of(CD_IDF, CD_OBJECT));
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$idfPre", idfPreDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.aload(2);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokeinterface(CD_FUNCTION_TYPE, "apply", applyDesc);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$idfBoth", idfBothDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.aload(2);
                        code.aload(3);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokeinterface(CD_FUNCTION_TYPE, "apply", applyDesc);
                        code.checkcast(CD_APP);
                        code.invokestatic(CD_IDF, "get", MethodTypeDesc.of(CD_OBJECT, CD_APP));
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokestatic(CD_IDF, "create", MethodTypeDesc.of(CD_IDF, CD_OBJECT));
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$mapPost", mapPostDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.aload(2);
                        code.aload(3);
                        code.invokeinterface(CD_FUNCTION_TYPE, "apply", applyDesc);
                        code.checkcast(CD_APP);
                        code.invokeinterface(CD_APPLICATIVE, "map", MethodTypeDesc.of(CD_APP, CD_FUNCTION, CD_APP));
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$mapBoth", mapBothDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.aload(2);
                        code.aload(3);
                        code.aload(4);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokeinterface(CD_FUNCTION_TYPE, "apply", applyDesc);
                        code.checkcast(CD_APP);
                        code.invokeinterface(CD_APPLICATIVE, "map", MethodTypeDesc.of(CD_APP, CD_FUNCTION, CD_APP));
                        code.areturn();
                    });

                    // Hoist Traversal.unbox(this.val$tr).wander(applicative, input) out of the per-element lambda.
                    cb.withMethodBody("wander", wanderDesc, ClassFile.ACC_PUBLIC, code -> {
                        final int innerSlot = 3;
                        final int gSlot = 4;
                        final int hSlot = 5;
                        final int idSlot = 6;
                        Label notIdF = code.newLabel();
                        Label idfGNotId = code.newLabel();
                        Label idfHNotId = code.newLabel();
                        Label idfBoth = code.newLabel();
                        Label mapBoth = code.newLabel();

                        code.aload(0);
                        code.getfield(CD_TRAVERSAL_INST1, "val$tr", CD_APP2);
                        code.invokestatic(CD_TRAVERSAL, "unbox", MethodTypeDesc.of(CD_TRAVERSAL, CD_APP2), true);
                        code.aload(1);
                        code.aload(2);
                        code.invokeinterface(CD_TRAVERSAL, "wander", wanderDesc);
                        code.astore(innerSlot);

                        code.aload(0);
                        code.getfield(CD_TRAVERSAL_INST1, "val$g", CD_FUNCTION);
                        code.astore(gSlot);
                        code.aload(0);
                        code.getfield(CD_TRAVERSAL_INST1, "val$h", CD_FUNCTION);
                        code.astore(hSlot);
                        code.invokestatic(CD_FUNCTION, "identity", MethodTypeDesc.of(CD_FUNCTION), true);
                        code.astore(idSlot);

                        code.aload(1);
                        code.getstatic(CD_IDF_INSTANCE, "INSTANCE", CD_IDF_INSTANCE);
                        code.if_acmpne(notIdF);

                        code.aload(gSlot);
                        code.aload(idSlot);
                        code.if_acmpne(idfGNotId);
                        code.aload(hSlot);
                        code.aload(idSlot);
                        code.if_acmpne(idfHNotId);
                        code.aload(innerSlot);
                        code.areturn();

                        code.labelBinding(idfHNotId);
                        code.aload(hSlot);
                        code.aload(innerSlot);
                        code.invokedynamic(idfPostCS);
                        code.areturn();

                        code.labelBinding(idfGNotId);
                        code.aload(hSlot);
                        code.aload(idSlot);
                        code.if_acmpne(idfBoth);
                        code.aload(innerSlot);
                        code.aload(gSlot);
                        code.invokedynamic(idfPreCS);
                        code.areturn();

                        code.labelBinding(idfBoth);
                        code.aload(hSlot);
                        code.aload(innerSlot);
                        code.aload(gSlot);
                        code.invokedynamic(idfBothCS);
                        code.areturn();

                        code.labelBinding(notIdF);
                        code.aload(gSlot);
                        code.aload(idSlot);
                        code.if_acmpne(mapBoth);
                        code.aload(1);
                        code.aload(hSlot);
                        code.aload(innerSlot);
                        code.invokedynamic(mapPostCS);
                        code.areturn();

                        code.labelBinding(mapBoth);
                        code.aload(1);
                        code.aload(hSlot);
                        code.aload(innerSlot);
                        code.aload(gSlot);
                        code.invokedynamic(mapBothCS);
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchListTraversal(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc wanderDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_APPLICATIVE, CD_FUNCTION_TYPE);
        InvokeDynamicInstruction origIndyInstr = null;
        for (MethodModel m : model.methods()) {
            if (m.methodName().stringValue().equals("wander")
                    && m.methodType().stringValue().equals(wanderDesc.descriptorString())) {
                for (CodeElement el : m.code().orElseThrow()) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        origIndyInstr = indy;
                        break;
                    }
                }
            }
        }
        if (origIndyInstr == null) {
            throw new IllegalStateException("Expected invokedynamic in ListTraversal.wander");
        }
        final DynamicCallSiteDesc origWander = origIndyInstr.invokedynamic().asSymbol();
        MethodTypeDesc idfImplDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION_TYPE, CD_OBJECT);
        DynamicCallSiteDesc idfWanderCS = ftCallSite(CD_LIST_TRAVERSAL, "fastdfu$wanderIdF", idfImplDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION_TYPE));

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "wander", wanderDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withMethodBody("fastdfu$wanderIdF", idfImplDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        final int fnSlot = 0;
                        final int listSlot = 2;
                        final int sizeSlot = 3;
                        final int builderSlot = 4;
                        final int iSlot = 5;
                        final int oldSlot = 6;
                        final int newSlot = 7;
                        final int jSlot = 8;
                        final int itSlot = 3;
                        Label notImmutable = code.newLabel();
                        Label immLoop = code.newLabel();
                        Label immDone = code.newLabel();
                        Label hasBuilder = code.newLabel();
                        Label copyLoop = code.newLabel();
                        Label copyDone = code.newLabel();
                        Label immNext = code.newLabel();
                        Label returnOrig = code.newLabel();
                        Label genLoop = code.newLabel();
                        Label genDone = code.newLabel();

                        code.aload(1);
                        code.checkcast(CD_LIST);
                        code.astore(listSlot);

                        code.aload(listSlot);
                        code.instanceOf(CD_IMMUTABLE_LIST);
                        code.ifeq(notImmutable);

                        code.aload(listSlot);
                        code.invokeinterface(CD_LIST, "size", MethodTypeDesc.of(ClassDesc.ofDescriptor("I")));
                        code.istore(sizeSlot);
                        code.iload(sizeSlot);
                        code.ifne(copyDone);
                        code.aload(listSlot);
                        code.invokestatic(CD_IDF, "create", MethodTypeDesc.of(CD_IDF, CD_OBJECT));
                        code.areturn();

                        code.labelBinding(copyDone);
                        code.aconst_null();
                        code.astore(builderSlot);
                        code.iconst_0();
                        code.istore(iSlot);

                        code.labelBinding(immLoop);
                        code.iload(iSlot);
                        code.iload(sizeSlot);
                        code.if_icmpge(immDone);

                        code.aload(listSlot);
                        code.iload(iSlot);
                        code.invokeinterface(CD_LIST, "get", MethodTypeDesc.of(CD_OBJECT, ClassDesc.ofDescriptor("I")));
                        code.astore(oldSlot);
                        code.aload(fnSlot);
                        code.aload(oldSlot);
                        code.invokeinterface(CD_FUNCTION_TYPE, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                        code.checkcast(CD_APP);
                        code.invokestatic(CD_IDF, "get", MethodTypeDesc.of(CD_OBJECT, CD_APP));
                        code.astore(newSlot);

                        code.aload(builderSlot);
                        code.ifnonnull(hasBuilder);
                        code.aload(newSlot);
                        code.aload(oldSlot);
                        code.if_acmpeq(immNext);

                        code.iload(sizeSlot);
                        code.invokestatic(CD_IMMUTABLE_LIST, "builderWithExpectedSize",
                                MethodTypeDesc.of(CD_IMMUTABLE_LIST_BUILDER, ClassDesc.ofDescriptor("I")));
                        code.astore(builderSlot);
                        code.iconst_0();
                        code.istore(jSlot);
                        code.labelBinding(copyLoop);
                        code.iload(jSlot);
                        code.iload(iSlot);
                        code.if_icmpge(hasBuilder);
                        code.aload(builderSlot);
                        code.aload(listSlot);
                        code.iload(jSlot);
                        code.invokeinterface(CD_LIST, "get", MethodTypeDesc.of(CD_OBJECT, ClassDesc.ofDescriptor("I")));
                        code.invokevirtual(CD_IMMUTABLE_LIST_BUILDER, "add",
                                MethodTypeDesc.of(CD_IMMUTABLE_LIST_BUILDER, CD_OBJECT));
                        code.pop();
                        code.iinc(jSlot, 1);
                        code.goto_(copyLoop);

                        code.labelBinding(hasBuilder);
                        code.aload(builderSlot);
                        code.aload(newSlot);
                        code.invokevirtual(CD_IMMUTABLE_LIST_BUILDER, "add",
                                MethodTypeDesc.of(CD_IMMUTABLE_LIST_BUILDER, CD_OBJECT));
                        code.pop();

                        code.labelBinding(immNext);
                        code.iinc(iSlot, 1);
                        code.goto_(immLoop);

                        code.labelBinding(immDone);
                        code.aload(builderSlot);
                        code.ifnull(returnOrig);
                        code.aload(builderSlot);
                        code.invokevirtual(CD_IMMUTABLE_LIST_BUILDER, "build", MethodTypeDesc.of(CD_IMMUTABLE_LIST));
                        code.invokestatic(CD_IDF, "create", MethodTypeDesc.of(CD_IDF, CD_OBJECT));
                        code.areturn();

                        code.labelBinding(returnOrig);
                        code.aload(listSlot);
                        code.invokestatic(CD_IDF, "create", MethodTypeDesc.of(CD_IDF, CD_OBJECT));
                        code.areturn();

                        // Non-ImmutableList: always materialize an ImmutableList, without IdF/BiFunction churn.
                        code.labelBinding(notImmutable);
                        code.aload(listSlot);
                        code.invokeinterface(CD_LIST, "isEmpty", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z")));
                        Label notEmpty = code.newLabel();
                        code.ifeq(notEmpty);
                        code.invokestatic(CD_IMMUTABLE_LIST, "of", MethodTypeDesc.of(CD_IMMUTABLE_LIST));
                        code.invokestatic(CD_IDF, "create", MethodTypeDesc.of(CD_IDF, CD_OBJECT));
                        code.areturn();

                        code.labelBinding(notEmpty);
                        code.aload(listSlot);
                        code.invokeinterface(CD_LIST, "size", MethodTypeDesc.of(ClassDesc.ofDescriptor("I")));
                        code.invokestatic(CD_IMMUTABLE_LIST, "builderWithExpectedSize",
                                MethodTypeDesc.of(CD_IMMUTABLE_LIST_BUILDER, ClassDesc.ofDescriptor("I")));
                        code.astore(builderSlot);
                        code.aload(listSlot);
                        code.invokeinterface(CD_LIST, "iterator", MethodTypeDesc.of(CD_ITERATOR));
                        code.astore(itSlot);

                        code.labelBinding(genLoop);
                        code.aload(itSlot);
                        code.invokeinterface(CD_ITERATOR, "hasNext", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z")));
                        code.ifeq(genDone);
                        code.aload(builderSlot);
                        code.aload(fnSlot);
                        code.aload(itSlot);
                        code.invokeinterface(CD_ITERATOR, "next", MethodTypeDesc.of(CD_OBJECT));
                        code.invokeinterface(CD_FUNCTION_TYPE, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                        code.checkcast(CD_APP);
                        code.invokestatic(CD_IDF, "get", MethodTypeDesc.of(CD_OBJECT, CD_APP));
                        code.invokevirtual(CD_IMMUTABLE_LIST_BUILDER, "add",
                                MethodTypeDesc.of(CD_IMMUTABLE_LIST_BUILDER, CD_OBJECT));
                        code.pop();
                        code.goto_(genLoop);

                        code.labelBinding(genDone);
                        code.aload(builderSlot);
                        code.invokevirtual(CD_IMMUTABLE_LIST_BUILDER, "build", MethodTypeDesc.of(CD_IMMUTABLE_LIST));
                        code.invokestatic(CD_IDF, "create", MethodTypeDesc.of(CD_IDF, CD_OBJECT));
                        code.areturn();
                    });

                    cb.withMethodBody("wander", wanderDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label fallback = code.newLabel();
                        code.aload(1);
                        code.getstatic(CD_IDF_INSTANCE, "INSTANCE", CD_IDF_INSTANCE);
                        code.if_acmpne(fallback);
                        code.aload(2);
                        code.invokedynamic(idfWanderCS);
                        code.areturn();

                        code.labelBinding(fallback);
                        code.aload(1);
                        code.aload(2);
                        code.invokedynamic(origWander);
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchPairInstance(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc traverseDesc = MethodTypeDesc.of(CD_APP, CD_APPLICATIVE, CD_FUNCTION, CD_APP);
        ClassTransform transform = (cb, ce) -> {
            if (isMethod(ce, "traverse", traverseDesc)) {
                MethodModel orig = (MethodModel) ce;
                cb.withMethod(
                        "fastdfu$traverseSlow",
                        traverseDesc,
                        ClassFile.ACC_PRIVATE,
                        mb -> mb.transformCode(orig.code().orElseThrow(), (code, el) -> code.with(el)));
                cb.withMethodBody("traverse", traverseDesc, ClassFile.ACC_PUBLIC, code -> {
                    Label fallback = code.newLabel();
                    Label unchanged = code.newLabel();
                    code.aload(1);
                    code.getstatic(CD_IDF_INSTANCE, "INSTANCE", CD_IDF_INSTANCE);
                    code.if_acmpne(fallback);

                    code.aload(3);
                    code.invokestatic(CD_PAIR, "unbox", MethodTypeDesc.of(CD_PAIR, CD_APP));
                    code.astore(4);
                    code.aload(4);
                    code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                    code.astore(5);
                    code.aload(2);
                    code.aload(5);
                    code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                    code.checkcast(CD_APP);
                    code.invokestatic(CD_IDF, "get", MethodTypeDesc.of(CD_OBJECT, CD_APP));
                    code.astore(6);
                    code.aload(6);
                    code.aload(5);
                    code.if_acmpeq(unchanged);
                    code.aload(6);
                    code.aload(4);
                    code.invokevirtual(CD_PAIR, "getSecond", MethodTypeDesc.of(CD_OBJECT));
                    code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                    code.invokestatic(CD_IDF, "create", MethodTypeDesc.of(CD_IDF, CD_OBJECT));
                    code.areturn();

                    code.labelBinding(unchanged);
                    code.aload(4);
                    code.invokestatic(CD_IDF, "create", MethodTypeDesc.of(CD_IDF, CD_OBJECT));
                    code.areturn();

                    code.labelBinding(fallback);
                    code.aload(0);
                    code.aload(1);
                    code.aload(2);
                    code.aload(3);
                    code.invokespecial(CD_PAIR_INSTANCE, "fastdfu$traverseSlow", traverseDesc);
                    code.areturn();
                });
                return;
            }
            cb.with(ce);
        };
        return cf.transformClass(model, transform);
    }

    static byte[] patchListCodecDecoderState(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc initDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_LIST_CODEC, CD_DYNAMIC_OPS);
        MethodTypeDesc acceptDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_OBJECT);
        MethodTypeDesc buildDesc = MethodTypeDesc.of(CD_DATA_RESULT);
        MethodTypeDesc keepFirstDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT, CD_OBJECT);
        MethodTypeDesc constPairDesc = MethodTypeDesc.of(CD_OBJECT, CD_PAIR, CD_OBJECT);

        DynamicCallSiteDesc keepFirstCS = DynamicCallSiteDesc.of(
                LAMBDA_BSM,
                "apply",
                MethodTypeDesc.of(CD_BI_FUNCTION),
                keepFirstDesc,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, CD_LIST_CODEC_DECODER_STATE, "fastdfu$keepFirst", keepFirstDesc),
                keepFirstDesc);
        DynamicCallSiteDesc constPairCS = DynamicCallSiteDesc.of(
                LAMBDA_BSM,
                "apply",
                MethodTypeDesc.of(CD_FUNCTION, CD_PAIR),
                MethodTypeDesc.of(CD_OBJECT, CD_OBJECT),
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, CD_LIST_CODEC_DECODER_STATE, "fastdfu$constPair", constPairDesc),
                MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));

        ClassTransform transform = ClassTransform.dropping(ce -> {
            if (ce instanceof FieldModel fm && fm.fieldName().stringValue().equals("failed")) {
                return true;
            }
            return isMethod(ce, "<init>", initDesc)
                    || isMethod(ce, "accept", acceptDesc)
                    || isMethod(ce, "build", buildDesc)
                    || isMethod(ce, "lambda$accept$0", MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_OBJECT, ClassDesc.ofInternalName("com/mojang/serialization/DataResult$Error")))
                    || isMethod(ce, "lambda$accept$1", MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_PAIR))
                    || isMethod(ce, "lambda$accept$2", MethodTypeDesc.of(CD_UNIT, CD_UNIT, CD_PAIR))
                    || isMethod(ce, "lambda$build$0", MethodTypeDesc.of(CD_PAIR, CD_PAIR, CD_UNIT));
        }).andThen(ClassTransform.endHandler(cb -> {
            // Lazy Stream.Builder avoids allocating Stream.builder()/ReferencePipeline$Head when no elements fail.
            cb.withField("failed", CD_STREAM_BUILDER, ClassFile.ACC_PRIVATE);

            cb.withMethodBody("fastdfu$keepFirst", keepFirstDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                code.aload(0);
                code.areturn();
            });
            cb.withMethodBody("fastdfu$constPair", constPairDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                code.aload(0);
                code.areturn();
            });

            cb.withMethodBody("<init>", initDesc, ClassFile.ACC_PRIVATE, code -> {
                code.aload(0);
                code.aload(1);
                code.invokestatic(CD_OBJECTS, "requireNonNull", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                code.pop();
                code.aload(1);
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "this$0", CD_LIST_CODEC);
                code.aload(0);
                code.invokespecial(CD_OBJECT, "<init>", MethodTypeDesc.of(ClassDesc.ofDescriptor("V")));
                code.aload(0);
                code.new_(CD_ARRAY_LIST);
                code.dup();
                code.invokespecial(CD_ARRAY_LIST, "<init>", MethodTypeDesc.of(ClassDesc.ofDescriptor("V")));
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "elements", CD_LIST);
                code.aload(0);
                code.aconst_null();
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "failed", CD_STREAM_BUILDER);
                code.aload(0);
                code.getstatic(CD_LIST_CODEC_DECODER_STATE, "INITIAL_RESULT", CD_DATA_RESULT);
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "result", CD_DATA_RESULT);
                code.aload(0);
                code.aload(2);
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "ops", CD_DYNAMIC_OPS);
                code.return_();
            });

            cb.withMethodBody("accept", acceptDesc, ClassFile.ACC_PUBLIC, code -> {
                final int inputSlot = 1;
                final int drSlot = 2;
                final int sSlot = 3;
                final int curResSlot = 4;
                final int curLcSlot = 5;
                final int nextLcSlot = 6;
                final int mergedSlot = 7;
                Label notFull = code.newLabel();
                Label fullBuilderReady = code.newLabel();
                Label slowDecode = code.newLabel();
                Label curIsError = code.newLabel();
                Label skipLcMerge = code.newLabel();
                Label errBuilderReady = code.newLabel();
                Label checkPartial = code.newLabel();
                Label applySlow = code.newLabel();

                code.aload(0);
                code.dup();
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "totalCount", ClassDesc.ofDescriptor("I"));
                code.iconst_1();
                code.iadd();
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "totalCount", ClassDesc.ofDescriptor("I"));

                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "elements", CD_LIST);
                code.invokeinterface(CD_LIST, "size", MethodTypeDesc.of(ClassDesc.ofDescriptor("I")));
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "this$0", CD_LIST_CODEC);
                code.getfield(CD_LIST_CODEC, "maxSize", ClassDesc.ofDescriptor("I"));
                code.if_icmplt(notFull);

                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "failed", CD_STREAM_BUILDER);
                code.ifnonnull(fullBuilderReady);
                code.aload(0);
                code.invokestatic(CD_STREAM, "builder", MethodTypeDesc.of(CD_STREAM_BUILDER), true);
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "failed", CD_STREAM_BUILDER);
                code.labelBinding(fullBuilderReady);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "failed", CD_STREAM_BUILDER);
                code.aload(inputSlot);
                code.invokeinterface(CD_STREAM_BUILDER, "add", MethodTypeDesc.of(CD_STREAM_BUILDER, CD_OBJECT));
                code.pop();
                code.return_();

                code.labelBinding(notFull);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "this$0", CD_LIST_CODEC);
                code.getfield(CD_LIST_CODEC, "elementCodec", CD_CODEC);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "ops", CD_DYNAMIC_OPS);
                code.aload(inputSlot);
                code.invokeinterface(CD_CODEC, "decode", MethodTypeDesc.of(CD_DATA_RESULT, CD_DYNAMIC_OPS, CD_OBJECT));
                code.astore(drSlot);

                // Fast path: DataResult.Success avoids Optional + Consumer lambdas + apply2stable.
                code.aload(drSlot);
                code.instanceOf(CD_DATA_RESULT_SUCCESS);
                code.ifeq(slowDecode);

                code.aload(drSlot);
                code.checkcast(CD_DATA_RESULT_SUCCESS);
                code.astore(sSlot);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "elements", CD_LIST);
                code.aload(sSlot);
                code.invokevirtual(CD_DATA_RESULT_SUCCESS, "value", MethodTypeDesc.of(CD_OBJECT));
                code.checkcast(CD_PAIR);
                code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                code.invokeinterface(CD_LIST, "add", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_OBJECT));
                code.pop();

                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "result", CD_DATA_RESULT);
                code.astore(curResSlot);
                code.aload(curResSlot);
                code.instanceOf(CD_DATA_RESULT_SUCCESS);
                code.ifeq(curIsError);

                code.aload(curResSlot);
                code.checkcast(CD_DATA_RESULT_SUCCESS);
                code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                code.astore(curLcSlot);
                code.aload(sSlot);
                code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                code.astore(nextLcSlot);

                code.aload(curLcSlot);
                code.invokestatic(CD_LIFECYCLE, "experimental", MethodTypeDesc.of(CD_LIFECYCLE));
                code.if_acmpeq(skipLcMerge);
                code.aload(nextLcSlot);
                code.invokestatic(CD_LIFECYCLE, "stable", MethodTypeDesc.of(CD_LIFECYCLE));
                code.if_acmpeq(skipLcMerge);
                code.aload(nextLcSlot);
                code.aload(curLcSlot);
                code.if_acmpeq(skipLcMerge);
                code.aload(curLcSlot);
                code.aload(nextLcSlot);
                code.invokevirtual(CD_LIFECYCLE, "add", MethodTypeDesc.of(CD_LIFECYCLE, CD_LIFECYCLE));
                code.astore(mergedSlot);
                code.aload(mergedSlot);
                code.aload(curLcSlot);
                code.if_acmpeq(skipLcMerge);
                code.aload(0);
                code.getstatic(CD_UNIT, "INSTANCE", CD_UNIT);
                code.aload(mergedSlot);
                code.invokestatic(CD_DATA_RESULT, "success", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_LIFECYCLE), true);
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "result", CD_DATA_RESULT);

                code.labelBinding(skipLcMerge);
                code.return_();

                code.labelBinding(curIsError);
                code.aload(0);
                code.aload(curResSlot);
                code.invokedynamic(keepFirstCS);
                code.aload(drSlot);
                code.invokeinterface(CD_DATA_RESULT, "apply2stable", MethodTypeDesc.of(CD_DATA_RESULT, CD_BI_FUNCTION, CD_DATA_RESULT));
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "result", CD_DATA_RESULT);
                code.return_();

                // Slow path: error/non-Success element result (still zero capturing Consumer lambdas).
                code.labelBinding(slowDecode);
                code.aload(drSlot);
                code.invokeinterface(CD_DATA_RESULT, "error", MethodTypeDesc.of(CD_OPTIONAL));
                code.invokevirtual(CD_OPTIONAL, "isPresent", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z")));
                code.ifeq(checkPartial);

                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "failed", CD_STREAM_BUILDER);
                code.ifnonnull(errBuilderReady);
                code.aload(0);
                code.invokestatic(CD_STREAM, "builder", MethodTypeDesc.of(CD_STREAM_BUILDER), true);
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "failed", CD_STREAM_BUILDER);
                code.labelBinding(errBuilderReady);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "failed", CD_STREAM_BUILDER);
                code.aload(inputSlot);
                code.invokeinterface(CD_STREAM_BUILDER, "add", MethodTypeDesc.of(CD_STREAM_BUILDER, CD_OBJECT));
                code.pop();

                code.labelBinding(checkPartial);
                code.aload(drSlot);
                code.invokeinterface(CD_DATA_RESULT, "resultOrPartial", MethodTypeDesc.of(CD_OPTIONAL));
                code.astore(sSlot);
                code.aload(sSlot);
                code.invokevirtual(CD_OPTIONAL, "isPresent", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z")));
                code.ifeq(applySlow);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "elements", CD_LIST);
                code.aload(sSlot);
                code.invokevirtual(CD_OPTIONAL, "get", MethodTypeDesc.of(CD_OBJECT));
                code.checkcast(CD_PAIR);
                code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                code.invokeinterface(CD_LIST, "add", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_OBJECT));
                code.pop();

                code.labelBinding(applySlow);
                code.aload(0);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "result", CD_DATA_RESULT);
                code.invokedynamic(keepFirstCS);
                code.aload(drSlot);
                code.invokeinterface(CD_DATA_RESULT, "apply2stable", MethodTypeDesc.of(CD_DATA_RESULT, CD_BI_FUNCTION, CD_DATA_RESULT));
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "result", CD_DATA_RESULT);
                code.return_();
            });

            cb.withMethodBody("build", buildDesc, ClassFile.ACC_PUBLIC, code -> {
                final int sizeSlot = 1;
                final int remSlot = 2;
                final int pairSlot = 3;
                final int resSlot = 4;
                Label enough = code.newLabel();
                Label hasFailed = code.newLabel();
                Label remReady = code.newLabel();
                Label checkResult = code.newLabel();
                Label slowBuild = code.newLabel();

                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "elements", CD_LIST);
                code.invokeinterface(CD_LIST, "size", MethodTypeDesc.of(ClassDesc.ofDescriptor("I")));
                code.istore(sizeSlot);
                code.iload(sizeSlot);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "this$0", CD_LIST_CODEC);
                code.getfield(CD_LIST_CODEC, "minSize", ClassDesc.ofDescriptor("I"));
                code.if_icmpge(enough);

                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "this$0", CD_LIST_CODEC);
                code.iload(sizeSlot);
                code.invokevirtual(CD_LIST_CODEC, "createTooShortError",
                        MethodTypeDesc.of(CD_DATA_RESULT, ClassDesc.ofDescriptor("I")));
                code.areturn();

                code.labelBinding(enough);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "failed", CD_STREAM_BUILDER);
                code.ifnonnull(hasFailed);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "ops", CD_DYNAMIC_OPS);
                code.invokeinterface(CD_DYNAMIC_OPS, "emptyList", MethodTypeDesc.of(CD_OBJECT));
                code.astore(remSlot);
                code.goto_(remReady);

                code.labelBinding(hasFailed);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "ops", CD_DYNAMIC_OPS);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "failed", CD_STREAM_BUILDER);
                code.invokeinterface(CD_STREAM_BUILDER, "build", MethodTypeDesc.of(CD_STREAM));
                code.invokeinterface(CD_DYNAMIC_OPS, "createList", MethodTypeDesc.of(CD_OBJECT, CD_STREAM));
                code.astore(remSlot);

                code.labelBinding(remReady);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "elements", CD_LIST);
                code.invokestatic(CD_LIST, "copyOf", MethodTypeDesc.of(CD_LIST, CD_COLLECTION), true);
                code.aload(remSlot);
                code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                code.astore(pairSlot);

                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "totalCount", ClassDesc.ofDescriptor("I"));
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "this$0", CD_LIST_CODEC);
                code.getfield(CD_LIST_CODEC, "maxSize", ClassDesc.ofDescriptor("I"));
                code.if_icmple(checkResult);
                code.aload(0);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "this$0", CD_LIST_CODEC);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "totalCount", ClassDesc.ofDescriptor("I"));
                code.invokevirtual(CD_LIST_CODEC, "createTooLongError",
                        MethodTypeDesc.of(CD_DATA_RESULT, ClassDesc.ofDescriptor("I")));
                code.putfield(CD_LIST_CODEC_DECODER_STATE, "result", CD_DATA_RESULT);

                code.labelBinding(checkResult);
                code.aload(0);
                code.getfield(CD_LIST_CODEC_DECODER_STATE, "result", CD_DATA_RESULT);
                code.astore(resSlot);
                code.aload(resSlot);
                code.instanceOf(CD_DATA_RESULT_SUCCESS);
                code.ifeq(slowBuild);
                code.aload(pairSlot);
                code.aload(resSlot);
                code.checkcast(CD_DATA_RESULT_SUCCESS);
                code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                code.invokestatic(CD_DATA_RESULT, "success", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_LIFECYCLE), true);
                code.areturn();

                code.labelBinding(slowBuild);
                code.aload(resSlot);
                code.aload(pairSlot);
                code.invokedynamic(constPairCS);
                code.invokeinterface(CD_DATA_RESULT, "map", MethodTypeDesc.of(CD_DATA_RESULT, CD_FUNCTION));
                code.aload(pairSlot);
                code.invokeinterface(CD_DATA_RESULT, "setPartial", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT));
                code.areturn();
            });
        }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchAdapter(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc evalDesc = MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_APP);
        MethodTypeDesc oldLambdaDesc = MethodTypeDesc.of(CD_APP2, CD_PROFUNCTOR, CD_APP2);
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        MethodTypeDesc adapterUnaryDesc = MethodTypeDesc.of(CD_OBJECT, CD_ADAPTER, CD_OBJECT);
        MethodTypeDesc applyFuncDesc = MethodTypeDesc.of(CD_OBJECT, CD_ADAPTER, CD_FUNCTION, CD_OBJECT);
        MethodTypeDesc evalProfDesc = MethodTypeDesc.of(CD_OBJECT, CD_PROFUNCTOR, CD_FUNCTION, CD_FUNCTION, CD_OBJECT);

        DynamicCallSiteDesc fromCS = ifaceCallSite(CD_ADAPTER, "apply", "fastdfu$from", adapterUnaryDesc,
                applyDesc, MethodTypeDesc.of(CD_FUNCTION, CD_ADAPTER));
        DynamicCallSiteDesc toCS = ifaceCallSite(CD_ADAPTER, "apply", "fastdfu$to", adapterUnaryDesc,
                applyDesc, MethodTypeDesc.of(CD_FUNCTION, CD_ADAPTER));
        DynamicCallSiteDesc applyFuncCS = ifaceCallSite(CD_ADAPTER, "apply", "fastdfu$applyFunc", applyFuncDesc,
                applyDesc, MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_ADAPTER, CD_FUNCTION));
        DynamicCallSiteDesc evalFuncCS = ifaceCallSite(CD_ADAPTER, "apply", "fastdfu$evalFunc", adapterUnaryDesc,
                applyDesc, MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_ADAPTER));
        DynamicCallSiteDesc evalProfCS = ifaceCallSite(CD_ADAPTER, "apply", "fastdfu$evalProf", evalProfDesc,
                applyDesc, MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_PROFUNCTOR, CD_FUNCTION, CD_FUNCTION));

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "eval", evalDesc) || isMethod(ce, "lambda$eval$0", oldLambdaDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withMethodBody("fastdfu$from", adapterUnaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.invokeinterface(CD_ADAPTER, "from", applyDesc);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$to", adapterUnaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.invokeinterface(CD_ADAPTER, "to", applyDesc);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$applyFunc", applyFuncDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.aload(0);
                        code.aload(2);
                        code.invokeinterface(CD_ADAPTER, "from", applyDesc);
                        code.invokeinterface(CD_FUNCTION, "apply", applyDesc);
                        code.invokeinterface(CD_ADAPTER, "to", applyDesc);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$evalFunc", adapterUnaryDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(1);
                        code.checkcast(CD_APP2);
                        code.invokestatic(CD_OPTICS, "getFunc", MethodTypeDesc.of(CD_FUNCTION, CD_APP2));
                        code.invokedynamic(applyFuncCS);
                        code.areturn();
                    });
                    cb.withMethodBody("fastdfu$evalProf", evalProfDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(0);
                        code.aload(3);
                        code.checkcast(CD_APP2);
                        code.aload(1);
                        code.aload(2);
                        code.invokeinterface(CD_PROFUNCTOR, "dimap",
                                MethodTypeDesc.of(CD_APP2, CD_APP2, CD_FUNCTION, CD_FUNCTION));
                        code.areturn();
                    });

                    // Direct FunctionType fast path + hoisted from/to lambdas for other profunctors.
                    cb.withMethodBody("eval", evalDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label fallback = code.newLabel();
                        code.aload(1);
                        code.getstatic(CD_FUNCTION_TYPE_INSTANCE, "INSTANCE", CD_FUNCTION_TYPE_INSTANCE);
                        code.if_acmpne(fallback);
                        code.aload(0);
                        code.invokedynamic(evalFuncCS);
                        code.areturn();

                        code.labelBinding(fallback);
                        code.aload(1);
                        code.invokestatic(CD_PROFUNCTOR, "unbox", MethodTypeDesc.of(CD_PROFUNCTOR, CD_APP), true);
                        code.aload(0);
                        code.invokedynamic(fromCS);
                        code.aload(0);
                        code.invokedynamic(toCS);
                        code.invokedynamic(evalProfCS);
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchCompositionOptic(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc evalDesc = MethodTypeDesc.of(CD_FUNCTION, CD_APP);
        MethodTypeDesc oldLambdaDesc = MethodTypeDesc.of(CD_APP2, CD_LIST, CD_APP2);
        MethodTypeDesc chainImplDesc = MethodTypeDesc.of(CD_OBJECT, CD_FUNCTION_ARR, CD_OBJECT);
        MethodTypeDesc getTravDesc = MethodTypeDesc.of(CD_TRAVERSAL, CD_APP, CD_APP2);
        MethodTypeDesc putCowDesc = MethodTypeDesc.of(
                CD_OBJECT_ARR, CD_OBJECT_ARR, CD_OBJECT, CD_OBJECT, ClassDesc.ofDescriptor("I"));
        DynamicCallSiteDesc chainCS = ftCallSite(CD_COMPOSITION_OPTIC, "fastdfu$applyChain", chainImplDesc,
                MethodTypeDesc.of(CD_FUNCTION_TYPE, CD_FUNCTION_ARR));

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "eval", evalDesc) || isMethod(ce, "lambda$eval$0", oldLambdaDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withField(
                            "fastdfu$evalCache",
                            CD_OBJECT_ARR,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);
                    cb.withField(
                            "fastdfu$toTrav",
                            CD_OBJECT,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);
                    cb.withField(
                            "fastdfu$appliedCache",
                            CD_OBJECT_ARR,
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_VOLATILE | ClassFile.ACC_TRANSIENT);

                    cb.withMethodBody("fastdfu$applyChain", chainImplDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        final int fnsSlot = 0;
                        final int curSlot = 2;
                        final int idxSlot = 3;
                        final int lenSlot = 4;
                        Label loopStart = code.newLabel();
                        Label loopDone = code.newLabel();

                        code.aload(1);
                        code.checkcast(CD_APP2);
                        code.astore(curSlot);
                        code.iconst_0();
                        code.istore(idxSlot);
                        code.aload(fnsSlot);
                        code.arraylength();
                        code.istore(lenSlot);

                        code.labelBinding(loopStart);
                        code.iload(idxSlot);
                        code.iload(lenSlot);
                        code.if_icmpge(loopDone);
                        code.aload(fnsSlot);
                        code.iload(idxSlot);
                        code.aaload();
                        code.aload(curSlot);
                        code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                        code.checkcast(CD_APP2);
                        code.astore(curSlot);
                        code.iinc(idxSlot, 1);
                        code.goto_(loopStart);

                        code.labelBinding(loopDone);
                        code.aload(curSlot);
                        code.areturn();
                    });

                    // Flatten into Function[] so applications use indexed array reads instead of List.iterator().
                    cb.withMethodBody("fastdfu$evalSlow", evalDesc, ClassFile.ACC_PRIVATE, code -> {
                        final int opticsSlot = 2;
                        final int sizeSlot = 3;
                        final int fnsSlot = 4;
                        final int iSlot = 5;
                        final int jSlot = 6;
                        Label loopStart = code.newLabel();
                        Label loopDone = code.newLabel();

                        code.aload(0);
                        code.getfield(CD_COMPOSITION_OPTIC, "optics", CD_LIST);
                        code.astore(opticsSlot);
                        code.aload(opticsSlot);
                        code.invokeinterface(CD_LIST, "size", MethodTypeDesc.of(ClassDesc.ofDescriptor("I")));
                        code.istore(sizeSlot);
                        code.iload(sizeSlot);
                        code.anewarray(CD_FUNCTION);
                        code.astore(fnsSlot);
                        code.iload(sizeSlot);
                        code.iconst_1();
                        code.isub();
                        code.istore(iSlot);
                        code.iconst_0();
                        code.istore(jSlot);

                        code.labelBinding(loopStart);
                        code.iload(iSlot);
                        code.iflt(loopDone);
                        code.aload(fnsSlot);
                        code.iload(jSlot);
                        code.aload(opticsSlot);
                        code.iload(iSlot);
                        code.invokeinterface(CD_LIST, "get", MethodTypeDesc.of(CD_OBJECT, ClassDesc.ofDescriptor("I")));
                        code.checkcast(CD_OPTIC);
                        code.aload(1);
                        code.invokeinterface(CD_OPTIC, "eval", evalDesc);
                        code.aastore();
                        code.iinc(iSlot, -1);
                        code.iinc(jSlot, 1);
                        code.goto_(loopStart);

                        code.labelBinding(loopDone);
                        code.aload(fnsSlot);
                        code.invokedynamic(chainCS);
                        code.areturn();
                    });

                    // Copy-on-write immutable {prof0, fn0, ...} cache (identity match on stateless profunctor singletons).
                    cb.withMethodBody("eval", evalDesc, ClassFile.ACC_PUBLIC, code -> {
                        final int profSlot = 1;
                        final int cacheSlot = 2;
                        final int idxSlot = 3;
                        final int builtSlot = 4;
                        Label scanLoop = code.newLabel();
                        Label nextPair = code.newLabel();
                        Label miss = code.newLabel();

                        code.aload(0);
                        code.getfield(CD_COMPOSITION_OPTIC, "fastdfu$evalCache", CD_OBJECT_ARR);
                        code.astore(cacheSlot);
                        code.aload(cacheSlot);
                        code.ifnull(miss);

                        code.iconst_0();
                        code.istore(idxSlot);
                        code.labelBinding(scanLoop);
                        code.iload(idxSlot);
                        code.aload(cacheSlot);
                        code.arraylength();
                        code.if_icmpge(miss);

                        code.aload(cacheSlot);
                        code.iload(idxSlot);
                        code.aaload();
                        code.aload(profSlot);
                        code.if_acmpne(nextPair);
                        code.aload(cacheSlot);
                        code.iload(idxSlot);
                        code.iconst_1();
                        code.iadd();
                        code.aaload();
                        code.checkcast(CD_FUNCTION);
                        code.areturn();

                        code.labelBinding(nextPair);
                        code.iinc(idxSlot, 2);
                        code.goto_(scanLoop);

                        code.labelBinding(miss);
                        code.aload(0);
                        code.aload(profSlot);
                        code.invokespecial(CD_COMPOSITION_OPTIC, "fastdfu$evalSlow", evalDesc);
                        code.astore(builtSlot);

                        code.aload(0);
                        code.aload(cacheSlot);
                        code.aload(profSlot);
                        code.aload(builtSlot);
                        code.ldc(COMP_OPTIC_CACHE_MAX_LEN);
                        code.invokestatic(CD_AGENT, "putCowSlot", putCowDesc);
                        code.putfield(CD_COMPOSITION_OPTIC, "fastdfu$evalCache", CD_OBJECT_ARR);
                        code.aload(builtSlot);
                        code.areturn();
                    });

                    // Cache Optics.toTraversal(this) using the singleton Traversal$Instance and Optics$1.
                    cb.withMethodBody("fastdfu$getOrBuildTraversal", getTravDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label miss = code.newLabel();
                        code.aload(0);
                        code.getfield(CD_COMPOSITION_OPTIC, "fastdfu$toTrav", CD_OBJECT);
                        code.astore(3);
                        code.aload(3);
                        code.ifnull(miss);
                        code.aload(3);
                        code.checkcast(CD_TRAVERSAL);
                        code.areturn();

                        code.labelBinding(miss);
                        code.aload(0);
                        code.aload(1);
                        code.invokevirtual(CD_COMPOSITION_OPTIC, "eval", evalDesc);
                        code.aload(2);
                        code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                        code.checkcast(CD_APP2);
                        code.invokestatic(CD_TRAVERSAL, "unbox", MethodTypeDesc.of(CD_TRAVERSAL, CD_APP2), true);
                        code.astore(4);
                        code.aload(0);
                        code.aload(4);
                        code.putfield(CD_COMPOSITION_OPTIC, "fastdfu$toTrav", CD_OBJECT);
                        code.aload(4);
                        code.areturn();
                    });

                    // Copy-on-write immutable {prof, app2, result} cache (identity match on both keys).
                    cb.withMethodBody(
                            "fastdfu$evalAndApply",
                            MethodTypeDesc.of(CD_APP2, CD_APP, CD_APP2),
                            ClassFile.ACC_PUBLIC,
                            code -> {
                                final int profSlot = 1;
                                final int app2Slot = 2;
                                final int cacheSlot = 3;
                                final int idxSlot = 4;
                                final int builtSlot = 5;
                                MethodTypeDesc putTripleDesc = MethodTypeDesc.of(
                                        CD_OBJECT_ARR, CD_OBJECT_ARR, CD_OBJECT, CD_OBJECT, CD_OBJECT, ClassDesc.ofDescriptor("I"));
                                Label scanLoop = code.newLabel();
                                Label nextTriple = code.newLabel();
                                Label miss = code.newLabel();

                                code.aload(0);
                                code.getfield(CD_COMPOSITION_OPTIC, "fastdfu$appliedCache", CD_OBJECT_ARR);
                                code.astore(cacheSlot);
                                code.aload(cacheSlot);
                                code.ifnull(miss);

                                code.iconst_0();
                                code.istore(idxSlot);
                                code.labelBinding(scanLoop);
                                code.iload(idxSlot);
                                code.aload(cacheSlot);
                                code.arraylength();
                                code.if_icmpge(miss);

                                code.aload(cacheSlot);
                                code.iload(idxSlot);
                                code.aaload();
                                code.aload(profSlot);
                                code.if_acmpne(nextTriple);
                                code.aload(cacheSlot);
                                code.iload(idxSlot);
                                code.iconst_1();
                                code.iadd();
                                code.aaload();
                                code.aload(app2Slot);
                                code.if_acmpne(nextTriple);
                                code.aload(cacheSlot);
                                code.iload(idxSlot);
                                code.iconst_2();
                                code.iadd();
                                code.aaload();
                                code.checkcast(CD_APP2);
                                code.areturn();

                                code.labelBinding(nextTriple);
                                code.iinc(idxSlot, 3);
                                code.goto_(scanLoop);

                                code.labelBinding(miss);
                                code.aload(0);
                                code.aload(profSlot);
                                code.invokevirtual(CD_COMPOSITION_OPTIC, "eval", evalDesc);
                                code.aload(app2Slot);
                                code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                                code.checkcast(CD_APP2);
                                code.astore(builtSlot);

                                code.aload(0);
                                code.aload(cacheSlot);
                                code.aload(profSlot);
                                code.aload(app2Slot);
                                code.aload(builtSlot);
                                code.ldc(24);
                                code.invokestatic(CD_AGENT, "putCowTriple", putTripleDesc);
                                code.putfield(CD_COMPOSITION_OPTIC, "fastdfu$appliedCache", CD_OBJECT_ARR);
                                code.aload(builtSlot);
                                code.areturn();
                            });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchOpticsClass(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        for (MethodModel m : model.methods()) {
            if (m.methodName().stringValue().equals("<clinit>")) {
                throw new IllegalStateException("Unexpected existing <clinit> in Optics");
            }
        }

        MethodTypeDesc toTravDesc = MethodTypeDesc.of(CD_TRAVERSAL, CD_OPTIC);
        MethodTypeDesc emptyInitDesc = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"));
        MethodTypeDesc getTravDesc = MethodTypeDesc.of(CD_TRAVERSAL, CD_APP, CD_APP2);

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "toTraversal", toTravDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    int acc = ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL;
                    cb.withField("fastdfu$travInst", CD_TRAVERSAL_INSTANCE, acc);
                    cb.withField("fastdfu$idTrav", CD_OPTICS_1, acc);

                    cb.withMethodBody("<clinit>", emptyInitDesc, ClassFile.ACC_STATIC, code -> {
                        code.new_(CD_TRAVERSAL_INSTANCE);
                        code.dup();
                        code.invokespecial(CD_TRAVERSAL_INSTANCE, "<init>", emptyInitDesc);
                        code.putstatic(CD_OPTICS, "fastdfu$travInst", CD_TRAVERSAL_INSTANCE);
                        code.new_(CD_OPTICS_1);
                        code.dup();
                        code.invokespecial(CD_OPTICS_1, "<init>", emptyInitDesc);
                        code.putstatic(CD_OPTICS, "fastdfu$idTrav", CD_OPTICS_1);
                        code.return_();
                    });

                    cb.withMethodBody("toTraversal", toTravDesc, ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> {
                        Label notComp = code.newLabel();
                        code.aload(0);
                        code.instanceOf(CD_COMPOSITION_OPTIC);
                        code.ifeq(notComp);
                        code.aload(0);
                        code.checkcast(CD_COMPOSITION_OPTIC);
                        code.getstatic(CD_OPTICS, "fastdfu$travInst", CD_TRAVERSAL_INSTANCE);
                        code.getstatic(CD_OPTICS, "fastdfu$idTrav", CD_OPTICS_1);
                        code.invokevirtual(CD_COMPOSITION_OPTIC, "fastdfu$getOrBuildTraversal", getTravDesc);
                        code.areturn();

                        code.labelBinding(notComp);
                        code.aload(0);
                        code.getstatic(CD_OPTICS, "fastdfu$travInst", CD_TRAVERSAL_INSTANCE);
                        code.invokeinterface(CD_OPTIC, "eval", MethodTypeDesc.of(CD_FUNCTION, CD_APP));
                        code.getstatic(CD_OPTICS, "fastdfu$idTrav", CD_OPTICS_1);
                        code.invokeinterface(CD_FUNCTION, "apply", MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));
                        code.checkcast(CD_APP2);
                        code.invokestatic(CD_TRAVERSAL, "unbox", MethodTypeDesc.of(CD_TRAVERSAL, CD_APP2), true);
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchStringFormat(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc fmtDesc = MethodTypeDesc.of(CD_STRING, CD_STRING, CD_OBJECT_ARR);
        ClassTransform transform = (cb, ce) -> {
            if (ce instanceof MethodModel mm && mm.code().isPresent()) {
                cb.transformMethod(mm, (mb, me) -> {
                    if (me instanceof CodeModel cm) {
                        mb.transformCode(cm, (code, el) -> {
                            if (el instanceof InvokeInstruction ii
                                    && ii.opcode() == Opcode.INVOKESTATIC
                                    && ii.owner().asInternalName().equals("java/lang/String")
                                    && ii.name().stringValue().equals("format")
                                    && ii.type().stringValue().equals(fmtDesc.descriptorString())) {
                                code.invokestatic(CD_AGENT, "fastFormat", fmtDesc);
                                return;
                            }
                            code.with(el);
                        });
                    } else {
                        mb.with(me);
                    }
                });
                return;
            }
            cb.with(ce);
        };
        return cf.transformClass(model, transform);
    }

    static byte[] patchPairCodec(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc decodeDesc = MethodTypeDesc.of(CD_DATA_RESULT, CD_DYNAMIC_OPS, CD_OBJECT);
        MethodTypeDesc encodeDesc = MethodTypeDesc.of(CD_DATA_RESULT, CD_PAIR, CD_DYNAMIC_OPS, CD_OBJECT);
        InvokeDynamicInstruction decodeIndyInstr = null;
        InvokeDynamicInstruction encodeIndyInstr = null;
        for (MethodModel m : model.methods()) {
            if (m.methodName().stringValue().equals("decode")
                    && m.methodType().stringValue().equals(decodeDesc.descriptorString())) {
                for (CodeElement el : m.code().orElseThrow()) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        decodeIndyInstr = indy;
                        break;
                    }
                }
            } else if (m.methodName().stringValue().equals("encode")
                    && m.methodType().stringValue().equals(encodeDesc.descriptorString())) {
                for (CodeElement el : m.code().orElseThrow()) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        encodeIndyInstr = indy;
                        break;
                    }
                }
            }
        }
        if (decodeIndyInstr == null || encodeIndyInstr == null) {
            throw new IllegalStateException("Expected invokedynamic in PairCodec.decode and encode");
        }
        final DynamicCallSiteDesc origDecodeIndy = decodeIndyInstr.invokedynamic().asSymbol();
        final DynamicCallSiteDesc origEncodeIndy = encodeIndyInstr.invokedynamic().asSymbol();

        MethodTypeDesc mergeLcDesc = MethodTypeDesc.of(CD_LIFECYCLE, CD_LIFECYCLE, CD_LIFECYCLE);
        MethodTypeDesc wrapDecodedDesc = MethodTypeDesc.of(CD_OBJECT, CD_PAIR, CD_OBJECT);
        DynamicCallSiteDesc wrapDecodedCS = DynamicCallSiteDesc.of(
                LAMBDA_BSM,
                "apply",
                MethodTypeDesc.of(CD_FUNCTION, CD_PAIR),
                MethodTypeDesc.of(CD_OBJECT, CD_OBJECT),
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, CD_PAIR_CODEC, "fastdfu$wrapDecoded", wrapDecodedDesc),
                MethodTypeDesc.of(CD_OBJECT, CD_OBJECT));

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "decode", decodeDesc) || isMethod(ce, "encode", encodeDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withMethodBody("fastdfu$mergeLc", mergeLcDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        Label checkB = code.newLabel();
                        Label callAdd = code.newLabel();
                        code.aload(0);
                        code.aload(1);
                        code.if_acmpeq(checkB);
                        code.aload(1);
                        code.invokestatic(CD_LIFECYCLE, "stable", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.if_acmpeq(checkB);
                        code.aload(0);
                        code.invokestatic(CD_LIFECYCLE, "stable", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.if_acmpne(callAdd);
                        code.aload(1);
                        code.areturn();

                        code.labelBinding(checkB);
                        code.aload(0);
                        code.areturn();

                        code.labelBinding(callAdd);
                        code.aload(0);
                        code.aload(1);
                        code.invokevirtual(CD_LIFECYCLE, "add", MethodTypeDesc.of(CD_LIFECYCLE, CD_LIFECYCLE));
                        code.areturn();
                    });

                    cb.withMethodBody("fastdfu$wrapDecoded", wrapDecodedDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
                        code.aload(1);
                        code.checkcast(CD_PAIR);
                        code.astore(2);
                        code.aload(0);
                        code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                        code.aload(2);
                        code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                        code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                        code.aload(2);
                        code.invokevirtual(CD_PAIR, "getSecond", MethodTypeDesc.of(CD_OBJECT));
                        code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                        code.areturn();
                    });

                    cb.withMethodBody("decode", decodeDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label r1Err = code.newLabel();
                        Label r2Err = code.newLabel();
                        code.aload(0);
                        code.getfield(CD_PAIR_CODEC, "first", CD_CODEC);
                        code.aload(1);
                        code.aload(2);
                        code.invokeinterface(CD_CODEC, "decode", decodeDesc);
                        code.astore(3);

                        code.aload(3);
                        code.instanceOf(CD_DATA_RESULT_SUCCESS);
                        code.ifeq(r1Err);

                        code.aload(3);
                        code.checkcast(CD_DATA_RESULT_SUCCESS);
                        code.astore(4);
                        code.aload(4);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "value", MethodTypeDesc.of(CD_OBJECT));
                        code.checkcast(CD_PAIR);
                        code.astore(5);

                        code.aload(0);
                        code.getfield(CD_PAIR_CODEC, "second", CD_CODEC);
                        code.aload(1);
                        code.aload(5);
                        code.invokevirtual(CD_PAIR, "getSecond", MethodTypeDesc.of(CD_OBJECT));
                        code.invokeinterface(CD_CODEC, "decode", decodeDesc);
                        code.astore(6);

                        code.aload(6);
                        code.instanceOf(CD_DATA_RESULT_SUCCESS);
                        code.ifeq(r2Err);

                        code.aload(6);
                        code.checkcast(CD_DATA_RESULT_SUCCESS);
                        code.astore(7);
                        code.aload(7);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "value", MethodTypeDesc.of(CD_OBJECT));
                        code.checkcast(CD_PAIR);
                        code.astore(8);

                        code.aload(5);
                        code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                        code.aload(8);
                        code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                        code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                        code.aload(8);
                        code.invokevirtual(CD_PAIR, "getSecond", MethodTypeDesc.of(CD_OBJECT));
                        code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                        code.aload(4);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.aload(7);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.invokestatic(CD_PAIR_CODEC, "fastdfu$mergeLc", mergeLcDesc);
                        code.invokestatic(CD_DATA_RESULT, "success", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_LIFECYCLE), true);
                        code.areturn();

                        code.labelBinding(r2Err);
                        code.aload(6);
                        code.aload(5);
                        code.invokedynamic(wrapDecodedCS);
                        code.invokeinterface(CD_DATA_RESULT, "map", MethodTypeDesc.of(CD_DATA_RESULT, CD_FUNCTION));
                        code.aload(4);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.invokeinterface(CD_DATA_RESULT, "addLifecycle", MethodTypeDesc.of(CD_DATA_RESULT, CD_LIFECYCLE));
                        code.areturn();

                        code.labelBinding(r1Err);
                        code.aload(3);
                        code.aload(0);
                        code.aload(1);
                        code.invokedynamic(origDecodeIndy);
                        code.invokeinterface(CD_DATA_RESULT, "flatMap", MethodTypeDesc.of(CD_DATA_RESULT, CD_FUNCTION));
                        code.areturn();
                    });

                    cb.withMethodBody("encode", encodeDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label r2Err = code.newLabel();
                        Label r1Err = code.newLabel();
                        Label sameLc = code.newLabel();
                        code.aload(0);
                        code.getfield(CD_PAIR_CODEC, "second", CD_CODEC);
                        code.aload(1);
                        code.invokevirtual(CD_PAIR, "getSecond", MethodTypeDesc.of(CD_OBJECT));
                        code.aload(2);
                        code.aload(3);
                        code.invokeinterface(CD_CODEC, "encode",
                                MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_DYNAMIC_OPS, CD_OBJECT));
                        code.astore(4);

                        code.aload(4);
                        code.instanceOf(CD_DATA_RESULT_SUCCESS);
                        code.ifeq(r2Err);

                        code.aload(4);
                        code.checkcast(CD_DATA_RESULT_SUCCESS);
                        code.astore(5);

                        code.aload(0);
                        code.getfield(CD_PAIR_CODEC, "first", CD_CODEC);
                        code.aload(1);
                        code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                        code.aload(2);
                        code.aload(5);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "value", MethodTypeDesc.of(CD_OBJECT));
                        code.invokeinterface(CD_CODEC, "encode",
                                MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_DYNAMIC_OPS, CD_OBJECT));
                        code.astore(6);

                        code.aload(6);
                        code.instanceOf(CD_DATA_RESULT_SUCCESS);
                        code.ifeq(r1Err);

                        code.aload(6);
                        code.checkcast(CD_DATA_RESULT_SUCCESS);
                        code.astore(7);
                        code.aload(7);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.astore(8);
                        code.aload(8);
                        code.aload(5);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.invokestatic(CD_PAIR_CODEC, "fastdfu$mergeLc", mergeLcDesc);
                        code.astore(9);
                        code.aload(9);
                        code.aload(8);
                        code.if_acmpeq(sameLc);

                        code.aload(7);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "value", MethodTypeDesc.of(CD_OBJECT));
                        code.aload(9);
                        code.invokestatic(CD_DATA_RESULT, "success", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_LIFECYCLE), true);
                        code.areturn();

                        code.labelBinding(sameLc);
                        code.aload(7);
                        code.areturn();

                        code.labelBinding(r1Err);
                        code.aload(6);
                        code.aload(5);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.invokeinterface(CD_DATA_RESULT, "addLifecycle", MethodTypeDesc.of(CD_DATA_RESULT, CD_LIFECYCLE));
                        code.areturn();

                        code.labelBinding(r2Err);
                        code.aload(4);
                        code.aload(0);
                        code.aload(1);
                        code.aload(2);
                        code.invokedynamic(origEncodeIndy);
                        code.invokeinterface(CD_DATA_RESULT, "flatMap", MethodTypeDesc.of(CD_DATA_RESULT, CD_FUNCTION));
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchNamedTypeCodec(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc decodeDesc = MethodTypeDesc.of(CD_DATA_RESULT, CD_DYNAMIC_OPS, CD_OBJECT);
        MethodTypeDesc encodeDesc = MethodTypeDesc.of(CD_DATA_RESULT, CD_PAIR, CD_DYNAMIC_OPS, CD_OBJECT);
        InvokeDynamicInstruction decodeIndyInstr = null;
        InvokeDynamicInstruction errIndyInstr = null;
        for (MethodModel m : model.methods()) {
            if (m.methodName().stringValue().equals("decode")
                    && m.methodType().stringValue().equals(decodeDesc.descriptorString())) {
                for (CodeElement el : m.code().orElseThrow()) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        decodeIndyInstr = indy;
                        break;
                    }
                }
            } else if (m.methodName().stringValue().equals("encode")
                    && m.methodType().stringValue().equals(encodeDesc.descriptorString())) {
                for (CodeElement el : m.code().orElseThrow()) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        errIndyInstr = indy;
                        break;
                    }
                }
            }
        }
        if (decodeIndyInstr == null || errIndyInstr == null) {
            throw new IllegalStateException("Expected invokedynamic in Named$NamedType$1.decode and encode");
        }
        final DynamicCallSiteDesc origDecodeIndy = decodeIndyInstr.invokedynamic().asSymbol();
        final DynamicCallSiteDesc origErrIndy = errIndyInstr.invokedynamic().asSymbol();

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "decode", decodeDesc) || isMethod(ce, "encode", encodeDesc))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withMethodBody("decode", decodeDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label slow = code.newLabel();
                        code.aload(0);
                        code.getfield(CD_NAMED_TYPE_CODEC, "this$0", CD_NAMED_TYPE);
                        code.getfield(CD_NAMED_TYPE, "element", CD_TYPE);
                        code.invokevirtual(CD_TYPE, "codec", MethodTypeDesc.of(CD_CODEC));
                        code.aload(1);
                        code.aload(2);
                        code.invokeinterface(CD_CODEC, "decode", decodeDesc);
                        code.astore(3);

                        code.aload(3);
                        code.instanceOf(CD_DATA_RESULT_SUCCESS);
                        code.ifeq(slow);

                        code.aload(3);
                        code.checkcast(CD_DATA_RESULT_SUCCESS);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "value", MethodTypeDesc.of(CD_OBJECT));
                        code.checkcast(CD_PAIR);
                        code.astore(4);
                        code.aload(0);
                        code.getfield(CD_NAMED_TYPE_CODEC, "this$0", CD_NAMED_TYPE);
                        code.getfield(CD_NAMED_TYPE, "name", CD_STRING);
                        code.aload(4);
                        code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                        code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                        code.aload(4);
                        code.invokevirtual(CD_PAIR, "getSecond", MethodTypeDesc.of(CD_OBJECT));
                        code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                        code.invokestatic(CD_LIFECYCLE, "experimental", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.invokestatic(CD_DATA_RESULT, "success", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_LIFECYCLE), true);
                        code.areturn();

                        code.labelBinding(slow);
                        code.aload(3);
                        code.aload(0);
                        code.invokedynamic(origDecodeIndy);
                        code.invokeinterface(CD_DATA_RESULT, "map", MethodTypeDesc.of(CD_DATA_RESULT, CD_FUNCTION));
                        code.invokestatic(CD_LIFECYCLE, "experimental", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.invokeinterface(CD_DATA_RESULT, "setLifecycle", MethodTypeDesc.of(CD_DATA_RESULT, CD_LIFECYCLE));
                        code.areturn();
                    });

                    cb.withMethodBody("encode", encodeDesc, ClassFile.ACC_PUBLIC, code -> {
                        Label nameMatched = code.newLabel();
                        Label err = code.newLabel();
                        Label slowSetLc = code.newLabel();

                        code.aload(1);
                        code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                        code.astore(4);
                        code.aload(0);
                        code.getfield(CD_NAMED_TYPE_CODEC, "this$0", CD_NAMED_TYPE);
                        code.getfield(CD_NAMED_TYPE, "name", CD_STRING);
                        code.astore(5);

                        code.aload(4);
                        code.aload(5);
                        code.if_acmpeq(nameMatched);
                        code.aload(4);
                        code.aload(5);
                        code.invokestatic(CD_OBJECTS, "equals", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_OBJECT, CD_OBJECT));
                        code.ifeq(err);

                        code.labelBinding(nameMatched);
                        code.aload(0);
                        code.getfield(CD_NAMED_TYPE_CODEC, "this$0", CD_NAMED_TYPE);
                        code.getfield(CD_NAMED_TYPE, "element", CD_TYPE);
                        code.invokevirtual(CD_TYPE, "codec", MethodTypeDesc.of(CD_CODEC));
                        code.aload(1);
                        code.invokevirtual(CD_PAIR, "getSecond", MethodTypeDesc.of(CD_OBJECT));
                        code.aload(2);
                        code.aload(3);
                        code.invokeinterface(CD_CODEC, "encode",
                                MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_DYNAMIC_OPS, CD_OBJECT));
                        code.astore(6);

                        code.aload(6);
                        code.instanceOf(CD_DATA_RESULT_SUCCESS);
                        code.ifeq(slowSetLc);
                        code.aload(6);
                        code.checkcast(CD_DATA_RESULT_SUCCESS);
                        code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.invokestatic(CD_LIFECYCLE, "experimental", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.if_acmpne(slowSetLc);
                        code.aload(6);
                        code.areturn();

                        code.labelBinding(slowSetLc);
                        code.aload(6);
                        code.invokestatic(CD_LIFECYCLE, "experimental", MethodTypeDesc.of(CD_LIFECYCLE));
                        code.invokeinterface(CD_DATA_RESULT, "setLifecycle", MethodTypeDesc.of(CD_DATA_RESULT, CD_LIFECYCLE));
                        code.areturn();

                        code.labelBinding(err);
                        code.aload(0);
                        code.aload(1);
                        code.invokedynamic(origErrIndy);
                        code.aload(3);
                        code.invokestatic(CD_DATA_RESULT, "error", MethodTypeDesc.of(CD_DATA_RESULT, CD_SUPPLIER, CD_OBJECT), true);
                        code.areturn();
                    });
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchDynamic(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc convertDesc = MethodTypeDesc.of(CD_OBJECT, CD_DYNAMIC_OPS, CD_DYNAMIC_OPS, CD_OBJECT);
        MethodTypeDesc getDesc = MethodTypeDesc.of(CD_OPTIONAL_DYNAMIC, CD_STRING);
        MethodTypeDesc get0Desc = MethodTypeDesc.of(CD_DATA_RESULT, CD_STRING, CD_MAP_LIKE);
        InvokeDynamicInstruction flatMapIndyInstr = null;
        InvokeDynamicInstruction errIndyInstr = null;
        for (MethodModel m : model.methods()) {
            if (m.methodName().stringValue().equals("get")
                    && m.methodType().stringValue().equals(getDesc.descriptorString())) {
                for (CodeElement el : m.code().orElseThrow()) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        flatMapIndyInstr = indy;
                        break;
                    }
                }
            } else if (m.methodName().stringValue().equals("lambda$get$0")
                    && m.methodType().stringValue().equals(get0Desc.descriptorString())) {
                for (CodeElement el : m.code().orElseThrow()) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        errIndyInstr = indy;
                        break;
                    }
                }
            }
        }
        final DynamicCallSiteDesc origFlatMapIndy = flatMapIndyInstr != null ? flatMapIndyInstr.invokedynamic().asSymbol() : null;
        final DynamicCallSiteDesc origErrIndy = errIndyInstr != null ? errIndyInstr.invokedynamic().asSymbol() : null;

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "convert", convertDesc)
                        || (origFlatMapIndy != null && origErrIndy != null && isMethod(ce, "get", getDesc)))
                .andThen(ClassTransform.endHandler(cb -> {
                    cb.withMethodBody(
                            "convert",
                            convertDesc,
                            ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                            code -> {
                                Label same = code.newLabel();
                                Label diff = code.newLabel();
                                code.aload(0);
                                code.aload(1);
                                code.if_acmpeq(same);
                                code.aload(0);
                                code.aload(1);
                                code.invokestatic(CD_OBJECTS, "equals",
                                        MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), CD_OBJECT, CD_OBJECT));
                                code.ifeq(diff);

                                code.labelBinding(same);
                                code.aload(2);
                                code.areturn();

                                code.labelBinding(diff);
                                code.aload(0);
                                code.aload(1);
                                code.aload(2);
                                code.invokeinterface(CD_DYNAMIC_OPS, "convertTo",
                                        MethodTypeDesc.of(CD_OBJECT, CD_DYNAMIC_OPS, CD_OBJECT));
                                code.areturn();
                            });

                    if (origFlatMapIndy != null && origErrIndy != null) {
                        // Direct DataResult.Success unwrap skips Dynamic$$Lambda#7, flatMap, and addLifecycle.
                        cb.withMethodBody("get", getDesc, ClassFile.ACC_PUBLIC, code -> {
                            Label slow = code.newLabel();
                            Label missing = code.newLabel();
                            code.aload(0);
                            code.getfield(CD_DYNAMIC, "ops", CD_DYNAMIC_OPS);
                            code.aload(0);
                            code.getfield(CD_DYNAMIC, "value", CD_OBJECT);
                            code.invokeinterface(CD_DYNAMIC_OPS, "getMap", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT));
                            code.astore(2);

                            code.aload(2);
                            code.instanceOf(CD_DATA_RESULT_SUCCESS);
                            code.ifeq(slow);

                            code.aload(2);
                            code.checkcast(CD_DATA_RESULT_SUCCESS);
                            code.invokevirtual(CD_DATA_RESULT_SUCCESS, "value", MethodTypeDesc.of(CD_OBJECT));
                            code.checkcast(CD_MAP_LIKE);
                            code.aload(1);
                            code.invokeinterface(CD_MAP_LIKE, "get", MethodTypeDesc.of(CD_OBJECT, CD_STRING));
                            code.astore(3);

                            code.aload(3);
                            code.ifnull(missing);

                            code.new_(CD_OPTIONAL_DYNAMIC);
                            code.dup();
                            code.aload(0);
                            code.getfield(CD_DYNAMIC, "ops", CD_DYNAMIC_OPS);
                            code.new_(CD_DYNAMIC);
                            code.dup();
                            code.aload(0);
                            code.getfield(CD_DYNAMIC, "ops", CD_DYNAMIC_OPS);
                            code.aload(3);
                            code.invokespecial(CD_DYNAMIC, "<init>",
                                    MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_DYNAMIC_OPS, CD_OBJECT));
                            code.invokestatic(CD_DATA_RESULT, "success", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT), true);
                            code.invokespecial(CD_OPTIONAL_DYNAMIC, "<init>",
                                    MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_DYNAMIC_OPS, CD_DATA_RESULT));
                            code.areturn();

                            code.labelBinding(missing);
                            code.new_(CD_OPTIONAL_DYNAMIC);
                            code.dup();
                            code.aload(0);
                            code.getfield(CD_DYNAMIC, "ops", CD_DYNAMIC_OPS);
                            code.aload(0);
                            code.aload(1);
                            code.invokedynamic(origErrIndy);
                            code.invokestatic(CD_DATA_RESULT, "error", MethodTypeDesc.of(CD_DATA_RESULT, CD_SUPPLIER), true);
                            code.invokespecial(CD_OPTIONAL_DYNAMIC, "<init>",
                                    MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_DYNAMIC_OPS, CD_DATA_RESULT));
                            code.areturn();

                            code.labelBinding(slow);
                            code.new_(CD_OPTIONAL_DYNAMIC);
                            code.dup();
                            code.aload(0);
                            code.getfield(CD_DYNAMIC, "ops", CD_DYNAMIC_OPS);
                            code.aload(2);
                            code.aload(0);
                            code.aload(1);
                            code.invokedynamic(origFlatMapIndy);
                            code.invokeinterface(CD_DATA_RESULT, "flatMap", MethodTypeDesc.of(CD_DATA_RESULT, CD_FUNCTION));
                            code.invokespecial(CD_OPTIONAL_DYNAMIC, "<init>",
                                    MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), CD_DYNAMIC_OPS, CD_DATA_RESULT));
                            code.areturn();
                        });
                    }
                }));
        return cf.transformClass(model, transform);
    }

    static byte[] patchEitherCodec(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc decodeDesc = MethodTypeDesc.of(CD_DATA_RESULT, CD_DYNAMIC_OPS, CD_OBJECT);
        List<DynamicCallSiteDesc> indys = new ArrayList<>(3);
        for (MethodModel m : model.methods()) {
            if (m.methodName().stringValue().equals("decode")
                    && m.methodType().stringValue().equals(decodeDesc.descriptorString())) {
                for (CodeElement el : m.code().orElseThrow()) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        indys.add(indy.invokedynamic().asSymbol());
                    }
                }
            }
        }
        if (indys.size() != 3) {
            throw new IllegalStateException("Expected 3 invokedynamic sites in EitherCodec.decode, found " + indys.size());
        }
        final DynamicCallSiteDesc leftMapIndy = indys.get(0);
        final DynamicCallSiteDesc rightMapIndy = indys.get(1);
        final DynamicCallSiteDesc errIndy = indys.get(2);

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "decode", decodeDesc))
                .andThen(ClassTransform.endHandler(cb -> cb.withMethodBody(
                        "decode",
                        decodeDesc,
                        ClassFile.ACC_PUBLIC,
                        code -> {
                            Label r1Slow = code.newLabel();
                            Label r2Slow = code.newLabel();
                            Label checkR2Partial = code.newLabel();
                            Label bothErr = code.newLabel();

                            code.aload(0);
                            code.getfield(CD_EITHER_CODEC, "first", CD_CODEC);
                            code.aload(1);
                            code.aload(2);
                            code.invokeinterface(CD_CODEC, "decode", decodeDesc);
                            code.astore(3);

                            code.aload(3);
                            code.instanceOf(CD_DATA_RESULT_SUCCESS);
                            code.ifeq(r1Slow);
                            code.aload(3);
                            code.checkcast(CD_DATA_RESULT_SUCCESS);
                            code.astore(4);
                            code.aload(4);
                            code.invokevirtual(CD_DATA_RESULT_SUCCESS, "value", MethodTypeDesc.of(CD_OBJECT));
                            code.checkcast(CD_PAIR);
                            code.astore(5);
                            code.aload(5);
                            code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                            code.invokestatic(CD_EITHER, "left", MethodTypeDesc.of(CD_EITHER, CD_OBJECT));
                            code.aload(5);
                            code.invokevirtual(CD_PAIR, "getSecond", MethodTypeDesc.of(CD_OBJECT));
                            code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                            code.aload(4);
                            code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                            code.invokestatic(CD_DATA_RESULT, "success", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_LIFECYCLE), true);
                            code.areturn();

                            code.labelBinding(r1Slow);
                            code.aload(3);
                            code.invokedynamic(leftMapIndy);
                            code.invokeinterface(CD_DATA_RESULT, "map", MethodTypeDesc.of(CD_DATA_RESULT, CD_FUNCTION));
                            code.astore(3);

                            code.aload(0);
                            code.getfield(CD_EITHER_CODEC, "second", CD_CODEC);
                            code.aload(1);
                            code.aload(2);
                            code.invokeinterface(CD_CODEC, "decode", decodeDesc);
                            code.astore(4);

                            code.aload(4);
                            code.instanceOf(CD_DATA_RESULT_SUCCESS);
                            code.ifeq(r2Slow);
                            code.aload(4);
                            code.checkcast(CD_DATA_RESULT_SUCCESS);
                            code.astore(5);
                            code.aload(5);
                            code.invokevirtual(CD_DATA_RESULT_SUCCESS, "value", MethodTypeDesc.of(CD_OBJECT));
                            code.checkcast(CD_PAIR);
                            code.astore(6);
                            code.aload(6);
                            code.invokevirtual(CD_PAIR, "getFirst", MethodTypeDesc.of(CD_OBJECT));
                            code.invokestatic(CD_EITHER, "right", MethodTypeDesc.of(CD_EITHER, CD_OBJECT));
                            code.aload(6);
                            code.invokevirtual(CD_PAIR, "getSecond", MethodTypeDesc.of(CD_OBJECT));
                            code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                            code.aload(5);
                            code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                            code.invokestatic(CD_DATA_RESULT, "success", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_LIFECYCLE), true);
                            code.areturn();

                            code.labelBinding(r2Slow);
                            code.aload(4);
                            code.invokedynamic(rightMapIndy);
                            code.invokeinterface(CD_DATA_RESULT, "map", MethodTypeDesc.of(CD_DATA_RESULT, CD_FUNCTION));
                            code.astore(4);

                            code.aload(3);
                            code.invokeinterface(CD_DATA_RESULT, "hasResultOrPartial", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z")));
                            code.ifeq(checkR2Partial);
                            code.aload(3);
                            code.areturn();

                            code.labelBinding(checkR2Partial);
                            code.aload(4);
                            code.invokeinterface(CD_DATA_RESULT, "hasResultOrPartial", MethodTypeDesc.of(ClassDesc.ofDescriptor("Z")));
                            code.ifeq(bothErr);
                            code.aload(4);
                            code.areturn();

                            code.labelBinding(bothErr);
                            code.aload(3);
                            code.aload(4);
                            code.invokedynamic(errIndy);
                            code.invokestatic(CD_DATA_RESULT, "error", MethodTypeDesc.of(CD_DATA_RESULT, CD_SUPPLIER), true);
                            code.areturn();
                        })));
        return cf.transformClass(model, transform);
    }

    static byte[] patchMapCodecCodec(byte[] classBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel model = cf.parse(classBytes);

        MethodTypeDesc decodeDesc = MethodTypeDesc.of(CD_DATA_RESULT, CD_DYNAMIC_OPS, CD_OBJECT);
        InvokeDynamicInstruction decodeIndyInstr = null;
        for (MethodModel m : model.methods()) {
            if (m.methodName().stringValue().equals("decode")
                    && m.methodType().stringValue().equals(decodeDesc.descriptorString())) {
                for (CodeElement el : m.code().orElseThrow()) {
                    if (el instanceof InvokeDynamicInstruction indy) {
                        decodeIndyInstr = indy;
                        break;
                    }
                }
            }
        }
        if (decodeIndyInstr == null) {
            throw new IllegalStateException("Expected invokedynamic in MapCodec$MapCodecCodec.decode");
        }
        final DynamicCallSiteDesc origDecodeIndy = decodeIndyInstr.invokedynamic().asSymbol();

        ClassTransform transform = ClassTransform.dropping(
                ce -> isMethod(ce, "decode", decodeDesc))
                .andThen(ClassTransform.endHandler(cb -> cb.withMethodBody(
                        "decode",
                        decodeDesc,
                        ClassFile.ACC_PUBLIC,
                        code -> {
                            Label slow = code.newLabel();
                            code.aload(0);
                            code.getfield(CD_MAP_CODEC_CODEC, "codec", CD_MAP_CODEC);
                            code.aload(1);
                            code.aload(2);
                            code.invokevirtual(CD_MAP_CODEC, "compressedDecode", decodeDesc);
                            code.astore(3);

                            code.aload(3);
                            code.instanceOf(CD_DATA_RESULT_SUCCESS);
                            code.ifeq(slow);
                            code.aload(3);
                            code.checkcast(CD_DATA_RESULT_SUCCESS);
                            code.astore(4);
                            code.aload(4);
                            code.invokevirtual(CD_DATA_RESULT_SUCCESS, "value", MethodTypeDesc.of(CD_OBJECT));
                            code.aload(2);
                            code.invokestatic(CD_PAIR, "of", MethodTypeDesc.of(CD_PAIR, CD_OBJECT, CD_OBJECT));
                            code.aload(4);
                            code.invokevirtual(CD_DATA_RESULT_SUCCESS, "lifecycle", MethodTypeDesc.of(CD_LIFECYCLE));
                            code.invokestatic(CD_DATA_RESULT, "success", MethodTypeDesc.of(CD_DATA_RESULT, CD_OBJECT, CD_LIFECYCLE), true);
                            code.areturn();

                            code.labelBinding(slow);
                            code.aload(3);
                            code.aload(2);
                            code.invokedynamic(origDecodeIndy);
                            code.invokeinterface(CD_DATA_RESULT, "map", MethodTypeDesc.of(CD_DATA_RESULT, CD_FUNCTION));
                            code.areturn();
                        })));
        return cf.transformClass(model, transform);
    }

    private static DynamicCallSiteDesc ftCallSite(
            ClassDesc owner, String methodName, MethodTypeDesc implDesc, MethodTypeDesc invokedType) {
        MethodTypeDesc applyDesc = MethodTypeDesc.of(CD_OBJECT, CD_OBJECT);
        return DynamicCallSiteDesc.of(
                LAMBDA_BSM,
                "apply",
                invokedType,
                applyDesc,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, owner, methodName, implDesc),
                applyDesc);
    }

    private static DynamicCallSiteDesc ifaceCallSite(
            ClassDesc owner, String samName, String methodName, MethodTypeDesc implDesc,
            MethodTypeDesc samDesc, MethodTypeDesc invokedType) {
        return DynamicCallSiteDesc.of(
                LAMBDA_BSM,
                samName,
                invokedType,
                samDesc,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.INTERFACE_STATIC, owner, methodName, implDesc),
                samDesc);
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
