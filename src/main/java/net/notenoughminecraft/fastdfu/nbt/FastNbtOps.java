package net.notenoughminecraft.fastdfu.nbt;

import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.Lifecycle;
import com.mojang.serialization.ListBuilder;
import com.mojang.serialization.MapLike;
import com.mojang.serialization.RecordBuilder;
import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * {@link DynamicOps} implementation over {@link FastTag} matching Minecraft 26.4.1's
 * {@code net.minecraft.nbt.NbtOps} semantics while avoiding unnecessary {@code Stream},
 * {@code Pair}, and {@code HashMap} churn.
 */
public final class FastNbtOps implements DynamicOps<FastTag> {
    public static final FastNbtOps INSTANCE = new FastNbtOps();

    private static final DataResult<String> NOT_A_STRING = DataResult.error(() -> "Not a string");
    private static final DataResult<Number> NOT_A_NUMBER = DataResult.error(() -> "Not a number");
    private static final DataResult<Stream<FastTag>> NOT_A_LIST = DataResult.error(() -> "Not a list");
    private static final DataResult<Boolean> BOOL_TRUE = DataResult.success(Boolean.TRUE);
    private static final DataResult<Boolean> BOOL_FALSE = DataResult.success(Boolean.FALSE);
    private static final int CREATE_STR_CACHE_SIZE = 512;
    private static final int CREATE_STR_CACHE_MASK = CREATE_STR_CACHE_SIZE - 1;
    private static final int CREATE_STR_CACHE_MAX_LEN = 64;
    private static final FastStringTag[] CREATE_STRING_CACHE = new FastStringTag[CREATE_STR_CACHE_SIZE];

    private FastNbtOps() {}

    @Override
    public FastTag empty() {
        return FastEndTag.INSTANCE;
    }

    @Override
    public FastTag emptyList() {
        return new FastListTag();
    }

    @Override
    public FastTag emptyMap() {
        return new FastCompoundTag();
    }

    @Override
    public <U> U convertTo(DynamicOps<U> outOps, FastTag input) {
        return switch (input) {
            case FastEndTag ignored -> outOps.empty();
            case FastByteTag b -> outOps.createByte(b.value());
            case FastShortTag s -> outOps.createShort(s.value());
            case FastIntTag i -> outOps.createInt(i.value());
            case FastLongTag l -> outOps.createLong(l.value());
            case FastFloatTag f -> outOps.createFloat(f.value());
            case FastDoubleTag d -> outOps.createDouble(d.value());
            case FastByteArrayTag ba -> outOps.createByteList(wrapByteArray(ba));
            case FastStringTag st -> outOps.createString(st.value());
            case FastListTag ignored -> convertList(outOps, input);
            case FastCompoundTag ignored -> convertMap(outOps, input);
            case FastIntArrayTag ia -> outOps.createIntList(Arrays.stream(ia.getAsIntArray()));
            case FastLongArrayTag la -> outOps.createLongList(Arrays.stream(la.getAsLongArray()));
        };
    }

    @Override
    public DataResult<Number> getNumberValue(FastTag input) {
        if (input instanceof FastNumericTag n) {
            return DataResult.success(n.box());
        }
        return NOT_A_NUMBER;
    }

    @Override
    public FastTag createNumeric(Number i) {
        // Matches vanilla NbtOps.createNumeric -> DoubleTag.valueOf(i.doubleValue()).
        return FastDoubleTag.valueOf(i.doubleValue());
    }

    @Override
    public FastTag createByte(byte value) {
        return FastByteTag.valueOf(value);
    }

    @Override
    public FastTag createShort(short value) {
        return FastShortTag.valueOf(value);
    }

    @Override
    public FastTag createInt(int value) {
        return FastIntTag.valueOf(value);
    }

    @Override
    public FastTag createLong(long value) {
        return FastLongTag.valueOf(value);
    }

    @Override
    public FastTag createFloat(float value) {
        return FastFloatTag.valueOf(value);
    }

    @Override
    public FastTag createDouble(double value) {
        return FastDoubleTag.valueOf(value);
    }

    @Override
    public DataResult<Boolean> getBooleanValue(FastTag input) {
        if (input instanceof FastNumericTag n) {
            // Matches vanilla NbtOps (dcmpl against 0.0 -> NaN yields true).
            return n.doubleValue() != 0.0 ? BOOL_TRUE : BOOL_FALSE;
        }
        @SuppressWarnings("unchecked")
        DataResult<Boolean> err = (DataResult<Boolean>) (DataResult<?>) NOT_A_NUMBER;
        return err;
    }

