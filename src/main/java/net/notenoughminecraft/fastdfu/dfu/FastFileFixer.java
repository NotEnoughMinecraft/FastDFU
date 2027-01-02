package net.notenoughminecraft.fastdfu.dfu;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.util.datafix.DataFixTypes;
import net.notenoughminecraft.fastdfu.io.AtomicFiles;
import net.notenoughminecraft.fastdfu.fastpath.FastPath1_21_11;
import net.notenoughminecraft.fastdfu.io.McaFile;
import net.notenoughminecraft.fastdfu.io.RegionCodec;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntArrayTag;
import net.notenoughminecraft.fastdfu.nbt.FastNbtBridge;
import net.notenoughminecraft.fastdfu.nbt.FastNbtIo;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Exact, COW-free implementation of Minecraft 26.4.1's {@code FileFixerUpper} pipeline
 * ({@code 1493}, {@code 4772}, {@code 4773}, {@code 4899}).
 *
 * <p>Key performance difference vs vanilla:
 * <ul>
 *   <li>Operates via direct moves/hardlinks instead of staging unchanged {@code .mca} files through
 *       {@code CopyOnWriteFileSystem}.</li>
 *   <li>Fuses {@code 1493} ({@code LegacyStructureFileFix}) by collecting per-dimension, per-chunk
 *       legacy structure starts/references in memory and handing them directly to
 *       {@link ChunkPipeline}, so touched chunks are upgraded {@code <1493 -> 1493 (+merge) -> 5141}
 *       and written exactly once.</li>
 * </ul>
 */
public final class FastFileFixer {
    public static final int FILE_FIXER_INTRODUCED_VERSION = 4772;
    public static final int LEGACY_STRUCTURE_FIX_VERSION = 1493;
    public static final int GENERATED_STRUCTURES_FIX_VERSION = 4773;
    public static final int HARDCORE_SPECTATOR_FIX_VERSION = 4899;

    private static final long LEVEL_READ_MAX_BYTES = 100L * 1024L * 1024L;
    private static final int MAX_NBT_DEPTH = 512;

    private static final String OVERWORLD_ID = "minecraft:overworld";
    private static final String NETHER_ID = "minecraft:the_nether";
    private static final String END_ID = "minecraft:the_end";

    private static final UUID NIL_UUID = new UUID(0L, 0L);

    private static final List<String> OVERWORLD_LEGACY_STRUCTURES = List.of(
            "Monument", "Stronghold", "Mineshaft", "Temple", "Mansion");
    private static final List<String> NETHER_LEGACY_STRUCTURES = List.of("Fortress");
    private static final List<String> END_LEGACY_STRUCTURES = List.of("EndCity");
    private static final List<String> ALL_OBSOLETE_STRUCTURES = List.of(
            "Monument", "Stronghold", "Mineshaft", "Temple", "Mansion",
            "Village", "Fortress", "EndCity");

    private static final Map<String, String> LEGACY_TO_CURRENT_STRUCTURE = Map.of(
            "Iglu", "Igloo",
            "TeDP", "Desert_Pyramid",
            "TeJP", "Jungle_Pyramid",
            "TeSH", "Swamp_Hut");

    private static final Pattern COMMAND_STORAGE_PATTERN =
            Pattern.compile("command_storage_([a-z0-9_.-]+)\\.dat");
    private static final Pattern MAP_FILE_PATTERN =
            Pattern.compile("map_(\\d+)\\.dat");

    private FastFileFixer() {
    }

    public static int worldVersionToFileFixerVersion(int worldVersion) {
        return worldVersion < FILE_FIXER_INTRODUCED_VERSION ? 0 : worldVersion;
    }

    /**
     * Per-chunk legacy structure payload collected during fused {@code 1493} migration.
     */
    public static final class LegacyStructureData {
        private final Map<String, CompoundTag> starts = new LinkedHashMap<>();
        private final Map<String, LongSet> indexes = new LinkedHashMap<>();

        public void addStart(String id, CompoundTag startTag) {
            starts.put(id, startTag);
        }

        public void addIndex(String id, long packedChunkPos) {
            indexes.computeIfAbsent(id, _ -> new LongLinkedOpenHashSet()).add(packedChunkPos);
        }

        /**
         * Matches {@code LegacyStructureFileFix.lambda$storeLegacyStructureDataToChunks$1}.
         */
        public void mergeInto(CompoundTag chunkTag) {
            CompoundTag level = chunkTag.getCompoundOrEmpty("Level");
            CompoundTag structures = level.getCompoundOrEmpty("Structures");
            CompoundTag startsTag = structures.getCompoundOrEmpty("Starts");
            CompoundTag referencesTag = structures.getCompoundOrEmpty("References");

            for (Map.Entry<String, CompoundTag> e : starts.entrySet()) {
                startsTag.put(e.getKey(), e.getValue().copy());
            }
            for (Map.Entry<String, LongSet> e : indexes.entrySet()) {
                referencesTag.putLongArray(e.getKey(), e.getValue().toLongArray());
            }

            structures.put("Starts", startsTag);
            structures.put("References", referencesTag);
            level.put("Structures", structures);
            chunkTag.put("Level", level);
        }

        public void mergeInto(FastCompoundTag chunkTag) {
            CompoundTag vanilla = FastNbtBridge.toVanilla(chunkTag);
            mergeInto(vanilla);
            FastCompoundTag merged = FastNbtBridge.fromVanilla(vanilla);
            chunkTag.clear();
            merged.forEach(chunkTag::put);
        }
    }

    /**
     * Collection of all legacy structure indices indexed by dimension ID and packed chunk pos.
     */
    public static final class LegacyStructureIndex {
        private final Map<String, Long2ObjectOpenHashMap<LegacyStructureData>> byDimension = new HashMap<>();
        private final Map<String, String> legacyGeneratorByDimension = new HashMap<>();

        public LegacyStructureData get(String dimensionId, long chunkPosKey) {
            Long2ObjectOpenHashMap<LegacyStructureData> map = byDimension.get(dimensionId);
            return map == null ? null : map.get(chunkPosKey);
        }

        public boolean isEmpty() {
            return byDimension.isEmpty();
        }

        public int totalAffectedChunks() {
            int sum = 0;
            for (Long2ObjectOpenHashMap<LegacyStructureData> map : byDimension.values()) {
                sum += map.size();
            }
            return sum;
        }

        public String legacyGenerator(String dimensionId) {
            return legacyGeneratorByDimension.getOrDefault(dimensionId, "minecraft:noise");
        }

        void setLegacyGenerator(String dimensionId, String generatorId) {
            legacyGeneratorByDimension.put(dimensionId, generatorId);
        }

        LegacyStructureData computeIfAbsent(String dimensionId, long chunkPosKey) {
            Long2ObjectOpenHashMap<LegacyStructureData> map =
                    byDimension.computeIfAbsent(dimensionId, _ -> new Long2ObjectOpenHashMap<>());
            return map.computeIfAbsent(chunkPosKey, _ -> new LegacyStructureData());
        }
    }

    public record FileFixResult(
            int initialDataVersion,
            boolean fileFixesRan,
            LegacyStructureIndex legacyStructures,
            Map<String, String> dimensionGenerators,
            Set<Integer> observedVersions,
            double durationMs) {
    }

