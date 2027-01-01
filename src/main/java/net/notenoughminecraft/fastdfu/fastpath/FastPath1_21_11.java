package net.notenoughminecraft.fastdfu.fastpath;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.notenoughminecraft.fastdfu.nbt.FastByteTag;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastFloatTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastLongTag;
import net.notenoughminecraft.fastdfu.nbt.FastNumericTag;
import net.notenoughminecraft.fastdfu.nbt.FastStringTag;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Zero-DFU, in-place direct upgrader for Minecraft Java Edition {@code 1.21.11 (4671) -> 26.4.1 (5141)}
 * operating directly on {@link FastCompoundTag} / {@link FastListTag}.
 *
 * <p>Implements every active fix in {@code (4671, 5141]} in exact version order without loading
 * {@code net.minecraft.*}, {@code com.mojang.*}, or Log4j2 classes, so pure {@code 4671} worlds
 * avoid booting DFU completely.
 */
public final class FastPath1_21_11 {
    public static final int FROM_VERSION = 4671;
    public static final int FILE_FIX_4772 = 4772;
    public static final int FILE_FIX_4899 = 4899;
    public static final int TO_VERSION = 5141;

    private static final String OVERWORLD_DIMENSION = "minecraft:overworld";

    private static final FastIntTag TAG_TO_VERSION = FastIntTag.valueOf(TO_VERSION);
    private static final FastIntTag TAG_NEG_FOUR = FastIntTag.valueOf(-4);
    private static final FastIntTag TAG_TWENTY = FastIntTag.valueOf(20);
    private static final FastIntTag TAG_SIXTEEN = FastIntTag.valueOf(16);
    private static final FastIntTag TAG_ONE_INT = FastIntTag.valueOf(1);
    private static final FastIntTag TAG_ZERO_INT = FastIntTag.ZERO;

    private static final FastStringTag TAG_EMPTY_STATUS = FastStringTag.valueOf("minecraft:empty");
    private static final FastStringTag TAG_NOISE_BIOMES = FastStringTag.valueOf("minecraft:noise_biomes");
    private static final FastStringTag TAG_BIOMES = FastStringTag.valueOf("minecraft:biomes");
    private static final FastStringTag TAG_TERRAIN = FastStringTag.valueOf("minecraft:terrain");
    private static final FastStringTag TAG_BRICK = FastStringTag.valueOf("minecraft:brick");
    private static final FastStringTag TAG_NAME_TAG_DISTANCE = FastStringTag.valueOf("minecraft:name_tag_distance");
    private static final FastStringTag TAG_ATTACK_ANIMATION = FastStringTag.valueOf("minecraft:attack_animation");
    private static final FastStringTag TAG_INTERACT_ANIMATION = FastStringTag.valueOf("minecraft:interact_animation");
    private static final FastStringTag TAG_WATER = FastStringTag.valueOf("minecraft:water");
    private static final FastStringTag TAG_LAVA = FastStringTag.valueOf("minecraft:lava");
    private static final FastStringTag TAG_EAT_SOUND = FastStringTag.valueOf("minecraft:entity.generic.eat");
    private static final FastStringTag TAG_EQUIP_SOUND = FastStringTag.valueOf("minecraft:item.armor.equip_generic");
    private static final FastStringTag TAG_SHEARING_SOUND = FastStringTag.valueOf("minecraft:item.shears.snip");
    private static final FastStringTag TAG_BURIED_TREASURE_NAME =
            FastStringTag.valueOf("item.minecraft.buried_treasure_map");
    private static final FastStringTag TAG_START = FastStringTag.valueOf("start");
    private static final FastStringTag TAG_PEACEFUL = FastStringTag.valueOf("peaceful");
    private static final FastStringTag TAG_EASY = FastStringTag.valueOf("easy");
    private static final FastStringTag TAG_NORMAL = FastStringTag.valueOf("normal");
    private static final FastStringTag TAG_HARD = FastStringTag.valueOf("hard");

    private static final FastStringTag TAG_KEY_ATTACK_ANIM = FastStringTag.valueOf("minecraft:attack_animation");
    private static final FastStringTag TAG_KEY_INTERACT_ANIM = FastStringTag.valueOf("minecraft:interact_animation");

    private static final String[] ALL_STATUSES = {
            "minecraft:empty",
            "minecraft:structure_starts",
            "minecraft:structure_references",
            "minecraft:noise_biomes",
            "minecraft:biomes",
            "minecraft:terrain",
            "minecraft:features",
            "minecraft:initialize_light",
            "minecraft:light",
            "minecraft:spawn",
            "minecraft:full"
    };

    private static final FastStringTag[] ALL_STATUS_TAGS = new FastStringTag[ALL_STATUSES.length];

    static {
        for (int i = 0; i < ALL_STATUSES.length; i++) {
            ALL_STATUS_TAGS[i] = FastStringTag.valueOf(ALL_STATUSES[i]);
        }
    }

    private static final Set<String> STATUSES_WITHOUT_BIOMES = Set.of(
            "minecraft:empty",
            "minecraft:structure_starts",
            "minecraft:structure_references",
            "minecraft:noise_biomes");

    private static final Set<String> STATUSES_TO_SKIP_BLENDING = Set.of(
            "minecraft:empty",
            "minecraft:structure_starts",
            "minecraft:structure_references",
            "minecraft:noise_biomes",
            "minecraft:biomes");

    private static final Map<String, String> RECIPE_RENAMES = Map.ofEntries(
            Map.entry("minecraft:chiseled_stone_bricks_stone_from_stonecutting",
                    "minecraft:chiseled_stone_bricks_from_stone_stonecutting"),
            Map.entry("minecraft:end_stone_brick_slab_from_end_stone_brick_stonecutting",
                    "minecraft:end_stone_brick_slab_from_end_stone_bricks_stonecutting"),
            Map.entry("minecraft:end_stone_brick_stairs_from_end_stone_brick_stonecutting",
                    "minecraft:end_stone_brick_stairs_from_end_stone_bricks_stonecutting"),
            Map.entry("minecraft:end_stone_brick_wall_from_end_stone_brick_stonecutting",
                    "minecraft:end_stone_brick_wall_from_end_stone_bricks_stonecutting"),
            Map.entry("minecraft:mossy_stone_brick_slab_from_mossy_stone_brick_stonecutting",
                    "minecraft:mossy_stone_brick_slab_from_mossy_stone_bricks_stonecutting"),
            Map.entry("minecraft:mossy_stone_brick_stairs_from_mossy_stone_brick_stonecutting",
                    "minecraft:mossy_stone_brick_stairs_from_mossy_stone_bricks_stonecutting"),
            Map.entry("minecraft:mossy_stone_brick_wall_from_mossy_stone_brick_stonecutting",
                    "minecraft:mossy_stone_brick_wall_from_mossy_stone_bricks_stonecutting"),
            Map.entry("minecraft:prismarine_brick_slab_from_prismarine_stonecutting",
                    "minecraft:prismarine_brick_slab_from_prismarine_bricks_stonecutting"),
            Map.entry("minecraft:prismarine_brick_stairs_from_prismarine_stonecutting",
                    "minecraft:prismarine_brick_stairs_from_prismarine_bricks_stonecutting"),
            Map.entry("minecraft:quartz_slab_from_stonecutting",
                    "minecraft:quartz_slab_from_quartz_block_stonecutting"),
            Map.entry("minecraft:stone_brick_walls_from_stone_stonecutting",
                    "minecraft:stone_brick_wall_from_stone_stonecutting"));

    // Explorer map mappings at version 50080 (before 50120 renames 5 of them).
    private static final Map<String, String> EXPLORER_MAP_ITEM_IDS = Map.ofEntries(
            Map.entry("minecraft:mansion", "minecraft:woodland_explorer_map"),
            Map.entry("minecraft:monument", "minecraft:ocean_explorer_map"),
            Map.entry("minecraft:trial_chambers", "minecraft:trial_explorer_map"),
            Map.entry("minecraft:jungle_temple", "minecraft:jungle_explorer_map"),
            Map.entry("minecraft:swamp_hut", "minecraft:swamp_explorer_map"),
            Map.entry("minecraft:village_desert", "minecraft:desert_village_map"),
            Map.entry("minecraft:village_plains", "minecraft:plains_village_map"),
            Map.entry("minecraft:village_savanna", "minecraft:savanna_village_map"),
            Map.entry("minecraft:village_snowy", "minecraft:snowy_village_map"),
            Map.entry("minecraft:village_taiga", "minecraft:taiga_village_map"),
            Map.entry("minecraft:red_x", "minecraft:buried_treasure_map"));

