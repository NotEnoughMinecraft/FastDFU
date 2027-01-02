package net.notenoughminecraft.fastdfu.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import net.notenoughminecraft.fastdfu.dfu.ChunkPipeline;
import net.notenoughminecraft.fastdfu.dfu.DfuPatchAgent;
import net.notenoughminecraft.fastdfu.dfu.FastFileFixer;
import net.notenoughminecraft.fastdfu.dfu.StandaloneDfu;
import net.notenoughminecraft.fastdfu.io.RegionCodec;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastNbtIo;

/**
 * CLI entry point for FastDFU (standalone Minecraft Java Edition 26.4.1 save upgrader).
 */
public final class FastDfuMain {
    private static final class Config {
        Path world;
        Path out;
        int threads = Runtime.getRuntime().availableProcessors();
        int deflateLevel = RegionCodec.DEFAULT_DEFLATE_LEVEL;
        ChunkPipeline.CompressionOverride compression = ChunkPipeline.CompressionOverride.KEEP;
        boolean eraseCache;
        boolean recreateRegionFiles;
        ChunkPipeline.Mode mode = ChunkPipeline.Mode.FAST;
        Long fixedEpochMs;
        ChunkPipeline.FastNbtOpsMode fastNbtOpsMode = ChunkPipeline.FastNbtOpsMode.AUTO;
        boolean split1452;
        Path statsPath;
        boolean aotWarmup;
    }

    private FastDfuMain() {
    }

