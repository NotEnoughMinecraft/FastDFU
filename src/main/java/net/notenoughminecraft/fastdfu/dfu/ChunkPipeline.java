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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.util.datafix.DataFixTypes;
import net.notenoughminecraft.fastdfu.fastpath.FastPath1_17_1;
import net.notenoughminecraft.fastdfu.fastpath.FastPath1_18_2;
import net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_4;
import net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_6;
import net.notenoughminecraft.fastdfu.fastpath.FastPath1_21_11;
import net.notenoughminecraft.fastdfu.io.AtomicFiles;
import net.notenoughminecraft.fastdfu.io.ByteSlice;
import net.notenoughminecraft.fastdfu.io.McaFile;
import net.notenoughminecraft.fastdfu.io.RegionCodec;
import net.notenoughminecraft.fastdfu.nbt.FastByteBuffer;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastNbtBridge;
import net.notenoughminecraft.fastdfu.nbt.FastNbtIo;
import net.notenoughminecraft.fastdfu.nbt.FastTag;
import net.notenoughminecraft.fastdfu.nbt.RawDataVersionPatcher;

/**
 * Multi-core, LPT-scheduled region upgrade pipeline covering {@code entities}, {@code poi}, and
 * {@code region} across all discovered dimensions under {@code dimensions/<ns>/<path>/}.
 */
public final class ChunkPipeline {
    public static final int POI_DEFAULT_VERSION = 1945;
    // V3097 PoiTypeRemoveFix is the last fixer touching POI_CHUNK; DataFixerUpper.getRule uses
    // strict '>' against makeKey(3097, 0), so >= 3097 has zero active POI fixers.
    public static final int POI_ZERO_FIX_MIN_VERSION = 3097;
    public static final int SPLIT_2730_VERSION = FastPath1_17_1.SOURCE_VERSION;
    public static final int SPLIT_2975_VERSION = FastPath1_18_2.SOURCE_VERSION;
    public static final int SPLIT_3700_VERSION = FastPath1_20_4.SOURCE_VERSION;
    public static final int SPLIT_3839_VERSION = FastPath1_20_6.FROM_VERSION;
    private static final long MAX_PRINTED_POS_WARNINGS = 10L;

    public static boolean isSplit2730Enabled() {
        return !"false".equalsIgnoreCase(System.getProperty("fastdfu.split2730", "true"));
    }

    public static boolean isSplit2975Enabled() {
        return !"false".equalsIgnoreCase(System.getProperty("fastdfu.split2975", "true"));
    }

    public static boolean isSplit3700Enabled() {
        return !"false".equalsIgnoreCase(System.getProperty("fastdfu.split3700", "true"));
    }

