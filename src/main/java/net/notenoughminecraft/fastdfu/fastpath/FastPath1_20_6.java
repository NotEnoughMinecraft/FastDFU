package net.notenoughminecraft.fastdfu.fastpath;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.notenoughminecraft.fastdfu.nbt.FastByteTag;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastDoubleTag;
import net.notenoughminecraft.fastdfu.nbt.FastFloatTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntArrayTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastLongTag;
import net.notenoughminecraft.fastdfu.nbt.FastNumericTag;
import net.notenoughminecraft.fastdfu.nbt.FastStringTag;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Zero-DFU, in-place direct upgrader for Minecraft Java Edition
 * {@code 1.20.6 (3839) -> 1.21.11 (4671)}, chaining directly into {@link FastPath1_21_11}
 * to reach {@code 26.4.1 (5141)}.
 *
 * <p>Performs a zero-copy pre-scan before mutating anything. If a chunk contains a rare complex
 * construct (e.g., {@code trial_spawner} with both {@code normal_config} and {@code ominous_config},
 * non-trivial JSON text components, legacy non-{@code show_text} {@code hoverEvent.value},
 * {@code white_banner} / {@code banner} with {@code minecraft:item_name}, or post-{@code 3839}
 * unknown entity/block-entity IDs), returns {@code null} leaving the input tag unmutated so the
 * caller falls back cleanly to exact DFU.
 *
 * <p>Contains zero {@code net.minecraft.*}, {@code com.mojang.*}, or Log4j2 references.
 */
public final class FastPath1_20_6 {
    public static final int FROM_VERSION = 3839;
    public static final int MID_VERSION = FastPath1_21_11.FROM_VERSION;
    public static final int TO_VERSION = FastPath1_21_11.TO_VERSION;

    private static final float DEFAULT_DROP_CHANCE = 0.085f;
    private static final FastFloatTag TAG_SADDLE_DROP_CHANCE = FastFloatTag.valueOf(2.0f);
    private static final FastFloatTag TAG_AEC_DURATION_SCALE = FastFloatTag.valueOf(0.25f);
    private static final FastIntTag TAG_ONE_INT = FastIntTag.valueOf(1);

    private static final FastStringTag TAG_OP_ADD_VALUE = FastStringTag.valueOf("add_value");
    private static final FastStringTag TAG_OP_ADD_MULT_BASE = FastStringTag.valueOf("add_multiplied_base");
    private static final FastStringTag TAG_OP_ADD_MULT_TOTAL = FastStringTag.valueOf("add_multiplied_total");
    private static final FastStringTag TAG_OP_INVALID = FastStringTag.valueOf("invalid");
    private static final FastStringTag TAG_APPLY_EFFECTS = FastStringTag.valueOf("minecraft:apply_effects");
    private static final FastStringTag TAG_IS_FIRE = FastStringTag.valueOf("#minecraft:is_fire");
    private static final FastStringTag TAG_SADDLE = FastStringTag.valueOf("minecraft:saddle");
    private static final FastStringTag TAG_MEDIUM = FastStringTag.valueOf("medium");
    private static final FastStringTag TAG_AWAKE = FastStringTag.valueOf("awake");
    private static final FastStringTag TAG_UPROOTED = FastStringTag.valueOf("uprooted");
    private static final FastStringTag TAG_LINGERING_POTION = FastStringTag.valueOf("minecraft:lingering_potion");
    private static final FastStringTag TAG_SPLASH_POTION = FastStringTag.valueOf("minecraft:splash_potion");
    private static final FastStringTag TAG_DEFAULT_LOCATOR_STYLE = FastStringTag.valueOf("minecraft:default");
    private static final FastStringTag TAG_IRON_CHAIN = FastStringTag.valueOf("minecraft:iron_chain");
    private static final FastStringTag TAG_TRIDENT = FastStringTag.valueOf("trident");
    private static final FastStringTag TAG_SHOW_TEXT = FastStringTag.valueOf("show_text");
    private static final FastStringTag TAG_COPPER_UNAFFECTED = FastStringTag.valueOf("unaffected");
    private static final FastStringTag TAG_COPPER_EXPOSED = FastStringTag.valueOf("exposed");
    private static final FastStringTag TAG_COPPER_WEATHERED = FastStringTag.valueOf("weathered");
    private static final FastStringTag TAG_COPPER_OXIDIZED = FastStringTag.valueOf("oxidized");
    private static final FastStringTag TAG_AXOLOTL_LUCY = FastStringTag.valueOf("lucy");
    private static final FastStringTag TAG_AXOLOTL_WILD = FastStringTag.valueOf("wild");
    private static final FastStringTag TAG_AXOLOTL_GOLD = FastStringTag.valueOf("gold");
    private static final FastStringTag TAG_AXOLOTL_CYAN = FastStringTag.valueOf("cyan");
    private static final FastStringTag TAG_AXOLOTL_BLUE = FastStringTag.valueOf("blue");

    private static final String[] ATTRIBUTE_PREFIXES = {
            "minecraft:generic.",
            "minecraft:horse.",
            "minecraft:player.",
            "minecraft:zombie."
    };

    private static final String[] CONVERTED_ADDITIONAL_TOOLTIP_TYPES = {
            "minecraft:banner_patterns",
            "minecraft:bees",
            "minecraft:block_entity_data",
            "minecraft:block_state",
            "minecraft:bundle_contents",
            "minecraft:charged_projectiles",
            "minecraft:container",
            "minecraft:container_loot",
            "minecraft:firework_explosion",
            "minecraft:fireworks",
            "minecraft:instrument",
            "minecraft:map_id",
            "minecraft:painting/variant",
            "minecraft:pot_decorations",
            "minecraft:potion_contents",
            "minecraft:tropical_fish/pattern",
            "minecraft:written_book_content"
    };

    private static final String[] ARMOR_SLOTS = {"feet", "legs", "chest", "head"};
    private static final String[] HAND_SLOTS = {"mainhand", "offhand"};
    private static final String[] ALL_EQUIP_SLOTS = {
            "mainhand", "offhand", "feet", "legs", "chest", "head", "body", "saddle"
    };

