package net.notenoughminecraft.fastdfu.nbt;

import com.mojang.serialization.DataResult;

/**
 * Immutable {@code TAG_Int} (ID 3) with small-value flyweight cache.
 */
public final class FastIntTag implements FastNumericTag {
    private static final int CACHE_MIN = -128;
    private static final int CACHE_MAX = 1024;
    private static final FastIntTag[] CACHE = new FastIntTag[CACHE_MAX - CACHE_MIN + 1];
    @SuppressWarnings("unchecked")
    private static final DataResult<FastTag>[] TAG_RESULTS = new DataResult[CACHE.length];

    static {
        for (int i = CACHE_MIN; i <= CACHE_MAX; i++) {
            CACHE[i - CACHE_MIN] = new FastIntTag(i);
        }
    }

    public static final FastIntTag ZERO = CACHE[-CACHE_MIN];

    private final int value;

    private FastIntTag(int value) {
        this.value = value;
    }

    public static FastIntTag valueOf(int value) {
        if (value >= CACHE_MIN && value <= CACHE_MAX) {
            return CACHE[value - CACHE_MIN];
        }
        return new FastIntTag(value);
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

    public int value() {
        return value;
    }

    @Override
    public byte id() {
        return TAG_INT;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        return this == other || (other instanceof FastIntTag i && i.value == this.value);
    }

    @Override
    public FastIntTag copy() {
        return this;
    }

    @Override
    public byte byteValue() {
        return (byte) (value & 0xFF);
    }

    @Override
    public short shortValue() {
        return (short) (value & 0xFFFF);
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
        return obj instanceof FastIntTag i && i.value == this.value;
    }

    @Override
    public int hashCode() {
        return Integer.hashCode(value);
    }

    @Override
    public String toString() {
        return Integer.toString(value);
    }
}
