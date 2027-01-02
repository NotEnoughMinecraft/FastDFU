package net.notenoughminecraft.fastdfu.io;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * High-speed sequential reader and zero-fragmentation atomic writer for Minecraft {@code .mca}
 * region files and external {@code c.<cx>.<cz>.mcc} chunk files (no {@code DSYNC}).
 */
public final class McaFile {
    public static final int SECTOR_BYTES = 4096;
    public static final int HEADER_BYTES = 8192;
    public static final int EXTERNAL_THRESHOLD_BYTES = 255 * SECTOR_BYTES;

    private static final int CHUNKS_PER_SIDE = 32;
    private static final int CHUNKS_PER_REGION = CHUNKS_PER_SIDE * CHUNKS_PER_SIDE;
    private static final int MAX_SECTOR_NUMBER = 0x00FF_FFFF;
    private static final int WRITE_BUFFER_BYTES = 256 * 1024;
    private static final int EXTERNAL_FLAG = 0x80;

    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("^r\\.(-?[0-9]+)\\.(-?[0-9]+)\\.mca$");
    private static final byte[] ZERO_SECTOR = new byte[SECTOR_BYTES];
    // 256 KiB stays below G1's minimum 512 KiB humongous object threshold (1 MiB regions).
    private static final ThreadLocal<byte[]> WRITE_BUFFER =
            ThreadLocal.withInitial(() -> new byte[WRITE_BUFFER_BYTES]);

    private final int rx;
    private final int rz;
    private final List<ChunkSlot> presentChunks;
    private final int[] rawTimestamps;
    private final Set<Long> previousExternalKeys;

    private McaFile(
            int rx,
            int rz,
            List<ChunkSlot> presentChunks,
            int[] rawTimestamps,
            Set<Long> previousExternalKeys) {
        this.rx = rx;
        this.rz = rz;
        this.presentChunks = presentChunks;
        this.rawTimestamps = rawTimestamps;
        this.previousExternalKeys = previousExternalKeys;
    }

    public record RegionCoords(int rx, int rz) {
    }

    public record ChunkSlot(
            int localX,
            int localZ,
            int chunkX,
            int chunkZ,
            int timestamp,
            int versionId,
            boolean external,
            byte[] payload,
            int payloadOffset,
            int payloadLength) {
        public ChunkSlot {
            Objects.requireNonNull(payload, "payload");
            Objects.checkFromIndexSize(payloadOffset, payloadLength, payload.length);
        }
    }

    public record EncodedChunk(
            int localX,
            int localZ,
            int chunkX,
            int chunkZ,
            int timestamp,
            int versionId,
            byte[] payload,
            int payloadOffset,
            int payloadLength) {
        public EncodedChunk {
            Objects.requireNonNull(payload, "payload");
            Objects.checkFromIndexSize(payloadOffset, payloadLength, payload.length);
        }

        /**
         * Returns {@code true} iff {@code 5 + payloadLength > EXTERNAL_THRESHOLD_BYTES} (matching
         * vanilla {@code sizeToSectors(5 + payloadLength) >= 256}).
         */
        public boolean isExternal() {
            return 5L + payloadLength > EXTERNAL_THRESHOLD_BYTES;
        }
    }

    public int rx() {
        return rx;
    }

    public int rz() {
        return rz;
    }

    public List<ChunkSlot> presentChunks() {
        return presentChunks;
    }

    /**
     * Returns the raw 1024-entry big-endian header timestamps indexed by {@code localX + localZ * 32}.
     */
    public int[] rawTimestamps() {
        return rawTimestamps;
    }

    public boolean hasAnyChunk() {
        return !presentChunks.isEmpty();
    }

    /**
     * Returns an unmodifiable (never-{@code null}) set of packed chunk keys that had 1-sector
     * external stubs in the region header read from disk. Pass this to the 6-argument
     * {@link #writeAll(Path, int, int, List, Set, Set)} overload to avoid re-reading the file.
     */
    public Set<Long> previousExternalKeys() {
        return previousExternalKeys;
    }