    private static final Map<String, String> EXPLORER_MAP_LEGACY_NAME_KEYS = Map.ofEntries(
            Map.entry("minecraft:mansion", "filled_map.mansion"),
            Map.entry("minecraft:monument", "filled_map.monument"),
            Map.entry("minecraft:trial_chambers", "filled_map.trial_chambers"),
            Map.entry("minecraft:jungle_temple", "filled_map.explorer_jungle"),
            Map.entry("minecraft:swamp_hut", "filled_map.explorer_swamp"),
            Map.entry("minecraft:village_desert", "filled_map.village_desert"),
            Map.entry("minecraft:village_plains", "filled_map.village_plains"),
            Map.entry("minecraft:village_savanna", "filled_map.village_savanna"),
            Map.entry("minecraft:village_snowy", "filled_map.village_snowy"),
            Map.entry("minecraft:village_taiga", "filled_map.village_taiga"),
            Map.entry("minecraft:red_x", "filled_map.buried_treasure"));

    // Item ID renames at version 50120.
    private static final Map<String, String> ITEM_RENAMES_50120 = Map.of(
            "minecraft:ocean_explorer_map", "minecraft:ocean_monument_map",
            "minecraft:swamp_explorer_map", "minecraft:swamp_hut_map",
            "minecraft:trial_explorer_map", "minecraft:buried_trial_chambers_map",
            "minecraft:woodland_explorer_map", "minecraft:woodland_mansion_map",
            "minecraft:jungle_explorer_map", "minecraft:jungle_pyramid_map");

    // Pre-interned FastStringTag instances for common target IDs to avoid allocating per hit.
    private static final Map<String, FastStringTag> EXPLORER_MAP_ITEM_TAGS = Map.ofEntries(
            Map.entry("minecraft:mansion", FastStringTag.valueOf("minecraft:woodland_explorer_map")),
            Map.entry("minecraft:monument", FastStringTag.valueOf("minecraft:ocean_explorer_map")),
            Map.entry("minecraft:trial_chambers", FastStringTag.valueOf("minecraft:trial_explorer_map")),
            Map.entry("minecraft:jungle_temple", FastStringTag.valueOf("minecraft:jungle_explorer_map")),
            Map.entry("minecraft:swamp_hut", FastStringTag.valueOf("minecraft:swamp_explorer_map")),
            Map.entry("minecraft:village_desert", FastStringTag.valueOf("minecraft:desert_village_map")),
            Map.entry("minecraft:village_plains", FastStringTag.valueOf("minecraft:plains_village_map")),
            Map.entry("minecraft:village_savanna", FastStringTag.valueOf("minecraft:savanna_village_map")),
            Map.entry("minecraft:village_snowy", FastStringTag.valueOf("minecraft:snowy_village_map")),
            Map.entry("minecraft:village_taiga", FastStringTag.valueOf("minecraft:taiga_village_map")),
            Map.entry("minecraft:red_x", FastStringTag.valueOf("minecraft:buried_treasure_map")));

    private static final Map<String, FastStringTag> ITEM_RENAME_TAGS_50120 = Map.of(
            "minecraft:ocean_explorer_map", FastStringTag.valueOf("minecraft:ocean_monument_map"),
            "minecraft:swamp_explorer_map", FastStringTag.valueOf("minecraft:swamp_hut_map"),
            "minecraft:trial_explorer_map", FastStringTag.valueOf("minecraft:buried_trial_chambers_map"),
            "minecraft:woodland_explorer_map", FastStringTag.valueOf("minecraft:woodland_mansion_map"),
            "minecraft:jungle_explorer_map", FastStringTag.valueOf("minecraft:jungle_pyramid_map"));

    private static final int BAND_4772 = 1;
    private static final int BAND_4899 = 2;
    private static final int BAND_5141 = 4;
    private static final int ALL_BANDS = BAND_4772 | BAND_4899 | BAND_5141;

    private FastPath1_21_11() {
    }

    public static boolean canHandleChunk(int fromVersion) {
        return fromVersion == FROM_VERSION;
    }

    public static boolean canHandleEntityChunk(int fromVersion) {
        return fromVersion == FROM_VERSION;
    }

    public static boolean canHandlePlayer(int fromVersion, int toVersion) {
        return isSupportedStep(fromVersion) && isSupportedStep(toVersion) && fromVersion <= toVersion;
    }

    public static boolean canHandleLevel(int fromVersion, int toVersion) {
        return isSupportedStep(fromVersion) && isSupportedStep(toVersion) && fromVersion <= toVersion;
    }

    private static boolean isSupportedStep(int version) {
        return version == FROM_VERSION || version == FILE_FIX_4772
                || version == FILE_FIX_4899 || version == TO_VERSION;
    }

    private static int bandMask(int fromVersion, int toVersion) {
        if (!canHandleLevel(fromVersion, toVersion)) {
            throw new IllegalArgumentException(
                    "Unsupported FastPath1_21_11 version range: " + fromVersion + " -> " + toVersion);
        }
        int mask = 0;
        if (fromVersion < FILE_FIX_4772 && toVersion >= FILE_FIX_4772) {
            mask |= BAND_4772;
        }
        if (fromVersion < FILE_FIX_4899 && toVersion >= FILE_FIX_4899) {
            mask |= BAND_4899;
        }
        if (fromVersion < TO_VERSION && toVersion >= TO_VERSION) {
            mask |= BAND_5141;
        }
        return mask;
    }

    /**
     * Upgrades a {@code CHUNK} compound tag from {@code 4671} to {@code 5141} in place and stamps
     * {@code DataVersion = 5141}.
     */
    public static FastCompoundTag upgradeChunk(
            FastCompoundTag tag, int fromVersion, String dimension, boolean eraseCache) {
        if (fromVersion != FROM_VERSION) {
            throw new IllegalArgumentException("Unsupported chunk DataVersion for FastPath1_21_11: " + fromVersion);
        }

        // 1. Sections: 50090 + 50130 + 51160 + 50060 (BlockState field names) + optional eraseCache.
        boolean isOverworld = OVERWORLD_DIMENSION.equals(dimension);
        upgradeChunkStatusAndSections(tag, isOverworld, eraseCache);

        // 2. Entities (ENTITY_TREE list).
        FastListTag entities = tag.getList("entities");
        if (entities != null) {
            if (entities.isEmpty()) {
                entities.setEmptyElementType(FastTag.TAG_END);
            } else {
                visitEntityTreeList(entities, ALL_BANDS);
            }
        }

        // 3. Block entities (with 48850 minecraft:bed removal + recursive fixes).
        FastListTag blockEntities = tag.getList("block_entities");
        if (blockEntities != null) {
            if (blockEntities.isEmpty()) {
                blockEntities.setEmptyElementType(FastTag.TAG_END);
            } else {
                visitChunkBlockEntities(blockEntities, ALL_BANDS);
            }
        }

        // 4. NamespacedString normalization on block_ticks and 51230 FluidRenameFix on fluid_ticks.
        normalizeTickIds(tag.getList("block_ticks"), false);
        normalizeTickIds(tag.getList("fluid_ticks"), true);
        FastCompoundTag upgradeData = tag.getCompound("UpgradeData");
        if (upgradeData != null) {
            normalizeTickIds(upgradeData.getList("neighbor_block_ticks"), false);
            normalizeTickIds(upgradeData.getList("neighbor_fluid_ticks"), true);
        }

        // 5. 51380 ClearLevelChunkHeightmapsFix (skipped if eraseCache already deleted Heightmaps).
        if (!eraseCache) {
            FastCompoundTag heightmaps = tag.getCompound("Heightmaps");
            if (heightmaps != null && !heightmaps.isEmpty()) {
                heightmaps.remove("WORLD_SURFACE");
                heightmaps.remove("OCEAN_FLOOR");
                heightmaps.remove("MOTION_BLOCKING");
                heightmaps.remove("MOTION_BLOCKING_NO_LEAVES");
            }
        }

        tag.put("DataVersion", TAG_TO_VERSION);
        return tag;
    }

