package net.notenoughminecraft.fastdfu.io;

import java.util.Arrays;
import java.util.Objects;

/**
 * View over a contiguous range of bytes within a backing {@code byte[]}.
 *
 * <p>Methods returning a {@code ByteSlice} document whether the backing array is freshly owned,
 * aliases caller input (for zero-copy uncompressed paths), or reuses thread-local scratch storage.
 */
public record ByteSlice(byte[] data, int offset, int length) {
    private static final byte[] EMPTY = new byte[0];

    public ByteSlice {
        Objects.requireNonNull(data, "data");
        Objects.checkFromIndexSize(offset, length, data.length);
    }

    /**
     * Returns an owned, exact-sized copy of the bytes represented by this slice.
     */
    public byte[] toByteArray() {
        if (length == 0) {
            return EMPTY;
        }
        return Arrays.copyOfRange(data, offset, offset + length);
    }
}
