package net.notenoughminecraft.fastdfu.dfu;

import com.mojang.datafixers.DataFixer;
import com.mojang.serialization.Dynamic;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.WorldVersion;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.packs.metadata.pack.PackFormat;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.storage.DataVersion;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastNbtBridge;
import net.notenoughminecraft.fastdfu.nbt.FastNbtOps;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Standalone initializer and contention-free entry point for Minecraft 26.4.1 DataFixers.
 *
 * <p>Bypasses {@link SharedConstants#tryDetectVersion()}, full server {@code Bootstrap},
 * registries, worldgen, and {@code DataFixers.optimize()} (which shows regressions on several
 * rewrite paths and contends on global caches under multi-threading).
 */
public final class StandaloneDfu {
    public static final int TARGET_WORLD_VERSION = 5141;
    /** Minimum source DataVersion proven safe with FastNbtOps (no NbtOps.INSTANCE hardcoding). */
    public static final int FAST_NBTOPS_MIN_VERSION = 1452;
    public static final String TARGET_SERIES = "main";
    public static final int TARGET_PROTOCOL_VERSION = 779;
    public static final String TARGET_VERSION_ID = "26.4.1";
    public static final String TARGET_VERSION_NAME = "26.4.1";
    public static final boolean TARGET_STABLE = true;
    public static final int TARGET_RESOURCE_PACK_MAJOR = 104;
    public static final int TARGET_RESOURCE_PACK_MINOR = 0;
    public static final int TARGET_DATA_PACK_MAJOR = 129;
    public static final int TARGET_DATA_PACK_MINOR = 0;
    public static final String TARGET_BUILD_TIME_ISO = "2026-12-17T14:34:37+00:00";

    private static volatile DataFixer dataFixer;
    private static volatile double initMs;

    private static final Set<PrewarmKey> PREWARMED = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<PrewarmKey, Object> PREWARM_LOCKS = new ConcurrentHashMap<>();

    private record PrewarmKey(int fromVersion, int toVersion, DataFixTypes type, boolean useFastNbtOps) {
    }

    private StandaloneDfu() {
    }

    /**
     * Initializes {@link SharedConstants} with 26.4.1 metadata and loads {@link DataFixers#getDataFixer()}
     * without running {@code optimize()}. Safe to call multiple times.
     */
    public static DataFixer ensureInitialized() {
        DataFixer df = dataFixer;
        if (df != null) {
            return df;
        }
        synchronized (StandaloneDfu.class) {
            if (dataFixer != null) {
                return dataFixer;
            }
            long start = System.nanoTime();
            if (System.getProperty("log4j2.statusLoggerLevel") == null) {
                System.setProperty("log4j2.statusLoggerLevel", "OFF");
            }
            boolean versionAlreadySet;
            try {
                versionAlreadySet = SharedConstants.getCurrentVersion() != null;
            } catch (IllegalStateException e) {
                versionAlreadySet = false;
            }
            if (!versionAlreadySet) {
                WorldVersion version = new WorldVersion.Simple(
                        TARGET_VERSION_ID,
                        TARGET_VERSION_NAME,
                        new DataVersion(TARGET_WORLD_VERSION, TARGET_SERIES),
                        TARGET_PROTOCOL_VERSION,
                        PackFormat.of(TARGET_RESOURCE_PACK_MAJOR, TARGET_RESOURCE_PACK_MINOR),
                        PackFormat.of(TARGET_DATA_PACK_MAJOR, TARGET_DATA_PACK_MINOR),
                        Date.from(Instant.parse(TARGET_BUILD_TIME_ISO)),
                        TARGET_STABLE);
                SharedConstants.setVersion(version);
            }
            df = DataFixers.getDataFixer();
            initMs = (System.nanoTime() - start) / 1_000_000.0;
            dataFixer = df;
            return df;
        }
    }

    public static double initMs() {
        return initMs;
    }

    /**
     * Single-threaded rule/rewrite resolution before multi-core worker fanout so workers do not
     * contend on DFU's synchronized rule map or global {@code ConcurrentHashMap} rewrite caches.
     */
    public static void prewarm(
            Collection<Integer> fromVersions,
            int targetVersion,
            Collection<DataFixTypes> types) {
        prewarm(fromVersions, targetVersion, types, false);
    }

    /**
     * Single-threaded rule/rewrite resolution using either {@link FastNbtOps#INSTANCE} or vanilla
     * {@link NbtOps#INSTANCE} so DFU's 1-slot {@code {ops, ...}} caches are warmed for the active
     * ops before worker fanout.
     */
    public static void prewarm(
            Collection<Integer> fromVersions,
            int targetVersion,
            Collection<DataFixTypes> types,
            boolean useFastNbtOps) {
        ensureInitialized();
        if (fromVersions == null || types == null) {
            return;
        }
        for (Integer from : fromVersions) {
            if (from == null || from >= targetVersion) {
                continue;
            }
            for (DataFixTypes type : types) {
                if (type != null) {
                    prewarmSingle(from, targetVersion, type, useFastNbtOps);
                }
            }
        }
    }

    /**
     * Prewarms {@code ENTITY_CHUNK}, {@code POI_CHUNK}, and {@code CHUNK} without requiring
     * callers (such as {@code FastDfuMain}) to reference {@link DataFixTypes} directly.
     */
    public static void prewarmDefaultTypes(Collection<Integer> fromVersions, int targetVersion) {
        prewarmDefaultTypes(fromVersions, targetVersion, false);
    }

    /**
     * Prewarms {@code ENTITY_CHUNK}, {@code POI_CHUNK}, and {@code CHUNK} with the specified ops
     * without requiring callers to reference {@link DataFixTypes} directly.
     */
    public static void prewarmDefaultTypes(
            Collection<Integer> fromVersions,
            int targetVersion,
            boolean useFastNbtOps) {
        prewarm(fromVersions, targetVersion,
                java.util.List.of(DataFixTypes.ENTITY_CHUNK, DataFixTypes.POI_CHUNK, DataFixTypes.CHUNK),
                useFastNbtOps);
    }

    /**
     * Prewarms {@code ENTITY_CHUNK} and {@code CHUNK} without requiring callers to reference
     * {@link DataFixTypes} directly.
     */
    public static void prewarmChunkAndEntityTypes(
            Collection<Integer> fromVersions,
            int targetVersion,
            boolean useFastNbtOps) {
        prewarm(fromVersions, targetVersion,
                java.util.List.of(DataFixTypes.ENTITY_CHUNK, DataFixTypes.CHUNK),
                useFastNbtOps);
    }

    /**
     * Prewarms {@code POI_CHUNK} without requiring callers to reference {@link DataFixTypes}
     * directly.
     */
    public static void prewarmPoiTypes(
            Collection<Integer> fromVersions,
            int targetVersion,
            boolean useFastNbtOps) {
        prewarm(fromVersions, targetVersion,
                java.util.List.of(DataFixTypes.POI_CHUNK),
                useFastNbtOps);
    }

    /**
     * Ensures the DFU rule and type rewrite for {@code (fromVersion, toVersion, type)} has been
     * computed exactly once, serializing only threads racing on the very first unseen key.
     */
    public static void prewarmIfNeeded(int fromVersion, int toVersion, DataFixTypes type) {
        prewarmIfNeeded(fromVersion, toVersion, type, false);
    }

    /**
     * Ensures the DFU rule, type rewrite, and ops-specific caches for
     * {@code (fromVersion, toVersion, type, useFastNbtOps)} have been computed exactly once,
     * serializing only threads racing on the very first unseen key.
     */
    public static void prewarmIfNeeded(
            int fromVersion,
            int toVersion,
            DataFixTypes type,
            boolean useFastNbtOps) {
        if (fromVersion >= toVersion) {
            return;
        }
        PrewarmKey key = new PrewarmKey(fromVersion, toVersion, type, useFastNbtOps);
        if (PREWARMED.contains(key)) {
            return;
        }
        prewarmSingle(fromVersion, toVersion, type, useFastNbtOps);
    }

    private static void prewarmSingle(
            int fromVersion,
            int toVersion,
            DataFixTypes type,
            boolean useFastNbtOps) {
        PrewarmKey key = new PrewarmKey(fromVersion, toVersion, type, useFastNbtOps);
        if (PREWARMED.contains(key)) {
            return;
        }
        Object lock = PREWARM_LOCKS.computeIfAbsent(key, _ -> new Object());
        synchronized (lock) {
            if (PREWARMED.contains(key)) {
                return;
            }
            DataFixer df = ensureInitialized();
            try {
                // Warm with the active DynamicOps (FastNbtOps vs NbtOps) so 1-slot {ops, ...}
                // caches in Fold/Comp/Apply match worker execution on chunk #1.
                if (useFastNbtOps) {
                    FastCompoundTag skeleton = buildFastPrewarmSkeleton(type, fromVersion, toVersion);
                    type.update(df, new Dynamic<>(FastNbtOps.INSTANCE, skeleton), fromVersion, toVersion);
                } else {
                    CompoundTag skeleton = buildPrewarmSkeleton(type, fromVersion, toVersion);
                    type.update(df, new Dynamic<>(NbtOps.INSTANCE, skeleton), fromVersion, toVersion);
                }
            } catch (RuntimeException ignored) {
                // Some fixers assume optional structures; caches populated up to the failure point
                // are still safe and real chunks will run normally.
            } finally {
                PREWARMED.add(key);
                PREWARM_LOCKS.remove(key, lock);
            }
        }
    }

    private static final int MAX_ENRICHED_PREWARM_TARGET = 3839;

    private static CompoundTag buildPrewarmSkeleton(DataFixTypes type, int fromVersion, int toVersion) {
        boolean enrich = fromVersion >= FAST_NBTOPS_MIN_VERSION && toVersion <= MAX_ENRICHED_PREWARM_TARGET;
        CompoundTag tag = new CompoundTag();
        if (type == DataFixTypes.CHUNK) {
            if (fromVersion < 2844) {
                CompoundTag level = new CompoundTag();
                level.putInt("xPos", 0);
                level.putInt("zPos", 0);
                if (enrich) {
                    level.putString("Status", "empty");
                    net.minecraft.nbt.ListTag entities = new net.minecraft.nbt.ListTag();
                    CompoundTag pig = new CompoundTag();
                    pig.putString("id", "minecraft:pig");
                    entities.add(pig);
                    level.put("Entities", entities);
                    net.minecraft.nbt.ListTag tileEntities = new net.minecraft.nbt.ListTag();
                    CompoundTag chest = new CompoundTag();
                    chest.putString("id", "minecraft:chest");
                    chest.putInt("x", 0);
                    chest.putInt("y", 0);
                    chest.putInt("z", 0);
                    tileEntities.add(chest);
                    level.put("TileEntities", tileEntities);
                    CompoundTag ctx = new CompoundTag();
                    ctx.putString("dimension", "minecraft:overworld");
                    tag.put("__context", ctx);
                }
                tag.put("Level", level);
            } else {
                tag.putInt("xPos", 0);
                tag.putInt("zPos", 0);
                if (enrich) {
                    tag.putString("Status", "minecraft:empty");
                    net.minecraft.nbt.ListTag entities = new net.minecraft.nbt.ListTag();
                    CompoundTag pig = new CompoundTag();
                    pig.putString("id", "minecraft:pig");
                    entities.add(pig);
                    tag.put("entities", entities);
                    net.minecraft.nbt.ListTag blockEntities = new net.minecraft.nbt.ListTag();
                    CompoundTag chest = new CompoundTag();
                    chest.putString("id", "minecraft:chest");
                    chest.putInt("x", 0);
                    chest.putInt("y", 0);
                    chest.putInt("z", 0);
                    blockEntities.add(chest);
                    tag.put("block_entities", blockEntities);
                    CompoundTag ctx = new CompoundTag();
                    ctx.putString("dimension", "minecraft:overworld");
                    tag.put("__context", ctx);
                }
            }
        } else if (type == DataFixTypes.ENTITY_CHUNK && enrich) {
            net.minecraft.nbt.ListTag entities = new net.minecraft.nbt.ListTag();
            CompoundTag pig = new CompoundTag();
            pig.putString("id", "minecraft:pig");
            entities.add(pig);
            tag.put("Entities", entities);
        } else if (type == DataFixTypes.WORLD_GEN_SETTINGS) {
            tag.put("dimensions", new CompoundTag());
        } else if (type == DataFixTypes.SAVED_DATA_WORLD_GEN_SETTINGS) {
            CompoundTag data = new CompoundTag();
            data.put("dimensions", new CompoundTag());
            tag.put("data", data);
        }
        return tag;
    }

    private static FastCompoundTag buildFastPrewarmSkeleton(DataFixTypes type, int fromVersion, int toVersion) {
        boolean enrich = fromVersion >= FAST_NBTOPS_MIN_VERSION && toVersion <= MAX_ENRICHED_PREWARM_TARGET;
        FastCompoundTag tag = new FastCompoundTag();
        if (type == DataFixTypes.CHUNK) {
            if (fromVersion < 2844) {
                FastCompoundTag level = new FastCompoundTag(enrich ? 8 : 2);
                level.putInt("xPos", 0);
                level.putInt("zPos", 0);
                if (enrich) {
                    level.putString("Status", "empty");
                    FastListTag entities = new FastListTag(1, FastTag.TAG_COMPOUND);
                    FastCompoundTag pig = new FastCompoundTag(1);
                    pig.putString("id", "minecraft:pig");
                    entities.add(pig);
                    level.put("Entities", entities);
                    FastListTag tileEntities = new FastListTag(1, FastTag.TAG_COMPOUND);
                    FastCompoundTag chest = new FastCompoundTag(4);
                    chest.putString("id", "minecraft:chest");
                    chest.putInt("x", 0);
                    chest.putInt("y", 0);
                    chest.putInt("z", 0);
                    tileEntities.add(chest);
                    level.put("TileEntities", tileEntities);
                    FastCompoundTag ctx = new FastCompoundTag(1);
                    ctx.putString("dimension", "minecraft:overworld");
                    tag.put("__context", ctx);
                }
                tag.put("Level", level);
            } else {
                tag.putInt("xPos", 0);
                tag.putInt("zPos", 0);
                if (enrich) {
                    tag.putString("Status", "minecraft:empty");
                    FastListTag entities = new FastListTag(1, FastTag.TAG_COMPOUND);
                    FastCompoundTag pig = new FastCompoundTag(1);
                    pig.putString("id", "minecraft:pig");
                    entities.add(pig);
                    tag.put("entities", entities);
                    FastListTag blockEntities = new FastListTag(1, FastTag.TAG_COMPOUND);
                    FastCompoundTag chest = new FastCompoundTag(4);
                    chest.putString("id", "minecraft:chest");
                    chest.putInt("x", 0);
                    chest.putInt("y", 0);
                    chest.putInt("z", 0);
                    blockEntities.add(chest);
                    tag.put("block_entities", blockEntities);
                    FastCompoundTag ctx = new FastCompoundTag(1);
                    ctx.putString("dimension", "minecraft:overworld");
                    tag.put("__context", ctx);
                }
            }
        } else if (type == DataFixTypes.ENTITY_CHUNK && enrich) {
            FastListTag entities = new FastListTag(1, FastTag.TAG_COMPOUND);
            FastCompoundTag pig = new FastCompoundTag(1);
            pig.putString("id", "minecraft:pig");
            entities.add(pig);
            tag.put("Entities", entities);
        } else if (type == DataFixTypes.WORLD_GEN_SETTINGS) {
            tag.put("dimensions", new FastCompoundTag());
        } else if (type == DataFixTypes.SAVED_DATA_WORLD_GEN_SETTINGS) {
            FastCompoundTag data = new FastCompoundTag(1);
            data.put("dimensions", new FastCompoundTag());
            tag.put("data", data);
        }
        return tag;
    }

    /**
     * Upgrades a vanilla {@link CompoundTag} from {@code fromVersion} to {@code toVersion}.
     * Returns {@code tag} unchanged when {@code fromVersion >= toVersion}.
     */
    public static CompoundTag upgrade(
            DataFixTypes type,
            CompoundTag tag,
            int fromVersion,
            int toVersion) {
        if (fromVersion >= toVersion) {
            return tag;
        }
        DataFixer df = ensureInitialized();
        prewarmIfNeeded(fromVersion, toVersion, type, false);
        return type.update(df, tag, fromVersion, toVersion);
    }

    /**
     * Upgrades a {@link FastCompoundTag} from {@code fromVersion} to {@code toVersion}, either
     * directly through {@link FastNbtOps#INSTANCE} or via {@link FastNbtBridge} + vanilla
     * {@link NbtOps#INSTANCE}.
     */
    public static FastCompoundTag upgradeFast(
            DataFixTypes type,
            FastCompoundTag tag,
            int fromVersion,
            int toVersion,
            boolean useFastNbtOps) {
        if (fromVersion >= toVersion) {
            return tag;
        }
        DataFixer df = ensureInitialized();
        prewarmIfNeeded(fromVersion, toVersion, type, useFastNbtOps);
        if (useFastNbtOps) {
            Dynamic<FastTag> out = type.update(
                    df,
                    new Dynamic<>(FastNbtOps.INSTANCE, tag),
                    fromVersion,
                    toVersion);
            FastTag value = out.getValue();
            if (value instanceof FastCompoundTag fct) {
                return fct;
            }
            throw new IllegalStateException(
                    "DFU update via FastNbtOps returned non-compound tag: " + (value == null ? "null" : value.getClass().getName()));
        }
        CompoundTag vanilla = FastNbtBridge.toVanilla(tag);
        CompoundTag upgraded = type.update(df, vanilla, fromVersion, toVersion);
        return FastNbtBridge.fromVanilla(upgraded);
    }
}
