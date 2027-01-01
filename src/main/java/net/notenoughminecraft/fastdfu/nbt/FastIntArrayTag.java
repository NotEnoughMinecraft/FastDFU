package net.notenoughminecraft.fastdfu.nbt;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * {@code TAG_Int_Array} (ID 11) supporting lazy big-endian byte-slice decoding or direct {@code int[]}.
 */
public final class FastIntArrayTag implements FastTag {
    private static final VarHandle INT_BE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);

    private int[] values;
    private byte[] sliceBuf;
    private int sliceOff;
    private final int length;

    private FastIntArrayTag(int[] values, byte[] sliceBuf, int sliceOff, int length) {
        this.values = values;
        this.sliceBuf = sliceBuf;
        this.sliceOff = sliceOff;
        this.length = length;
    }

    /**
     * Wraps a lazy big-endian byte slice representing {@code count} 32-bit ints.
     */
    public static FastIntArrayTag slice(byte[] buf, int off, int count) {
        long byteLen = (long) count * 4L;
        if (count < 0 || off < 0 || byteLen > buf.length - off) {
            throw new IndexOutOfBoundsException("off=" + off + " count=" + count + " cap=" + buf.length);
        }
        return new FastIntArrayTag(null, buf, off, count);
    }

    /**
     * Wraps an owned {@code int[]} without copying.
     */
    public static FastIntArrayTag of(int[] owned) {
        return new FastIntArrayTag(owned, null, 0, owned.length);
    }

    public static FastIntArrayTag copyOf(int[] src) {
        return new FastIntArrayTag(src.clone(), null, 0, src.length);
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

    public int get(int index) {
        if (index < 0 || index >= length) {
            throw new IndexOutOfBoundsException(index);
        }
        int[] v = values;
        if (v != null) {
            return v[index];
        }
        return (int) INT_BE.get(sliceBuf, sliceOff + (index << 2));
    }

    public void set(int index, int value) {
        if (index < 0 || index >= length) {
            throw new IndexOutOfBoundsException(index);
        }
        getAsIntArray()[index] = value;
    }

    /**
     * Returns the materialized {@code int[]}, decoding from the big-endian slice lazily if needed.
     */
    public int[] getAsIntArray() {
        int[] v = values;
        if (v == null) {
            v = new int[length];
            byte[] b = sliceBuf;
            int p = sliceOff;
            for (int i = 0; i < length; i++, p += 4) {
                v[i] = (int) INT_BE.get(b, p);
            }
            this.values = v;
            this.sliceBuf = null;
            this.sliceOff = 0;
        }
        return v;
    }

    /**
     * Always returns a fresh {@code int[]} copy.
     */
    public int[] toIntArray() {
        int[] v = values;
        if (v != null) {
            return v.clone();
        }
        int[] copy = new int[length];
        byte[] b = sliceBuf;
        int p = sliceOff;
        for (int i = 0; i < length; i++, p += 4) {
            copy[i] = (int) INT_BE.get(b, p);
        }
        return copy;
    }

    void writePayload(FastByteBuffer out) {
        out.putInt(length);
        int[] v = values;
        if (v == null) {
            out.putBytes(sliceBuf, sliceOff, length << 2);
            return;
        }
        out.putInts(v, length);
    }

    @Override
    public byte id() {
        return TAG_INT_ARRAY;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof FastIntArrayTag o) || this.length != o.length) {
            return false;
        }
        if (this.values == null && o.values == null) {
            int byteLen = length << 2;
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
    public FastIntArrayTag copy() {
        return of(toIntArray());
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof FastIntArrayTag o && exactEquals(o);
    }

    @Override
    public int hashCode() {
        int h = 1;
        for (int i = 0; i < length; i++) {
            h = 31 * h + get(i);
        }
        return h;
    }

    @Override
    public String toString() {
        return "[I;" + length + "]";
    }
}
