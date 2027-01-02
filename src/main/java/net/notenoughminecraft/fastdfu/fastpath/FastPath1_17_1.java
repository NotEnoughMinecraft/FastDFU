package net.notenoughminecraft.fastdfu.fastpath;

import static net.notenoughminecraft.fastdfu.fastpath.FastPathCommon.ensureNamespaced;
import static net.notenoughminecraft.fastdfu.fastpath.FastPathCommon.renameField;
import static net.notenoughminecraft.fastdfu.fastpath.FastPathCommon.setEmptyEndIfEmpty;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.notenoughminecraft.fastdfu.nbt.FastByteArrayTag;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntArrayTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastLongArrayTag;
import net.notenoughminecraft.fastdfu.nbt.FastNumericTag;
import net.notenoughminecraft.fastdfu.nbt.FastStringTag;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Direct upgrader for Minecraft Java Edition {@code 1.17.1 (2730) -> 1.18.2 (2975)},
 * chaining directly into {@link FastPath1_18_2} to reach {@code 26.4.1 (5141)}.
 *
 * <p>Implements all 8 chunk-affecting fixers in {@code (2730, 2975]}:
 * <ol>
 *   <li>{@code 2831.0 SpawnerDataFix} ({@code mob_spawner}, {@code spawner_minecart},
 *       {@code falling_block.TileEntityData})</li>
 *   <li>{@code 2832.0 ChunkHeightAndBiomeFix} ({@code Biomes}, {@code Sections}, {@code Heightmaps},
 *       {@code PostProcessing}, {@code ToBeTicked}/{@code LiquidsToBeTicked} padding,
 *       {@code CarvingMasks}, {@code UpgradeData.Indices}, {@code blending_data},
 *       {@code below_zero_retrogen}, {@code predictChunkStatusBeforeSurface})</li>
 *   <li>{@code 2838.0 NamespacedTypeRenameFix} ({@code BIOME}, {@code CavesAndCliffsRenames.RENAMES})</li>
 *   <li>{@code 2841.0 ChunkProtoTickListFix} ({@code yPos} update if present,
 *       {@code LiquidTicks -> fluid_ticks}, empty proto tick deletion &amp; empty tick lists)</li>
 *   <li>{@code 2842.0 ChunkRenamesFix} (flatten {@code Level.*}, purge {@code Level}, rename
 *       {@code TileEntities}/{@code TileTicks}/{@code Entities}/{@code Sections}/{@code Structures}/
 *       {@code structures.Starts}; preserve uppercase {@code structures.References})</li>
 *   <li>{@code 2843.0 OverreachingTickFix} (copy neighbor ticks to {@code UpgradeData})</li>
 *   <li>{@code 2843.0 NamespacedTypeRenameFix} ({@code BIOME}, {@code deep_warm_ocean -> warm_ocean},
 *       fused into {@link #BIOME_TAGS_BY_ID})</li>
 *   <li>{@code 2970.0 StructuresBecomeConfiguredFix} (exact 18-entry {@link #CONVERSION_MAP}
 *       with biome-palette voting on {@code structures.starts} and {@code structures.References})</li>
 * </ol>
 *
 * <p>Performs a zero-copy, zero-mutation pre-scan before touching any data, then writes solely
 * into isolated copies so that any bailout (here or downstream in {@link FastPath1_18_2} /
 * {@link FastPath1_20_4} / {@link FastPath1_20_6}) leaves {@code root} completely unmutated.
 *
 * <p>Contains zero {@code net.minecraft.*}, {@code com.mojang.*}, or Log4j2 references.
 */
public final class FastPath1_17_1 {
    public static final int SOURCE_VERSION = 2730;
    public static final int BRIDGE_VERSION = 2975;
    public static final int TARGET_VERSION = 5141;

    private static final int OLD_SECTION_COUNT = 16;
    private static final int NEW_SECTION_COUNT = 24;
    private static final int OVERWORLD_MIN_SECTION_Y = -4;
    private static final int BLOCKS_PER_SECTION = 4096;
    private static final int BIOME_CONTAINER_SIZE = 64;
    private static final int BIOME_CONTAINER_TOP_LAYER_OFFSET = 1008;
    private static final int MAX_PALETTE_BITS = 16;

    private static final FastStringTag TAG_AIR = FastStringTag.valueOf("minecraft:air");
    private static final FastStringTag TAG_PLAINS = FastStringTag.valueOf("minecraft:plains");
    private static final FastStringTag TAG_EMPTY = FastStringTag.valueOf("empty");
    private static final FastStringTag TAG_HEIGHTMAPS = FastStringTag.valueOf("heightmaps");
    private static final FastStringTag TAG_NOISE = FastStringTag.valueOf("noise");
    private static final FastStringTag TAG_LIQUID_CARVERS = FastStringTag.valueOf("liquid_carvers");
    private static final FastStringTag TAG_STRUCTURE_REFERENCES =
            FastStringTag.valueOf("structure_references");

    private static final String[] HEIGHTMAP_TYPES = {
            "WORLD_SURFACE_WG",
            "WORLD_SURFACE",
            "WORLD_SURFACE_IGNORE_SNOW",
            "OCEAN_FLOOR_WG",
            "OCEAN_FLOOR",
            "MOTION_BLOCKING",
            "MOTION_BLOCKING_NO_LEAVES"
    };

    private static final Set<String> STATUS_IS_OR_AFTER_SURFACE = Set.of(
            "surface",
            "carvers",
            "liquid_carvers",
            "features",
            "light",
            "spawn",
            "heightmaps",
            "full");

    private static final Set<String> STATUS_IS_OR_AFTER_NOISE = Set.of(
            "noise",
            "surface",
            "carvers",
            "liquid_carvers",
            "features",
            "light",
            "spawn",
            "heightmaps",
            "full");

    private static final Set<String> BLOCKS_BEFORE_FEATURE_STATUS = Set.of(
            "minecraft:air",
            "minecraft:basalt",
            "minecraft:bedrock",
            "minecraft:blackstone",
            "minecraft:calcite",
            "minecraft:cave_air",
            "minecraft:coarse_dirt",
            "minecraft:crimson_nylium",
            "minecraft:dirt",
            "minecraft:end_stone",
            "minecraft:grass_block",
            "minecraft:gravel",
            "minecraft:ice",
            "minecraft:lava",
            "minecraft:mycelium",
            "minecraft:nether_wart_block",
            "minecraft:netherrack",
            "minecraft:orange_terracotta",
            "minecraft:packed_ice",
            "minecraft:podzol",
            "minecraft:powder_snow",
            "minecraft:red_sand",
            "minecraft:red_sandstone",
            "minecraft:sand",
            "minecraft:sandstone",
            "minecraft:snow_block",
            "minecraft:soul_sand",
            "minecraft:soul_soil",
            "minecraft:stone",
            "minecraft:terracotta",
            "minecraft:warped_nylium",
            "minecraft:warped_wart_block",
            "minecraft:water",
            "minecraft:white_terracotta");

    // Pre-fused 2832 BIOMES_BY_ID -> 2838 CavesAndCliffsRenames.RENAMES -> 2843 deep_warm_ocean.
    // Note: palette deduplication in makeBiomeContainer MUST still key on raw oldId (0..255)
    // because 2838/2843 rename strings in-place without merging duplicate palette entries.
    private static final FastStringTag[] BIOME_TAGS_BY_ID = buildBiomeTagsById();

    private static final Map<String, StructureConversion> CONVERSION_MAP = buildConversionMap();

    private FastPath1_17_1() {
    }

    /**
     * Attempts to upgrade a {@code 1.17.1 (2730)} {@code CHUNK} directly to {@code 26.4.1 (5141)}
     * by applying all 8 chunk fixers in {@code (2730, 2975]} and chaining into
     * {@link FastPath1_18_2#tryUpgradeChunkTo5141(FastCompoundTag, String, boolean)}.
     *
     * @param generator world generator type ID (e.g. {@code "minecraft:noise"}, {@code "minecraft:flat"},
     *                  or {@code ""}); {@code null} bails out conservatively.
     * @return upgraded tag at {@code DataVersion = 5141}, or {@code null} leaving {@code root}
     *         completely unmutated if any bailout condition triggers.
     */
    public static FastCompoundTag tryUpgradeChunkTo5141(
            FastCompoundTag root, String dimension, String generator, boolean eraseCache) {
        if (root == null || dimension == null || generator == null) {
            return null;
        }
        if (root.containsKey("DataVersion") && root.getInt("DataVersion", -1) != SOURCE_VERSION) {
            return null;
        }

        ScanResult scan = scanChunk(root);
        if (!scan.ok) {
            return null;
        }

        FastCompoundTag rawLevel = root.getCompound("Level");
        boolean isOverworld = "minecraft:overworld".equals(dimension);
        boolean isNoise = "minecraft:noise".equals(generator);
        int minSectionY = isOverworld ? OVERWORLD_MIN_SECTION_Y : 0;

        FastIntArrayTag rawBiomes = rawLevel.getIntArray("Biomes");
        if (rawBiomes != null && !isOverworld && rawBiomes.length() == 1536) {
            // Vanilla ChunkHeightAndBiomeFix indexes into a 16-slot array with 0..23 here.
            return null;
        }

        // Work purely on isolated copies so root stays 100% untouched on any downstream bailout.
        FastCompoundTag work = rawLevel.shallowCopy();

        // 2832.0 ChunkHeightAndBiomeFix (with 2838.0 + 2843.0 biome renames fused into BIOME_TAGS_BY_ID).
        boolean hasExtendedBiomes = rawBiomes != null && rawBiomes.length() == 1536;
        FastCompoundTag[] biomeContainers = buildBiomeContainers(rawBiomes, isOverworld, minSectionY);
        String rawStatus = work.getString("Status");
        boolean needStatusPredict = isOverworld
                && rawStatus != null
                && !STATUS_IS_OR_AFTER_SURFACE.contains(rawStatus);
        boolean needBedrockCheck = isOverworld
                && !hasExtendedBiomes
                && isNoise
                && rawStatus != null
                && !"empty".equals(rawStatus);

        FastListTag rawSections = work.getList("Sections");
        int[] statusFlags = {0, 0}; // [0]=hasNonAir, [1]=hasAfterSurface
        FastCompoundTag section0BlockStates = null;
        int section0Holder = 0; // 1 if section Y=0 existed
        FastListTag outSections = null;

        int minBiomeSectionY = 0;
        if (rawSections != null) {
            int origCount = rawSections.size();
            outSections = new FastListTag(
                    Math.max(origCount, biomeContainers.length), FastTag.TAG_COMPOUND);
            int seenMask = 0;
            for (int i = 0; i < origCount; i++) {
                FastCompoundTag sec = (FastCompoundTag) rawSections.get(i);
                boolean hasY = sec.containsKey("Y");
                int y = sec.getInt("Y", 0);
                FastCompoundTag secCopy = sec.shallowCopy();

                FastListTag pal = sec.getList("Palette");
                FastLongArrayTag blockStatesData = sec.getLongArray("BlockStates");
                FastCompoundTag bsContainer;
                if (pal != null) {
                    if (needStatusPredict) {
                        recordStatusBlockNames(pal, statusFlags);
                    }
                    if (blockStatesData != null) {
                        bsContainer = makeOptimizedPalettedContainer(pal, blockStatesData);
                    } else {
                        bsContainer = makeAirBlockStates();
                    }
                } else {
                    bsContainer = makeAirBlockStates();
                }

                int biomeIdx = y - minSectionY;
                boolean hasBiomes = biomeIdx >= 0 && biomeIdx < biomeContainers.length;
                if (hasBiomes) {
                    secCopy.put("biomes", copyBiomeContainer(biomeContainers, biomeIdx));
                    seenMask |= 1 << biomeIdx;
                    if (hasY && y < minBiomeSectionY) {
                        minBiomeSectionY = y;
                    }
                }

                if (needBedrockCheck && hasY && y == 0) {
                    section0BlockStates = bsContainer;
                    section0Holder = 1;
                }

                secCopy.put("block_states", bsContainer);
                secCopy.remove("Palette");
                secCopy.remove("BlockStates");
                outSections.add(secCopy);
            }

            for (int i = 0; i < biomeContainers.length; i++) {
                if ((seenMask & (1 << i)) == 0) {
                    int sectionY = i + minSectionY;
                    FastCompoundTag emptySec = new FastCompoundTag(3);
                    emptySec.putInt("Y", sectionY);
                    emptySec.put("block_states", makeAirBlockStates());
                    emptySec.put("biomes", copyBiomeContainer(biomeContainers, i));
                    outSections.add(emptySec);
                    if (sectionY < minBiomeSectionY) {
                        minBiomeSectionY = sectionY;
                    }
                }
            }
            work.put("Sections", outSections);
        }

        // Predict chunk status before surface (overworld only, matches lambda$makeRule$10).
        if (needStatusPredict) {
            String predicted = predictChunkStatusBeforeSurface(
                    rawStatus, statusFlags[0] != 0, statusFlags[1] != 0);
            if (!predicted.equals(rawStatus)) {
                work.put("Status", statusTagFor(predicted));
                rawStatus = predicted;
            }
        }

        // updateChunkTag (2832.0): remove Biomes, update CarvingMasks, Heightmaps, padding, UpgradeData, retrogen.
        work.remove("Biomes");
        if (!isOverworld) {
            work.put("CarvingMasks", updateCarvingMasks(work.getCompound("CarvingMasks"), OLD_SECTION_COUNT, 0));
        } else if (hasExtendedBiomes) {
            work.put("CarvingMasks", updateCarvingMasks(work.getCompound("CarvingMasks"), NEW_SECTION_COUNT, 0));
        } else {
            FastCompoundTag hm = work.getCompound("Heightmaps");
            if (hm != null) {
                work.put("Heightmaps", updateHeightmaps(hm));
            }
            work.put("LiquidsToBeTicked", padSectionList(work.getList("LiquidsToBeTicked")));
            work.put("PostProcessing", padSectionList(work.getList("PostProcessing")));
            work.put("ToBeTicked", padSectionList(work.getList("ToBeTicked")));
            work.put("CarvingMasks", updateCarvingMasks(work.getCompound("CarvingMasks"), NEW_SECTION_COUNT, 4));
            FastCompoundTag ud = work.getCompound("UpgradeData");
            if (ud != null) {
                FastCompoundTag indices = ud.getCompound("Indices");
                if (indices != null) {
                    FastCompoundTag udCopy = ud.shallowCopy();
                    udCopy.put("Indices", shiftUpgradeIndices(indices));
                    work.put("UpgradeData", udCopy);
                }
            }

            if (isNoise && rawStatus != null && !"empty".equals(rawStatus)) {
                FastCompoundTag blending = new FastCompoundTag(1);
                blending.putBoolean("old_noise", STATUS_IS_OR_AFTER_NOISE.contains(rawStatus));
                work.put("blending_data", blending);

                if (section0Holder != 0) {
                    applyBelowZeroRetrogen(work, rawStatus, section0BlockStates);
                    // Vanilla sets isLightOn=false here, which FastPath1_18_2 (3077/3451) unconditionally removes.
                }
            }
        }

        // 2841.0 ChunkProtoTickListFix.
        // Rename LiquidTicks -> fluid_ticks first, then update yPos only if already present.
        renameField(work, "LiquidTicks", "fluid_ticks");
        if (work.containsKey("yPos")) {
            work.putByte("yPos", (byte) minBiomeSectionY);
        }
        // Matches proto.javap lines 378-390: returns early leaving padded empty ToBeTicked/LiquidsToBeTicked
        // whenever TileTicks or fluid_ticks is already present.
        if (!work.containsKey("TileTicks") && !work.containsKey("fluid_ticks")) {
            work.remove("ToBeTicked");
            work.remove("LiquidsToBeTicked");
            work.put("TileTicks", new FastListTag(FastTag.TAG_END));
            work.put("fluid_ticks", new FastListTag(FastTag.TAG_END));
        }

        // 2842.0 ChunkRenamesFix: merge outer root fields (except Level) on top of flattened Level.
        mergeOuterRootInto(root, work);
        renameField(work, "TileEntities", "block_entities");
        renameField(work, "TileTicks", "block_ticks");
        renameField(work, "Entities", "entities");
        renameField(work, "Sections", "sections");
        FastCompoundTag structures = work.getCompound("Structures");
        if (structures != null) {
            FastCompoundTag structuresCopy = structures.shallowCopy();
            renameField(structuresCopy, "Starts", "starts");
            // Keep References uppercase!
            work.put("structures", structuresCopy);
            work.remove("Structures");
        }

        // 2831.0 SpawnerDataFix (deep-copy only when a spawner actually exists; FastPath1_18_2
        // copies entities/block_entities unconditionally otherwise).
        if (scan.hasEntitySpawner) {
            FastListTag entities = work.getList("entities");
            if (entities != null && !entities.isEmpty()) {
                FastListTag entitiesCopy = entities.copy();
                upgradeEntityTreeList2831(entitiesCopy);
                work.put("entities", entitiesCopy);
            }
        }
        if (scan.hasBlockEntitySpawner) {
            FastListTag blockEntities = work.getList("block_entities");
            if (blockEntities != null && !blockEntities.isEmpty()) {
                FastListTag beCopy = blockEntities.copy();
                int n = beCopy.size();
                for (int i = 0; i < n; i++) {
                    if (beCopy.get(i) instanceof FastCompoundTag be && isMobSpawner(be)) {
                        upgradeSpawner2831(be);
                    }
                }
                work.put("block_entities", beCopy);
            }
        }

        // 2843.0 OverreachingTickFix: copy (do NOT remove!) neighbor ticks into UpgradeData.
        int xPos = work.getInt("xPos", 0);
        int zPos = work.getInt("zPos", 0);
        applyOverreachingTicks(work, xPos, zPos, work.getList("block_ticks"), "neighbor_block_ticks");
        applyOverreachingTicks(work, xPos, zPos, work.getList("fluid_ticks"), "neighbor_fluid_ticks");

        // 2970.0 StructuresBecomeConfiguredFix (structures.starts and structures.References).
        FastCompoundTag postStructures = work.getCompound("structures");
        if (postStructures != null) {
            upgradeStructures2970(postStructures, outSections);
        }

        work.putInt("DataVersion", BRIDGE_VERSION);
        return FastPath1_18_2.tryUpgradeChunkTo5141(work, dimension, eraseCache);
    }

    /**
     * Attempts to upgrade a {@code 1.17.1 (2730)} {@code ENTITY_CHUNK} directly to
     * {@code 26.4.1 (5141)} by applying {@code 2831.0 SpawnerDataFix} and chaining into
     * {@link FastPath1_18_2#tryUpgradeEntityChunkTo5141(FastCompoundTag, String)}.
     *
     * @return upgraded tag at {@code DataVersion = 5141}, or {@code null} leaving {@code root}
     *         completely unmutated if any bailout condition triggers.
     */
    public static FastCompoundTag tryUpgradeEntityChunkTo5141(FastCompoundTag root, String dimension) {
        if (root == null) {
            return null;
        }
        if (root.containsKey("DataVersion") && root.getInt("DataVersion", -1) != SOURCE_VERSION) {
            return null;
        }

        FastTag rawEntities = root.get("Entities");
        boolean hasSpawner = false;
        if (rawEntities != null) {
            if (!(rawEntities instanceof FastListTag entities)) {
                return null;
            }
            if (!entities.isEmpty()) {
                int res = scanEntityTreeList(entities);
                if (res < 0) {
                    return null;
                }
                hasSpawner = res > 0;
            }
        }

        FastCompoundTag work = root.shallowCopy();
        if (hasSpawner && rawEntities instanceof FastListTag entities) {
            FastListTag entitiesCopy = entities.copy();
            upgradeEntityTreeList2831(entitiesCopy);
            work.put("Entities", entitiesCopy);
        }
        work.putInt("DataVersion", BRIDGE_VERSION);
        return FastPath1_18_2.tryUpgradeEntityChunkTo5141(work, dimension);
    }

    // -------------------------------------------------------------------------
    // Zero-copy, zero-mutation pre-scan
    // -------------------------------------------------------------------------

    private record ScanResult(boolean ok, boolean hasEntitySpawner, boolean hasBlockEntitySpawner) {
        static final ScanResult FAIL = new ScanResult(false, false, false);
    }

    private static ScanResult scanChunk(FastCompoundTag root) {
        FastTag rawLevelTag = root.get("Level");
        if (!(rawLevelTag instanceof FastCompoundTag level)) {
            return ScanResult.FAIL;
        }
        // Guard against post-2842 keys already present alongside Level.
        if (root.containsKey("block_entities") || root.containsKey("block_ticks")
                || root.containsKey("entities") || root.containsKey("sections")
                || root.containsKey("structures")
                || level.containsKey("block_entities") || level.containsKey("block_ticks")
                || level.containsKey("entities") || level.containsKey("sections")
                || level.containsKey("structures") || level.containsKey("fluid_ticks")) {
            return ScanResult.FAIL;
        }

        FastTag rawBiomes = level.get("Biomes");
        if (rawBiomes != null && !(rawBiomes instanceof FastIntArrayTag)) {
            return ScanResult.FAIL;
        }

        FastTag rawStatus = level.get("Status");
        if (rawStatus != null && !(rawStatus instanceof FastStringTag)) {
            return ScanResult.FAIL;
        }

        FastTag rawSections = level.get("Sections");
        if (rawSections != null && !scanSections(rawSections)) {
            return ScanResult.FAIL;
        }

        FastTag rawHm = level.get("Heightmaps");
        if (rawHm != null) {
            if (!(rawHm instanceof FastCompoundTag hm)) {
                return ScanResult.FAIL;
            }
            for (String key : HEIGHTMAP_TYPES) {
                FastTag val = hm.get(key);
                if (val != null && !(val instanceof FastLongArrayTag)) {
                    return ScanResult.FAIL;
                }
            }
        }

        if (!scanEmptyProtoTickList(level.get("ToBeTicked"))
                || !scanEmptyProtoTickList(level.get("LiquidsToBeTicked"))) {
            return ScanResult.FAIL;
        }

        FastTag rawPp = level.get("PostProcessing");
        if (rawPp != null && !(rawPp instanceof FastListTag)) {
            return ScanResult.FAIL;
        }

        if (!scanCarvingMasks(level.get("CarvingMasks"))) {
            return ScanResult.FAIL;
        }

        FastTag rawUd = level.get("UpgradeData");
        if (rawUd != null) {
            if (!(rawUd instanceof FastCompoundTag ud)) {
                return ScanResult.FAIL;
            }
            FastTag rawIdx = ud.get("Indices");
            if (rawIdx != null && !(rawIdx instanceof FastCompoundTag)) {
                return ScanResult.FAIL;
            }
        }

        if (!scanTickList(level.get("TileTicks")) || !scanTickList(level.get("LiquidTicks"))) {
            return ScanResult.FAIL;
        }

        FastTag rawStructures = level.get("Structures");
        if (rawStructures != null && !scanStructures(rawStructures)) {
            return ScanResult.FAIL;
        }

        boolean hasEntitySpawner = false;
        FastTag rawEntities = level.get("Entities");
        if (rawEntities != null) {
            if (!(rawEntities instanceof FastListTag entities)) {
                return ScanResult.FAIL;
            }
            if (!entities.isEmpty()) {
                int res = scanEntityTreeList(entities);
                if (res < 0) {
                    return ScanResult.FAIL;
                }
                hasEntitySpawner = res > 0;
            }
        }

        boolean hasBlockEntitySpawner = false;
        FastTag rawBlockEntities = level.get("TileEntities");
        if (rawBlockEntities != null) {
            if (!(rawBlockEntities instanceof FastListTag blockEntities)) {
                return ScanResult.FAIL;
            }
            int n = blockEntities.size();
            for (int i = 0; i < n; i++) {
                if (blockEntities.get(i) instanceof FastCompoundTag be) {
                    if (isMobSpawner(be)) {
                        if (!scanSpawner2831(be)) {
                            return ScanResult.FAIL;
                        }
                        hasBlockEntitySpawner = true;
                    } else if (isBeehiveWithSpawner(be)) {
                        return ScanResult.FAIL;
                    }
                }
            }
        }

        return new ScanResult(true, hasEntitySpawner, hasBlockEntitySpawner);
    }

    private static boolean scanSections(FastTag rawSections) {
        if (!(rawSections instanceof FastListTag sections)) {
            return false;
        }
        int n = sections.size();
        for (int i = 0; i < n; i++) {
            if (!(sections.get(i) instanceof FastCompoundTag sec)) {
                return false;
            }
            if (sec.containsKey("biomes") || sec.containsKey("block_states")) {
                return false;
            }
            FastTag yTag = sec.get("Y");
            if (yTag != null && !(yTag instanceof FastNumericTag)) {
                return false;
            }
            FastTag rawPal = sec.get("Palette");
            FastTag rawBs = sec.get("BlockStates");
            if (rawBs != null && !(rawBs instanceof FastLongArrayTag)) {
                return false;
            }
            if (rawPal != null) {
                if (!(rawPal instanceof FastListTag pal)) {
                    return false;
                }
                int m = pal.size();
                for (int j = 0; j < m; j++) {
                    if (!(pal.get(j) instanceof FastCompoundTag entry)) {
                        return false;
                    }
                    FastTag name = entry.get("Name");
                    if (name != null && !(name instanceof FastStringTag)) {
                        return false;
                    }
                }
                if (rawBs instanceof FastLongArrayTag bs && m != 1) {
                    long bits = ((long) bs.length() * 64L) / BLOCKS_PER_SECTION;
                    if (bits > MAX_PALETTE_BITS) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean scanEmptyProtoTickList(FastTag raw) {
        if (raw == null) {
            return true;
        }
        if (!(raw instanceof FastListTag outer)) {
            return false;
        }
        int n = outer.size();
        for (int i = 0; i < n; i++) {
            if (!(outer.get(i) instanceof FastListTag inner) || !inner.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanCarvingMasks(FastTag raw) {
        if (raw == null) {
            return true;
        }
        if (!(raw instanceof FastCompoundTag masks)) {
            return false;
        }
        for (String key : masks.keySet()) {
            FastTag val = masks.get(key);
            if (!(val instanceof FastByteArrayTag ba)) {
                return false;
            }
            // BitSet.valueOf().toLongArray().length <= (byteLen + 7) / 8 <= 1024 for valid 1.17.1 masks.
            int longs = (ba.length() + 7) >>> 3;
            if (longs > OLD_SECTION_COUNT * 64) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanTickList(FastTag raw) {
        if (raw == null) {
            return true;
        }
        if (!(raw instanceof FastListTag list)) {
            return false;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (!(list.get(i) instanceof FastCompoundTag)) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanStructures(FastTag raw) {
        if (!(raw instanceof FastCompoundTag structures)) {
            return false;
        }
        if (structures.containsKey("starts")) {
            return false;
        }
        FastTag rawStarts = structures.get("Starts");
        if (rawStarts != null) {
            if (!(rawStarts instanceof FastCompoundTag starts)) {
                return false;
            }
            for (String key : starts.keySet()) {
                FastTag val = starts.get(key);
                if (!(val instanceof FastCompoundTag start)) {
                    return false;
                }
                String id = start.getString("id");
                if (id == null || "INVALID".equals(id)) {
                    continue;
                }
                if (!CONVERSION_MAP.containsKey(key.toLowerCase(Locale.ROOT))) {
                    return false;
                }
            }
        }
        FastTag rawRefs = structures.get("References");
        if (rawRefs != null) {
            if (!(rawRefs instanceof FastCompoundTag refs)) {
                return false;
            }
            for (String key : refs.keySet()) {
                FastTag val = refs.get(key);
                if (!(val instanceof FastLongArrayTag arr)) {
                    return false;
                }
                if (arr.length() == 0) {
                    continue;
                }
                if (!CONVERSION_MAP.containsKey(key.toLowerCase(Locale.ROOT))) {
                    return false;
                }
            }
        }
        return true;
    }

    // Returns -1 to bail out, 0 if valid with no 2831 spawners, 1 if valid with >=1 2831 spawner.
    private static int scanEntityTreeList(FastListTag list) {
        boolean found = false;
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastCompoundTag entity) {
                int res = scanEntityTree(entity);
                if (res < 0) {
                    return -1;
                }
                found |= res > 0;
            }
        }
        return found ? 1 : 0;
    }

    private static int scanEntityTree(FastCompoundTag entity) {
        boolean found = false;
        FastTag rawPassengers = entity.get("Passengers");
        if (rawPassengers != null) {
            if (!(rawPassengers instanceof FastListTag passengers)) {
                return -1;
            }
            int res = scanEntityTreeList(passengers);
            if (res < 0) {
                return -1;
            }
            found |= res > 0;
        }
        String rawId = entity.getString("id");
        if (rawId != null) {
            String id = ensureNamespaced(rawId);
            if ("minecraft:spawner_minecart".equals(id)) {
                if (!scanSpawner2831(entity)) {
                    return -1;
                }
                found = true;
            } else if ("minecraft:falling_block".equals(id)) {
                FastTag te = entity.get("TileEntityData");
                if (te instanceof FastCompoundTag tec) {
                    if (isMobSpawner(tec)) {
                        if (!scanSpawner2831(tec)) {
                            return -1;
                        }
                        found = true;
                    } else if (isBeehiveWithSpawner(tec)) {
                        return -1;
                    }
                }
            }
        }
        return found ? 1 : 0;
    }

    private static boolean scanSpawner2831(FastCompoundTag owner) {
        FastTag rawSd = owner.get("SpawnData");
        if (rawSd != null) {
            if (!(rawSd instanceof FastCompoundTag sd) || sd.containsKey("entity")) {
                return false;
            }
            if (scanEntityTree(sd) < 0) {
                return false;
            }
        }
        FastTag rawSp = owner.get("SpawnPotentials");
        if (rawSp != null) {
            if (!(rawSp instanceof FastListTag sp)) {
                return false;
            }
            int n = sp.size();
            for (int i = 0; i < n; i++) {
                if (!(sp.get(i) instanceof FastCompoundTag p)) {
                    return false;
                }
                if (p.containsKey("entity") || p.containsKey("data")) {
                    return false;
                }
                FastTag weight = p.get("Weight");
                if (weight != null && !(weight instanceof FastNumericTag)) {
                    return false;
                }
                FastTag ent = p.get("Entity");
                if (!(ent instanceof FastCompoundTag entTag) || scanEntityTree(entTag) < 0) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isMobSpawner(FastCompoundTag be) {
        String rawId = be.getString("id");
        return rawId != null && "minecraft:mob_spawner".equals(ensureNamespaced(rawId));
    }

    private static boolean isBeehiveWithSpawner(FastCompoundTag be) {
        String rawId = be.getString("id");
        if (rawId == null || !"minecraft:beehive".equals(ensureNamespaced(rawId))) {
            return false;
        }
        FastTag rawBees = be.get("Bees");
        if (!(rawBees instanceof FastListTag bees)) {
            return false;
        }
        int n = bees.size();
        for (int i = 0; i < n; i++) {
            if (bees.get(i) instanceof FastCompoundTag bee
                    && bee.get("EntityData") instanceof FastCompoundTag ed
                    && scanEntityTree(ed) != 0) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // 2831.0 SpawnerDataFix
    // -------------------------------------------------------------------------

    private static void upgradeEntityTreeList2831(FastListTag list) {
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastCompoundTag entity) {
                upgradeEntityTree2831(entity);
            }
        }
    }

    private static void upgradeEntityTree2831(FastCompoundTag entity) {
        FastListTag passengers = entity.getList("Passengers");
        if (passengers != null && !passengers.isEmpty()) {
            upgradeEntityTreeList2831(passengers);
        }
        String rawId = entity.getString("id");
        if (rawId == null) {
            return;
        }
        String id = ensureNamespaced(rawId);
        if ("minecraft:spawner_minecart".equals(id)) {
            upgradeSpawner2831(entity);
        } else if ("minecraft:falling_block".equals(id)) {
            FastCompoundTag te = entity.getCompound("TileEntityData");
            if (te != null && isMobSpawner(te)) {
                upgradeSpawner2831(te);
            }
        }
    }

    private static void upgradeSpawner2831(FastCompoundTag owner) {
        FastCompoundTag sd = owner.getCompound("SpawnData");
        if (sd != null) {
            upgradeEntityTree2831(sd);
            FastCompoundTag wrapped = new FastCompoundTag(1);
            wrapped.put("entity", sd);
            owner.put("SpawnData", wrapped);
        }
        FastListTag sp = owner.getList("SpawnPotentials");
        if (sp != null) {
            int n = sp.size();
            if (n == 0) {
                setEmptyEndIfEmpty(sp);
            } else {
                for (int i = 0; i < n; i++) {
                    FastCompoundTag p = (FastCompoundTag) sp.get(i);
                    FastTag rawWeight = p.remove("Weight");
                    int weight = (rawWeight instanceof FastNumericTag num) ? num.intValue() : 1;
                    FastCompoundTag ent = (FastCompoundTag) p.remove("Entity");
                    upgradeEntityTree2831(ent);
                    p.put("entity", ent);
                    FastCompoundTag entry = new FastCompoundTag(2);
                    entry.putInt("weight", weight);
                    entry.put("data", p);
                    sp.set(i, entry);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2832.0 ChunkHeightAndBiomeFix (+ fused 2838.0 / 2843.0 biome renames)
    // -------------------------------------------------------------------------

    private static FastCompoundTag[] buildBiomeContainers(
            FastIntArrayTag rawBiomes, boolean isOverworld, int minSectionY) {
        int count = isOverworld ? NEW_SECTION_COUNT : OLD_SECTION_COUNT;
        FastCompoundTag[] containers = new FastCompoundTag[count];
        if (rawBiomes != null && rawBiomes.length() == 1536) {
            int[] biomes = rawBiomes.getAsIntArray();
            int[] slotById = new int[256];
            int[] stampById = new int[256];
            int[] palIds = new int[BIOME_CONTAINER_SIZE];
            int[] cellPalIdx = new int[BIOME_CONTAINER_SIZE];
            int stamp = 0;
            for (int sec = 0; sec < NEW_SECTION_COUNT; sec++) {
                containers[sec] = makeBiomeContainer(
                        biomes, sec * BIOME_CONTAINER_SIZE, false,
                        slotById, stampById, ++stamp, palIds, cellPalIdx);
            }
            return containers;
        }
        if (rawBiomes != null && rawBiomes.length() == 1024) {
            int[] biomes = rawBiomes.getAsIntArray();
            int[] slotById = new int[256];
            int[] stampById = new int[256];
            int[] palIds = new int[BIOME_CONTAINER_SIZE];
            int[] cellPalIdx = new int[BIOME_CONTAINER_SIZE];
            int stamp = 0;
            for (int sec = 0; sec < OLD_SECTION_COUNT; sec++) {
                containers[sec - minSectionY] = makeBiomeContainer(
                        biomes, sec * BIOME_CONTAINER_SIZE, false,
                        slotById, stampById, ++stamp, palIds, cellPalIdx);
            }
            if (isOverworld) {
                FastCompoundTag bottom = makeBiomeContainer(
                        biomes, 0, true, slotById, stampById, ++stamp, palIds, cellPalIdx);
                FastCompoundTag top = makeBiomeContainer(
                        biomes, BIOME_CONTAINER_TOP_LAYER_OFFSET, true,
                        slotById, stampById, ++stamp, palIds, cellPalIdx);
                for (int i = 0; i < 4; i++) {
                    containers[i] = bottom;
                }
                for (int i = 20; i < NEW_SECTION_COUNT; i++) {
                    containers[i] = top;
                }
            }
            return containers;
        }
        // Null or unexpected length: fill every slot with single-entry plains container.
        FastCompoundTag plains = makeSingleBiomeContainer(TAG_PLAINS);
        Arrays.fill(containers, plains);
        return containers;
    }

    private static FastCompoundTag makeBiomeContainer(
            int[] biomes,
            int base,
            boolean repeatLayer16,
            int[] slotById,
            int[] stampById,
            int stamp,
            int[] palIds,
            int[] cellPalIdx) {
        int palSize = 0;
        for (int i = 0; i < BIOME_CONTAINER_SIZE; i++) {
            int oldId = biomes[base + (repeatLayer16 ? (i & 15) : i)] & 255;
            int pIdx;
            if (stampById[oldId] == stamp) {
                pIdx = slotById[oldId];
            } else {
                pIdx = palSize++;
                stampById[oldId] = stamp;
                slotById[oldId] = pIdx;
                palIds[pIdx] = oldId;
            }
            cellPalIdx[i] = pIdx;
        }

        FastListTag palette = new FastListTag(palSize, FastTag.TAG_STRING);
        for (int i = 0; i < palSize; i++) {
            palette.add(BIOME_TAGS_BY_ID[palIds[i]]);
        }
        if (palSize <= 1) {
            FastCompoundTag container = new FastCompoundTag(1);
            container.put("palette", palette);
            return container;
        }

        int bits = ceilLog2(palSize);
        int valuesPerLong = 64 / bits;
        int longCount = (BIOME_CONTAINER_SIZE + valuesPerLong - 1) / valuesPerLong;
        long[] data = new long[longCount];
        int longIdx = 0;
        int bitPos = 0;
        for (int i = 0; i < BIOME_CONTAINER_SIZE; i++) {
            data[longIdx] |= ((long) cellPalIdx[i]) << bitPos;
            bitPos += bits;
            if (bitPos + bits > 64) {
                longIdx++;
                bitPos = 0;
            }
        }
        FastCompoundTag container = new FastCompoundTag(2);
        container.put("palette", palette);
        container.put("data", FastLongArrayTag.of(data));
        return container;
    }

    private static FastCompoundTag makeSingleBiomeContainer(FastStringTag biome) {
        FastListTag palette = new FastListTag(1, FastTag.TAG_STRING);
        palette.add(biome);
        FastCompoundTag container = new FastCompoundTag(1);
        container.put("palette", palette);
        return container;
    }

    // Returns a distinct compound/palette wrapper so repeated padding slots never alias mutable tags.
    private static FastCompoundTag copyBiomeContainer(FastCompoundTag[] containers, int idx) {
        FastCompoundTag src = containers[idx];
        FastListTag pal = src.getList("palette").shallowCopy();
        FastLongArrayTag data = src.getLongArray("data");
        if (data == null) {
            FastCompoundTag copy = new FastCompoundTag(1);
            copy.put("palette", pal);
            return copy;
        }
        FastCompoundTag copy = new FastCompoundTag(2);
        copy.put("palette", pal);
        copy.put("data", data);
        return copy;
    }

    private static FastCompoundTag makeOptimizedPalettedContainer(
            FastListTag palette, FastLongArrayTag data) {
        int palSize = palette.size();
        if (palSize == 1) {
            FastCompoundTag container = new FastCompoundTag(1);
            container.put("palette", palette.shallowCopy());
            return container;
        }
        long bits = ((long) data.length() * 64L) / BLOCKS_PER_SECTION;
        int palBits = ceilLog2(palSize);
        FastListTag palOut;
        if (bits > palBits) {
            int targetSize = (1 << (int) (bits - 1L)) + 1;
            int padCount = targetSize - palSize;
            palOut = new FastListTag(targetSize, FastTag.TAG_COMPOUND);
            palOut.addAll(palette);
            for (int i = 0; i < padCount; i++) {
                palOut.add(makeAirBlockState());
            }
        } else {
            palOut = palette.shallowCopy();
        }
        FastCompoundTag container = new FastCompoundTag(2);
        container.put("palette", palOut);
        container.put("data", data);
        return container;
    }

    private static FastCompoundTag makeAirBlockStates() {
        FastListTag palette = new FastListTag(1, FastTag.TAG_COMPOUND);
        palette.add(makeAirBlockState());
        FastCompoundTag container = new FastCompoundTag(1);
        container.put("palette", palette);
        return container;
    }

    private static FastCompoundTag makeAirBlockState() {
        FastCompoundTag state = new FastCompoundTag(1);
        state.put("Name", TAG_AIR);
        return state;
    }

    private static void recordStatusBlockNames(FastListTag palette, int[] flags) {
        int n = palette.size();
        for (int i = 0; i < n; i++) {
            FastCompoundTag entry = (FastCompoundTag) palette.get(i);
            String name = entry.getString("Name");
            if (name == null) {
                name = "minecraft:air";
            }
            if (!"minecraft:air".equals(name)) {
                flags[0] = 1;
                if (!BLOCKS_BEFORE_FEATURE_STATUS.contains(name)) {
                    flags[1] = 1;
                    return;
                }
            }
        }
    }

    private static String predictChunkStatusBeforeSurface(
            String status, boolean hasNonAir, boolean hasAfterSurface) {
        if (hasAfterSurface) {
            return "liquid_carvers";
        }
        if ("noise".equals(status) || hasNonAir) {
            return "noise";
        }
        if ("biomes".equals(status)) {
            return "structure_references";
        }
        return status;
    }

    private static FastStringTag statusTagFor(String status) {
        return switch (status) {
            case "liquid_carvers" -> TAG_LIQUID_CARVERS;
            case "noise" -> TAG_NOISE;
            case "structure_references" -> TAG_STRUCTURE_REFERENCES;
            default -> FastStringTag.valueOf(status);
        };
    }

    private static void applyBelowZeroRetrogen(
            FastCompoundTag work, String status, FastCompoundTag section0) {
        FastListTag pal = section0.getList("palette");
        int palSize = pal == null ? 0 : pal.size();
        if (palSize == 0) {
            if ("noise".equals(status)) {
                emitBelowZeroRetrogen(work, status, new long[0]);
            }
            return;
        }

        byte[] kindByPal = new byte[palSize]; // 0=other, 1=bedrock, 2=air
        boolean anyBedrock = false;
        boolean anyAir = false;
        for (int i = 0; i < palSize; i++) {
            if (pal.get(i) instanceof FastCompoundTag entry) {
                String name = entry.getString("Name");
                if ("minecraft:bedrock".equals(name)) {
                    kindByPal[i] = 1;
                    anyBedrock = true;
                } else if ("minecraft:air".equals(name)) {
                    kindByPal[i] = 2;
                    anyAir = true;
                }
            }
        }

        boolean hasBedrock = "noise".equals(status);
        if (!hasBedrock && !anyBedrock) {
            return;
        }

        if (palSize == 1) {
            byte k = kindByPal[0];
            if (k == 1) {
                emitBelowZeroRetrogen(work, status, new long[0]);
            }
            // If k == 2 (all air), airCount == 256 so below_zero_retrogen is NOT emitted.
            // If k == 0 (neither bedrock nor air), emit only when status was "noise".
            else if (k == 0 && hasBedrock) {
                emitBelowZeroRetrogen(work, status, new long[0]);
            }
            return;
        }

        FastLongArrayTag dataTag = section0.getLongArray("data");
        if (dataTag == null || dataTag.length() == 0) {
            if (hasBedrock) {
                emitBelowZeroRetrogen(work, status, new long[0]);
            }
            return;
        }

        long[] data = dataTag.getAsLongArray();
        int dataLen = data.length;
        int bits = Math.max(4, ceilLog2(palSize));
        long mask = (1L << bits) - 1L;
        int valuesPerLong = 64 / bits;

        long m0 = 0L;
        long m1 = 0L;
        long m2 = 0L;
        long m3 = 0L;
        int airCount = 0;

        for (int idx = 0; idx < 256; idx++) {
            int longIdx = idx / valuesPerLong;
            if (longIdx >= dataLen) {
                continue;
            }
            int bitPos = (idx - longIdx * valuesPerLong) * bits;
            int palIdx = (int) ((data[longIdx] >> bitPos) & mask);
            if (palIdx < 0 || palIdx >= palSize) {
                continue;
            }
            byte kind = kindByPal[palIdx];
            if (kind == 1) {
                hasBedrock = true;
            } else if (kind == 2 && anyAir) {
                airCount++;
                int bucket = idx >>> 6;
                long bit = 1L << (idx & 63);
                if (bucket == 0) {
                    m0 |= bit;
                } else if (bucket == 1) {
                    m1 |= bit;
                } else if (bucket == 2) {
                    m2 |= bit;
                } else {
                    m3 |= bit;
                }
            }
        }

        if (hasBedrock && airCount != 256) {
            int len = m3 != 0L ? 4 : m2 != 0L ? 3 : m1 != 0L ? 2 : m0 != 0L ? 1 : 0;
            long[] missing = new long[len];
            if (len > 0) missing[0] = m0;
            if (len > 1) missing[1] = m1;
            if (len > 2) missing[2] = m2;
            if (len > 3) missing[3] = m3;
            emitBelowZeroRetrogen(work, status, missing);
        }
    }

    private static void emitBelowZeroRetrogen(
            FastCompoundTag work, String status, long[] missingBedrock) {
        FastCompoundTag bzr = new FastCompoundTag(2);
        bzr.put("target_status", "full".equals(status) ? TAG_HEIGHTMAPS : FastStringTag.valueOf(status));
        bzr.put("missing_bedrock", FastLongArrayTag.of(missingBedrock));
        work.put("below_zero_retrogen", bzr);
        work.put("Status", TAG_EMPTY);
    }

    private static FastCompoundTag updateHeightmaps(FastCompoundTag hm) {
        FastCompoundTag copy = hm.shallowCopy();
        for (String key : HEIGHTMAP_TYPES) {
            FastLongArrayTag srcTag = copy.getLongArray(key);
            if (srcTag == null) {
                continue;
            }
            long[] src = srcTag.getAsLongArray();
            long[] out = new long[src.length];
            for (int i = 0; i < src.length; i++) {
                long v = src[i];
                long res = 0L;
                for (int shift = 0; shift + 9 <= 64; shift += 9) {
                    long val = (v >> shift) & 511L;
                    long shifted = (val == 0L) ? 0L : Math.min(val + 64L, 511L);
                    res |= shifted << shift;
                }
                out[i] = res;
            }
            copy.put(key, FastLongArrayTag.of(out));
        }
        return copy;
    }

    private static FastListTag padSectionList(FastListTag existing) {
        if (existing != null && existing.size() == NEW_SECTION_COUNT) {
            return existing;
        }
        int origSize = existing == null ? 0 : existing.size();
        FastListTag out = new FastListTag(origSize + 8, FastTag.TAG_LIST);
        for (int i = 0; i < 4; i++) {
            out.add(new FastListTag(FastTag.TAG_END));
        }
        for (int i = 0; i < origSize; i++) {
            out.add(existing.get(i));
        }
        for (int i = 0; i < 4; i++) {
            out.add(new FastListTag(FastTag.TAG_END));
        }
        return out;
    }

    private static FastCompoundTag updateCarvingMasks(
            FastCompoundTag existing, int sectionCount, int offset) {
        if (existing == null || existing.isEmpty()) {
            return new FastCompoundTag();
        }
        FastCompoundTag out = new FastCompoundTag(existing.size());
        int targetLen = sectionCount * 64;
        int dstOffset = offset * 64;
        for (String key : existing.keySet()) {
            FastByteArrayTag ba = existing.getByteArray(key);
            long[] src = BitSet.valueOf(ByteBuffer.wrap(ba.backingArray(), ba.backingOffset(), ba.length()))
                    .toLongArray();
            long[] dst = new long[targetLen];
            System.arraycopy(src, 0, dst, dstOffset, src.length);
            out.put(key, FastLongArrayTag.of(dst));
        }
        return out;
    }

    private static FastCompoundTag shiftUpgradeIndices(FastCompoundTag indices) {
        FastCompoundTag out = new FastCompoundTag(indices.size());
        for (String key : indices.keySet()) {
            int parsed;
            try {
                parsed = Integer.parseInt(key);
            } catch (NumberFormatException ignored) {
                continue;
            }
            out.put(Integer.toString(parsed - OVERWORLD_MIN_SECTION_Y), indices.get(key));
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // 2842.0 ChunkRenamesFix
    // -------------------------------------------------------------------------

    private static void mergeOuterRootInto(FastCompoundTag root, FastCompoundTag work) {
        root.forEach((key, val) -> {
            if (!"Level".equals(key)) {
                work.put(key, val);
            }
        });
    }

    // -------------------------------------------------------------------------
    // 2843.0 OverreachingTickFix
    // -------------------------------------------------------------------------

    private static void applyOverreachingTicks(
            FastCompoundTag work, int xPos, int zPos, FastListTag ticks, String outKey) {
        if (ticks == null || ticks.isEmpty()) {
            return;
        }
        FastListTag overreaching = null;
        int n = ticks.size();
        for (int i = 0; i < n; i++) {
            FastCompoundTag tick = (FastCompoundTag) ticks.get(i);
            int dx = Math.abs(xPos - (tick.getInt("x", 0) >> 4));
            int dz = Math.abs(zPos - (tick.getInt("z", 0) >> 4));
            if ((dx != 0 || dz != 0) && dx <= 1 && dz <= 1) {
                if (overreaching == null) {
                    overreaching = new FastListTag(4, FastTag.TAG_COMPOUND);
                }
                overreaching.add(tick.copy());
            }
        }
        if (overreaching != null) {
            FastCompoundTag ud = work.getCompound("UpgradeData");
            FastCompoundTag udCopy = ud == null ? new FastCompoundTag(1) : ud.shallowCopy();
            udCopy.put(outKey, overreaching);
            work.put("UpgradeData", udCopy);
        }
    }

    // -------------------------------------------------------------------------
    // 2970.0 StructuresBecomeConfiguredFix
    // -------------------------------------------------------------------------

    private static void upgradeStructures2970(FastCompoundTag structures, FastListTag sections) {
        FastCompoundTag starts = structures.getCompound("starts");
        if (starts != null) {
            FastCompoundTag newStarts = new FastCompoundTag(starts.size());
            starts.forEach((key, val) -> {
                FastCompoundTag start = (FastCompoundTag) val;
                String id = start.getString("id");
                if (id == null || "INVALID".equals(id)) {
                    return;
                }
                StructureConversion conv = CONVERSION_MAP.get(key.toLowerCase(Locale.ROOT));
                String newType = resolveStructureType(conv, sections);
                if (!newStarts.containsKey(newType)) {
                    FastCompoundTag startCopy = start.shallowCopy();
                    startCopy.putString("id", newType);
                    newStarts.put(newType, startCopy);
                }
            });
            structures.put("starts", newStarts);
        }

        FastCompoundTag refs = structures.getCompound("References");
        if (refs != null) {
            FastCompoundTag newRefs = new FastCompoundTag(refs.size());
            refs.forEach((key, val) -> {
                FastLongArrayTag arr = (FastLongArrayTag) val;
                if (arr.length() == 0) {
                    return;
                }
                StructureConversion conv = CONVERSION_MAP.get(key.toLowerCase(Locale.ROOT));
                String newType = resolveStructureType(conv, sections);
                FastLongArrayTag existing = newRefs.getLongArray(newType);
                if (existing == null) {
                    newRefs.put(newType, arr);
                } else {
                    long[] a = existing.getAsLongArray();
                    long[] b = arr.getAsLongArray();
                    long[] merged = new long[a.length + b.length];
                    System.arraycopy(a, 0, merged, 0, a.length);
                    System.arraycopy(b, 0, merged, a.length, b.length);
                    newRefs.put(newType, FastLongArrayTag.of(merged));
                }
            });
            structures.put("References", newRefs);
        }
    }

    private static String resolveStructureType(StructureConversion conv, FastListTag sections) {
        Map<String, String> biomeMapping = conv.biomeMapping;
        if (biomeMapping.isEmpty() || sections == null || sections.isEmpty()) {
            return conv.fallback;
        }
        // Zero-alloc vote matching Object2IntArrayMap + Stream.max(comparingInt) first-max tie-break.
        String[] targets = null;
        int[] counts = null;
        int distinct = 0;

        int secCount = sections.size();
        for (int i = 0; i < secCount; i++) {
            FastCompoundTag sec = (FastCompoundTag) sections.get(i);
            FastCompoundTag biomes = sec.getCompound("biomes");
            if (biomes == null) {
                continue;
            }
            FastListTag palette = biomes.getList("palette");
            if (palette == null) {
                continue;
            }
            int palSize = palette.size();
            for (int j = 0; j < palSize; j++) {
                if (!(palette.get(j) instanceof FastStringTag biomeTag)) {
                    continue;
                }
                String mapped = biomeMapping.get(biomeTag.value());
                if (mapped == null) {
                    continue;
                }
                if (targets == null) {
                    targets = new String[4];
                    counts = new int[4];
                }
                int slot = -1;
                for (int k = 0; k < distinct; k++) {
                    if (targets[k].equals(mapped)) {
                        slot = k;
                        break;
                    }
                }
                if (slot < 0) {
                    targets[distinct] = mapped;
                    counts[distinct] = 1;
                    distinct++;
                } else {
                    counts[slot]++;
                }
            }
        }
        if (distinct == 0) {
            return conv.fallback;
        }
        String best = targets[0];
        int bestCount = counts[0];
        for (int k = 1; k < distinct; k++) {
            if (counts[k] > bestCount) {
                best = targets[k];
                bestCount = counts[k];
            }
        }
        return best;
    }

    private static int ceilLog2(int n) {
        return n <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(n - 1);
    }

    // -------------------------------------------------------------------------
    // Static lookup tables (verified against server-26.4.1.jar bytecode)
    // -------------------------------------------------------------------------

    private record StructureConversion(Map<String, String> biomeMapping, String fallback) {
        static StructureConversion trivial(String fallback) {
            return new StructureConversion(Map.of(), fallback);
        }

        static StructureConversion biomeMapped(Map<String, String> biomeMapping, String fallback) {
            return new StructureConversion(biomeMapping, fallback);
        }
    }

    private static FastStringTag[] buildBiomeTagsById() {
        String[] raw = new String[256];
        raw[0] = "minecraft:ocean";
        raw[1] = "minecraft:plains";
        raw[2] = "minecraft:desert";
        raw[3] = "minecraft:mountains";
        raw[4] = "minecraft:forest";
        raw[5] = "minecraft:taiga";
        raw[6] = "minecraft:swamp";
        raw[7] = "minecraft:river";
        raw[8] = "minecraft:nether_wastes";
        raw[9] = "minecraft:the_end";
        raw[10] = "minecraft:frozen_ocean";
        raw[11] = "minecraft:frozen_river";
        raw[12] = "minecraft:snowy_tundra";
        raw[13] = "minecraft:snowy_mountains";
        raw[14] = "minecraft:mushroom_fields";
        raw[15] = "minecraft:mushroom_field_shore";
        raw[16] = "minecraft:beach";
        raw[17] = "minecraft:desert_hills";
        raw[18] = "minecraft:wooded_hills";
        raw[19] = "minecraft:taiga_hills";
        raw[20] = "minecraft:mountain_edge";
        raw[21] = "minecraft:jungle";
        raw[22] = "minecraft:jungle_hills";
        raw[23] = "minecraft:jungle_edge";
        raw[24] = "minecraft:deep_ocean";
        raw[25] = "minecraft:stone_shore";
        raw[26] = "minecraft:snowy_beach";
        raw[27] = "minecraft:birch_forest";
        raw[28] = "minecraft:birch_forest_hills";
        raw[29] = "minecraft:dark_forest";
        raw[30] = "minecraft:snowy_taiga";
        raw[31] = "minecraft:snowy_taiga_hills";
        raw[32] = "minecraft:giant_tree_taiga";
        raw[33] = "minecraft:giant_tree_taiga_hills";
        raw[34] = "minecraft:wooded_mountains";
        raw[35] = "minecraft:savanna";
        raw[36] = "minecraft:savanna_plateau";
        raw[37] = "minecraft:badlands";
        raw[38] = "minecraft:wooded_badlands_plateau";
        raw[39] = "minecraft:badlands_plateau";
        raw[40] = "minecraft:small_end_islands";
        raw[41] = "minecraft:end_midlands";
        raw[42] = "minecraft:end_highlands";
        raw[43] = "minecraft:end_barrens";
        raw[44] = "minecraft:warm_ocean";
        raw[45] = "minecraft:lukewarm_ocean";
        raw[46] = "minecraft:cold_ocean";
        raw[47] = "minecraft:deep_warm_ocean";
        raw[48] = "minecraft:deep_lukewarm_ocean";
        raw[49] = "minecraft:deep_cold_ocean";
        raw[50] = "minecraft:deep_frozen_ocean";
        raw[127] = "minecraft:the_void";
        raw[129] = "minecraft:sunflower_plains";
        raw[130] = "minecraft:desert_lakes";
        raw[131] = "minecraft:gravelly_mountains";
        raw[132] = "minecraft:flower_forest";
        raw[133] = "minecraft:taiga_mountains";
        raw[134] = "minecraft:swamp_hills";
        raw[140] = "minecraft:ice_spikes";
        raw[149] = "minecraft:modified_jungle";
        raw[151] = "minecraft:modified_jungle_edge";
        raw[155] = "minecraft:tall_birch_forest";
        raw[156] = "minecraft:tall_birch_hills";
        raw[157] = "minecraft:dark_forest_hills";
        raw[158] = "minecraft:snowy_taiga_mountains";
        raw[160] = "minecraft:giant_spruce_taiga";
        raw[161] = "minecraft:giant_spruce_taiga_hills";
        raw[162] = "minecraft:modified_gravelly_mountains";
        raw[163] = "minecraft:shattered_savanna";
        raw[164] = "minecraft:shattered_savanna_plateau";
        raw[165] = "minecraft:eroded_badlands";
        raw[166] = "minecraft:modified_wooded_badlands_plateau";
        raw[167] = "minecraft:modified_badlands_plateau";
        raw[168] = "minecraft:bamboo_jungle";
        raw[169] = "minecraft:bamboo_jungle_hills";
        raw[170] = "minecraft:soul_sand_valley";
        raw[171] = "minecraft:crimson_forest";
        raw[172] = "minecraft:warped_forest";
        raw[173] = "minecraft:basalt_deltas";
        raw[174] = "minecraft:dripstone_caves";
        raw[175] = "minecraft:lush_caves";
        raw[177] = "minecraft:meadow";
        raw[178] = "minecraft:grove";
        raw[179] = "minecraft:snowy_slopes";
        raw[180] = "minecraft:snowcapped_peaks";
        raw[181] = "minecraft:lofty_peaks";
        raw[182] = "minecraft:stony_peaks";

        // Fused 2838.0 CavesAndCliffsRenames.RENAMES (38 entries) + 2843.0 deep_warm_ocean (1 entry).
        Map<String, String> renames = Map.ofEntries(
                Map.entry("minecraft:badlands_plateau", "minecraft:badlands"),
                Map.entry("minecraft:bamboo_jungle_hills", "minecraft:bamboo_jungle"),
                Map.entry("minecraft:birch_forest_hills", "minecraft:birch_forest"),
                Map.entry("minecraft:dark_forest_hills", "minecraft:dark_forest"),
                Map.entry("minecraft:desert_hills", "minecraft:desert"),
                Map.entry("minecraft:desert_lakes", "minecraft:desert"),
                Map.entry("minecraft:giant_spruce_taiga_hills", "minecraft:old_growth_spruce_taiga"),
                Map.entry("minecraft:giant_spruce_taiga", "minecraft:old_growth_spruce_taiga"),
                Map.entry("minecraft:giant_tree_taiga_hills", "minecraft:old_growth_pine_taiga"),
                Map.entry("minecraft:giant_tree_taiga", "minecraft:old_growth_pine_taiga"),
                Map.entry("minecraft:gravelly_mountains", "minecraft:windswept_gravelly_hills"),
                Map.entry("minecraft:jungle_edge", "minecraft:sparse_jungle"),
                Map.entry("minecraft:jungle_hills", "minecraft:jungle"),
                Map.entry("minecraft:modified_badlands_plateau", "minecraft:badlands"),
                Map.entry("minecraft:modified_gravelly_mountains", "minecraft:windswept_gravelly_hills"),
                Map.entry("minecraft:modified_jungle_edge", "minecraft:sparse_jungle"),
                Map.entry("minecraft:modified_jungle", "minecraft:jungle"),
                Map.entry("minecraft:modified_wooded_badlands_plateau", "minecraft:wooded_badlands"),
                Map.entry("minecraft:mountain_edge", "minecraft:windswept_hills"),
                Map.entry("minecraft:mountains", "minecraft:windswept_hills"),
                Map.entry("minecraft:mushroom_field_shore", "minecraft:mushroom_fields"),
                Map.entry("minecraft:shattered_savanna", "minecraft:windswept_savanna"),
                Map.entry("minecraft:shattered_savanna_plateau", "minecraft:windswept_savanna"),
                Map.entry("minecraft:snowy_mountains", "minecraft:snowy_plains"),
                Map.entry("minecraft:snowy_taiga_hills", "minecraft:snowy_taiga"),
                Map.entry("minecraft:snowy_taiga_mountains", "minecraft:snowy_taiga"),
                Map.entry("minecraft:snowy_tundra", "minecraft:snowy_plains"),
                Map.entry("minecraft:stone_shore", "minecraft:stony_shore"),
                Map.entry("minecraft:swamp_hills", "minecraft:swamp"),
                Map.entry("minecraft:taiga_hills", "minecraft:taiga"),
                Map.entry("minecraft:taiga_mountains", "minecraft:taiga"),
                Map.entry("minecraft:tall_birch_forest", "minecraft:old_growth_birch_forest"),
                Map.entry("minecraft:tall_birch_hills", "minecraft:old_growth_birch_forest"),
                Map.entry("minecraft:wooded_badlands_plateau", "minecraft:wooded_badlands"),
                Map.entry("minecraft:wooded_hills", "minecraft:forest"),
                Map.entry("minecraft:wooded_mountains", "minecraft:windswept_forest"),
                Map.entry("minecraft:lofty_peaks", "minecraft:jagged_peaks"),
                Map.entry("minecraft:snowcapped_peaks", "minecraft:frozen_peaks"),
                Map.entry("minecraft:deep_warm_ocean", "minecraft:warm_ocean"));

        FastStringTag[] out = new FastStringTag[256];
        for (int i = 0; i < 256; i++) {
            String name = raw[i];
            if (name == null) {
                out[i] = TAG_PLAINS;
            } else {
                String renamed = renames.getOrDefault(name, name);
                out[i] = "minecraft:plains".equals(renamed) ? TAG_PLAINS : FastStringTag.valueOf(renamed);
            }
        }
        return out;
    }

    private static Map<String, StructureConversion> buildConversionMap() {
        Map<String, String> mineshaftBiomes = Map.of(
                "minecraft:badlands", "minecraft:mineshaft_mesa",
                "minecraft:eroded_badlands", "minecraft:mineshaft_mesa",
                "minecraft:wooded_badlands", "minecraft:mineshaft_mesa");

        Map<String, String> shipwreckBiomes = Map.of(
                "minecraft:beach", "minecraft:shipwreck_beached",
                "minecraft:snowy_beach", "minecraft:shipwreck_beached");

        Map<String, String> oceanRuinBiomes = Map.of(
                "minecraft:warm_ocean", "minecraft:ocean_ruin_warm",
                "minecraft:lukewarm_ocean", "minecraft:ocean_ruin_warm",
                "minecraft:deep_lukewarm_ocean", "minecraft:ocean_ruin_warm");

        Map<String, String> villageBiomes = Map.of(
                "minecraft:desert", "minecraft:village_desert",
                "minecraft:savanna", "minecraft:village_savanna",
                "minecraft:snowy_plains", "minecraft:village_snowy",
                "minecraft:taiga", "minecraft:village_taiga");

        Map<String, String> ruinedPortalBiomes = Map.ofEntries(
                Map.entry("minecraft:desert", "minecraft:ruined_portal_desert"),
                Map.entry("minecraft:badlands", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:eroded_badlands", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:wooded_badlands", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:windswept_hills", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:windswept_forest", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:windswept_gravelly_hills", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:savanna_plateau", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:windswept_savanna", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:stony_shore", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:meadow", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:frozen_peaks", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:jagged_peaks", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:stony_peaks", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:snowy_slopes", "minecraft:ruined_portal_mountain"),
                Map.entry("minecraft:bamboo_jungle", "minecraft:ruined_portal_jungle"),
                Map.entry("minecraft:jungle", "minecraft:ruined_portal_jungle"),
                Map.entry("minecraft:sparse_jungle", "minecraft:ruined_portal_jungle"),
                Map.entry("minecraft:deep_frozen_ocean", "minecraft:ruined_portal_ocean"),
                Map.entry("minecraft:deep_cold_ocean", "minecraft:ruined_portal_ocean"),
                Map.entry("minecraft:deep_ocean", "minecraft:ruined_portal_ocean"),
                Map.entry("minecraft:deep_lukewarm_ocean", "minecraft:ruined_portal_ocean"),
                Map.entry("minecraft:frozen_ocean", "minecraft:ruined_portal_ocean"),
                Map.entry("minecraft:ocean", "minecraft:ruined_portal_ocean"),
                Map.entry("minecraft:cold_ocean", "minecraft:ruined_portal_ocean"),
                Map.entry("minecraft:lukewarm_ocean", "minecraft:ruined_portal_ocean"),
                Map.entry("minecraft:warm_ocean", "minecraft:ruined_portal_ocean"));

        return Map.ofEntries(
                Map.entry("mineshaft", StructureConversion.biomeMapped(mineshaftBiomes, "minecraft:mineshaft")),
                Map.entry("shipwreck", StructureConversion.biomeMapped(shipwreckBiomes, "minecraft:shipwreck")),
                Map.entry("ocean_ruin", StructureConversion.biomeMapped(oceanRuinBiomes, "minecraft:ocean_ruin_cold")),
                Map.entry("village", StructureConversion.biomeMapped(villageBiomes, "minecraft:village_plains")),
                Map.entry("ruined_portal", StructureConversion.biomeMapped(ruinedPortalBiomes, "minecraft:ruined_portal")),
                Map.entry("pillager_outpost", StructureConversion.trivial("minecraft:pillager_outpost")),
                Map.entry("mansion", StructureConversion.trivial("minecraft:mansion")),
                Map.entry("jungle_pyramid", StructureConversion.trivial("minecraft:jungle_pyramid")),
                Map.entry("desert_pyramid", StructureConversion.trivial("minecraft:desert_pyramid")),
                Map.entry("igloo", StructureConversion.trivial("minecraft:igloo")),
                Map.entry("swamp_hut", StructureConversion.trivial("minecraft:swamp_hut")),
                Map.entry("stronghold", StructureConversion.trivial("minecraft:stronghold")),
                Map.entry("monument", StructureConversion.trivial("minecraft:monument")),
                Map.entry("fortress", StructureConversion.trivial("minecraft:fortress")),
                Map.entry("endcity", StructureConversion.trivial("minecraft:end_city")),
                Map.entry("buried_treasure", StructureConversion.trivial("minecraft:buried_treasure")),
                Map.entry("nether_fossil", StructureConversion.trivial("minecraft:nether_fossil")),
                Map.entry("bastion_remnant", StructureConversion.trivial("minecraft:bastion_remnant")));
    }
}
