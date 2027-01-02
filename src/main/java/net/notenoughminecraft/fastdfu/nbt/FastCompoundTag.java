package net.notenoughminecraft.fastdfu.nbt;

import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.MapLike;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

/**
 * Mutable {@code TAG_Compound} (ID 10) backed by flat parallel {@code String[]}/{@code FastTag[]}
 * arrays for {@code <= 16} entries, auto-promoting to fastutil {@link Object2ObjectOpenHashMap}
 * when a 17th distinct key is inserted.
 */
public final class FastCompoundTag implements FastTag, MapLike<FastTag> {
    public static final int PROMOTE_THRESHOLD = 16;
    private static final int SHARED_KEYS_BIT = 0x4000_0000;
    private static final int SIZE_MASK = 0x3FFF_FFFF;

    private String[] keys;
    private FastTag[] values;
    // Low 30 bits hold flat entry count (0..16); bit 30 marks keys[] immutable/shared (COW on mutation).
    private int size;
    private Object2ObjectOpenHashMap<String, FastTag> map;
    // Fits in the existing 4-byte CompressedOops padding (28B -> 32B) with zero heap growth.
    private DataResult<MapLike<FastTag>> cachedMapResult;

    public FastCompoundTag() {
    }

    public FastCompoundTag(int expectedSize) {
        if (expectedSize > PROMOTE_THRESHOLD) {
            this.map = new Object2ObjectOpenHashMap<>(expectedSize);
        } else if (expectedSize > 0) {
            this.keys = new String[expectedSize];
            this.values = new FastTag[expectedSize];
        }
    }

    /**
     * Package-private constructor taking ownership of exact-sized parallel arrays.
     */
    FastCompoundTag(String[] keys, FastTag[] values, int size) {
        this.keys = keys;
        this.values = values;
        this.size = size;
    }

    /**
     * Package-private factory marking {@code keys} copy-on-write shared so persistent
     * overwrite chains reuse {@code keys} without allocating new {@code String[]} arrays.
     */
    static FastCompoundTag ofSharedKeys(String[] keys, FastTag[] values, int count) {
        return new FastCompoundTag(keys, values, count | SHARED_KEYS_BIT);
    }

    private static FastCompoundTag fromOwnedMap(Object2ObjectOpenHashMap<String, FastTag> map) {
        FastCompoundTag tag = new FastCompoundTag();
        tag.map = map;
        return tag;
    }

    public boolean isPromoted() {
        return map != null;
    }

    public int size() {
        return map != null ? map.size() : (size & SIZE_MASK);
    }

    public boolean isEmpty() {
        return map != null ? map.isEmpty() : (size & SIZE_MASK) == 0;
    }

    public boolean containsKey(String key) {
        if (map != null) {
            return map.containsKey(key);
        }
        return indexOf(key) >= 0;
    }

    public boolean contains(String key) {
        return containsKey(key);
    }

    public FastTag get(String key) {
        if (map != null) {
            return map.get(key);
        }
        int idx = indexOf(key);
        return idx >= 0 ? values[idx] : null;
    }

    public FastTag put(String key, FastTag value) {
        Objects.requireNonNull(key, "CompoundTag key");
        Objects.requireNonNull(value, "CompoundTag value");
        if (map != null) {
            return map.put(key, value);
        }
        int idx = indexOf(key);
        if (idx >= 0) {
            FastTag old = values[idx];
            values[idx] = value;
            return old;
        }
        int n = size & SIZE_MASK;
        if (n == PROMOTE_THRESHOLD) {
            promote();
            return map.put(key, value);
        }
        ensureFlatCapacity(n + 1);
        keys[n] = key;
        values[n] = value;
        size = n + 1;
        return null;
    }

    /**
     * Inserts a key guaranteed to be absent (e.g., when copying from an existing map).
     */
    void putUnique(String key, FastTag value) {
        if (map != null) {
            map.put(key, value);
            return;
        }
        int n = size & SIZE_MASK;
        if (n == PROMOTE_THRESHOLD) {
            promote();
            map.put(key, value);
            return;
        }
        ensureFlatCapacity(n + 1);
        keys[n] = key;
        values[n] = value;
        size = n + 1;
    }

