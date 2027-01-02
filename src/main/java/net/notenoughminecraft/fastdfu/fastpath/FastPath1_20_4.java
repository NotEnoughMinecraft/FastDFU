package net.notenoughminecraft.fastdfu.fastpath;

import static net.notenoughminecraft.fastdfu.fastpath.FastPathCommon.ALL_EQUIP_SLOTS;
import static net.notenoughminecraft.fastdfu.fastpath.FastPathCommon.ensureNamespaced;
import static net.notenoughminecraft.fastdfu.fastpath.FastPathCommon.renameField;
import static net.notenoughminecraft.fastdfu.fastpath.FastPathCommon.setEmptyEndIfEmpty;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import net.notenoughminecraft.fastdfu.nbt.FastByteTag;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastDoubleTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntArrayTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastNumericTag;
import net.notenoughminecraft.fastdfu.nbt.FastStringTag;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Phase 1 hybrid direct upgrader for Minecraft Java Edition {@code 1.20.4 (3700) -> 1.20.6 (3839)},
 * chaining directly into {@link FastPath1_20_6} to reach {@code 26.4.1 (5141)}.
 *
 * <p>Performs a zero-copy, zero-allocation pre-scan before touching any data, then isolates only
 * {@code root} plus {@code entities}/{@code Entities} and {@code block_entities} before mutating so
 * that any bailout (from this class or downstream {@link FastPath1_20_6}) leaves {@code root}
 * completely unmutated.
 *
 * <p>Contains zero {@code net.minecraft.*}, {@code com.mojang.*}, or Log4j2 references.
 */
public final class FastPath1_20_4 {
    public static final int SOURCE_VERSION = 3700;
    public static final int BRIDGE_VERSION = 3839;
    public static final int TARGET_VERSION = 5141;

    private static final FastStringTag TAG_TURTLE_SCUTE = FastStringTag.valueOf("minecraft:turtle_scute");
    private static final FastStringTag TAG_GENERIC_JUMP_STRENGTH =
            FastStringTag.valueOf("minecraft:generic.jump_strength");
    private static final FastStringTag TAG_OP_ADD_VALUE = FastStringTag.valueOf("add_value");
    private static final FastStringTag TAG_OP_ADD_MULT_BASE = FastStringTag.valueOf("add_multiplied_base");
    private static final FastStringTag TAG_OP_ADD_MULT_TOTAL = FastStringTag.valueOf("add_multiplied_total");
    private static final FastStringTag TAG_EMPTY_STRING = FastStringTag.valueOf("");
    private static final FastDoubleTag TAG_ZERO_DOUBLE = FastDoubleTag.valueOf(0.0d);
    private static final FastDoubleTag TAG_WOLF_MAX_HEALTH = FastDoubleTag.valueOf(40.0d);

