package net.notenoughminecraft.fastdfu.fastpath;

import static net.notenoughminecraft.fastdfu.fastpath.FastPathCommon.ensureNamespaced;
import static net.notenoughminecraft.fastdfu.fastpath.FastPathCommon.renameField;
import static net.notenoughminecraft.fastdfu.fastpath.FastPathCommon.setEmptyEndIfEmpty;

import java.util.Map;
import java.util.Set;
import net.notenoughminecraft.fastdfu.nbt.FastByteTag;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastNumericTag;
import net.notenoughminecraft.fastdfu.nbt.FastStringTag;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Hybrid direct upgrader for Minecraft Java Edition {@code 1.18.2 (2975) -> 1.20.4 (3700)},
 * chaining directly into {@link FastPath1_20_4} to reach {@code 26.4.1 (5141)}.
 *
 * <p>Performs a zero-copy, zero-allocation pre-scan before touching any data, then isolates
 * {@code root} and every mutated container ({@code entities}/{@code Entities},
 * {@code block_entities}, and copy-on-write {@code sections}, {@code block_ticks}, and
 * {@code below_zero_retrogen}) so that any bailout from this class or downstream
 * {@link FastPath1_20_4}/{@link FastPath1_20_6} leaves {@code root} completely unmutated.
 *
 * <p>Contains zero {@code net.minecraft.*}, {@code com.mojang.*}, or Log4j2 references.
 */
public final class FastPath1_18_2 {
    public static final int SOURCE_VERSION = 2975;
    public static final int BRIDGE_VERSION = 3700;
    public static final int TARGET_VERSION = 5141;

    private static final FastStringTag TAG_SHORT_GRASS = FastStringTag.valueOf("minecraft:short_grass");
    private static final FastStringTag TAG_BRITISH_SHORTHAIR =
            FastStringTag.valueOf("minecraft:british_shorthair");
    private static final FastStringTag TAG_TABBY = FastStringTag.valueOf("minecraft:tabby");
    private static final FastStringTag TAG_BLACK = FastStringTag.valueOf("black");
    private static final FastStringTag TAG_EMPTY_TEXT_COMPONENT = FastStringTag.valueOf("{\"text\":\"\"}");
    private static final FastStringTag TAG_TNT = FastStringTag.valueOf("minecraft:tnt");
    private static final FastStringTag TAG_ARROW = FastStringTag.valueOf("minecraft:arrow");
    private static final FastStringTag TAG_TIPPED_ARROW = FastStringTag.valueOf("minecraft:tipped_arrow");
    private static final FastStringTag TAG_SPECTRAL_ARROW = FastStringTag.valueOf("minecraft:spectral_arrow");
    private static final FastIntTag TAG_ONE_INT = FastIntTag.valueOf(1);

    private static final String[] SIGN_TEXT_KEYS = {"Text1", "Text2", "Text3", "Text4"};
    private static final String[] SIGN_FILTERED_KEYS = {
            "FilteredText1", "FilteredText2", "FilteredText3", "FilteredText4"
    };

    // Entity IDs added after 2975: all (2975, 3700] AddNewChoices IDs plus post-3700 IDs.
    private static final Set<String> POST_2975_ENTITY_IDS = Set.of(
            // (2975, 3700] — 14 IDs from 9 entity AddNewChoices fixers
            "minecraft:frog",                 // V3078
            "minecraft:tadpole",              // V3078
            "minecraft:warden",               // V3081
            "minecraft:chest_boat",           // V3082
            "minecraft:allay",                // V3083
            "minecraft:camel",                // V3203
            "minecraft:item_display",         // V3325
            "minecraft:block_display",        // V3325
            "minecraft:text_display",         // V3325
            "minecraft:sniffer",              // V3326
            "minecraft:interaction",          // V3328
            "minecraft:breeze",               // V3689
            "minecraft:wind_charge",          // V3689
            "minecraft:breeze_wind_charge",   // V3689
            // (3700, 3839]
            "minecraft:armadillo",
            "minecraft:bogged",
            "minecraft:ominous_item_spawner",
            // Post-3839
            "minecraft:pale_oak_boat",
            "minecraft:pale_oak_chest_boat",
            "minecraft:creaking",
            "minecraft:creaking_transient",
            "minecraft:happy_ghast",
            "minecraft:copper_golem",
            "minecraft:mannequin",
            "minecraft:nautilus",
            "minecraft:zombie_nautilus",
            "minecraft:camel_husk",
            "minecraft:parched",
            "minecraft:sulfur_cube",
            "minecraft:poplar_boat",
            "minecraft:poplar_chest_boat",
            "minecraft:cushion",
            "minecraft:frostbite",
            "minecraft:ice_ball");

    // Block-entity IDs added after 2975: all (2975, 3700] AddNewChoices IDs plus post-3700 IDs.
    private static final Set<String> POST_2975_BLOCK_ENTITY_IDS = Set.of(
            // (2975, 3700] — 10 IDs from 9 block-entity AddNewChoices fixers (+ V3438 rename)
            "minecraft:sculk_catalyst",         // V3076
            "minecraft:sculk_shrieker",         // V3078
            "minecraft:hanging_sign",           // V3202
            "minecraft:chiseled_bookshelf",     // V3204
            "minecraft:decorated_pot",          // V3327
            "minecraft:suspicious_sand",        // V3327 (renamed in V3438)
            "minecraft:brushable_block",        // V3438
            "minecraft:calibrated_sculk_sensor", // V3438
            "minecraft:crafter",                // V3682
            "minecraft:trial_spawner",          // V3689
            // (3700, 3839]
            "minecraft:vault",
            // Post-3839
            "minecraft:creaking_heart",
            "minecraft:test_block",
            "minecraft:test_instance_block",
            "minecraft:copper_golem_statue",
            "minecraft:shelf",
            "minecraft:potent_sulfur");

    private static final Set<String> POTION_HOLDER_IDS = Set.of(
            "minecraft:potion",
            "minecraft:splash_potion",
            "minecraft:lingering_potion",
            "minecraft:tipped_arrow");

    // Exact 15-entry mapping from DataFixers "game_event_renames_3084".
    private static final Map<String, FastStringTag> GAME_EVENT_RENAMES_3084 = Map.ofEntries(
            Map.entry("minecraft:block_press", FastStringTag.valueOf("minecraft:block_activate")),
            Map.entry("minecraft:block_switch", FastStringTag.valueOf("minecraft:block_activate")),
            Map.entry("minecraft:block_unpress", FastStringTag.valueOf("minecraft:block_deactivate")),
            Map.entry("minecraft:block_unswitch", FastStringTag.valueOf("minecraft:block_deactivate")),
            Map.entry("minecraft:drinking_finish", FastStringTag.valueOf("minecraft:drink")),
            Map.entry("minecraft:elytra_free_fall", FastStringTag.valueOf("minecraft:elytra_glide")),
            Map.entry("minecraft:entity_damaged", FastStringTag.valueOf("minecraft:entity_damage")),
            Map.entry("minecraft:entity_dying", FastStringTag.valueOf("minecraft:entity_die")),
            Map.entry("minecraft:entity_killed", FastStringTag.valueOf("minecraft:entity_die")),
            Map.entry("minecraft:mob_interact", FastStringTag.valueOf("minecraft:entity_interact")),
            Map.entry("minecraft:ravager_roar", FastStringTag.valueOf("minecraft:entity_roar")),
            Map.entry("minecraft:ring_bell", FastStringTag.valueOf("minecraft:block_change")),
            Map.entry("minecraft:shulker_close", FastStringTag.valueOf("minecraft:container_close")),
            Map.entry("minecraft:shulker_open", FastStringTag.valueOf("minecraft:container_open")),
            Map.entry("minecraft:wolf_shaking", FastStringTag.valueOf("minecraft:entity_shake")));