    @Override
    public FastTag createBoolean(boolean value) {
        return FastByteTag.valueOf(value);
    }

    @Override
    public DataResult<String> getStringValue(FastTag input) {
        if (input instanceof FastStringTag s) {
            return s.asDataResult();
        }
        return NOT_A_STRING;
    }

    @Override
    public FastTag createString(String value) {
        Objects.requireNonNull(value, "StringTag value");
        int len = value.length();
        if (len == 0) {
            return FastStringTag.EMPTY;
        }
        if (len <= CREATE_STR_CACHE_MAX_LEN) {
            int h = (len * 0x9E3779B1)
                    ^ (value.charAt(0) * 31)
                    ^ (value.charAt(len - 1) * 17)
                    ^ (value.charAt(len >>> 1) * 13);
            if (len >= 4) {
                h ^= (value.charAt(1) * 257) ^ (value.charAt(len - 2) * 4099);
            }
            int slot = (h ^ (h >>> 16)) & CREATE_STR_CACHE_MASK;
            FastStringTag cached = CREATE_STRING_CACHE[slot];
            if (cached != null && cached.value().equals(value)) {
                return cached;
            }
            FastStringTag created = FastStringTag.valueOf(value);
            CREATE_STRING_CACHE[slot] = created;
            return created;
        }
        return FastStringTag.valueOf(value);
    }

    @Override
    public DataResult<FastTag> mergeToList(FastTag list, FastTag value) {
        if (list instanceof FastListTag l) {
            FastListTag out = l.isEmpty()
                    ? new FastListTag(1, FastTag.TAG_END)
                    : l.shallowCopyWithCapacity(l.size() + 1);
            out.add(value);
            return DataResult.success(out);
        }
        if (list instanceof FastEndTag) {
            FastListTag out = new FastListTag(1, FastTag.TAG_END);
            out.add(value);
            return DataResult.success(out);
        }
        ListCollector collector = createCollector(list);
        if (collector == null) {
            return DataResult.error(() -> "mergeToList called with not a list: " + list, list);
        }
        return DataResult.success(collector.accept(value).result());
    }

    @Override
    public DataResult<FastTag> mergeToList(FastTag list, List<FastTag> values) {
        int extra = values.size();
        if (list instanceof FastListTag l) {
            FastListTag out = l.isEmpty()
                    ? new FastListTag(extra, FastTag.TAG_END)
                    : l.shallowCopyWithCapacity(l.size() + extra);
            for (int i = 0; i < extra; i++) {
                out.add(values.get(i));
            }
            return DataResult.success(out);
        }
        if (list instanceof FastEndTag) {
            FastListTag out = new FastListTag(extra, FastTag.TAG_END);
            for (int i = 0; i < extra; i++) {
                out.add(values.get(i));
            }
            return DataResult.success(out);
        }
        ListCollector collector = createCollector(list);
        if (collector == null) {
            return DataResult.error(() -> "mergeToList called with not a list: " + list, list);
        }
        for (int i = 0; i < extra; i++) {
            collector = collector.accept(values.get(i));
        }
        return DataResult.success(collector.result());
    }

    @Override
    public DataResult<FastTag> mergeToMap(FastTag map, FastTag key, FastTag value) {
        if (!(map instanceof FastCompoundTag) && !(map instanceof FastEndTag)) {
            return DataResult.error(() -> "mergeToMap called with not a map: " + map, map);
        }
        if (!(key instanceof FastStringTag s)) {
            return DataResult.error(() -> "key is not a string: " + key, map);
        }
        String k = s.value();
        if (map instanceof FastCompoundTag c) {
            return DataResult.success(c.withPut(k, value));
        }
        FastCompoundTag output = new FastCompoundTag(1);
        output.put(k, value);
        return DataResult.success(output);
    }

    @Override
    public DataResult<FastTag> mergeToPrimitive(FastTag prefix, FastTag value) {
        if (prefix != FastEndTag.INSTANCE) {
            return DynamicOps.super.mergeToPrimitive(prefix, value);
        }
        return cachedTagDataResult(value);
    }