    public FastTag remove(String key) {
        if (map != null) {
            return map.remove(key);
        }
        int idx = indexOf(key);
        if (idx < 0) {
            return null;
        }
        FastTag old = values[idx];
        int n = size & SIZE_MASK;
        if ((size & SHARED_KEYS_BIT) != 0) {
            keys = Arrays.copyOf(keys, n);
        }
        int last = n - 1;
        if (idx != last) {
            keys[idx] = keys[last];
            values[idx] = values[last];
        }
        keys[last] = null;
        values[last] = null;
        size = last;
        return old;
    }

    public void clear() {
        if (map != null) {
            map.clear();
        } else {
            int n = size & SIZE_MASK;
            if (n > 0) {
                if ((size & SHARED_KEYS_BIT) != 0) {
                    keys = null;
                    values = null;
                } else {
                    Arrays.fill(keys, 0, n, null);
                    Arrays.fill(values, 0, n, null);
                }
                size = 0;
            }
        }
    }

    public void forEach(BiConsumer<String, FastTag> action) {
        if (map != null) {
            map.forEach(action);
            return;
        }
        String[] k = keys;
        FastTag[] v = values;
        int n = size & SIZE_MASK;
        for (int i = 0; i < n; i++) {
            action.accept(k[i], v[i]);
        }
    }

    public Set<String> keySet() {
        if (map != null) {
            return map.keySet();
        }
        if ((size & SIZE_MASK) == 0) {
            return Collections.emptySet();
        }
        return new AbstractSet<>() {
            @Override
            public int size() {
                return rawSize();
            }

            @Override
            public boolean contains(Object o) {
                return o instanceof String s && containsKey(s);
            }

            @Override
            public Iterator<String> iterator() {
                return new Iterator<>() {
                    private int i = 0;

                    @Override
                    public boolean hasNext() {
                        return i < rawSize();
                    }

                    @Override
                    public String next() {
                        if (i >= rawSize()) {
                            throw new NoSuchElementException();
                        }
                        return keys[i++];
                    }
                };
            }
        };
    }

    public Set<Map.Entry<String, FastTag>> entrySet() {
        if (map != null) {
            return map.entrySet();
        }
        if ((size & SIZE_MASK) == 0) {
            return Collections.emptySet();
        }
        return new AbstractSet<>() {
            @Override
            public int size() {
                return rawSize();
            }

            @Override
            public Iterator<Map.Entry<String, FastTag>> iterator() {
                return new Iterator<>() {
                    private int i = 0;

                    @Override
                    public boolean hasNext() {
                        return i < rawSize();
                    }

                    @Override
                    public Map.Entry<String, FastTag> next() {
                        if (i >= rawSize()) {
                            throw new NoSuchElementException();
                        }
                        int idx = i++;
                        return new AbstractMap.SimpleImmutableEntry<>(keys[idx], values[idx]);
                    }
                };
            }
        };
    }

    public FastCompoundTag shallowCopy() {
        FastCompoundTag copy = new FastCompoundTag();
        if (map != null) {
            copy.map = map.clone();
        } else {
            int n = size & SIZE_MASK;
            if (n > 0) {
                copy.keys = (size & SHARED_KEYS_BIT) != 0 ? keys : Arrays.copyOf(keys, n);
                copy.values = Arrays.copyOf(values, n);
                copy.size = n | SHARED_KEYS_BIT;
            }
        }
        return copy;
    }

    @Override
    public FastTag get(FastTag key) {
        if (key instanceof FastStringTag s) {
            return get(s.value());
        }
        throw new UnsupportedOperationException("Cannot get map value for non-string key: " + key);
    }

    @Override
    public Stream<Pair<FastTag, FastTag>> entries() {
        return FastNbtOps.INSTANCE.getMapValues(this).result().orElse(Stream.empty());
    }

