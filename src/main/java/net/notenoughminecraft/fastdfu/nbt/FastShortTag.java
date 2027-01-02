package net.notenoughminecraft.fastdfu.nbt;

import com.mojang.serialization.DataResult;

/**
 * Immutable {@code TAG_Short} (ID 2) with small-value flyweight cache.
 */
public final class FastShortTag implements FastNumericTag {
    private static final int CACHE_MIN = -128;
    private static final int CACHE_MAX = 1024;
    private static final FastShortTag[] CACHE = new FastShortTag[CACHE_MAX - CACHE_MIN + 1];
    @SuppressWarnings("unchecked")
    private static final DataResult<FastTag>[] TAG_RESULTS = new DataResult[CACHE.length];

    static {
        for (int i = CACHE_MIN; i <= CACHE_MAX; i++) {
            CACHE[i - CACHE_MIN] = new FastShortTag((short) i);
        }
    }

    public static final FastShortTag ZERO = CACHE[-CACHE_MIN];

    private final short value;

    private FastShortTag(short value) {
        this.value = value;
    }

    public static FastShortTag valueOf(short value) {
        if (value >= CACHE_MIN && value <= CACHE_MAX) {
            return CACHE[value - CACHE_MIN];
        }
        return new FastShortTag(value);
    }

    DataResult<FastTag> asTagDataResult() {
        if (value >= CACHE_MIN && value <= CACHE_MAX) {
            int idx = value - CACHE_MIN;
            DataResult<FastTag> r = TAG_RESULTS[idx];
            if (r == null) {
                r = DataResult.success(this);
                TAG_RESULTS[idx] = r;
            }
            return r;
        }
        return DataResult.success(this);
    }

    public short value() {
        return value;
    }

    @Override
    public byte id() {
        return TAG_SHORT;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        return this == other || (other instanceof FastShortTag s && s.value == this.value);
    }

    @Override
    public FastShortTag copy() {
        return this;
    }

    @Override
    public byte byteValue() {
        return (byte) (value & 0xFF);
    }

    @Override
    public short shortValue() {
        return value;
    }

    @Override
    public int intValue() {
        return value;
    }

    @Override
    public long longValue() {
        return value;
    }

    @Override
    public float floatValue() {
        return value;
    }

    @Override
    public double doubleValue() {
        return value;
    }

    @Override
    public Number box() {
        return value;
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof FastShortTag s && s.value == this.value;
    }

    @Override
    public int hashCode() {
        return Short.hashCode(value);
    }

    @Override
    public String toString() {
        return value + "s";
    }
}
