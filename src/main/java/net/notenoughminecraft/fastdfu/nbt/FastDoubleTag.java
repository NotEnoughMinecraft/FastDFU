package net.notenoughminecraft.fastdfu.nbt;

import com.mojang.serialization.DataResult;

/**
 * Immutable {@code TAG_Double} (ID 6) preserving exact IEEE-754 raw bits
 * (distinguishes {@code -0.0d} from {@code +0.0d} and preserves NaN payloads).
 */
public final class FastDoubleTag implements FastNumericTag {
    public static final FastDoubleTag ZERO = new FastDoubleTag(0L);
    static final DataResult<FastTag> ZERO_RESULT = DataResult.success(ZERO);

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

    static byte floorToByte(double v) {
        long floored = (long) Math.floor(v);
        if (floored > Byte.MAX_VALUE) {
            return Byte.MAX_VALUE;
        }
        if (floored < Byte.MIN_VALUE) {
            return Byte.MIN_VALUE;
        }
        return (byte) floored;
    }

    static short floorToShort(double v) {
        long floored = (long) Math.floor(v);
        if (floored > Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        if (floored < Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        return (short) floored;
    }

    @Override
    public byte byteValue() {
        return floorToByte(value());
    }

    @Override
    public short shortValue() {
        return floorToShort(value());
    }

    @Override
    public int intValue() {
        return (int) Math.floor(value());
    }

    @Override
    public long longValue() {
        return (long) Math.floor(value());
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