    boolean isSingleKey(String key) {
        if (map != null) {
            return map.size() == 1 && map.containsKey(key);
        }
        if ((size & SIZE_MASK) != 1) {
            return false;
        }
        String k0 = keys[0];
        return k0 == key || k0.equals(key);
    }

    /**
     * Returns a lazily cached {@code DataResult.Success<MapLike<FastTag>>} view over {@code this}.
     * Thread-safe via benign publication of {@code DataResult$Success}, which stores only
     * immutable {@code final} fields.
     */
    DataResult<MapLike<FastTag>> asMapDataResult() {
        DataResult<MapLike<FastTag>> r = cachedMapResult;
        if (r == null) {
            r = DataResult.success(this);
            cachedMapResult = r;
        }
        return r;
    }

    /**
     * Single-pass persistent put: returns {@code this} when unchanged (identity, bit-exact
     * numeric equality, or canonical string equality), reuses {@code keys[]} when overwriting
     * a key on a {@code SHARED_KEYS_BIT} compound, and otherwise allocates the exact target
     * capacity once without a second {@code indexOf} or resize copy.
     */
    FastCompoundTag withPut(String key, FastTag value) {
        Objects.requireNonNull(key, "CompoundTag key");
        Objects.requireNonNull(value, "CompoundTag value");
        if (map != null) {
            FastTag old = map.get(key);
            if (old != null && isSameOrExactValue(old, value)) {
                return this;
            }
            Object2ObjectOpenHashMap<String, FastTag> cm = map.clone();
            cm.put(key, value);
            return fromOwnedMap(cm);
        }
        int n = size & SIZE_MASK;
        int idx = indexOf(key);
        if (idx >= 0) {
            if (isSameOrExactValue(values[idx], value)) {
                return this;
            }
            String[] ck = (size & SHARED_KEYS_BIT) != 0 ? keys : Arrays.copyOf(keys, n);
            FastTag[] cv = Arrays.copyOf(values, n);
            cv[idx] = value;
            return new FastCompoundTag(ck, cv, n | SHARED_KEYS_BIT);
        }
        if (n == PROMOTE_THRESHOLD) {
            Object2ObjectOpenHashMap<String, FastTag> m = new Object2ObjectOpenHashMap<>(PROMOTE_THRESHOLD * 2);
            for (int i = 0; i < n; i++) {
                m.put(keys[i], values[i]);
            }
            m.put(key, value);
            return fromOwnedMap(m);
        }
        int newSize = n + 1;
        String[] ck = new String[newSize];
        FastTag[] cv = new FastTag[newSize];
        if (n > 0) {
            System.arraycopy(keys, 0, ck, 0, n);
            System.arraycopy(values, 0, cv, 0, n);
        }
        ck[n] = key;
        cv[n] = value;
        return new FastCompoundTag(ck, cv, newSize | SHARED_KEYS_BIT);
    }

    /**
     * Single-pass persistent remove: returns {@code this} if absent, empty compound when removing
     * the sole entry, or an exact {@code size - 1} copy preserving swap-with-last layout.
     */
    FastCompoundTag withoutKey(String key) {
        if (map != null) {
            if (!map.containsKey(key)) {
                return this;
            }
            Object2ObjectOpenHashMap<String, FastTag> cm = map.clone();
            cm.remove(key);
            return fromOwnedMap(cm);
        }
        int n = size & SIZE_MASK;
        int idx = indexOf(key);
        if (idx < 0) {
            return this;
        }
        if (n == 1) {
            return new FastCompoundTag();
        }
        int newSize = n - 1;
        String[] ck = new String[newSize];
        FastTag[] cv = new FastTag[newSize];
        System.arraycopy(keys, 0, ck, 0, newSize);
        System.arraycopy(values, 0, cv, 0, newSize);
        if (idx != newSize) {
            ck[idx] = keys[newSize];
            cv[idx] = values[newSize];
        }
        return new FastCompoundTag(ck, cv, newSize | SHARED_KEYS_BIT);
    }

