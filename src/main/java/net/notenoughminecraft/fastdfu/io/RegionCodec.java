package net.notenoughminecraft.fastdfu.io;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.ref.Cleaner;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.Inflater;
import net.jpountz.lz4.LZ4BlockInputStream;
import net.jpountz.lz4.LZ4BlockOutputStream;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

/**
 * Region chunk and {@code .dat} compression codec matching Minecraft 26.4.1 {@code RegionFileVersion}.
 *
 * <p>Uses {@code libdeflate} via Java 25 Panama FFM when available (zero C glue) with thread-local
 * compressor/decompressor handles and reusable off-heap buffers, falling back cleanly to JDK
 * {@link Deflater}/{@link Inflater} and {@link GZIPInputStream}/{@link GZIPOutputStream} when
 * {@code libdeflate} is absent or when exact JDK parity ({@code deflateLevel == -1}) is requested.
 */
public final class RegionCodec {
    public static final int VERSION_GZIP = 1;
    public static final int VERSION_DEFLATE = 2;
    public static final int VERSION_NONE = 3;
    public static final int VERSION_LZ4 = 4;
    public static final int VERSION_CUSTOM = 127;

    /** Default libdeflate compression level recommended for balanced speed and ratio. */
    public static final int DEFAULT_DEFLATE_LEVEL = 4;

    private static final int LIBDEFLATE_SUCCESS = 0;
    private static final int LIBDEFLATE_BAD_DATA = 1;
    private static final int LIBDEFLATE_INSUFFICIENT_SPACE = 3;

    private static final int MIN_OFFHEAP_BYTES = 16;
    private static final int INITIAL_OUT_MIN_BYTES = 4096;
    private static final int INITIAL_OUT_MAX_BYTES = 16 * 1024 * 1024;
    private static final int RETAINED_OFFHEAP_CAP_BYTES = 8 * 1024 * 1024;
    private static final int RETAINED_SCRATCH_CAP_BYTES = 8 * 1024 * 1024;
    private static final int MAX_DECOMPRESSED_BYTES = 512 * 1024 * 1024;
    public static final int MAX_LIBDEFLATE_LEVEL = 12;

    private static final byte[] EMPTY_BYTES = new byte[0];

    private static final int LZ4_BLOCK_SIZE = 65536;
    private static final LZ4Factory LZ4_FACTORY = LZ4Factory.fastestInstance();
    private static final LZ4Compressor LZ4_COMPRESSOR = LZ4_FACTORY.fastCompressor();
    private static final LZ4SafeDecompressor LZ4_DECOMPRESSOR = LZ4_FACTORY.safeDecompressor();

    private static final Cleaner CLEANER = Cleaner.create();
    private static final NativeBindings NATIVE = NativeBindings.tryLoad();

    /** {@code true} iff {@code libdeflate} was successfully loaded via Panama FFM. */
    public static final boolean LIBDEFLATE_AVAILABLE = NATIVE != null;

    private static final ThreadLocal<NativeState> NATIVE_STATE = ThreadLocal.withInitial(NativeState::new);
    private static final ThreadLocal<JdkState> JDK_STATE = ThreadLocal.withInitial(JdkState::new);
    private static final ThreadLocal<byte[]> SCRATCH_BUFFER =
            ThreadLocal.withInitial(() -> new byte[INITIAL_OUT_MIN_BYTES]);

    private RegionCodec() {
    }

    /**
     * Returns {@code true} iff {@code versionId} is a supported region compression version ({@code 1..4}).
     */
    public static boolean isValidVersion(int versionId) {
        return versionId >= VERSION_GZIP && versionId <= VERSION_LZ4;
    }

    /**
     * Decompresses a chunk payload and returns an owned, exact-sized {@code ByteSlice}
     * (safe to retain across subsequent calls on the same thread).
     *
     * <p>Exception: for {@link #VERSION_NONE}, returns a zero-copy slice aliasing {@code src}.
     *
     * @throws IOException if the version is unsupported, data is corrupt, or output exceeds safety limits
     */
    public static ByteSlice decompress(int versionId, byte[] src, int offset, int length) throws IOException {
        return decompressInternal(versionId, src, offset, length, false);
    }