    /**
     * Parses a region filename matching {@code ^r\.(-?[0-9]+)\.(-?[0-9]+)\.mca$}.
     *
     * @return parsed coordinates, or {@code null} if the name does not match or coordinates overflow {@code int}
     */
    public static RegionCoords parseRegionFileName(String fileName) {
        if (fileName == null) {
            return null;
        }
        Matcher matcher = REGION_FILE_PATTERN.matcher(fileName);
        if (!matcher.matches()) {
            return null;
        }
        try {
            return new RegionCoords(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Packs chunk coordinates into a single {@code long} matching Minecraft's {@code ChunkPos.asLong}.
     */
    public static long packChunkKey(int chunkX, int chunkZ) {
        return (chunkX & 0xFFFFFFFFL) | ((chunkZ & 0xFFFFFFFFL) << 32);
    }

    /**
     * Reads an {@code .mca} region file in a single sequential read (without {@code DSYNC}),
     * validating the header and chunk slots identically to vanilla {@code RegionFile.doesChunkExist}.
     *
     * <p>Internal chunk payloads are zero-copy slices into the single raw file buffer. External
     * chunks read their raw bytes from sibling {@code c.<chunkX>.<chunkZ>.mcc} files.
     * Iteration order is {@code localX = 0..31} outer, {@code localZ = 0..31} inner.
     */
    public static McaFile read(Path mcaPath, int rx, int rz) throws IOException {
        Objects.requireNonNull(mcaPath, "mcaPath");
        byte[] raw = readAllBytesSequential(mcaPath);
        int fileSize = raw.length;
        int[] timestamps = new int[CHUNKS_PER_REGION];

        if (fileSize >= HEADER_BYTES) {
            for (int i = 0; i < CHUNKS_PER_REGION; i++) {
                timestamps[i] = readIntBE(raw, SECTOR_BYTES + i * 4);
            }
            Path dir = mcaPath.toAbsolutePath().getParent();
            List<ChunkSlot> present = new ArrayList<>();
            Set<Long> prevExternalKeys = null;
            int baseChunkX = rx * CHUNKS_PER_SIDE;
            int baseChunkZ = rz * CHUNKS_PER_SIDE;

            for (int localX = 0; localX < CHUNKS_PER_SIDE; localX++) {
                for (int localZ = 0; localZ < CHUNKS_PER_SIDE; localZ++) {
                    int idx = localX + localZ * CHUNKS_PER_SIDE;
                    int entry = readIntBE(raw, idx * 4);
                    if (entry == 0) {
                        continue;
                    }
                    int sector = entry >>> 8;
                    int numSectors = entry & 0xFF;
                    long byteOffsetLong = (long) sector * SECTOR_BYTES;
                    if (sector < 2 || numSectors == 0 || byteOffsetLong > fileSize) {
                        continue;
                    }
                    if (byteOffsetLong + 5L > fileSize) {
                        continue;
                    }
                    int byteOffset = (int) byteOffsetLong;
                    int declaredLen = readIntBE(raw, byteOffset);
                    int versionByte = raw[byteOffset + 4] & 0xFF;
                    int chunkX = baseChunkX + localX;
                    int chunkZ = baseChunkZ + localZ;

                    if ((versionByte & EXTERNAL_FLAG) != 0) {
                        if (numSectors == 1) {
                            if (prevExternalKeys == null) {
                                prevExternalKeys = new HashSet<>();
                            }
                            prevExternalKeys.add(packChunkKey(chunkX, chunkZ));
                        }
                        int versionId = versionByte & 0x7F;
                        if (!RegionCodec.isValidVersion(versionId) || dir == null) {
                            continue;
                        }
                        Path mccPath = externalChunkPath(dir, chunkX, chunkZ);
                        if (!Files.isRegularFile(mccPath)) {
                            continue;
                        }
                        byte[] mccBytes = readAllBytesSequential(mccPath);
                        present.add(new ChunkSlot(
                                localX, localZ, chunkX, chunkZ,
                                timestamps[idx], versionId, true,
                                mccBytes, 0, mccBytes.length));
                    } else {
                        if (!RegionCodec.isValidVersion(versionByte) || declaredLen == 0) {
                            continue;
                        }
                        int payloadLen = declaredLen - 1;
                        long maxSectorBytes = (long) numSectors * SECTOR_BYTES;
                        if (payloadLen < 0 || payloadLen > maxSectorBytes) {
                            continue;
                        }
                        if (byteOffsetLong + 5L + payloadLen > fileSize) {
                            continue;
                        }
                        present.add(new ChunkSlot(
                                localX, localZ, chunkX, chunkZ,
                                timestamps[idx], versionByte, false,
                                raw, byteOffset + 5, payloadLen));
                    }
                }
            }
            Set<Long> immutablePrevExt = prevExternalKeys == null
                    ? Set.of()
                    : Collections.unmodifiableSet(prevExternalKeys);
            return new McaFile(rx, rz, Collections.unmodifiableList(present), timestamps, immutablePrevExt);
        }

        // Truncated header (< 8192 bytes): no sector >= 2 can satisfy sector * 4096 <= fileSize.
        for (int i = 0; i < CHUNKS_PER_REGION; i++) {
            int tsOffset = SECTOR_BYTES + i * 4;
            if (tsOffset + 4 <= fileSize) {
                timestamps[i] = readIntBE(raw, tsOffset);
            }
        }
        return new McaFile(rx, rz, List.of(), timestamps, Set.of());
    }

    /**
     * Packs all non-external chunks contiguously starting at sector 2 (zero gaps, exact 4 KiB
     * alignment), writes external chunks atomically to sibling {@code c.<cx>.<cz>.mcc} files,
     * writes the complete {@code .mca} atomically via temp file + move (no {@code DSYNC}), and
     * removes stale {@code .mcc} files for chunks that shrunk below threshold or appear in
     * {@code extraDeleteMccChunkKeys}.
     *
     * <p>If {@code chunks} is empty, does nothing.
     */
    public static void writeAll(
            Path mcaPath,
            int rx,
            int rz,
            List<EncodedChunk> chunks,
            Set<Long> extraDeleteMccChunkKeys) throws IOException {
        writeAll(mcaPath, rx, rz, chunks, extraDeleteMccChunkKeys, null);
    }

    /**
     * Same as {@link #writeAll(Path, int, int, List, Set)}, accepting {@code previousExternalKeys}
     * from {@link McaFile#previousExternalKeys()} to skip re-opening and scanning the existing
     * {@code .mca} file (pass {@code null} when unknown to retain the disk scan fallback).
     *
     * @return number of bytes written to the {@code .mca} file itself (excluding external {@code .mcc} files),
     *         or {@code 0} when {@code chunks} is empty
     */
    public static long writeAll(
            Path mcaPath,
            int rx,
            int rz,
            List<EncodedChunk> chunks,
            Set<Long> extraDeleteMccChunkKeys,
            Set<Long> previousExternalKeys) throws IOException {
        Objects.requireNonNull(mcaPath, "mcaPath");
        if (chunks == null || chunks.isEmpty()) {
            return 0L;
        }

        Path absPath = mcaPath.toAbsolutePath();
        Path parent = absPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        EncodedChunk[] byIndex = new EncodedChunk[CHUNKS_PER_REGION];
        Set<Long> newExternalKeys = null;
        int baseChunkX = rx * CHUNKS_PER_SIDE;
        int baseChunkZ = rz * CHUNKS_PER_SIDE;

        for (EncodedChunk chunk : chunks) {
            Objects.requireNonNull(chunk, "chunk");
            if (chunk.localX() < 0 || chunk.localX() >= CHUNKS_PER_SIDE
                    || chunk.localZ() < 0 || chunk.localZ() >= CHUNKS_PER_SIDE) {
                throw new IllegalArgumentException(
                        "Chunk local coords out of range: (" + chunk.localX() + ", " + chunk.localZ() + ")");
            }
            if (!RegionCodec.isValidVersion(chunk.versionId())) {
                throw new IllegalArgumentException("Unsupported compression versionId: " + chunk.versionId());
            }
            int idx = chunk.localX() + chunk.localZ() * CHUNKS_PER_SIDE;
            if (byIndex[idx] != null) {
                throw new IllegalArgumentException(
                        "Duplicate chunk slot in writeAll: (" + chunk.localX() + ", " + chunk.localZ() + ")");
            }
            byIndex[idx] = chunk;
            if (chunk.isExternal()) {
                if (newExternalKeys == null) {
                    newExternalKeys = new HashSet<>();
                }
                newExternalKeys.add(packChunkKey(chunk.chunkX(), chunk.chunkZ()));
            }
        }

        // Reuse previous external keys from McaFile.read when provided; otherwise scan the existing .mca.
        Set<Long> prevExt = previousExternalKeys != null
                ? previousExternalKeys
                : collectPreviousExternalKeys(absPath, baseChunkX, baseChunkZ);
        Set<Long> staleMccKeys = null;
        if (prevExt != null && !prevExt.isEmpty()) {
            staleMccKeys = new HashSet<>(prevExt);
        }
        if (extraDeleteMccChunkKeys != null && !extraDeleteMccChunkKeys.isEmpty()) {
            if (staleMccKeys == null) {
                staleMccKeys = new HashSet<>(extraDeleteMccChunkKeys);
            } else {
                staleMccKeys.addAll(extraDeleteMccChunkKeys);
            }
        }
        if (staleMccKeys != null && newExternalKeys != null) {
            staleMccKeys.removeAll(newExternalKeys);
        }

        // Compute contiguous sector layout deterministically in header slot order (0..1023).
        int[] offsets = new int[CHUNKS_PER_REGION];
        int[] timestamps = new int[CHUNKS_PER_REGION];
        int nextSector = 2;
        for (int idx = 0; idx < CHUNKS_PER_REGION; idx++) {
            EncodedChunk c = byIndex[idx];
            if (c == null) {
                continue;
            }
            timestamps[idx] = c.timestamp();
            int numSectors;
            if (c.isExternal()) {
                numSectors = 1;
            } else {
                int entryBytes = 5 + c.payloadLength();
                numSectors = (entryBytes + SECTOR_BYTES - 1) / SECTOR_BYTES;
            }
            if (nextSector > MAX_SECTOR_NUMBER) {
                throw new IOException("Region file exceeds 24-bit sector limit: " + absPath);
            }
            offsets[idx] = (nextSector << 8) | numSectors;
            nextSector += numSectors;
        }
        long totalBytesLong = (long) nextSector * SECTOR_BYTES;

        // Write external .mcc payloads first so stubs in the new .mca always reference valid files.
        for (int idx = 0; idx < CHUNKS_PER_REGION; idx++) {
            EncodedChunk c = byIndex[idx];
            if (c != null && c.isExternal()) {
                Path mccPath = externalChunkPath(parent, c.chunkX(), c.chunkZ());
                writeAtomic(mccPath, c.payload(), c.payloadOffset(), c.payloadLength());
            }
        }

        // Write complete .mca atomically via sibling temp file + move (zero DSYNC).
        Path tmpMca = AtomicFiles.siblingTempPath(absPath);
        boolean moved = false;
        try {
            writeChunked(tmpMca, offsets, timestamps, byIndex);
            AtomicFiles.move(tmpMca, absPath, true);
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmpMca);
                } catch (IOException ignored) {
                }
            }
        }

        // Clean up obsolete .mcc files only after the new .mca is safely in place.
        if (staleMccKeys != null && !staleMccKeys.isEmpty() && parent != null) {
            for (long key : staleMccKeys) {
                int cx = (int) key;
                int cz = (int) (key >>> 32);
                Files.deleteIfExists(externalChunkPath(parent, cx, cz));
            }
        }
        return totalBytesLong;
    }

