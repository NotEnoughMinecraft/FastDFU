package net.notenoughminecraft.fastdfu.nbt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * {@code TAG_Long_Array} (ID 12) supporting lazy big-endian byte-slice decoding or direct {@code long[]}.
 */
public final class FastLongArrayTag implements FastTag {
    private static final VarHandle LONG_BE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    private long[] values;
    private byte[] sliceBuf;
    private int sliceOff;
    private final int length;

    private FastLongArrayTag(long[] values, byte[] sliceBuf, int sliceOff, int length) {
        this.values = values;
        this.sliceBuf = sliceBuf;
        this.sliceOff = sliceOff;
        this.length = length;
    }

    /**
     * Wraps a lazy big-endian byte slice representing {@code count} 64-bit longs.
     */
    public static FastLongArrayTag slice(byte[] buf, int off, int count) {
        long byteLen = (long) count * 8L;
        if (count < 0 || off < 0 || byteLen > buf.length - off) {
            throw new IndexOutOfBoundsException("off=" + off + " count=" + count + " cap=" + buf.length);
        }
        return new FastLongArrayTag(null, buf, off, count);
    }

    /**
     * Wraps an owned {@code long[]} without copying.
     */
    public static FastLongArrayTag of(long[] owned) {
        return new FastLongArrayTag(owned, null, 0, owned.length);
    }

    public static FastLongArrayTag copyOf(long[] src) {
        return new FastLongArrayTag(src.clone(), null, 0, src.length);
    }

    public int length() {
        return length;
    }

    public int size() {
        return length;
    }

    public boolean isEmpty() {
        return length == 0;
    }

    public boolean isSliced() {
        return values == null;
    }

    public long get(int index) {
        if (index < 0 || index >= length) {
            throw new IndexOutOfBoundsException(index);
        }
        long[] v = values;
        if (v != null) {
            return v[index];
        }
        return (long) LONG_BE.get(sliceBuf, sliceOff + (index << 3));
    }

    public void set(int index, long value) {
        if (index < 0 || index >= length) {
            throw new IndexOutOfBoundsException(index);
        }
        getAsLongArray()[index] = value;
    }

    /**
     * Returns the materialized {@code long[]}, decoding from the big-endian slice lazily if needed.
     */
    public long[] getAsLongArray() {
        long[] v = values;
        if (v == null) {
            v = new long[length];
            byte[] b = sliceBuf;
            int p = sliceOff;
            for (int i = 0; i < length; i++, p += 8) {
                v[i] = (long) LONG_BE.get(b, p);
            }
            this.values = v;
            this.sliceBuf = null;
            this.sliceOff = 0;
        }
        return v;
    }

    /**
     * Always returns a fresh {@code long[]} copy.
     */
    public long[] toLongArray() {
        long[] v = values;
        if (v != null) {
            return v.clone();
        }
        long[] copy = new long[length];
        byte[] b = sliceBuf;
        int p = sliceOff;
        for (int i = 0; i < length; i++, p += 8) {
            copy[i] = (long) LONG_BE.get(b, p);
        }
        return copy;
    }

    void writePayload(FastByteBuffer out) {
        out.putInt(length);
        long[] v = values;
        if (v == null) {
            out.putBytes(sliceBuf, sliceOff, length << 3);
            return;
        }
        out.putLongs(v, length);
    }

    @Override
    public byte id() {
        return TAG_LONG_ARRAY;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof FastLongArrayTag o) || this.length != o.length) {
            return false;
        }
        if (this.values == null && o.values == null) {
            int byteLen = length << 3;
            return Arrays.equals(this.sliceBuf, this.sliceOff, this.sliceOff + byteLen,
                    o.sliceBuf, o.sliceOff, o.sliceOff + byteLen);
        }
        if (this.values != null && o.values != null) {
            return Arrays.equals(this.values, o.values);
        }
        for (int i = 0; i < length; i++) {
            if (this.get(i) != o.get(i)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public FastLongArrayTag copy() {
        return of(toLongArray());
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof FastLongArrayTag o && exactEquals(o);
    }

    @Override
    public int hashCode() {
        int h = 1;
        for (int i = 0; i < length; i++) {
            h = 31 * h + Long.hashCode(get(i));
        }
        return h;
    }

    @Override
    public String toString() {
        return "[L;" + length + "]";
    }
}
