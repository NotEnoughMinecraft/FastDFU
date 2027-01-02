package net.notenoughminecraft.fastdfu.nbt;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;

/**
 * Interned table of common Minecraft chunk/entity/POI/block-state NBT keys with
 * pre-encoded Modified UTF-8 headers {@code [len_hi, len_lo, ...utf8_bytes]},
 * cached {@link FastStringTag} instances for zero-alloc {@link FastNbtOps} map iteration,
 * and zero-allocation lookup directly from raw byte slices.
 */
final class FastKeyCache {
    private static final String[] COMMON_KEYS = {
            "",
            // Core chunk / root / meta
            "DataVersion",
            "sections",
            "block_states",
            "palette",
            "Name",
            "Properties",
            "data",
            "biomes",
            "block_entities",
            "entities",
            "Heightmaps",
            "isLightOn",
            "BlockLight",
            "SkyLight",
            "id",
            "x",
            "y",
            "z",
            "xPos",
            "yPos",
            "zPos",
            "Status",
            "status",
            "UpgradeData",
            "blending_data",
            "structures",
            "starts",
            "References",
            "Starts",
            "block_ticks",
            "fluid_ticks",
            "InhabitedTime",
            "LastUpdate",
            "Y",
            "Position",
            "keepPacked",
            "below_zero_retrogen",
            "noise_biomes",
            "retrogen",
            // Scheduled tick entries (dominant in 1.12.2 & 1.21.11 chunks)
            "p",
            "t",
            "i",
            // Legacy (1.12.2 - 1.17) chunk & entity keys
            "Level",
            "Blocks",
            "Add",
            "Biomes",
            "Entities",
            "Sections",
            "TileEntities",
            "TileTicks",
            "LiquidTicks",
            "ToBeTicked",
            "PostProcessing",
            "Lights",
            "CarvingMasks",
            "LightPopulated",
            "HeightMap",
            "TerrainPopulated",
            "Palette",
            "BlockStates",
            "V",
            "Base",
            "UUIDMost",
            "UUIDLeast",
            "HurtByTimestamp",
            "Attributes",
            "Modifiers",
            "Amount",
            "Operation",
            "Invulnerable",
            "FallFlying",
            "ForcedAge",
            "source_x",
            "source_z",
            "delta_y",
            // Entity / item / POI keys
            "Records",
            "Valid",
            "pos",
            "type",
            "free_tickets",
            "components",
            "count",
            "Slot",
            "Items",
            "Pos",
            "Motion",
            "Rotation",
            "UUID",
            // Heightmap keys
            "MOTION_BLOCKING",
            "MOTION_BLOCKING_NO_LEAVES",
            "OCEAN_FLOOR",
            "WORLD_SURFACE",
            "WORLD_SURFACE_WG",
            "OCEAN_FLOOR_WG",
            // level.dat / DFU context keys
            "Data",
            "Version",
            "Id",
            "Series",
            "Snapshot",
            "__context",
            "dimension",
            "generator",
            // Common block-state property keys
            "waterlogged",
            "distance",
            "persistent",
            "axis",
            "east",
            "south",
            "north",
            "west",
            "up",
            "down",
            "level",
            "age",
            "berries",
            "facing",
            "half",
            "shape",
            "open",
            "powered",
            "lit",
            "snowy",
            "stage",
            "moisture",
            "hanging",
            "attached",
            "in_wall",
            "triggered",
            "locked",
            "extended",
            "short",
            "occupied",
            "part",
            "eye",
            "has_book",
            "signal_fire",
            "instrument",
            "note",
            "rotation",
            "delay",
            "mode",
            "inverted",
            "power",
            "honey_level",
            "charges",
            "layers",
            "pickles",
            "eggs",
            "bites",
            "cauldron",
            // Common entity / item / block-entity keys (1.17.1+ & Greenfield-like dense worlds)
            "CustomName",
            "ArmorItems",
            "HandItems",
            "ArmorDropChances",
            "HandDropChances",
            "Passengers",
            "Brain",
            "memories",
            "Tags",
            "Fire",
            "Air",
            "Health",
            "FallDistance",
            "OnGround",
            "PortalCooldown",
            "DeathTime",
            "HurtTime",
            "AbsorptionAmount",
            "PersistenceRequired",
            "CanPickUpLoot",
            "LeftHanded",
            "Item",
            "Count",
            "tag",
            "Damage",
            "Enchantments",
            "AttributeModifiers",
            "RepairCost",
            "Unbreakable",
            "display",
            "Lore",
            "Facing",
            "TileX",
            "TileY",
            "TileZ",
            "ItemRotation",
            "ItemDropChance",
            "Fixed",
            "Invisible",
            "Motive",
            "Small",
            "NoBasePlate",
            "ShowArms",
            "Pose",
            "Marker",
            "DisabledSlots",
            "NoGravity",
            "Silent",
            "Glowing",
            "Age",
            "Variant",
            "Color",
            "Owner",
            "ActiveEffects",
            "Amplifier",
            "Duration",
            "Ambient",
            "ShowParticles",
            "ShowIcon",
            "Potion",
            "VillagerData",
            "Offers",
            "Recipes",
            "buy",
            "buyB",
            "sell",
            "uses",
            "maxUses",
            "xp",
            "priceMultiplier",
            "demand",
            "specialPrice",
            "rewardExp",
            "profession",
            "BlockState",
            "block_state",
            "CustomModelData"
    };

