package net.notenoughminecraft.fastdfu.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import net.notenoughminecraft.fastdfu.dfu.ChunkPipeline;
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

        // Stage copy / hardlink clone if --out differs from --world.
        long copyStart = System.nanoTime();
        FastFileFixer.prepareWorkDirectory(cfg.world, workDir);
        double copyMs = (System.nanoTime() - copyStart) / 1_000_000.0;

        // Lazy DFU init: pure 1.21.11 (4671) and 26.4.1 (5141) worlds in fast mode NEVER load
        // DataFixers, SharedConstants, or Log4j2!
        boolean allowFastPath = cfg.mode == ChunkPipeline.Mode.FAST;

        // Exact FileFixerUpper pass (with fused 1493 legacy structure collection).
        FastFileFixer.FileFixResult fileFix = FastFileFixer.run(
                workDir,
                StandaloneDfu.TARGET_WORLD_VERSION,
                cfg.deflateLevel,
                epochMillis,
                allowFastPath);

        // Single-threaded DFU init & prewarm ONLY when chunk DFU is expected BEFORE parallel fanout.
        // For 1.20.6 (3839), FastPath1_20_6 handles ~100% of chunks zero-DFU and any rare bailout
        // warms lazily under lock-striped StandaloneDfu.prewarmIfNeeded().
        long prewarmStart = System.nanoTime();
        boolean needsDfu = !allowFastPath
                || (fileFix.initialDataVersion() < StandaloneDfu.TARGET_WORLD_VERSION
                && fileFix.initialDataVersion() != net.notenoughminecraft.fastdfu.fastpath.FastPath1_21_11.FROM_VERSION
                && fileFix.initialDataVersion() != net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_6.FROM_VERSION);
        if (needsDfu) {
            StandaloneDfu.ensureInitialized();
            Set<Integer> prewarmVersions = new HashSet<>(fileFix.observedVersions());
            if (!fileFix.legacyStructures().isEmpty()) {
                prewarmVersions.add(FastFileFixer.LEGACY_STRUCTURE_FIX_VERSION);
            }
            if (cfg.split1452) {
                prewarmVersions.add(StandaloneDfu.FAST_NBTOPS_MIN_VERSION);
            }
            if (fileFix.initialDataVersion() >= 0 && fileFix.initialDataVersion() < ChunkPipeline.POI_ZERO_FIX_MIN_VERSION) {
                prewarmVersions.add(ChunkPipeline.POI_DEFAULT_VERSION);
            }
            StandaloneDfu.prewarmDefaultTypes(prewarmVersions, StandaloneDfu.TARGET_WORLD_VERSION);
        }
        double initMs = StandaloneDfu.initMs();
        double prewarmMs = needsDfu ? (System.nanoTime() - prewarmStart) / 1_000_000.0 : 0.0;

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
        ChunkPipeline.PipelineResult result = ChunkPipeline.run(pipeOpts);

        double totalMs = (System.nanoTime() - wallStart) / 1_000_000.0;
        long peakRssBytes = readPeakRssBytes();
        printSummary(cfg, workDir, fileFix, result, copyMs, initMs, prewarmMs, totalMs, peakRssBytes);

        if (cfg.statsPath != null) {
            writeStatsJson(cfg, workDir, fileFix, result, copyMs, initMs, prewarmMs, totalMs, peakRssBytes);
        }
    }

    private static void printSummary(
            Config cfg,
            Path workDir,
            FastFileFixer.FileFixResult fileFix,
            ChunkPipeline.PipelineResult r,
            double copyMs,
            double initMs,
            double prewarmMs,
            double totalMs,
            long peakRssBytes) {
        double totalSec = Math.max(1e-6, totalMs / 1000.0);
        double pipeSec = Math.max(1e-6, r.totalDurationMs() / 1000.0);
        double chunksPerSec = r.totalChunks() / pipeSec;
        double readMB = r.totalBytesRead() / (1024.0 * 1024.0);
        double writeMB = r.totalBytesWritten() / (1024.0 * 1024.0);
        double mbPerSec = readMB / pipeSec;
        double ratio = r.totalBytesRead() > 0 ? (double) r.totalBytesWritten() / r.totalBytesRead() : 0.0;

        System.out.printf(Locale.ROOT,
                "FastDFU -> 26.4.1 (%d) | mode=%s threads=%d deflate=%d compression=%s fastNbtOps=%s split1452=%s dfuPatched=%s/%s/%s libdeflate=%s%n",
                StandaloneDfu.TARGET_WORLD_VERSION,
                cfg.mode.name().toLowerCase(Locale.ROOT),
                cfg.threads,
                cfg.deflateLevel,
                cfg.compression.name().toLowerCase(Locale.ROOT),
                cfg.fastNbtOpsMode.name().toLowerCase(Locale.ROOT),
                cfg.split1452,
                net.notenoughminecraft.fastdfu.dfu.DfuPatchAgent.isFoldPatched(),
                net.notenoughminecraft.fastdfu.dfu.DfuPatchAgent.isCompPatched(),
                net.notenoughminecraft.fastdfu.dfu.DfuPatchAgent.isApplyPatched(),
                RegionCodec.LIBDEFLATE_AVAILABLE);
        System.out.printf(Locale.ROOT,
                "  world: %s (from DataVersion=%d, dims=%d, fileFixes=%s, legacyChunks=%d)%n",
                workDir, fileFix.initialDataVersion(), r.dimensionsDiscovered(),
                fileFix.fileFixesRan(), fileFix.legacyStructures().totalAffectedChunks());
        System.out.printf(Locale.ROOT,
                "  timing: copy=%.1f ms | init=%.1f ms | filefix=%.1f ms | prewarm=%.1f ms | entities=%.1f ms | poi=%.1f ms | region=%.1f ms | TOTAL=%.1f ms%n",
                copyMs, initMs, fileFix.durationMs(), prewarmMs,
                r.entities().durationMs(), r.poi().durationMs(), r.region().durationMs(), totalMs);
        System.out.printf(Locale.ROOT,
                "  chunks: total=%d converted=%d skipped=%d fastPath=%d bailouts=%d (entities=%d/%d [fp=%d, bail=%d], poi=%d/%d [patched=%d], region=%d/%d [fp=%d, bail=%d, legacyMerged=%d], posWarnings=%d)%n",
                r.totalChunks(), r.totalConverted(), r.totalSkipped(), r.totalFastPath(), r.totalFastPathBailouts(),
                r.entities().chunksConverted(), r.entities().chunksTotal(), r.entities().chunksFastPath(), r.entities().chunksFastPathBailouts(),
                r.poi().chunksConverted(), r.poi().chunksTotal(), r.poi().chunksPoiPatched(),
                r.region().chunksConverted(), r.region().chunksTotal(), r.region().chunksFastPath(), r.region().chunksFastPathBailouts(), r.region().chunksLegacyMerged(),
                r.totalPosWarnings());
        System.out.printf(Locale.ROOT,
                "  io: read=%.2f MiB | written=%.2f MiB | ratio=%.3f | throughput=%.1f chunks/s, %.1f MiB/s (total %.1f chunks/s)%n",
                readMB, writeMB, ratio, chunksPerSec, mbPerSec, r.totalChunks() / totalSec);
        if (peakRssBytes >= 0) {
            System.out.printf(Locale.ROOT, "  memory: peakRSS=%.1f MiB%n", peakRssBytes / (1024.0 * 1024.0));
        }
    }

    private static void writeStatsJson(
            Config cfg,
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
        double pipeSec = Math.max(1e-6, r.totalDurationMs() / 1000.0);
        double chunksPerSec = r.totalChunks() / pipeSec;
        double mbPerSec = (r.totalBytesRead() / (1024.0 * 1024.0)) / pipeSec;
        double ratio = r.totalBytesRead() > 0 ? (double) r.totalBytesWritten() / r.totalBytesRead() : 0.0;

        String json = String.format(Locale.ROOT,
                """
                {
                  "targetVersion": %d,
                  "sourceDataVersion": %d,
                  "world": %s,
                  "mode": %s,
                  "threads": %d,
                  "deflateLevel": %d,
                  "compression": %s,
                  "eraseCache": %s,
                  "recreateRegionFiles": %s,
                  "fastNbtOpsMode": %s,
                  "split1452": %s,
                  "foldPatched": %s,
                  "libdeflateAvailable": %s,
                  "fileFixesRan": %s,
                  "dimensions": %d,
                  "legacyAffectedChunks": %d,
                  "timingMs": {
                    "copy": %.3f,
                    "init": %.3f,
                    "fileFix": %.3f,
                    "prewarm": %.3f,
                    "entities": %.3f,
                    "poi": %.3f,
                    "region": %.3f,
                    "pipeline": %.3f,
                    "total": %.3f
                  },
                  "chunks": {
                    "total": %d,
                    "converted": %d,
                    "skipped": %d,
                    "posWarnings": %d,
                    "entities": %s,
                    "poi": %s,
                    "region": %s
                  },
                  "io": {
                    "bytesRead": %d,
                    "bytesWritten": %d,
                    "compressionRatio": %.6f,
                    "chunksPerSec": %.3f,
                    "miBPerSec": %.3f
                  },
                  "peakRssBytes": %d
                }
                """,
                StandaloneDfu.TARGET_WORLD_VERSION,
                fileFix.initialDataVersion(),
                jsonString(workDir.toString()),
                jsonString(cfg.mode.name().toLowerCase(Locale.ROOT)),
                cfg.threads,
                cfg.deflateLevel,
                jsonString(cfg.compression.name().toLowerCase(Locale.ROOT)),
                cfg.eraseCache,
                cfg.recreateRegionFiles,
                jsonString(cfg.fastNbtOpsMode.name().toLowerCase(Locale.ROOT)),
                cfg.split1452,
                net.notenoughminecraft.fastdfu.dfu.DfuPatchAgent.isFoldPatched(),
                RegionCodec.LIBDEFLATE_AVAILABLE,
                fileFix.fileFixesRan(),
                r.dimensionsDiscovered(),
                fileFix.legacyStructures().totalAffectedChunks(),
                copyMs,
                initMs,
                fileFix.durationMs(),
                prewarmMs,
                r.entities().durationMs(),
                r.poi().durationMs(),
                r.region().durationMs(),
                r.totalDurationMs(),
                totalMs,
                r.totalChunks(),
                r.totalConverted(),
                r.totalSkipped(),
                r.totalPosWarnings(),
                categoryJson(r.entities()),
                categoryJson(r.poi()),
                categoryJson(r.region()),
                r.totalBytesRead(),
                r.totalBytesWritten(),
                ratio,
                chunksPerSec,
                mbPerSec,
                peakRssBytes);
        Files.writeString(cfg.statsPath, json, StandardCharsets.UTF_8);
    }

    private static String categoryJson(ChunkPipeline.CategoryStats s) {
        return String.format(Locale.ROOT,
                "{\"regionFiles\":%d,\"regionFilesWritten\":%d,\"total\":%d,\"converted\":%d,\"skipped\":%d,\"poiPatched\":%d,\"fastPath\":%d,\"fastPathBailouts\":%d,\"legacyMerged\":%d,\"bytesRead\":%d,\"bytesWritten\":%d,\"durationMs\":%.3f}",
                s.regionFiles(), s.regionFilesWritten(), s.chunksTotal(), s.chunksConverted(),
                s.chunksSkipped(), s.chunksPoiPatched(), s.chunksFastPath(), s.chunksFastPathBailouts(), s.chunksLegacyMerged(),
                s.bytesRead(), s.bytesWritten(), s.durationMs());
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
                    if (cfg.deflateLevel != -1 && (cfg.deflateLevel < 1 || cfg.deflateLevel > 12)) {
                        throw new IllegalArgumentException("--deflate-level must be -1 or 1..12");
                    }
                }
                case "--compression" -> {
                    String v = requireValue(args, ++i, "--compression").toLowerCase(Locale.ROOT);
                    cfg.compression = switch (v) {
                        case "keep" -> ChunkPipeline.CompressionOverride.KEEP;
                        case "gzip" -> ChunkPipeline.CompressionOverride.GZIP;
                        case "deflate" -> ChunkPipeline.CompressionOverride.DEFLATE;
                        case "lz4" -> ChunkPipeline.CompressionOverride.LZ4;
                        case "none" -> ChunkPipeline.CompressionOverride.NONE;
                        default -> throw new IllegalArgumentException("Invalid --compression: " + v);
                    };
                }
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
                    if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                        String v = args[++i].toLowerCase(Locale.ROOT);
                        cfg.fastNbtOpsMode = switch (v) {
                            case "auto" -> ChunkPipeline.FastNbtOpsMode.AUTO;
                            case "true" -> ChunkPipeline.FastNbtOpsMode.TRUE;
                            case "false" -> ChunkPipeline.FastNbtOpsMode.FALSE;
                            default -> throw new IllegalArgumentException("Invalid --use-fast-nbtops: " + v + " (expected auto|true|false)");
                        };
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

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }

    private static void printUsage() {
        System.out.println("""
                Usage: FastDfuMain --world <dir> [options]

                Options:
                  --world <dir>                Source world directory
                  --out <dir>                  Destination directory (default: modify --world in-place)
                  --threads <N>                Worker threads (default: availableProcessors)
                  --deflate-level <-1|1..12>   Zlib/gzip level (-1 = JDK default, default: 4)
                  --compression <mode>         keep | deflate | lz4 | none | gzip (default: keep)
                  --eraseCache                 Remove Heightmaps, isLightOn, BlockLight, SkyLight
                  --recreateRegionFiles        Rewrite all valid chunks even if already at 26.4.1
                  --mode <fast|exact-dfu>      fast (default) or exact-dfu parity mode
                  --fixed-epoch-ms <ms>        Deterministic timestamp for LastPlayed and .mca headers
                  --use-fast-nbtops <mode>     auto (default: >=1452) | true | false
                  --split-1452                 Split <1452 chunks into NbtOps(->1452) + FastNbtOps(->target)
                  --stats <json-path>          Write JSON performance stats to file
                  --aot-warmup                 Warm classes for Java 25 -XX:AOTCacheOutput and exit
                """);
    }
}