    /**
     * Lazy copy-on-write persistent merge: returns {@code this} if every entry in {@code extra}
     * is already present with an identical ref, bit-exact numeric tag, or canonical string tag;
     * otherwise copies once with sufficient capacity to avoid resize copies.
     */
    FastCompoundTag withMerged(FastCompoundTag extra) {
        int extraSize = extra.size();
        if (extraSize == 0) {
            return this;
        }
        if (extraSize == 1 && extra.map == null) {
            return withPut(extra.keys[0], extra.values[0]);
        }
        if (map != null) {
            return withMergedPromoted(extra);
        }
        int n = size & SIZE_MASK;
        if (n == 0) {
            return extra.shallowCopy();
        }
        FastCompoundTag out = null;
        Object2ObjectOpenHashMap<String, FastTag> extraMap = extra.map;
        if (extraMap != null) {
            int remaining = extraSize;
            for (Map.Entry<String, FastTag> e : extraMap.object2ObjectEntrySet()) {
                String ek = e.getKey();
                FastTag ev = e.getValue();
                if (out == null) {
                    int idx = indexOf(ek);
                    if (idx >= 0 && isSameOrExactValue(values[idx], ev)) {
                        remaining--;
                        continue;
                    }
                    out = shallowCopyWithExtra(remaining);
                    if (idx >= 0) {
                        out.putAtExistingOrMap(idx, ek, ev);
                    } else {
                        out.putUnique(ek, ev);
                    }
                } else {
                    out.put(ek, ev);
                }
                remaining--;
            }
            return out != null ? out : this;
        }
        String[] ekArr = extra.keys;
        FastTag[] evArr = extra.values;
        for (int i = 0; i < extraSize; i++) {
            String ek = ekArr[i];
            FastTag ev = evArr[i];
            if (out == null) {
                int idx = indexOf(ek);
                if (idx >= 0 && isSameOrExactValue(values[idx], ev)) {
                    continue;
                }
                out = shallowCopyWithExtra(extraSize - i);
                if (idx >= 0) {
                    out.putAtExistingOrMap(idx, ek, ev);
                } else {
                    out.putUnique(ek, ev);
                }
            } else {
                out.put(ek, ev);
            }
        }
        return out != null ? out : this;
    }

    private FastCompoundTag withMergedPromoted(FastCompoundTag extra) {
        Object2ObjectOpenHashMap<String, FastTag> cm = null;
        Object2ObjectOpenHashMap<String, FastTag> extraMap = extra.map;
        if (extraMap != null) {
            for (Map.Entry<String, FastTag> e : extraMap.object2ObjectEntrySet()) {
                String ek = e.getKey();
                FastTag ev = e.getValue();
                if (cm == null) {
                    FastTag old = map.get(ek);
                    if (old != null && isSameOrExactValue(old, ev)) {
                        continue;
                    }
                    cm = map.clone();
                }
                cm.put(ek, ev);
            }
            return cm != null ? fromOwnedMap(cm) : this;
        }
        String[] ekArr = extra.keys;
        FastTag[] evArr = extra.values;
        int extraSize = extra.rawSize();
        for (int i = 0; i < extraSize; i++) {
            String ek = ekArr[i];
            FastTag ev = evArr[i];
            if (cm == null) {
                FastTag old = map.get(ek);
                if (old != null && isSameOrExactValue(old, ev)) {
                    continue;
                }
                cm = map.clone();
            }
            cm.put(ek, ev);
        }
        return cm != null ? fromOwnedMap(cm) : this;
    }