    // Combined 3086 cat variant table with 3097 rename (british -> british_shorthair) applied.
    private static final FastStringTag[] CAT_VARIANT_TAGS = {
            TAG_TABBY,
            FastStringTag.valueOf("minecraft:black"),
            FastStringTag.valueOf("minecraft:red"),
            FastStringTag.valueOf("minecraft:siamese"),
            TAG_BRITISH_SHORTHAIR,
            FastStringTag.valueOf("minecraft:calico"),
            FastStringTag.valueOf("minecraft:persian"),
            FastStringTag.valueOf("minecraft:ragdoll"),
            FastStringTag.valueOf("minecraft:white"),
            FastStringTag.valueOf("minecraft:jellie"),
            FastStringTag.valueOf("minecraft:all_black")
    };

    // Exact 33-entry table from net.minecraft.util.datafix.fixes.MobEffectIdFix.ID_MAP (1..33).
    private static final FastStringTag[] MOB_EFFECT_TAGS = {
            null,
            FastStringTag.valueOf("minecraft:speed"),
            FastStringTag.valueOf("minecraft:slowness"),
            FastStringTag.valueOf("minecraft:haste"),
            FastStringTag.valueOf("minecraft:mining_fatigue"),
            FastStringTag.valueOf("minecraft:strength"),
            FastStringTag.valueOf("minecraft:instant_health"),
            FastStringTag.valueOf("minecraft:instant_damage"),
            FastStringTag.valueOf("minecraft:jump_boost"),
            FastStringTag.valueOf("minecraft:nausea"),
            FastStringTag.valueOf("minecraft:regeneration"),
            FastStringTag.valueOf("minecraft:resistance"),
            FastStringTag.valueOf("minecraft:fire_resistance"),
            FastStringTag.valueOf("minecraft:water_breathing"),
            FastStringTag.valueOf("minecraft:invisibility"),
            FastStringTag.valueOf("minecraft:blindness"),
            FastStringTag.valueOf("minecraft:night_vision"),
            FastStringTag.valueOf("minecraft:hunger"),
            FastStringTag.valueOf("minecraft:weakness"),
            FastStringTag.valueOf("minecraft:poison"),
            FastStringTag.valueOf("minecraft:wither"),
            FastStringTag.valueOf("minecraft:health_boost"),
            FastStringTag.valueOf("minecraft:absorption"),
            FastStringTag.valueOf("minecraft:saturation"),
            FastStringTag.valueOf("minecraft:glowing"),
            FastStringTag.valueOf("minecraft:levitation"),
            FastStringTag.valueOf("minecraft:luck"),
            FastStringTag.valueOf("minecraft:unluck"),
            FastStringTag.valueOf("minecraft:slow_falling"),
            FastStringTag.valueOf("minecraft:conduit_power"),
            FastStringTag.valueOf("minecraft:dolphins_grace"),
            FastStringTag.valueOf("minecraft:bad_omen"),
            FastStringTag.valueOf("minecraft:hero_of_the_village"),
            FastStringTag.valueOf("minecraft:darkness")
    };

    // Fused ItemRenameFix map for 3438 (4 pottery shards), 3447 (20 pottery shard->sherd), and 3692 (grass).
    private static final Map<String, FastStringTag> ITEM_RENAMES = Map.ofEntries(
            // 3438 chained through 3447
            Map.entry("minecraft:pottery_shard_archer", FastStringTag.valueOf("minecraft:archer_pottery_sherd")),
            Map.entry("minecraft:pottery_shard_prize", FastStringTag.valueOf("minecraft:prize_pottery_sherd")),
            Map.entry("minecraft:pottery_shard_arms_up", FastStringTag.valueOf("minecraft:arms_up_pottery_sherd")),
            Map.entry("minecraft:pottery_shard_skull", FastStringTag.valueOf("minecraft:skull_pottery_sherd")),
            // 3447
            Map.entry("minecraft:angler_pottery_shard", FastStringTag.valueOf("minecraft:angler_pottery_sherd")),
            Map.entry("minecraft:archer_pottery_shard", FastStringTag.valueOf("minecraft:archer_pottery_sherd")),
            Map.entry("minecraft:arms_up_pottery_shard", FastStringTag.valueOf("minecraft:arms_up_pottery_sherd")),
            Map.entry("minecraft:blade_pottery_shard", FastStringTag.valueOf("minecraft:blade_pottery_sherd")),
            Map.entry("minecraft:brewer_pottery_shard", FastStringTag.valueOf("minecraft:brewer_pottery_sherd")),
            Map.entry("minecraft:burn_pottery_shard", FastStringTag.valueOf("minecraft:burn_pottery_sherd")),
            Map.entry("minecraft:danger_pottery_shard", FastStringTag.valueOf("minecraft:danger_pottery_sherd")),
            Map.entry("minecraft:explorer_pottery_shard", FastStringTag.valueOf("minecraft:explorer_pottery_sherd")),
            Map.entry("minecraft:friend_pottery_shard", FastStringTag.valueOf("minecraft:friend_pottery_sherd")),
            Map.entry("minecraft:heart_pottery_shard", FastStringTag.valueOf("minecraft:heart_pottery_sherd")),
            Map.entry("minecraft:heartbreak_pottery_shard", FastStringTag.valueOf("minecraft:heartbreak_pottery_sherd")),
            Map.entry("minecraft:howl_pottery_shard", FastStringTag.valueOf("minecraft:howl_pottery_sherd")),
            Map.entry("minecraft:miner_pottery_shard", FastStringTag.valueOf("minecraft:miner_pottery_sherd")),
            Map.entry("minecraft:mourner_pottery_shard", FastStringTag.valueOf("minecraft:mourner_pottery_sherd")),
            Map.entry("minecraft:plenty_pottery_shard", FastStringTag.valueOf("minecraft:plenty_pottery_sherd")),
            Map.entry("minecraft:prize_pottery_shard", FastStringTag.valueOf("minecraft:prize_pottery_sherd")),
            Map.entry("minecraft:sheaf_pottery_shard", FastStringTag.valueOf("minecraft:sheaf_pottery_sherd")),
            Map.entry("minecraft:shelter_pottery_shard", FastStringTag.valueOf("minecraft:shelter_pottery_sherd")),
            Map.entry("minecraft:skull_pottery_shard", FastStringTag.valueOf("minecraft:skull_pottery_sherd")),
            Map.entry("minecraft:snort_pottery_shard", FastStringTag.valueOf("minecraft:snort_pottery_sherd")),
            // 3692
            Map.entry("minecraft:grass", TAG_SHORT_GRASS));

    private FastPath1_18_2() {
    }

