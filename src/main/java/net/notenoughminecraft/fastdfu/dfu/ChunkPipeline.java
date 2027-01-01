package net.notenoughminecraft.fastdfu.dfu;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.util.datafix.DataFixTypes;
import net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_6;
import net.notenoughminecraft.fastdfu.fastpath.FastPath1_21_11;
import net.notenoughminecraft.fastdfu.io.ByteSlice;
import net.notenoughminecraft.fastdfu.io.McaFile;
import net.notenoughminecraft.fastdfu.io.RegionCodec;
import net.notenoughminecraft.fastdfu.nbt.FastByteBuffer;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastNbtBridge;
import net.notenoughminecraft.fastdfu.nbt.FastNbtIo;
import net.notenoughminecraft.fastdfu.nbt.RawDataVersionPatcher;

/**
 * Multi-core, LPT-scheduled region upgrade pipeline covering {@code entities}, {@code poi}, and
 * {@code region} across all discovered dimensions under {@code dimensions/<ns>/<path>/}.
 */
public final class ChunkPipeline {
    public static final int POI_DEFAULT_VERSION = 1945;
    public static final int POI_ZERO_FIX_MIN_VERSION = 3700;

    public enum Mode {
        FAST,
        EXACT_DFU
    }

    public enum FastNbtOpsMode {
        AUTO,
        TRUE,
        FALSE
    }

    public enum CompressionOverride {
        KEEP(-1),
        GZIP(RegionCodec.VERSION_GZIP),
        DEFLATE(RegionCodec.VERSION_DEFLATE),
        NONE(RegionCodec.VERSION_NONE),
        LZ4(RegionCodec.VERSION_LZ4);

        public final int versionId;

        CompressionOverride(int versionId) {
            this.versionId = versionId;
        }
    }

    public enum Category {
        ENTITIES("entities", -1, false),
        POI("poi", POI_DEFAULT_VERSION, false),
        REGION("region", -1, true);

        public final String folderName;
        public final int defaultVersion;
        public final boolean usesContext;

        Category(String folderName, int defaultVersion, boolean usesContext) {
            this.folderName = folderName;
            this.defaultVersion = defaultVersion;
            this.usesContext = usesContext;
        }

        DataFixTypes dataFixType() {
            return switch (this) {
                case ENTITIES -> DataFixTypes.ENTITY_CHUNK;
                case POI -> DataFixTypes.POI_CHUNK;
                case REGION -> DataFixTypes.CHUNK;
            };
        }
    }

    public record Options(
            Path worldDir,
            int targetVersion,
            int threads,
            int deflateLevel,
            CompressionOverride compressionOverride,
            boolean eraseCache,
            boolean recreateRegionFiles,
            Mode mode,
            FastNbtOpsMode fastNbtOpsMode,
            boolean split1452,
            long epochMillis,
            Map<String, String> dimensionGenerators,
            FastFileFixer.LegacyStructureIndex legacyStructures) {
    }

    public record CategoryStats(
            long regionFiles,
            long regionFilesWritten,
            long chunksTotal,
            long chunksConverted,
            long chunksSkipped,
            long chunksPoiPatched,
            long chunksFastPath,
            long chunksFastPathBailouts,
            long chunksLegacyMerged,
            long bytesRead,
            long bytesWritten,
            double durationMs) {
    }

    public record PipelineResult(
            int dimensionsDiscovered,
            CategoryStats entities,
            CategoryStats poi,
            CategoryStats region,
            long totalPosWarnings,
            double totalDurationMs) {
        public long totalChunks() {
            return entities.chunksTotal + poi.chunksTotal + region.chunksTotal;
        }

        public long totalConverted() {
            return entities.chunksConverted + poi.chunksConverted + region.chunksConverted;
        }

        public long totalSkipped() {
            return entities.chunksSkipped + poi.chunksSkipped + region.chunksSkipped;
        }

        public long totalFastPath() {
            return entities.chunksFastPath + poi.chunksFastPath + region.chunksFastPath;
        }

        public long totalFastPathBailouts() {
            return entities.chunksFastPathBailouts + poi.chunksFastPathBailouts + region.chunksFastPathBailouts;
        }

        public long totalBytesRead() {
            return entities.bytesRead + poi.bytesRead + region.bytesRead;
        }

        public long totalBytesWritten() {
            return entities.bytesWritten + poi.bytesWritten + region.bytesWritten;
        }
    }