    /**
     * Decompresses a chunk payload into thread-local scratch storage for immediate parse-and-discard.
     *
     * <p><strong>Lifetime:</strong> For versions 1, 2, and 4, the returned {@code ByteSlice} backs
     * a thread-local array and is only valid until the next {@code decompressScratch} call on the
     * same thread. For {@link #VERSION_NONE}, the returned slice aliases {@code src} (zero copy).
     *
     * @throws IOException if the version is unsupported, data is corrupt, or output exceeds safety limits
     */
    public static ByteSlice decompressScratch(int versionId, byte[] src, int offset, int length) throws IOException {
        return decompressInternal(versionId, src, offset, length, true);
    }

    private static ByteSlice decompressInternal(
            int versionId, byte[] src, int offset, int length, boolean scratch) throws IOException {
        Objects.requireNonNull(src, "src");
        Objects.checkFromIndexSize(offset, length, src.length);

        return switch (versionId) {
            case VERSION_NONE -> new ByteSlice(src, offset, length);
            case VERSION_DEFLATE -> decompressZlib(src, offset, length, scratch);
            case VERSION_GZIP -> decompressGzipInternal(src, offset, length, scratch);
            case VERSION_LZ4 -> decompressLz4(src, offset, length, scratch);
            default -> throw new IOException("Unsupported region compression version: " + versionId);
        };
    }

    /**
     * Compresses a chunk payload and returns a {@code ByteSlice} safe to retain concurrently in a
     * region's encoded chunk list.
     *
     * <p>For {@link #VERSION_NONE}, returns a zero-copy slice aliasing {@code src}. For versions 1,
     * 2, and 4, returns a freshly allocated exact-sized array.
     *
     * @param deflateLevel {@code -1} for JDK default parity mode, or {@code 0..12} for {@code libdeflate}
     *                     (clamped to {@code 0..9} if falling back to JDK {@link Deflater})
     * @throws IllegalArgumentException if {@code deflateLevel < -1 || deflateLevel > 12}
     * @throws IOException              if the version is unsupported or compression fails
     */
    public static ByteSlice compress(int versionId, byte[] src, int offset, int length, int deflateLevel)
            throws IOException {
        Objects.requireNonNull(src, "src");
        Objects.checkFromIndexSize(offset, length, src.length);
        validateDeflateLevel(deflateLevel);

        return switch (versionId) {
            case VERSION_NONE -> new ByteSlice(src, offset, length);
            case VERSION_DEFLATE -> {
                byte[] out = compressZlib(src, offset, length, deflateLevel);
                yield new ByteSlice(out, 0, out.length);
            }
            case VERSION_GZIP -> {
                byte[] out = compressGzipInternal(src, offset, length, deflateLevel);
                yield new ByteSlice(out, 0, out.length);
            }
            case VERSION_LZ4 -> {
                byte[] out = compressLz4(src, offset, length);
                yield new ByteSlice(out, 0, out.length);
            }
            default -> throw new IOException("Unsupported region compression version: " + versionId);
        };
    }

    /**
     * Decompresses a GZip byte array (for {@code level.dat}, {@code data/*.dat}, player files, etc.).
     * Supports both single-member (via {@code libdeflate}) and multi-member streams (via JDK fallback).
     */
    public static byte[] decompressGzip(byte[] src) throws IOException {
        Objects.requireNonNull(src, "src");
        return decompressGzipInternal(src, 0, src.length, false).data();
    }

    /**
     * Compresses a byte array using GZip framing.
     *
     * @param level {@code -1} for JDK default {@link GZIPOutputStream}, or {@code 0..12} for {@code libdeflate}
     */
    public static byte[] compressGzip(byte[] src, int level) throws IOException {
        Objects.requireNonNull(src, "src");
        validateDeflateLevel(level);
        return compressGzipInternal(src, 0, src.length, level);
    }

    private static void validateDeflateLevel(int level) {
        if (level < -1 || level > MAX_LIBDEFLATE_LEVEL) {
            throw new IllegalArgumentException(
                    "Invalid deflateLevel " + level + " (expected -1 or 0.." + MAX_LIBDEFLATE_LEVEL + ")");
        }
    }