    // Entity/block-entity IDs added after 3700 (both (3700, 3839] AddNewChoices and post-3839 IDs).
    private static final Set<String> POST_3700_ENTITY_IDS = Set.of(
            // (3700, 3839]
            "minecraft:armadillo",
            "minecraft:bogged",
            "minecraft:ominous_item_spawner",
            // Post-3839 (mirroring FastPath1_20_6.POST_3839_ENTITY_IDS)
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

    private static final Set<String> POST_3700_BLOCK_ENTITY_IDS = Set.of(
            // (3700, 3839]
            "minecraft:vault",
            // Post-3839 (mirroring FastPath1_20_6.POST_3839_BLOCK_ENTITY_IDS)
            "minecraft:creaking_heart",
            "minecraft:test_block",
            "minecraft:test_instance_block",
            "minecraft:copper_golem_statue",
            "minecraft:shelf",
            "minecraft:potent_sulfur");

    private static final Set<String> PATROLLING_MOBS = Set.of(
            "minecraft:witch",
            "minecraft:ravager",
            "minecraft:pillager",
            "minecraft:illusioner",
            "minecraft:evoker",
            "minecraft:vindicator");

    private static final Set<String> CHESTED_HORSES = Set.of(
            "minecraft:llama",
            "minecraft:trader_llama",
            "minecraft:mule",
            "minecraft:donkey");

    private static final Set<String> POTION_HOLDER_IDS = Set.of(
            "minecraft:potion",
            "minecraft:splash_potion",
            "minecraft:lingering_potion",
            "minecraft:tipped_arrow");

    private static final Set<String> BUCKETED_MOB_IDS = Set.of(
            "minecraft:pufferfish_bucket",
            "minecraft:salmon_bucket",
            "minecraft:cod_bucket",
            "minecraft:tropical_fish_bucket",
            "minecraft:axolotl_bucket",
            "minecraft:tadpole_bucket");

    private static final String[] BUCKETED_MOB_TAGS = {
            "NoAI", "Silent", "NoGravity", "Glowing", "Invulnerable",
            "Health", "Age", "Variant", "HuntingCooldown", "BucketVariantTag"
    };

    private static final String[] TRIAL_SPAWNER_CONFIG_KEYS = {
            "spawn_range",
            "total_mobs",
            "simultaneous_mobs",
            "total_mobs_added_per_player",
            "simultaneous_mobs_added_per_player",
            "ticks_between_spawn",
            "spawn_potentials",
            "loot_tables_to_eject",
            "items_to_drop_when_ominous"
    };

    private static final Set<String> PARAMETERIZED_PARTICLES = Set.of(
            "minecraft:item",
            "minecraft:block",
            "minecraft:block_marker",
            "minecraft:falling_dust",
            "minecraft:dust_pillar",
            "minecraft:dust",
            "minecraft:dust_color_transition",
            "minecraft:sculk_charge",
            "minecraft:vibration",
            "minecraft:shriek");

    private static final String[] GLOBAL_BAILOUT_ITEM_TAGS = {
            "BlockStateTag",
            "EntityTag",
            "BlockEntityTag",
            "display",
            "CanDestroy",
            "CanPlaceOn",
            "Trim"
    };

    private static final String[] DYE_COLOR_NAMES = {
            "white", "orange", "magenta", "light_blue",
            "yellow", "lime", "pink", "gray",
            "light_gray", "cyan", "purple", "blue",
            "brown", "green", "red", "black"
    };

    // Exact 41-entry mapping from net.minecraft.util.datafix.fixes.BannerPatternFormatFix.PATTERN_ID_MAP.
    private static final Map<String, String> BANNER_PATTERN_ID_MAP = Map.ofEntries(
            Map.entry("b", "minecraft:base"),
            Map.entry("bl", "minecraft:square_bottom_left"),
            Map.entry("br", "minecraft:square_bottom_right"),
            Map.entry("tl", "minecraft:square_top_left"),
            Map.entry("tr", "minecraft:square_top_right"),
            Map.entry("bs", "minecraft:stripe_bottom"),
            Map.entry("ts", "minecraft:stripe_top"),
            Map.entry("ls", "minecraft:stripe_left"),
            Map.entry("rs", "minecraft:stripe_right"),
            Map.entry("cs", "minecraft:stripe_center"),
            Map.entry("ms", "minecraft:stripe_middle"),
            Map.entry("drs", "minecraft:stripe_downright"),
            Map.entry("dls", "minecraft:stripe_downleft"),
            Map.entry("ss", "minecraft:small_stripes"),
            Map.entry("cr", "minecraft:cross"),
            Map.entry("sc", "minecraft:straight_cross"),
            Map.entry("bt", "minecraft:triangle_bottom"),
            Map.entry("tt", "minecraft:triangle_top"),
            Map.entry("bts", "minecraft:triangles_bottom"),
            Map.entry("tts", "minecraft:triangles_top"),
            Map.entry("ld", "minecraft:diagonal_left"),
            Map.entry("rd", "minecraft:diagonal_up_right"),
            Map.entry("lud", "minecraft:diagonal_up_left"),
            Map.entry("rud", "minecraft:diagonal_right"),
            Map.entry("mc", "minecraft:circle"),
            Map.entry("mr", "minecraft:rhombus"),
            Map.entry("vh", "minecraft:half_vertical"),
            Map.entry("hh", "minecraft:half_horizontal"),
            Map.entry("vhr", "minecraft:half_vertical_right"),
            Map.entry("hhb", "minecraft:half_horizontal_bottom"),
            Map.entry("bo", "minecraft:border"),
            Map.entry("cbo", "minecraft:curly_border"),
            Map.entry("gra", "minecraft:gradient"),
            Map.entry("gru", "minecraft:gradient_up"),
            Map.entry("bri", "minecraft:bricks"),
            Map.entry("glb", "minecraft:globe"),
            Map.entry("cre", "minecraft:creeper"),
            Map.entry("sku", "minecraft:skull"),
            Map.entry("flo", "minecraft:flower"),
            Map.entry("moj", "minecraft:mojang"),
            Map.entry("pig", "minecraft:piglin"));

    private FastPath1_20_4() {
    }

    /**
     * Attempts to upgrade a {@code 1.20.4 (3700)} {@code CHUNK} directly to {@code 26.4.1 (5141)}
     * by applying {@code (3700, 3839]} fixes and chaining into
     * {@link FastPath1_20_6#tryUpgradeChunkTo5141(FastCompoundTag, int, String, boolean)}.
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

        // Isolate root and the two containers touched in 3700 -> 3839 (sections/ticks are untouched
        // here, and FastPath1_20_6 only mutates sections after its own pre-scan succeeds).
        FastCompoundTag work = root.shallowCopy();
        EquipRestoreLog equipLog = null;

        FastTag rawEntities = work.get("entities");
        if (rawEntities instanceof FastListTag entities) {
            if (entities.isEmpty()) {
                FastListTag empty = entities.shallowCopy();
                empty.setEmptyElementType(FastTag.TAG_END);
                work.put("entities", empty);
            } else {
                equipLog = new EquipRestoreLog();
                FastListTag entitiesCopy = entities.copy();
                upgradeEntityTreeList(entitiesCopy, equipLog);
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
                if (equipLog == null) {
                    equipLog = new EquipRestoreLog();
                }
                FastListTag beCopy = blockEntities.copy();
                int n = beCopy.size();
                for (int i = 0; i < n; i++) {
                    if (beCopy.get(i) instanceof FastCompoundTag be) {
                        upgradeBlockEntity(be, equipLog);
                    }
                }
                work.put("block_entities", beCopy);
            }
        }

        work.putInt("DataVersion", BRIDGE_VERSION);
        FastCompoundTag out = FastPath1_20_6.tryUpgradeChunkTo5141(work, BRIDGE_VERSION, dimension, eraseCache);
        if (out != null && equipLog != null) {
            equipLog.restoreAll();
        }
        return out;
    }

    /**
     * Attempts to upgrade a {@code 1.20.4 (3700)} {@code ENTITY_CHUNK} directly to
     * {@code 26.4.1 (5141)} by applying {@code (3700, 3839]} fixes and chaining into
     * {@link FastPath1_20_6#tryUpgradeEntityChunkTo5141(FastCompoundTag, int)}.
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
        EquipRestoreLog equipLog = null;
        FastTag rawEntities = work.get("Entities");
        if (rawEntities instanceof FastListTag entities) {
            if (entities.isEmpty()) {
                FastListTag empty = entities.shallowCopy();
                empty.setEmptyElementType(FastTag.TAG_END);
                work.put("Entities", empty);
            } else {
                equipLog = new EquipRestoreLog();
                FastListTag entitiesCopy = entities.copy();
                upgradeEntityTreeList(entitiesCopy, equipLog);
                work.put("Entities", entitiesCopy);
            }
        }

        work.putInt("DataVersion", BRIDGE_VERSION);
        FastCompoundTag out = FastPath1_20_6.tryUpgradeEntityChunkTo5141(work, BRIDGE_VERSION);
        if (out != null && equipLog != null) {
            equipLog.restoreAll();
        }
        return out;
    }

    private record SavedEquipField(FastCompoundTag entity, String key, FastTag rawCopy) {
    }

    private static final class EquipRestoreLog {
        private ArrayList<SavedEquipField> entries;

        void save(FastCompoundTag entity, String key, FastTag rawCopy) {
            if (entries == null) {
                entries = new ArrayList<>(4);
            }
            entries.add(new SavedEquipField(entity, key, rawCopy));
        }

        void restoreAll() {
            if (entries == null) {
                return;
            }
            int n = entries.size();
            for (int i = 0; i < n; i++) {
                SavedEquipField e = entries.get(i);
                e.entity.put(e.key, e.rawCopy);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Zero-copy pre-scan (guarantees root stays unmutated on bailout)
    // -------------------------------------------------------------------------

    private static boolean canFastPathChunk(FastCompoundTag root) {
        FastTag rawEntities = root.get("entities");
        if (rawEntities != null) {
            if (!(rawEntities instanceof FastListTag entities)) {
                return false;
            }
            if (!entities.isEmpty() && !scanEntityTreeList(entities, true)) {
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
        return entities.isEmpty() || scanEntityTreeList(entities, true);
    }

    private static boolean scanEntityTreeList(FastListTag list, boolean allowLegacyEquip) {
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastCompoundTag e && !scanEntityTree(e, allowLegacyEquip)) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanEntityTree(FastCompoundTag entity, boolean allowLegacyEquip) {
        FastTag rawPassengers = entity.get("Passengers");
        if (rawPassengers != null) {
            if (!(rawPassengers instanceof FastListTag passengers)) {
                return false;
            }
            if (!passengers.isEmpty() && !scanEntityTreeList(passengers, allowLegacyEquip)) {
                return false;
            }
        }
        return scanEntity(entity, allowLegacyEquip);
    }

    private static boolean scanEntity(FastCompoundTag entity, boolean allowLegacyEquip) {
        if (!scanTextComponent(entity.get("CustomName"))) {
            return false;
        }

        // Keep 3808 ArmorItem/DecorItem and 4300 SaddleItem bailed out.
        if (hasNonEmptyCompoundField(entity, "ArmorItem")
                || hasNonEmptyCompoundField(entity, "DecorItem")
                || hasNonEmptyCompoundField(entity, "SaddleItem")) {
            return false;
        }

        // V4301 EquipmentFormatFix: HandItems, ArmorItems, body_armor_item, saddle are saved raw
        // in EquipRestoreLog, upgraded into equipment via FastPath1_20_6, then restored verbatim.
        boolean hasLegacyEquip = hasNonEmptyItemList(entity, "HandItems")
                || hasNonEmptyItemList(entity, "ArmorItems")
                || hasNonEmptyCompoundField(entity, "body_armor_item")
                || hasNonEmptyCompoundField(entity, "saddle");
        if (hasLegacyEquip) {
            if (!allowLegacyEquip || entity.containsKey("equipment")) {
                return false;
            }
            // Guard against 4300 SaddleEquipmentSlotFix overwriting a pre-existing saddle field.
            if (entity.containsKey("saddle") && entity.getBoolean("Saddle", false)) {
                return false;
            }
        }
        if (!scanItemListField(entity, "HandItems")
                || !scanItemListField(entity, "ArmorItems")
                || !scanItemField(entity, "body_armor_item")
                || !scanItemField(entity, "saddle")) {
            return false;
        }

        FastTag rawEq = entity.get("equipment");
        if (rawEq != null) {
            if (!(rawEq instanceof FastCompoundTag eq)) {
                return false;
            }
            for (String slot : ALL_EQUIP_SLOTS) {
                if (!scanItemField(eq, slot)) {
                    return false;
                }
            }
        }

        String rawId = entity.getString("id");
        if (rawId == null) {
            return false;
        }
        String id = ensureNamespaced(rawId);
        if (POST_3700_ENTITY_IDS.contains(id)) {
            return false;
        }

        // 3808.0/1/2 HorseBodyArmorItemFix: bail out even if ArmorItem/DecorItem is an empty {}.
        if ("minecraft:horse".equals(id) && entity.containsKey("ArmorItem")) {
            return false;
        }
        if (("minecraft:llama".equals(id) || "minecraft:trader_llama".equals(id))
                && entity.containsKey("DecorItem")) {
            return false;
        }

        // 3812 / 3814 Attributes list check.
        FastTag rawAttrs = entity.get("Attributes");
        if (rawAttrs != null && !(rawAttrs instanceof FastListTag)) {
            return false;
        }

        return switch (id) {
            case "minecraft:villager", "minecraft:wandering_trader" ->
                    scanItemListField(entity, "Inventory") && scanOffers(entity.get("Offers"));
            case "minecraft:zombie_villager" -> scanOffers(entity.get("Offers"));
            case "minecraft:arrow" -> {
                FastTag itemTag = entity.get("item");
                if (itemTag != null && !(itemTag instanceof FastCompoundTag)) {
                    yield false;
                }
                boolean movesPotion = entity.containsKey("Potion")
                        || entity.containsKey("custom_potion_effects")
                        || entity.containsKey("Color");
                if (itemTag instanceof FastCompoundTag it) {
                    if (movesPotion) {
                        if (it.isEmpty()) {
                            yield false;
                        }
                        FastTag nestedTag = it.get("tag");
                        if (nestedTag != null && !(nestedTag instanceof FastCompoundTag)) {
                            yield false;
                        }
                    }
                    if (!scanItem(it)) {
                        yield false;
                    }
                }
                yield scanItemField(entity, "weapon");
            }
            case "minecraft:spectral_arrow" ->
                    scanItemField(entity, "item") && scanItemField(entity, "weapon");
            case "minecraft:trident" -> scanItemField(entity, "item");
            case "minecraft:falling_block" -> {
                FastTag te = entity.get("TileEntityData");
                yield te == null || (te instanceof FastCompoundTag c && scanBlockEntity(c));
            }
            case "minecraft:chest_minecart", "minecraft:hopper_minecart", "minecraft:chest_boat",
                    "minecraft:donkey", "minecraft:llama", "minecraft:mule", "minecraft:trader_llama" ->
                    scanItemListField(entity, "Items");
            case "minecraft:spawner_minecart" -> scanSpawner(entity, "SpawnData", "SpawnPotentials", true, true);
            case "minecraft:command_block_minecart" -> scanTextComponent(entity.get("LastOutput"));
            case "minecraft:allay", "minecraft:piglin", "minecraft:pillager" ->
                    scanItemListField(entity, "Inventory");
            case "minecraft:firework_rocket" -> scanItemField(entity, "FireworksItem");
            case "minecraft:glow_item_frame", "minecraft:item_frame", "minecraft:item",
                    "minecraft:potion", "minecraft:lingering_potion", "minecraft:splash_potion" ->
                    scanItemField(entity, "Item");
            case "minecraft:item_display" -> scanItemField(entity, "item");
            case "minecraft:text_display" -> scanTextComponent(entity.get("text"));
            case "minecraft:area_effect_cloud" -> scanParticleField(entity.get("Particle"));
            default -> true;
        };
    }

    private static boolean hasNonEmptyItemList(FastCompoundTag entity, String key) {
        FastTag raw = entity.get(key);
        if (raw == null) {
            return false;
        }
        if (!(raw instanceof FastListTag list)) {
            return true;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            FastTag el = list.get(i);
            if (!(el instanceof FastCompoundTag c) || !c.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNonEmptyCompoundField(FastCompoundTag entity, String key) {
        FastTag raw = entity.get(key);
        if (raw == null) {
            return false;
        }
        return !(raw instanceof FastCompoundTag c) || !c.isEmpty();
    }

    private static boolean scanParticleField(FastTag particle) {
        if (particle == null) {
            return true;
        }
        if (!(particle instanceof FastStringTag s)) {
            return false;
        }
        String raw = s.value();
        if (raw.indexOf(' ') >= 0 || raw.indexOf('{') >= 0 || raw.indexOf('[') >= 0) {
            return false;
        }
        String id = ensureNamespaced(raw);
        return !PARAMETERIZED_PARTICLES.contains(id);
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

    private static boolean scanSpawner(
            FastCompoundTag owner,
            String sdKey,
            String spKey,
            boolean allowLegacyEquipSd,
            boolean allowLegacyEquipSp) {
        FastTag rawSd = owner.get(sdKey);
        if (rawSd != null) {
            if (!(rawSd instanceof FastCompoundTag sd)) {
                return false;
            }
            FastTag rawEnt = sd.get("entity");
            if (rawEnt != null && (!(rawEnt instanceof FastCompoundTag ent) || !scanEntityTree(ent, allowLegacyEquipSd))) {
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
                        if (rawEnt != null && (!(rawEnt instanceof FastCompoundTag ent) || !scanEntityTree(ent, allowLegacyEquipSp))) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static boolean scanBlockEntity(FastCompoundTag be) {
        // Pre-3818 block entities never carry data components; bail out if unexpectedly present.
        if (be.containsKey("components")) {
            return false;
        }
        if (!scanTextComponent(be.get("CustomName"))
                || !scanTextComponent(be.get("custom_name"))
                || !scanTextComponent(be.get("LastOutput"))) {
            return false;
        }
        String rawId = be.getString("id");
        if (rawId == null) {
            return true;
        }
        String id = ensureNamespaced(rawId);
        if (POST_3700_BLOCK_ENTITY_IDS.contains(id)) {
            return false;
        }
        return switch (id) {
            case "minecraft:banner" -> scanBannerBlockEntity(be);
            case "minecraft:skull" -> !be.containsKey("SkullOwner") && !be.containsKey("ExtraType");
            case "minecraft:trial_spawner" -> {
                if (be.containsKey("normal_config") || be.containsKey("ominous_config")) {
                    yield false;
                }
                // 3825 moves lowercase spawn_potentials inside normal_config, which FastPath1_20_6 skips.
                yield scanSpawner(be, "spawn_data", "spawn_potentials", true, false)
                        && scanSpawner(be, "SpawnData", "SpawnPotentials", true, true);
            }
            case "minecraft:sign", "minecraft:hanging_sign" ->
                    scanSignSide(be.get("front_text")) && scanSignSide(be.get("back_text"));
            case "minecraft:barrel", "minecraft:blast_furnace", "minecraft:brewing_stand",
                    "minecraft:campfire", "minecraft:chest", "minecraft:chiseled_bookshelf",
                    "minecraft:crafter", "minecraft:dispenser", "minecraft:dropper",
                    "minecraft:furnace", "minecraft:hopper", "minecraft:shulker_box",
                    "minecraft:smoker", "minecraft:trapped_chest" ->
                    scanItemListField(be, "Items");
            case "minecraft:beehive" ->
                    scanBees(be.get("Bees"), "EntityData") && scanBees(be.get("bees"), "entity_data");
            case "minecraft:brushable_block", "minecraft:decorated_pot" -> scanItemField(be, "item");
            case "minecraft:jukebox" -> scanItemField(be, "RecordItem");
            case "minecraft:lectern" -> scanItemField(be, "Book");
            case "minecraft:mob_spawner" -> scanSpawner(be, "SpawnData", "SpawnPotentials", true, true);
            default -> true;
        };
    }

    private static boolean scanBannerBlockEntity(FastCompoundTag be) {
        // 3825 BannerEntityCustomNameToOverrideComponentFix: bail out if CustomName is present.
        if (be.containsKey("CustomName")) {
            return false;
        }
        FastTag rawPatterns = be.get("Patterns");
        if (rawPatterns == null) {
            return true;
        }
        if (!(rawPatterns instanceof FastListTag patterns)) {
            return false;
        }
        int n = patterns.size();
        for (int i = 0; i < n; i++) {
            if (!(patterns.get(i) instanceof FastCompoundTag)) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanSignSide(FastTag rawSide) {
        if (rawSide == null) {
            return true;
        }
        if (!(rawSide instanceof FastCompoundTag side)) {
            return false;
        }
        return scanTextList(side.get("messages")) && scanTextList(side.get("filtered_messages"));
    }

    private static boolean scanBees(FastTag rawBees, String entityKey) {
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
            FastTag rawEd = b.get(entityKey);
            if (rawEd != null && (!(rawEd instanceof FastCompoundTag ed) || !scanEntityTree(ed, true))) {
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
            // Malformed non-empty item stack: bail out to match exact DFU ordering across 3803/3814/3818.5.
            return false;
        }
        String id = ensureNamespaced(rawId);
        // 3818.5 fixWrittenBook always emits minecraft:written_book_content even with empty/null tag.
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
        if (tag.isEmpty()) {
            return true;
        }

        // HideFlags must be absent or numeric 0 in Phase 1.
        FastTag hideFlags = tag.get("HideFlags");
        if (hideFlags != null && (!(hideFlags instanceof FastNumericTag n) || n.intValue() != 0)) {
            return false;
        }

        FastTag unbreakable = tag.get("Unbreakable");
        if (unbreakable != null && !(unbreakable instanceof FastNumericTag)) {
            return false;
        }

        for (String key : GLOBAL_BAILOUT_ITEM_TAGS) {
            if (tag.containsKey(key)) {
                return false;
            }
        }

        if (!scanCompoundListTag(tag.get("Enchantments"))) {
            return false;
        }
        FastTag storedEnch = tag.get("StoredEnchantments");
        if (storedEnch != null && !scanCompoundListTag(storedEnch)) {
            return false;
        }
        FastTag attrMods = tag.get("AttributeModifiers");
        if (attrMods != null) {
            if (!(attrMods instanceof FastListTag list)) {
                return false;
            }
            int n = list.size();
            for (int i = 0; i < n; i++) {
                if (!(list.get(i) instanceof FastCompoundTag mod)) {
                    return false;
                }
                FastTag op = mod.get("Operation");
                if (op != null && !(op instanceof FastNumericTag)) {
                    return false;
                }
            }
        }

        if (POTION_HOLDER_IDS.contains(id)) {
            FastTag potion = tag.get("Potion");
            if (potion != null && !(potion instanceof FastStringTag)) {
                return false;
            }
        }

        if (BUCKETED_MOB_IDS.contains(id)) {
            for (String key : BUCKETED_MOB_TAGS) {
                if (tag.containsKey(key)) {
                    return false;
                }
            }
        }

        return switch (id) {
            case "minecraft:crossbow" ->
                    !tag.containsKey("Charged") && !tag.containsKey("ChargedProjectiles");
            case "minecraft:bundle" -> !tag.containsKey("Items");
            case "minecraft:filled_map" -> !tag.containsKey("Decorations");
            case "minecraft:writable_book" ->
                    !tag.containsKey("pages") && !tag.containsKey("filtered_pages");
            case "minecraft:suspicious_stew" -> !tag.containsKey("effects");
            case "minecraft:debug_stick" -> !tag.containsKey("DebugProperty");
            case "minecraft:goat_horn" -> !tag.containsKey("instrument");
            case "minecraft:knowledge_book" -> !tag.containsKey("Recipes");
            case "minecraft:compass" ->
                    !tag.containsKey("LodestonePos")
                            && !tag.containsKey("LodestoneDimension")
                            && !tag.containsKey("LodestoneTracked");
            case "minecraft:firework_rocket" -> !tag.containsKey("Fireworks");
            case "minecraft:firework_star" -> !tag.containsKey("Explosion");
            case "minecraft:player_head" -> !tag.containsKey("SkullOwner");
            default -> true;
        };
    }

    private static boolean scanCompoundListTag(FastTag raw) {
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

    private static boolean scanTextList(FastTag rawList) {
        if (rawList == null) {
            return true;
        }
        if (!(rawList instanceof FastListTag list) || list.isEmpty()) {
            return rawList instanceof FastListTag;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (!scanTextComponent(list.get(i))) {
                return false;
            }
        }
        return true;
    }

    // Mirrors FastPath1_20_6.scanTextComponent so FastPath1_20_6 never rejects our output.
    private static boolean scanTextComponent(FastTag tag) {
        if (tag == null) {
            return true;
        }
        return tag instanceof FastStringTag s && canHandleJsonTextString(s.value());
    }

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
    // Entity upgrade 3700 -> 3839
    // -------------------------------------------------------------------------

    private static void upgradeEntityTreeList(FastListTag list, EquipRestoreLog equipLog) {
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastCompoundTag e) {
                upgradeEntityTree(e, equipLog);
            }
        }
    }

    private static void upgradeEntityTree(FastCompoundTag entity, EquipRestoreLog equipLog) {
        FastListTag passengers = entity.getList("Passengers");
        if (passengers != null && !passengers.isEmpty()) {
            upgradeEntityTreeList(passengers, equipLog);
        }
        upgradeEntity(entity, equipLog);
    }

    private static void upgradeEntity(FastCompoundTag entity, EquipRestoreLog equipLog) {
        String rawId = entity.getString("id");
        String id = rawId == null ? "" : ensureNamespaced(rawId);
        if (rawId != null && !id.equals(rawId)) {
            entity.putString("id", id);
        }

        // 3812 FixWolfHealth (must run before 3814; names match either way).
        if ("minecraft:wolf".equals(id)) {
            fixWolfHealth3812(entity);
        }

        // 3813 BlockPosFormatAndRenamesFix (entity fields + Leash for all mobs).
        fixBlockPosField(entity, "Leash", "leash");
        if ("minecraft:bee".equals(id)) {
            fixBlockPosField(entity, "HivePos", "hive_pos");
            fixBlockPosField(entity, "FlowerPos", "flower_pos");
        } else if ("minecraft:end_crystal".equals(id)) {
            fixBlockPosField(entity, "BeamTarget", "beam_target");
        } else if ("minecraft:wandering_trader".equals(id)) {
            fixBlockPosField(entity, "WanderTarget", "wander_target");
        } else if (PATROLLING_MOBS.contains(id)) {
            fixBlockPosField(entity, "PatrolTarget", "patrol_target");
        }

        // 3814 AttributesRenameLegacy (entity Attributes[].Name).
        fixEntityAttributeNames3814(entity.getList("Attributes"));

        // 3809 ChestedHorsesInventoryZeroIndexingFix (runs before 3818.5).
        if (CHESTED_HORSES.contains(id)) {
            fixChestedHorseSlots3809(entity.getList("Items"));
        }

        // 3818.2 TippedArrowPotionToItemFix (must run before 3818.5 upgrades item).
        if ("minecraft:arrow".equals(id)) {
            fixTippedArrowPotion3818_2(entity);
        }

        // 3818.4 ParticleUnflatteningFix + 3818.6 AreaEffectCloudPotionFix.
        if ("minecraft:area_effect_cloud".equals(id)) {
            fixAreaEffectCloud3818(entity);
        }

        // V4301 EquipmentFormatFix: snapshot raw 3700 ENTITY_EQUIPMENT fields before upgrading
        // them to 3839 for FastPath1_20_6.fixEquipment43010; restored verbatim after 5141 finishes.
        if (hasNonEmptyItemList(entity, "HandItems")) {
            FastListTag hand = entity.getList("HandItems");
            equipLog.save(entity, "HandItems", hand.copy());
            upgradeItemList(hand);
        }
        if (hasNonEmptyItemList(entity, "ArmorItems")) {
            FastListTag armor = entity.getList("ArmorItems");
            equipLog.save(entity, "ArmorItems", armor.copy());
            upgradeItemList(armor);
        }
        if (hasNonEmptyCompoundField(entity, "body_armor_item")) {
            FastCompoundTag body = entity.getCompound("body_armor_item");
            equipLog.save(entity, "body_armor_item", body.copy());
            upgradeItem(body);
        }
        if (hasNonEmptyCompoundField(entity, "saddle")) {
            FastCompoundTag saddle = entity.getCompound("saddle");
            equipLog.save(entity, "saddle", saddle.copy());
            upgradeItem(saddle);
        }

        FastCompoundTag eq = entity.getCompound("equipment");
        if (eq != null) {
            for (String slot : ALL_EQUIP_SLOTS) {
                upgradeItemField(eq, slot);
            }
        }

        switch (id) {
            case "minecraft:villager", "minecraft:wandering_trader" -> {
                upgradeItemList(entity.getList("Inventory"));
                upgradeOffers(entity.getCompound("Offers"));
            }
            case "minecraft:zombie_villager" -> upgradeOffers(entity.getCompound("Offers"));
            case "minecraft:arrow", "minecraft:spectral_arrow" -> {
                upgradeItemField(entity, "item");
                upgradeItemField(entity, "weapon");
            }
            case "minecraft:trident", "minecraft:item_display" -> upgradeItemField(entity, "item");
            case "minecraft:falling_block" -> {
                FastCompoundTag te = entity.getCompound("TileEntityData");
                if (te != null) {
                    upgradeBlockEntity(te, equipLog);
                }
            }
            case "minecraft:chest_minecart", "minecraft:hopper_minecart", "minecraft:chest_boat",
                    "minecraft:donkey", "minecraft:llama", "minecraft:mule", "minecraft:trader_llama" ->
                    upgradeItemList(entity.getList("Items"));
            case "minecraft:spawner_minecart" -> upgradeSpawner(entity, "SpawnData", "SpawnPotentials", equipLog);
            case "minecraft:allay", "minecraft:piglin", "minecraft:pillager" ->
                    upgradeItemList(entity.getList("Inventory"));
            case "minecraft:firework_rocket" -> upgradeItemField(entity, "FireworksItem");
            case "minecraft:glow_item_frame", "minecraft:item_frame", "minecraft:item",
                    "minecraft:potion", "minecraft:lingering_potion", "minecraft:splash_potion" ->
                    upgradeItemField(entity, "Item");
            default -> {
            }
        }
    }

    private static void fixWolfHealth3812(FastCompoundTag entity) {
        FastListTag attrs = entity.getList("Attributes");
        if (attrs == null || attrs.isEmpty()) {
            return;
        }
        boolean matched = false;
        int n = attrs.size();
        for (int i = 0; i < n; i++) {
            if (attrs.get(i) instanceof FastCompoundTag attr) {
                String name = attr.getString("Name");
                if (name != null && "minecraft:generic.max_health".equals(ensureNamespaced(name))) {
                    FastTag baseTag = attr.get("Base");
                    if (baseTag instanceof FastNumericTag num && num.doubleValue() == 20.0d) {
                        attr.put("Base", TAG_WOLF_MAX_HEALTH);
                        matched = true;
                    }
                }
            }
        }
        if (matched && entity.containsKey("Health")) {
            float health = entity.get("Health") instanceof FastNumericTag num ? num.floatValue() : 0.0f;
            entity.putFloat("Health", health * 2.0f);
        }
    }

    private static void fixEntityAttributeNames3814(FastListTag attrs) {
        if (attrs == null || attrs.isEmpty()) {
            return;
        }
        int n = attrs.size();
        for (int i = 0; i < n; i++) {
            if (attrs.get(i) instanceof FastCompoundTag attr) {
                String name = attr.getString("Name");
                if (name != null && "minecraft:horse.jump_strength".equals(ensureNamespaced(name))) {
                    attr.put("Name", TAG_GENERIC_JUMP_STRENGTH);
                }
            }
        }
    }

    private static void fixChestedHorseSlots3809(FastListTag items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        int n = items.size();
        for (int i = 0; i < n; i++) {
            if (items.get(i) instanceof FastCompoundTag item && item.containsKey("Slot")) {
                int slot = item.get("Slot") instanceof FastNumericTag num ? num.intValue() : 2;
                item.put("Slot", FastByteTag.valueOf((byte) (slot - 2)));
            }
        }
    }

    private static void fixBlockPosField(FastCompoundTag owner, String oldKey, String newKey) {
        FastTag raw = owner.remove(oldKey);
        if (raw == null) {
            return;
        }
        if (raw instanceof FastCompoundTag pos
                && pos.get("X") instanceof FastNumericTag x
                && pos.get("Y") instanceof FastNumericTag y
                && pos.get("Z") instanceof FastNumericTag z) {
            owner.put(newKey, FastIntArrayTag.of(new int[]{x.intValue(), y.intValue(), z.intValue()}));
        } else {
            owner.put(newKey, raw);
        }
    }

    private static void fixTippedArrowPotion3818_2(FastCompoundTag arrow) {
        FastTag potion = arrow.remove("Potion");
        FastTag effects = arrow.remove("custom_potion_effects");
        FastTag color = arrow.remove("Color");
        if (potion == null && effects == null && color == null) {
            return;
        }
        FastCompoundTag item = arrow.getCompound("item");
        if (item == null) {
            return;
        }
        FastCompoundTag tag = item.getCompound("tag");
        if (tag == null) {
            tag = new FastCompoundTag(4);
            item.put("tag", tag);
        }
        if (potion != null) {
            tag.put("Potion", potion);
        }
        if (effects != null) {
            tag.put("custom_potion_effects", effects);
        }
        if (color != null) {
            tag.put("CustomPotionColor", color);
        }
    }

    private static void fixAreaEffectCloud3818(FastCompoundTag entity) {
        // 3818.4 ParticleUnflatteningFix (plain particles only; parameterized ones bailed in pre-scan).
        FastTag rawParticle = entity.get("Particle");
        if (rawParticle instanceof FastStringTag s) {
            FastCompoundTag obj = new FastCompoundTag(1);
            obj.putString("type", ensureNamespaced(s.value()));
            entity.put("Particle", obj);
        }

        // 3818.6 AreaEffectCloudPotionFix.
        FastTag color = entity.remove("Color");
        FastTag effects = entity.remove("effects");
        FastTag potion = entity.remove("Potion");
        if (color != null || effects != null || potion != null) {
            FastCompoundTag potionContents = new FastCompoundTag(3);
            if (color != null) {
                potionContents.put("custom_color", color);
            }
            if (effects != null) {
                potionContents.put("custom_effects", effects);
            }
            if (potion != null) {
                potionContents.put("potion", potion);
            }
            entity.put("potion_contents", potionContents);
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
                // 3828 EmptyItemInVillagerTradeFix.
                if (isEmptyItemStack(trade.getCompound("buyB"))) {
                    trade.remove("buyB");
                }
            }
        }
    }

    private static boolean isEmptyItemStack(FastCompoundTag item) {
        if (item == null) {
            return false;
        }
        String rawId = item.getString("id");
        String id = rawId == null ? "minecraft:air" : ensureNamespaced(rawId);
        int count = item.get("count") instanceof FastNumericTag n ? n.intValue() : 0;
        return "minecraft:air".equals(id) || count == 0;
    }

    private static void upgradeSpawner(
            FastCompoundTag owner, String sdKey, String spKey, EquipRestoreLog equipLog) {
        FastCompoundTag sd = owner.getCompound(sdKey);
        if (sd != null) {
            FastCompoundTag ent = sd.getCompound("entity");
            if (ent != null) {
                upgradeEntityTree(ent, equipLog);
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
                            upgradeEntityTree(ent, equipLog);
                        }
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Block entity upgrade 3700 -> 3839
    // -------------------------------------------------------------------------

    private static void upgradeBlockEntity(FastCompoundTag be, EquipRestoreLog equipLog) {
        String rawId = be.getString("id");
        if (rawId == null) {
            return;
        }
        String id = ensureNamespaced(rawId);
        if (!id.equals(rawId)) {
            be.putString("id", id);
        }

        switch (id) {
            case "minecraft:beehive" -> {
                // 3813 BlockPosFormatAndRenamesFix.
                fixBlockPosField(be, "FlowerPos", "flower_pos");
                // 3818.0 BeehiveFieldRenameFix.
                renameField(be, "Bees", "bees");
                FastListTag bees = be.getList("bees");
                if (bees != null) {
                    if (bees.isEmpty()) {
                        setEmptyEndIfEmpty(bees);
                    } else {
                        int n = bees.size();
                        for (int i = 0; i < n; i++) {
                            if (bees.get(i) instanceof FastCompoundTag bee) {
                                renameField(bee, "EntityData", "entity_data");
                                renameField(bee, "TicksInHive", "ticks_in_hive");
                                renameField(bee, "MinOccupationTicks", "min_ticks_in_hive");
                                FastCompoundTag ed = bee.getCompound("entity_data");
                                if (ed != null) {
                                    upgradeEntityTree(ed, equipLog);
                                }
                            }
                        }
                    }
                }
            }
            case "minecraft:end_gateway" -> fixBlockPosField(be, "ExitPortal", "exit_portal");
            case "minecraft:banner" -> fixBannerPatterns3818_1(be);
            case "minecraft:trial_spawner" -> {
                upgradeSpawner(be, "spawn_data", "spawn_potentials", equipLog);
                upgradeSpawner(be, "SpawnData", "SpawnPotentials", equipLog);
                fixTrialSpawnerConfig3825(be);
            }
            case "minecraft:barrel", "minecraft:blast_furnace", "minecraft:brewing_stand",
                    "minecraft:campfire", "minecraft:chest", "minecraft:chiseled_bookshelf",
                    "minecraft:crafter", "minecraft:dispenser", "minecraft:dropper",
                    "minecraft:furnace", "minecraft:hopper", "minecraft:shulker_box",
                    "minecraft:smoker", "minecraft:trapped_chest" ->
                    upgradeItemList(be.getList("Items"));
            case "minecraft:brushable_block" -> {
                upgradeItemField(be, "item");
                // 3833 RemoveEmptyItemInBrushableBlockFix.
                if (isEmptyItemStack(be.getCompound("item"))) {
                    be.remove("item");
                }
            }
            case "minecraft:decorated_pot" -> upgradeItemField(be, "item");
            case "minecraft:jukebox" -> upgradeItemField(be, "RecordItem");
            case "minecraft:lectern" -> upgradeItemField(be, "Book");
            case "minecraft:mob_spawner" -> upgradeSpawner(be, "SpawnData", "SpawnPotentials", equipLog);
            default -> {
            }
        }
    }

    private static void fixBannerPatterns3818_1(FastCompoundTag be) {
        FastTag raw = be.remove("Patterns");
        if (!(raw instanceof FastListTag patterns)) {
            return;
        }
        if (patterns.isEmpty()) {
            patterns.setEmptyElementType(FastTag.TAG_END);
        } else {
            int n = patterns.size();
            for (int i = 0; i < n; i++) {
                if (patterns.get(i) instanceof FastCompoundTag layer) {
                    FastTag pat = layer.remove("Pattern");
                    if (pat != null) {
                        if (pat instanceof FastStringTag s) {
                            String mapped = BANNER_PATTERN_ID_MAP.get(s.value());
                            layer.put("pattern", mapped != null ? FastStringTag.valueOf(mapped) : s);
                        } else {
                            layer.put("pattern", pat);
                        }
                    }
                    int colorId = layer.remove("Color") instanceof FastNumericTag num ? num.intValue() : 0;
                    layer.putString("color", dyeColorIdToName(colorId));
                }
            }
        }
        be.put("patterns", patterns);
    }

    private static String dyeColorIdToName(int id) {
        return (id >= 0 && id < DYE_COLOR_NAMES.length) ? DYE_COLOR_NAMES[id] : "white";
    }

    private static void fixTrialSpawnerConfig3825(FastCompoundTag be) {
        FastCompoundTag config = null;
        for (String key : TRIAL_SPAWNER_CONFIG_KEYS) {
            FastTag val = be.remove(key);
            if (val != null) {
                if (config == null) {
                    config = new FastCompoundTag(4);
                }
                config.put(key, val);
            }
        }
        if (config != null) {
            be.put("normal_config", config);
        }
    }

    // -------------------------------------------------------------------------
    // Item upgrades: 3800, 3803, 3814, 3818.5 (Phase 1)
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
        FastTag countTag = item.remove("Count");
        if (rawId == null || !(countTag instanceof FastNumericTag countNum)) {
            if (countTag != null) {
                item.put("Count", countTag);
            }
            return;
        }

        // 3800 ItemRenameFix (minecraft:scute -> minecraft:turtle_scute).
        String id = ensureNamespaced(rawId);
        if ("minecraft:scute".equals(id)) {
            item.put("id", TAG_TURTLE_SCUTE);
            id = "minecraft:turtle_scute";
        } else if (!id.equals(rawId)) {
            item.putString("id", id);
        }
        item.put("count", FastIntTag.valueOf(countNum.intValue()));

        FastCompoundTag tag = item.remove("tag") instanceof FastCompoundTag t ? t : null;
        if (tag == null || tag.isEmpty()) {
            return;
        }

        // 3818.5 ItemStackComponentizationFix (Phase 1 handled keys; complex keys bailed in pre-scan).
        tag.remove("HideFlags");

        FastCompoundTag components = null;

        FastTag damage = tag.remove("Damage");
        if (damage != null && !damage.exactEquals(FastIntTag.ZERO)) {
            components = ensureComponents(components);
            components.put("minecraft:damage", damage);
        }

        FastTag repairCost = tag.remove("RepairCost");
        if (repairCost != null && !repairCost.exactEquals(FastIntTag.ZERO)) {
            components = ensureComponents(components);
            components.put("minecraft:repair_cost", repairCost);
        }

        FastTag customModelData = tag.remove("CustomModelData");
        if (customModelData != null) {
            components = ensureComponents(components);
            components.put("minecraft:custom_model_data", customModelData);
        }

        FastTag unbreakable = tag.remove("Unbreakable");
        if (unbreakable instanceof FastNumericTag num && num.byteValue() != 0) {
            components = ensureComponents(components);
            components.put("minecraft:unbreakable", new FastCompoundTag());
        }

        // 3803 RenameEnchantmentsFix + 3818.5 fixEnchantments.
        FastTag enchantments = tag.remove("Enchantments");
        if (enchantments instanceof FastListTag enchList) {
            components = ensureComponents(components);
            applyEnchantmentsComponent(components, enchList, "minecraft:enchantments");
        }

        if ("minecraft:enchanted_book".equals(id)) {
            FastTag storedEnch = tag.remove("StoredEnchantments");
            if (storedEnch instanceof FastListTag storedList) {
                components = ensureComponents(components);
                applyEnchantmentsComponent(components, storedList, "minecraft:stored_enchantments");
            }
        } else {
            // 3803 still renames StoredEnchantments on non-enchanted_book items before custom_data.
            FastListTag storedEnch = tag.getList("StoredEnchantments");
            if (storedEnch != null && !storedEnch.isEmpty()) {
                renameSweepingEnchantmentInPlace(storedEnch);
            }
        }

        // 3814 AttributesRenameLegacy + 3818.5 fixAttributeModifiers.
        FastTag attrMods = tag.remove("AttributeModifiers");
        if (attrMods instanceof FastListTag modList) {
            components = ensureComponents(components);
            components.put("minecraft:attribute_modifiers", buildAttributeModifiersComponent(modList));
        }

        if ("minecraft:filled_map".equals(id)) {
            FastTag mapId = tag.remove("map");
            if (mapId != null) {
                components = ensureComponents(components);
                components.put("minecraft:map_id", mapId);
            }
        }

        if (POTION_HOLDER_IDS.contains(id)) {
            FastTag potion = tag.remove("Potion");
            FastTag customColor = tag.remove("CustomPotionColor");
            FastTag customEffects = tag.remove("custom_potion_effects");
            FastCompoundTag potionContents = null;
            if (potion instanceof FastStringTag ps && !"minecraft:empty".equals(ps.value())) {
                potionContents = new FastCompoundTag(3);
                potionContents.put("potion", ps);
            }
            if (customColor != null) {
                if (potionContents == null) {
                    potionContents = new FastCompoundTag(2);
                }
                potionContents.put("custom_color", customColor);
            }
            if (customEffects != null) {
                if (potionContents == null) {
                    potionContents = new FastCompoundTag(1);
                }
                potionContents.put("custom_effects", customEffects);
            }
            if (potionContents != null) {
                components = ensureComponents(components);
                components.put("minecraft:potion_contents", potionContents);
            }
        }

        if (!tag.isEmpty()) {
            components = ensureComponents(components);
            components.put("minecraft:custom_data", tag);
        }
        if (components != null && !components.isEmpty()) {
            item.put("components", components);
        }
    }

    private static FastCompoundTag ensureComponents(FastCompoundTag components) {
        return components != null ? components : new FastCompoundTag(4);
    }

    private static void renameSweepingEnchantmentInPlace(FastListTag list) {
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastCompoundTag ench) {
                String rawId = ench.getString("id");
                if (rawId != null && "minecraft:sweeping".equals(ensureNamespaced(rawId))) {
                    ench.putString("id", "minecraft:sweeping_edge");
                }
            }
        }
    }

    private static void applyEnchantmentsComponent(
            FastCompoundTag components, FastListTag list, String componentKey) {
        FastCompoundTag levels = null;
        int n = list.size();
        for (int i = 0; i < n; i++) {
            if (list.get(i) instanceof FastCompoundTag ench) {
                String rawId = ench.getString("id");
                FastTag lvlTag = ench.get("lvl");
                if (rawId == null || !(lvlTag instanceof FastNumericTag lvlNum)) {
                    continue;
                }
                int lvl = lvlNum.intValue();
                if (lvl < 0) {
                    lvl = 0;
                } else if (lvl > 255) {
                    lvl = 255;
                }
                if (lvl <= 0) {
                    continue;
                }
                String fixedId = "minecraft:sweeping".equals(ensureNamespaced(rawId))
                        ? "minecraft:sweeping_edge"
                        : rawId;
                if (levels == null) {
                    levels = new FastCompoundTag(n);
                }
                levels.putInt(fixedId, lvl);
            }
        }
        if (levels != null) {
            FastCompoundTag comp = new FastCompoundTag(1);
            comp.put("levels", levels);
            components.put(componentKey, comp);
        } else {
            components.put("minecraft:enchantment_glint_override", FastByteTag.ONE);
        }
    }

    private static FastCompoundTag buildAttributeModifiersComponent(FastListTag modList) {
        int n = modList.size();
        FastListTag outMods = new FastListTag(n, FastTag.TAG_END);
        for (int i = 0; i < n; i++) {
            if (modList.get(i) instanceof FastCompoundTag src) {
                FastCompoundTag dst = new FastCompoundTag(6);
                dst.put("name", TAG_EMPTY_STRING);
                dst.put("amount", TAG_ZERO_DOUBLE);
                dst.put("operation", TAG_OP_ADD_VALUE);

                FastTag attrName = src.get("AttributeName");
                if (attrName != null) {
                    if (attrName instanceof FastStringTag s
                            && "minecraft:horse.jump_strength".equals(ensureNamespaced(s.value()))) {
                        dst.put("type", TAG_GENERIC_JUMP_STRENGTH);
                    } else {
                        dst.put("type", attrName);
                    }
                }
                FastTag slot = src.get("Slot");
                if (slot != null) {
                    dst.put("slot", slot);
                }
                FastTag uuid = src.get("UUID");
                if (uuid != null) {
                    dst.put("uuid", uuid);
                }
                FastTag name = src.get("Name");
                if (name != null) {
                    dst.put("name", name);
                }
                FastTag amount = src.get("Amount");
                if (amount != null) {
                    dst.put("amount", amount);
                }
                FastTag op = src.get("Operation");
                if (op instanceof FastNumericTag opNum) {
                    FastStringTag opStr = switch (opNum.intValue()) {
                        case 1 -> TAG_OP_ADD_MULT_BASE;
                        case 2 -> TAG_OP_ADD_MULT_TOTAL;
                        default -> TAG_OP_ADD_VALUE;
                    };
                    dst.put("operation", opStr);
                }
                outMods.add(dst);
            }
        }
        FastCompoundTag comp = new FastCompoundTag(1);
        comp.put("modifiers", outMods);
        return comp;
    }
}