    private static DataResult<FastTag> cachedTagDataResult(FastTag value) {
        return switch (value) {
            case FastByteTag b -> b.asTagDataResult();
            case FastShortTag s -> s.asTagDataResult();
            case FastIntTag i -> i.asTagDataResult();
            case FastLongTag l -> l.asTagDataResult();
            case FastFloatTag f -> f == FastFloatTag.ZERO ? FastFloatTag.ZERO_RESULT : DataResult.success(f);
            case FastDoubleTag d -> d == FastDoubleTag.ZERO ? FastDoubleTag.ZERO_RESULT : DataResult.success(d);
            case FastStringTag st -> st == FastStringTag.EMPTY ? FastStringTag.EMPTY_TAG_RESULT : DataResult.success(st);
            default -> DataResult.success(value);
        };
    }

    @Override
    public DataResult<FastTag> mergeToMap(FastTag map, MapLike<FastTag> values) {
        if (!isMapOrEmpty(map)) {
            return DataResult.error(() -> "mergeToMap called with not a map: " + map, map);
        }
        if ((Object) values == MapLike.EMPTY) {
            return DataResult.success(map == empty() ? emptyMap() : map);
        }
        // Fast path when merging a FastCompoundTag MapLike directly (no Stream/Pair allocations).
        if (values instanceof FastCompoundTag src) {
            if (src.isEmpty()) {
                return DataResult.success(map == empty() ? emptyMap() : map);
            }
            FastCompoundTag output = (map instanceof FastCompoundTag c)
                    ? c.withMerged(src)
                    : src.shallowCopy();
            return DataResult.success(output);
        }
        var it = values.entries().iterator();
        if (!it.hasNext()) {
            return DataResult.success(map == empty() ? emptyMap() : map);
        }
        FastCompoundTag output = newMergedCompound(map);
        List<FastTag> invalidKeys = null;
        while (it.hasNext()) {
            Pair<FastTag, FastTag> entry = it.next();
            invalidKeys = putMergedEntry(output, invalidKeys, entry.getFirst(), entry.getSecond());
        }
        return finishMapMerge(output, invalidKeys);
    }

    @Override
    public DataResult<FastTag> mergeToMap(FastTag map, Map<FastTag, FastTag> values) {
        if (!isMapOrEmpty(map)) {
            return DataResult.error(() -> "mergeToMap called with not a map: " + map, map);
        }
        if (values.isEmpty()) {
            return DataResult.success(map == empty() ? emptyMap() : map);
        }
        FastCompoundTag output = (map instanceof FastCompoundTag c)
                ? c.shallowCopyWithExtra(values.size())
                : new FastCompoundTag(values.size());
        List<FastTag> invalidKeys = null;
        for (Map.Entry<FastTag, FastTag> entry : values.entrySet()) {
            invalidKeys = putMergedEntry(output, invalidKeys, entry.getKey(), entry.getValue());
        }
        return finishMapMerge(output, invalidKeys);
    }

    private static boolean isMapOrEmpty(FastTag map) {
        return map instanceof FastCompoundTag || map instanceof FastEndTag;
    }

    private static FastCompoundTag newMergedCompound(FastTag map) {
        return (map instanceof FastCompoundTag c) ? c.shallowCopy() : new FastCompoundTag();
    }

    private static List<FastTag> putMergedEntry(
            FastCompoundTag output, List<FastTag> invalidKeys, FastTag key, FastTag value) {
        if (key instanceof FastStringTag s) {
            output.put(s.value(), value);
            return invalidKeys;
        }
        List<FastTag> bad = invalidKeys != null ? invalidKeys : new ArrayList<>();
        bad.add(key);
        return bad;
    }

    private static DataResult<FastTag> finishMapMerge(FastCompoundTag output, List<FastTag> invalidKeys) {
        if (invalidKeys != null) {
            return DataResult.error(() -> "some keys are not strings: " + invalidKeys, output);
        }
        return DataResult.success(output);
    }

    @Override
    public DataResult<Stream<Pair<FastTag, FastTag>>> getMapValues(FastTag input) {
        if (input instanceof FastCompoundTag c) {
            Object2ObjectOpenHashMap<String, FastTag> map = c.rawMap();
            if (map != null) {
                return DataResult.success(map.object2ObjectEntrySet().stream()
                        .map(e -> Pair.of(FastKeyCache.getStringTag(e.getKey()), e.getValue())));
            }
            int n = c.rawSize();
            if (n == 0) {
                return DataResult.success(Stream.empty());
            }
            @SuppressWarnings("unchecked")
            Pair<FastTag, FastTag>[] pairs = (Pair<FastTag, FastTag>[]) new Pair<?, ?>[n];
            String[] keys = c.rawKeys();
            FastTag[] vals = c.rawValues();
            for (int i = 0; i < n; i++) {
                pairs[i] = Pair.of(FastKeyCache.getStringTag(keys[i]), vals[i]);
            }
            return DataResult.success(Arrays.stream(pairs));
        }
        return DataResult.error(() -> "Not a map: " + input);
    }