    /**
     * Ensures {@code workWorldDir} holds the mutable working copy of {@code sourceWorldDir}.
     * When {@code sourceWorldDir} equals {@code workWorldDir}, operates in-place.
     *
     * <p>Uses hardlinks for regular files when supported (falling back to regular copy). This is
     * completely safe and never mutates {@code sourceWorldDir} because FastDFU always writes
     * modified files via temporary sibling files followed by atomic rename.
     */
    public static void prepareWorkDirectory(Path sourceWorldDir, Path workWorldDir) throws IOException {
        Path src = sourceWorldDir.toAbsolutePath().normalize();
        Path dst = workWorldDir.toAbsolutePath().normalize();
        if (src.equals(dst)) {
            return;
        }
        if (!Files.isDirectory(src)) {
            throw new IOException("Source world directory does not exist: " + src);
        }
        if (Files.exists(dst)) {
            if (!Files.isDirectory(dst)) {
                throw new IllegalArgumentException("Output path exists and is not a directory: " + dst);
            }
            try (Stream<Path> s = Files.list(dst)) {
                if (s.findAny().isPresent()) {
                    throw new IllegalArgumentException("Output directory is not empty: " + dst);
                }
            }
        } else {
            Files.createDirectories(dst);
        }

        boolean tryHardLink = true;
        Set<Path> createdDirs = new HashSet<>();
        createdDirs.add(dst);
        try (Stream<Path> walk = Files.walk(src)) {
            List<Path> paths = walk.toList();
            for (Path p : paths) {
                Path rel = src.relativize(p);
                if (rel.toString().isEmpty()) {
                    continue;
                }
                // Skip any leftover crash-staging folder from vanilla FileFixerUpper.
                if (rel.getName(0).toString().equals("filefix")) {
                    continue;
                }
                Path target = dst.resolve(rel);
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    ensureDirectory(target, createdDirs);
                } else if (Files.isSymbolicLink(p)) {
                    ensureDirectory(target.getParent(), createdDirs);
                    Path linkTarget = Files.readSymbolicLink(p);
                    Files.createSymbolicLink(target, linkTarget);
                } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    ensureDirectory(target.getParent(), createdDirs);
                    if (tryHardLink) {
                        try {
                            Files.createLink(target, p);
                            continue;
                        } catch (UnsupportedOperationException | FileSystemException | SecurityException e) {
                            tryHardLink = false;
                        }
                    }
                    Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }

    /**
     * Runs the exact 26.4.1 {@code FileFixerUpper} sequence against {@code worldDir}, collecting
     * fused {@code 1493} legacy structure indices and extracting per-dimension generator IDs for
     * {@link ChunkPipeline}.
     */
    public static FileFixResult run(
            Path worldDir,
            int targetVersion,
            int deflateLevel,
            long epochMillis) throws IOException {
        return run(worldDir, targetVersion, deflateLevel, epochMillis, true);
    }

    public static FileFixResult run(
            Path worldDir,
            int targetVersion,
            int deflateLevel,
            long epochMillis,
            boolean allowFastPath) throws IOException {
        long start = System.nanoTime();
        double initBeforeMs = StandaloneDfu.initMs();
        LegacyStructureIndex legacyIndex = new LegacyStructureIndex();
        Set<Integer> observedVersions = new HashSet<>();
        Map<String, String> dimGenerators = new HashMap<>();

        Path levelDatPath = worldDir.resolve("level.dat");
        if (!Files.isRegularFile(levelDatPath)) {
            return new FileFixResult(
                    -1,
                    false,
                    legacyIndex,
                    dimGenerators,
                    observedVersions,
                    elapsedFileFixMs(start, initBeforeMs));
        }

        FastCompoundTag rawLevelRootFast = readCompressedFastTag(levelDatPath, LEVEL_READ_MAX_BYTES);
        FastCompoundTag rawLevelDataFast = rawLevelRootFast.getCompound("Data");
        if (rawLevelDataFast == null) {
            rawLevelDataFast = new FastCompoundTag();
        }
        int initialDataVersion = rawLevelDataFast.getInt("DataVersion", -1);
        if (initialDataVersion >= 0) {
            observedVersions.add(initialDataVersion);
        }

        int effectiveFrom = worldVersionToFileFixerVersion(initialDataVersion);

        // Zero-DFU fast path for 1.21.11 (4671) -> 26.4.1 (5141) (avoids loading DataFixers/SharedConstants!).
        if (allowFastPath
                && targetVersion == FastPath1_21_11.TO_VERSION
                && initialDataVersion == FastPath1_21_11.FROM_VERSION
                && FastPath1_21_11.canHandleLevel(initialDataVersion, FILE_FIXER_INTRODUCED_VERSION)
                && FastPath1_21_11.canHandleLevel(FILE_FIXER_INTRODUCED_VERSION, HARDCORE_SPECTATOR_FIX_VERSION)
                && FastPath1_21_11.canHandleLevel(HARDCORE_SPECTATOR_FIX_VERSION, targetVersion)) {
            // 1. 4772 file moves & level.dat extraction directly on FastCompoundTag.
            applyResourcePackLocationFix(worldDir);
            applyDimensionStorageFix(worldDir);
            applyPlayerStorageFix(worldDir);
            FastLevelSplitResult split = applyLevelDatToSavedDataFixFast(
                    worldDir, rawLevelDataFast, initialDataVersion, FILE_FIXER_INTRODUCED_VERSION, deflateLevel);
            applyRemoveObsoleteFilesFix(worldDir);

            // 2. 4773: GeneratedStructuresRenameFileFix
            applyGeneratedStructuresRenameFix(worldDir);

            // 3. 4899: ReenableSpectatorsGenerateChunksInHardcoreWorldsFileFix
            FastCompoundTag levelData = split.levelData();
            FastPath1_21_11.upgradeLevel(levelData, FILE_FIXER_INTRODUCED_VERSION, HARDCORE_SPECTATOR_FIX_VERSION);
            applyReenableSpectatorsInHardcoreFixFast(worldDir, levelData, HARDCORE_SPECTATOR_FIX_VERSION, deflateLevel);

            // 4. Final 5141 level.dat update + delete level.dat_old & session.lock.
            FastPath1_21_11.upgradeLevel(levelData, HARDCORE_SPECTATOR_FIX_VERSION, targetVersion);
            writeTargetLevelDatFast(levelDatPath, levelData, targetVersion, deflateLevel, epochMillis);
            Files.deleteIfExists(worldDir.resolve("level.dat_old"));
            Files.deleteIfExists(worldDir.resolve("session.lock"));

            // WORLD_GEN_SETTINGS has 0 fixes in (4671, 5141], so read directly from FastCompoundTag!
            if (split.worldGenSettingsAt4772() != null) {
                extractDimensionGeneratorsFromFastData(split.worldGenSettingsAt4772(), dimGenerators);
            } else {
                extractDimensionGeneratorsFast(worldDir, targetVersion, dimGenerators);
            }

            return new FileFixResult(
                    initialDataVersion,
                    true,
                    legacyIndex,
                    dimGenerators,
                    observedVersions,
                    elapsedFileFixMs(start, initBeforeMs));
        }

        // Fast no-DFU generator extraction when already at or above targetVersion (e.g., 26.4.1 worlds).
        if (effectiveFrom >= targetVersion) {
            extractDimensionGeneratorsFast(worldDir, targetVersion, dimGenerators);
            return new FileFixResult(
                    initialDataVersion,
                    false,
                    legacyIndex,
                    dimGenerators,
                    observedVersions,
                    elapsedFileFixMs(start, initBeforeMs));
        }

        // After the last FileFix (4899), no file moves run, but level.dat metadata still needs
        // updating to targetVersion (and level.dat_old/session.lock cleanup).
        if (effectiveFrom >= HARDCORE_SPECTATOR_FIX_VERSION
                && isZeroFixLevelTransition(effectiveFrom, targetVersion)) {
            writeTargetLevelDatFast(levelDatPath, rawLevelDataFast, targetVersion, deflateLevel, epochMillis);
            Files.deleteIfExists(worldDir.resolve("level.dat_old"));
            Files.deleteIfExists(worldDir.resolve("session.lock"));
            extractDimensionGeneratorsFast(worldDir, targetVersion, dimGenerators);
            return new FileFixResult(
                    initialDataVersion,
                    true,
                    legacyIndex,
                    dimGenerators,
                    observedVersions,
                    elapsedFileFixMs(start, initBeforeMs));
        }

        CompoundTag rawLevelData = FastNbtBridge.toVanilla(rawLevelDataFast);

        // 1. Fused 1493: LegacyStructureFileFix (must run BEFORE directory moves!)
        if (effectiveFrom < LEGACY_STRUCTURE_FIX_VERSION) {
            collectLegacyStructures(worldDir, rawLevelData, legacyIndex);
            if (!legacyIndex.isEmpty()) {
                observedVersions.add(LEGACY_STRUCTURE_FIX_VERSION);
            }
        }

        // 2. 4772: ResourcePackLocationFileFix, DimensionStorageFileFix, PlayerStorageFileFix,
        //          LevelDatToSavedDataFileFix, RemoveObsoleteFilesFileFix
        CompoundTag chainedLevelData = null;
        int chainedLevelVersion = -1;
        CompoundTag extractedWorldGenAt4772 = null;
        if (effectiveFrom < FILE_FIXER_INTRODUCED_VERSION && targetVersion >= FILE_FIXER_INTRODUCED_VERSION) {
            applyResourcePackLocationFix(worldDir);
            applyDimensionStorageFix(worldDir);
            applyPlayerStorageFix(worldDir);
            LevelSplitResult split = applyLevelDatToSavedDataFix(worldDir, FILE_FIXER_INTRODUCED_VERSION, deflateLevel);
            chainedLevelData = split.levelData();
            chainedLevelVersion = split.levelData() != null ? FILE_FIXER_INTRODUCED_VERSION : -1;
            extractedWorldGenAt4772 = split.worldGenSettingsAt4772();
            applyRemoveObsoleteFilesFix(worldDir);
        }

        // 3. 4773: GeneratedStructuresRenameFileFix
        if (effectiveFrom < GENERATED_STRUCTURES_FIX_VERSION && targetVersion >= GENERATED_STRUCTURES_FIX_VERSION) {
            applyGeneratedStructuresRenameFix(worldDir);
        }

        // 4. 4899: ReenableSpectatorsGenerateChunksInHardcoreWorldsFileFix
        if (effectiveFrom < HARDCORE_SPECTATOR_FIX_VERSION && targetVersion >= HARDCORE_SPECTATOR_FIX_VERSION) {
            if (chainedLevelData == null) {
                CompoundTag root = readCompressedTag(levelDatPath, LEVEL_READ_MAX_BYTES);
                CompoundTag rawData = root.getCompoundOrEmpty("Data");
                chainedLevelVersion = getDataVersion(rawData, -1);
                chainedLevelData = rawData;
            }
            // V4771 redefines LEVEL as LIGHTWEIGHT_LEVEL (DSL.remainder()), with 0 fixers in (4771, 5141].
            if (!isZeroFixLevelTransition(chainedLevelVersion, HARDCORE_SPECTATOR_FIX_VERSION)) {
                chainedLevelData = StandaloneDfu.upgrade(
                        DataFixTypes.LEVEL,
                        chainedLevelData,
                        chainedLevelVersion,
                        HARDCORE_SPECTATOR_FIX_VERSION);
            }
            chainedLevelVersion = HARDCORE_SPECTATOR_FIX_VERSION;
            applyReenableSpectatorsInHardcoreFix(worldDir, chainedLevelData, HARDCORE_SPECTATOR_FIX_VERSION, deflateLevel);
        }

        // 5. FileFixerUpper.writeUpdatedLevelData + delete level.dat_old & session.lock
        if (chainedLevelData == null) {
            writeUpdatedLevelDat(levelDatPath, targetVersion, deflateLevel, epochMillis);
        } else {
            writeUpdatedLevelDatFromData(levelDatPath, chainedLevelData, chainedLevelVersion, targetVersion, deflateLevel, epochMillis);
        }
        Files.deleteIfExists(worldDir.resolve("level.dat_old"));
        Files.deleteIfExists(worldDir.resolve("session.lock"));

        // Extract generator IDs from the already-upgraded in-memory world_gen_settings when possible.
        if (extractedWorldGenAt4772 != null) {
            extractDimensionGeneratorsFromData(extractedWorldGenAt4772, FILE_FIXER_INTRODUCED_VERSION, targetVersion, dimGenerators);
        } else {
            extractDimensionGenerators(worldDir, targetVersion, dimGenerators);
        }

        return new FileFixResult(
                initialDataVersion,
                true,
                legacyIndex,
                dimGenerators,
                observedVersions,
                elapsedFileFixMs(start, initBeforeMs));
    }

    private static double elapsedFileFixMs(long startNanos, double initBeforeMs) {
        double wallMs = (System.nanoTime() - startNanos) / 1_000_000.0;
        double initDuringMs = StandaloneDfu.initMs() - initBeforeMs;
        // Avoid double-counting lazy DFU initialization triggered inside filefix.
        return initDuringMs > 0.0 ? Math.max(0.0, wallMs - initDuringMs) : wallMs;
    }

    private static boolean isZeroFixLevelTransition(int fromVersion, int toVersion) {
        return fromVersion >= FILE_FIXER_INTRODUCED_VERSION
                && toVersion <= StandaloneDfu.TARGET_WORLD_VERSION;
    }

    private static boolean isZeroFixSavedDataGameRulesTransition(int toVersion) {
        return toVersion <= StandaloneDfu.TARGET_WORLD_VERSION;
    }

    private static boolean isZeroFixWorldGenSettingsTransition(int fromVersion, int toVersion) {
        return fromVersion >= FILE_FIXER_INTRODUCED_VERSION
                && toVersion <= StandaloneDfu.TARGET_WORLD_VERSION;
    }

    private static void ensureDirectory(Path dir, Set<Path> createdDirs) throws IOException {
        if (dir != null && !createdDirs.contains(dir)) {
            Files.createDirectories(dir);
            createdDirs.add(dir);
        }
    }

    private record LevelSplitResult(CompoundTag levelData, CompoundTag worldGenSettingsAt4772) {
    }

    private record FastLevelSplitResult(FastCompoundTag levelData, FastCompoundTag worldGenSettingsAt4772) {
    }

    private static FastLevelSplitResult applyLevelDatToSavedDataFixFast(
            Path worldDir,
            FastCompoundTag rawData,
            int sourceVersion,
            int fixVersion,
            int deflateLevel) throws IOException {
        // Matches LevelDat.read(): upgrades Data to 4772 without overwriting DataVersion yet.
        FastCompoundTag data = FastPath1_21_11.upgradeLevel(rawData, sourceVersion, fixVersion);

        extractSavedDataFast(data, "dragon_fight",
                worldDir.resolve("dimensions/minecraft/the_end/data/minecraft/ender_dragon_fight.dat"),
                fixVersion, deflateLevel);

        extractPlayerDataFast(data, worldDir, fixVersion, deflateLevel);

        extractSavedDataFast(data, "wandering_trader_migration_data",
                worldDir.resolve("data/minecraft/wandering_trader.dat"),
                fixVersion, deflateLevel);

        extractSavedDataFast(data, "CustomBossEvents",
                worldDir.resolve("data/minecraft/custom_boss_events.dat"),
                fixVersion, deflateLevel);

        extractSavedDataFast(data, "weather_data",
                worldDir.resolve("data/minecraft/weather.dat"),
                fixVersion, deflateLevel);

        extractSavedDataFast(data, "scheduled_events",
                worldDir.resolve("data/minecraft/scheduled_events.dat"),
                fixVersion, deflateLevel);

        extractWorldBorderFast(data, worldDir, fixVersion, deflateLevel);

        extractSavedDataFast(data, "game_rules",
                worldDir.resolve("data/minecraft/game_rules.dat"),
                fixVersion, deflateLevel);

        // WORLD_GEN_SETTINGS has 0 fixes in (4671, 5141].
        FastCompoundTag worldGenAt4772 = extractWorldGenSettingsFast(data,
                worldDir.resolve("data/minecraft/world_gen_settings.dat"),
                fixVersion, deflateLevel);

        extractSavedDataFast(data, "world_clocks",
                worldDir.resolve("data/minecraft/world_clocks.dat"),
                fixVersion, deflateLevel);

        data.putInt("DataVersion", fixVersion);
        FastCompoundTag outRoot = new FastCompoundTag(1);
        outRoot.put("Data", data);
        writeCompressedFastTagAtomic(worldDir.resolve("level.dat"), outRoot, deflateLevel);
        return new FastLevelSplitResult(data, worldGenAt4772);
    }

    private static void extractSavedDataFast(
            FastCompoundTag levelData,
            String key,
            Path dstPath,
            int targetVersion,
            int deflateLevel) throws IOException {
        FastTag value = levelData.remove(key);
        if (value == null) {
            return;
        }
        FastCompoundTag wrapper = new FastCompoundTag(2);
        wrapper.put("data", value.copy());
        wrapper.putInt("DataVersion", targetVersion);
        writeCompressedFastTagAtomic(dstPath, wrapper, deflateLevel);
    }

    private static void extractPlayerDataFast(
            FastCompoundTag levelData,
            Path worldDir,
            int fixVersion,
            int deflateLevel) throws IOException {
        FastTag rawPlayer = levelData.get("Player");
        if (!(rawPlayer instanceof FastCompoundTag playerTag)) {
            return;
        }
        int playerVer = playerTag.getInt("DataVersion", -1);
        FastCompoundTag upgradedPlayer;
        if (FastPath1_21_11.canHandlePlayer(playerVer, fixVersion)) {
            upgradedPlayer = FastPath1_21_11.upgradePlayer(playerTag, playerVer, fixVersion);
        } else {
            CompoundTag vanilla = FastNbtBridge.toVanilla(playerTag);
            CompoundTag fixed = StandaloneDfu.upgrade(DataFixTypes.PLAYER, vanilla, playerVer, fixVersion);
            upgradedPlayer = FastNbtBridge.fromVanillaTakeOwnership(fixed);
        }
        FastTag uuidTag = upgradedPlayer.get("UUID");
        if (uuidTag == null) {
            upgradedPlayer.putInt("DataVersion", fixVersion);
            Path outPlayer = worldDir.resolve("players/data").resolve(NIL_UUID.toString() + ".dat");
            writeCompressedFastTagAtomic(outPlayer, upgradedPlayer, deflateLevel);
            levelData.put("singleplayer_uuid", FastIntArrayTag.of(uuidToIntArray(NIL_UUID)));
        } else {
            levelData.put("singleplayer_uuid", uuidTag.copy());
        }
        levelData.remove("Player");
    }

    private static void extractWorldBorderFast(
            FastCompoundTag levelData,
            Path worldDir,
            int fixVersion,
            int deflateLevel) throws IOException {
        FastTag rawBorder = levelData.get("world_border");
        if (!(rawBorder instanceof FastCompoundTag borderTag)) {
            return;
        }
        writeBorderFileFast(worldDir.resolve("dimensions/minecraft/overworld/data/minecraft/world_border.dat"),
                borderTag, 1.0, fixVersion, deflateLevel);
        writeBorderFileFast(worldDir.resolve("dimensions/minecraft/the_nether/data/minecraft/world_border.dat"),
                borderTag, 8.0, fixVersion, deflateLevel);
        writeBorderFileFast(worldDir.resolve("dimensions/minecraft/the_end/data/minecraft/world_border.dat"),
                borderTag, 1.0, fixVersion, deflateLevel);
        levelData.remove("world_border");
    }

    private static void writeBorderFileFast(
            Path dstPath,
            FastCompoundTag template,
            double divisor,
            int fixVersion,
            int deflateLevel) throws IOException {
        FastCompoundTag copy = template.copy();
        if (copy.contains("center_x")) {
            copy.putDouble("center_x", copy.getDouble("center_x", 0.0) / divisor);
        }
        if (copy.contains("center_z")) {
            copy.putDouble("center_z", copy.getDouble("center_z", 0.0) / divisor);
        }
        FastCompoundTag wrapper = new FastCompoundTag(2);
        wrapper.put("data", copy);
        wrapper.putInt("DataVersion", fixVersion);
        writeCompressedFastTagAtomic(dstPath, wrapper, deflateLevel);
    }

    private static FastCompoundTag extractWorldGenSettingsFast(
            FastCompoundTag levelData,
            Path dstPath,
            int fixVersion,
            int deflateLevel) throws IOException {
        FastTag rawSettings = levelData.get("world_gen_settings");
        if (!(rawSettings instanceof FastCompoundTag settingsTag)) {
            return null;
        }
        int sourceVersion = levelData.getInt("DataVersion", -1);
        FastCompoundTag upgraded;
        if (sourceVersion >= FastPath1_21_11.FROM_VERSION) {
            // WORLD_GEN_SETTINGS has 0 active fixes in (4671, 5141].
            upgraded = settingsTag.copy();
        } else {
            CompoundTag vanilla = FastNbtBridge.toVanilla(settingsTag);
            CompoundTag fixed = StandaloneDfu.upgrade(DataFixTypes.WORLD_GEN_SETTINGS, vanilla, sourceVersion, fixVersion);
            upgraded = FastNbtBridge.fromVanillaTakeOwnership(fixed);
        }
        FastCompoundTag wrapper = new FastCompoundTag(2);
        wrapper.put("data", upgraded);
        wrapper.putInt("DataVersion", fixVersion);
        writeCompressedFastTagAtomic(dstPath, wrapper, deflateLevel);
        levelData.remove("world_gen_settings");
        return wrapper;
    }

    private static void applyReenableSpectatorsInHardcoreFixFast(
            Path worldDir,
            FastCompoundTag levelData,
            int fixVersion,
            int deflateLevel) throws IOException {
        if (!levelData.contains("singleplayer_uuid")) {
            return;
        }
        FastCompoundTag diff = levelData.getCompound("difficulty_settings");
        if (diff == null || !diff.getBoolean("hardcore", false)) {
            return;
        }
        Path gameRulesPath = worldDir.resolve("data/minecraft/game_rules.dat");
        if (!Files.isRegularFile(gameRulesPath)) {
            return;
        }
        FastCompoundTag grRoot = readCompressedFastTag(gameRulesPath, Long.MAX_VALUE);
        int grVer = grRoot.getInt("DataVersion", -1);
        FastCompoundTag grData;
        if (grVer >= FastPath1_21_11.FROM_VERSION) {
            // SAVED_DATA_GAME_RULES has 0 active fixes across all versions.
            grData = grRoot.getCompound("data");
            if (grData == null) {
                grData = new FastCompoundTag();
            }
        } else {
            CompoundTag vanilla = FastNbtBridge.toVanilla(grRoot);
            CompoundTag upgraded = StandaloneDfu.upgrade(DataFixTypes.SAVED_DATA_GAME_RULES, vanilla, grVer, fixVersion);
            grData = FastNbtBridge.fromVanillaTakeOwnership(upgraded.getCompoundOrEmpty("data"));
        }
        if (grData.contains("minecraft:spectators_generate_chunks")) {
            grData.putBoolean("minecraft:spectators_generate_chunks", true);
        }
        FastCompoundTag wrapper = new FastCompoundTag(2);
        wrapper.put("data", grData);
        wrapper.putInt("DataVersion", fixVersion);
        writeCompressedFastTagAtomic(gameRulesPath, wrapper, deflateLevel);
    }

    private static void extractDimensionGeneratorsFast(
            Path worldDir,
            int targetVersion,
            Map<String, String> outGenerators) throws IOException {
        Path wgsPath = worldDir.resolve("data/minecraft/world_gen_settings.dat");
        if (!Files.isRegularFile(wgsPath)) {
            return;
        }
        FastCompoundTag raw = readCompressedFastTag(wgsPath, Long.MAX_VALUE);
        int docVer = raw.getInt("DataVersion", -1);
        if (docVer >= FastPath1_21_11.FROM_VERSION) {
            // Zero active SAVED_DATA_WORLD_GEN_SETTINGS fixes for 4671+.
            extractDimensionGeneratorsFromFastData(raw, outGenerators);
        } else {
            CompoundTag vanilla = FastNbtBridge.toVanilla(raw);
            extractDimensionGeneratorsFromData(vanilla, docVer, targetVersion, outGenerators);
        }
    }

    private static void extractDimensionGeneratorsFromFastData(
            FastCompoundTag wgsWrapper,
            Map<String, String> outGenerators) {
        FastCompoundTag data = wgsWrapper.getCompound("data");
        if (data == null) {
            return;
        }
        FastCompoundTag dims = data.getCompound("dimensions");
        if (dims == null) {
            return;
        }
        for (String dimId : dims.keySet()) {
            FastCompoundTag stem = dims.getCompound(dimId);
            if (stem == null) {
                continue;
            }
            FastCompoundTag gen = stem.getCompound("generator");
            if (gen == null) {
                continue;
            }
            String genType = gen.getString("type");
            if (genType != null && !genType.isEmpty()) {
                outGenerators.put(dimId, genType);
            }
        }
    }

    static FastCompoundTag readCompressedFastTag(Path path, long maxBytes) throws IOException {
        byte[] gz = Files.readAllBytes(path);
        byte[] raw = RegionCodec.decompressGzip(gz);
        if (raw.length > maxBytes) {
            throw new IOException("Uncompressed NBT exceeds quota (" + raw.length + " > " + maxBytes + "): " + path);
        }
        return FastNbtIo.read(raw, 0, raw.length, maxBytes, MAX_NBT_DEPTH);
    }

    static void writeCompressedFastTagAtomic(Path path, FastCompoundTag tag, int deflateLevel) throws IOException {
        byte[] raw = FastNbtIo.write(tag);
        byte[] gz = RegionCodec.compressGzip(raw, deflateLevel);
        AtomicFiles.writeAtomic(path, gz);
    }

    private static void writeTargetLevelDatFast(
            Path levelDatPath,
            FastCompoundTag levelData,
            int targetVersion,
            int deflateLevel,
            long epochMillis) throws IOException {
        levelData.putInt("DataVersion", targetVersion);
        levelData.putLong("LastPlayed", epochMillis);
        FastCompoundTag versionTag = new FastCompoundTag(4);
        versionTag.putString("Name", StandaloneDfu.TARGET_VERSION_NAME);
        versionTag.putInt("Id", targetVersion);
        versionTag.putBoolean("Snapshot", !StandaloneDfu.TARGET_STABLE);
        versionTag.putString("Series", StandaloneDfu.TARGET_SERIES);
        levelData.put("Version", versionTag);
        FastCompoundTag outRoot = new FastCompoundTag(1);
        outRoot.put("Data", levelData);
        writeCompressedFastTagAtomic(levelDatPath, outRoot, deflateLevel);
    }

    private static void collectLegacyStructures(
            Path worldDir,
            CompoundTag rawLevelData,
            LegacyStructureIndex index) throws IOException {
        // Check overworld, nether, and end legacy structure .dat files in OLD_* locations.
        readLegacyStructureGroup(worldDir, OVERWORLD_ID, List.of(""), OVERWORLD_LEGACY_STRUCTURES, index);
        readLegacyStructureGroup(worldDir, NETHER_ID, List.of("", "DIM-1"), NETHER_LEGACY_STRUCTURES, index);
        readLegacyStructureGroup(worldDir, END_ID, List.of("", "DIM1"), END_LEGACY_STRUCTURES, index);

        if (index.isEmpty()) {
            return;
        }

        // Match LegacyStructureFileFix.lambda$makeFixer$4 generator resolution:
        // LevelDat.read() upgrades level.dat Data to 1493 first.
        int levelVer = getDataVersion(rawLevelData, -1);
        CompoundTag levelAt1493 = StandaloneDfu.upgrade(
                DataFixTypes.LEVEL,
                rawLevelData.copy(),
                levelVer,
                LEGACY_STRUCTURE_FIX_VERSION);
        String genName = levelAt1493.getStringOr("generatorName", "buffet");
        String overworldGen = switch (genName) {
            case "flat" -> "minecraft:flat";
            case "debug_all_block_states" -> "minecraft:debug";
            default -> "minecraft:noise";
        };
        index.setLegacyGenerator(OVERWORLD_ID, overworldGen);
        index.setLegacyGenerator(NETHER_ID, "minecraft:noise");
        index.setLegacyGenerator(END_ID, "minecraft:noise");
    }

    private static void readLegacyStructureGroup(
            Path worldDir,
            String dimensionId,
            List<String> prefixes,
            List<String> structureNames,
            LegacyStructureIndex index) throws IOException {
        for (String name : structureNames) {
            for (String prefix : prefixes) {
                Path datPath = prefix.isEmpty()
                        ? worldDir.resolve("data").resolve(name + ".dat")
                        : worldDir.resolve(prefix).resolve("data").resolve(name + ".dat");
                if (!Files.isRegularFile(datPath)) {
                    continue;
                }
                CompoundTag root = readCompressedTag(datPath, Long.MAX_VALUE);
                int docVer = getDataVersion(root, -1);
                CompoundTag upgraded = StandaloneDfu.upgrade(
                        DataFixTypes.SAVED_DATA_STRUCTURE_FEATURE_INDICES,
                        root,
                        docVer,
                        LEGACY_STRUCTURE_FIX_VERSION);
                CompoundTag data = upgraded.getCompoundOrEmpty("data");
                CompoundTag features = data.getCompoundOrEmpty("Features");
                for (String featureKey : features.keySet()) {
                    CompoundTag feature = features.getCompoundOrEmpty(featureKey);
                    int chunkX = feature.getIntOr("ChunkX", 0);
                    int chunkZ = feature.getIntOr("ChunkZ", 0);
                    long startKey = McaFile.packChunkKey(chunkX, chunkZ);

                    CompoundTag startCopy = feature.copy();
                    ListTag children = startCopy.getListOrEmpty("Children");
                    if (!children.isEmpty() && children.getFirst() instanceof CompoundTag firstChild) {
                        String childId = firstChild.getStringOr("id", "");
                        String mapped = LEGACY_TO_CURRENT_STRUCTURE.get(childId);
                        if (mapped != null) {
                            startCopy.putString("id", mapped);
                        }
                    }

                    String structId = startCopy.getStringOr("id", "");
                    if (structId.isEmpty() && !startCopy.contains("id")) {
                        continue;
                    }
                    index.computeIfAbsent(dimensionId, startKey).addStart(structId, startCopy);
                    for (int x = chunkX - 8; x <= chunkX + 8; x++) {
                        for (int z = chunkZ - 8; z <= chunkZ + 8; z++) {
                            index.computeIfAbsent(dimensionId, McaFile.packChunkKey(x, z))
                                    .addIndex(structId, startKey);
                        }
                    }
                }
            }
        }
    }

    private static void applyResourcePackLocationFix(Path worldDir) throws IOException {
        moveIfExists(worldDir, "resources.zip", "resourcepacks/resources.zip");
    }

    private static void applyDimensionStorageFix(Path worldDir) throws IOException {
        // 1. Inside every discovered dimension's data/ folder (defaulting to the 3 vanilla dims).
        List<Path> dimDataDirs = discoverDimensionDataFolders(worldDir);
        for (Path dimData : dimDataDirs) {
            moveIfExists(dimData, "chunks.dat", "minecraft/chunk_tickets.dat");
            moveIfExists(dimData, "raids.dat", "minecraft/raids.dat");
            moveIfExists(dimData, "world_border.dat", "minecraft/world_border.dat");
        }

        // 2. Group move for legacy dimension data folders.
        Map<String, String> dataGroups = new LinkedHashMap<>();
        dataGroups.put("data", "dimensions/minecraft/overworld/data/minecraft");
        dataGroups.put("DIM-1/data", "dimensions/minecraft/the_nether/data/minecraft");
        dataGroups.put("DIM1/data", "dimensions/minecraft/the_end/data/minecraft");
        for (Map.Entry<String, String> e : dataGroups.entrySet()) {
            Path srcDir = worldDir.resolve(e.getKey());
            Path dstDir = worldDir.resolve(e.getValue());
            moveFileBetweenDirs(srcDir, dstDir, "chunks.dat", "chunk_tickets.dat");
            moveFileBetweenDirs(srcDir, dstDir, "raids.dat", "raids.dat");
            moveFileBetweenDirs(srcDir, dstDir, "raids_end.dat", "raids.dat");
            moveFileBetweenDirs(srcDir, dstDir, "world_border.dat", "world_border.dat");
        }

        // 3. Delete empty (or .DS_Store-only) legacy data dirs.
        deleteFileOrEmptyDirectory(worldDir.resolve("DIM1/data"));
        deleteFileOrEmptyDirectory(worldDir.resolve("DIM-1/data"));

        // 4. Root data/ namespacing and regex moves.
        Path rootData = worldDir.resolve("data");
        if (Files.isDirectory(rootData)) {
            moveIfExists(rootData, "scoreboard.dat", "minecraft/scoreboard.dat");
            moveIfExists(rootData, "stopwatches.dat", "minecraft/stopwatches.dat");
            regexMove(rootData, COMMAND_STORAGE_PATTERN, "$1/command_storage\\.dat");
            moveIfExists(rootData, "idcounts.dat", "minecraft/maps/last_id.dat");
            regexMove(rootData, MAP_FILE_PATTERN, "minecraft/maps/$1\\.dat");
            moveIfExists(rootData, "random_sequences.dat", "minecraft/random_sequences.dat");
        }

        // 5. Group move for chunk storage folders.
        Map<String, String> dimGroups = new LinkedHashMap<>();
        dimGroups.put("", "dimensions/minecraft/overworld");
        dimGroups.put("DIM-1", "dimensions/minecraft/the_nether");
        dimGroups.put("DIM1", "dimensions/minecraft/the_end");
        for (Map.Entry<String, String> e : dimGroups.entrySet()) {
            Path srcDir = e.getKey().isEmpty() ? worldDir : worldDir.resolve(e.getKey());
            Path dstDir = worldDir.resolve(e.getValue());
            moveFileBetweenDirs(srcDir, dstDir, "region", "region");
            moveFileBetweenDirs(srcDir, dstDir, "entities", "entities");
            moveFileBetweenDirs(srcDir, dstDir, "poi", "poi");
        }

        // 6. Delete empty (or .DS_Store-only) legacy dimension folders.
        deleteFileOrEmptyDirectory(worldDir.resolve("DIM-1"));
        deleteFileOrEmptyDirectory(worldDir.resolve("DIM1"));
    }

    private static List<Path> discoverDimensionDataFolders(Path worldDir) throws IOException {
        List<Path> result = new ArrayList<>();
        for (AtomicFiles.DiscoveredDimension dim : AtomicFiles.discoverDimensions(worldDir)) {
            result.add(dim.dir().resolve("data"));
        }
        if (result.isEmpty()) {
            result.add(worldDir.resolve("dimensions/minecraft/overworld/data"));
            result.add(worldDir.resolve("dimensions/minecraft/the_nether/data"));
            result.add(worldDir.resolve("dimensions/minecraft/the_end/data"));
        }
        return result;
    }

    private static void applyPlayerStorageFix(Path worldDir) throws IOException {
        moveIfExists(worldDir, "advancements", "players/advancements");
        moveIfExists(worldDir, "playerdata", "players/data");
        moveIfExists(worldDir, "stats", "players/stats");
    }

    private static LevelSplitResult applyLevelDatToSavedDataFix(
            Path worldDir,
            int fixVersion,
            int deflateLevel) throws IOException {
        Path levelDatPath = worldDir.resolve("level.dat");
        if (!Files.isRegularFile(levelDatPath)) {
            return new LevelSplitResult(null, null);
        }
        CompoundTag root = readCompressedTag(levelDatPath, LEVEL_READ_MAX_BYTES);
        CompoundTag rawData = root.getCompoundOrEmpty("Data");
        int sourceVersion = getDataVersion(rawData, -1);

        // Matches LevelDat.read(): DFU upgrades Data to 4772 without overwriting DataVersion yet.
        CompoundTag data = StandaloneDfu.upgrade(
                DataFixTypes.LEVEL,
                rawData,
                sourceVersion,
                fixVersion);

        // Exact extraction order matching LevelDatToSavedDataFileFix.lambda$makeFixer$1.
        extractSavedData(data, "dragon_fight",
                worldDir.resolve("dimensions/minecraft/the_end/data/minecraft/ender_dragon_fight.dat"),
                fixVersion, deflateLevel);

        extractPlayerData(data, worldDir, fixVersion, deflateLevel);

        extractSavedData(data, "wandering_trader_migration_data",
                worldDir.resolve("data/minecraft/wandering_trader.dat"),
                fixVersion, deflateLevel);

        extractSavedData(data, "CustomBossEvents",
                worldDir.resolve("data/minecraft/custom_boss_events.dat"),
                fixVersion, deflateLevel);

        extractSavedData(data, "weather_data",
                worldDir.resolve("data/minecraft/weather.dat"),
                fixVersion, deflateLevel);

        extractSavedData(data, "scheduled_events",
                worldDir.resolve("data/minecraft/scheduled_events.dat"),
                fixVersion, deflateLevel);

        extractWorldBorder(data, worldDir, fixVersion, deflateLevel);

        extractSavedData(data, "game_rules",
                worldDir.resolve("data/minecraft/game_rules.dat"),
                fixVersion, deflateLevel);

        CompoundTag worldGenAt4772 = extractWorldGenSettings(data,
                worldDir.resolve("data/minecraft/world_gen_settings.dat"),
                fixVersion, deflateLevel);

        extractSavedData(data, "world_clocks",
                worldDir.resolve("data/minecraft/world_clocks.dat"),
                fixVersion, deflateLevel);

        // LevelDat.write() stamps targetVersion (4772) onto Data and wraps in root {Data: ...}.
        data.putInt("DataVersion", fixVersion);
        CompoundTag outRoot = new CompoundTag();
        outRoot.put("Data", data);
        writeCompressedTagAtomic(levelDatPath, outRoot, deflateLevel);
        return new LevelSplitResult(data, worldGenAt4772);
    }

    private static void extractSavedData(
            CompoundTag levelData,
            String key,
            Path dstPath,
            int targetVersion,
            int deflateLevel) throws IOException {
        Tag value = levelData.get(key);
        if (value == null) {
            return;
        }
        CompoundTag wrapper = new CompoundTag();
        wrapper.put("data", value.copy());
        wrapper.putInt("DataVersion", targetVersion);
        writeCompressedTagAtomic(dstPath, wrapper, deflateLevel);
        levelData.remove(key);
    }

    private static void extractPlayerData(
            CompoundTag levelData,
            Path worldDir,
            int fixVersion,
            int deflateLevel) throws IOException {
        Tag rawPlayer = levelData.get("Player");
        if (!(rawPlayer instanceof CompoundTag playerTag)) {
            return;
        }
        int playerVer = getDataVersion(playerTag, -1);
        CompoundTag upgradedPlayer = StandaloneDfu.upgrade(
                DataFixTypes.PLAYER,
                playerTag,
                playerVer,
                fixVersion);

        Tag uuidTag = upgradedPlayer.get("UUID");
        if (uuidTag == null) {
            upgradedPlayer.putInt("DataVersion", fixVersion);
            Path outPlayer = worldDir.resolve("players/data").resolve(NIL_UUID.toString() + ".dat");
            writeCompressedTagAtomic(outPlayer, upgradedPlayer, deflateLevel);
            levelData.putIntArray("singleplayer_uuid", uuidToIntArray(NIL_UUID));
        } else {
            levelData.put("singleplayer_uuid", uuidTag.copy());
        }
        levelData.remove("Player");
    }

    private static void extractWorldBorder(
            CompoundTag levelData,
            Path worldDir,
            int fixVersion,
            int deflateLevel) throws IOException {
        Tag rawBorder = levelData.get("world_border");
        if (!(rawBorder instanceof CompoundTag borderTag)) {
            return;
        }
        writeBorderFile(worldDir.resolve("dimensions/minecraft/overworld/data/minecraft/world_border.dat"),
                borderTag, 1.0, fixVersion, deflateLevel);
        writeBorderFile(worldDir.resolve("dimensions/minecraft/the_nether/data/minecraft/world_border.dat"),
                borderTag, 8.0, fixVersion, deflateLevel);
        writeBorderFile(worldDir.resolve("dimensions/minecraft/the_end/data/minecraft/world_border.dat"),
                borderTag, 1.0, fixVersion, deflateLevel);
        levelData.remove("world_border");
    }

    private static void writeBorderFile(
            Path dstPath,
            CompoundTag template,
            double divisor,
            int fixVersion,
            int deflateLevel) throws IOException {
        CompoundTag copy = template.copy();
        if (copy.contains("center_x")) {
            copy.putDouble("center_x", copy.getDoubleOr("center_x", 0.0) / divisor);
        }
        if (copy.contains("center_z")) {
            copy.putDouble("center_z", copy.getDoubleOr("center_z", 0.0) / divisor);
        }
        CompoundTag wrapper = new CompoundTag();
        wrapper.put("data", copy);
        wrapper.putInt("DataVersion", fixVersion);
        writeCompressedTagAtomic(dstPath, wrapper, deflateLevel);
    }

    private static CompoundTag extractWorldGenSettings(
            CompoundTag levelData,
            Path dstPath,
            int fixVersion,
            int deflateLevel) throws IOException {
        Tag rawSettings = levelData.get("world_gen_settings");
        if (!(rawSettings instanceof CompoundTag settingsTag)) {
            return null;
        }
        // Matches LevelDatToSavedDataFileFix.extractWorldGenSettingsToFile: reads DataVersion from
        // the enclosing level Data tag (which has not yet been stamped to 4772).
        int sourceVersion = getDataVersion(levelData, -1);
        CompoundTag upgraded = StandaloneDfu.upgrade(
                DataFixTypes.WORLD_GEN_SETTINGS,
                settingsTag,
                sourceVersion,
                fixVersion);
        CompoundTag wrapper = new CompoundTag();
        wrapper.put("data", upgraded);
        wrapper.putInt("DataVersion", fixVersion);
        writeCompressedTagAtomic(dstPath, wrapper, deflateLevel);
        levelData.remove("world_gen_settings");
        return wrapper;
    }

    private static void applyRemoveObsoleteFilesFix(Path worldDir) throws IOException {
        deleteFileOrEmptyDirectory(worldDir.resolve("data/villages.dat"));
        deleteFileOrEmptyDirectory(worldDir.resolve("data/villages_end.dat"));
        deleteFileOrEmptyDirectory(worldDir.resolve("data/villages_nether.dat"));
        deleteFileOrEmptyDirectory(worldDir.resolve("data/advancements"));
        deleteFileOrEmptyDirectory(worldDir.resolve("data/functions"));
        for (String name : ALL_OBSOLETE_STRUCTURES) {
            deleteFileOrEmptyDirectory(worldDir.resolve("data/" + name + ".dat"));
            deleteFileOrEmptyDirectory(worldDir.resolve("data/" + name + "_index.dat"));
        }
    }

    private static void applyGeneratedStructuresRenameFix(Path worldDir) throws IOException {
        Path generated = worldDir.resolve("generated");
        if (!Files.isDirectory(generated)) {
            return;
        }
        try (Stream<Path> namespaces = Files.list(generated)) {
            for (Path ns : namespaces.sorted().toList()) {
                if (Files.isDirectory(ns)) {
                    moveIfExists(ns, "structures", "structure");
                }
            }
        }
    }

    private static void applyReenableSpectatorsInHardcoreFix(
            Path worldDir,
            CompoundTag levelData,
            int fixVersion,
            int deflateLevel) throws IOException {
        if (!levelData.contains("singleplayer_uuid")) {
            return;
        }
        boolean hardcore = levelData.getCompoundOrEmpty("difficulty_settings").getBooleanOr("hardcore", false);
        if (!hardcore) {
            return;
        }
        Path gameRulesPath = worldDir.resolve("data/minecraft/game_rules.dat");
        if (!Files.isRegularFile(gameRulesPath)) {
            return;
        }
        CompoundTag grRoot = readCompressedTag(gameRulesPath, Long.MAX_VALUE);
        int grVer = getDataVersion(grRoot, -1);
        // SAVED_DATA_GAME_RULES is DSL.remainder() in V1460 with 0 fixers across all versions <= 5141.
        CompoundTag grUpgraded = isZeroFixSavedDataGameRulesTransition(fixVersion)
                ? grRoot
                : StandaloneDfu.upgrade(
                        DataFixTypes.SAVED_DATA_GAME_RULES,
                        grRoot,
                        grVer,
                        fixVersion);
        CompoundTag grData = grUpgraded.getCompoundOrEmpty("data");
        if (grData.contains("minecraft:spectators_generate_chunks")) {
            grData.putBoolean("minecraft:spectators_generate_chunks", true);
        }
        CompoundTag wrapper = new CompoundTag();
        wrapper.put("data", grData);
        wrapper.putInt("DataVersion", fixVersion);
        writeCompressedTagAtomic(gameRulesPath, wrapper, deflateLevel);
    }

    private static void writeUpdatedLevelDat(
            Path levelDatPath,
            int targetVersion,
            int deflateLevel,
            long epochMillis) throws IOException {
        CompoundTag root = readCompressedTag(levelDatPath, LEVEL_READ_MAX_BYTES);
        CompoundTag rawData = root.getCompoundOrEmpty("Data");
        int sourceVersion = getDataVersion(rawData, -1);
        writeUpdatedLevelDatFromData(levelDatPath, rawData, sourceVersion, targetVersion, deflateLevel, epochMillis);
    }

    private static void writeUpdatedLevelDatFromData(
            Path levelDatPath,
            CompoundTag data,
            int sourceVersion,
            int targetVersion,
            int deflateLevel,
            long epochMillis) throws IOException {
        // V4771 redefines LEVEL as LIGHTWEIGHT_LEVEL (DSL.remainder()), with 0 fixers in (4771, 5141].
        CompoundTag updated = isZeroFixLevelTransition(sourceVersion, targetVersion)
                ? data
                : StandaloneDfu.upgrade(
                        DataFixTypes.LEVEL,
                        data,
                        sourceVersion,
                        targetVersion);
        updated.putInt("DataVersion", targetVersion);
        updated.putLong("LastPlayed", epochMillis);
        CompoundTag versionTag = new CompoundTag();
        versionTag.putString("Name", StandaloneDfu.TARGET_VERSION_NAME);
        versionTag.putInt("Id", targetVersion);
        versionTag.putBoolean("Snapshot", !StandaloneDfu.TARGET_STABLE);
        versionTag.putString("Series", StandaloneDfu.TARGET_SERIES);
        updated.put("Version", versionTag);

        CompoundTag outRoot = new CompoundTag();
        outRoot.put("Data", updated);
        writeCompressedTagAtomic(levelDatPath, outRoot, deflateLevel);
    }

    private static void extractDimensionGenerators(
            Path worldDir,
            int targetVersion,
            Map<String, String> outGenerators) throws IOException {
        Path wgsPath = worldDir.resolve("data/minecraft/world_gen_settings.dat");
        if (!Files.isRegularFile(wgsPath)) {
            return;
        }
        CompoundTag raw = readCompressedTag(wgsPath, Long.MAX_VALUE);
        int docVer = getDataVersion(raw, -1);
        extractDimensionGeneratorsFromData(raw, docVer, targetVersion, outGenerators);
    }

    private static void extractDimensionGeneratorsFromData(
            CompoundTag raw,
            int docVer,
            int targetVersion,
            Map<String, String> outGenerators) {
        // V2832 WORLD_GEN_SETTINGS references only BIOME, BLOCK_NAME, and MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST;
        // 0 fixers touch any of those or SAVED_DATA_WORLD_GEN_SETTINGS in (4771, 5141].
        CompoundTag upgraded = isZeroFixWorldGenSettingsTransition(docVer, targetVersion)
                ? raw
                : StandaloneDfu.upgrade(
                        DataFixTypes.SAVED_DATA_WORLD_GEN_SETTINGS,
                        raw,
                        docVer,
                        targetVersion);
        CompoundTag dims = upgraded.getCompoundOrEmpty("data").getCompoundOrEmpty("dimensions");
        for (String dimId : dims.keySet()) {
            String genType = dims.getCompoundOrEmpty(dimId)
                    .getCompoundOrEmpty("generator")
                    .getStringOr("type", "");
            if (!genType.isEmpty()) {
                outGenerators.put(dimId, genType);
            }
        }
    }

    private static void moveIfExists(Path baseDir, String fromRel, String toRel) throws IOException {
        moveFileBetweenDirs(baseDir, baseDir, fromRel, toRel);
    }

    private static void moveFileBetweenDirs(Path srcBase, Path dstBase, String srcRel, String dstRel)
            throws IOException {
        Path src = srcBase.resolve(srcRel);
        if (!Files.exists(src, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path dst = dstBase.resolve(dstRel);
        if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(src + " -> " + dst);
        }
        Path parent = dst.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        moveAtomic(src, dst);
    }

    private static void regexMove(Path dir, Pattern pattern, String replacement) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        List<Path> entries;
        try (Stream<Path> s = Files.list(dir)) {
            entries = s.sorted(Comparator.comparing(Path::toString)).toList();
        }
        Set<Path> createdDirs = new HashSet<>();
        for (Path entry : entries) {
            String fileName = entry.getFileName().toString();
            Matcher m = pattern.matcher(fileName);
            if (!m.matches()) {
                continue;
            }
            String replaced = m.replaceAll(replacement);
            Path dst = dir.resolve(replaced);
            if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(entry + " -> " + dst);
            }
            ensureDirectory(dst.getParent(), createdDirs);
            moveAtomic(entry, dst);
        }
    }

