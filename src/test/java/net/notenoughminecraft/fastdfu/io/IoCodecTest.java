package net.notenoughminecraft.fastdfu.io;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;
import net.jpountz.lz4.LZ4BlockInputStream;
import net.jpountz.lz4.LZ4BlockOutputStream;

/**
 * Self-contained test suite for {@link ByteSlice}, {@link RegionCodec}, and {@link McaFile}.
 */
public final class IoCodecTest {
    private static int passed;

    private IoCodecTest() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("IoCodecTest starting (LIBDEFLATE_AVAILABLE=" + RegionCodec.LIBDEFLATE_AVAILABLE + ")");

        run("versionValidation", IoCodecTest::testVersionValidation);
        run("byteSlice", IoCodecTest::testByteSlice);
        run("zlibRoundTripAllLevels", IoCodecTest::testZlibRoundTripAllLevels);
        run("zlibJdkCrossCompatAndLarge", IoCodecTest::testZlibJdkCrossCompatAndLarge);
        run("zlibIncompressibleAndEmpty", IoCodecTest::testZlibIncompressibleAndEmpty);
        run("zlibCorruptThrows", IoCodecTest::testZlibCorruptThrows);
        run("zlibHighExpansionRatio", IoCodecTest::testZlibHighExpansionRatio);
        run("gzipSingleAndMultiMember", IoCodecTest::testGzipSingleAndMultiMember);
        run("noneZeroCopy", IoCodecTest::testNoneZeroCopy);
        run("lz4RoundTripAndCompat", IoCodecTest::testLz4RoundTripAndCompat);
        run("decompressOwnedVsScratch", IoCodecTest::testDecompressOwnedVsScratch);
        run("multithreadedCodec", IoCodecTest::testMultithreadedCodec);
        run("parseRegionFileNameAndPackKey", IoCodecTest::testParseRegionFileNameAndPackKey);
        run("mcaSparseAndPacking", IoCodecTest::testMcaSparseAndPacking);
        run("mcaExternalMccLifecycle", IoCodecTest::testMcaExternalMccLifecycle);
        run("mcaExtraDeleteMcc", IoCodecTest::testMcaExtraDeleteMcc);
        run("mcaInvalidHeaderEntriesAndTruncated", IoCodecTest::testMcaInvalidHeaderEntriesAndTruncated);
        run("mcaZeroChunkSkip", IoCodecTest::testMcaZeroChunkSkip);
        run("mcaAllCompressionVersionsAndNegativeCoords", IoCodecTest::testMcaAllCompressionVersionsAndNegativeCoords);
        run("slicedInputOffsets", IoCodecTest::testSlicedInputOffsets);