    @Override
    public DataResult<Consumer<BiConsumer<FastTag, FastTag>>> getMapEntries(FastTag input) {
        if (input instanceof FastCompoundTag c) {
            return DataResult.success(consumer -> {
                Object2ObjectOpenHashMap<String, FastTag> map = c.rawMap();
                if (map != null) {
                    for (Map.Entry<String, FastTag> e : map.object2ObjectEntrySet()) {
                        consumer.accept(FastKeyCache.getStringTag(e.getKey()), e.getValue());
                    }
                    return;
                }
                String[] keys = c.rawKeys();
                FastTag[] vals = c.rawValues();
                int n = c.rawSize();
                for (int i = 0; i < n; i++) {
                    consumer.accept(FastKeyCache.getStringTag(keys[i]), vals[i]);
                }
            });
        }
        return DataResult.error(() -> "Not a map: " + input);
    }

    @Override
    public DataResult<MapLike<FastTag>> getMap(FastTag input) {
        if (input instanceof FastCompoundTag c) {
            return c.asMapDataResult();
        }
        return DataResult.error(() -> "Not a map: " + input);
    }

    @Override
    public DataResult<FastTag> get(FastTag input, String key) {
        Objects.requireNonNull(key, "StringTag value");
        if (input instanceof FastCompoundTag c) {
            FastTag val = c.get(key);
            if (val != null) {
                return DataResult.success(val);
            }
            return DataResult.error(() -> "No element " + key + " in the map " + input);
        }
        return DataResult.error(() -> "Not a map: " + input);
    }

    @Override
    public DataResult<FastTag> getGeneric(FastTag input, FastTag key) {
        if (!(input instanceof FastCompoundTag c)) {
            return DataResult.error(() -> "Not a map: " + input);
        }
        if (!(key instanceof FastStringTag s)) {
            throw new UnsupportedOperationException("Cannot get map value for non-string key: " + key);
        }
        FastTag val = c.get(s.value());
        if (val != null) {
            return DataResult.success(val);
        }
        return DataResult.error(() -> "No element " + key + " in the map " + input);
    }

    @Override
    public FastTag set(FastTag input, String key, FastTag value) {
        Objects.requireNonNull(key, "StringTag value");
        if (input instanceof FastCompoundTag c) {
            return c.withPut(key, value);
        }
        if (input instanceof FastEndTag) {
            FastCompoundTag output = new FastCompoundTag(1);
            output.put(key, value);
            return output;
        }
        return input;
    }

    @Override
    public FastTag update(FastTag input, String key, Function<FastTag, FastTag> function) {
        Objects.requireNonNull(key, "StringTag value");
        if (input instanceof FastCompoundTag c) {
            FastTag old = c.get(key);
            if (old != null) {
                return c.withPut(key, function.apply(old));
            }
        }
        return input;
    }

    @Override
    public FastTag createMap(Stream<Pair<FastTag, FastTag>> map) {
        FastCompoundTag out = new FastCompoundTag();
        map.forEach(pair -> {
            if (pair.getFirst() instanceof FastStringTag s) {
                out.put(s.value(), pair.getSecond());
            }
        });
        return out;
    }

    @Override
    public FastTag createMap(Map<FastTag, FastTag> map) {
        FastCompoundTag out = new FastCompoundTag(map.size());
        for (Map.Entry<FastTag, FastTag> e : map.entrySet()) {
            if (e.getKey() instanceof FastStringTag s) {
                out.put(s.value(), e.getValue());
            }
        }
        return out;
    }