    public static boolean isSplit3839Enabled() {
        return !"false".equalsIgnoreCase(System.getProperty("fastdfu.split3839", "true"));
    }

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
            double durationMs,
            double workMs) {
        public CategoryStats(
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
            this(regionFiles, regionFilesWritten, chunksTotal, chunksConverted, chunksSkipped,
                    chunksPoiPatched, chunksFastPath, chunksFastPathBailouts, chunksLegacyMerged,
                    bytesRead, bytesWritten, durationMs, durationMs);
        }
    }

    public record PipelineResult(
            int dimensionsDiscovered,
            CategoryStats entities,
            CategoryStats poi,
            CategoryStats region,
            long totalPosWarnings,
            double totalDurationMs,
            boolean overlapped) {
        public PipelineResult(
                int dimensionsDiscovered,
                CategoryStats entities,
                CategoryStats poi,
                CategoryStats region,
                long totalPosWarnings,
                double totalDurationMs) {
            this(dimensionsDiscovered, entities, poi, region, totalPosWarnings, totalDurationMs, false);
        }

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
            String legacyGeneratorId,
            // Read-only FastCompoundTags safely shared across workers: FastNbtOps never mutates inputs.
            FastCompoundTag fastContextTag,
            FastCompoundTag fastContextTag1493) {
        CompoundTag contextTag() {
            return category.usesContext ? buildContextTag(dimensionId, generatorId) : null;
        }

        CompoundTag contextTag1493() {
            return legacyGeneratorId == null ? null : buildContextTag(dimensionId, legacyGeneratorId);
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

        CategoryStats freeze(double durationMs, double workMs) {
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
                    durationMs,
                    workMs);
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

    public interface ProgressListener {
        ProgressListener NONE = new ProgressListener() {
        };

        default void onCategoryStart(Category category, int totalFiles, long totalBytes) {
        }

        default void onCategoryProgress(
                Category category,
                int doneFiles,
                int totalFiles,
                long doneBytes,
                long totalBytes,
                long doneChunks,
                double elapsedSec) {
        }

        default void onUnifiedProgress(
                int doneFiles,
                int totalFiles,
                long doneBytes,
                long totalBytes,
                long doneChunks,
                int entDone,
                int entTotal,
                int poiDone,
                int poiTotal,
                int regDone,
                int regTotal,
                double elapsedSec) {
        }

        default void onCategoryFinish(
                Category category,
                int totalFiles,
                long totalBytes,
                long totalChunks,
                double elapsedSec) {
        }

        default void onCategoryFinish(
                Category category,
                int totalFiles,
                long totalBytes,
                long totalChunks,
                double elapsedSec,
                boolean overlapped,
                double workSec) {
            onCategoryFinish(category, totalFiles, totalBytes, totalChunks, elapsedSec);
        }

        default void onWarning(String message) {
            System.err.println(message);
        }
    }

    private static final class CategoryProgress {
        final AtomicInteger doneFiles = new AtomicInteger();
        final LongAdder completedFileBytes = new LongAdder();
        final LongAdder doneChunks = new LongAdder();
        final AtomicLong activeFileBytes = new AtomicLong();
        final AtomicLong activeFileTotalChunks = new AtomicLong();
        final LongAdder activeFileDoneChunks = new LongAdder();

        long effectiveDoneBytes(long totalBytes) {
            long bytes = completedFileBytes.sum();
            long curTotal = activeFileTotalChunks.get();
            if (curTotal > 0) {
                long curDone = Math.min(curTotal, activeFileDoneChunks.sum());
                bytes += (long) ((activeFileBytes.get() * (double) curDone) / curTotal);
            }
            return totalBytes > 0 ? Math.min(totalBytes, bytes) : bytes;
        }
    }

    private ChunkPipeline() {
    }

    public static PipelineResult run(Options options) throws IOException {
        return run(options, ProgressListener.NONE);
    }

    public static PipelineResult run(Options options, ProgressListener listener) throws IOException {
        ProgressListener effectiveListener = listener != null ? listener : ProgressListener.NONE;
        long totalStart = System.nanoTime();
        // Do NOT initialize StandaloneDfu eagerly — pure 1.21.11 (4671) and 26.4.1 (5141) worlds
        // complete with zero DFU/Mojang initialization!

        List<AtomicFiles.DiscoveredDimension> dimensions = discoverDimensions(options.worldDir());
        int writeTimestamp = (int) (options.epochMillis() / 1000L);
        int threads = Math.max(1, options.threads());

        CategoryState[] catStates = new CategoryState[Category.values().length];
        List<RegionTask> allTasks = new ArrayList<>();
        for (Category category : Category.values()) {
            List<RegionTask> tasks = collectTasks(dimensions, category, options);
            long totalBytes = 0L;
            for (RegionTask t : tasks) {
                totalBytes += t.fileSize();
            }
            catStates[category.ordinal()] = new CategoryState(category, tasks.size(), totalBytes);
            allTasks.addAll(tasks);
        }

        boolean split2730 = isSplit2730Enabled();
        boolean split2975 = isSplit2975Enabled();
        boolean split3700 = isSplit3700Enabled();
        boolean split3839 = isSplit3839Enabled();
        AtomicLong posWarnings = new AtomicLong();
        AtomicLong posWarningsLogged = new AtomicLong();
        Object listenerLock = new Object();

        int nonEmptyCategories = 0;
        for (CategoryState cs : catStates) {
            if (cs.totalFiles > 0) {
                nonEmptyCategories++;
            }
        }
        boolean runUnified = !(threads <= 1 || allTasks.size() <= 1);
        boolean overlapped = runUnified && nonEmptyCategories > 1;
        for (CategoryState cs : catStates) {
            cs.overlapped = overlapped;
        }

        if (!runUnified) {
            for (Category category : Category.values()) {
                CategoryState cs = catStates[category.ordinal()];
                if (cs.totalFiles == 0) {
                    continue;
                }
                List<RegionTask> tasks = new ArrayList<>(cs.totalFiles);
                for (RegionTask t : allTasks) {
                    if (t.category() == category) {
                        tasks.add(t);
                    }
                }
                tasks.sort(Comparator.comparingLong(RegionTask::fileSize).reversed()
                        .thenComparing(RegionTask::dimensionId)
                        .thenComparingInt(RegionTask::rx)
                        .thenComparingInt(RegionTask::rz));
                long catStart = System.nanoTime();
                cs.startNanos.set(catStart);
                synchronized (listenerLock) {
                    effectiveListener.onCategoryStart(category, cs.totalFiles, cs.totalBytes);
                }
                Thread ticker = startProgressTicker(effectiveListener, listenerLock, catStates, category, catStart, false);
                try {
                    for (RegionTask task : tasks) {
                        processRegion(task, options, split2730, split2975, split3700, split3839, writeTimestamp, null,
                                cs.stats, posWarnings, posWarningsLogged, cs.progress, effectiveListener);
                        cs.remainingFiles.decrementAndGet();
                    }
                } finally {
                    stopTicker(ticker);
                }
                long catEnd = System.nanoTime();
                cs.endNanos.set(catEnd);
                cs.workNanos.add(catEnd - catStart);
                synchronized (listenerLock) {
                    effectiveListener.onCategoryFinish(
                            category, cs.totalFiles, cs.totalBytes, cs.stats.chunksTotal.get(),
                            (catEnd - catStart) / 1_000_000_000.0);
                }
            }
        } else {
            // Unified cross-category LPT scheduling: eliminates barriers between entities/poi/region
            // and enables cooperative tail chunk-stealing across heavy .mca files.
            allTasks.sort(Comparator.comparingLong(ChunkPipeline::estimatedTaskWeight).reversed()
                    .thenComparing(RegionTask::dimensionId)
                    .thenComparingInt(t -> t.category().ordinal())
                    .thenComparingInt(RegionTask::rx)
                    .thenComparingInt(RegionTask::rz));

            Category firstNonEmpty = null;
            for (CategoryState cs : catStates) {
                if (cs.totalFiles > 0) {
                    if (firstNonEmpty == null) {
                        firstNonEmpty = cs.category;
                    }
                }
            }
            if (firstNonEmpty != null) {
                CategoryState firstCs = catStates[firstNonEmpty.ordinal()];
                synchronized (listenerLock) {
                    effectiveListener.onCategoryStart(firstNonEmpty, firstCs.totalFiles, firstCs.totalBytes);
                }
            }

            AtomicInteger workerId = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "fastdfu-worker-" + workerId.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
            Thread ticker = startProgressTicker(effectiveListener, listenerLock, catStates, null, totalStart, overlapped);
            try {
                executeUnified(allTasks, catStates, options, split2730, split2975, split3700, split3839,
                        writeTimestamp, threads, pool, posWarnings, posWarningsLogged, effectiveListener, listenerLock);
            } finally {
                stopTicker(ticker);
                pool.shutdownNow();
            }
        }

        long totalPosWarnings = posWarnings.get();
        if (totalPosWarnings > MAX_PRINTED_POS_WARNINGS) {
            synchronized (listenerLock) {
                effectiveListener.onWarning("WARNING: Suppressed "
                        + (totalPosWarnings - MAX_PRINTED_POS_WARNINGS)
                        + " additional chunk position mismatch warnings (total=" + totalPosWarnings + ").");
            }
        }

        return new PipelineResult(
                dimensions.size(),
                catStates[Category.ENTITIES.ordinal()].freeze(),
                catStates[Category.POI.ordinal()].freeze(),
                catStates[Category.REGION.ordinal()].freeze(),
                totalPosWarnings,
                (System.nanoTime() - totalStart) / 1_000_000.0,
                overlapped);
    }

    private static long estimatedTaskWeight(RegionTask task) {
        long size = Math.max(1L, task.fileSize());
        return switch (task.category()) {
            case ENTITIES -> size * 5L;
            case REGION -> size;
            case POI -> Math.max(1L, size / 16L);
        };
    }

    private static final class CategoryState {
        final Category category;
        final int totalFiles;
        final long totalBytes;
        final AtomicInteger remainingFiles;
        final AtomicLong startNanos = new AtomicLong();
        final AtomicLong endNanos = new AtomicLong();
        final LongAdder workNanos = new LongAdder();
        volatile boolean overlapped;
        final MutableStats stats = new MutableStats();
        final CategoryProgress progress = new CategoryProgress();

        CategoryState(Category category, int totalFiles, long totalBytes) {
            this.category = category;
            this.totalFiles = totalFiles;
            this.totalBytes = totalBytes;
            this.remainingFiles = new AtomicInteger(totalFiles);
            this.stats.regionFiles.set(totalFiles);
        }

        void markStarted() {
            if (startNanos.get() == 0L) {
                startNanos.compareAndSet(0L, System.nanoTime());
            }
        }

        void markFileDone(long fileSize, AtomicInteger remainingTotal, ProgressListener listener, Object listenerLock) {
            progress.completedFileBytes.add(fileSize);
            progress.doneFiles.incrementAndGet();
            remainingTotal.decrementAndGet();
            if (remainingFiles.decrementAndGet() == 0) {
                long end = System.nanoTime();
                endNanos.set(end);
                long start = startNanos.get();
                double elapsedSec = start > 0L ? (end - start) / 1_000_000_000.0 : 0.0;
                double workSec = workNanos.sum() / 1_000_000_000.0;
                synchronized (listenerLock) {
                    listener.onCategoryFinish(
                            category, totalFiles, totalBytes, stats.chunksTotal.get(), elapsedSec, overlapped, workSec);
                }
            }
        }

        CategoryStats freeze() {
            long start = startNanos.get();
            long end = endNanos.get();
            double ms = (start > 0L && end >= start) ? (end - start) / 1_000_000.0 : 0.0;
            double workMs = workNanos.sum() / 1_000_000.0;
            return stats.freeze(ms, workMs);
        }
    }

    private static final class ActiveRegion {
        final RegionTask task;
        final CategoryState cs;
        List<McaFile.ChunkSlot> slots;
        final Set<Long> previousExternalKeys;
        final int count;
        ChunkOutcome[] outcomes;
        final AtomicInteger nextChunk = new AtomicInteger();
        final AtomicInteger remainingChunks;

        ActiveRegion(RegionTask task, CategoryState cs, List<McaFile.ChunkSlot> slots, Set<Long> previousExternalKeys) {
            this.task = task;
            this.cs = cs;
            this.slots = slots;
            this.previousExternalKeys = previousExternalKeys;
            this.count = slots.size();
            this.outcomes = new ChunkOutcome[count];
            this.remainingChunks = new AtomicInteger(count);
        }
    }

    private static void stopTicker(Thread ticker) {
        if (ticker != null) {
            ticker.interrupt();
            try {
                ticker.join(1_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static Thread startProgressTicker(
            ProgressListener listener,
            Object listenerLock,
            CategoryState[] catStates,
            Category fixedCategory,
            long pipelineStartNanos,
            boolean unifiedProgress) {
        if (listener == ProgressListener.NONE) {
            return null;
        }
        Thread ticker = new Thread(() -> {
            long intervalNanos = 500_000_000L;
            while (!Thread.currentThread().isInterrupted()) {
                LockSupport.parkNanos(intervalNanos);
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                if (unifiedProgress) {
                    CategoryState ent = catStates[Category.ENTITIES.ordinal()];
                    CategoryState poi = catStates[Category.POI.ordinal()];
                    CategoryState reg = catStates[Category.REGION.ordinal()];
                    int entDone = ent.progress.doneFiles.get();
                    int poiDone = poi.progress.doneFiles.get();
                    int regDone = reg.progress.doneFiles.get();
                    int doneFiles = entDone + poiDone + regDone;
                    int totalFiles = ent.totalFiles + poi.totalFiles + reg.totalFiles;
                    long doneBytes = ent.progress.effectiveDoneBytes(ent.totalBytes)
                            + poi.progress.effectiveDoneBytes(poi.totalBytes)
                            + reg.progress.effectiveDoneBytes(reg.totalBytes);
                    long totalBytes = ent.totalBytes + poi.totalBytes + reg.totalBytes;
                    long doneChunks = ent.progress.doneChunks.sum()
                            + poi.progress.doneChunks.sum()
                            + reg.progress.doneChunks.sum();
                    if (totalFiles == 0 || (ent.remainingFiles.get() <= 0
                            && poi.remainingFiles.get() <= 0 && reg.remainingFiles.get() <= 0)) {
                        continue;
                    }
                    double elapsedSec = (System.nanoTime() - pipelineStartNanos) / 1_000_000_000.0;
                    synchronized (listenerLock) {
                        if (ent.remainingFiles.get() > 0 || poi.remainingFiles.get() > 0 || reg.remainingFiles.get() > 0) {
                            listener.onUnifiedProgress(
                                    doneFiles, totalFiles, doneBytes, totalBytes, doneChunks,
                                    entDone, ent.totalFiles,
                                    poiDone, poi.totalFiles,
                                    regDone, reg.totalFiles,
                                    elapsedSec);
                        }
                    }
                    continue;
                }
                CategoryState active = null;
                if (fixedCategory != null) {
                    active = catStates[fixedCategory.ordinal()];
                } else {
                    for (CategoryState cs : catStates) {
                        if (cs.totalFiles > 0 && cs.remainingFiles.get() > 0 && cs.startNanos.get() > 0L) {
                            active = cs;
                            break;
                        }
                    }
                }
                if (active == null) {
                    continue;
                }
                long start = active.startNanos.get();
                if (start <= 0L || active.remainingFiles.get() <= 0) {
                    continue;
                }
                double elapsedSec = (System.nanoTime() - start) / 1_000_000_000.0;
                synchronized (listenerLock) {
                    if (active.remainingFiles.get() > 0) {
                        listener.onCategoryProgress(
                                active.category,
                                active.progress.doneFiles.get(),
                                active.totalFiles,
                                active.progress.effectiveDoneBytes(active.totalBytes),
                                active.totalBytes,
                                active.progress.doneChunks.sum(),
                                elapsedSec);
                    }
                }
            }
        }, "fastdfu-progress");
        ticker.setDaemon(true);
        ticker.start();
        return ticker;
    }

    private static List<AtomicFiles.DiscoveredDimension> discoverDimensions(Path worldDir) throws IOException {
        return AtomicFiles.discoverDimensions(worldDir);
    }

    private static List<RegionTask> collectTasks(
            List<AtomicFiles.DiscoveredDimension> dimensions,
            Category category,
            Options options) throws IOException {
        List<RegionTask> tasks = new ArrayList<>();
        for (AtomicFiles.DiscoveredDimension dim : dimensions) {
            Path folder = dim.dir().resolve(category.folderName);
            if (!Files.isDirectory(folder)) {
                continue;
            }
            String genId = category.usesContext ? options.dimensionGenerators().get(dim.id()) : null;
            String legacyGenId = null;
            if (category == Category.REGION && options.legacyStructures() != null && !options.legacyStructures().isEmpty()) {
                legacyGenId = options.legacyStructures().legacyGenerator(dim.id());
            }
            FastCompoundTag fastCtx = category.usesContext ? buildFastContextTag(dim.id(), genId) : null;
            FastCompoundTag fastCtx1493 = legacyGenId != null ? buildFastContextTag(dim.id(), legacyGenId) : null;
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
                            dim.id(), dim.dir(), category, file, coords.rx(), coords.rz(), size, genId, legacyGenId,
                            fastCtx, fastCtx1493));
                }
            }
        }
        return tasks;
    }

    private static void executeUnified(
            List<RegionTask> allTasks,
            CategoryState[] catStates,
            Options options,
            boolean split2730,
            boolean split2975,
            boolean split3700,
            boolean split3839,
            int writeTimestamp,
            int threads,
            ExecutorService pool,
            AtomicLong posWarnings,
            AtomicLong posWarningsLogged,
            ProgressListener listener,
            Object listenerLock) throws IOException {
        int totalTasks = allTasks.size();
        int workers = Math.min(threads, totalTasks > 0 ? totalTasks : 1);
        if (totalTasks < threads) {
            // Fewer files than cores: let all workers participate in chunk-stealing.
            workers = threads;
        }
        AtomicInteger nextRegion = new AtomicInteger();
        AtomicInteger remainingTotal = new AtomicInteger(totalTasks);
        ConcurrentLinkedQueue<ActiveRegion> activeRegions = new ConcurrentLinkedQueue<>();
        AtomicReference<Throwable> firstError = new AtomicReference<>();

        List<Callable<Void>> jobs = new ArrayList<>(workers);
        for (int w = 0; w < workers; w++) {
            jobs.add(() -> {
                try {
                    while (firstError.get() == null) {
                        int rIdx = nextRegion.getAndIncrement();
                        if (rIdx < totalTasks) {
                            RegionTask task = allTasks.get(rIdx);
                            CategoryState cs = catStates[task.category().ordinal()];
                            cs.markStarted();
                            cs.stats.bytesRead.addAndGet(task.fileSize());
                            long readStart = System.nanoTime();
                            McaFile mca = McaFile.read(task.mcaPath(), task.rx(), task.rz());
                            List<McaFile.ChunkSlot> slots = mca.presentChunks();
                            cs.workNanos.add(System.nanoTime() - readStart);
                            if (slots.isEmpty()) {
                                // Vanilla skips region files with 0 valid chunks even with --recreateRegionFiles.
                                cs.markFileDone(task.fileSize(), remainingTotal, listener, listenerLock);
                                continue;
                            }
                            cs.stats.chunksTotal.addAndGet(slots.size());
                            ActiveRegion ar = new ActiveRegion(task, cs, slots, mca.previousExternalKeys());
                            activeRegions.add(ar);
                            drainActiveRegion(ar, activeRegions, options, split2730, split2975, split3700, split3839,
                                    writeTimestamp, posWarnings, posWarningsLogged, remainingTotal, firstError,
                                    listener, listenerLock);
                            continue;
                        }
                        if (remainingTotal.get() <= 0) {
                            return null;
                        }
                        boolean didWork = false;
                        for (ActiveRegion ar : activeRegions) {
                            if (firstError.get() != null) {
                                return null;
                            }
                            if (ar.nextChunk.get() < ar.count) {
                                didWork = true;
                                drainActiveRegion(ar, activeRegions, options, split2730, split2975, split3700,
                                        split3839, writeTimestamp, posWarnings, posWarningsLogged, remainingTotal,
                                        firstError, listener, listenerLock);
                                break;
                            }
                        }
                        if (!didWork) {
                            if (remainingTotal.get() <= 0) {
                                return null;
                            }
                            LockSupport.parkNanos(200_000L);
                        }
                    }
                    return null;
                } catch (Throwable t) {
                    firstError.compareAndSet(null, t);
                    return null;
                }
            });
        }
        runAll(pool, jobs);
        Throwable err = firstError.get();
        if (err != null) {
            if (err instanceof IOException ioe) {
                throw ioe;
            }
            if (err instanceof RuntimeException re) {
                throw re;
            }
            if (err instanceof Error e) {
                throw e;
            }
            throw new IOException("Worker execution failed", err);
        }
    }

    private static void drainActiveRegion(
            ActiveRegion ar,
            ConcurrentLinkedQueue<ActiveRegion> activeRegions,
            Options options,
            boolean split2730,
            boolean split2975,
            boolean split3700,
            boolean split3839,
            int writeTimestamp,
            AtomicLong posWarnings,
            AtomicLong posWarningsLogged,
            AtomicInteger remainingTotal,
            AtomicReference<Throwable> firstError,
            ProgressListener listener,
            Object listenerLock) throws IOException {
        long sliceStart = System.nanoTime();
        boolean completedRegion = false;
        try {
            while (firstError.get() == null) {
                int i = ar.nextChunk.getAndIncrement();
                if (i >= ar.count) {
                    return;
                }
                ar.outcomes[i] = processChunk(
                        ar.task, ar.slots.get(i), options, split2730, split2975, split3700, split3839, writeTimestamp,
                        posWarningsLogged, listener);
                ar.cs.progress.doneChunks.increment();
                if (ar.remainingChunks.decrementAndGet() == 0) {
                    activeRegions.remove(ar);
                    completedRegion = true;
                    try {
                        finalizeRegion(ar.task, ar.slots, ar.previousExternalKeys, ar.outcomes, options, ar.cs.stats,
                                posWarnings);
                    } finally {
                        ar.outcomes = null;
                        ar.slots = null;
                    }
                    return;
                }
            }
        } finally {
            ar.cs.workNanos.add(System.nanoTime() - sliceStart);
            if (completedRegion) {
                ar.cs.markFileDone(ar.task.fileSize(), remainingTotal, listener, listenerLock);
            }
        }
    }

    private static void processRegion(
            RegionTask task,
            Options options,
            boolean split2730,
            boolean split2975,
            boolean split3700,
            boolean split3839,
            int writeTimestamp,
            ExecutorService unusedChunkPool,
            MutableStats stats,
            AtomicLong posWarnings,
            AtomicLong posWarningsLogged,
            CategoryProgress progress,
            ProgressListener listener) throws IOException {
        try {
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
            for (int i = 0; i < count; i++) {
                outcomes[i] = processChunk(
                        task, slots.get(i), options, split2730, split2975, split3700, split3839, writeTimestamp,
                        posWarningsLogged, listener);
            }
            progress.doneChunks.add(count);

            finalizeRegion(task, slots, mca.previousExternalKeys(), outcomes, options, stats, posWarnings);
        } finally {
            progress.completedFileBytes.add(task.fileSize());
            progress.doneFiles.incrementAndGet();
        }
    }

    private static void finalizeRegion(
            RegionTask task,
            List<McaFile.ChunkSlot> slots,
            Set<Long> previousExternalKeys,
            ChunkOutcome[] outcomes,
            Options options,
            MutableStats stats,
            AtomicLong posWarnings) throws IOException {
        int count = slots.size();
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
            long written = McaFile.writeAll(
                    task.mcaPath(), task.rx(), task.rz(), encodedList, staleMccKeys, previousExternalKeys);
            stats.regionFilesWritten.incrementAndGet();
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
            boolean split2730,
            boolean split2975,
            boolean split3700,
            boolean split3839,
            int writeTimestamp,
            AtomicLong posWarningsLogged,
            ProgressListener listener) throws IOException {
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
                if (outVersionId == RegionCodec.VERSION_NONE && compressed.data() == raw.data()) {
                    // Input came from RegionCodec's thread-local scratch buffer; copy before reuse.
                    byte[] owned = Arrays.copyOfRange(
                            compressed.data(), compressed.offset(), compressed.offset() + compressed.length());
                    compressed = new ByteSlice(owned, 0, owned.length);
                }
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
        boolean fastPathBailout = false;

        // Tier-3 zero-fix ENTITY_CHUNK bypass: V99 and V1460 define identical
        // optionalFields("Entities", list(ENTITY_TREE)) schemas and zero direct ENTITY_CHUNK
        // fixers exist in Minecraft history.
        if (options.mode() == Mode.FAST
                && category == Category.ENTITIES
                && effectiveInputVer >= StandaloneDfu.FAST_NBTOPS_MIN_VERSION
                && effectiveInputVer < targetVersion
                && isEmptyEntityChunk(fastTag)) {
            if (fastTag.get("Entities") instanceof FastListTag entities) {
                entities.setEmptyElementType(FastTag.TAG_END);
            }
            fastTag.putInt("DataVersion", targetVersion);
            McaFile.EncodedChunk enc = encodeChunk(
                    slot, writeTimestamp, outVersionId, fastTag, options.deflateLevel());
            return new ChunkOutcome(enc, true, false, true, false, false, false);
        }

        // Tier-3A zero-DFU single-pass fast paths for 1.21.11 (4671) and 1.20.6 (3839) -> 26.4.1 (5141)!
        if (options.mode() == Mode.FAST
                && targetVersion == FastPath1_21_11.TO_VERSION
                && legacy == null) {
            if (category == Category.REGION && FastPath1_21_11.canHandleChunk(effectiveInputVer)) {
                fastTag = FastPath1_21_11.upgradeChunk(
                        fastTag, effectiveInputVer, task.dimensionId(), options.eraseCache());
                posWarning = verifyChunkPosFast(slot.chunkX(), slot.chunkZ(), fastTag, posWarningsLogged, listener);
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
                    posWarning = verifyChunkPosFast(slot.chunkX(), slot.chunkZ(), upgraded, posWarningsLogged, listener);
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
            return upgradeWithFastOps(
                    task, slot, options, split2730, split2975, split3700, split3839, writeTimestamp, outVersionId,
                    fastTag, rawVersionFast, legacy, fastPathBailout, posWarningsLogged, listener);
        }
        return upgradeWithVanillaDfu(
                task, slot, options, writeTimestamp, outVersionId,
                fastTag, legacy, fastPathBailout, posWarningsLogged, listener);
    }

    private static boolean isEmptyEntityChunk(FastCompoundTag tag) {
        FastTag entities = tag.get("Entities");
        return entities == null || (entities instanceof FastListTag list && list.isEmpty());
    }

    /**
     * In single-shot DFU ({@code from -> 5141}), V4301 {@code EquipmentFormatFix} removes
     * {@code ArmorItems}, {@code HandItems}, {@code body_armor_item}, and {@code saddle} from
     * {@code ENTITY_EQUIPMENT} so the raw input-version ({@code Count}) tags survive in the entity
     * remainder. Splitting at {@code 3700} or {@code 3839} overwrites those fields with V3833
     * componentized items ({@code count}) before V4301 runs. Bypass both splits for any chunk
     * carrying non-empty legacy equipment (including pre-3808 {@code ArmorItem}/{@code DecorItem},
     * pre-4300 {@code SaddleItem}, and pre-110 {@code Equipment}/{@code Saddle}) so output stays
     * 100% identical to vanilla {@code 26.4.1}.
     */
    private static boolean hasLegacyEquipment(FastCompoundTag tag, Category category, int preFixVer) {
        boolean checkPre110 = preFixVer < 110;
        if (category == Category.ENTITIES) {
            return entityListHasLegacyEquipment(tag.getList("Entities"), checkPre110);
        }
        if (category != Category.REGION) {
            return false;
        }
        if (preFixVer < 2844) {
            FastCompoundTag level = tag.getCompound("Level");
            if (level == null) {
                return false;
            }
            return entityListHasLegacyEquipment(level.getList("Entities"), checkPre110)
                    || blockEntityListHasLegacyEquipment(level.getList("TileEntities"), checkPre110);
        }
        return entityListHasLegacyEquipment(tag.getList("entities"), checkPre110)
                || blockEntityListHasLegacyEquipment(tag.getList("block_entities"), checkPre110);
    }

    private static boolean entityListHasLegacyEquipment(FastListTag entities, boolean checkPre110) {
        if (entities == null || entities.isEmpty()) {
            return false;
        }
        for (int i = 0, n = entities.size(); i < n; i++) {
            if (entities.get(i) instanceof FastCompoundTag entity && entityHasLegacyEquipment(entity, checkPre110)) {
                return true;
            }
        }
        return false;
    }

    private static boolean blockEntityListHasLegacyEquipment(FastListTag blockEntities, boolean checkPre110) {
        if (blockEntities == null || blockEntities.isEmpty()) {
            return false;
        }
        for (int i = 0, n = blockEntities.size(); i < n; i++) {
            if (!(blockEntities.get(i) instanceof FastCompoundTag be)) {
                continue;
            }
            FastListTag bees = be.getList("bees");
            if (bees == null) {
                bees = be.getList("Bees");
            }
            if (bees != null && !bees.isEmpty()) {
                for (int j = 0, m = bees.size(); j < m; j++) {
                    if (bees.get(j) instanceof FastCompoundTag bee) {
                        FastCompoundTag ed = bee.getCompound("entity_data");
                        if (ed == null) {
                            ed = bee.getCompound("EntityData");
                        }
                        if (ed != null && entityHasLegacyEquipment(ed, checkPre110)) {
                            return true;
                        }
                    }
                }
            }
            FastCompoundTag spawnData = be.getCompound("SpawnData");
            if (spawnData != null) {
                FastCompoundTag spawnEntity = spawnData.getCompound("entity");
                if (entityHasLegacyEquipment(spawnEntity != null ? spawnEntity : spawnData, checkPre110)) {
                    return true;
                }
            }
            if (spawnPotentialsHaveLegacyEquipment(be.getList("SpawnPotentials"), checkPre110)) {
                return true;
            }
            if (trialSpawnerConfigHasLegacyEquipment(be, checkPre110)
                    || trialSpawnerConfigHasLegacyEquipment(be.getCompound("normal_config"), checkPre110)
                    || trialSpawnerConfigHasLegacyEquipment(be.getCompound("ominous_config"), checkPre110)) {
                return true;
            }
        }
        return false;
    }

    private static boolean trialSpawnerConfigHasLegacyEquipment(FastCompoundTag cfg, boolean checkPre110) {
        if (cfg == null) {
            return false;
        }
        FastCompoundTag tsSpawn = cfg.getCompound("spawn_data");
        if (tsSpawn != null) {
            FastCompoundTag ent = tsSpawn.getCompound("entity");
            if (ent != null && entityHasLegacyEquipment(ent, checkPre110)) {
                return true;
            }
        }
        return spawnPotentialsHaveLegacyEquipment(cfg.getList("spawn_potentials"), checkPre110);
    }

    private static boolean spawnPotentialsHaveLegacyEquipment(FastListTag potentials, boolean checkPre110) {
        if (potentials == null || potentials.isEmpty()) {
            return false;
        }
        for (int j = 0, m = potentials.size(); j < m; j++) {
            if (potentials.get(j) instanceof FastCompoundTag pot) {
                FastCompoundTag data = pot.getCompound("data");
                FastCompoundTag ent = data != null ? data.getCompound("entity") : pot.getCompound("Entity");
                if (ent != null && entityHasLegacyEquipment(ent, checkPre110)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean entityHasLegacyEquipment(FastCompoundTag entity, boolean checkPre110) {
        if (hasNonEmptyItemInList(entity.getList("HandItems"))
                || hasNonEmptyItemInList(entity.getList("ArmorItems"))
                || isNonEmptyTag(entity.get("body_armor_item"))
                || isNonEmptyTag(entity.get("saddle"))
                || isNonEmptyTag(entity.get("ArmorItem"))
                || isNonEmptyTag(entity.get("DecorItem"))
                || isNonEmptyTag(entity.get("SaddleItem"))
                || (checkPre110 && (isNonEmptyTag(entity.get("Equipment")) || entity.getByte("Saddle", (byte) 0) != 0))) {
            return true;
        }
        return entityListHasLegacyEquipment(entity.getList("Passengers"), checkPre110);
    }

    private static boolean hasNonEmptyItemInList(FastListTag list) {
        if (list == null || list.isEmpty()) {
            return false;
        }
        for (int i = 0, n = list.size(); i < n; i++) {
            if (isNonEmptyTag(list.get(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNonEmptyTag(FastTag tag) {
        return tag != null && !(tag instanceof FastCompoundTag c && c.isEmpty());
    }

    private static ChunkOutcome upgradeWithFastOps(
            RegionTask task,
            McaFile.ChunkSlot slot,
            Options options,
            boolean split2730,
            boolean split2975,
            boolean split3700,
            boolean split3839,
            int writeTimestamp,
            int outVersionId,
            FastCompoundTag fastTag,
            int rawVersionFast,
            FastFileFixer.LegacyStructureData legacy,
            boolean fastPathBailout,
            AtomicLong posWarningsLogged,
            ProgressListener listener) throws IOException {
        Category category = task.category();
        int targetVersion = options.targetVersion();
        boolean modified = false;
        boolean legacyMerged = false;
        boolean posWarning = false;
        boolean fastPath = false;

        if (legacy != null) {
            fastTag = upgradeChunkTagFast(
                    fastTag,
                    category.dataFixType(),
                    category.defaultVersion,
                    task.fastContextTag1493(),
                    FastFileFixer.LEGACY_STRUCTURE_FIX_VERSION);
            legacy.mergeInto(fastTag);
            modified = true;
            legacyMerged = true;
        }

        int preFixVer = fastTag.getInt("DataVersion", category.defaultVersion);
        FastCompoundTag ctx = category.usesContext ? task.fastContextTag() : null;
        // POI_CHUNK bypasses split-2730/2975/3700/3839 (POI_ZERO_FIX_MIN_VERSION=3097 or direct DFU).
        boolean eligibleSplit = options.mode() == Mode.FAST
                && targetVersion == FastPath1_17_1.TARGET_VERSION
                && (category == Category.REGION || category == Category.ENTITIES);
        boolean canSplit2730 = split2730 && eligibleSplit && preFixVer <= FastPath1_17_1.SOURCE_VERSION;
        boolean canSplit2975 = split2975 && eligibleSplit && preFixVer <= FastPath1_18_2.SOURCE_VERSION;
        boolean canSplit3700 = split3700 && eligibleSplit && preFixVer <= FastPath1_20_4.SOURCE_VERSION;
        boolean canSplit3839 = split3839 && eligibleSplit && preFixVer < FastPath1_20_6.FROM_VERSION;

        // Exact 2730, 2975, and 3700 invoke FastPath1_17_1 / 1_18_2 / 1_20_4 directly so they can
        // handle legacy equipment zero-DFU via EquipRestoreLog; any DFU split checks legacyEquip first.
        if (canSplit2730 && preFixVer == FastPath1_17_1.SOURCE_VERSION) {
            FastCompoundTag upgraded = tryFastPath1171(
                    category, fastTag, task.dimensionId(), task.generatorId(), options.eraseCache());
            if (upgraded != null) {
                fastTag = upgraded;
                fastPath = true;
            } else {
                fastPathBailout = true;
                boolean allow = !hasLegacyEquipment(fastTag, category, preFixVer);
                fastTag = runSplitFallback(task, category, options, fastTag, targetVersion,
                        allow && canSplit2975, allow && canSplit3700, allow && canSplit3839);
            }
        } else if (canSplit2975 && preFixVer == FastPath1_18_2.SOURCE_VERSION) {
            FastCompoundTag upgraded = tryFastPath1182(category, fastTag, task.dimensionId(), options.eraseCache());
            if (upgraded != null) {
                fastTag = upgraded;
                fastPath = true;
            } else {
                fastPathBailout = true;
                boolean allow = !hasLegacyEquipment(fastTag, category, preFixVer);
                fastTag = runSplitFallback(task, category, options, fastTag, targetVersion,
                        false, allow && canSplit3700, allow && canSplit3839);
            }
        } else if (canSplit3700 && preFixVer == FastPath1_20_4.SOURCE_VERSION) {
            FastCompoundTag upgraded = tryFastPath1204(category, fastTag, task.dimensionId(), options.eraseCache());
            if (upgraded != null) {
                fastTag = upgraded;
                fastPath = true;
            } else {
                fastPathBailout = true;
                boolean allow = !hasLegacyEquipment(fastTag, category, preFixVer);
                fastTag = runSplitFallback(task, category, options, fastTag, targetVersion,
                        false, false, allow && canSplit3839);
            }
        } else {
            boolean legacyEquip = (canSplit2730 || canSplit2975 || canSplit3700 || canSplit3839)
                    && hasLegacyEquipment(fastTag, category, preFixVer);
            if (legacyEquip) {
                fastPathBailout = true;
                if (preFixVer < targetVersion) {
                    fastTag = upgradeChunkTagFast(
                            fastTag, category.dataFixType(), category.defaultVersion, ctx, targetVersion);
                }
                if (category == Category.REGION && options.eraseCache()) {
                    modified |= eraseCacheFast(fastTag);
                }
            } else if (canSplit2730) {
                fastTag = upgradeChunkTagFast(
                        fastTag, category.dataFixType(), category.defaultVersion, ctx, FastPath1_17_1.SOURCE_VERSION);
                FastCompoundTag upgraded = tryFastPath1171(
                        category, fastTag, task.dimensionId(), task.generatorId(), options.eraseCache());
                if (upgraded != null) {
                    fastTag = upgraded;
                    fastPath = true;
                } else {
                    fastPathBailout = true;
                    fastTag = runSplitFallback(task, category, options, fastTag, targetVersion,
                            canSplit2975, canSplit3700, canSplit3839);
                }
            } else if (canSplit2975) {
                fastTag = upgradeChunkTagFast(
                        fastTag, category.dataFixType(), category.defaultVersion, ctx, FastPath1_18_2.SOURCE_VERSION);
                FastCompoundTag upgraded = tryFastPath1182(category, fastTag, task.dimensionId(), options.eraseCache());
                if (upgraded != null) {
                    fastTag = upgraded;
                    fastPath = true;
                } else {
                    fastPathBailout = true;
                    fastTag = runSplitFallback(task, category, options, fastTag, targetVersion,
                            false, canSplit3700, canSplit3839);
                }
            } else if (canSplit3700) {
                fastTag = upgradeChunkTagFast(
                        fastTag, category.dataFixType(), category.defaultVersion, ctx, FastPath1_20_4.SOURCE_VERSION);
                FastCompoundTag upgraded = tryFastPath1204(category, fastTag, task.dimensionId(), options.eraseCache());
                if (upgraded != null) {
                    fastTag = upgraded;
                    fastPath = true;
                } else {
                    fastPathBailout = true;
                    fastTag = runSplitFallback(task, category, options, fastTag, targetVersion,
                            false, false, canSplit3839);
                }
            } else if (canSplit3839) {
                fastTag = upgradeChunkTagFast(
                        fastTag, category.dataFixType(), category.defaultVersion, ctx, FastPath1_20_6.FROM_VERSION);
                FastCompoundTag upgraded = tryFastPath1206(category, fastTag, task.dimensionId(), options.eraseCache());
                if (upgraded != null) {
                    fastTag = upgraded;
                    fastPath = true;
                } else {
                    fastPathBailout = true;
                    fastTag = runSplitFallback(task, category, options, fastTag, targetVersion,
                            false, false, false);
                }
            } else {
                if (preFixVer < targetVersion) {
                    fastTag = upgradeChunkTagFast(
                            fastTag, category.dataFixType(), category.defaultVersion, ctx, targetVersion);
                }
                if (category == Category.REGION && options.eraseCache()) {
                    modified |= eraseCacheFast(fastTag);
                }
            }
        }
        if (category == Category.REGION) {
            posWarning = verifyChunkPosFast(slot.chunkX(), slot.chunkZ(), fastTag, posWarningsLogged, listener);
        }

        modified |= (rawVersionFast < targetVersion);
        if (!modified && !options.recreateRegionFiles()) {
            return new ChunkOutcome(keepSlot(slot), false, false, false, fastPathBailout, false, posWarning);
        }

        McaFile.EncodedChunk enc = encodeChunk(
                slot, writeTimestamp, outVersionId, fastTag, options.deflateLevel());
        return new ChunkOutcome(enc, true, false, fastPath, fastPathBailout, legacyMerged, posWarning);
    }

    private static FastCompoundTag tryFastPath1171(
            Category category, FastCompoundTag fastTag, String dimensionId, String generatorId, boolean eraseCache) {
        return category == Category.REGION
                ? FastPath1_17_1.tryUpgradeChunkTo5141(fastTag, dimensionId, generatorId, eraseCache)
                : FastPath1_17_1.tryUpgradeEntityChunkTo5141(fastTag, dimensionId);
    }

    private static FastCompoundTag tryFastPath1182(
            Category category, FastCompoundTag fastTag, String dimensionId, boolean eraseCache) {
        return category == Category.REGION
                ? FastPath1_18_2.tryUpgradeChunkTo5141(fastTag, dimensionId, eraseCache)
                : FastPath1_18_2.tryUpgradeEntityChunkTo5141(fastTag, dimensionId);
    }

    private static FastCompoundTag tryFastPath1204(
            Category category, FastCompoundTag fastTag, String dimensionId, boolean eraseCache) {
        return category == Category.REGION
                ? FastPath1_20_4.tryUpgradeChunkTo5141(fastTag, dimensionId, eraseCache)
                : FastPath1_20_4.tryUpgradeEntityChunkTo5141(fastTag, dimensionId);
    }

    private static FastCompoundTag tryFastPath1206(
            Category category, FastCompoundTag fastTag, String dimensionId, boolean eraseCache) {
        return category == Category.REGION
                ? FastPath1_20_6.tryUpgradeChunkTo5141(fastTag, FastPath1_20_6.FROM_VERSION, dimensionId, eraseCache)
                : FastPath1_20_6.tryUpgradeEntityChunkTo5141(fastTag, FastPath1_20_6.FROM_VERSION);
    }

    private static FastCompoundTag runSplitFallback(
            RegionTask task,
            Category category,
            Options options,
            FastCompoundTag fastTag,
            int targetVersion,
            boolean try2975,
            boolean try3700,
            boolean try3839) {
        FastCompoundTag ctx = category.usesContext ? task.fastContextTag() : null;
        if (try2975) {
            fastTag = upgradeChunkTagFast(
                    fastTag, category.dataFixType(), category.defaultVersion, ctx, FastPath1_18_2.SOURCE_VERSION);
            FastCompoundTag up = tryFastPath1182(category, fastTag, task.dimensionId(), options.eraseCache());
            if (up != null) {
                return up;
            }
        }
        if (try3700) {
            fastTag = upgradeChunkTagFast(
                    fastTag, category.dataFixType(), category.defaultVersion, ctx, FastPath1_20_4.SOURCE_VERSION);
            FastCompoundTag up = tryFastPath1204(category, fastTag, task.dimensionId(), options.eraseCache());
            if (up != null) {
                return up;
            }
        }
        if (try3839) {
            fastTag = upgradeChunkTagFast(
                    fastTag, category.dataFixType(), category.defaultVersion, ctx, FastPath1_20_6.FROM_VERSION);
            FastCompoundTag up = tryFastPath1206(category, fastTag, task.dimensionId(), options.eraseCache());
            if (up != null) {
                return up;
            }
        }
        fastTag = upgradeChunkTagFast(fastTag, category.dataFixType(), category.defaultVersion, ctx, targetVersion);
        if (category == Category.REGION && options.eraseCache()) {
            eraseCacheFast(fastTag);
        }
        return fastTag;
    }

    private static ChunkOutcome upgradeWithVanillaDfu(
            RegionTask task,
            McaFile.ChunkSlot slot,
            Options options,
            int writeTimestamp,
            int outVersionId,
            FastCompoundTag fastTag,
            FastFileFixer.LegacyStructureData legacy,
            boolean fastPathBailout,
            AtomicLong posWarningsLogged,
            ProgressListener listener) throws IOException {
        Category category = task.category();
        int targetVersion = options.targetVersion();
        boolean modified = false;
        boolean legacyMerged = false;
        boolean posWarning = false;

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

        int preFixVer = tag.getIntOr("DataVersion", category.defaultVersion);
        if (category == Category.REGION) {
            if (preFixVer < targetVersion) {
                tag = upgradeChunkTag(tag, category.dataFixType(), category.defaultVersion, task.contextTag(), targetVersion);
            }
            posWarning = verifyChunkPos(slot.chunkX(), slot.chunkZ(), tag, posWarningsLogged, listener);
            if (options.eraseCache()) {
                modified |= eraseCache(tag);
            }
        } else if (preFixVer < targetVersion) {
            tag = upgradeChunkTag(tag, category.dataFixType(), category.defaultVersion, null, targetVersion);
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

    private static boolean verifyChunkPosFast(
            int chunkX, int chunkZ, FastCompoundTag tag, AtomicLong posWarningsLogged, ProgressListener listener) {
        int xPos = tag.getInt("xPos", 0);
        int zPos = tag.getInt("zPos", 0);
        if (xPos != chunkX || zPos != chunkZ) {
            if (posWarningsLogged.get() < MAX_PRINTED_POS_WARNINGS
                    && posWarningsLogged.incrementAndGet() <= MAX_PRINTED_POS_WARNINGS) {
                listener.onWarning("WARNING: Chunk position mismatch at (" + chunkX + ", " + chunkZ
                        + "), tag has xPos=" + xPos + ", zPos=" + zPos);
            }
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

    private static boolean verifyChunkPos(
            int chunkX, int chunkZ, CompoundTag tag, AtomicLong posWarningsLogged, ProgressListener listener) {
        int xPos = tag.getIntOr("xPos", 0);
        int zPos = tag.getIntOr("zPos", 0);
        if (xPos != chunkX || zPos != chunkZ) {
            if (posWarningsLogged.get() < MAX_PRINTED_POS_WARNINGS
                    && posWarningsLogged.incrementAndGet() <= MAX_PRINTED_POS_WARNINGS) {
                listener.onWarning("WARNING: Chunk position mismatch at (" + chunkX + ", " + chunkZ
                        + "), tag has xPos=" + xPos + ", zPos=" + zPos);
            }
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