        System.out.println("IoCodecTest PASSED: " + passed + " tests");
    }

    private interface TestCase {
        void run() throws Exception;
    }

    private static void run(String name, TestCase test) throws Exception {
        test.run();
        passed++;
        System.out.println("  [PASS] " + name);
    }

    private static void testVersionValidation() {
        check(RegionCodec.isValidVersion(1), "version 1 valid");
        check(RegionCodec.isValidVersion(2), "version 2 valid");
        check(RegionCodec.isValidVersion(3), "version 3 valid");
        check(RegionCodec.isValidVersion(4), "version 4 valid");
        check(!RegionCodec.isValidVersion(0), "version 0 invalid");
        check(!RegionCodec.isValidVersion(-1), "version -1 invalid");
        check(!RegionCodec.isValidVersion(5), "version 5 invalid");
        check(!RegionCodec.isValidVersion(127), "version 127 (custom) invalid");
        check(!RegionCodec.isValidVersion(129), "version 129 invalid");
        checkThrows(IOException.class, () -> RegionCodec.decompress(127, new byte[]{1, 2, 3}, 0, 3),
                "decompress custom throws");
        checkThrows(IOException.class, () -> RegionCodec.compress(127, new byte[]{1, 2, 3}, 0, 3, 4),
                "compress custom throws");
        checkThrows(IllegalArgumentException.class, () -> RegionCodec.compress(2, new byte[]{1}, 0, 1, -2),
                "level -2 throws");
        checkThrows(IllegalArgumentException.class, () -> RegionCodec.compress(2, new byte[]{1}, 0, 1, 13),
                "level 13 throws");
    }

    private static void testByteSlice() {
        byte[] backing = {10, 20, 30, 40, 50};
        ByteSlice slice = new ByteSlice(backing, 1, 3);
        byte[] copy = slice.toByteArray();
        checkBytes(new byte[]{20, 30, 40}, copy, "slice copy");
        copy[0] = 99;
        check(backing[1] == 20, "toByteArray must return independent copy");
        ByteSlice empty = new ByteSlice(backing, 2, 0);
        check(empty.toByteArray().length == 0, "empty slice");
        checkThrows(IndexOutOfBoundsException.class, () -> new ByteSlice(backing, 4, 3), "oob slice throws");
    }

    private static void testZlibRoundTripAllLevels() throws Exception {
        byte[] payload = makeChunkLikePayload(128 * 1024);
        int[] levels = {-1, 0, 1, 4, 6, 9, 12};
        for (int level : levels) {
            ByteSlice compressed = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, payload, 0, payload.length, level);
            ByteSlice decompressed = RegionCodec.decompress(
                    RegionCodec.VERSION_DEFLATE, compressed.data(), compressed.offset(), compressed.length());
            checkBytes(payload, decompressed.toByteArray(), "zlib round-trip level=" + level);

            // Also verify JDK InflaterInputStream accepts libdeflate output verbatim.
            byte[] jdkInflated = readAll(new InflaterInputStream(
                    new ByteArrayInputStream(compressed.data(), compressed.offset(), compressed.length())));
            checkBytes(payload, jdkInflated, "JDK inflate of level=" + level);
        }
    }

    private static void testZlibJdkCrossCompatAndLarge() throws Exception {
        // > 1 MiB payload compressed with JDK default (-1) and decompressed with libdeflate (and vice versa).
        byte[] large = makeChunkLikePayload(1_500_000);
        ByteSlice jdkComp = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, large, 0, large.length, -1);
        ByteSlice fastDec = RegionCodec.decompress(
                RegionCodec.VERSION_DEFLATE, jdkComp.data(), jdkComp.offset(), jdkComp.length());
        checkBytes(large, fastDec.toByteArray(), "large JDK->libdeflate");

        ByteSlice fastComp = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, large, 0, large.length, 4);
        byte[] jdkDec = readAll(new InflaterInputStream(
                new ByteArrayInputStream(fastComp.data(), fastComp.offset(), fastComp.length())));
        checkBytes(large, jdkDec, "large libdeflate->JDK");

        // > 8 MiB payload exercises temporary confined Arena path in RegionCodec.
        byte[] huge = makeChunkLikePayload(9 * 1024 * 1024);
        ByteSlice hugeComp = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, huge, 0, huge.length, 1);
        ByteSlice hugeDec = RegionCodec.decompress(
                RegionCodec.VERSION_DEFLATE, hugeComp.data(), hugeComp.offset(), hugeComp.length());
        checkBytes(huge, hugeDec.toByteArray(), "9 MiB payload round-trip");
    }

    private static void testZlibIncompressibleAndEmpty() throws Exception {
        byte[] randomData = new byte[1_200_000];
        new Random(42L).nextBytes(randomData);
        for (int level : new int[]{-1, 1, 4, 6}) {
            ByteSlice comp = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, randomData, 0, randomData.length, level);
            check(comp.length() >= randomData.length, "incompressible expands slightly");
            ByteSlice dec = RegionCodec.decompress(
                    RegionCodec.VERSION_DEFLATE, comp.data(), comp.offset(), comp.length());
            checkBytes(randomData, dec.toByteArray(), "incompressible round-trip level=" + level);
        }

        byte[] empty = new byte[0];
        for (int level : new int[]{-1, 1, 4, 6}) {
            ByteSlice comp = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, empty, 0, 0, level);
            ByteSlice dec = RegionCodec.decompress(
                    RegionCodec.VERSION_DEFLATE, comp.data(), comp.offset(), comp.length());
            check(dec.length() == 0, "empty zlib round-trip level=" + level);
            ByteSlice decScratch = RegionCodec.decompressScratch(
                    RegionCodec.VERSION_DEFLATE, comp.data(), comp.offset(), comp.length());
            check(decScratch.length() == 0, "empty zlib scratch round-trip level=" + level);
        }
    }

    private static void testZlibCorruptThrows() {
        byte[] garbage = {0x78, (byte) 0x9C, 0x01, 0x02, 0x03, 0x04};
        checkThrows(IOException.class,
                () -> RegionCodec.decompress(RegionCodec.VERSION_DEFLATE, garbage, 0, garbage.length),
                "corrupt zlib throws");
        checkThrows(IOException.class,
                () -> RegionCodec.decompress(RegionCodec.VERSION_DEFLATE, new byte[0], 0, 0),
                "empty input zlib throws");
        checkThrows(IOException.class,
                () -> RegionCodec.decompressGzip(new byte[0]),
                "empty input gzip throws");
    }

    private static void testZlibHighExpansionRatio() throws Exception {
        // 512 KiB of zeros compresses to ~500 bytes, forcing multiple LIBDEFLATE_INSUFFICIENT_SPACE doublings.
        byte[] zeros = new byte[512 * 1024];
        ByteSlice comp = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, zeros, 0, zeros.length, 6);
        check(comp.length() < 4096, "zeros should compress tightly");
        ByteSlice dec = RegionCodec.decompress(
                RegionCodec.VERSION_DEFLATE, comp.data(), comp.offset(), comp.length());
        checkBytes(zeros, dec.toByteArray(), "high expansion zlib");
        ByteSlice decScratch = RegionCodec.decompressScratch(
                RegionCodec.VERSION_DEFLATE, comp.data(), comp.offset(), comp.length());
        checkBytes(zeros, decScratch.toByteArray(), "high expansion zlib scratch");
    }

    private static void testGzipSingleAndMultiMember() throws Exception {
        byte[] partA = makeChunkLikePayload(32 * 1024);
        byte[] partB = "second-gzip-member-payload-0123456789".repeat(200).getBytes();

        for (int level : new int[]{-1, 1, 4, 6}) {
            byte[] gz = RegionCodec.compressGzip(partA, level);
            byte[] out = RegionCodec.decompressGzip(gz);
            checkBytes(partA, out, "single-member gzip level=" + level);

            ByteSlice decChunk = RegionCodec.decompress(RegionCodec.VERSION_GZIP, gz, 0, gz.length);
            checkBytes(partA, decChunk.toByteArray(), "single-member gzip via chunk API level=" + level);
        }

        // Empty gzip round-trip.
        byte[] emptyGz = RegionCodec.compressGzip(new byte[0], 4);
        check(RegionCodec.decompressGzip(emptyGz).length == 0, "empty gzip");

        // Multi-member gzip concatenation: libdeflate_gzip_decompress_ex must detect trailing member and fall back.
        byte[] gzA = gzipJdk(partA);
        byte[] gzB = gzipJdk(partB);
        byte[] multi = new byte[gzA.length + gzB.length];
        System.arraycopy(gzA, 0, multi, 0, gzA.length);
        System.arraycopy(gzB, 0, multi, gzA.length, gzB.length);

        byte[] expected = new byte[partA.length + partB.length];
        System.arraycopy(partA, 0, expected, 0, partA.length);
        System.arraycopy(partB, 0, expected, partA.length, partB.length);

        byte[] actual = RegionCodec.decompressGzip(multi);
        checkBytes(expected, actual, "multi-member gzip fallback");

        ByteSlice actualScratch = RegionCodec.decompressScratch(RegionCodec.VERSION_GZIP, multi, 0, multi.length);
        checkBytes(expected, actualScratch.toByteArray(), "multi-member gzip scratch fallback");
    }

    private static void testNoneZeroCopy() throws Exception {
        byte[] raw = {1, 2, 3, 4, 5, 6, 7};
        ByteSlice comp = RegionCodec.compress(RegionCodec.VERSION_NONE, raw, 2, 4, 4);
        check(comp.data() == raw && comp.offset() == 2 && comp.length() == 4, "compress NONE is zero copy");
        ByteSlice dec = RegionCodec.decompress(RegionCodec.VERSION_NONE, raw, 2, 4);
        check(dec.data() == raw && dec.offset() == 2 && dec.length() == 4, "decompress NONE is zero copy");
        ByteSlice scratch = RegionCodec.decompressScratch(RegionCodec.VERSION_NONE, raw, 2, 4);
        check(scratch.data() == raw && scratch.offset() == 2 && scratch.length() == 4, "scratch NONE is zero copy");
    }

    private static void testLz4RoundTripAndCompat() throws Exception {
        byte[] payload = makeChunkLikePayload(200_000); // > 64 KiB -> spans multiple LZ4 blocks.
        ByteSlice comp = RegionCodec.compress(RegionCodec.VERSION_LZ4, payload, 0, payload.length, 4);

        // Verify vanilla RegionFileVersion's LZ4BlockInputStream reads our compressed output verbatim.
        byte[] viaVanilla = readAll(LZ4BlockInputStream.newBuilder().build(
                new ByteArrayInputStream(comp.data(), comp.offset(), comp.length())));
        checkBytes(payload, viaVanilla, "vanilla LZ4BlockInputStream reads our LZ4");

        // Verify our decoder reads vanilla LZ4BlockOutputStream output verbatim.
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (LZ4BlockOutputStream out = new LZ4BlockOutputStream(baos)) {
            out.write(payload);
        }
        byte[] vanillaLz4 = baos.toByteArray();
        ByteSlice dec = RegionCodec.decompress(RegionCodec.VERSION_LZ4, vanillaLz4, 0, vanillaLz4.length);
        checkBytes(payload, dec.toByteArray(), "our LZ4 decoder reads vanilla LZ4");

        ByteSlice decScratch = RegionCodec.decompressScratch(RegionCodec.VERSION_LZ4, vanillaLz4, 0, vanillaLz4.length);
        checkBytes(payload, decScratch.toByteArray(), "our LZ4 scratch decoder reads vanilla LZ4");

        // Empty payload LZ4 round-trip.
        ByteSlice emptyComp = RegionCodec.compress(RegionCodec.VERSION_LZ4, new byte[0], 0, 0, 4);
        ByteSlice emptyDec = RegionCodec.decompress(
                RegionCodec.VERSION_LZ4, emptyComp.data(), emptyComp.offset(), emptyComp.length());
        check(emptyDec.length() == 0, "empty LZ4 round-trip");
    }

    private static void testDecompressOwnedVsScratch() throws Exception {
        byte[] a = makeChunkLikePayload(16 * 1024);
        byte[] b = "different-chunk-data-xyz".repeat(1000).getBytes();
        ByteSlice ca = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, a, 0, a.length, 4);
        ByteSlice cb = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, b, 0, b.length, 4);

        // Owned slices remain valid concurrently.
        ByteSlice da = RegionCodec.decompress(RegionCodec.VERSION_DEFLATE, ca.data(), ca.offset(), ca.length());
        ByteSlice db = RegionCodec.decompress(RegionCodec.VERSION_DEFLATE, cb.data(), cb.offset(), cb.length());
        check(da.data() != db.data(), "owned decompress buffers are distinct");
        checkBytes(a, da.toByteArray(), "owned da intact after db");
        checkBytes(b, db.toByteArray(), "owned db intact");

        // Compressed slices remain valid concurrently.
        check(ca.data() != cb.data(), "compressed buffers are distinct");
        checkBytes(a, RegionCodec.decompress(RegionCodec.VERSION_DEFLATE, ca.data(), ca.offset(), ca.length()).toByteArray(),
                "ca intact after cb");

        // Scratch reuses backing array across calls on same thread.
        ByteSlice sa = RegionCodec.decompressScratch(RegionCodec.VERSION_DEFLATE, ca.data(), ca.offset(), ca.length());
        checkBytes(a, sa.toByteArray(), "scratch sa immediate read");
        ByteSlice sb = RegionCodec.decompressScratch(RegionCodec.VERSION_DEFLATE, cb.data(), cb.offset(), cb.length());
        checkBytes(b, sb.toByteArray(), "scratch sb immediate read");
        check(sa.data() == sb.data(), "scratch buffer reused on same thread");
    }

    private static void testMultithreadedCodec() throws Exception {
        byte[] payload = makeChunkLikePayload(64 * 1024);
        int tasks = 16;
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int t = 0; t < tasks; t++) {
                final int level = (t % 2 == 0) ? 4 : 1;
                futures.add(pool.submit((Callable<Boolean>) () -> {
                    for (int i = 0; i < 10; i++) {
                        ByteSlice comp = RegionCodec.compress(
                                RegionCodec.VERSION_DEFLATE, payload, 0, payload.length, level);
                        ByteSlice dec = RegionCodec.decompress(
                                RegionCodec.VERSION_DEFLATE, comp.data(), comp.offset(), comp.length());
                        if (!Arrays.equals(payload, dec.toByteArray())) {
                            return false;
                        }
                    }
                    return true;
                }));
            }
            for (Future<Boolean> f : futures) {
                check(Boolean.TRUE.equals(f.get()), "multithreaded libdeflate round-trip");
            }
        }
    }

    private static void testParseRegionFileNameAndPackKey() {
        check(new McaFile.RegionCoords(0, 0).equals(McaFile.parseRegionFileName("r.0.0.mca")), "r.0.0.mca");
        check(new McaFile.RegionCoords(-12, 345).equals(McaFile.parseRegionFileName("r.-12.345.mca")), "r.-12.345.mca");
        check(McaFile.parseRegionFileName("r.0.0.mca.bak") == null, "extra suffix rejected");
        check(McaFile.parseRegionFileName("c.0.0.mcc") == null, "mcc rejected");
        check(McaFile.parseRegionFileName("r.99999999999999.0.mca") == null, "overflow rejected");
        check(McaFile.parseRegionFileName(null) == null, "null rejected");

        long k1 = McaFile.packChunkKey(-1, -2);
        long k2 = McaFile.packChunkKey(31, 31);
        check(k1 != k2, "distinct keys");
        check((int) k1 == -1 && (int) (k1 >>> 32) == -2, "negative key round-trip");
    }

    private static void testMcaSparseAndPacking() throws Exception {
        Path dir = Files.createTempDirectory("fastdfu-io-sparse");
        try {
            Path mca = dir.resolve("r.0.0.mca");
            byte[] p0 = makeChunkLikePayload(5000);
            byte[] p1 = makeChunkLikePayload(9000);
            ByteSlice c0 = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, p0, 0, p0.length, 4);
            ByteSlice c1 = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, p1, 0, p1.length, 4);

            // Supply in reverse order to verify deterministic slot packing.
            List<McaFile.EncodedChunk> chunks = List.of(
                    new McaFile.EncodedChunk(31, 31, 31, 31, 1700000031, RegionCodec.VERSION_DEFLATE,
                            c1.data(), c1.offset(), c1.length()),
                    new McaFile.EncodedChunk(0, 0, 0, 0, 1700000000, RegionCodec.VERSION_DEFLATE,
                            c0.data(), c0.offset(), c0.length()));
            McaFile.writeAll(mca, 0, 0, chunks, Set.of());

            long fileSize = Files.size(mca);
            check(fileSize % McaFile.SECTOR_BYTES == 0, "file size multiple of 4096");
            int s0 = (5 + c0.length() + 4095) / 4096;
            int s1 = (5 + c1.length() + 4095) / 4096;
            check(fileSize == (2L + s0 + s1) * 4096L, "contiguous zero-gap packing");

            byte[] raw = Files.readAllBytes(mca);
            int off0 = readIntBE(raw, 0);
            int off31 = readIntBE(raw, (31 + 31 * 32) * 4);
            check((off0 >>> 8) == 2 && (off0 & 0xFF) == s0, "chunk (0,0) packed at sector 2");
            check((off31 >>> 8) == 2 + s0 && (off31 & 0xFF) == s1, "chunk (31,31) immediately follows (0,0)");

            McaFile read = McaFile.read(mca, 0, 0);
            check(read.hasAnyChunk() && read.presentChunks().size() == 2, "2 chunks read");
            check(read.rawTimestamps()[0] == 1700000000, "ts (0,0) preserved");
            check(read.rawTimestamps()[31 + 31 * 32] == 1700000031, "ts (31,31) preserved");

            McaFile.ChunkSlot slot0 = read.presentChunks().get(0);
            McaFile.ChunkSlot slot1 = read.presentChunks().get(1);
            check(slot0.localX() == 0 && slot0.localZ() == 0 && !slot0.external(), "slot 0 order");
            check(slot1.localX() == 31 && slot1.localZ() == 31 && !slot1.external(), "slot 1 order");
            checkBytes(p0, RegionCodec.decompress(
                    slot0.versionId(), slot0.payload(), slot0.payloadOffset(), slot0.payloadLength()).toByteArray(),
                    "slot 0 payload");
            checkBytes(p1, RegionCodec.decompress(
                    slot1.versionId(), slot1.payload(), slot1.payloadOffset(), slot1.payloadLength()).toByteArray(),
                    "slot 1 payload");
        } finally {
            deleteRecursively(dir);
        }
    }

    private static void testMcaExternalMccLifecycle() throws Exception {
        Path dir = Files.createTempDirectory("fastdfu-io-mcc");
        try {
            Path mca = dir.resolve("r.-1.2.mca");
            int cx = -1 * 32 + 5; // -27
            int cz = 2 * 32 + 7;  // 71

            // Incompressible > 1,044,480 B triggers external .mcc storage (version NONE guarantees exact size).
            byte[] huge = new byte[McaFile.EXTERNAL_THRESHOLD_BYTES]; // 5 + huge > threshold
            new Random(99L).nextBytes(huge);
            McaFile.EncodedChunk extChunk = new McaFile.EncodedChunk(
                    5, 7, cx, cz, 12345, RegionCodec.VERSION_NONE, huge, 0, huge.length);
            check(extChunk.isExternal(), "chunk exceeds external threshold");

            // Also verify exact boundary: 5 + len == EXTERNAL_THRESHOLD_BYTES is NOT external.
            byte[] boundary = new byte[McaFile.EXTERNAL_THRESHOLD_BYTES - 5];
            McaFile.EncodedChunk internalBoundary = new McaFile.EncodedChunk(
                    0, 0, -32, 64, 111, RegionCodec.VERSION_NONE, boundary, 0, boundary.length);
            check(!internalBoundary.isExternal(), "exact 255-sector boundary stays internal");

            McaFile.writeAll(mca, -1, 2, List.of(extChunk, internalBoundary), Set.of());
            Path mcc = dir.resolve("c." + cx + "." + cz + ".mcc");
            check(Files.isRegularFile(mcc), ".mcc file created");
            checkBytes(huge, Files.readAllBytes(mcc), ".mcc contains raw payload without 5-byte header");

            byte[] rawMca = Files.readAllBytes(mca);
            int slotOffset = readIntBE(rawMca, (5 + 7 * 32) * 4);
            int stubPos = (slotOffset >>> 8) * 4096;
            check((slotOffset & 0xFF) == 1, "external stub is 1 sector");
            check(readIntBE(rawMca, stubPos) == 1, "external stub declaredLen == 1");
            check((rawMca[stubPos + 4] & 0xFF) == (RegionCodec.VERSION_NONE | 0x80), "external flag set");

            McaFile read = McaFile.read(mca, -1, 2);
            check(read.presentChunks().size() == 2, "both boundary and external chunk read");
            McaFile.ChunkSlot rExt = read.presentChunks().get(1);
            check(rExt.external() && rExt.chunkX() == cx && rExt.chunkZ() == cz
                    && rExt.versionId() == RegionCodec.VERSION_NONE, "external metadata");
            checkBytes(huge, Arrays.copyOfRange(rExt.payload(), rExt.payloadOffset(),
                    rExt.payloadOffset() + rExt.payloadLength()), "external payload read");

            // Shrink chunk back below threshold: stale .mcc must be deleted even without extraDeleteMccChunkKeys.
            byte[] small = "shrunk".getBytes();
            McaFile.EncodedChunk shrunk = new McaFile.EncodedChunk(
                    5, 7, cx, cz, 22222, RegionCodec.VERSION_NONE, small, 0, small.length);
            check(!shrunk.isExternal(), "shrunk chunk is internal");
            McaFile.writeAll(mca, -1, 2, List.of(shrunk), Set.of());
            check(!Files.exists(mcc), "stale .mcc deleted after shrink");

            McaFile read2 = McaFile.read(mca, -1, 2);
            check(read2.presentChunks().size() == 1 && !read2.presentChunks().get(0).external(), "reads back internal");
            checkBytes(small, Arrays.copyOfRange(
                    read2.presentChunks().get(0).payload(),
                    read2.presentChunks().get(0).payloadOffset(),
                    read2.presentChunks().get(0).payloadOffset() + read2.presentChunks().get(0).payloadLength()),
                    "shrunk payload");
        } finally {
            deleteRecursively(dir);
        }
    }

    private static void testMcaExtraDeleteMcc() throws Exception {
        Path dir = Files.createTempDirectory("fastdfu-io-extra-del");
        try {
            Path mca = dir.resolve("r.0.0.mca");
            Path orphanMcc = dir.resolve("c.3.4.mcc");
            Files.write(orphanMcc, new byte[]{1, 2, 3});
            byte[] payload = new byte[]{9, 8, 7};
            McaFile.EncodedChunk c = new McaFile.EncodedChunk(
                    0, 0, 0, 0, 10, RegionCodec.VERSION_NONE, payload, 0, payload.length);
            McaFile.writeAll(mca, 0, 0, List.of(c), Set.of(McaFile.packChunkKey(3, 4)));
            check(!Files.exists(orphanMcc), "extraDeleteMccChunkKeys deleted orphan .mcc");
        } finally {
            deleteRecursively(dir);
        }
    }

    private static void testMcaInvalidHeaderEntriesAndTruncated() throws Exception {
        Path dir = Files.createTempDirectory("fastdfu-io-invalid");
        try {
            // Truncated file (< 8192 B).
            Path trunc = dir.resolve("r.0.0.mca");
            Files.write(trunc, new byte[500]);
            McaFile truncRead = McaFile.read(trunc, 0, 0);
            check(!truncRead.hasAnyChunk(), "truncated file has 0 chunks");

            // Craft .mca with 1 valid chunk at (2, 1) plus several invalid entries.
            Path mca = dir.resolve("r.0.1.mca");
            byte[] raw = new byte[7 * 4096];
            ByteBuffer buf = ByteBuffer.wrap(raw);
            buf.putInt(0 * 4, (1 << 8) | 1); // sector < 2 (overlaps header)
            buf.putInt(1 * 4, (2 << 8) | 0); // numSectors == 0
            buf.putInt(2 * 4, (99 << 8) | 1); // sector out of bounds
            buf.putInt(3 * 4, (2 << 8) | 1); // version 127 (custom)
            buf.putInt(2 * 4096, 2);
            buf.put(2 * 4096 + 4, (byte) 127);
            buf.putInt(4 * 4, (3 << 8) | 1); // declaredLen == 0
            buf.putInt(3 * 4096, 0);
            buf.put(3 * 4096 + 4, (byte) RegionCodec.VERSION_DEFLATE);
            buf.putInt(5 * 4, (4 << 8) | 1); // external missing .mcc
            buf.putInt(4 * 4096, 1);
            buf.put(4 * 4096 + 4, (byte) (RegionCodec.VERSION_DEFLATE | 0x80));
            buf.putInt(6 * 4, (5 << 8) | 1); // declaredLen - 1 > numSectors * 4096
            buf.putInt(5 * 4096, 4098);
            buf.put(5 * 4096 + 4, (byte) RegionCodec.VERSION_NONE);

            int validIdx = 2 + 1 * 32;
            buf.putInt(validIdx * 4, (6 << 8) | 1);
            buf.putInt(4096 + validIdx * 4, 777);
            byte[] validPayload = {42, 43, 44, 45};
            buf.putInt(6 * 4096, validPayload.length + 1);
            buf.put(6 * 4096 + 4, (byte) RegionCodec.VERSION_NONE);
            System.arraycopy(validPayload, 0, raw, 6 * 4096 + 5, validPayload.length);
            Files.write(mca, raw);

            McaFile read = McaFile.read(mca, 0, 1);
            check(read.presentChunks().size() == 1, "only 1 valid chunk returned, got " + read.presentChunks().size());
            McaFile.ChunkSlot s = read.presentChunks().get(0);
            check(s.localX() == 2 && s.localZ() == 1 && s.chunkX() == 2 && s.chunkZ() == 33 && s.timestamp() == 777,
                    "valid chunk coordinates and timestamp");
            checkBytes(validPayload, Arrays.copyOfRange(s.payload(), s.payloadOffset(),
                    s.payloadOffset() + s.payloadLength()), "valid chunk payload");
        } finally {
            deleteRecursively(dir);
        }
    }

    private static void testMcaZeroChunkSkip() throws Exception {
        Path dir = Files.createTempDirectory("fastdfu-io-empty");
        try {
            Path target = dir.resolve("nested/r.0.0.mca");
            McaFile.writeAll(target, 0, 0, List.of(), Set.of());
            check(!Files.exists(target), "writeAll with empty chunks does nothing");
            check(!Files.exists(dir.resolve("nested")), "writeAll with empty chunks creates no dir");
        } finally {
            deleteRecursively(dir);
        }
    }

    private static void testMcaAllCompressionVersionsAndNegativeCoords() throws Exception {
        Path dir = Files.createTempDirectory("fastdfu-io-vers");
        try {
            Path mca = dir.resolve("r.-3.-4.mca");
            byte[] raw = makeChunkLikePayload(20_000);
            ByteSlice gz = RegionCodec.compress(RegionCodec.VERSION_GZIP, raw, 0, raw.length, 4);
            ByteSlice zl = RegionCodec.compress(RegionCodec.VERSION_DEFLATE, raw, 0, raw.length, 4);
            ByteSlice no = RegionCodec.compress(RegionCodec.VERSION_NONE, raw, 0, raw.length, 4);
            ByteSlice l4 = RegionCodec.compress(RegionCodec.VERSION_LZ4, raw, 0, raw.length, 4);

            List<McaFile.EncodedChunk> list = List.of(
                    new McaFile.EncodedChunk(0, 0, -96, -128, 1, RegionCodec.VERSION_GZIP, gz.data(), gz.offset(), gz.length()),
                    new McaFile.EncodedChunk(0, 1, -96, -127, 2, RegionCodec.VERSION_DEFLATE, zl.data(), zl.offset(), zl.length()),
                    new McaFile.EncodedChunk(0, 2, -96, -126, 3, RegionCodec.VERSION_NONE, no.data(), no.offset(), no.length()),
                    new McaFile.EncodedChunk(0, 3, -96, -125, 4, RegionCodec.VERSION_LZ4, l4.data(), l4.offset(), l4.length()));
            McaFile.writeAll(mca, -3, -4, list, Set.of());

            McaFile read = McaFile.read(mca, -3, -4);
            check(read.presentChunks().size() == 4, "4 chunks across versions 1..4");
            for (int i = 0; i < 4; i++) {
                McaFile.ChunkSlot s = read.presentChunks().get(i);
                check(s.versionId() == i + 1, "versionId matches " + (i + 1));
                ByteSlice dec = RegionCodec.decompress(s.versionId(), s.payload(), s.payloadOffset(), s.payloadLength());
                checkBytes(raw, dec.toByteArray(), "mca round-trip version=" + (i + 1));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    private static void testSlicedInputOffsets() throws Exception {
        byte[] payload = makeChunkLikePayload(8192);
        byte[] padded = new byte[payload.length + 17];
        Arrays.fill(padded, (byte) 0x5A);
        System.arraycopy(payload, 0, padded, 7, payload.length);

        for (int ver : new int[]{1, 2, 3, 4}) {
            ByteSlice comp = RegionCodec.compress(ver, padded, 7, payload.length, 4);
            byte[] compPadded = new byte[comp.length() + 13];
            Arrays.fill(compPadded, (byte) 0xA5);
            System.arraycopy(comp.data(), comp.offset(), compPadded, 5, comp.length());
            ByteSlice dec = RegionCodec.decompress(ver, compPadded, 5, comp.length());
            checkBytes(payload, dec.toByteArray(), "offset slice round-trip ver=" + ver);
        }
    }

    private static byte[] makeChunkLikePayload(int size) {
        byte[] out = new byte[size];
        byte[] template = ("{\"Name\":\"minecraft:deepslate\",\"Properties\":{\"axis\":\"y\"},"
                + "\"BlockLight\":[0,1,2,3,4,5,6,7],\"SkyLight\":[15,15,15,14]}").getBytes();
        for (int i = 0; i < size; i++) {
            out[i] = (byte) (template[i % template.length] ^ ((i >>> 10) & 0x0F));
        }
        return out;
    }

    private static byte[] gzipJdk(byte[] src) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(baos)) {
            out.write(src);
        }
        return baos.toByteArray();
    }

    private static byte[] readAll(java.io.InputStream in) throws IOException {
        try (in) {
            return in.readAllBytes();
        }
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        }
    }

    private static void check(boolean cond, String message) {
        if (!cond) {
            throw new AssertionError("Check failed: " + message);
        }
    }

    private static void checkBytes(byte[] expected, byte[] actual, String message) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError("Byte mismatch (" + message + "): expected len="
                    + expected.length + ", actual len=" + actual.length);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void checkThrows(Class<? extends Throwable> expectedType, ThrowingRunnable action, String message) {
        try {
            action.run();
        } catch (Throwable t) {
            if (expectedType.isInstance(t)) {
                return;
            }
            throw new AssertionError(message + ": expected " + expectedType.getSimpleName() + " but got " + t, t);
        }
        throw new AssertionError(message + ": expected " + expectedType.getSimpleName() + " but nothing was thrown");
    }
}