    @Override
    public DataResult<Stream<FastTag>> getStream(FastTag input) {
        return switch (input) {
            case FastListTag list -> DataResult.success(Arrays.stream(list.rawElements(), 0, list.size()));
            case FastByteArrayTag ba -> {
                int n = ba.length();
                FastTag[] elems = new FastTag[n];
                byte[] buf = ba.backingArray();
                int off = ba.backingOffset();
                for (int i = 0; i < n; i++) {
                    elems[i] = FastByteTag.valueOf(buf[off + i]);
                }
                yield DataResult.success(Arrays.stream(elems));
            }
            case FastIntArrayTag ia -> {
                int n = ia.length();
                FastTag[] elems = new FastTag[n];
                for (int i = 0; i < n; i++) {
                    elems[i] = FastIntTag.valueOf(ia.get(i));
                }
                yield DataResult.success(Arrays.stream(elems));
            }
            case FastLongArrayTag la -> {
                int n = la.length();
                FastTag[] elems = new FastTag[n];
                for (int i = 0; i < n; i++) {
                    elems[i] = FastLongTag.valueOf(la.get(i));
                }
                yield DataResult.success(Arrays.stream(elems));
            }
            default -> NOT_A_LIST;
        };
    }

    @Override
    public DataResult<Consumer<Consumer<FastTag>>> getList(FastTag input) {
        return switch (input) {
            case FastListTag list -> DataResult.success(c -> {
                FastTag[] elems = list.rawElements();
                int n = list.size();
                for (int i = 0; i < n; i++) {
                    c.accept(elems[i]);
                }
            });
            case FastByteArrayTag ba -> DataResult.success(c -> {
                byte[] buf = ba.backingArray();
                int off = ba.backingOffset();
                int n = ba.length();
                for (int i = 0; i < n; i++) {
                    c.accept(FastByteTag.valueOf(buf[off + i]));
                }
            });
            case FastIntArrayTag ia -> DataResult.success(c -> {
                int n = ia.length();
                for (int i = 0; i < n; i++) {
                    c.accept(FastIntTag.valueOf(ia.get(i)));
                }
            });
            case FastLongArrayTag la -> DataResult.success(c -> {
                int n = la.length();
                for (int i = 0; i < n; i++) {
                    c.accept(FastLongTag.valueOf(la.get(i)));
                }
            });
            default -> DataResult.error(() -> "Not a list: " + input);
        };
    }

    @Override
    public FastTag createList(Stream<FastTag> input) {
        FastListTag out = new FastListTag();
        input.forEach(out::add);
        return out;
    }

    @Override
    public DataResult<ByteBuffer> getByteBuffer(FastTag input) {
        if (input instanceof FastByteArrayTag ba) {
            return DataResult.success(wrapByteArray(ba));
        }
        return DynamicOps.super.getByteBuffer(input);
    }

    @Override
    public FastTag createByteList(ByteBuffer input) {
        // Matches vanilla NbtOps.createByteList: reads 0..capacity() via duplicate().clear().
        ByteBuffer dup = input.duplicate().clear();
        byte[] bytes = new byte[input.capacity()];
        dup.get(0, bytes, 0, bytes.length);
        return FastByteArrayTag.of(bytes);
    }

    @Override
    public DataResult<IntStream> getIntStream(FastTag input) {
        if (input instanceof FastIntArrayTag ia) {
            return DataResult.success(Arrays.stream(ia.getAsIntArray()));
        }
        return DynamicOps.super.getIntStream(input);
    }

    @Override
    public FastTag createIntList(IntStream input) {
        return FastIntArrayTag.of(input.toArray());
    }

    @Override
    public DataResult<LongStream> getLongStream(FastTag input) {
        if (input instanceof FastLongArrayTag la) {
            return DataResult.success(Arrays.stream(la.getAsLongArray()));
        }
        return DynamicOps.super.getLongStream(input);
    }

    @Override
    public FastTag createLongList(LongStream input) {
        return FastLongArrayTag.of(input.toArray());
    }

    @Override
    public FastTag remove(FastTag input, String key) {
        if (input instanceof FastCompoundTag c) {
            return c.withoutKey(key);
        }
        return input;
    }

    @Override
    public RecordBuilder<FastTag> mapBuilder() {
        return new FastRecordBuilder(this);
    }

    @Override
    public ListBuilder<FastTag> listBuilder() {
        return new FastListBuilder(this);
    }

    @Override
    public String toString() {
        return "FastNBT";
    }

    private static ByteBuffer wrapByteArray(FastByteArrayTag ba) {
        if (!ba.isSliced() && ba.backingOffset() == 0 && ba.length() == ba.backingArray().length) {
            return ByteBuffer.wrap(ba.backingArray());
        }
        return ByteBuffer.wrap(ba.toByteArray());
    }

