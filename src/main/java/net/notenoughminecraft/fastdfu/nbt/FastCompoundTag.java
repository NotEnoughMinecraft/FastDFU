package net.notenoughminecraft.fastdfu.nbt;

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

/**
 * Mutable {@code TAG_Compound} (ID 10) backed by flat parallel {@code String[]}/{@code FastTag[]}
 * arrays for {@code <= 16} entries, auto-promoting to fastutil {@link Object2ObjectOpenHashMap}
 * when a 17th distinct key is inserted.
 */
public final class FastCompoundTag implements FastTag {
    public static final int PROMOTE_THRESHOLD = 16;

    private String[] keys;
    private FastTag[] values;
    private int size;
    private Object2ObjectOpenHashMap<String, FastTag> map;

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
     * Package-private constructor taking ownership of exact-sized parallel arrays (used by {@link FastNbtIo}).
     */
    FastCompoundTag(String[] keys, FastTag[] values, int size) {
        this.keys = keys;
        this.values = values;
        this.size = size;
    }

    public boolean isPromoted() {
        return map != null;
    }

    public int size() {
        return map != null ? map.size() : size;
    }

    public boolean isEmpty() {
        return map != null ? map.isEmpty() : size == 0;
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
        if (size == PROMOTE_THRESHOLD) {
            promote();
            return map.put(key, value);
        }
        ensureFlatCapacity(size + 1);
        keys[size] = key;
        values[size] = value;
        size++;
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
        if (size == PROMOTE_THRESHOLD) {
            promote();
            map.put(key, value);
            return;
        }
        ensureFlatCapacity(size + 1);
        keys[size] = key;
        values[size] = value;
        size++;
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
        int last = --size;
        if (idx != last) {
            keys[idx] = keys[last];
            values[idx] = values[last];
        }
        keys[last] = null;
        values[last] = null;
        return old;
    }

    public void clear() {
        if (map != null) {
            map.clear();
        } else if (size > 0) {
            Arrays.fill(keys, 0, size, null);
            Arrays.fill(values, 0, size, null);
            size = 0;
        }
    }

    public void forEach(BiConsumer<String, FastTag> action) {
        if (map != null) {
            map.forEach(action);
            return;
        }
        String[] k = keys;
        FastTag[] v = values;
        int n = size;
        for (int i = 0; i < n; i++) {
            action.accept(k[i], v[i]);
        }
    }

    public Set<String> keySet() {
        if (map != null) {
            return map.keySet();
        }
        if (size == 0) {
            return Collections.emptySet();
        }
        return new AbstractSet<>() {
            @Override
            public int size() {
                return size;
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
                        return i < size;
                    }

                    @Override
                    public String next() {
                        if (i >= size) {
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
        if (size == 0) {
            return Collections.emptySet();
        }
        return new AbstractSet<>() {
            @Override
            public int size() {
                return size;
            }

            @Override
            public Iterator<Map.Entry<String, FastTag>> iterator() {
                return new Iterator<>() {
                    private int i = 0;

                    @Override
                    public boolean hasNext() {
                        return i < size;
                    }

                    @Override
                    public Map.Entry<String, FastTag> next() {
                        if (i >= size) {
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
        } else if (size > 0) {
            copy.keys = Arrays.copyOf(keys, size);
            copy.values = Arrays.copyOf(values, size);
            copy.size = size;
        }
        return copy;
    }

    // Direct array access for package-internal fast paths (FastNbtIo, FastNbtOps, FastNbtBridge).
    String[] rawKeys() {
        return keys;
    }

    FastTag[] rawValues() {
        return values;
    }

    int rawSize() {
        return size;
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
        int n = size;
        if (k == null || n == 0) {
            return -1;
        }
        for (int i = 0; i < n; i++) {
            if (k[i] == key) {
                return i;
            }
        }
        for (int i = 0; i < n; i++) {
            if (k[i].equals(key)) {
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
        } else if (minCapacity > keys.length) {
            int newCap = Math.min(PROMOTE_THRESHOLD, Math.max(minCapacity, keys.length << 1));
            keys = Arrays.copyOf(keys, newCap);
            values = Arrays.copyOf(values, newCap);
        }
    }

    private void promote() {
        Object2ObjectOpenHashMap<String, FastTag> m = new Object2ObjectOpenHashMap<>(PROMOTE_THRESHOLD * 2);
        String[] k = keys;
        FastTag[] v = values;
        int n = size;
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
        int n = size;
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
        FastCompoundTag copy = new FastCompoundTag(size());
        if (map != null) {
            Object2ObjectOpenHashMap<String, FastTag> cm = copy.map;
            for (Map.Entry<String, FastTag> e : map.object2ObjectEntrySet()) {
                cm.put(e.getKey(), e.getValue().copy());
            }
        } else if (size > 0) {
            copy.keys = Arrays.copyOf(keys, size);
            FastTag[] cv = new FastTag[size];
            for (int i = 0; i < size; i++) {
                cv[i] = values[i].copy();
            }
            copy.values = cv;
            copy.size = size;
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
        for (int i = 0; i < size; i++) {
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
