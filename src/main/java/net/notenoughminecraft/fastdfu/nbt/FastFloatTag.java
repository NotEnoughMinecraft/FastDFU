package net.notenoughminecraft.fastdfu.nbt;

/**
 * Immutable {@code TAG_Float} (ID 5) preserving exact IEEE-754 raw bits
 * (distinguishes {@code -0.0f} from {@code +0.0f} and preserves NaN payloads).
 */
public final class FastFloatTag implements FastNumericTag {
    public static final FastFloatTag ZERO = new FastFloatTag(0);

    private final int rawBits;

    private FastFloatTag(int rawBits) {
        this.rawBits = rawBits;
    }

    public static FastFloatTag ofRawBits(int rawBits) {
        return rawBits == 0 ? ZERO : new FastFloatTag(rawBits);
    }

    public static FastFloatTag valueOf(float value) {
        int bits = Float.floatToRawIntBits(value);
        return bits == 0 ? ZERO : new FastFloatTag(bits);
    }

    public int rawBits() {
        return rawBits;
    }

    public float value() {
        return Float.intBitsToFloat(rawBits);
    }

    @Override
    public byte id() {
        return TAG_FLOAT;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        return this == other || (other instanceof FastFloatTag f && f.rawBits == this.rawBits);
    }

    @Override
    public FastFloatTag copy() {
        return this;
    }

    @Override
    public byte byteValue() {
        return (byte) ((int) Math.floor(value()) & 0xFF);
    }

    @Override
    public short shortValue() {
        return (short) ((int) Math.floor(value()) & 0xFFFF);
    }

    @Override
    public int intValue() {
        float v = value();
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    @Override
    public long longValue() {
        return (long) value();
    }

    @Override
    public float floatValue() {
        return value();
    }

    @Override
    public double doubleValue() {
        return value();
    }

    @Override
    public Number box() {
        return value();
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof FastFloatTag f && f.rawBits == this.rawBits;
    }

    @Override
    public int hashCode() {
        return rawBits;
    }

    @Override
    public String toString() {
        return value() + "f";
    }
}