    private static ListCollector createCollector(FastTag tag) {
        if (tag instanceof FastEndTag) {
            return new GenericListCollector();
        }
        return switch (tag) {
            case FastListTag list -> list.isEmpty() ? new GenericListCollector() : new GenericListCollector(list);
            case FastByteArrayTag ba -> ba.isEmpty() ? new GenericListCollector() : new ByteListCollector(ba);
            case FastIntArrayTag ia -> ia.isEmpty() ? new GenericListCollector() : new IntListCollector(ia);
            case FastLongArrayTag la -> la.isEmpty() ? new GenericListCollector() : new LongListCollector(la);
            default -> null;
        };
    }

    private interface ListCollector {
        ListCollector accept(FastTag tag);

        FastTag result();
    }

    private static final class GenericListCollector implements ListCollector {
        private final FastListTag result;

        GenericListCollector() {
            this.result = new FastListTag();
        }

        GenericListCollector(FastListTag existing) {
            this.result = existing.shallowCopy();
        }

        GenericListCollector(ByteArrayList bytes) {
            this.result = new FastListTag(bytes.size(), FastTag.TAG_BYTE);
            for (int i = 0, n = bytes.size(); i < n; i++) {
                this.result.add(FastByteTag.valueOf(bytes.getByte(i)));
            }
        }

        GenericListCollector(IntArrayList ints) {
            this.result = new FastListTag(ints.size(), FastTag.TAG_INT);
            for (int i = 0, n = ints.size(); i < n; i++) {
                this.result.add(FastIntTag.valueOf(ints.getInt(i)));
            }
        }

        GenericListCollector(LongArrayList longs) {
            this.result = new FastListTag(longs.size(), FastTag.TAG_LONG);
            for (int i = 0, n = longs.size(); i < n; i++) {
                this.result.add(FastLongTag.valueOf(longs.getLong(i)));
            }
        }

        @Override
        public ListCollector accept(FastTag tag) {
            result.add(tag);
            return this;
        }

        @Override
        public FastTag result() {
            return result;
        }
    }

    private static final class ByteListCollector implements ListCollector {
        private final ByteArrayList values;

        ByteListCollector(FastByteArrayTag existing) {
            int n = existing.length();
            this.values = new ByteArrayList(n + 4);
            this.values.addElements(0, existing.backingArray(), existing.backingOffset(), n);
        }

        @Override
        public ListCollector accept(FastTag tag) {
            if (tag instanceof FastByteTag b) {
                values.add(b.value());
                return this;
            }
            return new GenericListCollector(values).accept(tag);
        }

        @Override
        public FastTag result() {
            return FastByteArrayTag.of(values.toByteArray());
        }
    }

    private static final class IntListCollector implements ListCollector {
        private final IntArrayList values;

        IntListCollector(FastIntArrayTag existing) {
            int[] arr = existing.getAsIntArray();
            this.values = new IntArrayList(arr.length + 4);
            this.values.addElements(0, arr);
        }

        @Override
        public ListCollector accept(FastTag tag) {
            if (tag instanceof FastIntTag i) {
                values.add(i.value());
                return this;
            }
            return new GenericListCollector(values).accept(tag);
        }

        @Override
        public FastTag result() {
            return FastIntArrayTag.of(values.toIntArray());
        }
    }

    private static final class LongListCollector implements ListCollector {
        private final LongArrayList values;

        LongListCollector(FastLongArrayTag existing) {
            long[] arr = existing.getAsLongArray();
            this.values = new LongArrayList(arr.length + 4);
            this.values.addElements(0, arr);
        }

        @Override
        public ListCollector accept(FastTag tag) {
            if (tag instanceof FastLongTag l) {
                values.add(l.value());
                return this;
            }
            return new GenericListCollector(values).accept(tag);
        }

        @Override
        public FastTag result() {
            return FastLongArrayTag.of(values.toLongArray());
        }
    }

    private static final class FastRecordBuilder implements RecordBuilder<FastTag> {
        private final FastNbtOps ops;
        private String singleKey;
        private FastTag singleValue;
        private FastCompoundTag direct;
        private Lifecycle lifecycle = Lifecycle.stable();
        private DataResult<FastCompoundTag> errorState;

        FastRecordBuilder(FastNbtOps ops) {
            this.ops = ops;
        }

        private void putDirect(String key, FastTag value) {
            Objects.requireNonNull(key, "CompoundTag key");
            Objects.requireNonNull(value, "CompoundTag value");
            FastCompoundTag d = direct;
            if (d != null) {
                d.put(key, value);
                return;
            }
            String sk = singleKey;
            if (sk == null) {
                singleKey = key;
                singleValue = value;
                return;
            }
            if (sk == key || sk.equals(key)) {
                singleValue = value;
                return;
            }
            d = new FastCompoundTag(4);
            d.putUnique(sk, singleValue);
            d.putUnique(key, value);
            direct = d;
            singleKey = null;
            singleValue = null;
        }