    private record RegionTask(
            String dimensionId,
            Path dimDir,
            Category category,
            Path mcaPath,
            int rx,
            int rz,
            long fileSize,
            String generatorId,
            String legacyGeneratorId) {
        CompoundTag contextTag() {
            return category.usesContext ? buildContextTag(dimensionId, generatorId) : null;
        }

        CompoundTag contextTag1493() {
            return legacyGeneratorId == null ? null : buildContextTag(dimensionId, legacyGeneratorId);
        }

        FastCompoundTag fastContextTag() {
            return category.usesContext ? buildFastContextTag(dimensionId, generatorId) : null;
        }

        FastCompoundTag fastContextTag1493() {
            return legacyGeneratorId == null ? null : buildFastContextTag(dimensionId, legacyGeneratorId);
        }
    }

    private static final class MutableStats {
        final AtomicLong regionFiles = new AtomicLong();
        final AtomicLong regionFilesWritten = new AtomicLong();
        final AtomicLong chunksTotal = new AtomicLong();
        final AtomicLong chunksConverted = new AtomicLong();
        final AtomicLong chunksSkipped = new AtomicLong();
        final AtomicLong chunksPoiPatched = new AtomicLong();
        final AtomicLong chunksFastPath = new AtomicLong();
        final AtomicLong chunksFastPathBailouts = new AtomicLong();
        final AtomicLong chunksLegacyMerged = new AtomicLong();
        final AtomicLong bytesRead = new AtomicLong();
        final AtomicLong bytesWritten = new AtomicLong();

        CategoryStats freeze(double durationMs) {
            return new CategoryStats(
                    regionFiles.get(),
                    regionFilesWritten.get(),
                    chunksTotal.get(),
                    chunksConverted.get(),
                    chunksSkipped.get(),
                    chunksPoiPatched.get(),
                    chunksFastPath.get(),
                    chunksFastPathBailouts.get(),
                    chunksLegacyMerged.get(),
                    bytesRead.get(),
                    bytesWritten.get(),
                    durationMs);
        }
    }

    private record ChunkOutcome(
            McaFile.EncodedChunk encoded,
            boolean modified,
            boolean poiPatched,
            boolean fastPath,
            boolean fastPathBailout,
            boolean legacyMerged,
            boolean posWarning) {
    }

    private ChunkPipeline() {
    }

    public static PipelineResult run(Options options) throws IOException {
        long totalStart = System.nanoTime();
        // Do NOT initialize StandaloneDfu eagerly — pure 1.21.11 (4671) and 26.4.1 (5141) worlds
        // complete with zero DFU/Mojang initialization!

        List<DiscoveredDimension> dimensions = discoverDimensions(options.worldDir());
        int writeTimestamp = (int) (options.epochMillis() / 1000L);
        int threads = Math.max(1, options.threads());

        MutableStats entityStats = new MutableStats();
        MutableStats poiStats = new MutableStats();
        MutableStats regionStats = new MutableStats();
        AtomicLong posWarnings = new AtomicLong();

        double entitiesMs = 0.0;
        double poiMs = 0.0;
        double regionMs = 0.0;

        ExecutorService pool = threads > 1
                ? Executors.newFixedThreadPool(threads, r -> {
                    Thread t = new Thread(r, "fastdfu-worker");
                    t.setDaemon(true);
                    return t;
                })
                : null;
        try {
            // Process in vanilla category order: entities -> poi -> region (each fully parallelized
            // with LPT scheduling across all discovered dimensions!).
            for (Category category : Category.values()) {
                List<RegionTask> tasks = collectTasks(dimensions, category, options);
                MutableStats stats = switch (category) {
                    case ENTITIES -> entityStats;
                    case POI -> poiStats;
                    case REGION -> regionStats;
                };
                stats.regionFiles.set(tasks.size());
                long catStart = System.nanoTime();
                if (!tasks.isEmpty()) {
                    // LPT scheduling: heaviest .mca files first eliminates tail stragglers.
                    tasks.sort(Comparator.comparingLong(RegionTask::fileSize).reversed()
                            .thenComparing(RegionTask::dimensionId)
                            .thenComparingInt(RegionTask::rx)
                            .thenComparingInt(RegionTask::rz));
                    executeCategory(tasks, options, writeTimestamp, threads, pool, stats, posWarnings);
                }
                double ms = (System.nanoTime() - catStart) / 1_000_000.0;
                switch (category) {
                    case ENTITIES -> entitiesMs = ms;
                    case POI -> poiMs = ms;
                    case REGION -> regionMs = ms;
                }
            }
        } finally {
            if (pool != null) {
                pool.shutdownNow();
            }
        }

        return new PipelineResult(
                dimensions.size(),
                entityStats.freeze(entitiesMs),
                poiStats.freeze(poiMs),
                regionStats.freeze(regionMs),
                posWarnings.get(),
                (System.nanoTime() - totalStart) / 1_000_000.0);
    }

