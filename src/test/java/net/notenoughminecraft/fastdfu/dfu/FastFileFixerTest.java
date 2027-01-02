package net.notenoughminecraft.fastdfu.dfu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link FastFileFixer} {@code level.dat} update handling across version boundaries.
 */
class FastFileFixerTest {
    private static final int TARGET = StandaloneDfu.TARGET_WORLD_VERSION;
    private static final long FIXED_EPOCH_MS = 1_798_790_000_000L;
    private static final long OLD_EPOCH_MS = 1_700_000_000_000L;

    @TempDir
    Path tempDir;

    @Test
    void updatesLevelDatForVersionsAtOrAbove4899AndBelowTarget() throws IOException {
        for (int sourceVersion : new int[] {FastFileFixer.HARDCORE_SPECTATOR_FIX_VERSION, 5000, TARGET - 1}) {
            Path worldDir = tempDir.resolve("world-" + sourceVersion);
            Files.createDirectories(worldDir);
            writeMinimalLevelDat(worldDir, sourceVersion, OLD_EPOCH_MS, true);
            writeWorldGenSettings(worldDir, sourceVersion, "minecraft:flat");
            Files.writeString(worldDir.resolve("level.dat_old"), "stale");
            Files.writeString(worldDir.resolve("session.lock"), "lock");

            FastFileFixer.FileFixResult result = FastFileFixer.run(worldDir, TARGET, 4, FIXED_EPOCH_MS, true);

            assertEquals(sourceVersion, result.initialDataVersion());
            assertTrue(result.fileFixesRan());
            assertEquals("minecraft:flat", result.dimensionGenerators().get("minecraft:overworld"));
            assertFalse(Files.exists(worldDir.resolve("level.dat_old")));
            assertFalse(Files.exists(worldDir.resolve("session.lock")));

            FastCompoundTag updated = readLevelData(worldDir);
            assertTargetMetadata(updated);
            FastListTag emptyStrings = updated.getList("EmptyStrings");
            assertNotNull(emptyStrings);
            assertEquals(FastTag.TAG_STRING, emptyStrings.elementType());
        }
    }

    @Test
    void skipsLevelDatUpdateWhenAlreadyAtTargetVersion() throws IOException {
        Path worldDir = tempDir.resolve("world-target");
        Files.createDirectories(worldDir);
        writeMinimalLevelDat(worldDir, TARGET, OLD_EPOCH_MS, false);
        writeWorldGenSettings(worldDir, TARGET, "minecraft:noise");
        Files.writeString(worldDir.resolve("level.dat_old"), "keep");
        Files.writeString(worldDir.resolve("session.lock"), "keep");

        FastFileFixer.FileFixResult result = FastFileFixer.run(worldDir, TARGET, 4, FIXED_EPOCH_MS, true);

        assertEquals(TARGET, result.initialDataVersion());
        assertFalse(result.fileFixesRan());
        assertEquals("minecraft:noise", result.dimensionGenerators().get("minecraft:overworld"));
        assertTrue(Files.exists(worldDir.resolve("level.dat_old")));
        assertTrue(Files.exists(worldDir.resolve("session.lock")));

        FastCompoundTag data = readLevelData(worldDir);
        assertEquals(TARGET, data.getInt("DataVersion", -1));
        assertEquals(OLD_EPOCH_MS, data.getLong("LastPlayed", -1L));
    }

    @Test
    void doesNotRerun4772FileFixesForDataVersion4772() throws IOException {
        Path worldDir = tempDir.resolve("world-4772");
        Files.createDirectories(worldDir);
        writeMinimalLevelDat(worldDir, FastFileFixer.FILE_FIXER_INTRODUCED_VERSION, OLD_EPOCH_MS, false);
        writeWorldGenSettings(worldDir, FastFileFixer.FILE_FIXER_INTRODUCED_VERSION, "minecraft:noise");
        Files.writeString(worldDir.resolve("resources.zip"), "untouched");

        FastFileFixer.FileFixResult result = FastFileFixer.run(worldDir, TARGET, 4, FIXED_EPOCH_MS, true);

        assertEquals(FastFileFixer.FILE_FIXER_INTRODUCED_VERSION, result.initialDataVersion());
        assertTrue(result.fileFixesRan());
        assertTrue(Files.exists(worldDir.resolve("resources.zip")));
        assertFalse(Files.exists(worldDir.resolve("resourcepacks/resources.zip")));
        assertTargetMetadata(readLevelData(worldDir));
    }