    /**
     * Attempts to upgrade a {@code 1.18.2 (2975)} {@code CHUNK} directly to {@code 26.4.1 (5141)}
     * by applying {@code (2975, 3700]} fixes and chaining into
     * {@link FastPath1_20_4#tryUpgradeChunkTo5141(FastCompoundTag, String, boolean)}.
     *
     * @return upgraded tag at {@code DataVersion = 5141}, or {@code null} leaving {@code root}
     *         completely unmutated if any bailout condition triggers.
     */
    public static FastCompoundTag tryUpgradeChunkTo5141(
            FastCompoundTag root, String dimension, boolean eraseCache) {
        if (root == null) {
            return null;
        }
        if (root.containsKey("DataVersion") && root.getInt("DataVersion", -1) != SOURCE_VERSION) {
            return null;
        }
        if (!canFastPathChunk(root)) {
            return null;
        }

        // Isolate root and every container mutated in 2975 -> 3700 so any downstream bailout
        // in FastPath1_20_4 / FastPath1_20_6 leaves root completely unmutated.
        FastCompoundTag work = root.shallowCopy();

        // 3077 ChunkDeleteIgnoredLightDataFix + 3451 ChunkDeleteLightFix.
        work.remove("isLightOn");

        // 3108 BlendingDataRemoveFromNetherEndFix.
        if (!"minecraft:overworld".equals(dimension)) {
            work.remove("blending_data");
        }

        // 3450 RemapChunkStatusFix.
        upgradeChunkStatus(work, "Status");
        FastTag rawBzr = work.get("below_zero_retrogen");
        if (rawBzr instanceof FastCompoundTag bzr) {
            String mappedTarget = mapChunkStatus(bzr.get("target_status"));
            if (mappedTarget != null) {
                FastCompoundTag bzrCopy = bzr.shallowCopy();
                bzrCopy.putString("target_status", mappedTarget);
                work.put("below_zero_retrogen", bzrCopy);
            }
        }

        // 3077/3451 (BlockLight/SkyLight removal) + 3692 (grass -> short_grass in block_states.palette).
        FastTag rawSections = work.get("sections");
        if (rawSections instanceof FastListTag sections && !sections.isEmpty()) {
            FastListTag sectionsCopy = upgradeSectionsCow(sections);
            if (sectionsCopy != sections) {
                work.put("sections", sectionsCopy);
            }
        }

        // 3692 LegacyBlockRenameFix (BLOCK_NAME on block_ticks[].i).
        FastTag rawBlockTicks = work.get("block_ticks");
        if (rawBlockTicks instanceof FastListTag blockTicks && !blockTicks.isEmpty()) {
            FastListTag ticksCopy = upgradeBlockTicksCow(blockTicks);
            if (ticksCopy != blockTicks) {
                work.put("block_ticks", ticksCopy);
            }
        }

        FastTag rawEntities = work.get("entities");
        if (rawEntities instanceof FastListTag entities) {
            if (entities.isEmpty()) {
                FastListTag empty = entities.shallowCopy();
                empty.setEmptyElementType(FastTag.TAG_END);
                work.put("entities", empty);
            } else {
                FastListTag entitiesCopy = entities.copy();
                upgradeEntityTreeList(entitiesCopy);
                work.put("entities", entitiesCopy);
            }
        }

        FastTag rawBlockEntities = work.get("block_entities");
        if (rawBlockEntities instanceof FastListTag blockEntities) {
            if (blockEntities.isEmpty()) {
                FastListTag empty = blockEntities.shallowCopy();
                empty.setEmptyElementType(FastTag.TAG_END);
                work.put("block_entities", empty);
            } else {
                FastListTag beCopy = blockEntities.copy();
                int n = beCopy.size();
                for (int i = 0; i < n; i++) {
                    if (beCopy.get(i) instanceof FastCompoundTag be) {
                        upgradeBlockEntity(be);
                    }
                }
                work.put("block_entities", beCopy);
            }
        }

        work.putInt("DataVersion", BRIDGE_VERSION);
        return FastPath1_20_4.tryUpgradeChunkTo5141(work, dimension, eraseCache);
    }