    /**
     * Upgrades an {@code ENTITY_CHUNK} compound tag from {@code 4671} to {@code 5141} in place and
     * stamps {@code DataVersion = 5141}.
     */
    public static FastCompoundTag upgradeEntityChunk(FastCompoundTag tag, int fromVersion) {
        if (fromVersion != FROM_VERSION) {
            throw new IllegalArgumentException(
                    "Unsupported entity chunk DataVersion for FastPath1_21_11: " + fromVersion);
        }
        FastListTag entities = tag.getList("Entities");
        if (entities != null) {
            if (entities.isEmpty()) {
                entities.setEmptyElementType(FastTag.TAG_END);
            } else {
                visitEntityTreeList(entities, ALL_BANDS);
            }
        }
        tag.put("DataVersion", TAG_TO_VERSION);
        return tag;
    }

    /**
     * Upgrades a {@code PLAYER} compound tag across supported milestones in {@code [4671, 5141]}
     * in place. Matches {@code DataFixers.update(PLAYER, ...)} and leaves {@code DataVersion}
     * untouched for the caller to stamp.
     */
    public static FastCompoundTag upgradePlayer(FastCompoundTag playerTag, int fromVersion, int toVersion) {
        int bands = bandMask(fromVersion, toVersion);
        if (bands != 0) {
            visitPlayer(playerTag, bands);
        }
        return playerTag;
    }

    /**
     * Upgrades a {@code level.dat} {@code Data} compound tag from {@code 4671} to {@code 5141}
     * in place. Leaves {@code DataVersion} untouched for the caller to stamp.
     */
    public static FastCompoundTag upgradeLevel(FastCompoundTag dataTag, int fromVersion) {
        return upgradeLevel(dataTag, fromVersion, TO_VERSION);
    }

    /**
     * Upgrades a {@code level.dat} {@code Data} compound tag across supported milestones in
     * {@code [4671, 5141]} ({@code 4671}, {@code 4772}, {@code 4899}, {@code 5141}) in place.
     * Matches {@code DataFixers.update(LEVEL, ...)} and leaves {@code DataVersion} untouched for
     * the caller to stamp (e.g., before {@code world_gen_settings.dat} extraction reads source DV).
     */
    public static FastCompoundTag upgradeLevel(FastCompoundTag dataTag, int fromVersion, int toVersion) {
        int bands = bandMask(fromVersion, toVersion);
        if (bands == 0) {
            return dataTag;
        }
        if ((bands & BAND_4772) != 0) {
            applyDayTimeToClockFix(dataTag);
            applyLevelDatDifficultyFix(dataTag);
            applyLevelDatToSavedDataPreparationFix(dataTag);
            FastCompoundTag bossEvents = dataTag.getCompound("CustomBossEvents");
            if (bossEvents != null && !bossEvents.isEmpty()) {
                for (String key : bossEvents.keySet()) {
                    FastCompoundTag event = bossEvents.getCompound(key);
                    if (event != null) {
                        visitTextComponent(event.get("Name"), BAND_4772);
                    }
                }
            }
        }
        return dataTag;
    }

    // -------------------------------------------------------------------------
    // Chunk-only fixes: 50090, 50130, 51160, 51220, 51230 (fluids), 51380
    // -------------------------------------------------------------------------

    private static void upgradeChunkStatusAndSections(
            FastCompoundTag tag, boolean isOverworld, boolean eraseCache) {
        // 50090 BlendingDataNoValueHeightFix (usually absent in 1.21.11 chunks).
        FastCompoundTag blendingData = tag.getCompound("blending_data");
        if (blendingData != null) {
            FastListTag heights = blendingData.getList("heights");
            if (heights != null) {
                for (int i = 0; i < heights.size(); i++) {
                    FastTag elem = heights.get(i);
                    double d = elem instanceof FastNumericTag n ? n.doubleValue() : Double.MAX_VALUE;
                    float f = d == Double.MAX_VALUE ? Float.MAX_VALUE : (float) d;
                    heights.set(i, FastFloatTag.valueOf(f));
                }
            }
        }

        // 50130 MergeTerrainChunkStatusFix.
        String oldStatus = ensureNamespaced(getStringOrDefault(tag, "Status", "minecraft:empty"));
        String fixedStatus = fixStatus50130(oldStatus);
        tag.putString("Status", fixedStatus);

        String oldTarget = null;
        FastTag rawBzr = tag.get("below_zero_retrogen");
        if (rawBzr instanceof FastCompoundTag bzr) {
            oldTarget = ensureNamespaced(getStringOrDefault(bzr, "target_status", "minecraft:empty"));
            bzr.putString("target_status", fixStatus50130(oldTarget));
        }

        boolean stripIntermediate = isOldIntermediateStatus(oldStatus)
                || (oldTarget != null && isOldIntermediateStatus(oldTarget));
        boolean keepPos = oldTarget != null && !isOldIntermediateStatus(oldTarget);
        if (stripIntermediate) {
            tag.remove("Heightmaps");
            tag.remove("blending_data");
        }

        // Sections pass: fuse 50130 stripping (vanilla calls Pair.mapSecond so it drops ONLY
        // block_states and keeps biomes!), 51160 biomes->noise_biomes, 50060 BlockState rename,
        // biome palette namespacing, and optional eraseCache light stripping.
        FastListTag sections = tag.getList("sections");
        if (sections != null) {
            int n = sections.size();
            for (int i = 0; i < n; i++) {
                if (!(sections.get(i) instanceof FastCompoundTag section)) {
                    continue;
                }
                FastTag biomes = section.remove("biomes");
                if (biomes != null) {
                    normalizeBiomePalette(biomes);
                    section.put("noise_biomes", biomes);
                } else {
                    normalizeBiomePalette(section.get("noise_biomes"));
                }
                if (stripIntermediate && !(section.getByte("Y", (byte) 0) >= 0 && keepPos)) {
                    section.remove("block_states");
                } else {
                    FastCompoundTag blockStates = section.getCompound("block_states");
                    if (blockStates != null) {
                        FastListTag palette = blockStates.getList("palette");
                        if (palette != null) {
                            int pLen = palette.size();
                            for (int j = 0; j < pLen; j++) {
                                if (palette.get(j) instanceof FastCompoundTag state) {
                                    fixBlockState(state);
                                }
                            }
                        }
                    }
                }
                if (eraseCache) {
                    section.remove("BlockLight");
                    section.remove("SkyLight");
                }
            }
        }

        if (eraseCache) {
            tag.remove("Heightmaps");
            tag.remove("isLightOn");
        }

        // 51160 MoveNoiseBiomesFix (root status + retrogen).
        FastTag rawStatus = tag.remove("Status");
        if (rawStatus != null) {
            if (rawStatus instanceof FastStringTag s
                    && "minecraft:biomes".equals(ensureNamespaced(s.value()))) {
                tag.put("status", TAG_NOISE_BIOMES);
            } else {
                tag.put("status", rawStatus);
            }
        }

        FastTag movedRetrogen = tag.remove("below_zero_retrogen");
        if (movedRetrogen != null) {
            tag.put("retrogen", movedRetrogen);
        }

        String st = ensureNamespaced(getStringOrDefault(tag, "status", "minecraft:empty"));
        boolean needsRerun = !STATUSES_WITHOUT_BIOMES.contains(st);
        FastTag retrogenTag = tag.get("retrogen");
        if (retrogenTag instanceof FastCompoundTag retrogen) {
            String tgt = ensureNamespaced(getStringOrDefault(retrogen, "target_status", "minecraft:empty"));
            FastListTag rerunList = collectStatusesToRerun(st, tgt, needsRerun);
            if (needsRerun) {
                tag.put("status", TAG_NOISE_BIOMES);
            }
            retrogen.put("statuses_to_rerun", rerunList);
            retrogen.put("has_below_zero_retrogen", FastByteTag.ONE);
        } else if (retrogenTag != null) {
            // Non-compound retrogen cannot hold fields; leave untouched except status update.
            if (needsRerun) {
                tag.put("status", TAG_NOISE_BIOMES);
            }
        } else if (needsRerun) {
            tag.put("status", TAG_NOISE_BIOMES);
            FastCompoundTag newRetrogen = new FastCompoundTag(2);
            FastListTag rerunList = new FastListTag(1, FastTag.TAG_STRING);
            rerunList.add(TAG_BIOMES);
            newRetrogen.put("statuses_to_rerun", rerunList);
            newRetrogen.putString("target_status", st);
            tag.put("retrogen", newRetrogen);
        }

        // 51220 BlendingDataFix.
        tag.remove("blending_data");
        if (isOverworld && tag.containsKey("status")) {
            String postStatus = ensureNamespaced(getStringOrDefault(tag, "status", "empty"));
            if (!STATUSES_TO_SKIP_BLENDING.contains(postStatus)) {
                tag.put("blending_data", createBlendingData(-4, 20));
            } else if (tag.get("retrogen") instanceof FastCompoundTag retrogen) {
                String tgt = ensureNamespaced(getStringOrDefault(retrogen, "target_status", "empty"));
                if (!STATUSES_TO_SKIP_BLENDING.contains(tgt)) {
                    boolean hasBzr = retrogen.getBoolean("has_below_zero_retrogen", false);
                    tag.put("blending_data", hasBzr ? createBlendingData(0, 16) : createBlendingData(-4, 20));
                }
            }
        }
    }