    private static final int TABLE_SIZE = 1024; // Power of 2, > 3x entries for minimal probing.
    private static final int TABLE_MASK = TABLE_SIZE - 1;
    private static final String[] BYTE_TABLE_KEYS = new String[TABLE_SIZE];
    private static final byte[][] BYTE_TABLE_RAW = new byte[TABLE_SIZE][];
    private static final String[] ID_TABLE_KEYS = new String[TABLE_SIZE];
    private static final byte[][] ID_TABLE_HEADERS = new byte[TABLE_SIZE][];
    private static final FastStringTag[] ID_TABLE_TAGS = new FastStringTag[TABLE_SIZE];
    private static final HashMap<String, byte[]> HEADER_BY_KEY = new HashMap<>(512);
    private static final HashMap<String, FastStringTag> TAG_BY_KEY = new HashMap<>(512);

    static {
        for (String key : COMMON_KEYS) {
            if (HEADER_BY_KEY.containsKey(key)) {
                continue;
            }
            byte[] utf8 = key.getBytes(StandardCharsets.UTF_8); // All entries are pure ASCII.
            byte[] header = new byte[2 + utf8.length];
            header[0] = (byte) (utf8.length >>> 8);
            header[1] = (byte) utf8.length;
            System.arraycopy(utf8, 0, header, 2, utf8.length);
            HEADER_BY_KEY.put(key, header);
            FastStringTag cachedTag = utf8.length == 0
                    ? FastStringTag.EMPTY
                    : FastStringTag.ofDecodedWithRaw(key, header, 2, utf8.length);
            TAG_BY_KEY.put(key, cachedTag);

            int slot = hashBytes(utf8, 0, utf8.length) & TABLE_MASK;
            while (BYTE_TABLE_KEYS[slot] != null) {
                slot = (slot + 1) & TABLE_MASK;
            }
            BYTE_TABLE_KEYS[slot] = key;
            BYTE_TABLE_RAW[slot] = utf8;

            int idSlot = System.identityHashCode(key) & TABLE_MASK;
            while (ID_TABLE_KEYS[idSlot] != null) {
                idSlot = (idSlot + 1) & TABLE_MASK;
            }
            ID_TABLE_KEYS[idSlot] = key;
            ID_TABLE_HEADERS[idSlot] = header;
            ID_TABLE_TAGS[idSlot] = cachedTag;
        }
    }

    private FastKeyCache() {}

    static int hashBytes(byte[] data, int off, int len) {
        if (len == 0) {
            return 0;
        }
        int h;
        if (len == 1) {
            h = (data[off] & 0xFF) ^ 0x9E3779B1;
        } else if (len < 4) {
            h = ((data[off] & 0xFF)
                    | ((data[off + 1] & 0xFF) << 8)
                    | ((data[off + len - 1] & 0xFF) << 16))
                    ^ (len * 0x9E3779B1);
        } else {
            int end = off + len;
            int mid = off + (len >>> 1);
            int a = (data[off] & 0xFF)
                    | ((data[off + 1] & 0xFF) << 8)
                    | ((data[off + 2] & 0xFF) << 16)
                    | ((data[off + 3] & 0xFF) << 24);
            int c = (data[end - 4] & 0xFF)
                    | ((data[end - 3] & 0xFF) << 8)
                    | ((data[end - 2] & 0xFF) << 16)
                    | ((data[end - 1] & 0xFF) << 24);
            int d = (data[mid - 2] & 0xFF)
                    | ((data[mid - 1] & 0xFF) << 8)
                    | ((data[mid] & 0xFF) << 16)
                    | ((data[mid + 1] & 0xFF) << 24);
            h = (a * 0x9E3779B1) ^ (c * 0x85EBCA6B) ^ (d * 0xC2B2AE35) ^ len;
        }
        return h ^ (h >>> 16);
    }

    /**
     * Zero-allocation lookup of a common key directly from raw MUTF-8 bytes.
     * Returns {@code null} if not cached.
     */
    static String lookup(byte[] data, int off, int len) {
        int slot = hashBytes(data, off, len) & TABLE_MASK;
        while (true) {
            String candidate = BYTE_TABLE_KEYS[slot];
            if (candidate == null) {
                return null;
            }
            byte[] raw = BYTE_TABLE_RAW[slot];
            if (raw.length == len && bytesEqual(raw, data, off, len)) {
                return candidate;
            }
            slot = (slot + 1) & TABLE_MASK;
        }
    }

    /**
     * Returns a pre-encoded {@code [len_hi, len_lo, ...mutf8]} header for common keys, or {@code null}.
     * Uses an open-addressed identity probe first (hits immediately for canonical keys from {@link #lookup}).
     */
    static byte[] getEncodedHeader(String key) {
        int idSlot = System.identityHashCode(key) & TABLE_MASK;
        while (true) {
            String candidate = ID_TABLE_KEYS[idSlot];
            if (candidate == null) {
                return HEADER_BY_KEY.get(key);
            }
            if (candidate == key) {
                return ID_TABLE_HEADERS[idSlot];
            }
            idSlot = (idSlot + 1) & TABLE_MASK;
        }
    }

    /**
     * Returns a cached {@link FastStringTag} for common keys, avoiding allocation in {@link FastNbtOps}.
     * Uses an open-addressed identity probe first for canonical keys from {@link #lookup}.
     */
    static FastStringTag getStringTag(String key) {
        int idSlot = System.identityHashCode(key) & TABLE_MASK;
        while (true) {
            String candidate = ID_TABLE_KEYS[idSlot];
            if (candidate == null) {
                FastStringTag cached = TAG_BY_KEY.get(key);
                return cached != null ? cached : FastStringTag.valueOf(key);
            }
            if (candidate == key) {
                return ID_TABLE_TAGS[idSlot];
            }
            idSlot = (idSlot + 1) & TABLE_MASK;
        }
    }

    private static boolean bytesEqual(byte[] raw, byte[] data, int off, int len) {
        for (int i = 0; i < len; i++) {
            if (raw[i] != data[off + i]) {
                return false;
            }
        }
        return true;
    }
}