        private FastCompoundTag ensureDirect() {
            FastCompoundTag d = direct;
            if (d == null) {
                d = new FastCompoundTag();
                if (singleKey != null) {
                    d.putUnique(singleKey, singleValue);
                    singleKey = null;
                    singleValue = null;
                }
                direct = d;
            }
            return d;
        }

        private DataResult<FastCompoundTag> currentResult() {
            if (errorState != null) {
                return errorState;
            }
            return DataResult.success(ensureDirect(), lifecycle);
        }

        @Override
        public DynamicOps<FastTag> ops() {
            return ops;
        }

        @Override
        public RecordBuilder<FastTag> add(String key, FastTag value) {
            if (errorState == null) {
                putDirect(key, value);
                return this;
            }
            errorState = errorState.map(b -> {
                b.put(key, value);
                return b;
            });
            return this;
        }

        @Override
        public RecordBuilder<FastTag> add(String key, DataResult<FastTag> value) {
            if (errorState == null) {
                if (value instanceof DataResult.Success<FastTag> s) {
                    putDirect(key, s.value());
                    lifecycle = lifecycle.add(s.lifecycle());
                    return this;
                }
                errorState = DataResult.success(ensureDirect(), lifecycle).apply2stable((b, v) -> {
                    b.put(key, v);
                    return b;
                }, value);
                return this;
            }
            errorState = errorState.apply2stable((b, v) -> {
                b.put(key, v);
                return b;
            }, value);
            return this;
        }

        @Override
        public RecordBuilder<FastTag> add(FastTag key, FastTag value) {
            if (errorState == null && key instanceof FastStringTag s) {
                putDirect(s.value(), value);
                lifecycle = Lifecycle.experimental();
                return this;
            }
            errorState = ops.getStringValue(key).flatMap(k -> {
                add(k, value);
                return currentResult();
            });
            return this;
        }

        @Override
        public RecordBuilder<FastTag> add(FastTag key, DataResult<FastTag> value) {
            if (errorState == null && key instanceof FastStringTag s) {
                lifecycle = Lifecycle.experimental();
                return add(s.value(), value);
            }
            errorState = ops.getStringValue(key).flatMap(k -> {
                add(k, value);
                return currentResult();
            });
            return this;
        }

        @Override
        public RecordBuilder<FastTag> add(DataResult<FastTag> key, DataResult<FastTag> value) {
            if (errorState == null
                    && key instanceof DataResult.Success<FastTag> ks
                    && ks.value() instanceof FastStringTag s) {
                lifecycle = Lifecycle.experimental();
                return add(s.value(), value);
            }
            errorState = key.flatMap(ops::getStringValue).flatMap(k -> {
                add(k, value);
                return currentResult();
            });
            return this;
        }

        @Override
        public RecordBuilder<FastTag> withErrorsFrom(DataResult<?> result) {
            if (errorState == null && result instanceof DataResult.Success<?> s) {
                lifecycle = lifecycle.add(s.lifecycle());
                return this;
            }
            errorState = currentResult().flatMap(b -> result.map(ignored -> b));
            return this;
        }

        @Override
        public RecordBuilder<FastTag> setLifecycle(Lifecycle lifecycle) {
            if (errorState == null) {
                this.lifecycle = lifecycle;
            } else {
                errorState = errorState.setLifecycle(lifecycle);
            }
            return this;
        }

        @Override
        public RecordBuilder<FastTag> mapError(UnaryOperator<String> onError) {
            if (errorState != null) {
                errorState = errorState.mapError(onError);
            }
            return this;
        }

        @Override
        public DataResult<FastTag> build(FastTag prefix) {
            String sk = this.singleKey;
            FastTag sv = this.singleValue;
            FastCompoundTag d = this.direct;
            DataResult<FastCompoundTag> err = this.errorState;
            this.singleKey = null;
            this.singleValue = null;
            this.direct = null;
            this.lifecycle = Lifecycle.stable();
            this.errorState = null;
            if (err == null) {
                if (sk != null) {
                    if (prefix == null || prefix == FastEndTag.INSTANCE) {
                        return DataResult.success(FastCompoundTag.ofSharedKeys(new String[]{sk}, new FastTag[]{sv}, 1));
                    }
                    if (prefix instanceof FastCompoundTag c) {
                        return DataResult.success(c.withPut(sk, sv));
                    }
                    return DataResult.error(() -> "mergeToMap called with not a map: " + prefix, prefix);
                }
                return buildFromCompound(d, prefix);
            }
            return err.flatMap(b -> buildFromCompound(b, prefix));
        }