    FastCompoundTag shallowCopyWithExtra(int extra) {
        if (map != null) {
            return fromOwnedMap(map.clone());
        }
        int n = size & SIZE_MASK;
        if (n == 0) {
            return new FastCompoundTag(extra);
        }
        long cap = (long) n + Math.max(0, extra);
        if (cap > PROMOTE_THRESHOLD) {
            int mapCap = (int) Math.min(Integer.MAX_VALUE / 2, Math.max(PROMOTE_THRESHOLD * 2L, cap));
            Object2ObjectOpenHashMap<String, FastTag> m = new Object2ObjectOpenHashMap<>(mapCap);
            for (int i = 0; i < n; i++) {
                m.put(keys[i], values[i]);
            }
            return fromOwnedMap(m);
        }
        int flatCap = (int) cap;
        FastCompoundTag copy = new FastCompoundTag();
        copy.keys = Arrays.copyOf(keys, flatCap);
        copy.values = Arrays.copyOf(values, flatCap);
        copy.size = n;
        return copy;
    }

    private void putAtExistingOrMap(int idx, String key, FastTag value) {
        if (map != null) {
            map.put(key, value);
        } else {
            values[idx] = value;
        }
    }

    private static boolean isSameOrExactValue(FastTag old, FastTag value) {
        if (old == value) {
            return true;
        }
        if (old instanceof FastNumericTag) {
            return old.exactEquals(value);
        }
        return old instanceof FastStringTag s1
                && value instanceof FastStringTag s2
                && s1.isSameCanonical(s2);
    }

    // Direct array access for package-internal fast paths (FastNbtIo, FastNbtOps, FastNbtBridge).
    String[] rawKeys() {
        return keys;
    }

    FastTag[] rawValues() {
        return values;
    }

    int rawSize() {
        return size & SIZE_MASK;
    }

    Object2ObjectOpenHashMap<String, FastTag> rawMap() {
        return map;
    }

    // --- Typed convenience helpers ---

    public byte getByte(String key, byte defaultValue) {
        return get(key) instanceof FastNumericTag n ? n.byteValue() : defaultValue;
    }

    public short getShort(String key, short defaultValue) {
        return get(key) instanceof FastNumericTag n ? n.shortValue() : defaultValue;
    }

    public int getInt(String key, int defaultValue) {
        return get(key) instanceof FastNumericTag n ? n.intValue() : defaultValue;
    }

    public long getLong(String key, long defaultValue) {
        return get(key) instanceof FastNumericTag n ? n.longValue() : defaultValue;
    }

    public float getFloat(String key, float defaultValue) {
        return get(key) instanceof FastNumericTag n ? n.floatValue() : defaultValue;
    }

    public double getDouble(String key, double defaultValue) {
        return get(key) instanceof FastNumericTag n ? n.doubleValue() : defaultValue;
    }

    public boolean getBoolean(String key, boolean defaultValue) {
        return get(key) instanceof FastNumericTag n ? n.byteValue() != 0 : defaultValue;
    }

    public String getString(String key) {
        return get(key) instanceof FastStringTag s ? s.value() : null;
    }

    public FastCompoundTag getCompound(String key) {
        return get(key) instanceof FastCompoundTag c ? c : null;
    }

    public FastListTag getList(String key) {
        return get(key) instanceof FastListTag l ? l : null;
    }

    public FastByteArrayTag getByteArray(String key) {
        return get(key) instanceof FastByteArrayTag b ? b : null;
    }

    public FastIntArrayTag getIntArray(String key) {
        return get(key) instanceof FastIntArrayTag a ? a : null;
    }

    public FastLongArrayTag getLongArray(String key) {
        return get(key) instanceof FastLongArrayTag a ? a : null;
    }

    public void putByte(String key, byte v) {
        put(key, FastByteTag.valueOf(v));
    }

    public void putBoolean(String key, boolean v) {
        put(key, FastByteTag.valueOf(v));
    }

    public void putShort(String key, short v) {
        put(key, FastShortTag.valueOf(v));
    }

    public void putInt(String key, int v) {
        put(key, FastIntTag.valueOf(v));
    }

    public void putLong(String key, long v) {
        put(key, FastLongTag.valueOf(v));
    }

    public void putFloat(String key, float v) {
        put(key, FastFloatTag.valueOf(v));
    }

    public void putDouble(String key, double v) {
        put(key, FastDoubleTag.valueOf(v));
    }

    public void putString(String key, String v) {
        put(key, FastStringTag.valueOf(v));
    }