    private record DiscoveredDimension(String id, Path dir) {
    }

    private static List<DiscoveredDimension> discoverDimensions(Path worldDir) throws IOException {
        Path dimsRoot = worldDir.resolve("dimensions");
        List<DiscoveredDimension> dims = new ArrayList<>();
        if (!Files.isDirectory(dimsRoot)) {
            return dims;
        }
        try (Stream<Path> namespaces = Files.list(dimsRoot)) {
            for (Path ns : namespaces.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList()) {
                if (!Files.isDirectory(ns)) {
                    continue;
                }
                String nsName = ns.getFileName().toString();
                try (Stream<Path> names = Files.list(ns)) {
                    for (Path name : names.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList()) {
                        if (Files.isDirectory(name)) {
                            dims.add(new DiscoveredDimension(nsName + ":" + name.getFileName().toString(), name));
                        }
                    }
                }
            }
        }
        return dims;
    }

    private static List<RegionTask> collectTasks(
            List<DiscoveredDimension> dimensions,
            Category category,
            Options options) throws IOException {
        List<RegionTask> tasks = new ArrayList<>();
        for (DiscoveredDimension dim : dimensions) {
            Path folder = dim.dir().resolve(category.folderName);
            if (!Files.isDirectory(folder)) {
                continue;
            }
            String genId = category.usesContext ? options.dimensionGenerators().get(dim.id()) : null;
            String legacyGenId = null;
            if (category == Category.REGION && options.legacyStructures() != null && !options.legacyStructures().isEmpty()) {
                legacyGenId = options.legacyStructures().legacyGenerator(dim.id());
            }
            try (Stream<Path> files = Files.list(folder)) {
                for (Path file : files.toList()) {
                    if (!Files.isRegularFile(file)) {
                        continue;
                    }
                    McaFile.RegionCoords coords = McaFile.parseRegionFileName(file.getFileName().toString());
                    if (coords == null) {
                        continue;
                    }
                    long size = Files.size(file);
                    tasks.add(new RegionTask(
                            dim.id(), dim.dir(), category, file, coords.rx(), coords.rz(), size, genId, legacyGenId));
                }
            }
        }
        return tasks;
    }