    private static ByteSlice decompressZlib(byte[] src, int offset, int length, boolean scratch) throws IOException {
        if (length == 0) {
            throw new EOFException("Unexpected end of zlib stream (0 bytes)");
        }
        if (LIBDEFLATE_AVAILABLE) {
            return NATIVE_STATE.get().decompress(false, src, offset, length, scratch);
        }
        return JDK_STATE.get().inflateZlib(src, offset, length, scratch);
    }

    private static ByteSlice decompressGzipInternal(byte[] src, int offset, int length, boolean scratch)
            throws IOException {
        if (length == 0) {
            throw new EOFException("Unexpected end of GZip stream (0 bytes)");
        }
        if (LIBDEFLATE_AVAILABLE) {
            ByteSlice res = NATIVE_STATE.get().decompress(true, src, offset, length, scratch);
            if (res != null) {
                return res;
            }
            // Multi-member gzip (trailing bytes) or non-standard gzip header/trailer: fall back to JDK.
        }
        return decompressGzipJdk(src, offset, length, scratch);
    }

    private static ByteSlice decompressGzipJdk(byte[] src, int offset, int length, boolean scratch) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(src, offset, length))) {
            return readAllStream(in, Math.max(INITIAL_OUT_MIN_BYTES, safeInitialCap(length)), scratch);
        }
    }

    private static ByteSlice decompressLz4(byte[] src, int offset, int length, boolean scratch) throws IOException {
        if (length == 0) {
            throw new EOFException("Unexpected end of LZ4 block stream (0 bytes)");
        }
        try (LZ4BlockInputStream in = LZ4BlockInputStream.newBuilder()
                .withDecompressor(LZ4_DECOMPRESSOR)
                .build(new ByteArrayInputStream(src, offset, length))) {
            return readAllStream(in, Math.max(INITIAL_OUT_MIN_BYTES, safeInitialCap(length)), scratch);
        }
    }

    private static byte[] compressZlib(byte[] src, int offset, int length, int deflateLevel) throws IOException {
        if (deflateLevel >= 0 && LIBDEFLATE_AVAILABLE) {
            return NATIVE_STATE.get().compress(false, src, offset, length, deflateLevel);
        }
        return JDK_STATE.get().deflateZlib(src, offset, length, deflateLevel);
    }

    private static byte[] compressGzipInternal(byte[] src, int offset, int length, int deflateLevel)
            throws IOException {
        if (deflateLevel >= 0 && LIBDEFLATE_AVAILABLE) {
            return NATIVE_STATE.get().compress(true, src, offset, length, deflateLevel);
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, Math.min(length / 2 + 64, 65536)));
        try (GZIPOutputStream out = deflateLevel >= 0
                ? new LeveledGzipOutputStream(baos, Math.min(deflateLevel, Deflater.BEST_COMPRESSION))
                : new GZIPOutputStream(baos)) {
            out.write(src, offset, length);
        }
        return baos.toByteArray();
    }

    private static byte[] compressLz4(byte[] src, int offset, int length) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, Math.min(length + 64, 65536)));
        // Matches vanilla RegionFileVersion.VERSION_LZ4 framing byte-for-byte (64 KiB block, fast compressor, XXHash32).
        try (LZ4BlockOutputStream out = new LZ4BlockOutputStream(baos, LZ4_BLOCK_SIZE, LZ4_COMPRESSOR)) {
            out.write(src, offset, length);
        }
        return baos.toByteArray();
    }

    private static int safeInitialCap(int inputLength) {
        long est = Math.max((long) INITIAL_OUT_MIN_BYTES, (long) inputLength * 8L);
        return (int) Math.min(est, INITIAL_OUT_MAX_BYTES);
    }

    private static ByteSlice readAllStream(java.io.InputStream in, int initialCap, boolean scratch) throws IOException {
        byte[] buf = scratch ? getScratchBuffer(initialCap) : new byte[initialCap];
        int total = 0;
        while (true) {
            if (total == buf.length) {
                if (buf.length >= MAX_DECOMPRESSED_BYTES) {
                    throw new IOException("Decompressed payload exceeds limit of " + MAX_DECOMPRESSED_BYTES + " bytes");
                }
                int nextCap = (int) Math.min((long) buf.length * 2L, MAX_DECOMPRESSED_BYTES);
                buf = Arrays.copyOf(buf, nextCap);
                if (scratch && nextCap <= RETAINED_SCRATCH_CAP_BYTES) {
                    SCRATCH_BUFFER.set(buf);
                }
            }
            int read = in.read(buf, total, buf.length - total);
            if (read < 0) {
                break;
            }
            total += read;
        }
        if (scratch) {
            return new ByteSlice(buf, 0, total);
        }
        if (total == 0) {
            return new ByteSlice(EMPTY_BYTES, 0, 0);
        }
        return new ByteSlice(total == buf.length ? buf : Arrays.copyOf(buf, total), 0, total);
    }

    private static byte[] getScratchBuffer(int minCap) {
        byte[] buf = SCRATCH_BUFFER.get();
        if (buf.length < minCap) {
            buf = new byte[minCap];
            if (minCap <= RETAINED_SCRATCH_CAP_BYTES) {
                SCRATCH_BUFFER.set(buf);
            }
        }
        return buf;
    }

    private static final class LeveledGzipOutputStream extends GZIPOutputStream {
        LeveledGzipOutputStream(ByteArrayOutputStream out, int level) throws IOException {
            super(out);
            this.def.setLevel(level);
        }
    }

    private static final class JdkState {
        private final Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        private final Inflater inflater = new Inflater();
        private final byte[] tmp = new byte[16384];
        private int lastLevel = Deflater.DEFAULT_COMPRESSION;

        byte[] deflateZlib(byte[] src, int offset, int length, int level) {
            int jdkLevel = level < 0 ? Deflater.DEFAULT_COMPRESSION : Math.min(level, Deflater.BEST_COMPRESSION);
            deflater.reset();
            if (jdkLevel != lastLevel) {
                deflater.setLevel(jdkLevel);
                lastLevel = jdkLevel;
            }
            deflater.setInput(src, offset, length);
            deflater.finish();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(32, Math.min(length / 2 + 32, 65536)));
            while (!deflater.finished()) {
                int n = deflater.deflate(tmp);
                if (n > 0) {
                    baos.write(tmp, 0, n);
                }
            }
            return baos.toByteArray();
        }

        ByteSlice inflateZlib(byte[] src, int offset, int length, boolean scratch) throws IOException {
            inflater.reset();
            inflater.setInput(src, offset, length);
            int initialCap = safeInitialCap(length);
            byte[] buf = scratch ? getScratchBuffer(initialCap) : new byte[initialCap];
            int total = 0;
            try {
                while (!inflater.finished()) {
                    if (total == buf.length) {
                        if (buf.length >= MAX_DECOMPRESSED_BYTES) {
                            throw new IOException("Decompressed payload exceeds limit of " + MAX_DECOMPRESSED_BYTES + " bytes");
                        }
                        int nextCap = (int) Math.min((long) buf.length * 2L, MAX_DECOMPRESSED_BYTES);
                        buf = Arrays.copyOf(buf, nextCap);
                        if (scratch && nextCap <= RETAINED_SCRATCH_CAP_BYTES) {
                            SCRATCH_BUFFER.set(buf);
                        }
                    }
                    int n = inflater.inflate(buf, total, buf.length - total);
                    total += n;
                    if (n == 0 && !inflater.finished()) {
                        if (inflater.needsInput()) {
                            throw new EOFException("Truncated zlib stream");
                        }
                        if (inflater.needsDictionary()) {
                            throw new IOException("Zlib stream requires unsupported preset dictionary");
                        }
                    }
                }
            } catch (DataFormatException e) {
                throw new IOException("Invalid zlib stream", e);
            }
            if (scratch) {
                return new ByteSlice(buf, 0, total);
            }
            if (total == 0) {
                return new ByteSlice(EMPTY_BYTES, 0, 0);
            }
            return new ByteSlice(total == buf.length ? buf : Arrays.copyOf(buf, total), 0, total);
        }
    }

    private static final class NativeState {
        private final MemorySegment[] compressors = new MemorySegment[MAX_LIBDEFLATE_LEVEL + 1];
        private MemorySegment decompressor;
        private MemorySegment inBuf;
        private MemorySegment outBuf;
        private final MemorySegment actualInSeg;
        private final MemorySegment actualOutSeg;

        NativeState() {
            Arena metaArena = Arena.ofAuto();
            this.inBuf = metaArena.allocate(INITIAL_OUT_MIN_BYTES);
            this.outBuf = metaArena.allocate(INITIAL_OUT_MIN_BYTES);
            this.actualInSeg = metaArena.allocate(ValueLayout.JAVA_LONG);
            this.actualOutSeg = metaArena.allocate(ValueLayout.JAVA_LONG);
        }

        private MemorySegment getCompressor(int level) {
            MemorySegment c = compressors[level];
            if (c == null) {
                c = NATIVE.allocCompressor(level);
                compressors[level] = c;
                CLEANER.register(this, freeCompressorAction(c));
            }
            return c;
        }

        private MemorySegment getDecompressor() {
            MemorySegment d = decompressor;
            if (d == null) {
                d = NATIVE.allocDecompressor();
                decompressor = d;
                CLEANER.register(this, freeDecompressorAction(d));
            }
            return d;
        }

        private static Runnable freeCompressorAction(MemorySegment handle) {
            return () -> NATIVE.freeCompressor(handle);
        }

        private static Runnable freeDecompressorAction(MemorySegment handle) {
            return () -> NATIVE.freeDecompressor(handle);
        }

        private MemorySegment ensureInBuf(int minBytes, Arena tempArena) {
            MemorySegment seg = ensureBuffer(inBuf, minBytes, tempArena);
            if (seg != inBuf && seg.byteSize() <= RETAINED_OFFHEAP_CAP_BYTES) {
                inBuf = seg;
            }
            return seg;
        }

        private MemorySegment ensureOutBuf(int minBytes, Arena tempArena) {
            MemorySegment seg = ensureBuffer(outBuf, minBytes, tempArena);
            if (seg != outBuf && seg.byteSize() <= RETAINED_OFFHEAP_CAP_BYTES) {
                outBuf = seg;
            }
            return seg;
        }

        private static MemorySegment ensureBuffer(MemorySegment current, int minBytes, Arena tempArena) {
            long needed = Math.max(MIN_OFFHEAP_BYTES, minBytes);
            if (needed <= current.byteSize()) {
                return current;
            }
            if (needed <= RETAINED_OFFHEAP_CAP_BYTES) {
                long newSize = Math.min(RETAINED_OFFHEAP_CAP_BYTES, nextPowerOfTwo(needed));
                return Arena.ofAuto().allocate(newSize);
            }
            return tempArena.allocate(needed);
        }

        byte[] compress(boolean gzip, byte[] src, int offset, int length, int level) throws IOException {
            MemorySegment compressor = getCompressor(level);
            long bound = gzip
                    ? NATIVE.gzipCompressBound(compressor, length)
                    : NATIVE.zlibCompressBound(compressor, length);
            if (bound <= 0 || bound > MAX_DECOMPRESSED_BYTES) {
                throw new IOException("Compressed output bound out of range: " + bound);
            }

            boolean needTemp = length > RETAINED_OFFHEAP_CAP_BYTES || bound > RETAINED_OFFHEAP_CAP_BYTES;
            try (Arena tempArena = needTemp ? Arena.ofConfined() : null) {
                MemorySegment inSeg = ensureInBuf(length, tempArena);
                MemorySegment outSeg = ensureOutBuf((int) bound, tempArena);
                if (length > 0) {
                    MemorySegment.copy(src, offset, inSeg, ValueLayout.JAVA_BYTE, 0, length);
                }
                long written = gzip
                        ? NATIVE.gzipCompress(compressor, inSeg, length, outSeg, bound)
                        : NATIVE.zlibCompress(compressor, inSeg, length, outSeg, bound);
                if (written <= 0) {
                    throw new IOException("libdeflate compression failed (bound=" + bound + ", in=" + length + ")");
                }
                byte[] result = new byte[(int) written];
                MemorySegment.copy(outSeg, ValueLayout.JAVA_BYTE, 0, result, 0, (int) written);
                return result;
            }
        }

        /**
         * Returns {@code null} only for {@code gzip == true} when trailing bytes (multi-member gzip)
         * or {@code LIBDEFLATE_BAD_DATA} occur, signaling the caller to fall back to {@link GZIPInputStream}.
         */
        ByteSlice decompress(boolean gzip, byte[] src, int offset, int length, boolean scratch) throws IOException {
            MemorySegment dec = getDecompressor();
            int outCap = safeInitialCap(length);
            Arena inArena = null;
            Arena outArena = null;
            try {
                MemorySegment inSeg;
                if (length <= RETAINED_OFFHEAP_CAP_BYTES) {
                    inSeg = ensureInBuf(length, null);
                } else {
                    inArena = Arena.ofConfined();
                    inSeg = inArena.allocate(length);
                }
                MemorySegment.copy(src, offset, inSeg, ValueLayout.JAVA_BYTE, 0, length);

                while (true) {
                    MemorySegment outSeg;
                    if (outCap <= RETAINED_OFFHEAP_CAP_BYTES) {
                        outSeg = ensureOutBuf(outCap, null);
                    } else {
                        if (outArena != null) {
                            outArena.close();
                        }
                        outArena = Arena.ofConfined();
                        outSeg = outArena.allocate(outCap);
                    }
                    int actualCap = (int) Math.min(outSeg.byteSize(), MAX_DECOMPRESSED_BYTES);

                    int rc;
                    if (gzip) {
                        rc = NATIVE.gzipDecompressEx(dec, inSeg, length, outSeg, actualCap, actualInSeg, actualOutSeg);
                    } else {
                        rc = NATIVE.zlibDecompress(dec, inSeg, length, outSeg, actualCap, actualOutSeg);
                    }

                    if (rc == LIBDEFLATE_SUCCESS) {
                        if (gzip) {
                            long actualIn = actualInSeg.get(ValueLayout.JAVA_LONG, 0);
                            if (actualIn != length) {
                                // Multi-member gzip stream or trailing bytes: defer to GZIPInputStream.
                                return null;
                            }
                        }
                        long actualOutLong = actualOutSeg.get(ValueLayout.JAVA_LONG, 0);
                        if (actualOutLong < 0 || actualOutLong > actualCap) {
                            throw new IOException("libdeflate returned invalid output length: " + actualOutLong);
                        }
                        int outLen = (int) actualOutLong;
                        if (scratch) {
                            byte[] dst = getScratchBuffer(outLen);
                            if (outLen > 0) {
                                MemorySegment.copy(outSeg, ValueLayout.JAVA_BYTE, 0, dst, 0, outLen);
                            }
                            return new ByteSlice(dst, 0, outLen);
                        }
                        if (outLen == 0) {
                            return new ByteSlice(EMPTY_BYTES, 0, 0);
                        }
                        byte[] dst = new byte[outLen];
                        MemorySegment.copy(outSeg, ValueLayout.JAVA_BYTE, 0, dst, 0, outLen);
                        return new ByteSlice(dst, 0, outLen);
                    }

                    if (rc == LIBDEFLATE_INSUFFICIENT_SPACE) {
                        if (actualCap >= MAX_DECOMPRESSED_BYTES) {
                            throw new IOException("Decompressed payload exceeds limit of " + MAX_DECOMPRESSED_BYTES + " bytes");
                        }
                        outCap = (int) Math.min((long) actualCap * 2L, MAX_DECOMPRESSED_BYTES);
                        continue;
                    }

                    if (rc == LIBDEFLATE_BAD_DATA) {
                        if (gzip) {
                            return null;
                        }
                        throw new IOException("Invalid zlib data (LIBDEFLATE_BAD_DATA)");
                    }

                    throw new IOException("Unexpected libdeflate decompression status: " + rc);
                }
            } finally {
                if (outArena != null) {
                    outArena.close();
                }
                if (inArena != null) {
                    inArena.close();
                }
            }
        }

        private static long nextPowerOfTwo(long n) {
            long v = n - 1;
            v |= v >>> 1;
            v |= v >>> 2;
            v |= v >>> 4;
            v |= v >>> 8;
            v |= v >>> 16;
            v |= v >>> 32;
            return v + 1;
        }
    }

    @SuppressWarnings("restricted")
    private static final class NativeBindings {
        private final MethodHandle allocCompressor;
        private final MethodHandle freeCompressor;
        private final MethodHandle zlibCompress;
        private final MethodHandle zlibCompressBound;
        private final MethodHandle gzipCompress;
        private final MethodHandle gzipCompressBound;
        private final MethodHandle allocDecompressor;
        private final MethodHandle freeDecompressor;
        private final MethodHandle zlibDecompress;
        private final MethodHandle gzipDecompressEx;

        private NativeBindings(SymbolLookup lookup, Linker linker) {
            FunctionDescriptor allocCompDesc = FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT);
            FunctionDescriptor freeDesc = FunctionDescriptor.ofVoid(ValueLayout.ADDRESS);
            FunctionDescriptor compressDesc = FunctionDescriptor.of(
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG);
            FunctionDescriptor boundDesc = FunctionDescriptor.of(
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG);
            FunctionDescriptor allocDecDesc = FunctionDescriptor.of(ValueLayout.ADDRESS);
            FunctionDescriptor zlibDecDesc = FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS);
            FunctionDescriptor gzipDecExDesc = FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS);

            this.allocCompressor = linker.downcallHandle(lookup.findOrThrow("libdeflate_alloc_compressor"), allocCompDesc);
            this.freeCompressor = linker.downcallHandle(lookup.findOrThrow("libdeflate_free_compressor"), freeDesc);
            this.zlibCompress = linker.downcallHandle(lookup.findOrThrow("libdeflate_zlib_compress"), compressDesc);
            this.zlibCompressBound = linker.downcallHandle(lookup.findOrThrow("libdeflate_zlib_compress_bound"), boundDesc);
            this.gzipCompress = linker.downcallHandle(lookup.findOrThrow("libdeflate_gzip_compress"), compressDesc);
            this.gzipCompressBound = linker.downcallHandle(lookup.findOrThrow("libdeflate_gzip_compress_bound"), boundDesc);
            this.allocDecompressor = linker.downcallHandle(lookup.findOrThrow("libdeflate_alloc_decompressor"), allocDecDesc);
            this.freeDecompressor = linker.downcallHandle(lookup.findOrThrow("libdeflate_free_decompressor"), freeDesc);
            this.zlibDecompress = linker.downcallHandle(lookup.findOrThrow("libdeflate_zlib_decompress"), zlibDecDesc);
            this.gzipDecompressEx = linker.downcallHandle(lookup.findOrThrow("libdeflate_gzip_decompress_ex"), gzipDecExDesc);
        }

        static NativeBindings tryLoad() {
            Linker linker = Linker.nativeLinker();
            Arena arena = Arena.global();
            Set<String> candidates = new LinkedHashSet<>();
            addCandidate(candidates, System.getProperty("fastdfu.libdeflatePath"));
            addCandidate(candidates, System.getenv("FASTDFU_LIBDEFLATE"));
            Path codeSourceDir = resolveCodeSourceDir();
            if (codeSourceDir != null) {
                addCandidate(candidates, codeSourceDir.resolve(System.mapLibraryName("deflate")).toString());
                addCandidate(candidates, codeSourceDir.resolve("libdeflate.dll").toString());
                addCandidate(candidates, codeSourceDir.resolve("libdeflate-0.dll").toString());
                addCandidate(candidates, codeSourceDir.resolve("libdeflate.so.0").toString());
                addCandidate(candidates, codeSourceDir.resolve("libdeflate.so").toString());
                addCandidate(candidates, codeSourceDir.resolve("libdeflate.dylib").toString());
            }
            addCandidate(candidates, "/usr/lib/x86_64-linux-gnu/libdeflate.so.0");
            addCandidate(candidates, "libdeflate.so.0");
            addCandidate(candidates, System.mapLibraryName("deflate"));
            addCandidate(candidates, "libdeflate.dll");
            addCandidate(candidates, "libdeflate-0.dll");
            addCandidate(candidates, "libdeflate.so");
            addCandidate(candidates, "/opt/homebrew/lib/libdeflate.dylib");
            addCandidate(candidates, "/usr/local/lib/libdeflate.dylib");
            for (String candidate : candidates) {
                try {
                    SymbolLookup lookup;
                    if (isPathLike(candidate)) {
                        Path path = Path.of(candidate);
                        if (!Files.isRegularFile(path)) {
                            continue;
                        }
                        lookup = SymbolLookup.libraryLookup(path, arena);
                    } else {
                        lookup = SymbolLookup.libraryLookup(candidate, arena);
                    }
                    return new NativeBindings(lookup, linker);
                } catch (Throwable ignored) {
                    // Try next candidate or fall back cleanly to JDK zlib.
                }
            }
            return null;
        }

        private static void addCandidate(Set<String> candidates, String raw) {
            if (raw != null && !raw.isBlank()) {
                candidates.add(raw.trim());
            }
        }

        private static boolean isPathLike(String candidate) {
            return candidate.startsWith("/")
                    || candidate.indexOf('/') >= 0
                    || candidate.indexOf('\\') >= 0
                    || (candidate.length() >= 3
                            && Character.isLetter(candidate.charAt(0))
                            && candidate.charAt(1) == ':'
                            && (candidate.charAt(2) == '\\' || candidate.charAt(2) == '/'));
        }

        private static Path resolveCodeSourceDir() {
            try {
                var pd = RegionCodec.class.getProtectionDomain();
                if (pd == null || pd.getCodeSource() == null || pd.getCodeSource().getLocation() == null) {
                    return null;
                }
                URI uri = pd.getCodeSource().getLocation().toURI();
                if (!"file".equalsIgnoreCase(uri.getScheme())) {
                    return null;
                }
                Path location = Path.of(uri);
                return Files.isDirectory(location) ? location : location.getParent();
            } catch (Throwable ignored) {
                return null;
            }
        }

        MemorySegment allocCompressor(int level) {
            try {
                MemorySegment ptr = (MemorySegment) allocCompressor.invokeExact(level);
                if (ptr.equals(MemorySegment.NULL)) {
                    throw new OutOfMemoryError("libdeflate_alloc_compressor(" + level + ") returned NULL");
                }
                return ptr;
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        void freeCompressor(MemorySegment compressor) {
            try {
                freeCompressor.invokeExact(compressor);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        long zlibCompressBound(MemorySegment compressor, long inBytes) {
            try {
                return (long) zlibCompressBound.invokeExact(compressor, inBytes);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        long zlibCompress(MemorySegment compressor, MemorySegment in, long inBytes, MemorySegment out, long outCap) {
            try {
                return (long) zlibCompress.invokeExact(compressor, in, inBytes, out, outCap);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        long gzipCompressBound(MemorySegment compressor, long inBytes) {
            try {
                return (long) gzipCompressBound.invokeExact(compressor, inBytes);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        long gzipCompress(MemorySegment compressor, MemorySegment in, long inBytes, MemorySegment out, long outCap) {
            try {
                return (long) gzipCompress.invokeExact(compressor, in, inBytes, out, outCap);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        MemorySegment allocDecompressor() {
            try {
                MemorySegment ptr = (MemorySegment) allocDecompressor.invokeExact();
                if (ptr.equals(MemorySegment.NULL)) {
                    throw new OutOfMemoryError("libdeflate_alloc_decompressor() returned NULL");
                }
                return ptr;
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        void freeDecompressor(MemorySegment decompressor) {
            try {
                freeDecompressor.invokeExact(decompressor);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        int zlibDecompress(
                MemorySegment decompressor,
                MemorySegment in,
                long inBytes,
                MemorySegment out,
                long outCap,
                MemorySegment actualOutRet) {
            try {
                return (int) zlibDecompress.invokeExact(decompressor, in, inBytes, out, outCap, actualOutRet);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        int gzipDecompressEx(
                MemorySegment decompressor,
                MemorySegment in,
                long inBytes,
                MemorySegment out,
                long outCap,
                MemorySegment actualInRet,
                MemorySegment actualOutRet) {
            try {
                return (int) gzipDecompressEx.invokeExact(
                        decompressor, in, inBytes, out, outCap, actualInRet, actualOutRet);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        private static RuntimeException rethrow(Throwable t) {
            if (t instanceof RuntimeException re) {
                return re;
            }
            if (t instanceof Error err) {
                throw err;
            }
            return new RuntimeException(t);
        }
    }
}