    private static Set<Long> collectPreviousExternalKeys(Path mcaPath, int baseChunkX, int baseChunkZ)
            throws IOException {
        if (!Files.isRegularFile(mcaPath)) {
            return null;
        }
        Set<Long> keys = null;
        try (FileChannel ch = FileChannel.open(mcaPath, StandardOpenOption.READ)) {
            long fileSize = ch.size();
            if (fileSize < HEADER_BYTES) {
                return null;
            }
            byte[] headerOffsets = new byte[SECTOR_BYTES];
            readFully(ch, ByteBuffer.wrap(headerOffsets), 0L);
            ByteBuffer oneByte = ByteBuffer.allocate(1);
            for (int idx = 0; idx < CHUNKS_PER_REGION; idx++) {
                int entry = readIntBE(headerOffsets, idx * 4);
                if (entry == 0) {
                    continue;
                }
                // External chunk stubs always occupy exactly 1 sector.
                if ((entry & 0xFF) != 1) {
                    continue;
                }
                int sector = entry >>> 8;
                long versionPos = (long) sector * SECTOR_BYTES + 4L;
                if (sector < 2 || versionPos >= fileSize) {
                    continue;
                }
                oneByte.clear();
                int n = ch.read(oneByte, versionPos);
                if (n == 1 && (oneByte.get(0) & EXTERNAL_FLAG) != 0) {
                    if (keys == null) {
                        keys = new HashSet<>();
                    }
                    int localX = idx & (CHUNKS_PER_SIDE - 1);
                    int localZ = idx >>> 5;
                    keys.add(packChunkKey(baseChunkX + localX, baseChunkZ + localZ));
                }
            }
        }
        return keys;
    }