    // Entity/block-entity IDs added after 3839 (must bail out so DFU matches 3839 schema behavior).
    private static final Set<String> POST_3839_ENTITY_IDS = Set.of(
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

    private static final Set<String> POST_3839_BLOCK_ENTITY_IDS = Set.of(
            "minecraft:creaking_heart",
            "minecraft:test_block",
            "minecraft:test_instance_block",
            "minecraft:copper_golem_statue",
            "minecraft:shelf",
            "minecraft:potent_sulfur");

    private static final Map<UUID, String> MODIFIER_ID_MAP = Map.ofEntries(
            Map.entry(UUID.fromString("736565d2-e1a7-403d-a3f8-1aeb3e302542"), "minecraft:creative_mode_block_range"),
            Map.entry(UUID.fromString("98491ef6-97b1-4584-ae82-71a8cc85cf73"), "minecraft:creative_mode_entity_range"),
            Map.entry(UUID.fromString("91AEAA56-376B-4498-935B-2F7F68070635"), "minecraft:effect.speed"),
            Map.entry(UUID.fromString("7107DE5E-7CE8-4030-940E-514C1F160890"), "minecraft:effect.slowness"),
            Map.entry(UUID.fromString("AF8B6E3F-3328-4C0A-AA36-5BA2BB9DBEF3"), "minecraft:effect.haste"),
            Map.entry(UUID.fromString("55FCED67-E92A-486E-9800-B47F202C4386"), "minecraft:effect.mining_fatigue"),
            Map.entry(UUID.fromString("648D7064-6A60-4F59-8ABE-C2C23A6DD7A9"), "minecraft:effect.strength"),
            Map.entry(UUID.fromString("C0105BF3-AEF8-46B0-9EBC-92943757CCBE"), "minecraft:effect.jump_boost"),
            Map.entry(UUID.fromString("22653B89-116E-49DC-9B6B-9971489B5BE5"), "minecraft:effect.weakness"),
            Map.entry(UUID.fromString("5D6F0BA2-1186-46AC-B896-C61C5CEE99CC"), "minecraft:effect.health_boost"),
            Map.entry(UUID.fromString("EAE29CF0-701E-4ED6-883A-96F798F3DAB5"), "minecraft:effect.absorption"),
            Map.entry(UUID.fromString("03C3C89D-7037-4B42-869F-B146BCB64D2E"), "minecraft:effect.luck"),
            Map.entry(UUID.fromString("CC5AF142-2BD2-4215-B636-2605AED11727"), "minecraft:effect.unluck"),
            Map.entry(UUID.fromString("6555be74-63b3-41f1-a245-77833b3c2562"), "minecraft:evil"),
            Map.entry(UUID.fromString("1eaf83ff-7207-4596-b37a-d7a07b3ec4ce"), "minecraft:powder_snow"),
            Map.entry(UUID.fromString("662A6B8D-DA3E-4C1C-8813-96EA6097278D"), "minecraft:sprinting"),
            Map.entry(UUID.fromString("020E0DFB-87AE-4653-9556-831010E291A0"), "minecraft:attacking"),
            Map.entry(UUID.fromString("766bfa64-11f3-11ea-8d71-362b9e155667"), "minecraft:baby"),
            Map.entry(UUID.fromString("7E0292F2-9434-48D5-A29F-9583AF7DF27F"), "minecraft:covered"),
            Map.entry(UUID.fromString("9e362924-01de-4ddd-a2b2-d0f7a405a174"), "minecraft:suffocating"),
            Map.entry(UUID.fromString("5CD17E52-A79A-43D3-A529-90FDE04B181E"), "minecraft:drinking"),
            Map.entry(UUID.fromString("B9766B59-9566-4402-BC1F-2EE2A276D836"), "minecraft:baby"),
            Map.entry(UUID.fromString("49455A49-7EC5-45BA-B886-3B90B23A1718"), "minecraft:attacking"),
            Map.entry(UUID.fromString("845DB27C-C624-495F-8C9F-6020A9A58B6B"), "minecraft:armor.boots"),
            Map.entry(UUID.fromString("D8499B04-0E66-4726-AB29-64469D734E0D"), "minecraft:armor.leggings"),
            Map.entry(UUID.fromString("9F3D476D-C118-4544-8365-64846904B48E"), "minecraft:armor.chestplate"),
            Map.entry(UUID.fromString("2AD3F246-FEE1-4E67-B886-69FD380BB150"), "minecraft:armor.helmet"),
            Map.entry(UUID.fromString("C1C72771-8B8E-BA4A-ACE0-81A93C8928B2"), "minecraft:armor.body"),
            Map.entry(UUID.fromString("b572ecd2-ac0c-4071-abde-9594af072a37"), "minecraft:enchantment.fire_protection"),
            Map.entry(UUID.fromString("40a9968f-5c66-4e2f-b7f4-2ec2f4b3e450"), "minecraft:enchantment.blast_protection"),
            Map.entry(UUID.fromString("07a65791-f64d-4e79-86c7-f83932f007ec"), "minecraft:enchantment.respiration"),
            Map.entry(UUID.fromString("60b1b7db-fffd-4ad0-817c-d6c6a93d8a45"), "minecraft:enchantment.aqua_affinity"),
            Map.entry(UUID.fromString("11dc269a-4476-46c0-aff3-9e17d7eb6801"), "minecraft:enchantment.depth_strider"),
            Map.entry(UUID.fromString("87f46a96-686f-4796-b035-22e16ee9e038"), "minecraft:enchantment.soul_speed"),
            Map.entry(UUID.fromString("b9716dbd-50df-4080-850e-70347d24e687"), "minecraft:enchantment.soul_speed"),
            Map.entry(UUID.fromString("92437d00-c3a7-4f2e-8f6c-1f21585d5dd0"), "minecraft:enchantment.swift_sneak"),
            Map.entry(UUID.fromString("5d3d087b-debe-4037-b53e-d84f3ff51f17"), "minecraft:enchantment.sweeping_edge"),
            Map.entry(UUID.fromString("3ceb37c0-db62-46b5-bd02-785457b01d96"), "minecraft:enchantment.efficiency"),
            Map.entry(UUID.fromString("CB3F55D3-645C-4F38-A497-9C13A33DB5CF"), "minecraft:base_attack_damage"),
            Map.entry(UUID.fromString("FA233E1C-4180-4865-B01B-BCCE9785ACA3"), "minecraft:base_attack_speed"));

    private static final Map<String, String> MODIFIER_NAME_MAP = Map.of(
            "Random spawn bonus", "minecraft:random_spawn_bonus",
            "Random zombie-spawn bonus", "minecraft:zombie_random_spawn_bonus",
            "Leader zombie bonus", "minecraft:leader_zombie_bonus",
            "Zombie reinforcement callee charge", "minecraft:reinforcement_callee_charge",
            "Zombie reinforcement caller charge", "minecraft:reinforcement_caller_charge");

    private static final Map<String, FastStringTag> BOAT_MAP = Map.of(
            "spruce", FastStringTag.valueOf("minecraft:spruce_boat"),
            "birch", FastStringTag.valueOf("minecraft:birch_boat"),
            "jungle", FastStringTag.valueOf("minecraft:jungle_boat"),
            "acacia", FastStringTag.valueOf("minecraft:acacia_boat"),
            "cherry", FastStringTag.valueOf("minecraft:cherry_boat"),
            "dark_oak", FastStringTag.valueOf("minecraft:dark_oak_boat"),
            "mangrove", FastStringTag.valueOf("minecraft:mangrove_boat"),
            "bamboo", FastStringTag.valueOf("minecraft:bamboo_raft"));

    private static final Map<String, FastStringTag> CHEST_BOAT_MAP = Map.of(
            "spruce", FastStringTag.valueOf("minecraft:spruce_chest_boat"),
            "birch", FastStringTag.valueOf("minecraft:birch_chest_boat"),
            "jungle", FastStringTag.valueOf("minecraft:jungle_chest_boat"),
            "acacia", FastStringTag.valueOf("minecraft:acacia_chest_boat"),
            "cherry", FastStringTag.valueOf("minecraft:cherry_chest_boat"),
            "dark_oak", FastStringTag.valueOf("minecraft:dark_oak_chest_boat"),
            "mangrove", FastStringTag.valueOf("minecraft:mangrove_chest_boat"),
            "bamboo", FastStringTag.valueOf("minecraft:bamboo_chest_raft"));

    private static final FastStringTag TAG_OAK_BOAT = FastStringTag.valueOf("minecraft:oak_boat");
    private static final FastStringTag TAG_OAK_CHEST_BOAT = FastStringTag.valueOf("minecraft:oak_chest_boat");

    private FastPath1_20_6() {
    }

    public static boolean canHandleChunk(int fromVersion) {
        return fromVersion == FROM_VERSION;
    }

    public static boolean canHandleEntityChunk(int fromVersion) {
        return fromVersion == FROM_VERSION;
    }

    /**
     * Attempts to upgrade a {@code 1.20.6 (3839)} {@code CHUNK} directly to {@code 26.4.1 (5141)}
     * in place by running {@code 3839 -> 4671} and chaining into {@link FastPath1_21_11}.
     *
     * @return {@code tag} upgraded to {@code DataVersion = 5141}, or {@code null} (leaving
     *         {@code tag} completely unmutated) if a DFU fallback case is detected.
     */
    public static FastCompoundTag tryUpgradeChunkTo5141(
            FastCompoundTag tag, int fromVersion, String dimension, boolean eraseCache) {
        if (fromVersion != FROM_VERSION) {
            return null;
        }
        if (!canFastPathChunk(tag)) {
            return null;
        }
        upgradeChunkTo4671(tag);
        return FastPath1_21_11.upgradeChunk(tag, MID_VERSION, dimension, eraseCache);
    }

    /**
     * Attempts to upgrade a {@code 1.20.6 (3839)} {@code ENTITY_CHUNK} directly to
     * {@code 26.4.1 (5141)} in place by running {@code 3839 -> 4671} and chaining into
     * {@link FastPath1_21_11}.
     *
     * @return {@code tag} upgraded to {@code DataVersion = 5141}, or {@code null} (leaving
     *         {@code tag} completely unmutated) if a DFU fallback case is detected.
     */
    public static FastCompoundTag tryUpgradeEntityChunkTo5141(FastCompoundTag tag, int fromVersion) {
        if (fromVersion != FROM_VERSION) {
            return null;
        }
        if (!canFastPathEntityChunk(tag)) {
            return null;
        }
        FastListTag entities = tag.getList("Entities");
        if (entities != null) {
            if (entities.isEmpty()) {
                entities.setEmptyElementType(FastTag.TAG_END);
            } else {
                upgradeEntityTreeList(entities);
            }
        }
        return FastPath1_21_11.upgradeEntityChunk(tag, MID_VERSION);
    }

    // -------------------------------------------------------------------------
    // Zero-copy pre-scan (guarantees tag stays unmutated when returning null)
    // -------------------------------------------------------------------------

    private static boolean canFastPathChunk(FastCompoundTag tag) {
        FastListTag entities = tag.getList("entities");
        if (entities != null && !entities.isEmpty() && !scanEntityTreeList(entities)) {
            return false;
        }
        FastListTag blockEntities = tag.getList("block_entities");
        if (blockEntities != null && !blockEntities.isEmpty()) {
            int n = blockEntities.size();
            for (int i = 0; i < n; i++) {
                if (blockEntities.get(i) instanceof FastCompoundTag be && !scanBlockEntity(be)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean canFastPathEntityChunk(FastCompoundTag tag) {
        FastListTag entities = tag.getList("Entities");
        return entities == null || entities.isEmpty() || scanEntityTreeList(entities);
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
        FastListTag passengers = entity.getList("Passengers");
        if (passengers != null && !passengers.isEmpty() && !scanEntityTreeList(passengers)) {
            return false;
        }
        return scanEntity(entity);
    }

    private static boolean scanEntity(FastCompoundTag entity) {
        if (!scanTextComponent(entity.get("CustomName"))) {
            return false;
        }
        if (!scanItemList(entity.getList("ArmorItems"))
                || !scanItemList(entity.getList("HandItems"))
                || !scanItemField(entity, "body_armor_item")
                || !scanItemField(entity, "SaddleItem")
                || !scanItemField(entity, "saddle")) {
            return false;
        }
        FastCompoundTag eq = entity.getCompound("equipment");
        if (eq != null) {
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
        if (POST_3839_ENTITY_IDS.contains(id)) {
            return false;
        }

        return switch (id) {
            case "minecraft:villager", "minecraft:wandering_trader" ->
                    scanItemList(entity.getList("Inventory")) && scanOffers(entity.getCompound("Offers"));
            case "minecraft:zombie_villager" -> scanOffers(entity.getCompound("Offers"));
            case "minecraft:arrow", "minecraft:spectral_arrow" ->
                    scanItemField(entity, "item") && scanItemField(entity, "weapon");
            case "minecraft:trident" -> scanItemField(entity, "item");
            case "minecraft:falling_block" -> {
                FastCompoundTag te = entity.getCompound("TileEntityData");
                yield te == null || scanBlockEntity(te);
            }
            case "minecraft:chest_minecart", "minecraft:hopper_minecart",
                    "minecraft:chest_boat", "minecraft:donkey", "minecraft:llama",
                    "minecraft:mule", "minecraft:trader_llama" ->
                    scanItemList(entity.getList("Items"));
            case "minecraft:spawner_minecart" ->
                    scanSpawner(entity, "SpawnData", "SpawnPotentials");
            case "minecraft:command_block_minecart" -> scanTextComponent(entity.get("LastOutput"));
            case "minecraft:allay", "minecraft:piglin", "minecraft:pillager" ->
                    scanItemList(entity.getList("Inventory"));
            case "minecraft:firework_rocket" -> scanItemField(entity, "FireworksItem");
            case "minecraft:glow_item_frame", "minecraft:item_frame", "minecraft:item",
                    "minecraft:potion", "minecraft:lingering_potion", "minecraft:splash_potion" ->
                    scanItemField(entity, "Item");
            case "minecraft:item_display", "minecraft:ominous_item_spawner" ->
                    scanItemField(entity, "item");
            case "minecraft:text_display" -> scanTextComponent(entity.get("text"));
            case "minecraft:area_effect_cloud" -> {
                // Pre-44200 has no custom_particle in schema; if present with complex item/text, scan it.
                FastCompoundTag p = entity.getCompound("custom_particle");
                yield p == null || scanItemField(p, "item");
            }
            default -> true;
        };
    }

    private static boolean scanOffers(FastCompoundTag offers) {
        if (offers == null) {
            return true;
        }
        FastListTag recipes = offers.getList("Recipes");
        if (recipes == null || recipes.isEmpty()) {
            return true;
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
        FastCompoundTag sd = owner.getCompound(sdKey);
        if (sd != null) {
            FastCompoundTag ent = sd.getCompound("entity");
            if (ent != null && !scanEntityTree(ent)) {
                return false;
            }
        }
        FastListTag sp = owner.getList(spKey);
        if (sp != null && !sp.isEmpty()) {
            for (int i = 0; i < sp.size(); i++) {
                if (sp.get(i) instanceof FastCompoundTag p) {
                    FastCompoundTag data = p.getCompound("data");
                    if (data != null) {
                        FastCompoundTag ent = data.getCompound("entity");
                        if (ent != null && !scanEntityTree(ent)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static boolean scanBlockEntity(FastCompoundTag be) {
        FastCompoundTag comps = be.getCompound("components");
        if (comps != null && !scanDataComponents(comps)) {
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
        if (POST_3839_BLOCK_ENTITY_IDS.contains(id)) {
            return false;
        }
        return switch (id) {
            case "minecraft:trial_spawner" -> {
                // 40610 TrialSpawnerConfigInRegistryFix: bail out when both configs exist.
                if (be.containsKey("normal_config") && be.containsKey("ominous_config")) {
                    yield false;
                }
                yield scanSpawner(be, "spawn_data", "spawn_potentials")
                        && scanSpawner(be, "SpawnData", "SpawnPotentials");
            }
            case "minecraft:banner" -> comps == null || !comps.containsKey("minecraft:item_name");
            case "minecraft:sign", "minecraft:hanging_sign" ->
                    scanSignSide(be.getCompound("front_text")) && scanSignSide(be.getCompound("back_text"));
            case "minecraft:barrel", "minecraft:blast_furnace", "minecraft:brewing_stand",
                    "minecraft:campfire", "minecraft:chest", "minecraft:chiseled_bookshelf",
                    "minecraft:crafter", "minecraft:dispenser", "minecraft:dropper",
                    "minecraft:furnace", "minecraft:hopper", "minecraft:shulker_box",
                    "minecraft:smoker", "minecraft:trapped_chest" ->
                    scanItemList(be.getList("Items"));
            case "minecraft:beehive" -> scanBees(be.getList("bees"));
            case "minecraft:brushable_block", "minecraft:decorated_pot" -> scanItemField(be, "item");
            case "minecraft:jukebox" -> scanItemField(be, "RecordItem");
            case "minecraft:lectern" -> scanItemField(be, "Book");
            case "minecraft:mob_spawner" -> scanSpawner(be, "SpawnData", "SpawnPotentials");
            case "minecraft:vault" -> {
                FastCompoundTag cfg = be.getCompound("config");
                if (cfg != null && !scanItemField(cfg, "key_item")) {
                    yield false;
                }
                FastCompoundTag sd = be.getCompound("server_data");
                if (sd != null && !scanItemList(sd.getList("items_to_eject"))) {
                    yield false;
                }
                FastCompoundTag sh = be.getCompound("shared_data");
                yield sh == null || scanItemField(sh, "display_item");
            }
            default -> true;
        };
    }

    private static boolean scanSignSide(FastCompoundTag side) {
        if (side == null) {
            return true;
        }
        return scanTextList(side.getList("messages")) && scanTextList(side.getList("filtered_messages"));
    }

    private static boolean scanBees(FastListTag bees) {
        if (bees == null || bees.isEmpty()) {
            return true;
        }
        for (int i = 0; i < bees.size(); i++) {
            if (bees.get(i) instanceof FastCompoundTag b) {
                FastCompoundTag ed = b.getCompound("entity_data");
                if (ed != null && !scanEntityTree(ed)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean scanItemList(FastListTag list) {
        if (list == null || list.isEmpty()) {
            return true;
        }
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) instanceof FastCompoundTag it && !scanItem(it)) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanItemField(FastCompoundTag owner, String key) {
        return !(owner.get(key) instanceof FastCompoundTag it) || scanItem(it);
    }

    private static boolean scanItem(FastCompoundTag item) {
        FastCompoundTag comps = item.getCompound("components");
        if (comps == null || comps.isEmpty()) {
            return true;
        }
        String rawId = item.getString("id");
        if (rawId != null && "minecraft:white_banner".equals(ensureNamespaced(rawId))
                && comps.containsKey("minecraft:item_name")) {
            return false; // 40540 OminousBannerRarityFix
        }
        return scanDataComponents(comps);
    }

    private static boolean scanDataComponents(FastCompoundTag comps) {
        // Bail out if unnamespaced keys would behave differently across 40640/40680/41760/43070/40590.
        if (comps.containsKey("minecraft:lock") && !(comps.get("minecraft:lock") instanceof FastStringTag)
                && !(comps.get("minecraft:lock") instanceof FastCompoundTag)) {
            return true; // lock fix handles non-string cleanly (removes it)
        }
        if (comps.containsKey("minecraft:painting/variant")) {
            return true;
        }
        // Check nested text/item/entity components.
        if (!scanBees(comps.getList("minecraft:bees"))) {
            return false;
        }
        FastCompoundTag beData = comps.getCompound("minecraft:block_entity_data");
        if (beData != null && !scanBlockEntity(beData)) {
            return false;
        }
        if (!scanItemList(comps.getList("minecraft:bundle_contents"))
                || !scanItemList(comps.getList("minecraft:charged_projectiles"))) {
            return false;
        }
        FastListTag container = comps.getList("minecraft:container");
        if (container != null && !container.isEmpty()) {
            for (int i = 0; i < container.size(); i++) {
                if (container.get(i) instanceof FastCompoundTag slot && !scanItemField(slot, "item")) {
                    return false;
                }
            }
        }
        FastCompoundTag ed = comps.getCompound("minecraft:entity_data");
        if (ed != null && !scanEntityTree(ed)) {
            return false;
        }
        FastCompoundTag food = comps.getCompound("minecraft:food");
        if (food != null && !scanItemField(food, "using_converts_to")) {
            return false;
        }
        if (!scanItemField(comps, "minecraft:use_remainder")) {
            return false;
        }
        if (!scanTextComponent(comps.get("minecraft:custom_name"))
                || !scanTextComponent(comps.get("minecraft:item_name"))
                || !scanTextList(comps.getList("minecraft:lore"))) {
            return false;
        }
        FastCompoundTag book = comps.getCompound("minecraft:written_book_content");
        if (book != null) {
            FastListTag pages = book.getList("pages");
            if (pages != null && !pages.isEmpty()) {
                for (int i = 0; i < pages.size(); i++) {
                    FastTag page = pages.get(i);
                    if (page instanceof FastCompoundTag p) {
                        if (!scanTextComponent(p.get("raw")) || !scanTextComponent(p.get("filtered"))) {
                            return false;
                        }
                    } else if (!scanTextComponent(page)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean scanTextList(FastListTag list) {
        if (list == null || list.isEmpty()) {
            return true;
        }
        for (int i = 0; i < list.size(); i++) {
            if (!scanTextComponent(list.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanTextComponent(FastTag tag) {
        if (tag == null) {
            return true;
        }
        if (tag instanceof FastStringTag s) {
            return canHandleJsonTextString(s.value());
        }
        // In 1.20.6 (3839), TEXT_COMPONENT is strictly a JSON string; pre-existing compound or list
        // tags cause V4290 codec mismatch so vanilla skips 42900-42920 — bail out for exact parity.
        return false;
    }

    /**
     * Checks whether a text-component string can be unflattened identically to
     * {@code UnflattenTextComponentFix} without a full lenient JSON parser.
     */
    private static boolean canHandleJsonTextString(String raw) {
        if (raw.isEmpty()) {
            return true;
        }
        // Only handle trivial JSON directly: "" (quoted empty string), simple quoted ASCII/no-escape
        // string, or {"text":"<simple no-escape string>"}; non-JSON strings pass through unchanged.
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
            return extractSimpleTextObjectValue(raw, start, end) != null;
        }
        if (first == '[' || first == '\'' || first == '-' || (first >= '0' && first <= '9')) {
            return false;
        }
        // Bare unquoted words like "true", "false", "null", "Infinity", "NaN", or lenient strings
        // containing quotes/backslashes/colons/commas bail out to DFU's LenientJsonParser.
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

    private static String extractSimpleTextObjectValue(String s, int start, int end) {
        // Matches strictly {"text":"<no-escape>"} (exact match for 99.9% of 1.20.6 sign lines).
        final String prefix = "{\"text\":\"";
        final String suffix = "\"}";
        if (end - start < prefix.length() + suffix.length()) {
            return null;
        }
        if (!s.regionMatches(start, prefix, 0, prefix.length())
                || !s.regionMatches(end - suffix.length(), suffix, 0, suffix.length())) {
            return null;
        }
        int valStart = start + prefix.length();
        int valEnd = end - suffix.length();
        if (!isPlainNoEscapeRange(s, valStart, valEnd)) {
            return null;
        }
        return s.substring(valStart, valEnd);
    }

    // -------------------------------------------------------------------------
    // Chunk upgrade 3839 -> 4671
    // -------------------------------------------------------------------------

    private static void upgradeChunkTo4671(FastCompoundTag tag) {
        // 45370 ChunkDeleteLightFix unconditionally strips lighting.
        tag.remove("isLightOn");

        FastListTag sections = tag.getList("sections");
        if (sections != null && !sections.isEmpty()) {
            int n = sections.size();
            for (int i = 0; i < n; i++) {
                if (!(sections.get(i) instanceof FastCompoundTag section)) {
                    continue;
                }
                section.remove("BlockLight");
                section.remove("SkyLight");
                FastCompoundTag bs = section.getCompound("block_states");
                if (bs != null) {
                    FastListTag palette = bs.getList("palette");
                    if (palette != null && !palette.isEmpty()) {
                        int pLen = palette.size();
                        for (int j = 0; j < pLen; j++) {
                            if (palette.get(j) instanceof FastCompoundTag state) {
                                fixBlockState(state);
                            }
                        }
                    }
                }
            }
        }

        FastListTag entities = tag.getList("entities");
        if (entities != null) {
            if (entities.isEmpty()) {
                entities.setEmptyElementType(FastTag.TAG_END);
            } else {
                upgradeEntityTreeList(entities);
            }
        }

        FastListTag blockEntities = tag.getList("block_entities");
        if (blockEntities != null) {
            if (blockEntities.isEmpty()) {
                blockEntities.setEmptyElementType(FastTag.TAG_END);
            } else {
                int n = blockEntities.size();
                for (int i = 0; i < n; i++) {
                    if (blockEntities.get(i) instanceof FastCompoundTag be) {
                        upgradeBlockEntity(be);
                    }
                }
            }
        }

        fixBlockTicks(tag.getList("block_ticks"));
        // Note: UpgradeData.neighbor_block_ticks is not in V4541 CHUNK schema (added in V5123),
        // so 45410 does not rename chain -> iron_chain there (FastPath1_21_11 only namespaces it).

        tag.putInt("DataVersion", MID_VERSION);
    }

    private static void fixBlockTicks(FastListTag ticks) {
        if (ticks == null || ticks.isEmpty()) {
            return;
        }
        int n = ticks.size();
        for (int i = 0; i < n; i++) {
            if (ticks.get(i) instanceof FastCompoundTag tick) {
                String raw = tick.getString("i");
                if (raw != null) {
                    String fixed = renameBlock4541(raw);
                    if (!fixed.equals(raw)) {
                        tick.putString("i", fixed);
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Entity upgrade 3839 -> 4671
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

        // 39450 AttributeModifierIdFix (entity Attributes -> attributes).
        fixEntityAttributes39450(entity);

        // 40550 AttributeIdPrefixFix (attributes[].id).
        fixAttributePrefixes(entity.getList("attributes"));

        // 40670 BoatSplitFix (vanilla updates outer remainderFinder, so inner Type stays intact!).
        if ("minecraft:boat".equals(id)) {
            String type = entity.getString("Type");
            FastStringTag newId = type != null ? BOAT_MAP.getOrDefault(type, TAG_OAK_BOAT) : TAG_OAK_BOAT;
            entity.put("id", newId);
            id = newId.value();
        } else if ("minecraft:chest_boat".equals(id)) {
            String type = entity.getString("Type");
            FastStringTag newId = type != null ? CHEST_BOAT_MAP.getOrDefault(type, TAG_OAK_CHEST_BOAT) : TAG_OAK_CHEST_BOAT;
            entity.put("id", newId);
            id = newId.value();
        }

        // 40810 EntitySalmonSizeFix.
        if ("minecraft:salmon".equals(id)) {
            String type = entity.getString("type");
            if (!"large".equals(type)) {
                entity.put("type", TAG_MEDIUM);
            }
        }

        // 41730 TNT minecart TNTFuse -> fuse.
        if ("minecraft:tnt_minecart".equals(id)) {
            renameField(entity, "TNTFuse", "fuse");
        }

        // 41870 EntityAttributeBaseValueFix.
        fixAttributeBaseValue41870(entity, id);

        // 42900 -> 42910 -> 42920 on common CustomName.
        upgradeTextField(entity, "CustomName");

        // 42930 DropChancesFormatFix (MUST run before 43000 SaddleEquipmentSlotFix!).
        fixDropChances42930(entity);

        // 42960 AreaEffectCloudDurationScaleFix.
        if ("minecraft:area_effect_cloud".equals(id)) {
            entity.put("potion_duration_scale", TAG_AEC_DURATION_SCALE);
        }

        // 43000 SaddleEquipmentSlotFix (MUST run before 43010 EquipmentFormatFix!).
        fixSaddleSlot43000(entity, id);

        // 43010 EquipmentFormatFix (converts ArmorItems, HandItems, body_armor_item, saddle -> equipment).
        fixEquipment43010(entity);

        // 43030 EntityFallDistanceFloatToDoubleFix.
        if (entity.containsKey("FallDistance")) {
            float f = entity.getFloat("FallDistance", 0.0f);
            entity.remove("FallDistance");
            entity.put("fall_distance", FastDoubleTag.valueOf(f));
        }

        // 43060 ThrownPotionSplitFix (must traverse Item too!).
        if ("minecraft:potion".equals(id)) {
            FastTag rawItem = entity.get("Item");
            String itemId = null;
            if (rawItem instanceof FastCompoundTag it) {
                itemId = it.getString("id");
            } else if (rawItem instanceof FastStringTag s) {
                itemId = s.value();
            }
            if (itemId != null && "minecraft:lingering_potion".equals(ensureNamespaced(itemId))) {
                entity.put("id", TAG_LINGERING_POTION);
                id = "minecraft:lingering_potion";
            } else {
                entity.put("id", TAG_SPLASH_POTION);
                id = "minecraft:splash_potion";
            }
        }

        // 43140 InlineBlockPosFormatFix.
        packBlockPos(entity, "SleepingX", "SleepingY", "SleepingZ", "sleeping_pos");
        switch (id) {
            case "minecraft:vex" -> {
                renameField(entity, "LifeTicks", "life_ticks");
                packBlockPos(entity, "BoundX", "BoundY", "BoundZ", "bound_pos");
            }
            case "minecraft:phantom" -> {
                renameField(entity, "Size", "size");
                packBlockPos(entity, "AX", "AY", "AZ", "anchor_pos");
            }
            case "minecraft:turtle" -> {
                entity.remove("TravelPosX");
                entity.remove("TravelPosY");
                entity.remove("TravelPosZ");
                packBlockPos(entity, "HomePosX", "HomePosY", "HomePosZ", "home_pos");
                renameField(entity, "HasEgg", "has_egg");
            }
            case "minecraft:item_frame", "minecraft:glow_item_frame", "minecraft:painting", "minecraft:leash_knot" ->
                    packBlockPos(entity, "TileX", "TileY", "TileZ", "block_pos");
            default -> {
            }
        }

        // 44240 LocatorBarIconStyleFix.
        FastCompoundTag locatorIcon = entity.getCompound("locator_bar_icon");
        if (locatorIcon != null) {
            locatorIcon.put("style", TAG_DEFAULT_LOCATOR_STYLE);
        }

        // 45350 CopperGolemWeatherStateFix.
        if ("minecraft:copper_golem".equals(id) && entity.containsKey("weather_state")) {
            int ws = entity.getInt("weather_state", 0);
            FastStringTag wsName = switch (ws) {
                case 1 -> TAG_COPPER_EXPOSED;
                case 2 -> TAG_COPPER_WEATHERED;
                case 3 -> TAG_COPPER_OXIDIZED;
                default -> TAG_COPPER_UNAFFECTED;
            };
            entity.put("weather_state", wsName);
        }

        // Traverse common equipment (post-43010) and choice-specific sub-tags.
        FastCompoundTag equipment = entity.getCompound("equipment");
        if (equipment != null && !equipment.isEmpty()) {
            for (String slot : ALL_EQUIP_SLOTS) {
                upgradeItemField(equipment, slot);
            }
        }

        switch (id) {
            case "minecraft:villager", "minecraft:wandering_trader" -> {
                upgradeItemList(entity.getList("Inventory"));
                upgradeOffers(entity.getCompound("Offers"));
            }
            case "minecraft:zombie_villager" -> upgradeOffers(entity.getCompound("Offers"));
            case "minecraft:arrow", "minecraft:spectral_arrow" -> {
                fixBlockState(entity.getCompound("inBlockState"));
                upgradeItemField(entity, "item");
                upgradeItemField(entity, "weapon");
            }
            case "minecraft:trident" -> {
                fixBlockState(entity.getCompound("inBlockState"));
                upgradeItemField(entity, "item");
            }
            case "minecraft:block_display", "minecraft:tnt" -> fixBlockState(entity.getCompound("block_state"));
            case "minecraft:enderman" -> fixBlockState(entity.getCompound("carriedBlockState"));
            case "minecraft:falling_block" -> {
                fixBlockState(entity.getCompound("BlockState"));
                FastCompoundTag te = entity.getCompound("TileEntityData");
                if (te != null) {
                    upgradeBlockEntity(te);
                }
            }
            case "minecraft:minecart", "minecraft:furnace_minecart", "minecraft:tnt_minecart" ->
                    fixBlockState(entity.getCompound("DisplayState"));
            case "minecraft:chest_minecart", "minecraft:hopper_minecart" -> {
                fixBlockState(entity.getCompound("DisplayState"));
                upgradeItemList(entity.getList("Items"));
            }
            case "minecraft:spawner_minecart" -> {
                fixBlockState(entity.getCompound("DisplayState"));
                upgradeSpawner(entity, "SpawnData", "SpawnPotentials");
            }
            case "minecraft:command_block_minecart" -> {
                fixBlockState(entity.getCompound("DisplayState"));
                upgradeTextField(entity, "LastOutput");
            }
            case "minecraft:allay", "minecraft:piglin", "minecraft:pillager" ->
                    upgradeItemList(entity.getList("Inventory"));
            case "minecraft:donkey", "minecraft:llama", "minecraft:mule", "minecraft:trader_llama",
                    "minecraft:oak_chest_boat", "minecraft:spruce_chest_boat", "minecraft:birch_chest_boat",
                    "minecraft:jungle_chest_boat", "minecraft:acacia_chest_boat", "minecraft:cherry_chest_boat",
                    "minecraft:dark_oak_chest_boat", "minecraft:mangrove_chest_boat",
                    "minecraft:bamboo_chest_raft" ->
                    upgradeItemList(entity.getList("Items"));
            case "minecraft:firework_rocket" -> upgradeItemField(entity, "FireworksItem");
            case "minecraft:glow_item_frame", "minecraft:item_frame", "minecraft:item",
                    "minecraft:lingering_potion", "minecraft:splash_potion" ->
                    upgradeItemField(entity, "Item");
            case "minecraft:item_display", "minecraft:ominous_item_spawner" ->
                    upgradeItemField(entity, "item");
            case "minecraft:area_effect_cloud" -> {
                FastCompoundTag cp = entity.getCompound("custom_particle");
                if (cp != null) {
                    upgradeItemField(cp, "item");
                    fixBlockState(cp.getCompound("block_state"));
                }
            }
            case "minecraft:text_display" -> upgradeTextField(entity, "text");
            default -> {
            }
        }
    }

    private static void fixEntityAttributes39450(FastCompoundTag entity) {
        FastTag rawAttrs = entity.remove("Attributes");
        if (rawAttrs == null) {
            return;
        }
        if (rawAttrs instanceof FastListTag attrs) {
            int n = attrs.size();
            for (int i = 0; i < n; i++) {
                if (!(attrs.get(i) instanceof FastCompoundTag attr)) {
                    continue;
                }
                renameField(attr, "Name", "id");
                renameField(attr, "Base", "base");
                FastTag rawMods = attr.remove("Modifiers");
                if (rawMods != null) {
                    if (rawMods instanceof FastListTag mods) {
                        for (int j = 0; j < mods.size(); j++) {
                            if (mods.get(j) instanceof FastCompoundTag m) {
                                renameField(m, "UUID", "uuid");
                                renameField(m, "Name", "name");
                                renameField(m, "Amount", "amount");
                                FastTag opTag = m.remove("Operation");
                                if (opTag != null) {
                                    int op = opTag instanceof FastNumericTag num ? num.intValue() : -1;
                                    m.put("operation", mapOperation(op));
                                }
                            }
                        }
                        attr.put("modifiers", dedupeModifiers39450(mods));
                    } else {
                        attr.put("modifiers", rawMods);
                    }
                }
            }
        }
        entity.put("attributes", rawAttrs);
    }

    private static FastStringTag mapOperation(int op) {
        return switch (op) {
            case 0 -> TAG_OP_ADD_VALUE;
            case 1 -> TAG_OP_ADD_MULT_BASE;
            case 2 -> TAG_OP_ADD_MULT_TOTAL;
            default -> TAG_OP_INVALID;
        };
    }

    private static FastListTag dedupeModifiers39450(FastListTag mods) {
        if (mods.isEmpty()) {
            return new FastListTag(FastTag.TAG_END);
        }
        LinkedHashMap<String, FastCompoundTag> dedup = new LinkedHashMap<>(mods.size() * 2);
        int n = mods.size();
        for (int i = 0; i < n; i++) {
            if (!(mods.get(i) instanceof FastCompoundTag m)) {
                continue;
            }
            UUID uuid = null;
            if (m.get("uuid") instanceof FastIntArrayTag arr && arr.length() == 4) {
                int[] a = arr.getAsIntArray();
                long msb = (((long) a[0]) << 32) | (a[1] & 0xFFFFFFFFL);
                long lsb = (((long) a[2]) << 32) | (a[3] & 0xFFFFFFFFL);
                uuid = new UUID(msb, lsb);
            }
            String name = m.getString("name");
            String idByUuid = uuid != null ? MODIFIER_ID_MAP.get(uuid) : null;
            String idByName = name != null ? MODIFIER_NAME_MAP.get(name) : null;

            if (idByUuid != null) {
                m.putString("id", idByUuid);
                m.remove("uuid");
                m.remove("name");
                dedup.put(idByUuid, m);
            } else if (idByName != null) {
                FastCompoundTag existing = dedup.get(idByName);
                if (existing == null) {
                    m.putString("id", idByName);
                    m.remove("uuid");
                    m.remove("name");
                    dedup.put(idByName, m);
                } else {
                    double prev = existing.getDouble("amount", 0.0);
                    double cur = m.getDouble("amount", 0.0);
                    existing.putDouble("amount", prev + cur);
                }
            } else {
                String fallback = uuid != null
                        ? "minecraft:" + uuid.toString().toLowerCase(Locale.ROOT)
                        : "minecraft:unknown";
                m.putString("id", fallback);
                m.remove("uuid");
                m.remove("name");
                dedup.put(fallback, m);
            }
        }
        FastListTag out = new FastListTag(dedup.size(), dedup.isEmpty() ? FastTag.TAG_END : FastTag.TAG_COMPOUND);
        for (FastCompoundTag v : dedup.values()) {
            out.add(v);
        }
        return out;
    }

    private static void fixAttributePrefixes(FastListTag attrs) {
        if (attrs == null || attrs.isEmpty()) {
            return;
        }
        int n = attrs.size();
        for (int i = 0; i < n; i++) {
            if (attrs.get(i) instanceof FastCompoundTag attr) {
                String raw = attr.getString("id");
                if (raw != null) {
                    String fixed = stripAttributePrefix(raw);
                    if (!fixed.equals(raw)) {
                        attr.putString("id", fixed);
                    }
                }
            }
        }
    }

    private static String stripAttributePrefix(String raw) {
        String ns = ensureNamespaced(raw);
        for (String prefix : ATTRIBUTE_PREFIXES) {
            if (ns.startsWith(prefix)) {
                return "minecraft:" + ns.substring(prefix.length());
            }
        }
        return raw;
    }

    private static void fixAttributeBaseValue41870(FastCompoundTag entity, String entityId) {
        double oldVal;
        double newVal;
        switch (entityId) {
            case "minecraft:villager", "minecraft:bee", "minecraft:allay" -> {
                oldVal = 48.0;
                newVal = 16.0;
            }
            case "minecraft:llama" -> {
                oldVal = 40.0;
                newVal = 16.0;
            }
            case "minecraft:piglin_brute" -> {
                oldVal = 16.0;
                newVal = 12.0;
            }
            case "minecraft:warden" -> {
                oldVal = 16.0;
                newVal = 24.0;
            }
            default -> {
                return;
            }
        }
        FastListTag attrs = entity.getList("attributes");
        if (attrs == null || attrs.isEmpty()) {
            return;
        }
        int n = attrs.size();
        for (int i = 0; i < n; i++) {
            if (attrs.get(i) instanceof FastCompoundTag attr) {
                String attrId = attr.getString("id");
                if (attrId != null && "minecraft:follow_range".equals(ensureNamespaced(attrId))) {
                    double base = attr.getDouble("base", 0.0);
                    if (base == oldVal) {
                        attr.putDouble("base", newVal);
                    }
                }
            }
        }
    }

    private static void fixDropChances42930(FastCompoundTag entity) {
        FastListTag armor = entity.getList("ArmorDropChances");
        FastListTag hand = entity.getList("HandDropChances");
        FastTag bodyRaw = entity.get("body_armor_drop_chance");

        FastCompoundTag out = new FastCompoundTag(7);
        if (armor != null) {
            for (int i = 0; i < 4 && i < armor.size(); i++) {
                float f = armor.get(i) instanceof FastNumericTag n ? n.floatValue() : DEFAULT_DROP_CHANCE;
                if (f != DEFAULT_DROP_CHANCE) {
                    out.putFloat(ARMOR_SLOTS[i], f);
                }
            }
        }
        if (hand != null) {
            for (int i = 0; i < 2 && i < hand.size(); i++) {
                float f = hand.get(i) instanceof FastNumericTag n ? n.floatValue() : DEFAULT_DROP_CHANCE;
                if (f != DEFAULT_DROP_CHANCE) {
                    out.putFloat(HAND_SLOTS[i], f);
                }
            }
        }
        if (bodyRaw instanceof FastNumericTag n) {
            float f = n.floatValue();
            if (f != DEFAULT_DROP_CHANCE) {
                out.putFloat("body", f);
            }
        }

        entity.remove("ArmorDropChances");
        entity.remove("HandDropChances");
        entity.remove("body_armor_drop_chance");
        if (!out.isEmpty()) {
            entity.put("drop_chances", out);
        }
    }

    private static void fixSaddleSlot43000(FastCompoundTag entity, String id) {
        switch (id) {
            case "minecraft:horse", "minecraft:skeleton_horse", "minecraft:zombie_horse",
                    "minecraft:donkey", "minecraft:mule", "minecraft:camel",
                    "minecraft:llama", "minecraft:trader_llama" -> {
                FastTag saddleItem = entity.remove("SaddleItem");
                if (saddleItem != null) {
                    entity.put("saddle", saddleItem);
                    setSaddleDropChance(entity);
                }
            }
            case "minecraft:pig", "minecraft:strider" -> {
                boolean hasSaddle = entity.getBoolean("Saddle", false);
                entity.remove("Saddle");
                if (hasSaddle) {
                    FastCompoundTag saddle = new FastCompoundTag(2);
                    saddle.put("id", TAG_SADDLE);
                    saddle.put("count", TAG_ONE_INT);
                    entity.put("saddle", saddle);
                    setSaddleDropChance(entity);
                }
            }
            default -> {
            }
        }
    }

    private static void setSaddleDropChance(FastCompoundTag entity) {
        FastCompoundTag dc = entity.getCompound("drop_chances");
        if (dc == null) {
            dc = new FastCompoundTag(1);
            entity.put("drop_chances", dc);
        }
        dc.put("saddle", TAG_SADDLE_DROP_CHANCE);
    }

    private static void fixEquipment43010(FastCompoundTag entity) {
        FastListTag armor = entity.getList("ArmorItems");
        FastListTag hand = entity.getList("HandItems");
        FastTag body = entity.get("body_armor_item");
        FastTag saddle = entity.get("saddle");

        if (armor == null && hand == null && body == null && saddle == null
                && !entity.containsKey("ArmorItems") && !entity.containsKey("HandItems")
                && !entity.containsKey("body_armor_item") && !entity.containsKey("saddle")) {
            return;
        }

        FastCompoundTag equipment = new FastCompoundTag(8);
        if (armor != null) {
            for (int i = 0; i < 4 && i < armor.size(); i++) {
                putIfNonEmptyItem(equipment, ARMOR_SLOTS[i], armor.get(i));
            }
        }
        if (hand != null) {
            for (int i = 0; i < 2 && i < hand.size(); i++) {
                putIfNonEmptyItem(equipment, HAND_SLOTS[i], hand.get(i));
            }
        }
        putIfNonEmptyItem(equipment, "body", body);
        putIfNonEmptyItem(equipment, "saddle", saddle);

        // Vanilla EquipmentFormatFix leaves ArmorItems, HandItems, body_armor_item, and saddle in
        // the entity remainder rather than removing them.
        if (!equipment.isEmpty()) {
            entity.put("equipment", equipment);
        }
    }

    private static void putIfNonEmptyItem(FastCompoundTag equipment, String slot, FastTag raw) {
        if (raw == null) {
            return;
        }
        if (raw instanceof FastStringTag s) {
            FastCompoundTag item = new FastCompoundTag(2);
            item.putString("id", s.value());
            item.put("count", TAG_ONE_INT);
            equipment.put(slot, item);
        } else if (raw instanceof FastCompoundTag c && c.containsKey("id")) {
            equipment.put(slot, c.copy());
        }
    }

    private static void packBlockPos(
            FastCompoundTag tag, String xKey, String yKey, String zKey, String dstKey) {
        if (tag.get(xKey) instanceof FastNumericTag x
                && tag.get(yKey) instanceof FastNumericTag y
                && tag.get(zKey) instanceof FastNumericTag z) {
            tag.remove(xKey);
            tag.remove(yKey);
            tag.remove(zKey);
            tag.put(dstKey, FastIntArrayTag.of(new int[]{x.intValue(), y.intValue(), z.intValue()}));
        }
    }

    // -------------------------------------------------------------------------
    // Block entity upgrade 3839 -> 4671
    // -------------------------------------------------------------------------

    private static void upgradeBlockEntity(FastCompoundTag be) {
        FastCompoundTag comps = be.getCompound("components");
        if (comps != null && !comps.isEmpty()) {
            upgradeDataComponents(comps);
        }
        upgradeTextField(be, "CustomName");
        upgradeTextField(be, "custom_name");
        upgradeTextField(be, "LastOutput");

        // 40680 ContainerBlockEntityLockPredicateFix + 41760 InvalidBlockEntityLockFix.
        FastTag rawLock = be.remove("Lock");
        if (rawLock != null) {
            FastCompoundTag converted = fixLock40680(rawLock);
            if (converted != null) {
                be.put("lock", converted);
            }
        }
        FastTag existingLock = be.get("lock");
        if (existingLock != null && isBrokenLock41760(existingLock)) {
            be.remove("lock");
        }

        String rawId = be.getString("id");
        if (rawId == null) {
            return;
        }
        String id = ensureNamespaced(rawId);
        if (!id.equals(rawId)) {
            be.putString("id", id);
        }

        switch (id) {
            case "minecraft:jukebox" -> {
                // 39450 JukeboxTicksSinceSongStartedFix.
                long tickCount = be.getLong("TickCount", 0L);
                long startTick = be.getLong("RecordStartTick", 0L);
                be.remove("IsPlaying");
                be.remove("TickCount");
                be.remove("RecordStartTick");
                long diff = tickCount - startTick;
                if (diff > 0L) {
                    be.put("ticks_since_song_started", FastLongTag.valueOf(diff));
                }
                upgradeItemField(be, "RecordItem");
            }
            case "minecraft:furnace", "minecraft:smoker", "minecraft:blast_furnace" -> {
                // 41810 BlockEntityFurnaceBurnTimeFix.
                renameField(be, "CookTime", "cooking_time_spent");
                renameField(be, "CookTimeTotal", "cooking_total_time");
                renameField(be, "BurnTime", "lit_time_remaining");
                FastTag rem = be.get("lit_time_remaining");
                if (rem != null) {
                    be.put("lit_total_time", rem.copy());
                }
                upgradeItemList(be.getList("Items"));
            }
            case "minecraft:barrel", "minecraft:brewing_stand", "minecraft:campfire", "minecraft:chest",
                    "minecraft:chiseled_bookshelf", "minecraft:crafter", "minecraft:dispenser",
                    "minecraft:dropper", "minecraft:hopper", "minecraft:shulker_box",
                    "minecraft:trapped_chest" ->
                    upgradeItemList(be.getList("Items"));
            case "minecraft:sign", "minecraft:hanging_sign" -> {
                upgradeSignSide(be.getCompound("front_text"));
                upgradeSignSide(be.getCompound("back_text"));
            }
            case "minecraft:beehive" -> upgradeBees(be.getList("bees"));
            case "minecraft:brushable_block", "minecraft:decorated_pot" -> upgradeItemField(be, "item");
            case "minecraft:lectern" -> upgradeItemField(be, "Book");
            case "minecraft:mob_spawner" -> upgradeSpawner(be, "SpawnData", "SpawnPotentials");
            case "minecraft:trial_spawner" -> {
                upgradeSpawner(be, "spawn_data", "spawn_potentials");
                upgradeSpawner(be, "SpawnData", "SpawnPotentials");
            }
            case "minecraft:piston" -> fixBlockState(be.getCompound("blockState"));
            case "minecraft:jigsaw" -> {
                String fs = be.getString("final_state");
                if (fs != null) {
                    String fixed = fixFlatBlockState4541(fs);
                    if (!fixed.equals(fs)) {
                        be.putString("final_state", fixed);
                    }
                }
            }
            case "minecraft:vault" -> {
                FastCompoundTag cfg = be.getCompound("config");
                if (cfg != null) {
                    upgradeItemField(cfg, "key_item");
                }
                FastCompoundTag sd = be.getCompound("server_data");
                if (sd != null) {
                    upgradeItemList(sd.getList("items_to_eject"));
                }
                FastCompoundTag sh = be.getCompound("shared_data");
                if (sh != null) {
                    upgradeItemField(sh, "display_item");
                }
            }
            default -> {
            }
        }
    }

    private static void upgradeSignSide(FastCompoundTag side) {
        if (side == null) {
            return;
        }
        upgradeTextList(side.getList("messages"));
        upgradeTextList(side.getList("filtered_messages"));
    }

    private static void upgradeBees(FastListTag bees) {
        if (bees == null || bees.isEmpty()) {
            return;
        }
        int n = bees.size();
        for (int i = 0; i < n; i++) {
            if (bees.get(i) instanceof FastCompoundTag b) {
                FastCompoundTag ed = b.getCompound("entity_data");
                if (ed != null) {
                    upgradeEntityTree(ed);
                }
            }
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
            if (recipes.get(i) instanceof FastCompoundTag t) {
                upgradeItemField(t, "buy");
                upgradeItemField(t, "buyB");
                upgradeItemField(t, "sell");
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
            for (int i = 0; i < sp.size(); i++) {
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
    // Items & data components 3839 -> 4671
    // -------------------------------------------------------------------------

    private static void upgradeItemList(FastListTag list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            FastTag el = list.get(i);
            if (el instanceof FastStringTag s) {
                FastCompoundTag expanded = new FastCompoundTag(2);
                expanded.putString("id", s.value());
                expanded.put("count", TAG_ONE_INT);
                upgradeItemStack(expanded);
                list.set(i, expanded);
            } else if (el instanceof FastCompoundTag it) {
                upgradeItemStack(it);
            }
        }
    }

    private static void upgradeItemField(FastCompoundTag owner, String key) {
        FastTag raw = owner.get(key);
        if (raw == null) {
            return;
        }
        if (raw instanceof FastStringTag s) {
            FastCompoundTag expanded = new FastCompoundTag(2);
            expanded.putString("id", s.value());
            expanded.put("count", TAG_ONE_INT);
            upgradeItemStack(expanded);
            owner.put(key, expanded);
        } else if (raw instanceof FastCompoundTag it) {
            upgradeItemStack(it);
        }
    }

    private static void upgradeItemStack(FastCompoundTag item) {
        FastCompoundTag comps = item.getCompound("components");
        if (comps != null && !comps.isEmpty()) {
            upgradeDataComponents(comps);
        }
        String rawId = item.getString("id");
        if (rawId == null) {
            return;
        }
        String nsId = ensureNamespaced(rawId);

        // 42990 EntitySpawnerItemVariantComponentFix (runs before 45410).
        if (comps != null && !comps.isEmpty()) {
            switch (nsId) {
                case "minecraft:salmon_bucket" -> fixSalmonBucket42990(comps);
                case "minecraft:axolotl_bucket" -> fixAxolotlBucket42990(comps);
                case "minecraft:tropical_fish_bucket" -> fixTropicalFishBucket42990(comps);
                case "minecraft:painting" -> fixPainting42990(comps);
                default -> {
                }
            }
        }

        // 45410 ItemRenameFix (minecraft:chain -> minecraft:iron_chain).
        if ("minecraft:chain".equals(nsId)) {
            item.put("id", TAG_IRON_CHAIN);
        } else if (!nsId.equals(rawId)) {
            item.putString("id", nsId);
        }
    }

    private static void upgradeDataComponents(FastCompoundTag comps) {
        // Pre-40590 nested item: minecraft:food.using_converts_to.
        FastCompoundTag foodPre = comps.getCompound("minecraft:food");
        if (foodPre != null) {
            upgradeItemField(foodPre, "using_converts_to");
        }

        // 39450 AttributeModifierIdFix on minecraft:attribute_modifiers.modifiers[].
        FastCompoundTag attrModsComp = comps.getCompound("minecraft:attribute_modifiers");
        if (attrModsComp != null && attrModsComp.get("modifiers") instanceof FastListTag mods) {
            attrModsComp.put("modifiers", dedupeModifiers39450(mods));
        }

        // 40550 AttributeIdPrefixFix (oldDataComponentFormat = true -> modifiers[].type).
        if (attrModsComp != null && attrModsComp.get("modifiers") instanceof FastListTag mods) {
            for (int i = 0; i < mods.size(); i++) {
                if (mods.get(i) instanceof FastCompoundTag m) {
                    String raw = m.getString("type");
                    if (raw != null) {
                        String fixed = stripAttributePrefix(raw);
                        if (!fixed.equals(raw)) {
                            m.putString("type", fixed);
                        }
                    }
                }
            }
        }

        // 40590 FoodToConsumableFix.
        FastCompoundTag food = comps.getCompound("minecraft:food");
        if (food != null) {
            float eatSecs = food.getFloat("eat_seconds", 1.6f);
            FastListTag srcEffects = food.getList("effects");
            FastListTag mappedEffects;
            if (srcEffects != null && !srcEffects.isEmpty()) {
                mappedEffects = new FastListTag(srcEffects.size(), FastTag.TAG_COMPOUND);
                for (int i = 0; i < srcEffects.size(); i++) {
                    if (srcEffects.get(i) instanceof FastCompoundTag eff) {
                        FastCompoundTag outEff = new FastCompoundTag(3);
                        outEff.put("type", TAG_APPLY_EFFECTS);
                        FastTag innerEffect = eff.get("effect");
                        if (innerEffect != null) {
                            FastListTag innerList = new FastListTag(1, innerEffect.id());
                            innerList.add(innerEffect);
                            outEff.put("effects", innerList);
                        } else {
                            outEff.put("effects", new FastListTag(FastTag.TAG_END));
                        }
                        outEff.putFloat("probability", eff.getFloat("probability", 1.0f));
                        mappedEffects.add(outEff);
                    }
                }
            } else {
                mappedEffects = new FastListTag(FastTag.TAG_END);
            }
            FastTag convertsTo = food.remove("using_converts_to");
            food.remove("eat_seconds");
            food.remove("effects");
            if (convertsTo != null) {
                comps.put("minecraft:use_remainder", convertsTo);
            }
            FastCompoundTag consumable = new FastCompoundTag(2);
            consumable.putFloat("consume_seconds", eatSecs);
            consumable.put("on_consume_effects", mappedEffects);
            comps.put("minecraft:consumable", consumable);
        }

        // 40640 FireResistantToDamageResistantComponentFix (DataComponentRemainderFix, replaceNonPrefixed=false).
        renameComponentIdNegatedOrHidden(comps, "minecraft:fire_resistant", "minecraft:damage_resistant");
        if (comps.remove("minecraft:fire_resistant") != null) {
            FastCompoundTag dr = new FastCompoundTag(1);
            dr.put("types", TAG_IS_FIRE);
            comps.put("minecraft:damage_resistant", dr);
        }

        // 40680 LockComponentPredicateFix (DataComponentRemainderFix, replaceNonPrefixed=false).
        renameComponentIdNegatedOrHidden(comps, "minecraft:lock", "minecraft:lock");
        FastTag rawLock = comps.remove("minecraft:lock");
        if (rawLock != null) {
            FastCompoundTag fixedLock = fixLock40680(rawLock);
            if (fixedLock != null) {
                comps.put("minecraft:lock", fixedLock);
            }
        }

        // 41750 EquippableAssetRenameFix + CustomModelDataExpandFix.
        FastCompoundTag equippable = comps.getCompound("minecraft:equippable");
        if (equippable != null) {
            renameField(equippable, "model", "asset_id");
        }
        FastTag cmd = comps.get("minecraft:custom_model_data");
        if (cmd != null) {
            float f = cmd instanceof FastNumericTag num ? num.floatValue() : 0.0f;
            FastListTag floats = new FastListTag(1, FastTag.TAG_FLOAT);
            floats.add(FastFloatTag.valueOf(f));
            FastCompoundTag outCmd = new FastCompoundTag(1);
            outCmd.put("floats", floats);
            comps.put("minecraft:custom_model_data", outCmd);
        }

        // 41760 InvalidLockComponentFix.
        renameComponentIdNegatedOrHidden(comps, "minecraft:lock", "minecraft:lock");
        FastTag lockAfter = comps.get("minecraft:lock");
        if (lockAfter != null && isBrokenLock41760(lockAfter)) {
            comps.remove("minecraft:lock");
        }

        // 42900 -> 42910 -> 42920 on text components inside DATA_COMPONENTS.
        upgradeTextField(comps, "minecraft:custom_name");
        upgradeTextField(comps, "minecraft:item_name");
        upgradeTextList(comps.getList("minecraft:lore"));
        FastCompoundTag book = comps.getCompound("minecraft:written_book_content");
        if (book != null) {
            FastListTag pages = book.getList("pages");
            if (pages != null && !pages.isEmpty()) {
                for (int i = 0; i < pages.size(); i++) {
                    FastTag page = pages.get(i);
                    if (page instanceof FastCompoundTag p) {
                        upgradeTextField(p, "raw");
                        upgradeTextField(p, "filtered");
                    } else {
                        FastTag up = upgradeTextValue(page);
                        if (up != page) {
                            pages.set(i, up);
                        }
                    }
                }
            }
        }

        // 43070 TooltipDisplayComponentFix (must run AFTER 40550!).
        fixTooltipDisplay43070(comps);

        // 46490 TridentAnimationFix.
        FastCompoundTag consumable = comps.getCompound("minecraft:consumable");
        if (consumable != null && "spear".equals(consumable.getString("animation"))) {
            consumable.put("animation", TAG_TRIDENT);
        }

        // Recursive V4661 DATA_COMPONENTS sub-types.
        upgradeBees(comps.getList("minecraft:bees"));
        FastCompoundTag beData = comps.getCompound("minecraft:block_entity_data");
        if (beData != null) {
            upgradeBlockEntity(beData);
        }
        upgradeItemList(comps.getList("minecraft:bundle_contents"));
        fixPredicateBlocks4541(comps.get("minecraft:can_break"));
        fixPredicateBlocks4541(comps.get("minecraft:can_place_on"));
        upgradeItemList(comps.getList("minecraft:charged_projectiles"));
        FastListTag container = comps.getList("minecraft:container");
        if (container != null && !container.isEmpty()) {
            for (int i = 0; i < container.size(); i++) {
                if (container.get(i) instanceof FastCompoundTag slot) {
                    upgradeItemField(slot, "item");
                }
            }
        }
        FastCompoundTag ed = comps.getCompound("minecraft:entity_data");
        if (ed != null) {
            upgradeEntityTree(ed);
        }
        upgradeItemField(comps, "minecraft:use_remainder");
    }

    private static void renameComponentIdNegatedOrHidden(
            FastCompoundTag comps, String oldId, String newId) {
        // Matches ExtraDataFixUtils.fixComponentsIds(dyn, rename(oldId, newId), false):
        // updates tooltip_display.hidden_components[] and only "!"-prefixed keys.
        FastCompoundTag td = comps.getCompound("minecraft:tooltip_display");
        if (td != null) {
            FastListTag hidden = td.getList("hidden_components");
            if (hidden != null && !hidden.isEmpty()) {
                for (int i = 0; i < hidden.size(); i++) {
                    if (hidden.get(i) instanceof FastStringTag s) {
                        String ns = ensureNamespaced(s.value());
                        String mapped = oldId.equals(ns) ? newId : ns;
                        if (!mapped.equals(s.value())) {
                            hidden.set(i, FastStringTag.valueOf(mapped));
                        }
                    }
                }
            }
        }

        boolean needs = false;
        for (String key : comps.keySet()) {
            if (!key.isEmpty() && key.charAt(0) == '!') {
                String base = key.substring(1);
                String ns = ensureNamespaced(base);
                String mapped = oldId.equals(ns) ? newId : ns;
                if (!mapped.equals(base)) {
                    needs = true;
                    break;
                }
            }
        }
        if (!needs) {
            return;
        }
        List<Map.Entry<String, FastTag>> snapshot = new ArrayList<>(comps.entrySet());
        comps.clear();
        for (Map.Entry<String, FastTag> e : snapshot) {
            String key = e.getKey();
            if (!key.isEmpty() && key.charAt(0) == '!') {
                String base = key.substring(1);
                String ns = ensureNamespaced(base);
                String mapped = oldId.equals(ns) ? newId : ns;
                comps.put("!" + mapped, e.getValue());
            } else {
                comps.put(key, e.getValue());
            }
        }
    }

    private static FastCompoundTag fixLock40680(FastTag raw) {
        if (!(raw instanceof FastStringTag s) || s.value().isEmpty()) {
            return null;
        }
        String src = s.value();
        StringBuilder sb = new StringBuilder(src.length() + 4);
        sb.append('"');
        for (int i = 0; i < src.length(); i++) {
            char ch = src.charAt(i);
            if (ch == '"' || ch == '\\') {
                sb.append('\\');
            }
            sb.append(ch);
        }
        sb.append('"');
        FastCompoundTag inner = new FastCompoundTag(1);
        inner.putString("minecraft:custom_name", sb.toString());
        FastCompoundTag outer = new FastCompoundTag(1);
        outer.put("components", inner);
        return outer;
    }

    private static boolean isBrokenLock41760(FastTag tag) {
        if (!(tag instanceof FastCompoundTag outer) || outer.size() != 1) {
            return false;
        }
        FastCompoundTag inner = outer.getCompound("components");
        if (inner == null || inner.size() != 1) {
            return false;
        }
        return "\"\"".equals(inner.getString("minecraft:custom_name"));
    }

    private static void fixTooltipDisplay43070(FastCompoundTag comps) {
        // Must use HashSet to match vanilla TooltipDisplayComponentFix hidden_components order.
        HashSet<String> hidden = new HashSet<>();

        fixAdventurePredicate(comps, "minecraft:can_place_on", hidden);
        fixAdventurePredicate(comps, "minecraft:can_break", hidden);
        fixSimpleTooltip(comps, "minecraft:trim", hidden);
        fixSimpleTooltip(comps, "minecraft:unbreakable", hidden);
        fixUnwrapTooltip(comps, "minecraft:dyed_color", "rgb", hidden);
        fixUnwrapTooltip(comps, "minecraft:attribute_modifiers", "modifiers", hidden);
        fixUnwrapTooltip(comps, "minecraft:enchantments", "levels", hidden);
        fixUnwrapTooltip(comps, "minecraft:stored_enchantments", "levels", hidden);
        fixUnwrapTooltip(comps, "minecraft:jukebox_playable", "song", hidden);

        boolean hideTooltip = comps.remove("minecraft:hide_tooltip") != null;
        boolean hideAdditional = comps.remove("minecraft:hide_additional_tooltip") != null;
        if (hideAdditional) {
            for (String key : CONVERTED_ADDITIONAL_TOOLTIP_TYPES) {
                if (comps.containsKey(key)) {
                    hidden.add(key);
                }
            }
        }
        if (hidden.isEmpty() && !hideTooltip) {
            return;
        }
        FastListTag hiddenList = new FastListTag(hidden.size(), hidden.isEmpty() ? FastTag.TAG_END : FastTag.TAG_STRING);
        for (String s : hidden) {
            hiddenList.add(FastStringTag.valueOf(s));
        }
        FastCompoundTag td = new FastCompoundTag(2);
        td.put("hide_tooltip", FastByteTag.valueOf(hideTooltip));
        td.put("hidden_components", hiddenList);
        comps.put("minecraft:tooltip_display", td);
    }

    private static void fixAdventurePredicate(
            FastCompoundTag comps, String key, HashSet<String> hidden) {
        FastCompoundTag comp = comps.getCompound(key);
        if (comp == null) {
            return;
        }
        FastTag predicates = comp.get("predicates");
        if (predicates == null) {
            return;
        }
        if (!comp.getBoolean("show_in_tooltip", true)) {
            hidden.add(key);
        }
        comps.put(key, predicates);
    }

    private static void fixSimpleTooltip(
            FastCompoundTag comps, String key, HashSet<String> hidden) {
        FastCompoundTag comp = comps.getCompound(key);
        if (comp == null) {
            return;
        }
        if (!comp.getBoolean("show_in_tooltip", true)) {
            hidden.add(key);
        }
        comp.remove("show_in_tooltip");
    }

    private static void fixUnwrapTooltip(
            FastCompoundTag comps, String key, String innerKey, HashSet<String> hidden) {
        FastCompoundTag comp = comps.getCompound(key);
        if (comp == null) {
            return;
        }
        if (!comp.getBoolean("show_in_tooltip", true)) {
            hidden.add(key);
        }
        comp.remove("show_in_tooltip");
        FastTag inner = comp.get(innerKey);
        if (inner != null) {
            comps.put(key, inner);
        }
    }

    private static void fixSalmonBucket42990(FastCompoundTag comps) {
        FastCompoundTag bed = comps.getCompound("minecraft:bucket_entity_data");
        if (bed == null) {
            return;
        }
        FastTag type = bed.remove("type");
        if (type != null) {
            comps.put("minecraft:salmon/size", type);
        }
    }

    private static void fixAxolotlBucket42990(FastCompoundTag comps) {
        FastCompoundTag bed = comps.getCompound("minecraft:bucket_entity_data");
        if (bed == null) {
            return;
        }
        FastTag raw = bed.remove("Variant");
        if (!(raw instanceof FastNumericTag num)) {
            return;
        }
        FastStringTag variant = switch (num.intValue()) {
            case 1 -> TAG_AXOLOTL_WILD;
            case 2 -> TAG_AXOLOTL_GOLD;
            case 3 -> TAG_AXOLOTL_CYAN;
            case 4 -> TAG_AXOLOTL_BLUE;
            default -> TAG_AXOLOTL_LUCY;
        };
        comps.put("minecraft:axolotl/variant", variant);
    }

    private static void fixTropicalFishBucket42990(FastCompoundTag comps) {
        FastCompoundTag bed = comps.getCompound("minecraft:bucket_entity_data");
        if (bed == null) {
            return;
        }
        FastTag raw = bed.remove("BucketVariantTag");
        if (!(raw instanceof FastNumericTag num)) {
            return;
        }
        int tag = num.intValue();
        String pattern = switch (tag & 0xFFFF) {
            case 1 -> "flopper";
            case 256 -> "sunstreak";
            case 257 -> "stripey";
            case 512 -> "snooper";
            case 513 -> "glitter";
            case 768 -> "dasher";
            case 769 -> "blockfish";
            case 1024 -> "brinely";
            case 1025 -> "betty";
            case 1280 -> "spotty";
            case 1281 -> "clayfish";
            default -> "kob";
        };
        comps.putString("minecraft:tropical_fish/pattern", pattern);
        comps.putString("minecraft:tropical_fish/base_color", dyeColorName((tag >> 16) & 0xFF));
        comps.putString("minecraft:tropical_fish/pattern_color", dyeColorName((tag >> 24) & 0xFF));
    }

    private static String dyeColorName(int id) {
        return switch (id) {
            case 1 -> "orange";
            case 2 -> "magenta";
            case 3 -> "light_blue";
            case 4 -> "yellow";
            case 5 -> "lime";
            case 6 -> "pink";
            case 7 -> "gray";
            case 8 -> "light_gray";
            case 9 -> "cyan";
            case 10 -> "purple";
            case 11 -> "blue";
            case 12 -> "brown";
            case 13 -> "green";
            case 14 -> "red";
            case 15 -> "black";
            default -> "white";
        };
    }

    private static void fixPainting42990(FastCompoundTag comps) {
        FastCompoundTag ed = comps.getCompound("minecraft:entity_data");
        if (ed == null || !"minecraft:painting".equals(ed.getString("id"))) {
            return;
        }
        FastTag variant = ed.remove("variant");
        FastCompoundTag remaining = ed.copy();
        remaining.remove("id");
        if (remaining.isEmpty()) {
            comps.remove("minecraft:entity_data");
        }
        if (variant != null) {
            comps.put("minecraft:painting/variant", variant);
        }
    }

    // -------------------------------------------------------------------------
    // Text components: 42900 -> 42910 -> 42920
    // -------------------------------------------------------------------------

    private static void upgradeTextList(FastListTag list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            FastTag old = list.get(i);
            FastTag updated = upgradeTextValue(old);
            if (updated != old) {
                list.set(i, updated);
            }
        }
    }

    private static void upgradeTextField(FastCompoundTag owner, String key) {
        FastTag old = owner.get(key);
        if (old == null) {
            return;
        }
        FastTag updated = upgradeTextValue(old);
        if (updated != old) {
            owner.put(key, updated);
        }
    }

    private static FastTag upgradeTextValue(FastTag tag) {
        if (tag == null) {
            return null;
        }
        if (tag instanceof FastStringTag s) {
            // 42900 UnflattenTextComponentFix (trivial JSON subset guaranteed by pre-scan).
            String raw = s.value();
            int start = 0;
            int end = raw.length();
            while (start < end && raw.charAt(start) <= ' ') {
                start++;
            }
            while (end > start && raw.charAt(end - 1) <= ' ') {
                end--;
            }
            if (start == end) {
                return s;
            }
            char first = raw.charAt(start);
            if (first == '"' && end - start >= 2 && raw.charAt(end - 1) == '"') {
                String inner = raw.substring(start + 1, end - 1);
                return inner.isEmpty() ? FastStringTag.EMPTY : FastStringTag.valueOf(inner);
            }
            if (first == '{') {
                String textVal = extractSimpleTextObjectValue(raw, start, end);
                if (textVal != null) {
                    FastCompoundTag obj = new FastCompoundTag(1);
                    obj.putString("text", textVal);
                    return obj;
                }
            }
            return s;
        }
        if (tag instanceof FastListTag list) {
            upgradeTextList(list);
            return list;
        }
        if (!(tag instanceof FastCompoundTag c)) {
            return tag;
        }

        // Note: vanilla 26.4.1 TextComponentStringifiedFlagsFix does not convert stringified flags
        // on sign, CustomName, or text_display compounds in practice (verified via Probe1206b).

        // 42910 LegacyHoverEventFix + 42920 TextComponentHoverAndClickEventFix.
        FastTag rawHover = c.remove("hoverEvent");
        if (rawHover instanceof FastCompoundTag hover) {
            String action = hover.getString("action");
            if (action == null) {
                action = "";
            }
            if ("show_text".equals(action)) {
                // 42910: rename value -> contents if value present.
                renameField(hover, "value", "contents");
                // 42920: rename contents -> value.
                renameField(hover, "contents", "value");
                upgradeTextField(hover, "value");
            } else if ("show_item".equals(action)) {
                FastCompoundTag contents = hover.remove("contents") instanceof FastCompoundTag cc ? cc : null;
                if (contents != null) {
                    copyField(contents, "id", hover);
                    copyField(contents, "count", hover);
                    copyField(contents, "components", hover);
                }
                upgradeItemStack(hover);
            } else if ("show_entity".equals(action)) {
                FastCompoundTag contents = hover.remove("contents") instanceof FastCompoundTag cc ? cc : null;
                if (contents != null) {
                    copyField(contents, "id", hover);
                    copyField(contents, "type", hover);
                    copyField(contents, "name", hover);
                }
                renameField(hover, "id", "uuid");
                renameField(hover, "type", "id");
                upgradeTextField(hover, "name");
            }
            c.put("hover_event", hover);
        } else if (rawHover != null) {
            c.put("hover_event", rawHover);
        } else if (c.get("hover_event") instanceof FastCompoundTag modernHover) {
            String action = modernHover.getString("action");
            if ("show_text".equals(action)) {
                upgradeTextField(modernHover, "value");
            } else if ("show_item".equals(action)) {
                upgradeItemStack(modernHover);
            } else if ("show_entity".equals(action)) {
                upgradeTextField(modernHover, "name");
            }
        }

        FastTag rawClick = c.remove("clickEvent");
        if (rawClick instanceof FastCompoundTag click) {
            FastCompoundTag fixedClick = fixClickEvent42920(click);
            if (fixedClick != null) {
                c.put("click_event", fixedClick);
            }
        } else if (rawClick != null) {
            c.put("click_event", rawClick);
        }

        upgradeTextList(c.getList("extra"));
        upgradeTextField(c, "separator");
        return c;
    }

    private static FastCompoundTag fixClickEvent42920(FastCompoundTag click) {
        String action = click.getString("action");
        if (action == null) {
            action = "";
        }
        String value = click.getString("value");
        if (value == null) {
            value = "";
        }
        return switch (action) {
            case "open_url" -> {
                if (!validateUri(value)) {
                    yield null;
                }
                renameField(click, "value", "url");
                yield click;
            }
            case "open_file" -> {
                renameField(click, "value", "path");
                yield click;
            }
            case "run_command", "suggest_command" -> {
                if (!validateChat(value)) {
                    yield null;
                }
                renameField(click, "value", "command");
                yield click;
            }
            case "change_page" -> {
                FastTag rawVal = click.get("value");
                Integer page = parseOldPage(rawVal);
                if (page == null) {
                    yield null;
                }
                click.remove("value");
                click.putInt("page", Math.max(1, page));
                yield click;
            }
            default -> click;
        };
    }

    private static Integer parseOldPage(FastTag rawVal) {
        if (rawVal instanceof FastNumericTag n) {
            return n.intValue();
        }
        if (rawVal instanceof FastStringTag s) {
            try {
                return Integer.parseInt(s.value());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean validateUri(String value) {
        try {
            String scheme = new URI(value).getScheme();
            if (scheme == null) {
                return false;
            }
            String lower = scheme.toLowerCase(Locale.ROOT);
            return "http".equals(lower) || "https".equals(lower);
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static boolean validateChat(String value) {
        int n = value.length();
        for (int i = 0; i < n; i++) {
            char ch = value.charAt(i);
            if (ch == 167 || ch < 32 || ch == 127) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Block states & helpers: 42940, 43050, 45410
    // -------------------------------------------------------------------------

    private static void fixBlockState(FastCompoundTag state) {
        if (state == null) {
            return;
        }
        String rawName = state.getString("Name");
        if (rawName == null) {
            return;
        }
        String ns = ensureNamespaced(rawName);
        FastCompoundTag props = state.getCompound("Properties");

        // 42940 creaking_heart active -> creaking_heart_state.
        if ("minecraft:creaking_heart".equals(ns) && props != null) {
            FastTag active = props.remove("active");
            if (active != null) {
                String val = active instanceof FastStringTag s ? s.value() : "";
                props.put("creaking_heart_state", "true".equals(val) ? TAG_AWAKE : TAG_UPROOTED);
            }
        }
        // 43050 test_block test_block_mode -> mode.
        if ("minecraft:test_block".equals(ns) && props != null) {
            renameField(props, "test_block_mode", "mode");
        }
        // 45410 chain -> iron_chain.
        if ("minecraft:chain".equals(ns)) {
            state.put("Name", TAG_IRON_CHAIN);
        }
    }

    private static void fixPredicateBlocks4541(FastTag raw) {
        FastListTag predicates;
        if (raw instanceof FastListTag list) {
            predicates = list;
        } else if (raw instanceof FastCompoundTag comp) {
            predicates = comp.getList("predicates");
        } else {
            return;
        }
        if (predicates == null || predicates.isEmpty()) {
            return;
        }
        for (int i = 0; i < predicates.size(); i++) {
            if (predicates.get(i) instanceof FastCompoundTag pred) {
                fixBlocksField4541(pred);
            }
        }
    }

    private static void fixBlocksField4541(FastCompoundTag pred) {
        FastTag raw = pred.get("blocks");
        if (raw instanceof FastStringTag s) {
            String fixed = renameBlock4541(s.value());
            if (!fixed.equals(s.value())) {
                pred.putString("blocks", fixed);
            }
        } else if (raw instanceof FastListTag list) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) instanceof FastStringTag s) {
                    String fixed = renameBlock4541(s.value());
                    if (!fixed.equals(s.value())) {
                        list.set(i, FastStringTag.valueOf(fixed));
                    }
                }
            }
        }
    }

    private static String renameBlock4541(String raw) {
        String ns = ensureNamespaced(raw);
        return "minecraft:chain".equals(ns) ? "minecraft:iron_chain" : ns;
    }

    private static String fixFlatBlockState4541(String state) {
        int bracket = state.indexOf('[');
        if (bracket < 0) {
            String ns = ensureNamespaced(state);
            return "minecraft:chain".equals(ns) ? "minecraft:iron_chain" : state;
        }
        String name = state.substring(0, bracket);
        String ns = ensureNamespaced(name);
        return "minecraft:chain".equals(ns) ? "minecraft:iron_chain" + state.substring(bracket) : state;
    }

    private static void renameField(FastCompoundTag tag, String oldKey, String newKey) {
        FastTag val = tag.remove(oldKey);
        if (val != null) {
            tag.put(newKey, val);
        }
    }

    private static void copyField(FastCompoundTag src, String key, FastCompoundTag dst) {
        FastTag val = src.get(key);
        if (val != null) {
            dst.put(key, val);
        }
    }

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
