package net.notenoughminecraft.fastdfu.nbt;

import java.util.Arrays;

/**
 * {@code TAG_Byte_Array} (ID 7) supporting zero-copy slices into a backing buffer.
 * Mutations copy out automatically before modifying so shared input buffers stay untouched.
 */
public final class FastByteArrayTag implements FastTag {
    private byte[] buf;
    private int off;
    private int len;
    private boolean sliced;

    private FastByteArrayTag(byte[] buf, int off, int len, boolean sliced) {
        this.buf = buf;
        this.off = off;
        this.len = len;
        this.sliced = sliced;
    }

    /**
     * Wraps a zero-copy slice of {@code buf[off .. off + len)}.
     */
    public static FastByteArrayTag slice(byte[] buf, int off, int len) {
        if (off < 0 || len < 0 || off > buf.length - len) {
            throw new IndexOutOfBoundsException("off=" + off + " len=" + len + " cap=" + buf.length);
        }
        return new FastByteArrayTag(buf, off, len, true);
    }

    /**
     * Wraps an owned {@code byte[]} without copying.
     */
    public static FastByteArrayTag of(byte[] owned) {
        return new FastByteArrayTag(owned, 0, owned.length, false);
    }

    /**
     * Creates a tag holding a defensive copy of {@code src}.
     */
    public static FastByteArrayTag copyOf(byte[] src, int off, int len) {
        return new FastByteArrayTag(Arrays.copyOfRange(src, off, off + len), 0, len, false);
    }

    public int length() {
        return len;
    }

    public int size() {
        return len;
    }

    public boolean isEmpty() {
        return len == 0;
    }

    public boolean isSliced() {
        return sliced;
    }

    public byte get(int index) {
        if (index < 0 || index >= len) {
            throw new IndexOutOfBoundsException(index);
        }
        return buf[off + index];
    }

    public void set(int index, byte value) {
        if (index < 0 || index >= len) {
            throw new IndexOutOfBoundsException(index);
        }
        materializeIfSliced();
        buf[off + index] = value;
    }

    /**
     * Returns an owned {@code byte[]} of exact length {@link #length()}, materializing
     * and detaching from any backing slice on first call.
     */
    public byte[] getAsByteArray() {
        if (sliced || off != 0 || len != buf.length) {
            buf = Arrays.copyOfRange(buf, off, off + len);
            off = 0;
            sliced = false;
        }
        return buf;
    }

    /**
     * Always returns a fresh copy of the logical bytes.
     */
    public byte[] toByteArray() {
        return Arrays.copyOfRange(buf, off, off + len);
    }

    public byte[] backingArray() {
        return buf;
    }

    public int backingOffset() {
        return off;
    }

    private void materializeIfSliced() {
        if (sliced) {
            buf = Arrays.copyOfRange(buf, off, off + len);
            off = 0;
            sliced = false;
        }
    }

    void writePayload(FastByteBuffer out) {
        out.putInt(len);
        out.putBytes(buf, off, len);
    }

    @Override
    public byte id() {
        return TAG_BYTE_ARRAY;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof FastByteArrayTag b) || this.len != b.len) {
            return false;
        }
        return Arrays.equals(this.buf, this.off, this.off + this.len, b.buf, b.off, b.off + b.len);
    }

    @Override
    public FastByteArrayTag copy() {
        return copyOf(buf, off, len);
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof FastByteArrayTag b && exactEquals(b);
    }

    @Override
    public int hashCode() {
        int h = 1;
        for (int i = 0; i < len; i++) {
            h = 31 * h + buf[off + i];
        }
        return h;
    }

    @Override
    public String toString() {
        return "[B;" + len + "]";
    }
}