    /**
     * Matches {@code FileFixUtil.deleteFileOrEmptyDirectory}: deletes a regular file, or deletes
     * a directory if it is empty or contains only {@code .DS_Store}.
     */
    private static void deleteFileOrEmptyDirectory(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path);
            return;
        }
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            List<Path> entries;
            try (Stream<Path> s = Files.list(path)) {
                entries = s.toList();
            }
            boolean onlyIgnorable = true;
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!name.equals(".DS_Store") || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    onlyIgnorable = false;
                    break;
                }
            }
            if (onlyIgnorable) {
                for (Path entry : entries) {
                    Files.deleteIfExists(entry);
                }
                Files.deleteIfExists(path);
            }
        }
    }

    static CompoundTag readCompressedTag(Path path, long maxBytes) throws IOException {
        byte[] gz = Files.readAllBytes(path);
        byte[] raw = RegionCodec.decompressGzip(gz);
        if (raw.length > maxBytes) {
            throw new IOException("Uncompressed NBT exceeds quota (" + raw.length + " > " + maxBytes + "): " + path);
        }
        FastCompoundTag fast = FastNbtIo.read(raw, 0, raw.length, maxBytes, MAX_NBT_DEPTH);
        return FastNbtBridge.toVanilla(fast);
    }

    static void writeCompressedTagAtomic(Path path, CompoundTag tag, int deflateLevel) throws IOException {
        FastCompoundTag fast = FastNbtBridge.fromVanilla(tag);
        byte[] raw = FastNbtIo.write(fast);
        byte[] gz = RegionCodec.compressGzip(raw, deflateLevel);
        AtomicFiles.writeAtomic(path, gz);
    }

    private static void moveAtomic(Path src, Path dst) throws IOException {
        AtomicFiles.move(src, dst, false);
    }

    private static int getDataVersion(CompoundTag tag, int fallback) {
        return tag.getIntOr("DataVersion", fallback);
    }

    private static int[] uuidToIntArray(UUID uuid) {
        long most = uuid.getMostSignificantBits();
        long least = uuid.getLeastSignificantBits();
        return new int[] {
                (int) (most >>> 32),
                (int) most,
                (int) (least >>> 32),
                (int) least
        };
    }
}
