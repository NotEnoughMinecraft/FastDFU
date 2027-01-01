package net.notenoughminecraft.fastdfu.nbt;

import java.nio.charset.StandardCharsets;

/**
 * Zero-allocation raw NBT scanner and in-place {@code DataVersion} patcher.
 * Walks only top-level entries of the root compound, skipping non-matching values
 * by exact binary NBT size without allocating any tags or decoding strings.
 */
public final class RawDataVersionPatcher {
    /**
     * Sentinel returned when the target key is absent. Collides with the literal value
     * {@code Integer.MIN_VALUE}; callers that cannot treat it as a safe fallback should parse fully.
     */
    public static final int ABSENT = Integer.MIN_VALUE;
    /**
     * Sentinel returned when input is malformed or the target key has a non-{@code TAG_Int} type.
     * Collides with the literal value {@code Integer.MIN_VALUE + 1}.
     */
    public static final int INVALID = Integer.MIN_VALUE + 1;

    private static final byte[] DATA_VERSION_KEY = "DataVersion".getBytes(StandardCharsets.UTF_8);
    private static final int MAX_SKIP_DEPTH = FastNbtIo.DEFAULT_MAX_DEPTH;

    private RawDataVersionPatcher() {}

    /**
     * Scans only top-level entries of the root compound in {@code nbt[off .. off + len)}.
     * Duplicate keys follow vanilla last-wins semantics.
     *
     * @return the {@code TAG_Int} value of top-level {@code "DataVersion"},
     *         {@link #ABSENT} if absent, or {@link #INVALID} if malformed or wrong type.
     *         Literal values equal to {@link #ABSENT} or {@link #INVALID} are indistinguishable from sentinels.
     */
    public static int peekDataVersion(byte[] nbt, int off, int len) {
        return peekTopLevelInt(nbt, off, len, DATA_VERSION_KEY);
    }

    /**
     * Scans only top-level entries of the root compound for {@code utf8KeyBytes} as a {@code TAG_Int}.
     * Duplicate keys follow vanilla last-wins semantics.
     *
     * @return the {@code TAG_Int} value, {@link #ABSENT} if absent, or {@link #INVALID} if malformed or wrong type.
     *         Literal values equal to {@link #ABSENT} or {@link #INVALID} are indistinguishable from sentinels.
     */
    public static int peekTopLevelInt(byte[] nbt, int off, int len, byte[] utf8KeyBytes) {
        int valOff = findTopLevelIntOffset(nbt, off, len, utf8KeyBytes);
        if (valOff == -1) {
            return ABSENT;
        }
        if (valOff == -2) {
            return INVALID;
        }
        return readIntBE(nbt, valOff);
    }

    /**
     * Finds top-level {@code "DataVersion"} ({@code TAG_Int}) in {@code nbt[off .. off + len)}
     * and overwrites its 4 big-endian bytes in place with {@code newVersion}.
     * Only mutates {@code nbt} after confirming the entire root compound terminates validly.
     *
     * @return {@code true} if patched, {@code false} if absent, wrong type, or malformed.
     */
    public static boolean patchDataVersionInPlace(byte[] nbt, int off, int len, int newVersion) {
        int valOff = findTopLevelIntOffset(nbt, off, len, DATA_VERSION_KEY);
        if (valOff < 0) {
            return false;
        }
        nbt[valOff] = (byte) (newVersion >>> 24);
        nbt[valOff + 1] = (byte) (newVersion >>> 16);
        nbt[valOff + 2] = (byte) (newVersion >>> 8);
        nbt[valOff + 3] = (byte) newVersion;
        return true;
    }

    /**
     * Returns byte offset of the 4-byte {@code TAG_Int} payload for the final top-level entry
     * matching {@code keyBytes}, {@code -1} if absent, or {@code -2} if malformed or wrong type.
     */
    private static int findTopLevelIntOffset(byte[] nbt, int off, int len, byte[] keyBytes) {
        if (nbt == null || off < 0 || len < 4 || off > nbt.length - len) {
            return -2;
        }
        int end = off + len;
        int pos = off;
        if (nbt[pos++] != FastTag.TAG_COMPOUND) {
            return -2;
        }
        if (end - pos < 2) {
            return -2;
        }
        int rootNameLen = readUnsignedShortBE(nbt, pos);
        pos += 2;
        if (rootNameLen > end - pos) {
            return -2;
        }
        pos += rootNameLen;

        int foundOffset = -1;
        boolean wrongType = false;
        int keyLen = keyBytes.length;

        while (true) {
            if (pos >= end) {
                return -2;
            }
            byte tagType = nbt[pos++];
            if (tagType == FastTag.TAG_END) {
                if (wrongType) {
                    return -2;
                }
                return foundOffset;
            }
            if (end - pos < 2) {
                return -2;
            }
            int entryKeyLen = readUnsignedShortBE(nbt, pos);
            pos += 2;
            if (entryKeyLen > end - pos) {
                return -2;
            }
            boolean match = (entryKeyLen == keyLen) && equalsBytes(nbt, pos, keyBytes, keyLen);
            pos += entryKeyLen;

            if (match) {
                if (tagType == FastTag.TAG_INT) {
                    if (end - pos < 4) {
                        return -2;
                    }
                    foundOffset = pos;
                    wrongType = false;
                    pos += 4;
                    continue;
                } else {
                    wrongType = true;
                    foundOffset = -1;
                }
            }
            pos = skipValue(nbt, pos, end, tagType, 1);
            if (pos < 0) {
                return -2;
            }
        }
    }