    private static void writeChunked(Path tmpMca, int[] offsets, int[] timestamps, EncodedChunk[] byIndex)
            throws IOException {
        byte[] buf = WRITE_BUFFER.get();
        int pos = 0;
        for (int idx = 0; idx < CHUNKS_PER_REGION; idx++) {
            writeIntBE(buf, idx * 4, offsets[idx]);
            writeIntBE(buf, SECTOR_BYTES + idx * 4, timestamps[idx]);
        }
        pos = HEADER_BYTES;

        try (FileChannel ch = FileChannel.open(
                tmpMca,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            for (int idx = 0; idx < CHUNKS_PER_REGION; idx++) {
                EncodedChunk c = byIndex[idx];
                if (c == null) {
                    continue;
                }
                int numSectors = offsets[idx] & 0xFF;
                int sectorBytes = numSectors * SECTOR_BYTES;
                if (buf.length - pos < 5) {
                    writeAll(ch, ByteBuffer.wrap(buf, 0, pos));
                    pos = 0;
                }
                if (c.isExternal()) {
                    writeIntBE(buf, pos, 1);
                    buf[pos + 4] = (byte) (c.versionId() | EXTERNAL_FLAG);
                    pos += 5;
                    pos = writeBytes(ch, buf, pos, ZERO_SECTOR, 0, SECTOR_BYTES - 5);
                } else {
                    int entryBytes = 5 + c.payloadLength();
                    writeIntBE(buf, pos, c.payloadLength() + 1);
                    buf[pos + 4] = (byte) c.versionId();
                    pos += 5;
                    if (c.payloadLength() > 0) {
                        pos = writeBytes(ch, buf, pos, c.payload(), c.payloadOffset(), c.payloadLength());
                    }
                    int pad = sectorBytes - entryBytes;
                    if (pad > 0) {
                        pos = writeBytes(ch, buf, pos, ZERO_SECTOR, 0, pad);
                    }
                }
            }
            if (pos > 0) {
                writeAll(ch, ByteBuffer.wrap(buf, 0, pos));
            }
        }
    }

    private static int writeBytes(FileChannel ch, byte[] buf, int pos, byte[] src, int off, int len)
            throws IOException {
        int remaining = len;
        int srcPos = off;
        while (remaining > 0) {
            int space = buf.length - pos;
            if (space == 0) {
                writeAll(ch, ByteBuffer.wrap(buf, 0, pos));
                pos = 0;
                space = buf.length;
            }
            if (pos == 0 && remaining >= buf.length) {
                writeAll(ch, ByteBuffer.wrap(src, srcPos, remaining));
                return 0;
            }
            int copy = Math.min(remaining, space);
            System.arraycopy(src, srcPos, buf, pos, copy);
            pos += copy;
            srcPos += copy;
            remaining -= copy;
        }
        return pos;
    }

    private static void writeAtomic(Path target, byte[] data, int offset, int length) throws IOException {
        AtomicFiles.writeAtomic(target, data, offset, length);
    }

    private static Path externalChunkPath(Path dir, int chunkX, int chunkZ) {
        return dir.resolve("c." + chunkX + "." + chunkZ + ".mcc");
    }

    private static byte[] readAllBytesSequential(Path path) throws IOException {
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            long sizeLong = ch.size();
            if (sizeLong > Integer.MAX_VALUE - 8) {
                throw new IOException("File too large to read into byte[]: " + path + " (" + sizeLong + " bytes)");
            }
            int size = (int) sizeLong;
            byte[] buf = new byte[size];
            if (size > 0) {
                readFully(ch, ByteBuffer.wrap(buf), 0L);
            }
            return buf;
        }
    }

    private static void readFully(FileChannel ch, ByteBuffer dst, long position) throws IOException {
        long pos = position;
        while (dst.hasRemaining()) {
            int n = ch.read(dst, pos);
            if (n < 0) {
                break;
            }
            pos += n;
        }
    }

    private static void writeAll(FileChannel ch, ByteBuffer src) throws IOException {
        while (src.hasRemaining()) {
            ch.write(src);
        }
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static void writeIntBE(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }
}