    private int indexOf(String key) {
        String[] k = keys;
        int n = size & SIZE_MASK;
        if (k == null || n == 0 || key == null) {
            return -1;
        }
        for (int i = 0; i < n; i++) {
            if (k[i] == key) {
                return i;
            }
        }
        return indexOfSlow(k, n, key);
    }

    private static int indexOfSlow(String[] k, int n, String key) {
        int len = key.length();
        char c0 = len > 0 ? key.charAt(0) : 0;
        for (int i = 0; i < n; i++) {
            String ki = k[i];
            if (ki.length() == len && (len == 0 || ki.charAt(0) == c0) && ki.equals(key)) {
                return i;
            }
        }
        return -1;
    }

    private void ensureFlatCapacity(int minCapacity) {
        if (keys == null) {
            int cap = Math.max(4, minCapacity);
            keys = new String[cap];
            values = new FastTag[cap];
            size = 0;
        } else if (minCapacity > keys.length) {
            int newCap = Math.min(PROMOTE_THRESHOLD, Math.max(minCapacity, keys.length << 1));
            keys = Arrays.copyOf(keys, newCap);
            values = Arrays.copyOf(values, newCap);
            size &= SIZE_MASK;
        } else if ((size & SHARED_KEYS_BIT) != 0) {
            keys = Arrays.copyOf(keys, keys.length);
            size &= SIZE_MASK;
        }
    }

    private void promote() {
        Object2ObjectOpenHashMap<String, FastTag> m = new Object2ObjectOpenHashMap<>(PROMOTE_THRESHOLD * 2);
        String[] k = keys;
        FastTag[] v = values;
        int n = size & SIZE_MASK;
        for (int i = 0; i < n; i++) {
            m.put(k[i], v[i]);
        }
        this.map = m;
        this.keys = null;
        this.values = null;
        this.size = 0;
    }

    @Override
    public byte id() {
        return TAG_COMPOUND;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof FastCompoundTag o) || this.size() != o.size()) {
            return false;
        }
        if (map != null) {
            for (Map.Entry<String, FastTag> e : map.object2ObjectEntrySet()) {
                FastTag ov = o.get(e.getKey());
                if (ov == null || !e.getValue().exactEquals(ov)) {
                    return false;
                }
            }
            return true;
        }
        String[] k = keys;
        FastTag[] v = values;
        int n = size & SIZE_MASK;
        for (int i = 0; i < n; i++) {
            FastTag ov = o.get(k[i]);
            if (ov == null || !v[i].exactEquals(ov)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public FastCompoundTag copy() {
        int n = map != null ? map.size() : (size & SIZE_MASK);
        FastCompoundTag copy = new FastCompoundTag(n);
        if (map != null) {
            Object2ObjectOpenHashMap<String, FastTag> cm = copy.map;
            for (Map.Entry<String, FastTag> e : map.object2ObjectEntrySet()) {
                cm.put(e.getKey(), e.getValue().copy());
            }
        } else if (n > 0) {
            copy.keys = Arrays.copyOf(keys, n);
            FastTag[] cv = new FastTag[n];
            for (int i = 0; i < n; i++) {
                cv[i] = values[i].copy();
            }
            copy.values = cv;
            copy.size = n;
        }
        return copy;
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof FastCompoundTag o && exactEquals(o);
    }

    @Override
    public int hashCode() {
        int h = 0;
        if (map != null) {
            for (Map.Entry<String, FastTag> e : map.object2ObjectEntrySet()) {
                h += e.getKey().hashCode() ^ e.getValue().hashCode();
            }
            return h;
        }
        int n = size & SIZE_MASK;
        for (int i = 0; i < n; i++) {
            h += keys[i].hashCode() ^ values[i].hashCode();
        }
        return h;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        boolean[] first = {true};
        forEach((k, v) -> {
            if (!first[0]) {
                sb.append(',');
            }
            first[0] = false;
            sb.append(k).append(':').append(v);
        });
        sb.append('}');
        return sb.toString();
    }
}
