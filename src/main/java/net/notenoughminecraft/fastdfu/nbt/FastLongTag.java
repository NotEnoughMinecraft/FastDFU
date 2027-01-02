package net.notenoughminecraft.fastdfu.nbt;

import com.mojang.serialization.DataResult;

/**
 * Immutable {@code TAG_Long} (ID 4) with small-value flyweight cache.
 */
public final class FastLongTag implements FastNumericTag {
    private static final int CACHE_MIN = -128;
    private static final int CACHE_MAX = 1024;
    private static final FastLongTag[] CACHE = new FastLongTag[CACHE_MAX - CACHE_MIN + 1];
    @SuppressWarnings("unchecked")
    private static final DataResult<FastTag>[] TAG_RESULTS = new DataResult[CACHE.length];

    static {
        for (int i = CACHE_MIN; i <= CACHE_MAX; i++) {
            CACHE[i - CACHE_MIN] = new FastLongTag(i);
        }
    }

    public static final FastLongTag ZERO = CACHE[-CACHE_MIN];

    private final long value;

    private FastLongTag(long value) {
        this.value = value;
    }

    public static FastLongTag valueOf(long value) {
        if (value >= CACHE_MIN && value <= CACHE_MAX) {
            return CACHE[(int) value - CACHE_MIN];
        }
        return new FastLongTag(value);
    }

    DataResult<FastTag> asTagDataResult() {
        if (value >= CACHE_MIN && value <= CACHE_MAX) {
            int idx = (int) value - CACHE_MIN;
            DataResult<FastTag> r = TAG_RESULTS[idx];
            if (r == null) {
                r = DataResult.success(this);
                TAG_RESULTS[idx] = r;
            }
            return r;
        }
        return DataResult.success(this);
    }

    public long value() {
        return value;
    }

    @Override
    public byte id() {
        return TAG_LONG;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        return this == other || (other instanceof FastLongTag l && l.value == this.value);
    }

    @Override
    public FastLongTag copy() {
        return this;
    }

    @Override
    public byte byteValue() {
        return (byte) (value & 0xFFL);
    }

    @Override
    public short shortValue() {
        return (short) (value & 0xFFFFL);
    }

    @Override
    public int intValue() {
        return (int) value;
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
        return obj instanceof FastLongTag l && l.value == this.value;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(value);
    }

    @Override
    public String toString() {
        return value + "L";
    }
}
