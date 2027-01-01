package net.notenoughminecraft.fastdfu.io;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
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
    private static final int IN_MEMORY_WRITE_LIMIT_BYTES = 64 * 1024 * 1024;
    private static final int EXTERNAL_FLAG = 0x80;

    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("^r\\.(-?[0-9]+)\\.(-?[0-9]+)\\.mca$");
    private static final AtomicLong TEMP_SEQ = new AtomicLong();
    private static final long PID = ProcessHandle.current().pid();
    private static final byte[] ZERO_SECTOR = new byte[SECTOR_BYTES];

    private final int rx;
    private final int rz;
    private final List<ChunkSlot> presentChunks;
    private final int[] rawTimestamps;

    private McaFile(int rx, int rz, List<ChunkSlot> presentChunks, int[] rawTimestamps) {
        this.rx = rx;
        this.rz = rz;
        this.presentChunks = presentChunks;
        this.rawTimestamps = rawTimestamps;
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
            return new McaFile(rx, rz, Collections.unmodifiableList(present), timestamps);
        }

        // Truncated header (< 8192 bytes): no sector >= 2 can satisfy sector * 4096 <= fileSize.
        for (int i = 0; i < CHUNKS_PER_REGION; i++) {
            int tsOffset = SECTOR_BYTES + i * 4;
            if (tsOffset + 4 <= fileSize) {
                timestamps[i] = readIntBE(raw, tsOffset);
            }
        }
        return new McaFile(rx, rz, List.of(), timestamps);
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
        Objects.requireNonNull(mcaPath, "mcaPath");
        if (chunks == null || chunks.isEmpty()) {
            return;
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

        // Collect previously external chunk keys from the existing .mca (if present) so stale .mcc
        // files are cleaned up even when extraDeleteMccChunkKeys is empty/null.
        Set<Long> staleMccKeys = collectPreviousExternalKeys(absPath, baseChunkX, baseChunkZ);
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
        Path tmpMca = siblingTempPath(absPath);
        boolean moved = false;
        try {
            if (totalBytesLong <= IN_MEMORY_WRITE_LIMIT_BYTES) {
                byte[] out = new byte[(int) totalBytesLong];
                for (int idx = 0; idx < CHUNKS_PER_REGION; idx++) {
                    writeIntBE(out, idx * 4, offsets[idx]);
                    writeIntBE(out, SECTOR_BYTES + idx * 4, timestamps[idx]);
                }
                for (int idx = 0; idx < CHUNKS_PER_REGION; idx++) {
                    EncodedChunk c = byIndex[idx];
                    if (c == null) {
                        continue;
                    }
                    int pos = (offsets[idx] >>> 8) * SECTOR_BYTES;
                    if (c.isExternal()) {
                        writeIntBE(out, pos, 1);
                        out[pos + 4] = (byte) (c.versionId() | EXTERNAL_FLAG);
                    } else {
                        writeIntBE(out, pos, c.payloadLength() + 1);
                        out[pos + 4] = (byte) c.versionId();
                        System.arraycopy(c.payload(), c.payloadOffset(), out, pos + 5, c.payloadLength());
                    }
                }
                writeFullyToFile(tmpMca, out, 0, out.length);
            } else {
                writeStreaming(tmpMca, offsets, timestamps, byIndex);
            }
            moveReplace(tmpMca, absPath);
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

    private static void writeStreaming(Path tmpMca, int[] offsets, int[] timestamps, EncodedChunk[] byIndex)
            throws IOException {
        byte[] header = new byte[HEADER_BYTES];
        for (int idx = 0; idx < CHUNKS_PER_REGION; idx++) {
            writeIntBE(header, idx * 4, offsets[idx]);
            writeIntBE(header, SECTOR_BYTES + idx * 4, timestamps[idx]);
        }
        byte[] entryHeader = new byte[5];
        try (FileChannel ch = FileChannel.open(
                tmpMca,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            writeAll(ch, ByteBuffer.wrap(header));
            for (int idx = 0; idx < CHUNKS_PER_REGION; idx++) {
                EncodedChunk c = byIndex[idx];
                if (c == null) {
                    continue;
                }
                int numSectors = offsets[idx] & 0xFF;
                int sectorBytes = numSectors * SECTOR_BYTES;
                if (c.isExternal()) {
                    writeIntBE(entryHeader, 0, 1);
                    entryHeader[4] = (byte) (c.versionId() | EXTERNAL_FLAG);
                    writeAll(ch, ByteBuffer.wrap(entryHeader));
                    writeAll(ch, ByteBuffer.wrap(ZERO_SECTOR, 0, SECTOR_BYTES - 5));
                } else {
                    int entryBytes = 5 + c.payloadLength();
                    writeIntBE(entryHeader, 0, c.payloadLength() + 1);
                    entryHeader[4] = (byte) c.versionId();
                    writeAll(ch, ByteBuffer.wrap(entryHeader));
                    if (c.payloadLength() > 0) {
                        writeAll(ch, ByteBuffer.wrap(c.payload(), c.payloadOffset(), c.payloadLength()));
                    }
                    int pad = sectorBytes - entryBytes;
                    if (pad > 0) {
                        writeAll(ch, ByteBuffer.wrap(ZERO_SECTOR, 0, pad));
                    }
                }
            }
        }
    }

    private static void writeAtomic(Path target, byte[] data, int offset, int length) throws IOException {
        Path tmp = siblingTempPath(target);
        boolean moved = false;
        try {
            writeFullyToFile(tmp, data, offset, length);
            moveReplace(tmp, target);
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void writeFullyToFile(Path path, byte[] data, int offset, int length) throws IOException {
        try (FileChannel ch = FileChannel.open(
                path,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            if (length > 0) {
                writeAll(ch, ByteBuffer.wrap(data, offset, length));
            }
        }
    }

    private static void moveReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path siblingTempPath(Path target) {
        String name = "." + target.getFileName() + "." + PID + "." + Thread.currentThread().threadId()
                + "." + TEMP_SEQ.incrementAndGet() + ".tmp";
        return target.resolveSibling(name);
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
