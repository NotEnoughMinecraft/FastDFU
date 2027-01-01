package net.notenoughminecraft.fastdfu.nbt;

/**
 * Immutable {@code TAG_Double} (ID 6) preserving exact IEEE-754 raw bits
 * (distinguishes {@code -0.0d} from {@code +0.0d} and preserves NaN payloads).
 */
public final class FastDoubleTag implements FastNumericTag {
    public static final FastDoubleTag ZERO = new FastDoubleTag(0L);

    private final long rawBits;

    private FastDoubleTag(long rawBits) {
        this.rawBits = rawBits;
    }

    public static FastDoubleTag ofRawBits(long rawBits) {
        return rawBits == 0L ? ZERO : new FastDoubleTag(rawBits);
    }

    public static FastDoubleTag valueOf(double value) {
        long bits = Double.doubleToRawLongBits(value);
        return bits == 0L ? ZERO : new FastDoubleTag(bits);
    }

    public long rawBits() {
        return rawBits;
    }

    public double value() {
        return Double.longBitsToDouble(rawBits);
    }

    @Override
    public byte id() {
        return TAG_DOUBLE;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        return this == other || (other instanceof FastDoubleTag d && d.rawBits == this.rawBits);
    }

    @Override
    public FastDoubleTag copy() {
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
        double v = value();
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    @Override
    public long longValue() {
        double v = value();
        long l = (long) v;
        return v < l ? l - 1L : l;
    }

    @Override
    public float floatValue() {
        return (float) value();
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
        return obj instanceof FastDoubleTag d && d.rawBits == this.rawBits;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(rawBits);
    }

    @Override
    public String toString() {
        return value() + "d";
    }
}