    private static FastCompoundTag createBlendingData(int minSection, int maxSection) {
        FastCompoundTag bd = new FastCompoundTag(2);
        bd.put("min_section", minSection == 0 ? TAG_ZERO_INT : TAG_NEG_FOUR);
        bd.put("max_section", maxSection == 16 ? TAG_SIXTEEN : TAG_TWENTY);
        return bd;
    }

    private static String fixStatus50130(String namespacedStatus) {
        if ("minecraft:carvers".equals(namespacedStatus)) {
            return "minecraft:terrain";
        }
        if (isOldIntermediateStatus(namespacedStatus)) {
            return "minecraft:biomes";
        }
        return namespacedStatus;
    }

    private static boolean isOldIntermediateStatus(String namespacedStatus) {
        return "minecraft:noise".equals(namespacedStatus) || "minecraft:surface".equals(namespacedStatus);
    }

    private static FastListTag collectStatusesToRerun(String current, String target, boolean needsRerun) {
        FastListTag out = new FastListTag(4, FastTag.TAG_STRING);
        boolean started = false;
        for (int i = 0; i < ALL_STATUSES.length; i++) {
            String s = ALL_STATUSES[i];
            if (started || (needsRerun && "minecraft:biomes".equals(s))) {
                out.add(ALL_STATUS_TAGS[i]);
            }
            if (s.equals(target)) {
                break;
            }
            if (s.equals(current)) {
                started = true;
            }
        }
        if (out.isEmpty()) {
            out.setEmptyElementType(FastTag.TAG_END);
        }
        return out;
    }

    private static void normalizeBiomePalette(FastTag biomesTag) {
        if (!(biomesTag instanceof FastCompoundTag biomes)) {
            return;
        }
        normalizeNamespacedStringList(biomes.getList("palette"));
    }