    /**
     * Attempts to upgrade a {@code 1.18.2 (2975)} {@code ENTITY_CHUNK} directly to
     * {@code 26.4.1 (5141)} by applying {@code (2975, 3700]} fixes and chaining into
     * {@link FastPath1_20_4#tryUpgradeEntityChunkTo5141(FastCompoundTag, String)}.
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
        if (!canFastPathEntityChunk(root)) {
            return null;
        }

        FastCompoundTag work = root.shallowCopy();
        FastTag rawEntities = work.get("Entities");
        if (rawEntities instanceof FastListTag entities) {
            if (entities.isEmpty()) {
                FastListTag empty = entities.shallowCopy();
                empty.setEmptyElementType(FastTag.TAG_END);
                work.put("Entities", empty);
            } else {
                FastListTag entitiesCopy = entities.copy();
                upgradeEntityTreeList(entitiesCopy);
                work.put("Entities", entitiesCopy);
            }
        }

        work.putInt("DataVersion", BRIDGE_VERSION);
        return FastPath1_20_4.tryUpgradeEntityChunkTo5141(work, dimension);
    }

    // -------------------------------------------------------------------------
    // Zero-copy pre-scan (guarantees root stays unmutated on bailout)
    // -------------------------------------------------------------------------

    private static boolean canFastPathChunk(FastCompoundTag root) {
        FastTag rawSections = root.get("sections");
        if (rawSections != null) {
            if (!(rawSections instanceof FastListTag sections)) {
                return false;
            }
            if (!sections.isEmpty() && !scanSections(sections)) {
                return false;
            }
        }
        FastTag rawBlockTicks = root.get("block_ticks");
        if (rawBlockTicks != null && !(rawBlockTicks instanceof FastListTag)) {
            return false;
        }
        FastTag rawEntities = root.get("entities");
        if (rawEntities != null) {
            if (!(rawEntities instanceof FastListTag entities)) {
                return false;
            }
            if (!entities.isEmpty() && !scanEntityTreeList(entities)) {
                return false;
            }
        }
        FastTag rawBlockEntities = root.get("block_entities");
        if (rawBlockEntities != null) {
            if (!(rawBlockEntities instanceof FastListTag blockEntities)) {
                return false;
            }
            if (!blockEntities.isEmpty()) {
                int n = blockEntities.size();
                for (int i = 0; i < n; i++) {
                    if (blockEntities.get(i) instanceof FastCompoundTag be && !scanBlockEntity(be)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean canFastPathEntityChunk(FastCompoundTag root) {
        FastTag rawEntities = root.get("Entities");
        if (rawEntities == null) {
            return true;
        }
        if (!(rawEntities instanceof FastListTag entities)) {
            return false;
        }
        return entities.isEmpty() || scanEntityTreeList(entities);
    }

    private static boolean scanSections(FastListTag sections) {
        int n = sections.size();
        for (int i = 0; i < n; i++) {
            if (!(sections.get(i) instanceof FastCompoundTag sec)) {
                continue;
            }
            FastTag rawBs = sec.get("block_states");
            if (rawBs == null) {
                continue;
            }
            if (!(rawBs instanceof FastCompoundTag bs)) {
                return false;
            }
            FastTag rawPal = bs.get("palette");
            if (rawPal == null) {
                continue;
            }
            if (!(rawPal instanceof FastListTag pal)) {
                return false;
            }
            int m = pal.size();
            for (int j = 0; j < m; j++) {
                if (pal.get(j) instanceof FastCompoundTag entry) {
                    FastTag name = entry.get("Name");
                    if (name != null && !(name instanceof FastStringTag)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean scanEntityTreeList(FastListTag list) {
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastCompoundTag e && !scanEntityTree(e)) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanEntityTree(FastCompoundTag entity) {
        FastTag rawPassengers = entity.get("Passengers");
        if (rawPassengers != null) {
            if (!(rawPassengers instanceof FastListTag passengers)) {
                return false;
            }
            if (!passengers.isEmpty() && !scanEntityTreeList(passengers)) {
                return false;
            }
        }
        return scanEntity(entity);
    }

    private static boolean scanEntity(FastCompoundTag entity) {
        String rawId = entity.getString("id");
        if (rawId == null) {
            return false;
        }
        String id = ensureNamespaced(rawId);
        if (POST_2975_ENTITY_IDS.contains(id)) {
            return false;
        }

        // V1460 ENTITY_EQUIPMENT fields present on all entities (let FastPath1_20_4 decide acceptance).
        if (!scanItemListField(entity, "HandItems")
                || !scanItemListField(entity, "ArmorItems")
                || !scanItemField(entity, "body_armor_item")
                || !scanItemField(entity, "saddle")) {
            return false;
        }

        // 3322 EffectDurationFix + 3568 MobEffectIdFix on ActiveEffects / Effects / CustomPotionEffects.
        if (!scanMobEffectList(entity.get("ActiveEffects"), true)) {
            return false;
        }
        if (!scanMobEffectList(entity.get("Effects"), "minecraft:area_effect_cloud".equals(id))) {
            return false;
        }
        if (!scanMobEffectList(entity.get("CustomPotionEffects"), "minecraft:arrow".equals(id))) {
            return false;
        }

        return switch (id) {
            case "minecraft:cat" -> {
                FastTag catType = entity.get("CatType");
                yield catType == null || catType instanceof FastNumericTag;
            }
            case "minecraft:mooshroom" -> {
                FastTag effectId = entity.get("EffectId");
                if (effectId != null) {
                    if (!(effectId instanceof FastNumericTag n)) {
                        yield false;
                    }
                    int v = n.intValue();
                    if (v < 1 || v >= MOB_EFFECT_TAGS.length) {
                        yield false;
                    }
                }
                if (entity.containsKey("stew_effects")
                        && (effectId != null || entity.containsKey("EffectDuration"))) {
                    yield false;
                }
                yield true;
            }
            case "minecraft:arrow" -> {
                // 3685 FixProjectileStoredItem creates item; bail if pre-existing or Potion is non-string.
                if (entity.containsKey("item")) {
                    yield false;
                }
                FastTag potion = entity.get("Potion");
                if (potion != null && !(potion instanceof FastStringTag)) {
                    yield false;
                }
                yield scanBlockStateField(entity, "inBlockState");
            }
            case "minecraft:spectral_arrow" ->
                    !entity.containsKey("item") && scanBlockStateField(entity, "inBlockState");
            case "minecraft:trident" ->
                    // V1470 stored Trident (capital T) until V3685 switched to item; bail if present.
                    !entity.containsKey("Trident") && scanBlockStateField(entity, "inBlockState");
            case "minecraft:falling_block" -> {
                if (!scanBlockStateField(entity, "BlockState")) {
                    yield false;
                }
                FastTag te = entity.get("TileEntityData");
                yield te == null || (te instanceof FastCompoundTag c && scanBlockEntity(c));
            }
            case "minecraft:enderman" -> scanBlockStateField(entity, "carriedBlockState");
            case "minecraft:minecart", "minecraft:furnace_minecart", "minecraft:tnt_minecart",
                    "minecraft:command_block_minecart" ->
                    scanBlockStateField(entity, "DisplayState");
            case "minecraft:chest_minecart", "minecraft:hopper_minecart" ->
                    scanBlockStateField(entity, "DisplayState") && scanItemListField(entity, "Items");
            case "minecraft:spawner_minecart" ->
                    scanBlockStateField(entity, "DisplayState")
                            && scanSpawner(entity, "SpawnData", "SpawnPotentials");
            case "minecraft:villager", "minecraft:wandering_trader" ->
                    scanItemListField(entity, "Inventory") && scanOffers(entity.get("Offers"));
            case "minecraft:zombie_villager" -> scanOffers(entity.get("Offers"));
            case "minecraft:piglin", "minecraft:pillager" -> scanItemListField(entity, "Inventory");
            case "minecraft:donkey", "minecraft:mule" ->
                    scanItemListField(entity, "Items") && scanItemField(entity, "SaddleItem");
            case "minecraft:llama", "minecraft:trader_llama" ->
                    scanItemListField(entity, "Items")
                            && scanItemField(entity, "SaddleItem")
                            && scanItemField(entity, "DecorItem");
            case "minecraft:horse" ->
                    scanItemField(entity, "ArmorItem") && scanItemField(entity, "SaddleItem");
            case "minecraft:skeleton_horse", "minecraft:zombie_horse", "minecraft:pig",
                    "minecraft:strider" ->
                    scanItemField(entity, "SaddleItem");
            case "minecraft:firework_rocket" -> scanItemField(entity, "FireworksItem");
            case "minecraft:glow_item_frame", "minecraft:item_frame", "minecraft:item",
                    "minecraft:potion", "minecraft:lingering_potion", "minecraft:splash_potion" ->
                    scanItemField(entity, "Item");
            default -> true;
        };
    }

    private static boolean scanMobEffectList(FastTag raw, boolean checkIdAndHidden) {
        if (raw == null) {
            return true;
        }
        if (!(raw instanceof FastListTag list)) {
            return false;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            FastTag el = list.get(i);
            if (!(el instanceof FastCompoundTag effect)) {
                return false;
            }
            if (effect.containsKey("FactorCalculationData")) {
                return false;
            }
            if (checkIdAndHidden && !scanMobEffectInstance3568(effect)) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanMobEffectInstance3568(FastCompoundTag effect) {
        FastTag rawId = effect.get("Id");
        if (rawId != null) {
            if (!(rawId instanceof FastNumericTag n)) {
                return false;
            }
            int id = n.intValue();
            if (id < 1 || id >= MOB_EFFECT_TAGS.length) {
                return false;
            }
        }
        FastTag hidden = effect.get("HiddenEffect");
        if (hidden != null) {
            if (!(hidden instanceof FastCompoundTag hc)) {
                return false;
            }
            if (!scanMobEffectInstance3568(hc)) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanBlockStateField(FastCompoundTag owner, String key) {
        FastTag raw = owner.get(key);
        if (raw == null) {
            return true;
        }
        if (!(raw instanceof FastCompoundTag state)) {
            return false;
        }
        FastTag name = state.get("Name");
        return name == null || name instanceof FastStringTag;
    }

    private static boolean scanOffers(FastTag rawOffers) {
        if (rawOffers == null) {
            return true;
        }
        if (!(rawOffers instanceof FastCompoundTag offers)) {
            return false;
        }
        FastTag rawRecipes = offers.get("Recipes");
        if (rawRecipes == null) {
            return true;
        }
        if (!(rawRecipes instanceof FastListTag recipes)) {
            return false;
        }
        int n = recipes.size();
        for (int i = 0; i < n; i++) {
            if (recipes.get(i) instanceof FastCompoundTag t) {
                if (!scanItemField(t, "buy") || !scanItemField(t, "buyB") || !scanItemField(t, "sell")) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean scanSpawner(FastCompoundTag owner, String sdKey, String spKey) {
        FastTag rawSd = owner.get(sdKey);
        if (rawSd != null) {
            if (!(rawSd instanceof FastCompoundTag sd)) {
                return false;
            }
            FastTag rawEnt = sd.get("entity");
            if (rawEnt != null && (!(rawEnt instanceof FastCompoundTag ent) || !scanEntityTree(ent))) {
                return false;
            }
        }
        FastTag rawSp = owner.get(spKey);
        if (rawSp != null) {
            if (!(rawSp instanceof FastListTag sp)) {
                return false;
            }
            int n = sp.size();
            for (int i = 0; i < n; i++) {
                if (sp.get(i) instanceof FastCompoundTag p) {
                    FastTag rawData = p.get("data");
                    if (rawData != null) {
                        if (!(rawData instanceof FastCompoundTag data)) {
                            return false;
                        }
                        FastTag rawEnt = data.get("entity");
                        if (rawEnt != null && (!(rawEnt instanceof FastCompoundTag ent) || !scanEntityTree(ent))) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static boolean scanBlockEntity(FastCompoundTag be) {
        if (be.containsKey("components")) {
            return false;
        }
        String rawId = be.getString("id");
        if (rawId == null) {
            return true;
        }
        String id = ensureNamespaced(rawId);
        if (POST_2975_BLOCK_ENTITY_IDS.contains(id)) {
            return false;
        }
        return switch (id) {
            case "minecraft:sign" -> scanSignBlockEntity(be);
            case "minecraft:sculk_sensor" -> scanSculkSensor(be);
            case "minecraft:piston" -> scanBlockStateField(be, "blockState");
            case "minecraft:jigsaw" -> {
                FastTag fs = be.get("final_state");
                yield fs == null || fs instanceof FastStringTag;
            }
            case "minecraft:barrel", "minecraft:blast_furnace", "minecraft:brewing_stand",
                    "minecraft:campfire", "minecraft:chest", "minecraft:dispenser",
                    "minecraft:dropper", "minecraft:furnace", "minecraft:hopper",
                    "minecraft:shulker_box", "minecraft:smoker", "minecraft:trapped_chest" ->
                    scanItemListField(be, "Items");
            case "minecraft:beehive" -> scanBees(be.get("Bees"));
            case "minecraft:jukebox" -> scanItemField(be, "RecordItem");
            case "minecraft:lectern" -> scanItemField(be, "Book");
            case "minecraft:mob_spawner" -> scanSpawner(be, "SpawnData", "SpawnPotentials");
            default -> true;
        };
    }

    private static boolean scanSignBlockEntity(FastCompoundTag be) {
        if (be.containsKey("front_text") || be.containsKey("back_text")) {
            return false;
        }
        for (String key : SIGN_TEXT_KEYS) {
            FastTag val = be.get(key);
            if (val != null && (!(val instanceof FastStringTag s) || !canHandleJsonTextString(s.value()))) {
                return false;
            }
        }
        for (String key : SIGN_FILTERED_KEYS) {
            FastTag val = be.get(key);
            if (val != null && !(val instanceof FastStringTag)) {
                return false;
            }
        }
        FastTag color = be.get("Color");
        if (color != null && !(color instanceof FastStringTag)) {
            return false;
        }
        FastTag glowing = be.get("GlowingText");
        return glowing == null || glowing instanceof FastNumericTag;
    }

    private static boolean scanSculkSensor(FastCompoundTag be) {
        FastTag rawListener = be.get("listener");
        if (rawListener == null) {
            return true;
        }
        if (!(rawListener instanceof FastCompoundTag listener)) {
            return false;
        }
        FastTag rawEvent = listener.get("event");
        if (rawEvent == null) {
            return true;
        }
        if (!(rawEvent instanceof FastCompoundTag event)) {
            return false;
        }
        FastTag ge = event.get("game_event");
        return ge == null || ge instanceof FastStringTag;
    }

    private static boolean scanBees(FastTag rawBees) {
        if (rawBees == null) {
            return true;
        }
        if (!(rawBees instanceof FastListTag bees)) {
            return false;
        }
        int n = bees.size();
        for (int i = 0; i < n; i++) {
            if (!(bees.get(i) instanceof FastCompoundTag b)) {
                return false;
            }
            FastTag rawEd = b.get("EntityData");
            if (rawEd != null && (!(rawEd instanceof FastCompoundTag ed) || !scanEntityTree(ed))) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanItemListField(FastCompoundTag owner, String key) {
        FastTag raw = owner.get(key);
        if (raw == null) {
            return true;
        }
        if (!(raw instanceof FastListTag list)) {
            return false;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            FastTag el = list.get(i);
            if (!(el instanceof FastCompoundTag it) || !scanItem(it)) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanItemField(FastCompoundTag owner, String key) {
        FastTag raw = owner.get(key);
        if (raw == null) {
            return true;
        }
        return raw instanceof FastCompoundTag it && scanItem(it);
    }

    private static boolean scanItem(FastCompoundTag item) {
        if (item.isEmpty()) {
            return true;
        }
        if (item.containsKey("components")) {
            return false;
        }
        String rawId = item.getString("id");
        FastTag countTag = item.get("Count");
        if (rawId == null || !(countTag instanceof FastNumericTag)) {
            return false;
        }
        String id = ensureNamespaced(rawId);
        // 3097 FilteredBooksFix + 3818.5 written_book_content.
        if ("minecraft:written_book".equals(id)) {
            return false;
        }
        FastTag rawTag = item.get("tag");
        if (rawTag == null) {
            return true;
        }
        if (!(rawTag instanceof FastCompoundTag tag)) {
            return false;
        }
        // 3094 GoatHornIdFix always emits instrument when tag is present (which FastPath1_20_4 bails on).
        if ("minecraft:goat_horn".equals(id)) {
            return false;
        }
        if (tag.isEmpty()) {
            return true;
        }
        // 3209 ItemStackSpawnEggFix (pig_spawn_egg) + downstream FastPath1_20_4 EntityTag bailout.
        if (tag.containsKey("EntityTag")) {
            return false;
        }
        if ("minecraft:writable_book".equals(id) && tag.containsKey("pages")) {
            return false;
        }
        // 3568 MobEffectIdFix suspicious_stew -> effects (downstream FastPath1_20_4 bails on effects).
        if ("minecraft:suspicious_stew".equals(id)
                && (tag.containsKey("Effects") || tag.containsKey("effects"))) {
            return false;
        }
        if (POTION_HOLDER_IDS.contains(id)) {
            return scanMobEffectList(tag.get("CustomPotionEffects"), true);
        }
        return true;
    }

    // Mirrors FastPath1_20_4 / FastPath1_20_6 so converted sign lines never fail downstream text scans.
    private static boolean canHandleJsonTextString(String raw) {
        if (raw.isEmpty()) {
            return true;
        }
        int start = 0;
        int end = raw.length();
        while (start < end && raw.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && raw.charAt(end - 1) <= ' ') {
            end--;
        }
        if (start == end) {
            return true;
        }
        char first = raw.charAt(start);
        if (first == '"' && end - start >= 2 && raw.charAt(end - 1) == '"') {
            return isPlainNoEscapeRange(raw, start + 1, end - 1);
        }
        if (first == '{') {
            return isSimpleTextObject(raw, start, end);
        }
        if (first == '[' || first == '\'' || first == '-' || (first >= '0' && first <= '9')) {
            return false;
        }
        if (raw.indexOf('"') >= 0 || raw.indexOf('\'') >= 0 || raw.indexOf('\\') >= 0
                || raw.indexOf(':') >= 0 || raw.indexOf('{') >= 0 || raw.indexOf('[') >= 0) {
            return false;
        }
        String trimmed = (start == 0 && end == raw.length()) ? raw : raw.substring(start, end);
        return !"true".equalsIgnoreCase(trimmed)
                && !"false".equalsIgnoreCase(trimmed)
                && !"null".equalsIgnoreCase(trimmed);
    }

    private static boolean isPlainNoEscapeRange(String s, int from, int to) {
        for (int i = from; i < to; i++) {
            char ch = s.charAt(i);
            if (ch == '"' || ch == '\\' || ch < ' ') {
                return false;
            }
        }
        return true;
    }

    private static boolean isSimpleTextObject(String s, int start, int end) {
        final String prefix = "{\"text\":\"";
        final String suffix = "\"}";
        if (end - start < prefix.length() + suffix.length()) {
            return false;
        }
        if (!s.regionMatches(start, prefix, 0, prefix.length())
                || !s.regionMatches(end - suffix.length(), suffix, 0, suffix.length())) {
            return false;
        }
        return isPlainNoEscapeRange(s, start + prefix.length(), end - suffix.length());
    }

    // -------------------------------------------------------------------------
    // Chunk-level upgrades: 3077, 3108, 3450, 3451, 3692
    // -------------------------------------------------------------------------

    private static void upgradeChunkStatus(FastCompoundTag owner, String key) {
        String mapped = mapChunkStatus(owner.get(key));
        if (mapped != null) {
            owner.putString(key, mapped);
        }
    }

    private static String mapChunkStatus(FastTag rawStatus) {
        if (!(rawStatus instanceof FastStringTag s)) {
            return null;
        }
        String raw = s.value();
        String ns = ensureNamespaced(raw);
        String mapped = switch (ns) {
            case "minecraft:liquid_carvers" -> "minecraft:carvers";
            case "minecraft:heightmaps" -> "minecraft:spawn";
            default -> ns;
        };
        return mapped.equals(raw) ? null : mapped;
    }

    private static FastListTag upgradeSectionsCow(FastListTag sections) {
        FastListTag sectionsCopy = sections;
        int n = sections.size();
        for (int i = 0; i < n; i++) {
            if (!(sections.get(i) instanceof FastCompoundTag sec)) {
                continue;
            }
            boolean dropBlockLight = sec.containsKey("BlockLight");
            boolean dropSkyLight = sec.containsKey("SkyLight");
            FastListTag pal = null;
            int grassIdx = -1;
            FastTag rawBs = sec.get("block_states");
            if (rawBs instanceof FastCompoundTag bs && bs.get("palette") instanceof FastListTag p) {
                pal = p;
                int m = pal.size();
                for (int j = 0; j < m; j++) {
                    if (pal.get(j) instanceof FastCompoundTag entry) {
                        String rawName = entry.getString("Name");
                        if (rawName != null && "minecraft:grass".equals(ensureNamespaced(rawName))) {
                            grassIdx = j;
                            break;
                        }
                    }
                }
            }
            if (!dropBlockLight && !dropSkyLight && grassIdx < 0) {
                continue;
            }
            if (sectionsCopy == sections) {
                sectionsCopy = sections.shallowCopy();
            }
            FastCompoundTag secCopy = sec.shallowCopy();
            if (dropBlockLight) {
                secCopy.remove("BlockLight");
            }
            if (dropSkyLight) {
                secCopy.remove("SkyLight");
            }
            if (grassIdx >= 0 && rawBs instanceof FastCompoundTag bs) {
                FastCompoundTag bsCopy = bs.shallowCopy();
                FastListTag palCopy = pal.shallowCopy();
                int m = palCopy.size();
                for (int j = grassIdx; j < m; j++) {
                    if (palCopy.get(j) instanceof FastCompoundTag entry) {
                        String rawName = entry.getString("Name");
                        if (rawName != null && "minecraft:grass".equals(ensureNamespaced(rawName))) {
                            FastCompoundTag entryCopy = entry.shallowCopy();
                            entryCopy.put("Name", TAG_SHORT_GRASS);
                            palCopy.set(j, entryCopy);
                        }
                    }
                }
                bsCopy.put("palette", palCopy);
                secCopy.put("block_states", bsCopy);
            }
            sectionsCopy.set(i, secCopy);
        }
        return sectionsCopy;
    }

    private static FastListTag upgradeBlockTicksCow(FastListTag blockTicks) {
        FastListTag ticksCopy = blockTicks;
        int n = blockTicks.size();
        for (int i = 0; i < n; i++) {
            if (!(blockTicks.get(i) instanceof FastCompoundTag tick)) {
                continue;
            }
            String rawI = tick.getString("i");
            if (rawI == null) {
                continue;
            }
            String ns = ensureNamespaced(rawI);
            boolean isGrass = "minecraft:grass".equals(ns);
            if (!isGrass && ns.equals(rawI)) {
                continue;
            }
            if (ticksCopy == blockTicks) {
                ticksCopy = blockTicks.shallowCopy();
            }
            FastCompoundTag tickCopy = tick.shallowCopy();
            tickCopy.put("i", isGrass ? TAG_SHORT_GRASS : FastStringTag.valueOf(ns));
            ticksCopy.set(i, tickCopy);
        }
        return ticksCopy;
    }

    // -------------------------------------------------------------------------
    // Entity upgrade 2975 -> 3700
    // -------------------------------------------------------------------------

    private static void upgradeEntityTreeList(FastListTag list) {
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastCompoundTag e) {
                upgradeEntityTree(e);
            }
        }
    }

    private static void upgradeEntityTree(FastCompoundTag entity) {
        FastListTag passengers = entity.getList("Passengers");
        if (passengers != null && !passengers.isEmpty()) {
            upgradeEntityTreeList(passengers);
        }
        upgradeEntity(entity);
    }

    private static void upgradeEntity(FastCompoundTag entity) {
        String rawId = entity.getString("id");
        String id = rawId == null ? "" : ensureNamespaced(rawId);
        if (rawId != null && !id.equals(rawId)) {
            entity.putString("id", id);
        }

        // V1460 ENTITY_EQUIPMENT fields present on all entities.
        upgradeItemList(entity.getList("HandItems"));
        upgradeItemList(entity.getList("ArmorItems"));
        upgradeItemField(entity, "body_armor_item");
        upgradeItemField(entity, "saddle");

        // 3568 MobEffectIdFix (ActiveEffects -> active_effects on all entities).
        upgradeMobEffectListField(entity, "ActiveEffects", "active_effects");

        // 3322 EffectDurationFix empty-list normalization on non-converted Effects/CustomPotionEffects.
        if (!"minecraft:area_effect_cloud".equals(id)) {
            FastListTag effects = entity.getList("Effects");
            if (effects != null) {
                setEmptyEndIfEmpty(effects);
            }
        }
        if (!"minecraft:arrow".equals(id)) {
            FastListTag customEffects = entity.getList("CustomPotionEffects");
            if (customEffects != null) {
                setEmptyEndIfEmpty(customEffects);
            }
        }

        switch (id) {
            case "minecraft:cat" -> {
                // 3086 EntityVariantFix (keeps CatType, sets variant) + 3097 VariantRenameFix.
                if (entity.get("CatType") instanceof FastNumericTag n) {
                    int idx = n.intValue();
                    FastStringTag mapped = (idx >= 0 && idx < CAT_VARIANT_TAGS.length)
                            ? CAT_VARIANT_TAGS[idx]
                            : TAG_TABBY;
                    entity.put("variant", mapped);
                }
                if ("minecraft:british".equals(entity.getString("variant"))) {
                    entity.put("variant", TAG_BRITISH_SHORTHAIR);
                }
            }
            case "minecraft:painting" -> {
                // 3090 EntityPaintingFieldsRenameFix.
                renameField(entity, "Motive", "variant");
                renameField(entity, "Facing", "facing");
            }
            case "minecraft:goat" -> {
                // 3093 EntityGoatMissingStateFix.
                entity.put("HasLeftHorn", FastByteTag.ONE);
                entity.put("HasRightHorn", FastByteTag.ONE);
            }
            case "minecraft:mooshroom" -> {
                // 3568 MobEffectIdFix.fixMooshroomTag.
                FastTag rawEffId = entity.remove("EffectId");
                FastTag rawEffDur = entity.remove("EffectDuration");
                if (rawEffId != null || rawEffDur != null) {
                    FastCompoundTag stew = new FastCompoundTag(2);
                    if (rawEffId instanceof FastNumericTag n) {
                        int effId = n.intValue();
                        if (effId >= 1 && effId < MOB_EFFECT_TAGS.length) {
                            stew.put("id", MOB_EFFECT_TAGS[effId]);
                        }
                    }
                    if (rawEffDur != null) {
                        stew.put("duration", rawEffDur);
                    }
                    if (!stew.isEmpty()) {
                        FastListTag list = new FastListTag(1, FastTag.TAG_COMPOUND);
                        list.add(stew);
                        entity.put("stew_effects", list);
                    }
                }
            }
            case "minecraft:area_effect_cloud" ->
                    // 3568 MobEffectIdFix.
                    upgradeMobEffectListField(entity, "Effects", "effects");
            case "minecraft:arrow" -> {
                // 3568 MobEffectIdFix.
                upgradeMobEffectListField(entity, "CustomPotionEffects", "custom_potion_effects");
                // 3685 FixProjectileStoredItem (exact equals("minecraft:empty") matching DFU).
                String potion = entity.getString("Potion");
                FastStringTag arrowItemId = (potion == null || "minecraft:empty".equals(potion))
                        ? TAG_ARROW
                        : TAG_TIPPED_ARROW;
                entity.put("item", createProjectileItem(arrowItemId));
                // 3692 LegacyBlockRenameFix.
                fixBlockStateField(entity, "inBlockState");
            }
            case "minecraft:spectral_arrow" -> {
                // 3685 FixProjectileStoredItem.
                entity.put("item", createProjectileItem(TAG_SPECTRAL_ARROW));
                // 3692 LegacyBlockRenameFix.
                fixBlockStateField(entity, "inBlockState");
            }
            case "minecraft:trident" -> fixBlockStateField(entity, "inBlockState");
            case "minecraft:tnt" -> {
                // 3683 PrimedTntBlockStateFixer (sets block_state, copies Fuse -> fuse keeping Fuse).
                FastCompoundTag blockState = new FastCompoundTag(1);
                blockState.put("Name", TAG_TNT);
                entity.put("block_state", blockState);
                FastTag fuse = entity.get("Fuse");
                if (fuse != null) {
                    entity.put("fuse", fuse);
                }
            }
            case "minecraft:falling_block" -> {
                fixBlockStateField(entity, "BlockState");
                FastCompoundTag te = entity.getCompound("TileEntityData");
                if (te != null) {
                    upgradeBlockEntity(te);
                }
            }
            case "minecraft:enderman" -> fixBlockStateField(entity, "carriedBlockState");
            case "minecraft:minecart", "minecraft:furnace_minecart", "minecraft:tnt_minecart",
                    "minecraft:command_block_minecart" ->
                    fixBlockStateField(entity, "DisplayState");
            case "minecraft:chest_minecart", "minecraft:hopper_minecart" -> {
                fixBlockStateField(entity, "DisplayState");
                upgradeItemList(entity.getList("Items"));
            }
            case "minecraft:spawner_minecart" -> {
                fixBlockStateField(entity, "DisplayState");
                upgradeSpawner(entity, "SpawnData", "SpawnPotentials");
            }
            case "minecraft:villager", "minecraft:wandering_trader" -> {
                upgradeItemList(entity.getList("Inventory"));
                upgradeOffers(entity.getCompound("Offers"));
            }
            case "minecraft:zombie_villager" -> upgradeOffers(entity.getCompound("Offers"));
            case "minecraft:piglin", "minecraft:pillager" -> upgradeItemList(entity.getList("Inventory"));
            case "minecraft:donkey", "minecraft:mule" -> {
                upgradeItemList(entity.getList("Items"));
                upgradeItemField(entity, "SaddleItem");
            }
            case "minecraft:llama", "minecraft:trader_llama" -> {
                upgradeItemList(entity.getList("Items"));
                upgradeItemField(entity, "SaddleItem");
                upgradeItemField(entity, "DecorItem");
            }
            case "minecraft:horse" -> {
                upgradeItemField(entity, "ArmorItem");
                upgradeItemField(entity, "SaddleItem");
            }
            case "minecraft:skeleton_horse", "minecraft:zombie_horse", "minecraft:pig",
                    "minecraft:strider" ->
                    upgradeItemField(entity, "SaddleItem");
            case "minecraft:firework_rocket" -> upgradeItemField(entity, "FireworksItem");
            case "minecraft:glow_item_frame", "minecraft:item_frame", "minecraft:item",
                    "minecraft:potion", "minecraft:lingering_potion", "minecraft:splash_potion" ->
                    upgradeItemField(entity, "Item");
            default -> {
            }
        }
    }

    private static FastCompoundTag createProjectileItem(FastStringTag itemId) {
        FastCompoundTag item = new FastCompoundTag(2);
        item.put("id", itemId);
        item.put("Count", TAG_ONE_INT);
        return item;
    }

    private static void fixBlockStateField(FastCompoundTag owner, String key) {
        FastCompoundTag state = owner.getCompound(key);
        if (state == null) {
            return;
        }
        String rawName = state.getString("Name");
        if (rawName != null && "minecraft:grass".equals(ensureNamespaced(rawName))) {
            state.put("Name", TAG_SHORT_GRASS);
        }
    }

    private static void upgradeMobEffectListField(
            FastCompoundTag owner, String oldKey, String newKey) {
        FastTag raw = owner.remove(oldKey);
        if (!(raw instanceof FastListTag list)) {
            return;
        }
        if (list.isEmpty()) {
            list.setEmptyElementType(FastTag.TAG_END);
        } else {
            int n = list.size();
            for (int i = 0; i < n; i++) {
                if (list.get(i) instanceof FastCompoundTag effect) {
                    upgradeMobEffectInstance(effect);
                }
            }
        }
        owner.put(newKey, list);
    }

    private static void upgradeMobEffectInstance(FastCompoundTag effect) {
        FastTag rawId = effect.remove("Id");
        if (rawId instanceof FastNumericTag n) {
            int id = n.intValue();
            if (id >= 1 && id < MOB_EFFECT_TAGS.length) {
                effect.put("id", MOB_EFFECT_TAGS[id]);
            }
        }
        renameField(effect, "Ambient", "ambient");
        renameField(effect, "Amplifier", "amplifier");
        renameField(effect, "Duration", "duration");
        renameField(effect, "ShowParticles", "show_particles");
        renameField(effect, "ShowIcon", "show_icon");
        FastTag hidden = effect.remove("HiddenEffect");
        if (hidden instanceof FastCompoundTag hiddenCompound) {
            upgradeMobEffectInstance(hiddenCompound);
            effect.put("hidden_effect", hiddenCompound);
        }
    }

    private static void upgradeOffers(FastCompoundTag offers) {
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
                upgradeItemField(trade, "buy");
                upgradeItemField(trade, "buyB");
                upgradeItemField(trade, "sell");
            }
        }
    }

    private static void upgradeSpawner(FastCompoundTag owner, String sdKey, String spKey) {
        FastCompoundTag sd = owner.getCompound(sdKey);
        if (sd != null) {
            FastCompoundTag ent = sd.getCompound("entity");
            if (ent != null) {
                upgradeEntityTree(ent);
            }
        }
        FastListTag sp = owner.getList(spKey);
        if (sp != null && !sp.isEmpty()) {
            int n = sp.size();
            for (int i = 0; i < n; i++) {
                if (sp.get(i) instanceof FastCompoundTag p) {
                    FastCompoundTag data = p.getCompound("data");
                    if (data != null) {
                        FastCompoundTag ent = data.getCompound("entity");
                        if (ent != null) {
                            upgradeEntityTree(ent);
                        }
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Block entity upgrade 2975 -> 3700
    // -------------------------------------------------------------------------

    private static void upgradeBlockEntity(FastCompoundTag be) {
        String rawId = be.getString("id");
        if (rawId == null) {
            return;
        }
        String id = ensureNamespaced(rawId);
        if (!id.equals(rawId)) {
            be.putString("id", id);
        }

        switch (id) {
            case "minecraft:sign" -> upgradeSignBlockEntity(be);
            case "minecraft:beacon" -> {
                // 3568 MobEffectIdFix.
                upgradeBeaconEffectField(be, "Primary", "primary_effect");
                upgradeBeaconEffectField(be, "Secondary", "secondary_effect");
            }
            case "minecraft:sculk_sensor" -> {
                // 3084 game_event_renames_3084.
                FastCompoundTag listener = be.getCompound("listener");
                if (listener != null) {
                    FastCompoundTag event = listener.getCompound("event");
                    if (event != null) {
                        String rawGe = event.getString("game_event");
                        if (rawGe != null) {
                            String ns = ensureNamespaced(rawGe);
                            FastStringTag mapped = GAME_EVENT_RENAMES_3084.get(ns);
                            if (mapped != null) {
                                event.put("game_event", mapped);
                            } else if (!ns.equals(rawGe)) {
                                event.putString("game_event", ns);
                            }
                        }
                    }
                }
            }
            case "minecraft:piston" -> fixBlockStateField(be, "blockState");
            case "minecraft:jigsaw" -> {
                String fs = be.getString("final_state");
                if (fs != null) {
                    String fixed = fixFlatBlockState(fs);
                    if (!fixed.equals(fs)) {
                        be.putString("final_state", fixed);
                    }
                }
            }
            case "minecraft:barrel", "minecraft:blast_furnace", "minecraft:brewing_stand",
                    "minecraft:campfire", "minecraft:chest", "minecraft:dispenser",
                    "minecraft:dropper", "minecraft:furnace", "minecraft:hopper",
                    "minecraft:shulker_box", "minecraft:smoker", "minecraft:trapped_chest" ->
                    upgradeItemList(be.getList("Items"));
            case "minecraft:beehive" -> {
                FastListTag bees = be.getList("Bees");
                if (bees != null && !bees.isEmpty()) {
                    int n = bees.size();
                    for (int i = 0; i < n; i++) {
                        if (bees.get(i) instanceof FastCompoundTag bee) {
                            FastCompoundTag ed = bee.getCompound("EntityData");
                            if (ed != null) {
                                upgradeEntityTree(ed);
                            }
                        }
                    }
                }
            }
            case "minecraft:jukebox" -> upgradeItemField(be, "RecordItem");
            case "minecraft:lectern" -> upgradeItemField(be, "Book");
            case "minecraft:mob_spawner" -> upgradeSpawner(be, "SpawnData", "SpawnPotentials");
            default -> {
            }
        }
    }

    // Fused 3097 FilteredSignsFix + 3439 BlockEntitySignDoubleSidedEditableTextFix + 3564 DropInvalidSignDataFix.
    private static void upgradeSignBlockEntity(FastCompoundTag be) {
        FastListTag frontMessages = new FastListTag(4, FastTag.TAG_STRING);
        for (String key : SIGN_TEXT_KEYS) {
            FastTag val = be.remove(key);
            frontMessages.add(val != null ? val : TAG_EMPTY_TEXT_COMPONENT);
        }
        for (String key : SIGN_FILTERED_KEYS) {
            be.remove(key);
        }
        FastTag color = be.remove("Color");
        FastTag glowing = be.remove("GlowingText");

        FastCompoundTag frontText = new FastCompoundTag(3);
        frontText.put("messages", frontMessages);
        frontText.put("color", color != null ? color : TAG_BLACK);
        frontText.put("has_glowing_text", glowing != null ? glowing : FastByteTag.ZERO);

        FastListTag backMessages = new FastListTag(4, FastTag.TAG_STRING);
        backMessages.add(TAG_EMPTY_TEXT_COMPONENT);
        backMessages.add(TAG_EMPTY_TEXT_COMPONENT);
        backMessages.add(TAG_EMPTY_TEXT_COMPONENT);
        backMessages.add(TAG_EMPTY_TEXT_COMPONENT);

        FastCompoundTag backText = new FastCompoundTag(3);
        backText.put("messages", backMessages);
        backText.put("color", TAG_BLACK);
        backText.put("has_glowing_text", FastByteTag.ZERO);

        be.put("front_text", frontText);
        be.put("back_text", backText);
        be.put("is_waxed", FastByteTag.ZERO);
    }

    private static void upgradeBeaconEffectField(
            FastCompoundTag be, String oldKey, String newKey) {
        FastTag raw = be.remove(oldKey);
        if (raw instanceof FastNumericTag n) {
            int id = n.intValue();
            if (id >= 1 && id < MOB_EFFECT_TAGS.length) {
                be.put(newKey, MOB_EFFECT_TAGS[id]);
            }
        }
    }

    private static String fixFlatBlockState(String raw) {
        int bracket = raw.indexOf('[');
        int brace = raw.indexOf('{');
        int end = raw.length();
        if (bracket > 0) {
            end = bracket;
        }
        if (brace > 0) {
            end = Math.min(end, brace);
        }
        String name = raw.substring(0, end);
        if ("minecraft:grass".equals(ensureNamespaced(name))) {
            return "minecraft:short_grass" + raw.substring(end);
        }
        return raw;
    }

    // -------------------------------------------------------------------------
    // Item upgrades: 3097, 3322, 3438, 3447, 3568, 3692
    // -------------------------------------------------------------------------

    private static void upgradeItemList(FastListTag list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastCompoundTag item) {
                upgradeItem(item);
            }
        }
    }

    private static void upgradeItemField(FastCompoundTag owner, String key) {
        FastCompoundTag item = owner.getCompound(key);
        if (item != null) {
            upgradeItem(item);
        }
    }

    private static void upgradeItem(FastCompoundTag item) {
        if (item.isEmpty()) {
            return;
        }
        String rawId = item.getString("id");
        if (rawId == null) {
            return;
        }
        String id = ensureNamespaced(rawId);
        FastStringTag renamed = ITEM_RENAMES.get(id);
        if (renamed != null) {
            item.put("id", renamed);
            id = renamed.value();
        } else if (!id.equals(rawId)) {
            item.putString("id", id);
        }

        FastCompoundTag tag = item.getCompound("tag");
        if (tag == null || tag.isEmpty()) {
            return;
        }
        if ("minecraft:writable_book".equals(id)) {
            // 3097 FilteredBooksFix (pages/written_book already bailed).
            tag.remove("filtered_title");
            tag.remove("filtered_pages");
        } else if (POTION_HOLDER_IDS.contains(id)) {
            // 3568 MobEffectIdFix (3322 FactorCalculationData already bailed).
            upgradeMobEffectListField(tag, "CustomPotionEffects", "custom_potion_effects");
        }
    }
}