    private static int skipValue(byte[] nbt, int pos, int end, byte type, int depth) {
        return switch (type) {
            case FastTag.TAG_BYTE -> (end - pos >= 1) ? pos + 1 : -1;
            case FastTag.TAG_SHORT -> (end - pos >= 2) ? pos + 2 : -1;
            case FastTag.TAG_INT, FastTag.TAG_FLOAT -> (end - pos >= 4) ? pos + 4 : -1;
            case FastTag.TAG_LONG, FastTag.TAG_DOUBLE -> (end - pos >= 8) ? pos + 8 : -1;
            case FastTag.TAG_BYTE_ARRAY -> skipArray(nbt, pos, end, 1L);
            case FastTag.TAG_INT_ARRAY -> skipArray(nbt, pos, end, 4L);
            case FastTag.TAG_LONG_ARRAY -> skipArray(nbt, pos, end, 8L);
            case FastTag.TAG_STRING -> {
                if (end - pos < 2) {
                    yield -1;
                }
                int strLen = readUnsignedShortBE(nbt, pos);
                pos += 2;
                yield (strLen <= end - pos) ? pos + strLen : -1;
            }
            case FastTag.TAG_LIST -> skipList(nbt, pos, end, depth);
            case FastTag.TAG_COMPOUND -> skipCompound(nbt, pos, end, depth);
            default -> -1;
        };
    }

    private static int skipArray(byte[] nbt, int pos, int end, long elemBytes) {
        if (end - pos < 4) {
            return -1;
        }
        int count = readIntBE(nbt, pos);
        pos += 4;
        if (count < 0) {
            return -1;
        }
        long byteLen = count * elemBytes;
        if (byteLen > (long) (end - pos)) {
            return -1;
        }
        return pos + (int) byteLen;
    }

    private static int skipList(byte[] nbt, int pos, int end, int depth) {
        if (depth >= MAX_SKIP_DEPTH || end - pos < 5) {
            return -1;
        }
        byte elemType = nbt[pos++];
        int count = readIntBE(nbt, pos);
        pos += 4;
        if (count < 0 || elemType < 0 || elemType > FastTag.TAG_LONG_ARRAY) {
            return -1;
        }
        if (elemType == FastTag.TAG_END) {
            return count == 0 ? pos : -1;
        }
        if (count == 0) {
            return pos;
        }
        // Fast O(1) skip for fixed-size primitive lists.
        long fixedWidth = switch (elemType) {
            case FastTag.TAG_BYTE -> 1L;
            case FastTag.TAG_SHORT -> 2L;
            case FastTag.TAG_INT, FastTag.TAG_FLOAT -> 4L;
            case FastTag.TAG_LONG, FastTag.TAG_DOUBLE -> 8L;
            default -> -1L;
        };
        if (fixedWidth > 0) {
            long byteLen = count * fixedWidth;
            return byteLen <= (long) (end - pos) ? pos + (int) byteLen : -1;
        }
        int nextDepth = depth + 1;
        for (int i = 0; i < count; i++) {
            pos = skipValue(nbt, pos, end, elemType, nextDepth);
            if (pos < 0) {
                return -1;
            }
        }
        return pos;
    }

    private static int skipCompound(byte[] nbt, int pos, int end, int depth) {
        if (depth >= MAX_SKIP_DEPTH) {
            return -1;
        }
        int nextDepth = depth + 1;
        while (true) {
            if (pos >= end) {
                return -1;
            }
            byte tagType = nbt[pos++];
            if (tagType == FastTag.TAG_END) {
                return pos;
            }
            if (end - pos < 2) {
                return -1;
            }
            int keyLen = readUnsignedShortBE(nbt, pos);
            pos += 2;
            if (keyLen > end - pos) {
                return -1;
            }
            pos += keyLen;
            pos = skipValue(nbt, pos, end, tagType, nextDepth);
            if (pos < 0) {
                return -1;
            }
        }
    }

    private static boolean equalsBytes(byte[] nbt, int off, byte[] key, int len) {
        for (int i = 0; i < len; i++) {
            if (nbt[off + i] != key[i]) {
                return false;
            }
        }
        return true;
    }

    private static int readUnsignedShortBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }
}