    private static void normalizeTickIds(FastListTag ticks, boolean isFluid) {
        if (ticks == null || ticks.isEmpty()) {
            return;
        }
        int n = ticks.size();
        for (int i = 0; i < n; i++) {
            if (!(ticks.get(i) instanceof FastCompoundTag tick)) {
                continue;
            }
            String raw = tick.getString("i");
            if (raw == null) {
                continue;
            }
            String ns = ensureNamespaced(raw);
            if (isFluid && "minecraft:flowing_water".equals(ns)) {
                tick.put("i", TAG_WATER);
            } else if (isFluid && "minecraft:flowing_lava".equals(ns)) {
                tick.put("i", TAG_LAVA);
            } else if (!ns.equals(raw)) {
                tick.putString("i", ns);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Level-only fixes: 47660, 47710
    // -------------------------------------------------------------------------

    private static void applyDayTimeToClockFix(FastCompoundTag data) {
        long time = data.getLong("Time", 0L);
        long dayTime = data.getLong("DayTime", time);
        data.remove("DayTime");

        FastCompoundTag overworldClock = new FastCompoundTag(2);
        overworldClock.put("total_ticks", FastLongTag.valueOf(dayTime));
        overworldClock.put("paused", FastByteTag.ZERO);

        FastCompoundTag clocks = new FastCompoundTag(1);
        clocks.put("minecraft:overworld", overworldClock);
        data.put("world_clocks", clocks);
    }

    private static void applyLevelDatDifficultyFix(FastCompoundTag data) {
        int diff = data.getInt("Difficulty", 2);
        FastStringTag diffName = switch (diff) {
            case 0 -> TAG_PEACEFUL;
            case 1 -> TAG_EASY;
            case 3 -> TAG_HARD;
            default -> TAG_NORMAL;
        };
        boolean hardcore = data.getBoolean("hardcore", false);
        boolean locked = data.getBoolean("DifficultyLocked", false);

        FastCompoundTag settings = new FastCompoundTag(3);
        settings.put("difficulty", diffName);
        settings.put("hardcore", FastByteTag.valueOf(hardcore));
        settings.put("locked", FastByteTag.valueOf(locked));

        data.put("difficulty_settings", settings);
        data.remove("Difficulty");
        data.remove("hardcore");
        data.remove("DifficultyLocked");
    }

    private static void applyLevelDatToSavedDataPreparationFix(FastCompoundTag data) {
        // 1. DragonFight -> dragon_fight.
        FastTag rawDragonFight = data.remove("DragonFight");
        if (rawDragonFight != null) {
            if (rawDragonFight instanceof FastCompoundTag df) {
                renameField(df, "NeedsStateScanning", "needs_state_scanning");
                renameField(df, "DragonKilled", "dragon_killed");
                renameField(df, "PreviouslyKilled", "previously_killed");
                renameField(df, "Dragon", "dragon_uuid");
                renameField(df, "ExitPortalLocation", "exit_portal_location");
                renameField(df, "Gateways", "gateways");
                if (df.getBoolean("IsRespawning", false)) {
                    df.put("respawn_stage", TAG_START);
                    df.put("respawn_time", TAG_ZERO_INT);
                }
                df.remove("IsRespawning");
            }
            data.put("dragon_fight", rawDragonFight);
        }

        // 2. wandering_trader_migration_data.
        FastCompoundTag trader = new FastCompoundTag(2);
        trader.putInt("spawn_delay", data.getInt("WanderingTraderSpawnDelay", 24000));
        trader.putInt("spawn_chance", data.getInt("WanderingTraderSpawnChance", 25));
        data.put("wandering_trader_migration_data", trader);
        data.remove("WanderingTraderSpawnDelay");
        data.remove("WanderingTraderSpawnChance");
        data.remove("WanderingTraderId");

        // 3. weather_data.
        FastCompoundTag weather = new FastCompoundTag(5);
        weather.putInt("clear_weather_time", data.getInt("clearWeatherTime", 0));
        weather.putInt("rain_time", data.getInt("rainTime", 0));
        weather.putInt("thunder_time", data.getInt("thunderTime", 0));
        weather.putBoolean("raining", data.getBoolean("raining", false));
        weather.putBoolean("thundering", data.getBoolean("thundering", false));
        data.remove("clearWeatherTime");
        data.remove("rainTime");
        data.remove("thunderTime");
        data.remove("raining");
        data.remove("thundering");
        data.put("weather_data", weather);

        // 4. scheduled_events.
        FastListTag oldEvents = data.getList("ScheduledEvents");
        FastListTag newEvents;
        if (oldEvents != null && !oldEvents.isEmpty()) {
            newEvents = oldEvents;
            for (int i = 0; i < newEvents.size(); i++) {
                if (newEvents.get(i) instanceof FastCompoundTag ev) {
                    renameField(ev, "Name", "id");
                    renameField(ev, "TriggerTime", "trigger_time");
                    FastTag cb = ev.remove("Callback");
                    if (cb != null) {
                        if (cb instanceof FastCompoundTag cbTag) {
                            renameField(cbTag, "Type", "type");
                            renameField(cbTag, "Name", "id");
                        }
                        ev.put("callback", cb);
                    }
                }
            }
        } else {
            newEvents = new FastListTag(FastTag.TAG_END);
        }
        data.remove("ScheduledEvents");
        FastCompoundTag scheduled = new FastCompoundTag(1);
        scheduled.put("events", newEvents);
        data.put("scheduled_events", scheduled);

        // 5. WorldGenSettings -> world_gen_settings.
        FastTag rawWgs = data.remove("WorldGenSettings");
        if (rawWgs != null) {
            if (rawWgs instanceof FastCompoundTag wgs) {
                renameField(wgs, "generate_features", "generate_structures");
            }
            data.put("world_gen_settings", rawWgs);
        }
    }

    // -------------------------------------------------------------------------
    // Recursive V5123 schema traversal (shared CHUNK / ENTITY_CHUNK / PLAYER)
    // -------------------------------------------------------------------------

    private static void visitPlayer(FastCompoundTag player, int bands) {
        visitCommonEntityFields(player, bands);

        FastCompoundTag rootVehicle = player.getCompound("RootVehicle");
        if (rootVehicle != null) {
            FastCompoundTag rvEntity = rootVehicle.getCompound("Entity");
            if (rvEntity != null) {
                visitEntityTree(rvEntity, bands);
            }
        }
        visitEntityTreeList(player.getList("ender_pearls"), bands);
        visitItemList(player.getList("Inventory"), bands);
        visitItemList(player.getList("EnderItems"), bands);
        FastCompoundTag leftShoulder = player.getCompound("ShoulderEntityLeft");
        if (leftShoulder != null) {
            visitEntityTree(leftShoulder, bands);
        }
        FastCompoundTag rightShoulder = player.getCompound("ShoulderEntityRight");
        if (rightShoulder != null) {
            visitEntityTree(rightShoulder, bands);
        }
        if ((bands & BAND_4772) != 0) {
            FastCompoundTag recipeBook = player.getCompound("recipeBook");
            if (recipeBook != null) {
                fixRecipeList(recipeBook.getList("recipes"));
                fixRecipeList(recipeBook.getList("toBeDisplayed"));
            }
        }
    }

    private static void visitEntityTreeList(FastListTag list, int bands) {
        if (list == null || list.isEmpty()) {
            return;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastCompoundTag entity) {
                visitEntityTree(entity, bands);
            }
        }
    }

    private static void visitEntityTree(FastCompoundTag entity, int bands) {
        visitEntityTreeList(entity.getList("Passengers"), bands);
        visitEntity(entity, bands);
    }

    private static void visitCommonEntityFields(FastCompoundTag entity, int bands) {
        if ((bands & BAND_4899) != 0) {
            fixAttributesList(entity.getList("attributes"));
        }
        visitTextComponent(entity.get("CustomName"), bands);
        FastCompoundTag equipment = entity.getCompound("equipment");
        if (equipment != null && !equipment.isEmpty()) {
            visitItemField(equipment, "mainhand", bands);
            visitItemField(equipment, "offhand", bands);
            visitItemField(equipment, "feet", bands);
            visitItemField(equipment, "legs", bands);
            visitItemField(equipment, "chest", bands);
            visitItemField(equipment, "head", bands);
            visitItemField(equipment, "body", bands);
            visitItemField(equipment, "saddle", bands);
        }
    }

    private static void visitEntity(FastCompoundTag entity, int bands) {
        visitCommonEntityFields(entity, bands);

        String rawId = entity.getString("id");
        if (rawId == null) {
            return;
        }
        String id = ensureNamespaced(rawId);
        if (!id.equals(rawId)) {
            entity.putString("id", id);
        }

        switch (id) {
            case "minecraft:villager" -> {
                if ((bands & BAND_4772) != 0) {
                    entity.put("VillagerDataFinalized", FastByteTag.ONE);
                }
                visitItemList(entity.getList("Inventory"), bands);
                visitVillagerOffers(entity.getCompound("Offers"), bands);
            }
            case "minecraft:zombie_villager" -> {
                if ((bands & BAND_4772) != 0) {
                    entity.put("VillagerDataFinalized", FastByteTag.ONE);
                }
                visitVillagerOffers(entity.getCompound("Offers"), bands);
            }
            case "minecraft:wandering_trader" -> {
                visitItemList(entity.getList("Inventory"), bands);
                visitVillagerOffers(entity.getCompound("Offers"), bands);
            }
            case "minecraft:arrow", "minecraft:spectral_arrow" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(entity.getCompound("inBlockState"));
                }
                visitItemField(entity, "item", bands);
                visitItemField(entity, "weapon", bands);
            }
            case "minecraft:trident" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(entity.getCompound("inBlockState"));
                }
                visitItemField(entity, "item", bands);
            }
            case "minecraft:block_display", "minecraft:tnt" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(entity.getCompound("block_state"));
                }
            }
            case "minecraft:enderman" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(entity.getCompound("carriedBlockState"));
                }
            }
            case "minecraft:falling_block" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(entity.getCompound("BlockState"));
                }
                FastCompoundTag teData = entity.getCompound("TileEntityData");
                if (teData != null) {
                    if ((bands & BAND_4899) != 0 && isRemovedBlockEntity(teData)) {
                        entity.remove("TileEntityData");
                    } else {
                        visitBlockEntity(teData, bands);
                    }
                }
            }
            case "minecraft:minecart", "minecraft:furnace_minecart", "minecraft:tnt_minecart" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(entity.getCompound("DisplayState"));
                }
            }
            case "minecraft:chest_minecart", "minecraft:hopper_minecart" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(entity.getCompound("DisplayState"));
                }
                visitItemList(entity.getList("Items"), bands);
            }
            case "minecraft:spawner_minecart" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(entity.getCompound("DisplayState"));
                }
                visitSpawnerEntityData(entity, "SpawnData", "SpawnPotentials", bands);
            }
            case "minecraft:command_block_minecart" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(entity.getCompound("DisplayState"));
                }
                visitTextComponent(entity.get("LastOutput"), bands);
            }
            case "minecraft:allay", "minecraft:piglin", "minecraft:pillager" ->
                    visitItemList(entity.getList("Inventory"), bands);
            case "minecraft:donkey", "minecraft:llama", "minecraft:mule", "minecraft:trader_llama",
                    "minecraft:chest_boat", "minecraft:oak_chest_boat", "minecraft:spruce_chest_boat",
                    "minecraft:birch_chest_boat", "minecraft:jungle_chest_boat", "minecraft:acacia_chest_boat",
                    "minecraft:cherry_chest_boat", "minecraft:dark_oak_chest_boat",
                    "minecraft:mangrove_chest_boat", "minecraft:pale_oak_chest_boat",
                    "minecraft:poplar_chest_boat", "minecraft:bamboo_chest_raft" ->
                    visitItemList(entity.getList("Items"), bands);
            case "minecraft:firework_rocket" -> visitItemField(entity, "FireworksItem", bands);
            case "minecraft:glow_item_frame", "minecraft:item_frame", "minecraft:item",
                    "minecraft:lingering_potion", "minecraft:splash_potion", "minecraft:ice_ball" ->
                    visitItemField(entity, "Item", bands);
            case "minecraft:item_display", "minecraft:ominous_item_spawner" ->
                    visitItemField(entity, "item", bands);
            case "minecraft:area_effect_cloud" -> {
                FastCompoundTag particle = entity.getCompound("custom_particle");
                if (particle != null) {
                    visitItemField(particle, "item", bands);
                    if ((bands & BAND_5141) != 0) {
                        fixBlockState(particle.getCompound("block_state"));
                    }
                }
            }
            case "minecraft:text_display" -> visitTextComponent(entity.get("text"), bands);
            default -> {
            }
        }
    }

    private static void visitVillagerOffers(FastCompoundTag offers, int bands) {
        if (offers == null) {
            return;
        }
        FastListTag recipes = offers.getList("Recipes");
        if (recipes == null || recipes.isEmpty()) {
            return;
        }
        int n = recipes.size();
        for (int i = 0; i < n; i++) {
            if (recipes.get(i) instanceof FastCompoundTag trade) {
                visitItemField(trade, "buy", bands);
                visitItemField(trade, "buyB", bands);
                visitItemField(trade, "sell", bands);
            }
        }
    }

    private static void visitSpawnerEntityData(
            FastCompoundTag owner, String spawnDataKey, String spawnPotentialsKey, int bands) {
        FastCompoundTag spawnData = owner.getCompound(spawnDataKey);
        if (spawnData != null) {
            FastCompoundTag ent = spawnData.getCompound("entity");
            if (ent != null) {
                visitEntityTree(ent, bands);
            }
        }
        FastListTag potentials = owner.getList(spawnPotentialsKey);
        if (potentials != null && !potentials.isEmpty()) {
            int n = potentials.size();
            for (int i = 0; i < n; i++) {
                if (potentials.get(i) instanceof FastCompoundTag p) {
                    FastCompoundTag data = p.getCompound("data");
                    if (data != null) {
                        FastCompoundTag ent = data.getCompound("entity");
                        if (ent != null) {
                            visitEntityTree(ent, bands);
                        }
                    }
                }
            }
        }
    }

    private static void visitChunkBlockEntities(FastListTag blockEntities, int bands) {
        boolean checkBed = (bands & BAND_4899) != 0;
        for (int i = blockEntities.size() - 1; i >= 0; i--) {
            if (!(blockEntities.get(i) instanceof FastCompoundTag be)) {
                continue;
            }
            if (checkBed && isRemovedBlockEntity(be)) {
                blockEntities.remove(i);
                continue;
            }
            visitBlockEntity(be, bands);
        }
        if (blockEntities.isEmpty()) {
            blockEntities.setEmptyElementType(FastTag.TAG_END);
        }
    }

    private static boolean isRemovedBlockEntity(FastCompoundTag be) {
        String id = be.getString("id");
        return id != null && "minecraft:bed".equals(ensureNamespaced(id));
    }

    private static void visitBlockEntity(FastCompoundTag be, int bands) {
        // Common block entity fields.
        FastCompoundTag components = be.getCompound("components");
        if (components != null && !components.isEmpty()) {
            visitDataComponents(components, bands);
        }
        visitTextComponent(be.get("CustomName"), bands);
        visitTextComponent(be.get("custom_name"), bands);
        visitTextComponent(be.get("LastOutput"), bands);

        String rawId = be.getString("id");
        if (rawId == null) {
            return;
        }
        String id = ensureNamespaced(rawId);
        if (!id.equals(rawId)) {
            be.putString("id", id);
        }

        switch (id) {
            case "minecraft:sign", "minecraft:hanging_sign" -> {
                if ((bands & BAND_5141) != 0) {
                    be.put("allow_op_features", FastByteTag.ONE);
                }
                visitSignText(be.getCompound("front_text"), bands);
                visitSignText(be.getCompound("back_text"), bands);
            }
            case "minecraft:decorated_pot" -> {
                if ((bands & BAND_5141) != 0) {
                    FastTag rawSherds = be.get("sherds");
                    if (rawSherds == null) {
                        be.put("sherds", makeDefaultPotDecorations());
                    } else if (rawSherds instanceof FastListTag sherdList) {
                        FastCompoundTag unpacked = unpackPotDecorationsList(sherdList);
                        if (unpacked != null) {
                            be.put("sherds", unpacked);
                        }
                    }
                }
                FastCompoundTag sherds = be.getCompound("sherds");
                if (sherds != null) {
                    visitItemField(sherds, "back", bands);
                    visitItemField(sherds, "left", bands);
                    visitItemField(sherds, "right", bands);
                    visitItemField(sherds, "front", bands);
                }
                visitItemField(be, "item", bands);
            }
            case "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker" -> {
                if ((bands & BAND_4772) != 0) {
                    fixRecipesUsed(be.getCompound("RecipesUsed"));
                }
                visitItemList(be.getList("Items"), bands);
            }
            case "minecraft:barrel", "minecraft:brewing_stand", "minecraft:campfire", "minecraft:chest",
                    "minecraft:chiseled_bookshelf", "minecraft:crafter", "minecraft:dispenser",
                    "minecraft:dropper", "minecraft:hopper", "minecraft:shelf",
                    "minecraft:shulker_box", "minecraft:trapped_chest" ->
                    visitItemList(be.getList("Items"), bands);
            case "minecraft:beehive" -> visitBeesList(be.getList("bees"), bands);
            case "minecraft:brushable_block" -> visitItemField(be, "item", bands);
            case "minecraft:jukebox" -> visitItemField(be, "RecordItem", bands);
            case "minecraft:lectern" -> visitItemField(be, "Book", bands);
            case "minecraft:mob_spawner" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(be.getCompound("block_state"));
                }
                visitSpawnerEntityData(be, "SpawnData", "SpawnPotentials", bands);
            }
            case "minecraft:trial_spawner" -> {
                visitSpawnerEntityData(be, "spawn_data", "spawn_potentials", bands);
                visitSpawnerEntityData(be, "SpawnData", "SpawnPotentials", bands);
            }
            case "minecraft:piston" -> {
                if ((bands & BAND_5141) != 0) {
                    fixBlockState(be.getCompound("blockState"));
                }
            }
            case "minecraft:vault" -> {
                FastCompoundTag config = be.getCompound("config");
                if (config != null) {
                    visitItemField(config, "key_item", bands);
                }
                FastCompoundTag serverData = be.getCompound("server_data");
                if (serverData != null) {
                    visitItemList(serverData.getList("items_to_eject"), bands);
                }
                FastCompoundTag sharedData = be.getCompound("shared_data");
                if (sharedData != null) {
                    visitItemField(sharedData, "display_item", bands);
                }
            }
            case "minecraft:test_instance_block" -> {
                FastCompoundTag data = be.getCompound("data");
                if (data != null) {
                    visitTextComponent(data.get("error_message"), bands);
                }
                FastListTag errors = be.getList("errors");
                if (errors != null && !errors.isEmpty()) {
                    for (int i = 0; i < errors.size(); i++) {
                        if (errors.get(i) instanceof FastCompoundTag err) {
                            visitTextComponent(err.get("text"), bands);
                        }
                    }
                }
            }
            default -> {
            }
        }
    }

    private static void visitSignText(FastCompoundTag side, int bands) {
        if (side == null) {
            return;
        }
        visitTextComponentList(side.getList("messages"), bands);
        visitTextComponentList(side.getList("filtered_messages"), bands);
    }

    private static void visitBeesList(FastListTag bees, int bands) {
        if (bees == null || bees.isEmpty()) {
            return;
        }
        int n = bees.size();
        for (int i = 0; i < n; i++) {
            if (bees.get(i) instanceof FastCompoundTag bee) {
                FastCompoundTag ed = bee.getCompound("entity_data");
                if (ed != null) {
                    visitEntityTree(ed, bands);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Items & Data Components: 48850, 48880, 49960, 50070, 50080, 50120, 50140, 50160, 51250
    // -------------------------------------------------------------------------

    private static void visitItemList(FastListTag list, int bands) {
        if (list == null || list.isEmpty()) {
            return;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            FastTag elem = list.get(i);
            if (elem instanceof FastStringTag s) {
                FastCompoundTag expanded = expandBareItemString(s.value());
                visitItemStack(expanded, bands);
                list.set(i, expanded);
            } else if (elem instanceof FastCompoundTag item) {
                visitItemStack(item, bands);
            }
        }
    }

    private static void visitItemField(FastCompoundTag parent, String key, int bands) {
        FastTag raw = parent.get(key);
        if (raw == null) {
            return;
        }
        if (raw instanceof FastStringTag s) {
            FastCompoundTag expanded = expandBareItemString(s.value());
            visitItemStack(expanded, bands);
            parent.put(key, expanded);
        } else if (raw instanceof FastCompoundTag item) {
            visitItemStack(item, bands);
        }
    }

    private static FastCompoundTag expandBareItemString(String id) {
        FastCompoundTag item = new FastCompoundTag(2);
        item.putString("id", id);
        item.put("count", TAG_ONE_INT);
        return item;
    }

    private static void visitItemStack(FastCompoundTag item, int bands) {
        FastCompoundTag components = item.getCompound("components");
        if (components != null && !components.isEmpty()) {
            // 48850, 48880, 49960, 50070, 50080 (map_color), 50140, 51250 + recursive children.
            visitDataComponents(components, bands);
        }

        String rawId = item.getString("id");
        if (rawId == null) {
            return;
        }
        String nsId = ensureNamespaced(rawId);

        if ((bands & BAND_5141) != 0) {
            // 50080 ExplorerMapItemFix (MUST run before 50120 ItemRenameFix!).
            if ("minecraft:filled_map".equals(nsId) && components != null) {
                FastCompoundTag decs = components.getCompound("minecraft:map_decorations");
                if (decs != null) {
                    FastCompoundTag plus = decs.getCompound("+");
                    if (plus != null) {
                        String rawDecType = plus.getString("type");
                        if (rawDecType != null) {
                            String decType = ensureNamespaced(rawDecType);
                            String mappedId = EXPLORER_MAP_ITEM_IDS.get(decType);
                            if (mappedId != null) {
                                item.put("id", EXPLORER_MAP_ITEM_TAGS.get(decType));
                                nsId = mappedId;
                                String legacyKey = EXPLORER_MAP_LEGACY_NAME_KEYS.get(decType);
                                if (legacyKey.equals(getPlainTranslationKey(components.get("minecraft:item_name")))) {
                                    components.remove("minecraft:item_name");
                                }
                            }
                        }
                    }
                }
            }

            // 50120 ItemRenameFix.
            FastStringTag renamed = ITEM_RENAME_TAGS_50120.get(nsId);
            if (renamed != null) {
                item.put("id", renamed);
                nsId = renamed.value();
            } else if (!nsId.equals(rawId)) {
                item.putString("id", nsId);
            }

            // 50160 UnfilledBuriedTreasureMapFix.
            if ("minecraft:map".equals(nsId) && components != null) {
                FastTag itemName = components.get("minecraft:item_name");
                if ("filled_map.buried_treasure".equals(getPlainTranslationKey(itemName))) {
                    ((FastCompoundTag) itemName).put("translate", TAG_BURIED_TREASURE_NAME);
                }
            }
        }
    }

    private static void visitDataComponents(FastCompoundTag components, int bands) {
        // 48850 RemoveBlockEntityTagFix (minecraft:bed).
        if ((bands & BAND_4899) != 0) {
            FastCompoundTag bed = components.getCompound("minecraft:block_entity_data");
            if (bed != null && isRemovedBlockEntity(bed)) {
                components.remove("minecraft:block_entity_data");
            }
            // 48880 RenameNameplateToNameTagFix (new list format, exact literal match).
            fixAttributeModifiersList(components.getList("minecraft:attribute_modifiers"));
        }

        if ((bands & BAND_5141) != 0) {
            // 49960 PotDecorationsComponentUnflatteningFix (before 50070 namespacing!).
            FastTag rawPot = components.get("minecraft:pot_decorations");
            if (rawPot instanceof FastListTag potList) {
                FastCompoundTag unpacked = unpackPotDecorationsList(potList);
                if (unpacked != null) {
                    components.put("minecraft:pot_decorations", unpacked);
                }
            }

            // 50070 SwingAnimationComponentSplitFix + 50080 RemoveDataComponentFix("minecraft:map_color").
            fixComponentIds(components);

            // 50140 RemoveBlockTransformerComponentFix (literal key only; does not touch ! prefix or hidden_components).
            components.remove("minecraft:block_transformer");

            // 51250 DefaultComponentSoundRemainderFix.
            FastCompoundTag consumable = components.getCompound("minecraft:consumable");
            if (consumable != null && !consumable.containsKey("sound")) {
                consumable.put("sound", TAG_EAT_SOUND);
            }
            FastCompoundTag equippable = components.getCompound("minecraft:equippable");
            if (equippable != null) {
                if (!equippable.containsKey("equip_sound")) {
                    equippable.put("equip_sound", TAG_EQUIP_SOUND);
                }
                if (!equippable.containsKey("shearing_sound")) {
                    equippable.put("shearing_sound", TAG_SHEARING_SOUND);
                }
            }
        }

        // Recursive traversal of V5123 DATA_COMPONENTS sub-types.
        visitBeesList(components.getList("minecraft:bees"), bands);
        FastCompoundTag beData = components.getCompound("minecraft:block_entity_data");
        if (beData != null) {
            visitBlockEntity(beData, bands);
        }
        visitItemList(components.getList("minecraft:bundle_contents"), bands);
        normalizePredicateBlocks(components.getCompound("minecraft:can_break"));
        normalizePredicateBlocks(components.getCompound("minecraft:can_place_on"));
        visitItemList(components.getList("minecraft:charged_projectiles"), bands);
        FastListTag container = components.getList("minecraft:container");
        if (container != null && !container.isEmpty()) {
            for (int i = 0; i < container.size(); i++) {
                if (container.get(i) instanceof FastCompoundTag slot) {
                    visitItemField(slot, "item", bands);
                }
            }
        }
        FastCompoundTag entityData = components.getCompound("minecraft:entity_data");
        if (entityData != null) {
            visitEntityTree(entityData, bands);
        }
        FastCompoundTag pot = components.getCompound("minecraft:pot_decorations");
        if (pot != null) {
            visitItemField(pot, "back", bands);
            visitItemField(pot, "left", bands);
            visitItemField(pot, "right", bands);
            visitItemField(pot, "front", bands);
        }
        FastCompoundTag equippable = components.getCompound("minecraft:equippable");
        if (equippable != null) {
            normalizeNamespacedStringOrList(equippable, "allowed_entities");
        }
        visitItemField(components, "minecraft:use_remainder", bands);
        visitItemField(components, "minecraft:sulfur_cube_content", bands);
        visitTextComponent(components.get("minecraft:custom_name"), bands);
        visitTextComponent(components.get("minecraft:item_name"), bands);
        visitTextComponentList(components.getList("minecraft:lore"), bands);
        FastCompoundTag book = components.getCompound("minecraft:written_book_content");
        if (book != null) {
            FastListTag pages = book.getList("pages");
            if (pages != null && !pages.isEmpty()) {
                for (int i = 0; i < pages.size(); i++) {
                    FastTag page = pages.get(i);
                    // Matches V3818_3 DSL.or(optionalFields("raw", TEXT, "filtered", TEXT), TEXT):
                    // compounds always take branch 1, visiting only raw/filtered.
                    if (page instanceof FastCompoundTag p) {
                        visitTextComponent(p.get("raw"), bands);
                        visitTextComponent(p.get("filtered"), bands);
                    } else {
                        visitTextComponent(page, bands);
                    }
                }
            }
        }
    }

    private static void fixComponentIds(FastCompoundTag components) {
        // 1. Update minecraft:tooltip_display.hidden_components[].
        FastCompoundTag tooltipDisplay = components.getCompound("minecraft:tooltip_display");
        if (tooltipDisplay != null) {
            FastListTag hidden = tooltipDisplay.getList("hidden_components");
            if (hidden != null && !hidden.isEmpty()) {
                boolean needsHiddenFix = false;
                for (int i = 0; i < hidden.size(); i++) {
                    if (hidden.get(i) instanceof FastStringTag s) {
                        String raw = s.value();
                        String ns = ensureNamespaced(raw);
                        if (!ns.equals(raw)
                                || "minecraft:swing_animation".equals(ns)
                                || "minecraft:map_color".equals(ns)) {
                            needsHiddenFix = true;
                            break;
                        }
                    }
                }
                if (needsHiddenFix) {
                    FastListTag out = new FastListTag(hidden.size() + 1, FastTag.TAG_STRING);
                    for (int i = 0; i < hidden.size(); i++) {
                        FastTag elem = hidden.get(i);
                        if (elem instanceof FastStringTag s) {
                            String ns = ensureNamespaced(s.value());
                            if ("minecraft:map_color".equals(ns)) {
                                continue;
                            }
                            if ("minecraft:swing_animation".equals(ns)) {
                                out.add(TAG_ATTACK_ANIMATION);
                                out.add(TAG_INTERACT_ANIMATION);
                            } else if (ns.equals(s.value())) {
                                out.add(s);
                            } else {
                                out.add(FastStringTag.valueOf(ns));
                            }
                        } else {
                            out.add(elem);
                        }
                    }
                    if (out.isEmpty()) {
                        out.setEmptyElementType(FastTag.TAG_END);
                    }
                    tooltipDisplay.put("hidden_components", out);
                }
            }
        }

        // 2. Scan components map keys before allocating any temporary list/compound.
        boolean needsKeyFix = false;
        for (String key : components.keySet()) {
            boolean negated = !key.isEmpty() && key.charAt(0) == '!';
            String base = negated ? key.substring(1) : key;
            String ns = ensureNamespaced(base);
            if (!ns.equals(base)
                    || "minecraft:swing_animation".equals(ns)
                    || "minecraft:map_color".equals(ns)) {
                needsKeyFix = true;
                break;
            }
        }
        if (!needsKeyFix) {
            return;
        }

        List<Map.Entry<String, FastTag>> snapshot = new ArrayList<>(components.entrySet());
        components.clear();
        for (Map.Entry<String, FastTag> entry : snapshot) {
            String key = entry.getKey();
            FastTag val = entry.getValue();
            boolean negated = !key.isEmpty() && key.charAt(0) == '!';
            String base = negated ? key.substring(1) : key;
            String ns = ensureNamespaced(base);
            if ("minecraft:map_color".equals(ns)) {
                continue;
            }
            if ("minecraft:swing_animation".equals(ns)) {
                if (negated) {
                    components.put("!minecraft:attack_animation", val);
                    components.put("!minecraft:interact_animation", val.copy());
                } else {
                    components.put(TAG_KEY_ATTACK_ANIM.value(), val);
                    components.put(TAG_KEY_INTERACT_ANIM.value(), val.copy());
                }
            } else {
                String outKey = negated ? (ns.equals(base) ? key : "!" + ns) : ns;
                components.put(outKey, val);
            }
        }
    }

    private static FastCompoundTag makeDefaultPotDecorations() {
        FastCompoundTag out = new FastCompoundTag(4);
        out.put("back", singleIdItem(TAG_BRICK));
        out.put("left", singleIdItem(TAG_BRICK));
        out.put("right", singleIdItem(TAG_BRICK));
        out.put("front", singleIdItem(TAG_BRICK));
        return out;
    }

    private static FastCompoundTag singleIdItem(FastStringTag id) {
        FastCompoundTag c = new FastCompoundTag(1);
        c.put("id", id);
        return c;
    }

    private static FastCompoundTag unpackPotDecorationsList(FastListTag list) {
        int n = list.size();
        FastCompoundTag out = new FastCompoundTag(4);
        out.put("back", singleIdItem(potSlot(list, n, 0)));
        out.put("left", singleIdItem(potSlot(list, n, 1)));
        out.put("right", singleIdItem(potSlot(list, n, 2)));
        out.put("front", singleIdItem(potSlot(list, n, 3)));
        return out;
    }

    private static FastStringTag potSlot(FastListTag list, int size, int index) {
        if (index >= size) {
            return TAG_BRICK;
        }
        if (list.get(index) instanceof FastStringTag s) {
            // V4996/V4996_1 input schemas decode each slot as ITEM_NAME (NamespacedSchema.ensureNamespaced),
            // so "" becomes "minecraft:" before PotDecorationsComponentUnflatteningFix.unpackList runs!
            String raw = s.value();
            String ns = ensureNamespaced(raw);
            return ns.equals(raw) ? s : FastStringTag.valueOf(ns);
        }
        return TAG_BRICK;
    }

    // -------------------------------------------------------------------------
    // Text components, attributes, recipes, block states
    // -------------------------------------------------------------------------

    private static void visitTextComponentList(FastListTag list, int bands) {
        if (list == null || list.isEmpty()) {
            return;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            visitTextComponent(list.get(i), bands);
        }
    }

    private static void visitTextComponent(FastTag tag, int bands) {
        if (tag == null) {
            return;
        }
        if (tag instanceof FastListTag list) {
            visitTextComponentList(list, bands);
            return;
        }
        if (!(tag instanceof FastCompoundTag comp) || comp.isEmpty()) {
            return;
        }
        visitTextComponentList(comp.getList("extra"), bands);
        visitTextComponent(comp.get("separator"), bands);
        FastCompoundTag hover = comp.getCompound("hover_event");
        if (hover != null) {
            String action = hover.getString("action");
            if ("show_text".equals(action)) {
                visitTextComponent(hover.get("value"), bands);
            } else if ("show_item".equals(action)) {
                visitItemStack(hover, bands);
            } else if ("show_entity".equals(action)) {
                String rawId = hover.getString("id");
                if (rawId != null) {
                    String ns = ensureNamespaced(rawId);
                    if (!ns.equals(rawId)) {
                        hover.putString("id", ns);
                    }
                }
                visitTextComponent(hover.get("name"), bands);
            }
        }
    }

    private static void normalizePredicateBlocks(FastCompoundTag component) {
        if (component == null) {
            return;
        }
        FastListTag predicates = component.getList("predicates");
        if (predicates == null || predicates.isEmpty()) {
            return;
        }
        int n = predicates.size();
        for (int i = 0; i < n; i++) {
            if (predicates.get(i) instanceof FastCompoundTag pred) {
                normalizeNamespacedStringOrList(pred, "blocks");
            }
        }
    }

    private static void normalizeNamespacedStringOrList(FastCompoundTag parent, String key) {
        FastTag raw = parent.get(key);
        if (raw instanceof FastStringTag s) {
            String v = s.value();
            String ns = ensureNamespaced(v);
            if (!ns.equals(v)) {
                parent.putString(key, ns);
            }
        } else if (raw instanceof FastListTag list) {
            normalizeNamespacedStringList(list);
        }
    }

    private static void normalizeNamespacedStringList(FastListTag list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastStringTag s) {
                String v = s.value();
                String ns = ensureNamespaced(v);
                if (!ns.equals(v)) {
                    list.set(i, FastStringTag.valueOf(ns));
                }
            }
        }
    }

    private static void fixAttributesList(FastListTag attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return;
        }
        int n = attributes.size();
        for (int i = 0; i < n; i++) {
            if (attributes.get(i) instanceof FastCompoundTag attr) {
                if ("minecraft:nameplate_distance".equals(attr.getString("id"))) {
                    attr.put("id", TAG_NAME_TAG_DISTANCE);
                }
            }
        }
    }

    private static void fixAttributeModifiersList(FastListTag modifiers) {
        if (modifiers == null || modifiers.isEmpty()) {
            return;
        }
        int n = modifiers.size();
        for (int i = 0; i < n; i++) {
            if (modifiers.get(i) instanceof FastCompoundTag mod) {
                if ("minecraft:nameplate_distance".equals(mod.getString("type"))) {
                    mod.put("type", TAG_NAME_TAG_DISTANCE);
                }
            }
        }
    }

    private static void fixRecipeList(FastListTag recipes) {
        if (recipes == null || recipes.isEmpty()) {
            return;
        }
        int n = recipes.size();
        for (int i = 0; i < n; i++) {
            if (recipes.get(i) instanceof FastStringTag s) {
                String raw = s.value();
                String ns = ensureNamespaced(raw);
                String renamed = RECIPE_RENAMES.get(ns);
                if (renamed != null) {
                    recipes.set(i, FastStringTag.valueOf(renamed));
                } else if (!ns.equals(raw)) {
                    recipes.set(i, FastStringTag.valueOf(ns));
                }
            }
        }
    }

    private static void fixRecipesUsed(FastCompoundTag recipesUsed) {
        if (recipesUsed == null || recipesUsed.isEmpty()) {
            return;
        }
        boolean needsFix = false;
        for (String key : recipesUsed.keySet()) {
            String ns = ensureNamespaced(key);
            if (!ns.equals(key) || RECIPE_RENAMES.containsKey(ns)) {
                needsFix = true;
                break;
            }
        }
        if (!needsFix) {
            return;
        }
        List<Map.Entry<String, FastTag>> snapshot = new ArrayList<>(recipesUsed.entrySet());
        recipesUsed.clear();
        for (Map.Entry<String, FastTag> entry : snapshot) {
            String ns = ensureNamespaced(entry.getKey());
            String renamed = RECIPE_RENAMES.get(ns);
            recipesUsed.put(renamed != null ? renamed : ns, entry.getValue());
        }
    }

    private static void fixBlockState(FastCompoundTag state) {
        if (state == null) {
            return;
        }
        renameField(state, "Name", "id");
        renameField(state, "Properties", "properties");
    }

    // -------------------------------------------------------------------------
    // Small zero-overhead helpers
    // -------------------------------------------------------------------------

    private static void renameField(FastCompoundTag tag, String oldKey, String newKey) {
        FastTag val = tag.remove(oldKey);
        if (val != null) {
            tag.put(newKey, val);
        }
    }

    private static String getStringOrDefault(FastCompoundTag tag, String key, String defaultValue) {
        String s = tag.getString(key);
        return s != null ? s : defaultValue;
    }

    private static String getPlainTranslationKey(FastTag tag) {
        if (tag instanceof FastCompoundTag c && c.size() == 1) {
            return c.getString("translate");
        }
        return null;
    }

    /**
     * Exact match for {@code NamespacedSchema.ensureNamespaced(String)}.
     */
    private static String ensureNamespaced(String input) {
        if ("DUMMY".equals(input)) {
            return input;
        }
        int colon = input.indexOf(':');
        if (colon == 0) {
            return "minecraft" + input;
        }
        if (colon > 0) {
            return input;
        }
        return "minecraft:" + input;
    }
}
