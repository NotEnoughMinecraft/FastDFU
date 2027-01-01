package net.notenoughminecraft.fastdfu.nbt;

/**
 * Immutable {@code TAG_Byte} (ID 1) with full 256-entry flyweight cache.
 */
public final class FastByteTag implements FastNumericTag {
    private static final FastByteTag[] CACHE = new FastByteTag[256];
    public static final FastByteTag ZERO;
    public static final FastByteTag ONE;

    static {
        for (int i = 0; i < 256; i++) {
            CACHE[i] = new FastByteTag((byte) (i - 128));
        }
        ZERO = CACHE[128];
        ONE = CACHE[129];
    }

    private final byte value;

    private FastByteTag(byte value) {
        this.value = value;
    }

    public static FastByteTag valueOf(byte value) {
        return CACHE[value + 128];
    }

    public static FastByteTag valueOf(boolean value) {
        return value ? ONE : ZERO;
    }

    public byte value() {
        return value;
    }

    @Override
    public byte id() {
        return TAG_BYTE;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        return this == other || (other instanceof FastByteTag b && b.value == this.value);
    }

    @Override
    public FastByteTag copy() {
        return this;
    }

    @Override
    public byte byteValue() {
        return value;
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
        return obj instanceof FastByteTag b && b.value == this.value;
    }

    @Override
    public int hashCode() {
        return Byte.hashCode(value);
    }

    @Override
    public String toString() {
        return value + "b";
    }
}