        private static DataResult<FastTag> buildFromCompound(FastCompoundTag d, FastTag prefix) {
            if (prefix == null || prefix == FastEndTag.INSTANCE) {
                return DataResult.success(d != null ? d : new FastCompoundTag());
            }
            if (prefix instanceof FastCompoundTag c) {
                if (d == null || d.isEmpty()) {
                    return DataResult.success(c);
                }
                if (c.isEmpty()) {
                    return DataResult.success(d);
                }
                return DataResult.success(c.withMerged(d));
            }
            return DataResult.error(() -> "mergeToMap called with not a map: " + prefix, prefix);
        }
    }

    private static final class FastListBuilder implements ListBuilder<FastTag> {
        private final FastNbtOps ops;
        private FastListTag direct;
        private Lifecycle lifecycle = Lifecycle.stable();
        private DataResult<FastListTag> errorState;

        FastListBuilder(FastNbtOps ops) {
            this.ops = ops;
        }

        private FastListTag ensureDirect() {
            FastListTag d = direct;
            if (d == null) {
                d = new FastListTag(4, FastTag.TAG_END);
                direct = d;
            }
            return d;
        }

        private DataResult<FastListTag> currentResult() {
            if (errorState != null) {
                return errorState;
            }
            return DataResult.success(ensureDirect(), lifecycle);
        }

        @Override
        public DynamicOps<FastTag> ops() {
            return ops;
        }

        @Override
        public ListBuilder<FastTag> add(FastTag value) {
            if (errorState == null) {
                ensureDirect().add(value);
                return this;
            }
            errorState = errorState.map(b -> {
                b.add(value);
                return b;
            });
            return this;
        }

        @Override
        public ListBuilder<FastTag> add(DataResult<FastTag> value) {
            if (errorState == null) {
                if (value instanceof DataResult.Success<FastTag> s) {
                    ensureDirect().add(s.value());
                    lifecycle = lifecycle.add(s.lifecycle());
                    return this;
                }
                errorState = DataResult.success(ensureDirect(), lifecycle).apply2stable((b, v) -> {
                    b.add(v);
                    return b;
                }, value);
                return this;
            }
            errorState = errorState.apply2stable((b, v) -> {
                b.add(v);
                return b;
            }, value);
            return this;
        }

        @Override
        public ListBuilder<FastTag> withErrorsFrom(DataResult<?> result) {
            if (errorState == null && result instanceof DataResult.Success<?> s) {
                lifecycle = lifecycle.add(s.lifecycle());
                return this;
            }
            errorState = currentResult().flatMap(b -> result.map(ignored -> b));
            return this;
        }

        @Override
        public ListBuilder<FastTag> mapError(UnaryOperator<String> onError) {
            if (errorState != null) {
                errorState = errorState.mapError(onError);
            }
            return this;
        }

        @Override
        public DataResult<FastTag> build(FastTag prefix) {
            FastListTag d = this.direct;
            DataResult<FastListTag> err = this.errorState;
            this.direct = null;
            this.lifecycle = Lifecycle.stable();
            this.errorState = null;
            if (err == null) {
                return buildFromList(ops, d, prefix);
            }
            return err.flatMap(b -> buildFromList(ops, b, prefix));
        }

        private static DataResult<FastTag> buildFromList(FastNbtOps ops, FastListTag d, FastTag prefix) {
            if (prefix == FastEndTag.INSTANCE) {
                return DataResult.success(d != null ? d : new FastListTag());
            }
            if (prefix instanceof FastListTag l) {
                if (l.isEmpty()) {
                    return DataResult.success(d != null ? d : new FastListTag());
                }
                if (d == null || d.isEmpty()) {
                    return DataResult.success(l.shallowCopy());
                }
                FastListTag out = l.shallowCopyWithCapacity(l.size() + d.size());
                out.addAll(d);
                return DataResult.success(out);
            }
            List<FastTag> values = (d == null || d.isEmpty())
                    ? List.of()
                    : Arrays.asList(Arrays.copyOf(d.rawElements(), d.size()));
            return ops.mergeToList(prefix, values);
        }
    }
}
