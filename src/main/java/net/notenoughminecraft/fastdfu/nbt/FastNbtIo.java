package net.notenoughminecraft.fastdfu.nbt;

import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;

import java.io.EOFException;
import java.io.IOException;
import java.io.UTFDataFormatException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * High-speed binary NBT reader and writer with zero-copy array slices,
 * staged exact-size compound construction, hoisted list decoding, direct-mapped
 * string value interning (owned raw copies, zero input buffer retention),
 * fused {@code writeNamedEntry}, plain {@code switch (tag.id())} dispatch,
 * exact Modified UTF-8 (CESU-8 + 2-byte NUL) parity with {@code DataInput}/{@code DataOutput},
 * exact {@code NbtIo.StringFallbackDataOutput} behavior (&gt;65535 bytes -&gt; {@code ""}),
 * and Minecraft 26.4.1 heterogeneous-list wrapping/unwrapping.
 *
 * <p><b>Aliasing note:</b> {@link #read} creates zero-copy slices for {@code ByteArray},
 * {@code IntArray}, {@code LongArray}, and raw MUTF-8 bytes in uncached {@link FastStringTag}s
 * referencing the supplied {@code byte[]}. Do not mutate the input buffer while the returned tag
 * tree is live (mutating a {@link FastTag} itself copies out automatically).
 */
public final class FastNbtIo {
    public static final int DEFAULT_MAX_DEPTH = 512;
    public static final long DEFAULT_QUOTA = 2_097_152L;
    public static final long UNCOMPRESSED_QUOTA = 104_857_600L;

    private static final int SCRATCH_INITIAL_BYTES = 65_536;
    private static final int SCRATCH_MAX_RETAINED_BYTES = 1 << 20; // 1 MiB
    private static final ThreadLocal<FastByteBuffer> SCRATCH_WRITE =
            ThreadLocal.withInitial(() -> new FastByteBuffer(SCRATCH_INITIAL_BYTES));

    private static final ThreadLocal<Reader> SCRATCH_READ = ThreadLocal.withInitial(Reader::new);

    private static final int STR_CACHE_SIZE = 512; // 4 KiB direct-mapped L1-resident cache per worker.
    private static final int STR_CACHE_MASK = STR_CACHE_SIZE - 1;
    private static final int STR_CACHE_MAX_LEN = 64;

    private FastNbtIo() {}

    public static FastCompoundTag read(byte[] data, int offset, int length) throws IOException {
        return read(data, offset, length, Long.MAX_VALUE, DEFAULT_MAX_DEPTH);
    }

    public static FastCompoundTag read(byte[] data, int offset, int length, long maxBytes, int maxDepth)
            throws IOException {
        if (offset < 0 || length < 0 || offset > data.length - length) {
            throw new IndexOutOfBoundsException("offset=" + offset + " length=" + length + " cap=" + data.length);
        }
        Reader r = SCRATCH_READ.get();
        r.init(data, offset, offset + length, maxBytes, maxDepth);
        try {
            byte rootType = r.readByte();
            if (rootType == FastTag.TAG_END) {
                throw new IOException("Root tag must be a named compound tag");
            }
            r.skipString(); // Root tag name (empty on write, skipped on read even if non-empty).
            if (rootType != FastTag.TAG_COMPOUND) {
                throw new IOException("Root tag must be a named compound tag (found id=" + rootType + ")");
            }
            return r.readCompound();
        } finally {
            r.release();
        }
    }

    public static byte[] write(FastCompoundTag root) {
        FastByteBuffer out = SCRATCH_WRITE.get();
        out.reset();
        try {
            writeInto(root, out);
            return out.toByteArray();
        } finally {
            out.resetAndTrim(SCRATCH_MAX_RETAINED_BYTES, SCRATCH_INITIAL_BYTES);
        }
    }

    public static void writeInto(FastCompoundTag root, FastByteBuffer out) {
        out.ensureCapacity(3);
        byte[] dst = out.buffer();
        int p = out.size();
        dst[p] = FastTag.TAG_COMPOUND;
        dst[p + 1] = 0;
        dst[p + 2] = 0;
        out.advance(3);
        writeCompoundPayload(root, out);
    }

    private static void writeCompoundPayload(FastCompoundTag tag, FastByteBuffer out) {
        Object2ObjectOpenHashMap<String, FastTag> map = tag.rawMap();
        if (map != null) {
            ObjectIterator<Object2ObjectMap.Entry<String, FastTag>> it =
                    map.object2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                Object2ObjectMap.Entry<String, FastTag> e = it.next();
                writeNamedEntry(e.getKey(), e.getValue(), out);
            }
        } else {
            String[] keys = tag.rawKeys();
            FastTag[] values = tag.rawValues();
            int n = tag.rawSize();
            for (int i = 0; i < n; i++) {
                writeNamedEntry(keys[i], values[i], out);
            }
        }
        out.putByte(FastTag.TAG_END);
    }

    private static void writeNamedEntry(String key, FastTag value, FastByteBuffer out) {
        byte id = value.id();
        byte[] header = FastKeyCache.getEncodedHeader(key);
        if (header != null) {
            int hlen = header.length;
            // Reserve type byte + key header + up to 8 bytes (covers all fixed scalars in one check).
            out.ensureCapacity(1 + hlen + 8);
            byte[] dst = out.buffer();
            int p = out.size();
            dst[p++] = id;
            if (hlen <= 16) {
                for (int i = 0; i < hlen; i++) {
                    dst[p + i] = header[i];
                }
            } else {
                System.arraycopy(header, 0, dst, p, hlen);
            }
            p += hlen;
            switch (id) {
                case FastTag.TAG_BYTE -> {
                    dst[p++] = ((FastByteTag) value).value();
                    out.advance(p - out.size());
                    return;
                }
                case FastTag.TAG_SHORT -> {
                    short v = ((FastShortTag) value).value();
                    dst[p] = (byte) (v >>> 8);
                    dst[p + 1] = (byte) v;
                    out.advance((p + 2) - out.size());
                    return;
                }
                case FastTag.TAG_INT -> {
                    int v = ((FastIntTag) value).value();
                    dst[p] = (byte) (v >>> 24);
                    dst[p + 1] = (byte) (v >>> 16);
                    dst[p + 2] = (byte) (v >>> 8);
                    dst[p + 3] = (byte) v;
                    out.advance((p + 4) - out.size());
                    return;
                }
                case FastTag.TAG_LONG -> {
                    long v = ((FastLongTag) value).value();
                    dst[p] = (byte) (v >>> 56);
                    dst[p + 1] = (byte) (v >>> 48);
                    dst[p + 2] = (byte) (v >>> 40);
                    dst[p + 3] = (byte) (v >>> 32);
                    dst[p + 4] = (byte) (v >>> 24);
                    dst[p + 5] = (byte) (v >>> 16);
                    dst[p + 6] = (byte) (v >>> 8);
                    dst[p + 7] = (byte) v;
                    out.advance((p + 8) - out.size());
                    return;
                }
                case FastTag.TAG_FLOAT -> {
                    int v = ((FastFloatTag) value).rawBits();
                    dst[p] = (byte) (v >>> 24);
                    dst[p + 1] = (byte) (v >>> 16);
                    dst[p + 2] = (byte) (v >>> 8);
                    dst[p + 3] = (byte) v;
                    out.advance((p + 4) - out.size());
                    return;
                }
                case FastTag.TAG_DOUBLE -> {
                    long v = ((FastDoubleTag) value).rawBits();
                    dst[p] = (byte) (v >>> 56);
                    dst[p + 1] = (byte) (v >>> 48);
                    dst[p + 2] = (byte) (v >>> 40);
                    dst[p + 3] = (byte) (v >>> 32);
                    dst[p + 4] = (byte) (v >>> 24);
                    dst[p + 5] = (byte) (v >>> 16);
                    dst[p + 6] = (byte) (v >>> 8);
                    dst[p + 7] = (byte) v;
                    out.advance((p + 8) - out.size());
                    return;
                }
                default -> {
                    out.advance(p - out.size());
                    writeTagPayload(value, id, out);
                    return;
                }
            }
        }
        out.putByte(id);
        writeMutf8WithFallback(key, out);
        writeTagPayload(value, id, out);
    }

    private static void writeTagPayload(FastTag tag, byte id, FastByteBuffer out) {
        switch (id) {
            case FastTag.TAG_BYTE -> out.putByte(((FastByteTag) tag).value());
            case FastTag.TAG_SHORT -> out.putShort(((FastShortTag) tag).value());
            case FastTag.TAG_INT -> out.putInt(((FastIntTag) tag).value());
            case FastTag.TAG_LONG -> out.putLong(((FastLongTag) tag).value());
            case FastTag.TAG_FLOAT -> out.putInt(((FastFloatTag) tag).rawBits());
            case FastTag.TAG_DOUBLE -> out.putLong(((FastDoubleTag) tag).rawBits());
            case FastTag.TAG_BYTE_ARRAY -> ((FastByteArrayTag) tag).writePayload(out);
            case FastTag.TAG_STRING -> ((FastStringTag) tag).writePayload(out);
            case FastTag.TAG_LIST -> writeListPayload((FastListTag) tag, out);
            case FastTag.TAG_COMPOUND -> writeCompoundPayload((FastCompoundTag) tag, out);
            case FastTag.TAG_INT_ARRAY -> ((FastIntArrayTag) tag).writePayload(out);
            case FastTag.TAG_LONG_ARRAY -> ((FastLongArrayTag) tag).writePayload(out);
            default -> {}
        }
    }

    private static void writeListPayload(FastListTag list, FastByteBuffer out) {
        int size = list.size();
        byte rawType = list.elementType(); // Preserves emptyElementType when size == 0.
        out.ensureCapacity(5);
        byte[] dst = out.buffer();
        int p = out.size();
        dst[p] = rawType;
        dst[p + 1] = (byte) (size >>> 24);
        dst[p + 2] = (byte) (size >>> 16);
        dst[p + 3] = (byte) (size >>> 8);
        dst[p + 4] = (byte) size;
        out.advance(5);
        if (size == 0) {
            return;
        }
        FastTag[] elems = list.rawElements();
        switch (rawType) {
            case FastTag.TAG_COMPOUND -> {
                for (int i = 0; i < size; i++) {
                    FastTag elem = elems[i];
                    if (elem instanceof FastCompoundTag c && !FastListTag.isWrapper(c)) {
                        writeCompoundPayload(c, out);
                    } else {
                        // Wrap inline as {"": elem} without allocating a wrapper FastCompoundTag.
                        byte eid = elem.id();
                        out.putByte(eid);
                        out.putShort(0);
                        writeTagPayload(elem, eid, out);
                        out.putByte(FastTag.TAG_END);
                    }
                }
            }
            case FastTag.TAG_DOUBLE -> {
                out.ensureCapacity(size << 3);
                byte[] b = out.buffer();
                int wp = out.size();
                for (int i = 0; i < size; i++, wp += 8) {
                    long v = ((FastDoubleTag) elems[i]).rawBits();
                    b[wp] = (byte) (v >>> 56);
                    b[wp + 1] = (byte) (v >>> 48);
                    b[wp + 2] = (byte) (v >>> 40);
                    b[wp + 3] = (byte) (v >>> 32);
                    b[wp + 4] = (byte) (v >>> 24);
                    b[wp + 5] = (byte) (v >>> 16);
                    b[wp + 6] = (byte) (v >>> 8);
                    b[wp + 7] = (byte) v;
                }
                out.advance(size << 3);
            }
            case FastTag.TAG_FLOAT -> {
                out.ensureCapacity(size << 2);
                byte[] b = out.buffer();
                int wp = out.size();
                for (int i = 0; i < size; i++, wp += 4) {
                    int v = ((FastFloatTag) elems[i]).rawBits();
                    b[wp] = (byte) (v >>> 24);
                    b[wp + 1] = (byte) (v >>> 16);
                    b[wp + 2] = (byte) (v >>> 8);
                    b[wp + 3] = (byte) v;
                }
                out.advance(size << 2);
            }
            case FastTag.TAG_INT -> {
                out.ensureCapacity(size << 2);
                byte[] b = out.buffer();
                int wp = out.size();
                for (int i = 0; i < size; i++, wp += 4) {
                    int v = ((FastIntTag) elems[i]).value();
                    b[wp] = (byte) (v >>> 24);
                    b[wp + 1] = (byte) (v >>> 16);
                    b[wp + 2] = (byte) (v >>> 8);
                    b[wp + 3] = (byte) v;
                }
                out.advance(size << 2);
            }
            case FastTag.TAG_LONG -> {
                out.ensureCapacity(size << 3);
                byte[] b = out.buffer();
                int wp = out.size();
                for (int i = 0; i < size; i++, wp += 8) {
                    long v = ((FastLongTag) elems[i]).value();
                    b[wp] = (byte) (v >>> 56);
                    b[wp + 1] = (byte) (v >>> 48);
                    b[wp + 2] = (byte) (v >>> 40);
                    b[wp + 3] = (byte) (v >>> 32);
                    b[wp + 4] = (byte) (v >>> 24);
                    b[wp + 5] = (byte) (v >>> 16);
                    b[wp + 6] = (byte) (v >>> 8);
                    b[wp + 7] = (byte) v;
                }
                out.advance(size << 3);
            }
            case FastTag.TAG_BYTE -> {
                out.ensureCapacity(size);
                byte[] b = out.buffer();
                int wp = out.size();
                for (int i = 0; i < size; i++) {
                    b[wp + i] = ((FastByteTag) elems[i]).value();
                }
                out.advance(size);
            }
            case FastTag.TAG_SHORT -> {
                out.ensureCapacity(size << 1);
                byte[] b = out.buffer();
                int wp = out.size();
                for (int i = 0; i < size; i++, wp += 2) {
                    short v = ((FastShortTag) elems[i]).value();
                    b[wp] = (byte) (v >>> 8);
                    b[wp + 1] = (byte) v;
                }
                out.advance(size << 1);
            }
            case FastTag.TAG_STRING -> {
                for (int i = 0; i < size; i++) {
                    ((FastStringTag) elems[i]).writePayload(out);
                }
            }
            default -> {
                for (int i = 0; i < size; i++) {
                    writeTagPayload(elems[i], rawType, out);
                }
            }
        }
    }

    /**
     * Computes exact Modified UTF-8 encoded byte length of {@code s} (matching {@code DataOutput.writeUTF}).
     */
    public static int encodedMutf8Length(String s) {
        int strLen = s.length();
        int utflen = strLen;
        for (int i = 0; i < strLen; i++) {
            int c = s.charAt(i);
            if (c >= 0x80 || c == 0) {
                utflen += (c >= 0x800) ? 2 : 1;
            }
        }
        return utflen;
    }

    /**
     * Encodes {@code s} as Modified UTF-8 with a 16-bit BE length prefix, falling back to
     * {@code 0x00 0x00} (empty string) when the encoded length exceeds 65535 bytes — matching
     * {@code NbtIo.StringFallbackDataOutput}.
     */
    public static void writeMutf8WithFallback(String s, FastByteBuffer out) {
        int strLen = s.length();
        if (strLen == 0 || strLen > 65535) {
            out.putShort(0);
            return;
        }
        // Each UTF-16 char expands to at most 3 MUTF-8 bytes; <= 21845 chars always fits in 65535 bytes.
        if (strLen <= 21845) {
            out.ensureCapacity(2 + strLen * 3);
            byte[] dst = out.buffer();
            int lenPos = out.size();
            int p = encodeMutf8Chars(s, strLen, dst, lenPos + 2);
            int utflen = p - (lenPos + 2);
            dst[lenPos] = (byte) (utflen >>> 8);
            dst[lenPos + 1] = (byte) utflen;
            out.advance(2 + utflen);
            return;
        }
        int utflen = encodedMutf8Length(s);
        if (utflen > 65535) {
            out.putShort(0);
            return;
        }
        out.ensureCapacity(2 + utflen);
        byte[] dst = out.buffer();
        int p = out.size();
        dst[p++] = (byte) (utflen >>> 8);
        dst[p++] = (byte) utflen;
        if (utflen == strLen) {
            // Pure 1-byte ASCII fast path (no 0x00 since utflen == strLen).
            for (int i = 0; i < strLen; i++) {
                dst[p++] = (byte) s.charAt(i);
            }
        } else {
            p = encodeMutf8Chars(s, strLen, dst, p);
        }
        out.advance(p - out.size());
    }

    private static int encodeMutf8Chars(String s, int strLen, byte[] dst, int p) {
        for (int i = 0; i < strLen; i++) {
            int c = s.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                dst[p++] = (byte) c;
            } else if (c > 0x07FF) {
                dst[p++] = (byte) (0xE0 | ((c >>> 12) & 0x0F));
                dst[p++] = (byte) (0x80 | ((c >>> 6) & 0x3F));
                dst[p++] = (byte) (0x80 | (c & 0x3F));
            } else {
                dst[p++] = (byte) (0xC0 | ((c >>> 6) & 0x1F));
                dst[p++] = (byte) (0x80 | (c & 0x3F));
            }
        }
        return p;
    }

    /**
     * Decodes a Modified UTF-8 byte slice identically to {@code java.io.DataInputStream.readUTF}.
     */
    public static String decodeMutf8(byte[] data, int off, int len) throws UTFDataFormatException {
        if (len == 0) {
            return "";
        }
        int end = off + len;
        int i = off;
        // Fast scan pure ASCII (0x00..0x7F maps identically in ISO-8859-1 and DataInputStream.readUTF).
        while (i < end) {
            if ((data[i] & 0x80) != 0) {
                break;
            }
            i++;
        }
        if (i == end) {
            return new String(data, off, len, StandardCharsets.ISO_8859_1);
        }
        char[] chars = new char[len];
        int charLen = i - off;
        for (int j = 0; j < charLen; j++) {
            chars[j] = (char) (data[off + j] & 0x7F);
        }
        while (i < end) {
            int c = data[i] & 0xFF;
            switch (c >> 4) {
                case 0, 1, 2, 3, 4, 5, 6, 7 -> {
                    i++;
                    chars[charLen++] = (char) c;
                }
                case 12, 13 -> {
                    i += 2;
                    if (i > end) {
                        throw new UTFDataFormatException("malformed input: partial character at end");
                    }
                    int c2 = data[i - 1];
                    if ((c2 & 0xC0) != 0x80) {
                        throw new UTFDataFormatException("malformed input around byte " + (i - off));
                    }
                    chars[charLen++] = (char) (((c & 0x1F) << 6) | (c2 & 0x3F));
                }
                case 14 -> {
                    i += 3;
                    if (i > end) {
                        throw new UTFDataFormatException("malformed input: partial character at end");
                    }
                    int c2 = data[i - 2];
                    int c3 = data[i - 1];
                    if ((c2 & 0xC0) != 0x80 || (c3 & 0xC0) != 0x80) {
                        throw new UTFDataFormatException("malformed input around byte " + (i - off - 1));
                    }
                    chars[charLen++] = (char) (((c & 0x0F) << 12) | ((c2 & 0x3F) << 6) | (c3 & 0x3F));
                }
                default -> throw new UTFDataFormatException("malformed input around byte " + (i - off));
            }
        }
        return new String(chars, 0, charLen);
    }

    private static final class Reader {
        private byte[] data;
        private int pos;
        private int end;
        private long maxBytes;
        private long usage;
        private int maxDepth;
        private int depth;
        private boolean lastKeyInterned;

        // Reusable staging stack for zero-resize compound reading.
        private String[] stageKeys = new String[256];
        private FastTag[] stageVals = new FastTag[256];
        private int stageTop;
        private int maxStageTop;

        // Per-worker direct-mapped string value cache (stores owned byte[] copies, never aliases input).
        private final FastStringTag[] strValCache = new FastStringTag[STR_CACHE_SIZE];

        void init(byte[] data, int off, int end, long maxBytes, int maxDepth) {
            this.data = data;
            this.pos = off;
            this.end = end;
            this.maxBytes = maxBytes;
            this.usage = 0L;
            this.maxDepth = maxDepth;
            this.depth = 0;
            this.stageTop = 0;
            this.maxStageTop = 0;
        }

        void release() {
            int max = maxStageTop;
            if (max > 0) {
                Arrays.fill(stageKeys, 0, max, null);
                Arrays.fill(stageVals, 0, max, null);
                maxStageTop = 0;
            }
            stageTop = 0;
            this.data = null;
        }

        private void ensureStage(int needed) {
            if (needed > stageKeys.length) {
                int newCap = Math.max(needed, stageKeys.length << 1);
                stageKeys = Arrays.copyOf(stageKeys, newCap);
                stageVals = Arrays.copyOf(stageVals, newCap);
            }
        }

        private void require(long count) throws IOException {
            if (count < 0 || count > (long) (end - pos)) {
                throw new EOFException("Unexpected end of NBT stream (needed=" + count + ", rem=" + (end - pos) + ")");
            }
        }

        private void account(long bytes) throws IOException {
            if (maxBytes == Long.MAX_VALUE) {
                return;
            }
            if (bytes < 0 || usage > maxBytes - bytes) {
                throw new IOException("Tried to read NBT tag that was too big; maxAllowed=" + maxBytes);
            }
            usage += bytes;
        }

        private void account(long perElement, long count) throws IOException {
            if (maxBytes == Long.MAX_VALUE) {
                return;
            }
            if (count < 0 || (perElement > 0 && count > Long.MAX_VALUE / perElement)) {
                throw new IOException("Tried to read NBT tag that was too big; maxAllowed=" + maxBytes);
            }
            account(perElement * count);
        }

        private void pushDepth() throws IOException {
            if (depth >= maxDepth) {
                throw new IOException("Tried to read NBT tag with too high complexity, depth > " + maxDepth);
            }
            depth++;
        }

        private void popDepth() {
            depth--;
        }

        private byte readByte() throws IOException {
            if (pos >= end) {
                throw new EOFException("Unexpected end of NBT stream");
            }
            return data[pos++];
        }

        private int readUnsignedShort() throws IOException {
            if (end - pos < 2) {
                throw new EOFException("Unexpected end of NBT stream");
            }
            int p = pos;
            pos = p + 2;
            return ((data[p] & 0xFF) << 8) | (data[p + 1] & 0xFF);
        }

        private short readShort() throws IOException {
            return (short) readUnsignedShort();
        }

        private int readInt() throws IOException {
            if (end - pos < 4) {
                throw new EOFException("Unexpected end of NBT stream");
            }
            int p = pos;
            byte[] d = data;
            pos = p + 4;
            return ((d[p] & 0xFF) << 24)
                    | ((d[p + 1] & 0xFF) << 16)
                    | ((d[p + 2] & 0xFF) << 8)
                    | (d[p + 3] & 0xFF);
        }

        private long readLong() throws IOException {
            if (end - pos < 8) {
                throw new EOFException("Unexpected end of NBT stream");
            }
            int p = pos;
            byte[] d = data;
            pos = p + 8;
            return ((d[p] & 0xFFL) << 56)
                    | ((d[p + 1] & 0xFFL) << 48)
                    | ((d[p + 2] & 0xFFL) << 40)
                    | ((d[p + 3] & 0xFFL) << 32)
                    | ((d[p + 4] & 0xFFL) << 24)
                    | ((d[p + 5] & 0xFFL) << 16)
                    | ((d[p + 6] & 0xFFL) << 8)
                    | (d[p + 7] & 0xFFL);
        }

        private void skipString() throws IOException {
            int len = readUnsignedShort();
            require(len);
            pos += len;
        }

        private String readKey() throws IOException {
            int len = readUnsignedShort();
            require(len);
            int start = pos;
            pos = start + len;
            account(28L);
            String cached = FastKeyCache.lookup(data, start, len);
            if (cached != null) {
                lastKeyInterned = true;
                account(36L + 2L * cached.length());
                return cached;
            }
            lastKeyInterned = false;
            String s = decodeMutf8(data, start, len);
            account(36L + 2L * s.length());
            return s;
        }

        private FastStringTag readStringTag() throws IOException {
            int len = readUnsignedShort();
            require(len);
            int start = pos;
            pos = start + len;
            if (len == 0) {
                account(36L);
                return FastStringTag.EMPTY;
            }
            byte[] d = data;
            if (len <= STR_CACHE_MAX_LEN) {
                int slot = FastKeyCache.hashBytes(d, start, len) & STR_CACHE_MASK;
                FastStringTag cached = strValCache[slot];
                if (cached != null && cached.matchesOwnedRaw(d, start, len)) {
                    account(36L + 2L * cached.value().length());
                    return cached;
                }
                String decoded = decodeMutf8(d, start, len);
                account(36L + 2L * decoded.length());
                byte[] ownedCopy = Arrays.copyOfRange(d, start, start + len);
                FastStringTag tag = FastStringTag.ofDecodedWithRaw(decoded, ownedCopy, 0, len);
                strValCache[slot] = tag;
                return tag;
            }
            String decoded = decodeMutf8(d, start, len);
            account(36L + 2L * decoded.length());
            return FastStringTag.ofDecodedWithRaw(decoded, d, start, len);
        }

        private FastCompoundTag readCompound() throws IOException {
            pushDepth();
            int base = stageTop;
            try {
                account(48L);
                FastCompoundTag promoted = null;
                boolean hasUncached = false;
                while (true) {
                    byte type = readByte();
                    if (type == FastTag.TAG_END) {
                        if (promoted != null) {
                            return promoted;
                        }
                        int count = stageTop - base;
                        if (count == 0) {
                            return new FastCompoundTag();
                        }
                        String[] ck = new String[count];
                        FastTag[] cv = new FastTag[count];
                        System.arraycopy(stageKeys, base, ck, 0, count);
                        System.arraycopy(stageVals, base, cv, 0, count);
                        return FastCompoundTag.ofSharedKeys(ck, cv, count);
                    }
                    String key = readKey();
                    boolean keyInterned = lastKeyInterned;
                    FastTag value = readTag(type);
                    if (promoted != null) {
                        promoted.put(key, value);
                        continue;
                    }
                    int top = stageTop;
                    int dupIdx = -1;
                    String[] sk = stageKeys;
                    if (top > base) {
                        if (keyInterned || !hasUncached) {
                            for (int i = base; i < top; i++) {
                                if (sk[i] == key) {
                                    dupIdx = i;
                                    break;
                                }
                            }
                        } else {
                            for (int i = base; i < top; i++) {
                                String ki = sk[i];
                                if (ki == key || ki.equals(key)) {
                                    dupIdx = i;
                                    break;
                                }
                            }
                        }
                    }
                    if (dupIdx >= 0) {
                        stageVals[dupIdx] = value;
                    } else if (top - base == FastCompoundTag.PROMOTE_THRESHOLD) {
                        promoted = new FastCompoundTag(FastCompoundTag.PROMOTE_THRESHOLD * 2);
                        FastTag[] sv = stageVals;
                        for (int i = base; i < top; i++) {
                            promoted.putUnique(sk[i], sv[i]);
                            sk[i] = null;
                            sv[i] = null;
                        }
                        stageTop = base;
                        promoted.put(key, value);
                    } else {
                        int newTop = top + 1;
                        ensureStage(newTop);
                        stageKeys[top] = key;
                        stageVals[top] = value;
                        stageTop = newTop;
                        if (newTop > maxStageTop) {
                            maxStageTop = newTop;
                        }
                        if (!keyInterned) {
                            hasUncached = true;
                        }
                    }
                }
            } finally {
                stageTop = base;
                popDepth();
            }
        }

        private static long minListElementBytes(byte elemType, int count) {
            long perElem = switch (elemType) {
                case FastTag.TAG_BYTE, FastTag.TAG_COMPOUND -> 1L;
                case FastTag.TAG_SHORT, FastTag.TAG_STRING -> 2L;
                case FastTag.TAG_INT, FastTag.TAG_FLOAT,
                        FastTag.TAG_BYTE_ARRAY, FastTag.TAG_INT_ARRAY, FastTag.TAG_LONG_ARRAY -> 4L;
                case FastTag.TAG_LIST -> 5L;
                case FastTag.TAG_LONG, FastTag.TAG_DOUBLE -> 8L;
                default -> 1L;
            };
            return perElem * count;
        }

        private FastListTag readList() throws IOException {
            pushDepth();
            try {
                account(36L);
                byte elemType = readByte();
                int count = readInt();
                if (count < 0) {
                    throw new IOException("ListTag length cannot be negative: " + count);
                }
                if (elemType < 0 || elemType > FastTag.TAG_LONG_ARRAY) {
                    throw new IOException("Invalid NBT tag type in list: " + elemType);
                }
                if (elemType == FastTag.TAG_END && count > 0) {
                    throw new IOException("Missing type on ListTag");
                }
                account(4L, count);
                if (count == 0) {
                    return new FastListTag(elemType);
                }
                require(minListElementBytes(elemType, count));
                FastTag[] arr = new FastTag[count];
                byte[] d = data;
                switch (elemType) {
                    case FastTag.TAG_COMPOUND -> {
                        boolean unwrapped = false;
                        for (int i = 0; i < count; i++) {
                            FastCompoundTag c = readCompound();
                            if (c.size() == 1) {
                                FastTag inner = c.get("");
                                if (inner != null) {
                                    arr[i] = inner;
                                    unwrapped = true;
                                    continue;
                                }
                            }
                            arr[i] = c;
                        }
                        return FastListTag.wrapOwned(arr, count, unwrapped ? (byte) -1 : FastTag.TAG_COMPOUND);
                    }
                    case FastTag.TAG_STRING -> {
                        for (int i = 0; i < count; i++) {
                            arr[i] = readStringTag();
                        }
                        return FastListTag.wrapOwned(arr, count, FastTag.TAG_STRING);
                    }
                    case FastTag.TAG_DOUBLE -> {
                        require((long) count << 3);
                        account(16L, count);
                        int p = pos;
                        for (int i = 0; i < count; i++, p += 8) {
                            long bits = ((d[p] & 0xFFL) << 56)
                                    | ((d[p + 1] & 0xFFL) << 48)
                                    | ((d[p + 2] & 0xFFL) << 40)
                                    | ((d[p + 3] & 0xFFL) << 32)
                                    | ((d[p + 4] & 0xFFL) << 24)
                                    | ((d[p + 5] & 0xFFL) << 16)
                                    | ((d[p + 6] & 0xFFL) << 8)
                                    | (d[p + 7] & 0xFFL);
                            arr[i] = FastDoubleTag.ofRawBits(bits);
                        }
                        pos = p;
                        return FastListTag.wrapOwned(arr, count, FastTag.TAG_DOUBLE);
                    }
                    case FastTag.TAG_FLOAT -> {
                        require((long) count << 2);
                        account(12L, count);
                        int p = pos;
                        for (int i = 0; i < count; i++, p += 4) {
                            int bits = ((d[p] & 0xFF) << 24)
                                    | ((d[p + 1] & 0xFF) << 16)
                                    | ((d[p + 2] & 0xFF) << 8)
                                    | (d[p + 3] & 0xFF);
                            arr[i] = FastFloatTag.ofRawBits(bits);
                        }
                        pos = p;
                        return FastListTag.wrapOwned(arr, count, FastTag.TAG_FLOAT);
                    }
                    case FastTag.TAG_INT -> {
                        require((long) count << 2);
                        account(12L, count);
                        int p = pos;
                        for (int i = 0; i < count; i++, p += 4) {
                            int v = ((d[p] & 0xFF) << 24)
                                    | ((d[p + 1] & 0xFF) << 16)
                                    | ((d[p + 2] & 0xFF) << 8)
                                    | (d[p + 3] & 0xFF);
                            arr[i] = FastIntTag.valueOf(v);
                        }
                        pos = p;
                        return FastListTag.wrapOwned(arr, count, FastTag.TAG_INT);
                    }
                    case FastTag.TAG_LONG -> {
                        require((long) count << 3);
                        account(16L, count);
                        int p = pos;
                        for (int i = 0; i < count; i++, p += 8) {
                            long v = ((d[p] & 0xFFL) << 56)
                                    | ((d[p + 1] & 0xFFL) << 48)
                                    | ((d[p + 2] & 0xFFL) << 40)
                                    | ((d[p + 3] & 0xFFL) << 32)
                                    | ((d[p + 4] & 0xFFL) << 24)
                                    | ((d[p + 5] & 0xFFL) << 16)
                                    | ((d[p + 6] & 0xFFL) << 8)
                                    | (d[p + 7] & 0xFFL);
                            arr[i] = FastLongTag.valueOf(v);
                        }
                        pos = p;
                        return FastListTag.wrapOwned(arr, count, FastTag.TAG_LONG);
                    }
                    case FastTag.TAG_BYTE -> {
                        require(count);
                        account(9L, count);
                        int p = pos;
                        for (int i = 0; i < count; i++) {
                            arr[i] = FastByteTag.valueOf(d[p + i]);
                        }
                        pos = p + count;
                        return FastListTag.wrapOwned(arr, count, FastTag.TAG_BYTE);
                    }
                    case FastTag.TAG_SHORT -> {
                        require((long) count << 1);
                        account(10L, count);
                        int p = pos;
                        for (int i = 0; i < count; i++, p += 2) {
                            short v = (short) (((d[p] & 0xFF) << 8) | (d[p + 1] & 0xFF));
                            arr[i] = FastShortTag.valueOf(v);
                        }
                        pos = p;
                        return FastListTag.wrapOwned(arr, count, FastTag.TAG_SHORT);
                    }
                    default -> {
                        for (int i = 0; i < count; i++) {
                            arr[i] = readTag(elemType);
                        }
                        return FastListTag.wrapOwned(arr, count, elemType);
                    }
                }
            } finally {
                popDepth();
            }
        }

        private FastByteArrayTag readByteArray() throws IOException {
            int count = readInt();
            if (count < 0) {
                throw new IOException("ByteArrayTag length cannot be negative: " + count);
            }
            require(count);
            account(24L);
            account(1L, count);
            int start = pos;
            pos = start + count;
            return FastByteArrayTag.slice(data, start, count);
        }

        private FastIntArrayTag readIntArray() throws IOException {
            int count = readInt();
            if (count < 0) {
                throw new IOException("IntArrayTag length cannot be negative: " + count);
            }
            long byteLen = (long) count * 4L;
            require(byteLen);
            account(24L);
            account(4L, count);
            int start = pos;
            pos = start + (int) byteLen;
            return FastIntArrayTag.slice(data, start, count);
        }

        private FastLongArrayTag readLongArray() throws IOException {
            int count = readInt();
            if (count < 0) {
                throw new IOException("LongArrayTag length cannot be negative: " + count);
            }
            long byteLen = (long) count * 8L;
            require(byteLen);
            account(24L);
            account(8L, count);
            int start = pos;
            pos = start + (int) byteLen;
            return FastLongArrayTag.slice(data, start, count);
        }

        private FastTag readTag(byte type) throws IOException {
            return switch (type) {
                case FastTag.TAG_BYTE -> {
                    account(9L);
                    yield FastByteTag.valueOf(readByte());
                }
                case FastTag.TAG_SHORT -> {
                    account(10L);
                    yield FastShortTag.valueOf(readShort());
                }
                case FastTag.TAG_INT -> {
                    account(12L);
                    yield FastIntTag.valueOf(readInt());
                }
                case FastTag.TAG_LONG -> {
                    account(16L);
                    yield FastLongTag.valueOf(readLong());
                }
                case FastTag.TAG_FLOAT -> {
                    account(12L);
                    yield FastFloatTag.ofRawBits(readInt());
                }
                case FastTag.TAG_DOUBLE -> {
                    account(16L);
                    yield FastDoubleTag.ofRawBits(readLong());
                }
                case FastTag.TAG_BYTE_ARRAY -> readByteArray();
                case FastTag.TAG_STRING -> readStringTag();
                case FastTag.TAG_LIST -> readList();
                case FastTag.TAG_COMPOUND -> readCompound();
                case FastTag.TAG_INT_ARRAY -> readIntArray();
                case FastTag.TAG_LONG_ARRAY -> readLongArray();
                default -> throw new IOException("Invalid NBT tag type: " + type);
            };
        }
    }
}