    @Test
    void updatesLevelDatVia4671FastPath() throws IOException {
        Path worldDir = tempDir.resolve("world-4671");
        Files.createDirectories(worldDir);
        writeMinimalLevelDat(worldDir, 4671, OLD_EPOCH_MS, false);
        Files.writeString(worldDir.resolve("level.dat_old"), "stale");
        Files.writeString(worldDir.resolve("session.lock"), "lock");

        FastFileFixer.FileFixResult result = FastFileFixer.run(worldDir, TARGET, 4, FIXED_EPOCH_MS, true);

        assertEquals(4671, result.initialDataVersion());
        assertTrue(result.fileFixesRan());
        assertFalse(Files.exists(worldDir.resolve("level.dat_old")));
        assertFalse(Files.exists(worldDir.resolve("session.lock")));
        assertTargetMetadata(readLevelData(worldDir));
    }

    private static void writeMinimalLevelDat(
            Path worldDir, int dataVersion, long lastPlayed, boolean includeEmptyStringList) throws IOException {
        FastCompoundTag data = new FastCompoundTag();
        data.putInt("DataVersion", dataVersion);
        data.putLong("LastPlayed", lastPlayed);
        FastCompoundTag version = new FastCompoundTag(4);
        version.putString("Name", "old");
        version.putInt("Id", dataVersion);
        version.putBoolean("Snapshot", false);
        version.putString("Series", "main");
        data.put("Version", version);
        if (includeEmptyStringList) {
            data.put("EmptyStrings", new FastListTag(0, FastTag.TAG_STRING));
        }
        FastCompoundTag root = new FastCompoundTag(1);
        root.put("Data", data);
        FastFileFixer.writeCompressedFastTagAtomic(worldDir.resolve("level.dat"), root, 4);
    }

    private static void writeWorldGenSettings(Path worldDir, int dataVersion, String generatorType) throws IOException {
        FastCompoundTag gen = new FastCompoundTag(1);
        gen.putString("type", generatorType);
        FastCompoundTag overworld = new FastCompoundTag(1);
        overworld.put("generator", gen);
        FastCompoundTag dims = new FastCompoundTag(1);
        dims.put("minecraft:overworld", overworld);
        FastCompoundTag wgsData = new FastCompoundTag(1);
        wgsData.put("dimensions", dims);
        FastCompoundTag wrapper = new FastCompoundTag(2);
        wrapper.put("data", wgsData);
        wrapper.putInt("DataVersion", dataVersion);
        FastFileFixer.writeCompressedFastTagAtomic(
                worldDir.resolve("data/minecraft/world_gen_settings.dat"), wrapper, 4);
    }

    private static FastCompoundTag readLevelData(Path worldDir) throws IOException {
        FastCompoundTag root = FastFileFixer.readCompressedFastTag(worldDir.resolve("level.dat"), 1024L * 1024L);
        FastCompoundTag data = root.getCompound("Data");
        assertNotNull(data);
        return data;
    }

    private static void assertTargetMetadata(FastCompoundTag data) {
        assertEquals(TARGET, data.getInt("DataVersion", -1));
        assertEquals(FIXED_EPOCH_MS, data.getLong("LastPlayed", -1L));
        FastCompoundTag version = data.getCompound("Version");
        assertNotNull(version);
        assertEquals(StandaloneDfu.TARGET_VERSION_NAME, version.getString("Name"));
        assertEquals(TARGET, version.getInt("Id", -1));
        assertEquals(!StandaloneDfu.TARGET_STABLE, version.getBoolean("Snapshot", true));
        assertEquals(StandaloneDfu.TARGET_SERIES, version.getString("Series"));
    }
}
