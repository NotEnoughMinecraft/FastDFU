package net.notenoughminecraft.fastdfu.nbt;

import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable {@code TAG_String} (ID 8) with optional cached raw Modified UTF-8 bytes
 * so unmodified strings serialize via a single {@code System.arraycopy}.
 */
public final class FastStringTag implements FastTag {
    public static final FastStringTag EMPTY = new FastStringTag("", new byte[0], 0, 0);
    static final com.mojang.serialization.DataResult<FastTag> EMPTY_TAG_RESULT =
            com.mojang.serialization.DataResult.success(EMPTY);

    private final String value;
    private final byte[] rawMutf8;
    private final int rawOff;
    private final int rawLen;
    private com.mojang.serialization.DataResult<String> cachedDataResult;

    private FastStringTag(String value, byte[] rawMutf8, int rawOff, int rawLen) {
        this.value = value;
        this.rawMutf8 = rawMutf8;
        this.rawOff = rawOff;
        this.rawLen = rawLen;
    }

    public static FastStringTag valueOf(String value) {
        Objects.requireNonNull(value, "StringTag value");
        if (value.isEmpty()) {
            return EMPTY;
        }
        return new FastStringTag(value, null, 0, 0);
    }

    /**
     * Constructs a string tag from an already-validated Modified UTF-8 slice and its decoded string.
     */
    public static FastStringTag ofDecodedWithRaw(String decoded, byte[] rawBuf, int rawOff, int rawLen) {
        if (rawLen == 0) {
            return EMPTY;
        }
        return new FastStringTag(decoded, rawBuf, rawOff, rawLen);
    }

    public String value() {
        return value;
    }

    com.mojang.serialization.DataResult<String> asDataResult() {
        com.mojang.serialization.DataResult<String> r = cachedDataResult;
        if (r == null) {
            r = com.mojang.serialization.DataResult.success(value);
            cachedDataResult = r;
        }
        return r;
    }

    public boolean hasCachedRawMutf8() {
        return rawMutf8 != null;
    }

    boolean matchesOwnedRaw(byte[] data, int off, int len) {
        byte[] raw = rawMutf8;
        if (raw == null || rawLen != len) {
            return false;
        }
        return Arrays.equals(raw, rawOff, rawOff + len, data, off, off + len);
    }

    void writePayload(FastByteBuffer out) {
        byte[] raw = rawMutf8;
        if (raw != null) {
            int len = rawLen;
            out.ensureCapacity(2 + len);
            byte[] dst = out.buffer();
            int p = out.size();
            dst[p] = (byte) (len >>> 8);
            dst[p + 1] = (byte) len;
            if (len > 0) {
                System.arraycopy(raw, rawOff, dst, p + 2, len);
            }
            out.advance(2 + len);
            return;
        }
        FastNbtIo.writeMutf8WithFallback(value, out);
    }

    @Override
    public byte id() {
        return TAG_STRING;
    }

    /**
     * Compares raw Modified UTF-8 wire bytes when both tags carry cached bytes (preserving
     * non-canonical encoding differences such as {@code 0x00} vs {@code 0xC0 0x80}), and falls
     * back to decoded {@link String} equality when either side has no cached bytes.
     * Use {@link #equals(Object)} for a strict equivalence relation matching vanilla {@code StringTag}.
     */
    @Override
    public boolean exactEquals(FastTag other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof FastStringTag s)) {
            return false;
        }
        if (this.rawMutf8 != null && s.rawMutf8 != null) {
            return Arrays.equals(
                    this.rawMutf8, this.rawOff, this.rawOff + this.rawLen,
                    s.rawMutf8, s.rawOff, s.rawOff + s.rawLen
            );
        }
        return this.value.equals(s.value);
    }

    /**
     * Checks whether {@code this} and {@code other} are guaranteed to produce identical Modified
     * UTF-8 wire bytes (comparing raw bytes when both sides cache them, and requiring pure
     * non-NUL ASCII when only one side caches raw bytes).
     */
    boolean isSameCanonical(FastStringTag other) {
        if (this == other) {
            return true;
        }
        byte[] a = this.rawMutf8;
        byte[] b = other.rawMutf8;
        if (a != null && b != null) {
            return this.rawLen == other.rawLen
                    && Arrays.equals(a, this.rawOff, this.rawOff + this.rawLen,
                            b, other.rawOff, other.rawOff + other.rawLen);
        }
        if (!this.value.equals(other.value)) {
            return false;
        }
        if (a != null) {
            return this.rawLen == this.value.length() && this.value.indexOf('\0') < 0;
        }
        if (b != null) {
            return other.rawLen == other.value.length() && other.value.indexOf('\0') < 0;
        }
        return true;
    }

    @Override
    public FastStringTag copy() {
        return this;
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof FastStringTag s && this.value.equals(s.value);
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }

    @Override
    public String toString() {
        return value;
    }
}