    public static void main(String[] args) {
        try {
            Config cfg = parseArgs(args);
            if (cfg == null) {
                return;
            }
            if (cfg.aotWarmup) {
                runAotWarmup();
                return;
            }
            runUpgrade(cfg);
        } catch (IllegalArgumentException e) {
            System.err.println("ERROR: " + e.getMessage());
            System.err.println("Run with --help for usage.");
            System.exit(2);
        } catch (Exception e) {
            System.err.println("ERROR: " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void runAotWarmup() throws IOException {
        StandaloneDfu.ensureInitialized();
        byte[] empty = FastNbtIo.write(new FastCompoundTag());
        FastNbtIo.read(empty, 0, empty.length);
        RegionCodec.compress(RegionCodec.VERSION_DEFLATE, empty, 0, empty.length, RegionCodec.DEFAULT_DEFLATE_LEVEL);
        System.out.printf(Locale.ROOT, "FastDFU AOT warmup complete (init=%.1f ms, libdeflate=%s)%n",
                StandaloneDfu.initMs(), RegionCodec.LIBDEFLATE_AVAILABLE);
    }

    private static void runUpgrade(Config cfg) throws IOException {
        long wallStart = System.nanoTime();
        long epochMillis = cfg.fixedEpochMs != null ? cfg.fixedEpochMs : System.currentTimeMillis();
        Path workDir = cfg.out != null ? cfg.out : cfg.world;
        boolean copyNeeded = !cfg.world.toAbsolutePath().normalize().equals(workDir.toAbsolutePath().normalize());

        // Stage copy / hardlink clone if --out differs from --world.
        if (copyNeeded) {
            ProgressLogger.log("Preparing world directory: " + cfg.world + " -> " + workDir);
        }
        long copyStart = System.nanoTime();
        FastFileFixer.prepareWorkDirectory(cfg.world, workDir);
        double copyMs = (System.nanoTime() - copyStart) / 1_000_000.0;
        if (copyNeeded) {
            ProgressLogger.log("Prepared world directory in " + ProgressLogger.formatDuration(copyMs / 1000.0) + ".");
        }

        // Lazy DFU init: pure 1.21.11 (4671) and 26.4.1 (5141) worlds in fast mode NEVER load
        // DataFixers, SharedConstants, or Log4j2!
        boolean allowFastPath = cfg.mode == ChunkPipeline.Mode.FAST;

        // Exact FileFixerUpper pass (with fused 1493 legacy structure collection).
        ProgressLogger.log("Scanning level.dat and running file fixes...");
        FastFileFixer.FileFixResult fileFix = FastFileFixer.run(
                workDir,
                StandaloneDfu.TARGET_WORLD_VERSION,
                cfg.deflateLevel,
                epochMillis,
                allowFastPath);
        ProgressLogger.log(String.format(Locale.ROOT,
                "File fixes done in %s (DataVersion=%d, fileFixes=%s, legacyChunks=%d).",
                ProgressLogger.formatDuration(fileFix.durationMs() / 1000.0),
                fileFix.initialDataVersion(),
                fileFix.fileFixesRan(),
                fileFix.legacyStructures().totalAffectedChunks()));

        boolean split2730Enabled = ChunkPipeline.isSplit2730Enabled();
        boolean split2975Enabled = ChunkPipeline.isSplit2975Enabled();
        boolean split3700Enabled = ChunkPipeline.isSplit3700Enabled();
        boolean split3839Enabled = ChunkPipeline.isSplit3839Enabled();
        boolean useSplit2730 = allowFastPath
                && split2730Enabled
                && cfg.fastNbtOpsMode != ChunkPipeline.FastNbtOpsMode.FALSE
                && StandaloneDfu.TARGET_WORLD_VERSION == net.notenoughminecraft.fastdfu.fastpath.FastPath1_17_1.TARGET_VERSION;
        boolean useSplit2975 = allowFastPath
                && split2975Enabled
                && cfg.fastNbtOpsMode != ChunkPipeline.FastNbtOpsMode.FALSE
                && StandaloneDfu.TARGET_WORLD_VERSION == net.notenoughminecraft.fastdfu.fastpath.FastPath1_18_2.TARGET_VERSION;
        boolean useSplit3700 = allowFastPath
                && split3700Enabled
                && cfg.fastNbtOpsMode != ChunkPipeline.FastNbtOpsMode.FALSE
                && StandaloneDfu.TARGET_WORLD_VERSION == net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_4.TARGET_VERSION;
        boolean useSplit3839 = allowFastPath
                && split3839Enabled
                && cfg.fastNbtOpsMode != ChunkPipeline.FastNbtOpsMode.FALSE
                && StandaloneDfu.TARGET_WORLD_VERSION == net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_6.TO_VERSION;

        // Single-threaded DFU init & prewarm ONLY when chunk DFU is expected BEFORE parallel fanout.
        // For 1.20.6 (3839), 1.20.4 (3700), 1.18.2 (2975), and 1.17.1 (2730), direct fast paths
        // handle chunks zero-DFU and any rare bailout warms lazily under StandaloneDfu.prewarmIfNeeded().
        long prewarmStart = System.nanoTime();
        boolean needsDfu = !allowFastPath
                || (fileFix.initialDataVersion() >= 0
                && fileFix.initialDataVersion() < StandaloneDfu.TARGET_WORLD_VERSION
                && fileFix.initialDataVersion() != net.notenoughminecraft.fastdfu.fastpath.FastPath1_21_11.FROM_VERSION
                && fileFix.initialDataVersion() != net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_6.FROM_VERSION
                && (!useSplit3700 || fileFix.initialDataVersion() != net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_4.SOURCE_VERSION)
                && (!useSplit2975 || fileFix.initialDataVersion() != net.notenoughminecraft.fastdfu.fastpath.FastPath1_18_2.SOURCE_VERSION)
                && (!useSplit2730 || fileFix.initialDataVersion() != net.notenoughminecraft.fastdfu.fastpath.FastPath1_17_1.SOURCE_VERSION));
        if (needsDfu) {
            ProgressLogger.log("Initializing Mojang DFU (from DataVersion=" + fileFix.initialDataVersion() + ")...");
            StandaloneDfu.ensureInitialized();
            Set<Integer> chunkVersions = new HashSet<>(fileFix.observedVersions());
            if (!fileFix.legacyStructures().isEmpty()) {
                chunkVersions.add(FastFileFixer.LEGACY_STRUCTURE_FIX_VERSION);
            }
            if (cfg.split1452) {
                chunkVersions.add(StandaloneDfu.FAST_NBTOPS_MIN_VERSION);
            }

            Set<Integer> poiNbtVersions = new HashSet<>();
            Set<Integer> poiFastVersions = new HashSet<>();
            if (fileFix.initialDataVersion() >= 0 && fileFix.initialDataVersion() < ChunkPipeline.POI_ZERO_FIX_MIN_VERSION) {
                if (cfg.fastNbtOpsMode == ChunkPipeline.FastNbtOpsMode.TRUE) {
                    poiFastVersions.add(ChunkPipeline.POI_DEFAULT_VERSION);
                } else {
                    poiNbtVersions.add(ChunkPipeline.POI_DEFAULT_VERSION);
                }
            }
            for (Integer v : fileFix.observedVersions()) {
                if (v == null || v >= StandaloneDfu.TARGET_WORLD_VERSION) {
                    continue;
                }
                if (allowFastPath && v >= ChunkPipeline.POI_ZERO_FIX_MIN_VERSION) {
                    continue;
                }
                boolean poiFast = cfg.fastNbtOpsMode == ChunkPipeline.FastNbtOpsMode.TRUE
                        || (allowFastPath && cfg.fastNbtOpsMode == ChunkPipeline.FastNbtOpsMode.AUTO
                        && v >= StandaloneDfu.FAST_NBTOPS_MIN_VERSION);
                if (poiFast) {
                    poiFastVersions.add(v);
                } else {
                    poiNbtVersions.add(v);
                }
            }

            Set<Integer> nbtTo1452 = new HashSet<>();
            Set<Integer> nbtToTarget = new HashSet<>();
            Set<Integer> fastTo2730 = new HashSet<>();
            Set<Integer> fastTo2975 = new HashSet<>();
            Set<Integer> fastTo3700 = new HashSet<>();
            Set<Integer> fastTo3839 = new HashSet<>();
            Set<Integer> fastToTarget = new HashSet<>();
            boolean activeSplit1452 = cfg.split1452 && allowFastPath
                    && cfg.fastNbtOpsMode != ChunkPipeline.FastNbtOpsMode.FALSE;

            for (Integer v : chunkVersions) {
                if (v == null || v >= StandaloneDfu.TARGET_WORLD_VERSION) {
                    continue;
                }
                if (allowFastPath
                        && (v == net.notenoughminecraft.fastdfu.fastpath.FastPath1_21_11.FROM_VERSION
                        || v == net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_6.FROM_VERSION
                        || (useSplit3700 && v == net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_4.SOURCE_VERSION)
                        || (useSplit2975 && v == net.notenoughminecraft.fastdfu.fastpath.FastPath1_18_2.SOURCE_VERSION)
                        || (useSplit2730 && v == net.notenoughminecraft.fastdfu.fastpath.FastPath1_17_1.SOURCE_VERSION))) {
                    continue;
                }
                if (activeSplit1452 && v < StandaloneDfu.FAST_NBTOPS_MIN_VERSION) {
                    nbtTo1452.add(v);
                    continue;
                }
                boolean useFast = cfg.fastNbtOpsMode == ChunkPipeline.FastNbtOpsMode.TRUE
                        || (allowFastPath && cfg.fastNbtOpsMode == ChunkPipeline.FastNbtOpsMode.AUTO
                        && v >= StandaloneDfu.FAST_NBTOPS_MIN_VERSION);
                if (!useFast) {
                    nbtToTarget.add(v);
                } else if (useSplit2730 && v < ChunkPipeline.SPLIT_2730_VERSION) {
                    fastTo2730.add(v);
                } else if (useSplit2975 && v < ChunkPipeline.SPLIT_2975_VERSION) {
                    fastTo2975.add(v);
                } else if (useSplit3700 && v < ChunkPipeline.SPLIT_3700_VERSION) {
                    fastTo3700.add(v);
                } else if (useSplit3839 && v < ChunkPipeline.SPLIT_3839_VERSION) {
                    fastTo3839.add(v);
                } else {
                    fastToTarget.add(v);
                }
            }

            // Warm NbtOps paths before FastNbtOps paths so 1-slot {ops, ...} caches in
            // Fold/Comp/Apply end up primed for FastNbtOps before parallel worker fanout.
            if (!nbtTo1452.isEmpty()) {
                StandaloneDfu.prewarmChunkAndEntityTypes(nbtTo1452, StandaloneDfu.FAST_NBTOPS_MIN_VERSION, false);
            }
            if (!nbtToTarget.isEmpty()) {
                StandaloneDfu.prewarmChunkAndEntityTypes(nbtToTarget, StandaloneDfu.TARGET_WORLD_VERSION, false);
            }
            if (!poiNbtVersions.isEmpty()) {
                StandaloneDfu.prewarmPoiTypes(poiNbtVersions, StandaloneDfu.TARGET_WORLD_VERSION, false);
            }
            if (!poiFastVersions.isEmpty()) {
                StandaloneDfu.prewarmPoiTypes(poiFastVersions, StandaloneDfu.TARGET_WORLD_VERSION, true);
            }
            if (!fastToTarget.isEmpty()) {
                StandaloneDfu.prewarmChunkAndEntityTypes(fastToTarget, StandaloneDfu.TARGET_WORLD_VERSION, true);
            }
            if (!fastTo3839.isEmpty()) {
                StandaloneDfu.prewarmChunkAndEntityTypes(fastTo3839, ChunkPipeline.SPLIT_3839_VERSION, true);
            }
            if (!fastTo3700.isEmpty()) {
                StandaloneDfu.prewarmChunkAndEntityTypes(fastTo3700, ChunkPipeline.SPLIT_3700_VERSION, true);
            }
            if (!fastTo2975.isEmpty()) {
                StandaloneDfu.prewarmChunkAndEntityTypes(fastTo2975, ChunkPipeline.SPLIT_2975_VERSION, true);
            }
            if (!fastTo2730.isEmpty()) {
                StandaloneDfu.prewarmChunkAndEntityTypes(fastTo2730, ChunkPipeline.SPLIT_2730_VERSION, true);
            }
        }
        double initMs = StandaloneDfu.initMs();
        double prewarmMs = needsDfu ? (System.nanoTime() - prewarmStart) / 1_000_000.0 : 0.0;
        if (needsDfu) {
            ProgressLogger.log(String.format(Locale.ROOT,
                    "DFU ready in %s (init=%.0f ms, prewarm=%.0f ms).",
                    ProgressLogger.formatDuration(prewarmMs / 1000.0), initMs, prewarmMs));
        }

        // Parallel multi-core chunk pipeline.
        ChunkPipeline.Options pipeOpts = new ChunkPipeline.Options(
                workDir,
                StandaloneDfu.TARGET_WORLD_VERSION,
                cfg.threads,
                cfg.deflateLevel,
                cfg.compression,
                cfg.eraseCache,
                cfg.recreateRegionFiles,
                cfg.mode,
                cfg.fastNbtOpsMode,
                cfg.split1452,
                epochMillis,
                fileFix.dimensionGenerators(),
                fileFix.legacyStructures());
        ChunkPipeline.PipelineResult result = ChunkPipeline.run(pipeOpts, new ConsoleProgressListener());

        double totalMs = (System.nanoTime() - wallStart) / 1_000_000.0;
        long peakRssBytes = readPeakRssBytes();
        printSummary(cfg, split2730Enabled, split2975Enabled, split3700Enabled, split3839Enabled, workDir, fileFix, result, copyMs, initMs, prewarmMs, totalMs, peakRssBytes);

        if (cfg.statsPath != null) {
            writeStatsJson(cfg, split2730Enabled, split2975Enabled, split3700Enabled, split3839Enabled, workDir, fileFix, result, copyMs, initMs, prewarmMs, totalMs, peakRssBytes);
        }
    }

    private static final class ConsoleProgressListener implements ChunkPipeline.ProgressListener {
        private final ProgressLogger.LiveLine live = new ProgressLogger.LiveLine();

        @Override
        public void onCategoryStart(ChunkPipeline.Category category, int totalFiles, long totalBytes) {
            live.resetTimer();
        }

        @Override
        public void onCategoryProgress(
                ChunkPipeline.Category category,
                int doneFiles,
                int totalFiles,
                long doneBytes,
                long totalBytes,
                long doneChunks,
                double elapsedSec) {
            double progress = totalBytes > 0
                    ? Math.min(1.0, (double) doneBytes / totalBytes)
                    : (totalFiles > 0 ? Math.min(1.0, (double) doneFiles / totalFiles) : 1.0);
            int pct = Math.min(99, (int) (progress * 100.0));
            String eta = totalBytes > 0
                    ? ProgressLogger.formatEta(doneBytes, totalBytes, elapsedSec)
                    : ProgressLogger.formatEta(doneFiles, totalFiles, elapsedSec);
            String rate = elapsedSec > 0.05 && doneBytes > 0
                    ? ProgressLogger.formatBytes((long) (doneBytes / elapsedSec)) + "/s"
                    : (elapsedSec > 0.05 && doneChunks > 0
                            ? String.format(Locale.ROOT, "%.0f ch/s", doneChunks / elapsedSec)
                            : "--");
            live.update(String.format(Locale.ROOT,
                    "[%s] %d%% (%d/%d files, %s/%s, %,d chunks) | %s | ETA %s",
                    category.folderName, pct, doneFiles, totalFiles,
                    ProgressLogger.formatBytes(doneBytes), ProgressLogger.formatBytes(totalBytes),
                    doneChunks, rate, eta), false);
        }

        @Override
        public void onUnifiedProgress(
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
            double progress = totalBytes > 0
                    ? Math.min(1.0, (double) doneBytes / totalBytes)
                    : (totalFiles > 0 ? Math.min(1.0, (double) doneFiles / totalFiles) : 1.0);
            int pct = Math.min(99, (int) (progress * 100.0));
            String eta = totalBytes > 0
                    ? ProgressLogger.formatEta(doneBytes, totalBytes, elapsedSec)
                    : ProgressLogger.formatEta(doneFiles, totalFiles, elapsedSec);
            String rate = elapsedSec > 0.05 && doneBytes > 0
                    ? ProgressLogger.formatBytes((long) (doneBytes / elapsedSec)) + "/s"
                    : (elapsedSec > 0.05 && doneChunks > 0
                            ? String.format(Locale.ROOT, "%.0f ch/s", doneChunks / elapsedSec)
                            : "--");
            StringBuilder sb = new StringBuilder(160);
            sb.append(String.format(Locale.ROOT,
                    "[chunks] %d%% (%d/%d files, %s/%s, %,d chunks)",
                    pct, doneFiles, totalFiles,
                    ProgressLogger.formatBytes(doneBytes), ProgressLogger.formatBytes(totalBytes),
                    doneChunks));
            if (entTotal > 0) {
                sb.append(" | ent ").append(entDone).append('/').append(entTotal);
            }
            if (poiTotal > 0) {
                sb.append(" | poi ").append(poiDone).append('/').append(poiTotal);
            }
            if (regTotal > 0) {
                sb.append(" | reg ").append(regDone).append('/').append(regTotal);
            }
            sb.append(" | ").append(rate).append(" | ETA ").append(eta);
            live.update(sb.toString(), false);
        }

        @Override
        public void onCategoryFinish(
                ChunkPipeline.Category category,
                int totalFiles,
                long totalBytes,
                long totalChunks,
                double elapsedSec) {
            String rate = elapsedSec > 0.001 && totalChunks > 0
                    ? String.format(Locale.ROOT, " (%,.0f ch/s)", totalChunks / elapsedSec)
                    : "";
            live.finish(String.format(Locale.ROOT,
                    "[%s] 100%% (%d/%d files, %s, %,d chunks) in %s%s",
                    category.folderName, totalFiles, totalFiles,
                    ProgressLogger.formatBytes(totalBytes), totalChunks,
                    ProgressLogger.formatDuration(elapsedSec), rate));
        }

        @Override
        public void onCategoryFinish(
                ChunkPipeline.Category category,
                int totalFiles,
                long totalBytes,
                long totalChunks,
                double elapsedSec,
                boolean overlapped,
                double workSec) {
            if (!overlapped) {
                onCategoryFinish(category, totalFiles, totalBytes, totalChunks, elapsedSec);
                return;
            }
            live.finish(String.format(Locale.ROOT,
                    "[%s] 100%% (%d/%d files, %s, %,d chunks) in %s span (overlapped, %s cpu)",
                    category.folderName, totalFiles, totalFiles,
                    ProgressLogger.formatBytes(totalBytes), totalChunks,
                    ProgressLogger.formatDuration(elapsedSec),
                    ProgressLogger.formatDuration(workSec)));
        }

        @Override
        public void onWarning(String message) {
            live.logMessage(message);
        }
    }

    private record ThroughputMetrics(
            double totalChunksPerSec,
            double pipeChunksPerSec,
            double readMiB,
            double writeMiB,
            double miBPerSec,
            double compressionRatio) {
        static ThroughputMetrics compute(ChunkPipeline.PipelineResult r, double totalMs) {
            double totalSec = Math.max(1e-6, totalMs / 1000.0);
            double pipeSec = Math.max(1e-6, r.totalDurationMs() / 1000.0);
            double readMiB = r.totalBytesRead() / (1024.0 * 1024.0);
            double writeMiB = r.totalBytesWritten() / (1024.0 * 1024.0);
            double ratio = r.totalBytesRead() > 0 ? (double) r.totalBytesWritten() / r.totalBytesRead() : 0.0;
            return new ThroughputMetrics(
                    r.totalChunks() / totalSec,
                    r.totalChunks() / pipeSec,
                    readMiB,
                    writeMiB,
                    readMiB / pipeSec,
                    ratio);
        }
    }

    private static void printSummary(
            Config cfg,
            boolean split2730Enabled,
            boolean split2975Enabled,
            boolean split3700Enabled,
            boolean split3839Enabled,
            Path workDir,
            FastFileFixer.FileFixResult fileFix,
            ChunkPipeline.PipelineResult r,
            double copyMs,
            double initMs,
            double prewarmMs,
            double totalMs,
            long peakRssBytes) {
        ThroughputMetrics m = ThroughputMetrics.compute(r, totalMs);

        System.out.printf(Locale.ROOT,
                "FastDFU -> %s (%d) | mode=%s threads=%d deflate=%d compression=%s fastNbtOps=%s split1452=%s split2730=%s split2975=%s split3700=%s split3839=%s dfuPatched=%s/%s/%s libdeflate=%s%n",
                StandaloneDfu.TARGET_VERSION_NAME,
                StandaloneDfu.TARGET_WORLD_VERSION,
                cfg.mode.name().toLowerCase(Locale.ROOT),
                cfg.threads,
                cfg.deflateLevel,
                cfg.compression.name().toLowerCase(Locale.ROOT),
                cfg.fastNbtOpsMode.name().toLowerCase(Locale.ROOT),
                cfg.split1452,
                split2730Enabled,
                split2975Enabled,
                split3700Enabled,
                split3839Enabled,
                DfuPatchAgent.isFoldPatched(),
                DfuPatchAgent.isCompPatched(),
                DfuPatchAgent.isApplyPatched(),
                RegionCodec.LIBDEFLATE_AVAILABLE);
        System.out.printf(Locale.ROOT,
                "  world: %s (from DataVersion=%d, dims=%d, fileFixes=%s, legacyChunks=%d)%n",
                workDir, fileFix.initialDataVersion(), r.dimensionsDiscovered(),
                fileFix.fileFixesRan(), fileFix.legacyStructures().totalAffectedChunks());
        if (r.overlapped()) {
            System.out.printf(Locale.ROOT,
                    "  timing: copy=%.1f ms | init=%.1f ms | filefix=%.1f ms | prewarm=%.1f ms | pipeline=%.1f ms (parallel: entities=%.1f ms [cpu %.1f ms], poi=%.1f ms [cpu %.1f ms], region=%.1f ms [cpu %.1f ms]) | TOTAL=%.1f ms%n",
                    copyMs, initMs, fileFix.durationMs(), prewarmMs, r.totalDurationMs(),
                    r.entities().durationMs(), r.entities().workMs(),
                    r.poi().durationMs(), r.poi().workMs(),
                    r.region().durationMs(), r.region().workMs(),
                    totalMs);
        } else {
            System.out.printf(Locale.ROOT,
                    "  timing: copy=%.1f ms | init=%.1f ms | filefix=%.1f ms | prewarm=%.1f ms | entities=%.1f ms | poi=%.1f ms | region=%.1f ms | TOTAL=%.1f ms%n",
                    copyMs, initMs, fileFix.durationMs(), prewarmMs,
                    r.entities().durationMs(), r.poi().durationMs(), r.region().durationMs(), totalMs);
        }
        System.out.printf(Locale.ROOT,
                "  chunks: total=%d converted=%d skipped=%d fastPath=%d bailouts=%d (entities=%d/%d [fp=%d, bail=%d], poi=%d/%d [patched=%d], region=%d/%d [fp=%d, bail=%d, legacyMerged=%d], posWarnings=%d)%n",
                r.totalChunks(), r.totalConverted(), r.totalSkipped(), r.totalFastPath(), r.totalFastPathBailouts(),
                r.entities().chunksConverted(), r.entities().chunksTotal(), r.entities().chunksFastPath(), r.entities().chunksFastPathBailouts(),
                r.poi().chunksConverted(), r.poi().chunksTotal(), r.poi().chunksPoiPatched(),
                r.region().chunksConverted(), r.region().chunksTotal(), r.region().chunksFastPath(), r.region().chunksFastPathBailouts(), r.region().chunksLegacyMerged(),
                r.totalPosWarnings());
        System.out.printf(Locale.ROOT,
                "  io: read=%.2f MiB | written=%.2f MiB | ratio=%.3f | throughput=%.1f chunks/s, %.1f MiB/s (total %.1f chunks/s)%n",
                m.readMiB(), m.writeMiB(), m.compressionRatio(), m.pipeChunksPerSec(), m.miBPerSec(), m.totalChunksPerSec());
        if (peakRssBytes >= 0) {
            System.out.printf(Locale.ROOT, "  memory: peakRSS=%.1f MiB%n", peakRssBytes / (1024.0 * 1024.0));
        }
    }

    private static void writeStatsJson(
            Config cfg,
            boolean split2730Enabled,
            boolean split2975Enabled,
            boolean split3700Enabled,
            boolean split3839Enabled,
            Path workDir,
            FastFileFixer.FileFixResult fileFix,
            ChunkPipeline.PipelineResult r,
            double copyMs,
            double initMs,
            double prewarmMs,
            double totalMs,
            long peakRssBytes) throws IOException {
        Path parent = cfg.statsPath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        ThroughputMetrics m = ThroughputMetrics.compute(r, totalMs);
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\n");
        appendField(sb, 2, "targetVersion", StandaloneDfu.TARGET_WORLD_VERSION, true);
        appendField(sb, 2, "sourceDataVersion", fileFix.initialDataVersion(), true);
        appendField(sb, 2, "world", jsonString(workDir.toString()), true);
        appendField(sb, 2, "mode", jsonString(cfg.mode.name().toLowerCase(Locale.ROOT)), true);
        appendField(sb, 2, "threads", cfg.threads, true);
        appendField(sb, 2, "deflateLevel", cfg.deflateLevel, true);
        appendField(sb, 2, "compression", jsonString(cfg.compression.name().toLowerCase(Locale.ROOT)), true);
        appendField(sb, 2, "eraseCache", cfg.eraseCache, true);
        appendField(sb, 2, "recreateRegionFiles", cfg.recreateRegionFiles, true);
        appendField(sb, 2, "fastNbtOpsMode", jsonString(cfg.fastNbtOpsMode.name().toLowerCase(Locale.ROOT)), true);
        appendField(sb, 2, "split1452", cfg.split1452, true);
        appendField(sb, 2, "split2730", split2730Enabled, true);
        appendField(sb, 2, "split2975", split2975Enabled, true);
        appendField(sb, 2, "split3700", split3700Enabled, true);
        appendField(sb, 2, "split3839", split3839Enabled, true);
        appendField(sb, 2, "overlapped", r.overlapped(), true);
        appendField(sb, 2, "foldPatched", DfuPatchAgent.isFoldPatched(), true);
        appendField(sb, 2, "compPatched", DfuPatchAgent.isCompPatched(), true);
        appendField(sb, 2, "applyPatched", DfuPatchAgent.isApplyPatched(), true);
        appendField(sb, 2, "libdeflateAvailable", RegionCodec.LIBDEFLATE_AVAILABLE, true);
        appendField(sb, 2, "fileFixesRan", fileFix.fileFixesRan(), true);
        appendField(sb, 2, "dimensions", r.dimensionsDiscovered(), true);
        appendField(sb, 2, "legacyAffectedChunks", fileFix.legacyStructures().totalAffectedChunks(), true);
        sb.append("  \"timingMs\": {\n");
        appendField(sb, 4, "copy", fmt(copyMs, 3), true);
        appendField(sb, 4, "init", fmt(initMs, 3), true);
        appendField(sb, 4, "fileFix", fmt(fileFix.durationMs(), 3), true);
        appendField(sb, 4, "prewarm", fmt(prewarmMs, 3), true);
        appendField(sb, 4, "entities", fmt(r.entities().durationMs(), 3), true);
        appendField(sb, 4, "poi", fmt(r.poi().durationMs(), 3), true);
        appendField(sb, 4, "region", fmt(r.region().durationMs(), 3), true);
        appendField(sb, 4, "pipeline", fmt(r.totalDurationMs(), 3), true);
        appendField(sb, 4, "pipelineMs", fmt(r.totalDurationMs(), 3), true);
        appendField(sb, 4, "total", fmt(totalMs, 3), false);
        sb.append("  },\n");
        sb.append("  \"chunks\": {\n");
        appendField(sb, 4, "total", r.totalChunks(), true);
        appendField(sb, 4, "converted", r.totalConverted(), true);
        appendField(sb, 4, "skipped", r.totalSkipped(), true);
        appendField(sb, 4, "fastPath", r.totalFastPath(), true);
        appendField(sb, 4, "fastPathBailouts", r.totalFastPathBailouts(), true);
        appendField(sb, 4, "posWarnings", r.totalPosWarnings(), true);
        appendField(sb, 4, "entities", categoryJson(r.entities()), true);
        appendField(sb, 4, "poi", categoryJson(r.poi()), true);
        appendField(sb, 4, "region", categoryJson(r.region()), false);
        sb.append("  },\n");
        sb.append("  \"io\": {\n");
        appendField(sb, 4, "bytesRead", r.totalBytesRead(), true);
        appendField(sb, 4, "bytesWritten", r.totalBytesWritten(), true);
        appendField(sb, 4, "compressionRatio", fmt(m.compressionRatio(), 6), true);
        appendField(sb, 4, "chunksPerSec", fmt(m.pipeChunksPerSec(), 3), true);
        appendField(sb, 4, "miBPerSec", fmt(m.miBPerSec(), 3), false);
        sb.append("  },\n");
        appendField(sb, 2, "peakRssBytes", peakRssBytes, false);
        sb.append("}\n");
        Files.writeString(cfg.statsPath, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void appendField(StringBuilder sb, int indent, String key, Object rawJsonValue, boolean comma) {
        sb.repeat(' ', indent).append('"').append(key).append("\": ").append(rawJsonValue);
        if (comma) {
            sb.append(',');
        }
        sb.append('\n');
    }

    private static String fmt(double value, int decimals) {
        return String.format(Locale.ROOT, "%." + decimals + "f", value);
    }

    private static String categoryJson(ChunkPipeline.CategoryStats s) {
        return String.format(Locale.ROOT,
                "{\"regionFiles\":%d,\"regionFilesWritten\":%d,\"total\":%d,\"converted\":%d,\"skipped\":%d,\"poiPatched\":%d,\"fastPath\":%d,\"fastPathBailouts\":%d,\"legacyMerged\":%d,\"bytesRead\":%d,\"bytesWritten\":%d,\"durationMs\":%.3f,\"workMs\":%.3f}",
                s.regionFiles(), s.regionFilesWritten(), s.chunksTotal(), s.chunksConverted(),
                s.chunksSkipped(), s.chunksPoiPatched(), s.chunksFastPath(), s.chunksFastPathBailouts(), s.chunksLegacyMerged(),
                s.bytesRead(), s.bytesWritten(), s.durationMs(), s.workMs());
    }

    private static String jsonString(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static long readPeakRssBytes() {
        Path status = Path.of("/proc/self/status");
        if (!Files.isReadable(status)) {
            return -1L;
        }
        try {
            for (String line : Files.readAllLines(status, StandardCharsets.UTF_8)) {
                if (line.startsWith("VmHWM:")) {
                    String[] parts = line.substring("VmHWM:".length()).trim().split("\\s+");
                    if (parts.length >= 1) {
                        return Long.parseLong(parts[0]) * 1024L;
                    }
                }
            }
        } catch (IOException | NumberFormatException ignored) {
            // Best-effort metric.
        }
        return -1L;
    }

    private static Config parseArgs(String[] args) {
        Config cfg = new Config();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> {
                    printUsage();
                    return null;
                }
                case "--world" -> cfg.world = Path.of(requireValue(args, ++i, "--world"));
                case "--out" -> cfg.out = Path.of(requireValue(args, ++i, "--out"));
                case "--threads" -> {
                    cfg.threads = Integer.parseInt(requireValue(args, ++i, "--threads"));
                    if (cfg.threads < 1) {
                        throw new IllegalArgumentException("--threads must be >= 1");
                    }
                }
                case "--deflate-level" -> {
                    cfg.deflateLevel = Integer.parseInt(requireValue(args, ++i, "--deflate-level"));
                    if (cfg.deflateLevel != -1 && (cfg.deflateLevel < 0 || cfg.deflateLevel > RegionCodec.MAX_LIBDEFLATE_LEVEL)) {
                        throw new IllegalArgumentException(
                                "--deflate-level must be -1 or 0.." + RegionCodec.MAX_LIBDEFLATE_LEVEL);
                    }
                }
                case "--compression" -> cfg.compression = parseEnumFlag("--compression", requireValue(args, ++i, "--compression"),
                        ChunkPipeline.CompressionOverride.class);
                case "--eraseCache" -> cfg.eraseCache = true;
                case "--recreateRegionFiles" -> cfg.recreateRegionFiles = true;
                case "--mode" -> {
                    String v = requireValue(args, ++i, "--mode").toLowerCase(Locale.ROOT);
                    cfg.mode = switch (v) {
                        case "fast" -> ChunkPipeline.Mode.FAST;
                        case "exact-dfu" -> ChunkPipeline.Mode.EXACT_DFU;
                        default -> throw new IllegalArgumentException("Invalid --mode: " + v);
                    };
                }
                case "--fixed-epoch-ms" ->
                        cfg.fixedEpochMs = Long.parseLong(requireValue(args, ++i, "--fixed-epoch-ms"));
                case "--use-fast-nbtops" -> {
                    if (i + 1 < args.length && !args[i + 1].startsWith("-")) {
                        cfg.fastNbtOpsMode = parseEnumFlag("--use-fast-nbtops", args[++i],
                                ChunkPipeline.FastNbtOpsMode.class);
                    } else {
                        cfg.fastNbtOpsMode = ChunkPipeline.FastNbtOpsMode.TRUE;
                    }
                }
                case "--split-1452" -> cfg.split1452 = true;
                case "--stats" -> cfg.statsPath = Path.of(requireValue(args, ++i, "--stats"));
                case "--aot-warmup" -> cfg.aotWarmup = true;
                default -> throw new IllegalArgumentException("Unknown argument: " + arg);
            }
        }
        if (!cfg.aotWarmup && cfg.world == null) {
            throw new IllegalArgumentException("--world <dir> is required");
        }
        return cfg;
    }

    private static <E extends Enum<E>> E parseEnumFlag(String flag, String rawValue, Class<E> enumType) {
        try {
            return Enum.valueOf(enumType, rawValue.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid " + flag + ": " + rawValue);
        }
    }

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }

    private static void printUsage() {
        System.out.printf(Locale.ROOT, """
                Usage: java -jar fastdfu-0.1.0-standalone.jar --world <dir> [options]

                Options:
                  --world <dir>                Source world directory
                  --out <dir>                  Destination directory (default: modify --world in-place)
                  --threads <N>                Worker threads (default: availableProcessors)
                  --deflate-level <-1|0..%d>   Zlib/gzip level (-1 = JDK default, default: %d)
                  --compression <mode>         keep | deflate | lz4 | none | gzip (default: keep)
                  --eraseCache                 Remove Heightmaps, isLightOn, BlockLight, SkyLight
                  --recreateRegionFiles        Rewrite all valid chunks even if already at %s
                  --mode <fast|exact-dfu>      fast (default) or exact-dfu parity mode
                  --fixed-epoch-ms <ms>        Deterministic timestamp for LastPlayed and .mca headers
                  --use-fast-nbtops [mode]     auto (default: >=%d) | true (when omitted) | false
                  --split-1452                 Split <%d chunks into NbtOps(->%d) + FastNbtOps(->target)
                  --stats <json-path>          Write JSON performance stats to file
                  --aot-warmup                 Warm classes for Java 25 -XX:AOTCacheOutput and exit
                %n""",
                RegionCodec.MAX_LIBDEFLATE_LEVEL,
                RegionCodec.DEFAULT_DEFLATE_LEVEL,
                StandaloneDfu.TARGET_VERSION_NAME,
                StandaloneDfu.FAST_NBTOPS_MIN_VERSION,
                StandaloneDfu.FAST_NBTOPS_MIN_VERSION,
                StandaloneDfu.FAST_NBTOPS_MIN_VERSION);
    }
}
