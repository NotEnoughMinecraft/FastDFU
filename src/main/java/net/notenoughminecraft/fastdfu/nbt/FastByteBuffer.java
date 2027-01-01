package net.notenoughminecraft.fastdfu.nbt;

import java.util.Arrays;

/**
 * Lightweight, unsynchronized growable big-endian byte buffer for NBT serialization.
 */
public final class FastByteBuffer {
    private byte[] buf;
    private int size;

    public FastByteBuffer() {
        this(256);
    }

    public FastByteBuffer(int initialCapacity) {
        this.buf = new byte[Math.max(16, initialCapacity)];
    }

    public void reset() {
        this.size = 0;
    }

    void resetAndTrim(int maxRetainedBytes, int targetCapacity) {
        this.size = 0;
        if (buf.length > maxRetainedBytes) {
            this.buf = new byte[targetCapacity];
        }
    }

    public int size() {
        return size;
    }

    public byte[] buffer() {
        return buf;
    }

    public byte[] toByteArray() {
        return Arrays.copyOf(buf, size);
    }

    public void ensureCapacity(int additional) {
        int needed = size + additional;
        if (needed < 0) {
            throw new OutOfMemoryError("NBT buffer overflow");
        }
        if (needed > buf.length) {
            int newCap = Math.max(needed, buf.length << 1);
            if (newCap < 0) {
                newCap = needed;
            }
            buf = Arrays.copyOf(buf, newCap);
        }
    }

    public void putByte(int v) {
        ensureCapacity(1);
        buf[size++] = (byte) v;
    }

    public void putShort(int v) {
        ensureCapacity(2);
        int p = size;
        buf[p] = (byte) (v >>> 8);
        buf[p + 1] = (byte) v;
        size = p + 2;
    }

    public void putInt(int v) {
        ensureCapacity(4);
        int p = size;
        buf[p] = (byte) (v >>> 24);
        buf[p + 1] = (byte) (v >>> 16);
        buf[p + 2] = (byte) (v >>> 8);
        buf[p + 3] = (byte) v;
        size = p + 4;
    }

    public void putLong(long v) {
        ensureCapacity(8);
        int p = size;
        buf[p] = (byte) (v >>> 56);
        buf[p + 1] = (byte) (v >>> 48);
        buf[p + 2] = (byte) (v >>> 40);
        buf[p + 3] = (byte) (v >>> 32);
        buf[p + 4] = (byte) (v >>> 24);
        buf[p + 5] = (byte) (v >>> 16);
        buf[p + 6] = (byte) (v >>> 8);
        buf[p + 7] = (byte) v;
        size = p + 8;
    }

    public void putInts(int[] src, int count) {
        if (count == 0) {
            return;
        }
        int byteLen = count << 2;
        ensureCapacity(byteLen);
        byte[] b = buf;
        int p = size;
        for (int i = 0; i < count; i++, p += 4) {
            int v = src[i];
            b[p] = (byte) (v >>> 24);
            b[p + 1] = (byte) (v >>> 16);
            b[p + 2] = (byte) (v >>> 8);
            b[p + 3] = (byte) v;
        }
        size = p;
    }

    public void putLongs(long[] src, int count) {
        if (count == 0) {
            return;
        }
        int byteLen = count << 3;
        ensureCapacity(byteLen);
        byte[] b = buf;
        int p = size;
        for (int i = 0; i < count; i++, p += 8) {
            long v = src[i];
            b[p] = (byte) (v >>> 56);
            b[p + 1] = (byte) (v >>> 48);
            b[p + 2] = (byte) (v >>> 40);
            b[p + 3] = (byte) (v >>> 32);
            b[p + 4] = (byte) (v >>> 24);
            b[p + 5] = (byte) (v >>> 16);
            b[p + 6] = (byte) (v >>> 8);
            b[p + 7] = (byte) v;
        }
        size = p;
    }

    public void putBytes(byte[] src, int off, int len) {
        if (len == 0) {
            return;
        }
        ensureCapacity(len);
        System.arraycopy(src, off, buf, size, len);
        size += len;
    }

    public void putBytes(byte[] src) {
        putBytes(src, 0, src.length);
    }

    void advance(int written) {
        size += written;
    }

    /**
     * Writes {@code s} encoded as Modified UTF-8 with a 16-bit BE length prefix,
     * matching {@code NbtIo.StringFallbackDataOutput}: if encoded byte length exceeds
     * 65535, writes {@code 0x00 0x00} (empty string) instead of throwing.
     */
    public void putMutf8WithFallback(String s) {
        FastNbtIo.writeMutf8WithFallback(s, this);
    }
}