    private static void executeCategory(
            List<RegionTask> tasks,
            Options options,
            int writeTimestamp,
            int threads,
            ExecutorService pool,
            MutableStats stats,
            AtomicLong posWarnings) throws IOException {
        if (pool == null || threads <= 1) {
            for (RegionTask task : tasks) {
                processRegion(task, options, writeTimestamp, null, stats, posWarnings);
            }
            return;
        }

        if (tasks.size() < threads * 2) {
            // Few large region files: parallelize chunks inside each region so all cores stay busy.
            for (RegionTask task : tasks) {
                processRegion(task, options, writeTimestamp, pool, stats, posWarnings);
            }
            return;
        }

        // Many region files: dynamic work-stealing across LPT-sorted regions.
        AtomicInteger nextIndex = new AtomicInteger();
        List<Callable<Void>> workers = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            workers.add(() -> {
                while (true) {
                    int idx = nextIndex.getAndIncrement();
                    if (idx >= tasks.size()) {
                        return null;
                    }
                    processRegion(tasks.get(idx), options, writeTimestamp, null, stats, posWarnings);
                }
            });
        }
        runAll(pool, workers);
    }

    private static void processRegion(
            RegionTask task,
            Options options,
            int writeTimestamp,
            ExecutorService chunkPool,
            MutableStats stats,
            AtomicLong posWarnings) throws IOException {
        stats.bytesRead.addAndGet(task.fileSize());
        McaFile mca = McaFile.read(task.mcaPath(), task.rx(), task.rz());
        List<McaFile.ChunkSlot> slots = mca.presentChunks();
        if (slots.isEmpty()) {
            // Vanilla skips region files with 0 valid chunks even with --recreateRegionFiles.
            return;
        }

        int count = slots.size();
        stats.chunksTotal.addAndGet(count);

        ChunkOutcome[] outcomes = new ChunkOutcome[count];
        if (chunkPool != null && count >= 16) {
            int workers = Math.min(options.threads(), count);
            AtomicInteger nextIdx = new AtomicInteger();
            List<Callable<Void>> jobs = new ArrayList<>(workers);
            for (int w = 0; w < workers; w++) {
                jobs.add(() -> {
                    while (true) {
                        int i = nextIdx.getAndIncrement();
                        if (i >= count) {
                            return null;
                        }
                        outcomes[i] = processChunk(task, slots.get(i), options, writeTimestamp);
                    }
                });
            }
            runAll(chunkPool, jobs);
        } else {
            for (int i = 0; i < count; i++) {
                outcomes[i] = processChunk(task, slots.get(i), options, writeTimestamp);
            }
        }

        boolean anyModified = false;
        long converted = 0;
        long skipped = 0;
        long poiPatched = 0;
        long fastPath = 0;
        long fastPathBailouts = 0;
        long legacyMerged = 0;
        long warnings = 0;
        List<McaFile.EncodedChunk> encodedList = new ArrayList<>(count);
        Set<Long> staleMccKeys = null;

        for (int i = 0; i < count; i++) {
            McaFile.ChunkSlot slot = slots.get(i);
            ChunkOutcome outcome = outcomes[i];
            encodedList.add(outcome.encoded());
            if (slot.external() && !outcome.encoded().isExternal()) {
                if (staleMccKeys == null) {
                    staleMccKeys = new HashSet<>();
                }
                staleMccKeys.add(McaFile.packChunkKey(slot.chunkX(), slot.chunkZ()));
            }
            if (outcome.modified()) {
                anyModified = true;
                converted++;
            } else {
                skipped++;
            }
            if (outcome.poiPatched()) {
                poiPatched++;
            }
            if (outcome.fastPath()) {
                fastPath++;
            }
            if (outcome.fastPathBailout()) {
                fastPathBailouts++;
            }
            if (outcome.legacyMerged()) {
                legacyMerged++;
            }
            if (outcome.posWarning()) {
                warnings++;
            }
        }

        stats.chunksConverted.addAndGet(converted);
        stats.chunksSkipped.addAndGet(skipped);
        stats.chunksPoiPatched.addAndGet(poiPatched);
        stats.chunksFastPath.addAndGet(fastPath);
        stats.chunksFastPathBailouts.addAndGet(fastPathBailouts);
        stats.chunksLegacyMerged.addAndGet(legacyMerged);
        if (warnings > 0) {
            posWarnings.addAndGet(warnings);
        }

        if (anyModified || options.recreateRegionFiles()) {
            McaFile.writeAll(task.mcaPath(), task.rx(), task.rz(), encodedList, staleMccKeys);
            stats.regionFilesWritten.incrementAndGet();
            long written = Files.size(task.mcaPath());
            for (McaFile.EncodedChunk ec : encodedList) {
                if (ec.isExternal()) {
                    written += ec.payloadLength();
                }
            }
            stats.bytesWritten.addAndGet(written);
        }
    }

    private static ChunkOutcome processChunk(
            RegionTask task,
            McaFile.ChunkSlot slot,
            Options options,
            int writeTimestamp) throws IOException {
        Category category = task.category();
        int targetVersion = options.targetVersion();
        int outVersionId = options.compressionOverride() == CompressionOverride.KEEP
                ? slot.versionId()
                : options.compressionOverride().versionId;

        FastFileFixer.LegacyStructureData legacy =
                (category == Category.REGION && options.legacyStructures() != null)
                        ? options.legacyStructures().get(task.dimensionId(), McaFile.packChunkKey(slot.chunkX(), slot.chunkZ()))
                        : null;

        ByteSlice raw = RegionCodec.decompressScratch(
                slot.versionId(), slot.payload(), slot.payloadOffset(), slot.payloadLength());
        int rawVersionPeek = RawDataVersionPatcher.peekDataVersion(raw.data(), raw.offset(), raw.length());

        // Fast skip for already-current untouched chunks.
        if (rawVersionPeek != RawDataVersionPatcher.ABSENT
                && rawVersionPeek != RawDataVersionPatcher.INVALID
                && rawVersionPeek >= targetVersion
                && !options.eraseCache()
                && !options.recreateRegionFiles()
                && legacy == null) {
            return new ChunkOutcome(keepSlot(slot), false, false, false, false, false, false);
        }

        // Tier-3 zero-fix POI_CHUNK binary patch fast path (no NBT parse, no DFU call!).
        if (options.mode() == Mode.FAST
                && category == Category.POI
                && rawVersionPeek != RawDataVersionPatcher.ABSENT
                && rawVersionPeek != RawDataVersionPatcher.INVALID
                && rawVersionPeek >= POI_ZERO_FIX_MIN_VERSION
                && rawVersionPeek < targetVersion) {
            byte[] patchBuf;
            int patchOff;
            int patchLen = raw.length();
            if (raw.data() == slot.payload()) {
                // Never mutate McaFile's backing payload buffer (VERSION_NONE zero-copy slice).
                patchBuf = Arrays.copyOfRange(raw.data(), raw.offset(), raw.offset() + patchLen);
                patchOff = 0;
            } else {
                patchBuf = raw.data();
                patchOff = raw.offset();
            }
            if (RawDataVersionPatcher.patchDataVersionInPlace(patchBuf, patchOff, patchLen, targetVersion)) {
                ByteSlice compressed = RegionCodec.compress(
                        outVersionId, patchBuf, patchOff, patchLen, options.deflateLevel());
                McaFile.EncodedChunk enc = new McaFile.EncodedChunk(
                        slot.localX(), slot.localZ(), slot.chunkX(), slot.chunkZ(),
                        writeTimestamp, outVersionId,
                        compressed.data(), compressed.offset(), compressed.length());
                return new ChunkOutcome(enc, true, true, false, false, false, false);
            }
        }

        // Full parse & upgrade path.
        FastCompoundTag fastTag = FastNbtIo.read(raw.data(), raw.offset(), raw.length());
        int rawVersionFast = fastTag.getInt("DataVersion", -1);
        int effectiveInputVer = fastTag.getInt("DataVersion", category.defaultVersion);
        boolean posWarning = false;
        boolean legacyMerged = false;
        boolean modified = false;
        boolean fastPathBailout = false;

        // Tier-3A zero-DFU single-pass fast paths for 1.21.11 (4671) and 1.20.6 (3839) -> 26.4.1 (5141)!
        if (options.mode() == Mode.FAST
                && targetVersion == FastPath1_21_11.TO_VERSION
                && legacy == null) {
            if (category == Category.REGION && FastPath1_21_11.canHandleChunk(effectiveInputVer)) {
                fastTag = FastPath1_21_11.upgradeChunk(
                        fastTag, effectiveInputVer, task.dimensionId(), options.eraseCache());
                posWarning = verifyChunkPosFast(slot.chunkX(), slot.chunkZ(), fastTag);
                McaFile.EncodedChunk enc = encodeChunk(
                        slot, writeTimestamp, outVersionId, fastTag, options.deflateLevel());
                return new ChunkOutcome(enc, true, false, true, false, false, posWarning);
            }
            if (category == Category.ENTITIES && FastPath1_21_11.canHandleEntityChunk(effectiveInputVer)) {
                fastTag = FastPath1_21_11.upgradeEntityChunk(fastTag, effectiveInputVer);
                McaFile.EncodedChunk enc = encodeChunk(
                        slot, writeTimestamp, outVersionId, fastTag, options.deflateLevel());
                return new ChunkOutcome(enc, true, false, true, false, false, false);
            }
            if (category == Category.REGION && FastPath1_20_6.canHandleChunk(effectiveInputVer)) {
                FastCompoundTag upgraded = FastPath1_20_6.tryUpgradeChunkTo5141(
                        fastTag, effectiveInputVer, task.dimensionId(), options.eraseCache());
                if (upgraded != null) {
                    posWarning = verifyChunkPosFast(slot.chunkX(), slot.chunkZ(), upgraded);
                    McaFile.EncodedChunk enc = encodeChunk(
                            slot, writeTimestamp, outVersionId, upgraded, options.deflateLevel());
                    return new ChunkOutcome(enc, true, false, true, false, false, posWarning);
                }
                fastPathBailout = true;
            }
            if (category == Category.ENTITIES && FastPath1_20_6.canHandleEntityChunk(effectiveInputVer)) {
                FastCompoundTag upgraded = FastPath1_20_6.tryUpgradeEntityChunkTo5141(fastTag, effectiveInputVer);
                if (upgraded != null) {
                    McaFile.EncodedChunk enc = encodeChunk(
                            slot, writeTimestamp, outVersionId, upgraded, options.deflateLevel());
                    return new ChunkOutcome(enc, true, false, true, false, false, false);
                }
                fastPathBailout = true;
            }
        }

        boolean useFastOps = switch (options.fastNbtOpsMode()) {
            case TRUE -> true;
            case FALSE -> false;
            case AUTO -> options.mode() == Mode.FAST && effectiveInputVer >= StandaloneDfu.FAST_NBTOPS_MIN_VERSION;
        };
        boolean doSplit1452 = options.split1452()
                && options.mode() == Mode.FAST
                && options.fastNbtOpsMode() != FastNbtOpsMode.FALSE
                && effectiveInputVer < StandaloneDfu.FAST_NBTOPS_MIN_VERSION
                && targetVersion > StandaloneDfu.FAST_NBTOPS_MIN_VERSION;

        if (doSplit1452) {
            CompoundTag vTag = FastNbtBridge.toVanilla(fastTag);
            if (category == Category.REGION && task.legacyGeneratorId() != null && legacy != null) {
                vTag = upgradeChunkTag(vTag, category.dataFixType(), category.defaultVersion,
                        task.contextTag1493(), StandaloneDfu.FAST_NBTOPS_MIN_VERSION);
            } else {
                vTag = upgradeChunkTag(vTag, category.dataFixType(), category.defaultVersion,
                        category.usesContext ? task.contextTag() : null, StandaloneDfu.FAST_NBTOPS_MIN_VERSION);
            }
            fastTag = FastNbtBridge.fromVanillaTakeOwnership(vTag);
            useFastOps = true;
        }

        if (useFastOps || (rawVersionFast >= targetVersion && legacy == null)) {
            if (legacy != null) {
                FastCompoundTag ctx1493 = task.fastContextTag1493();
                fastTag = upgradeChunkTagFast(
                        fastTag,
                        category.dataFixType(),
                        category.defaultVersion,
                        ctx1493,
                        FastFileFixer.LEGACY_STRUCTURE_FIX_VERSION);
                legacy.mergeInto(fastTag);
                modified = true;
                legacyMerged = true;
            }

            if (category == Category.REGION) {
                int preFixVer = fastTag.getInt("DataVersion", category.defaultVersion);
                if (preFixVer < targetVersion) {
                    FastCompoundTag ctx = task.fastContextTag();
                    fastTag = upgradeChunkTagFast(
                            fastTag,
                            category.dataFixType(),
                            category.defaultVersion,
                            ctx,
                            targetVersion);
                }
                posWarning = verifyChunkPosFast(slot.chunkX(), slot.chunkZ(), fastTag);
                if (options.eraseCache()) {
                    modified |= eraseCacheFast(fastTag);
                }
            } else {
                int preFixVer = fastTag.getInt("DataVersion", category.defaultVersion);
                if (preFixVer < targetVersion) {
                    fastTag = upgradeChunkTagFast(
                            fastTag,
                            category.dataFixType(),
                            category.defaultVersion,
                            null,
                            targetVersion);
                }
            }

            modified |= (rawVersionFast < targetVersion);
            if (!modified && !options.recreateRegionFiles()) {
                return new ChunkOutcome(keepSlot(slot), false, false, false, fastPathBailout, false, posWarning);
            }

            McaFile.EncodedChunk enc = encodeChunk(
                    slot, writeTimestamp, outVersionId, fastTag, options.deflateLevel());
            return new ChunkOutcome(enc, true, false, false, fastPathBailout, legacyMerged, posWarning);
        }

        CompoundTag tag = FastNbtBridge.toVanilla(fastTag);
        int rawVersion = tag.getIntOr("DataVersion", -1);

        if (legacy != null) {
            // Fused 1493 LegacyStructureFileFix: upgrade to 1493 (+merge) then straight to target!
            tag = upgradeChunkTag(
                    tag,
                    category.dataFixType(),
                    category.defaultVersion,
                    task.contextTag1493(),
                    FastFileFixer.LEGACY_STRUCTURE_FIX_VERSION);
            legacy.mergeInto(tag);
            modified = true;
            legacyMerged = true;
        }

        if (category == Category.REGION) {
            int preFixVer = tag.getIntOr("DataVersion", category.defaultVersion);
            if (preFixVer < targetVersion) {
                tag = upgradeChunkTag(tag, category.dataFixType(), category.defaultVersion, task.contextTag(), targetVersion);
            }
            posWarning = verifyChunkPos(slot.chunkX(), slot.chunkZ(), tag);
            if (options.eraseCache()) {
                modified |= eraseCache(tag);
            }
        } else {
            int preFixVer = tag.getIntOr("DataVersion", category.defaultVersion);
            if (preFixVer < targetVersion) {
                tag = upgradeChunkTag(tag, category.dataFixType(), category.defaultVersion, null, targetVersion);
            }
        }

        // Matches WorldUpgrader: modified |= (rawVersion < targetVersion) (handles missing
        // DataVersion on POI chunks where inner defaultVersion=1945 while outer rawVersion=-1).
        modified |= (rawVersion < targetVersion);

        if (!modified && !options.recreateRegionFiles()) {
            return new ChunkOutcome(keepSlot(slot), false, false, false, fastPathBailout, false, posWarning);
        }

        FastCompoundTag outFast = FastNbtBridge.fromVanillaTakeOwnership(tag);
        McaFile.EncodedChunk enc = encodeChunk(
                slot, writeTimestamp, outVersionId, outFast, options.deflateLevel());
        return new ChunkOutcome(enc, true, false, false, fastPathBailout, legacyMerged, posWarning);
    }

    private static final int SCRATCH_WRITE_INITIAL = 65_536;
    private static final int SCRATCH_WRITE_TRIM_THRESHOLD = 1_048_576;
    private static final ThreadLocal<FastByteBuffer> WRITE_BUF =
            ThreadLocal.withInitial(() -> new FastByteBuffer(SCRATCH_WRITE_INITIAL));

    private static McaFile.EncodedChunk encodeChunk(
            McaFile.ChunkSlot slot,
            int writeTimestamp,
            int outVersionId,
            FastCompoundTag tag,
            int deflateLevel) throws IOException {
        FastByteBuffer buf = WRITE_BUF.get();
        buf.reset();
        FastNbtIo.writeInto(tag, buf);
        ByteSlice compressed;
        if (outVersionId == RegionCodec.VERSION_NONE) {
            // VERSION_NONE returns a zero-copy alias, so hand out an owned copy before buf reuse.
            byte[] owned = buf.toByteArray();
            compressed = new ByteSlice(owned, 0, owned.length);
        } else {
            compressed = RegionCodec.compress(outVersionId, buf.buffer(), 0, buf.size(), deflateLevel);
        }
        if (buf.buffer().length > SCRATCH_WRITE_TRIM_THRESHOLD) {
            WRITE_BUF.set(new FastByteBuffer(SCRATCH_WRITE_INITIAL));
        }
        return new McaFile.EncodedChunk(
                slot.localX(), slot.localZ(), slot.chunkX(), slot.chunkZ(),
                writeTimestamp, outVersionId,
                compressed.data(), compressed.offset(), compressed.length());
    }

    private static FastCompoundTag upgradeChunkTagFast(
            FastCompoundTag tag,
            DataFixTypes type,
            int defaultVersion,
            FastCompoundTag contextTag,
            int targetVersion) {
        int inputVersion = tag.getInt("DataVersion", defaultVersion);
        if (inputVersion >= targetVersion) {
            return tag;
        }
        if (contextTag != null) {
            tag.put("__context", contextTag);
        }
        FastCompoundTag result = StandaloneDfu.upgradeFast(type, tag, inputVersion, targetVersion, true);
        if (contextTag != null) {
            result.remove("__context");
        }
        result.putInt("DataVersion", targetVersion);
        return result;
    }

    private static boolean verifyChunkPosFast(int chunkX, int chunkZ, FastCompoundTag tag) {
        int xPos = tag.getInt("xPos", 0);
        int zPos = tag.getInt("zPos", 0);
        if (xPos != chunkX || zPos != chunkZ) {
            System.err.println("WARNING: Chunk position mismatch at (" + chunkX + ", " + chunkZ
                    + "), tag has xPos=" + xPos + ", zPos=" + zPos);
            return true;
        }
        return false;
    }

    private static boolean eraseCacheFast(FastCompoundTag tag) {
        boolean modified = tag.remove("Heightmaps") != null;
        modified |= tag.remove("isLightOn") != null;
        FastListTag sections = tag.getList("sections");
        if (sections != null) {
            for (int i = 0; i < sections.size(); i++) {
                if (sections.get(i) instanceof FastCompoundTag section) {
                    if (section.remove("BlockLight") != null) {
                        modified = true;
                    }
                    if (section.remove("SkyLight") != null) {
                        modified = true;
                    }
                }
            }
        }
        return modified;
    }

    private static FastCompoundTag toFastContext(CompoundTag ctx) {
        return ctx == null ? null : FastNbtBridge.fromVanilla(ctx);
    }

    private static CompoundTag upgradeChunkTag(
            CompoundTag tag,
            DataFixTypes type,
            int defaultVersion,
            CompoundTag contextTag,
            int targetVersion) {
        int inputVersion = tag.getIntOr("DataVersion", defaultVersion);
        if (inputVersion >= targetVersion) {
            return tag;
        }
        if (contextTag != null) {
            tag.put("__context", contextTag);
        }
        CompoundTag result = StandaloneDfu.upgrade(type, tag, inputVersion, targetVersion);
        if (contextTag != null) {
            result.remove("__context");
        }
        result.putInt("DataVersion", targetVersion);
        return result;
    }

    private static boolean verifyChunkPos(int chunkX, int chunkZ, CompoundTag tag) {
        int xPos = tag.getIntOr("xPos", 0);
        int zPos = tag.getIntOr("zPos", 0);
        if (xPos != chunkX || zPos != chunkZ) {
            System.err.println("WARNING: Chunk position mismatch at (" + chunkX + ", " + chunkZ
                    + "), tag has xPos=" + xPos + ", zPos=" + zPos);
            return true;
        }
        return false;
    }

    private static boolean eraseCache(CompoundTag tag) {
        boolean modified = tag.contains("Heightmaps");
        tag.remove("Heightmaps");
        modified |= tag.contains("isLightOn");
        tag.remove("isLightOn");

        ListTag sections = tag.getListOrEmpty("sections");
        for (Tag elem : sections) {
            if (elem instanceof CompoundTag section) {
                if (section.contains("BlockLight")) {
                    section.remove("BlockLight");
                    modified = true;
                }
                if (section.contains("SkyLight")) {
                    section.remove("SkyLight");
                    modified = true;
                }
            }
        }
        return modified;
    }

    private static CompoundTag buildContextTag(String dimensionId, String generatorId) {
        CompoundTag ctx = new CompoundTag();
        ctx.putString("dimension", dimensionId);
        if (generatorId != null && !generatorId.isEmpty()) {
            ctx.putString("generator", generatorId);
        }
        return ctx;
    }

    private static FastCompoundTag buildFastContextTag(String dimensionId, String generatorId) {
        FastCompoundTag ctx = new FastCompoundTag(2);
        ctx.putString("dimension", dimensionId);
        if (generatorId != null && !generatorId.isEmpty()) {
            ctx.putString("generator", generatorId);
        }
        return ctx;
    }

    private static McaFile.EncodedChunk keepSlot(McaFile.ChunkSlot slot) {
        return new McaFile.EncodedChunk(
                slot.localX(), slot.localZ(), slot.chunkX(), slot.chunkZ(),
                slot.timestamp(), slot.versionId(),
                slot.payload(), slot.payloadOffset(), slot.payloadLength());
    }

    private static void runAll(ExecutorService pool, List<Callable<Void>> tasks) throws IOException {
        try {
            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Worker execution interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioe) {
                throw ioe;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new IOException("Worker execution failed", cause);
        }
    }
}
