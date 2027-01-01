# Vanilla Minecraft Java Edition 26.4.1 Save-Upgrade Specification

Clean-room behavioral specification derived from bytecode inspection and standalone execution checks against Minecraft Java Edition `26.4.1` (no Mojang source code or game assets reproduced).

## 1. Version Metadata & Standalone DFU Initialization

| Field | `1.21.11` | `26.4.1` |
| --- | --- | --- |
| `world_version` (`DataVersion`) | `4671` | `5141` |
| `series_id` | `main` | `main` |
| `protocol_version` | `774` | `779` |
| `java_version` | `21` | `25` |
| Obfuscation | Obfuscated | Unobfuscated |
| `FileFixerUpper` introduced | No | Yes (at `4772`) |
| Storage format version (`level.dat` `version`) | `19133` (Anvil) | `19133` (Anvil) |

- **Key libraries** (from `META-INF/libraries.list`): `com.mojang:datafixerupper:11.0.22`, `at.yawk.lz4:lz4-java:1.12.1-mojang`, `it.unimi.dsi:fastutil:8.5.19`, `commons-io:commons-io:2.22.0`, `com.google.guava:guava:33.8.0-jre`, `org.slf4j:slf4j-api:2.0.20`.
- **Standalone DFU initialization**: `DataFixers.getDataFixer()` and `DataFixers.getFileFixer()` work **without** `Bootstrap.bootStrap()`, registries, or worldgen.
  - The **only** required prerequisite is `SharedConstants.tryDetectVersion()`. Calling `DataFixers.getDataFixer()` before it throws `IllegalStateException: Game version not set` from `DataFixers.<clinit>`.
  - Observed cold startup in this environment (4-core VM): `SharedConstants.tryDetectVersion()` ~2.76 s, `DataFixers.getDataFixer()` ~1.13 s (calls `DataFixerBuilder.build()`), `DataFixers.getFileFixer()` ~0.001 ms (already constructed in `<clinit>`).
  - Smoke-tested: `DataFixTypes.CHUNK.updateToCurrentVersion(df, tag, 3700)` succeeded with zero bootstrap.
  - Note: `ChunkGenerator.getTypeNameForDataFixer()` does touch `BuiltInRegistries.CHUNK_GENERATOR` when called on live generator objects, so a standalone upgrader should supply the `__context` tag directly (`dimension`, optional `generator` identifier string).

## 2. `net.minecraft.server.Main` Execution Sequence

Relevant CLI flags: `--forceUpgrade`, `--eraseCache`, `--recreateRegionFiles`, `--universe` (default `.`), `--world` (overrides `level-name`), `--safeMode`, `--nogui`, `--initSettings`.

1. `SharedConstants.tryDetectVersion()`, parse flags, `CrashReport.preload()`, `Bootstrap.bootStrap()`, `Bootstrap.validate()`, `Util.startTimerHackThread()`.
2. Load/save `server.properties`, call `RegionFileVersion.configure(regionFileCompression)` (default `region-file-compression` is `deflate`, ID `2`), verify `eula.txt`.
3. Open `LevelStorageSource.validateAndCreateAccess(levelName)`.
4. If `level.dat` exists:
   - Read raw tag via `getUnfixedDataTagWithFallback()` (`NbtIo.readCompressed` with `uncompressedQuota` = 100 MiB; reads `Data` compound).
   - Build `LevelSummary` via `fixAndGetSummaryFromTag`:
     - `requiresManualConversion`: true when storage `version` is `19132` (McRegion) rather than `19133` (Anvil); server aborts if true.
     - `isCompatible`: `DataVersion.series` must equal current `series` (`"main"`); server aborts if false (unless `DEBUG_OPEN_INCOMPATIBLE_WORLDS` is enabled).
   - **Unconditionally** (even without `--forceUpgrade`!) run `DataFixers.getFileFixer().fix(levelStorageAccess, unfixedDataTag, upgradeProgress)`.
5. Build `PackRepository` and load datapacks/registries (`WorldLoader.load` -> `LevelStorageSource.getLevelDataAndDimensions`).
   - `getLevelDataAndDimensions` asserts `!requiresFileFixing(dataVersion)` (throws `IllegalStateException` if file fixing was skipped).
   - Reads `data/minecraft/world_gen_settings.dat` via `readExistingSavedData` (upgraded through `DataFixTypes.SAVED_DATA_WORLD_GEN_SETTINGS`; falls back to default if missing).
   - Parses `LevelSettings` and `PrimaryLevelData` from the updated `level.dat` `Data` tag.
6. If `--forceUpgrade` **or** `--recreateRegionFiles` is set:
   - Run `WorldUpgrader(levelStorageAccess, DataFixers.getDataFixer(), registries, eraseCache, recreateRegionFiles)` and wait until `isFinished()` (polls every 1000 ms).
   - Note: `--recreateRegionFiles` implies running `WorldUpgrader` even if `--forceUpgrade` is omitted.
7. Call `levelStorageAccess.saveDataTag(worldData)` (writes `level.dat` atomically via temp file; sets `Version`, `version_history`, `DataVersion`, `LastPlayed`, `version=19133`, `ServerBrands`, `WasModded`, `removed_features` if non-empty, `GameType`, `spawn`, `Time`, `LevelName`, `allowCommands`, `initialized`, `difficulty_settings`, and `singleplayer_uuid` if non-null).
8. **Important baseline-harness quirk**: `Main` does **not** exit after `--forceUpgrade` finishes! It immediately proceeds to `MinecraftServer.spin(...)` and starts the dedicated server (which must be sent `stop` to terminate cleanly, and server startup/shutdown may touch additional files or timestamps).

## 3. `FileFixerUpper` Pipeline (Structural File Migration)

`FileFixerUpper` was introduced at version **`4772`**. Worlds from any version `< 4772` (including `1.21.11` = `4671`, `1.20.6`, `1.20.4`, `1.16.5`, `1.12.2`) are mapped by `worldVersionToFileFixerVersion(v)`:

- If `v < 4772`: returns `0` (so **all** registered `FileFix`es run in version order).
- If `v >= 4772`: returns `v` (only `FileFix`es with `fixVersion > v && fixVersion <= targetVersion` run).

`requiresFileFixing(v)` is true iff `worldVersionToFileFixerVersion(v) < latestFileFixerVersion` (`4899` in `26.4.1`).

### Execution & Atomicity
- Stages changes inside `<world>/filefix/cow` using a virtual `CopyOnWriteFileSystem`, then materializes `<world>/filefix/new_world`. Tracks interrupted non-hardlink moves in `<world>/filefix/upgrade_in_progress.json`.
- Detects `atomicMove` and `hardLinks` capabilities; requires atomic move support. Uses hardlinks when available, otherwise move-with-retry and revert on error.
- Swaps old world out to a sibling backup path and moves `new_world` into place, then deletes old `level.dat` and `level.dat_old`.
- Before finishing `applyFileFixers`, it:
  1. Reads `<cow>/level.dat` (`defaultQuota` = 2 MiB), updates `Data` with `DataFixTypes.LEVEL` to `targetVersion` (`5141`), stamps `DataVersion`, `LastPlayed` (current epoch ms), and `Version` (`Name`, `Id`, `Snapshot`, `Series`), and writes it back compressed (`NbtIo.writeCompressed`).
  2. Deletes `level.dat_old` and `session.lock` if present.
- After swapping in the fixed world, `FileFixerUpper.fix()` re-reads `level.dat` (`getUnfixedDataTag(false)`), runs `DataFixTypes.LEVEL.updateToCurrentVersion(...)`, stamps `DataVersion`/`LastPlayed`/`Version` again, and returns that `Dynamic<?>` to `Main` (it does not write it a second time directly; `Main` writes `level.dat` later via `saveDataTag`).

### Registered `FileFix`es in `26.4.1` (Exact Execution Order)

| Version | `FileFix` | Exact Behavior |
| --- | --- | --- |
| `1493` | `LegacyStructureFileFix` | Runs **before** dimension folders move (`OLD_OVERWORLD` = `.`, `OLD_NETHER` = `DIM-1`, `OLD_END` = `DIM1`). Reads legacy saved-data `.dat` files (`SAVED_DATA_STRUCTURE_FEATURE_INDICES`): Overworld reads `data/{Monument,Stronghold,Mineshaft,Temple,Mansion}.dat`; Nether reads `{data,DIM-1/data}/Fortress.dat`; End reads `{data,DIM1/data}/EndCity.dat`. Maps child piece IDs `Iglu`→`Igloo`, `TeDP`→`Desert_Pyramid`, `TeJP`→`Jungle_Pyramid`, `TeSH`→`Swamp_Hut` when updating the start `id`. Records each start at `(ChunkX, ChunkZ)` and adds index references for the `(2×8+1)²` square `[x-8..x+8] × [z-8..z+8]`. Upgrades touched chunks via `ChunkNbt` (`sync=false`, `defaultVersion=-1`, `targetVersion=1493`, context `{dimension, generator}` where Overworld maps `level.dat`'s `generatorName`: `flat`→`minecraft:flat`, `debug_all_block_states`→`minecraft:debug`, else `minecraft:noise`; Nether/End always `minecraft:noise`). Merges into `Level.Structures.Starts` and `Level.Structures.References` (long arrays) in sorted region order (max 8 concurrent futures). |
| `4772` | `ResourcePackLocationFileFix` | Moves `resources.zip` → `resourcepacks/resources.zip` (if present). |
| `4772` | `DimensionStorageFileFix` | See exact move table below. Fails with `FileAlreadyExistsException` if destination exists. |
| `4772` | `PlayerStorageFileFix` | Moves `advancements` → `players/advancements`, `playerdata` → `players/data`, `stats` → `players/stats`. |
| `4772` | `LevelDatToSavedDataFileFix` | Reads `level.dat` (upgraded via `DataFixTypes.LEVEL` to `4772`), extracts keys to separate GZip `.dat` files (wrapped `{data: <val>, DataVersion: 4772}`), removes those keys from `level.dat`, and writes `level.dat` back with `DataVersion: 4772`. Details below. |
| `4772` | `RemoveObsoleteFilesFileFix` | Deletes (if file or empty dir / `.DS_Store`-only dir): `data/villages.dat`, `data/villages_end.dat`, `data/villages_nether.dat`, `data/advancements`, `data/functions`, and for each name in `Monument`, `Stronghold`, `Mineshaft`, `Temple`, `Mansion`, `Village`, `Fortress`, `EndCity`: `data/<name>.dat` and `data/<name>_index.dat`. |
| `4773` | `GeneratedStructuresRenameFileFix` | For each namespace directory `<ns>` under `generated/`: moves `generated/<ns>/structures` → `generated/<ns>/structure`. |
| `4899` | `ReenableSpectatorsGenerateChunksInHardcoreWorldsFileFix` | Reads `level.dat` (upgraded to `4899`). If `singleplayer_uuid` is present **and** `difficulty_settings.hardcore` is `true`, reads `data/minecraft/game_rules.dat` (upgraded to `4899`); if present and key `"minecraft:spectators_generate_chunks"` exists, sets it to `true` and writes back with `DataVersion: 4899`. |

#### `DimensionStorageFileFix` (`4772`) Exact Move Table
1. Inside every discovered dimension's `data/` folder (`dimensions/<ns>/<path>/data`, defaulting to `dimensions/minecraft/{overworld,the_nether,the_end}/data` if `dimensions/` is absent or empty):
   - `chunks.dat` → `minecraft/chunk_tickets.dat`
   - `raids.dat` → `minecraft/raids.dat`
   - `world_border.dat` → `minecraft/world_border.dat`
2. Group move for legacy dimension data folders:
   - `data/` → `dimensions/minecraft/overworld/data/minecraft/`
   - `DIM-1/data/` → `dimensions/minecraft/the_nether/data/minecraft/`
   - `DIM1/data/` → `dimensions/minecraft/the_end/data/minecraft/`
   Moving: `chunks.dat` → `chunk_tickets.dat`, `raids.dat` → `raids.dat`, `raids_end.dat` → `raids.dat`, `world_border.dat` → `world_border.dat`.
3. Delete empty (or `.DS_Store`-only) directories: `DIM1/data`, `DIM-1/data`.
4. Inside root `data/`:
   - `scoreboard.dat` → `minecraft/scoreboard.dat`
   - `stopwatches.dat` → `minecraft/stopwatches.dat`
   - `command_storage_([a-z0-9_.-]+)\.dat` → `$1/command_storage.dat`
   - `idcounts.dat` → `minecraft/maps/last_id.dat`
   - `map_(\d+)\.dat` → `minecraft/maps/$1.dat`
   - `random_sequences.dat` → `minecraft/random_sequences.dat`
5. Group move for chunk storage folders:
   - `./{region,entities,poi}` → `dimensions/minecraft/overworld/{region,entities,poi}`
   - `DIM-1/{region,entities,poi}` → `dimensions/minecraft/the_nether/{region,entities,poi}`
   - `DIM1/{region,entities,poi}` → `dimensions/minecraft/the_end/{region,entities,poi}`
6. Delete empty (or `.DS_Store`-only) directories: `DIM-1`, `DIM1`.

#### `LevelDatToSavedDataFileFix` (`4772`) Exact Extractions
From `level.dat` `Data` (after DFU `LEVEL` update to `4772`):

| Source Key in `Data` | Destination Path | Notes |
| --- | --- | --- |
| `dragon_fight` | `dimensions/minecraft/the_end/data/minecraft/ender_dragon_fight.dat` | Wrapped `{data, DataVersion: 4772}` |
| `Player` | `players/data/00000000-0000-0000-0000-000000000000.dat` (only if `Player.UUID` absent!) | Upgraded via `DataFixTypes.PLAYER` to `4772` with `DataVersion: 4772` (not wrapped in `data`). Sets `singleplayer_uuid` to existing `Player.UUID` or `Util.NIL_UUID` int-array; removes `Player`. |
| `wandering_trader_migration_data` | `data/minecraft/wandering_trader.dat` | Wrapped `{data, DataVersion: 4772}` |
| `CustomBossEvents` | `data/minecraft/custom_boss_events.dat` | Wrapped `{data, DataVersion: 4772}` |
| `weather_data` | `data/minecraft/weather.dat` | Wrapped `{data, DataVersion: 4772}` |
| `scheduled_events` | `data/minecraft/scheduled_events.dat` | Wrapped `{data, DataVersion: 4772}` |
| `world_border` | `dimensions/minecraft/{overworld,the_nether,the_end}/data/minecraft/world_border.dat` | Copies into all 3 dims; divides `center_x` and `center_z` (if present, as double) by `1.0` (overworld/end) or `8.0` (nether). |
| `game_rules` | `data/minecraft/game_rules.dat` | Wrapped `{data, DataVersion: 4772}` |
| `world_gen_settings` | `data/minecraft/world_gen_settings.dat` | Explicitly upgraded from source `Data`'s `DataVersion` via `DataFixTypes.WORLD_GEN_SETTINGS` to `4772`, wrapped `{data, DataVersion: 4772}`. |
| `world_clocks` | `data/minecraft/world_clocks.dat` | Wrapped `{data, DataVersion: 4772}` |

## 4. `WorldUpgrader` & `RegionStorageUpgrader` Pipeline

`WorldUpgrader` operates on the **post-FileFix** directory layout using `DimensionType.getStorageFolder(levelKey, worldRoot)`, which resolves to `dimensions/<namespace>/<path>/`.

- Dimensions processed: the unmodifiable set derived from `Registries.LEVEL_STEM` element IDs (iteration order of the registry lookup).
- Storage categories processed **sequentially in exact order**:
  1. **`entities`**: `DataFixTypes.ENTITY_CHUNK`, `type="entities"`, `folderName="entities"`, `defaultVersion=-1`, `contextTag=null`, no tag modifiers.
  2. **`poi`**: `DataFixTypes.POI_CHUNK`, `type="poi"`, `folderName="poi"`, `defaultVersion=1945`, `contextTag=null`, no tag modifiers.
  3. **`region`**: `DataFixTypes.CHUNK`, `type="chunk"`, `folderName="region"`, `defaultVersion=-1`, `contextTag={dimension: "<dim_id>", generator: "<gen_type_id>"}` (generator omitted if absent), plus one `TagModifier` keyed at `currentVersion` (`5141`):
     - If `eraseCache == true`: `WorldUpgrader.verifyChunkPosAndEraseCache`.
     - If `eraseCache == false`: `WorldUpgrader.verifyChunkPos`.
- At the end of `work()`, `overworldSavedDataStorage.saveAndJoin()` is called (no data is written into it by `WorldUpgrader` itself; appears vestigial after `LegacyStructureFileFix` replaced `LegacyStructureDataHandler`).
- Vanilla runs **single-threaded** on one daemon thread (`World Upgrader #%d`) backed by `IOWorker` with **`sync = true` (`StandardOpenOption.DSYNC`)** for both `SimpleRegionStorage` and `RecreatingSimpleRegionStorage`!

### File Discovery & Chunk Enumeration
- Scans `<dimDir>/<folderName>` for files ending in `.mca` matching `^r\.(-?[0-9]+)\.(-?[0-9]+)\.mca$`.
- Opens each `.mca` with `RegionFile(..., sync=true)` and iterates `x = 0..31`, `z = 0..31` (local X outer, local Z inner).
- Includes a chunk slot iff `RegionFile.doesChunkExist(pos)` is true:
  - Header offset `!= 0`, sector >= 2, `numSectors > 0`, `sector * 4096 <= fileSize`.
  - Chunk's 5-byte sector header is readable.
  - For external chunks (`(versionByte & 0x80) != 0`): `(versionByte & 0x7F)` is a valid `RegionFileVersion` ID **and** `c.<chunkX>.<chunkZ>.mcc` is a regular file.
  - For internal chunks: `versionByte` is a valid `RegionFileVersion` ID, `declaredLen != 0`, and `(declaredLen - 1) <= numSectors * 4096` (non-negative).
- Region files with 0 valid chunks are skipped (and not rewritten even with `--recreateRegionFiles`).

### Per-Chunk Processing (`tryProcessOnePosition` & `upgradeChunkTag`)
1. Read chunk `CompoundTag` (returns early / skipped if missing).
2. Read `rawVersion = NbtUtils.getDataVersion(tag)` (defaults to `-1` if `DataVersion` tag absent).
3. `targetVersion = 5141`.
4. For each `TagModifier` entry `(modVer, modifier)` in sorted key order (empty for `entities`/`poi`; `{5141: modifier}` for `region`):
   - Call `upgradeChunkTag(tag, defaultVersion, contextTag, modVer)`:
     - Computes `inputVersion = NbtUtils.getDataVersion(tag, defaultVersion)`.
     - **If `inputVersion >= modVer`, returns `tag` unchanged** (does not call DFU, does not rewrite `DataVersion`).
     - Otherwise: puts `__context` = `contextTag` (if non-null) on `tag`, runs `dataFixType.update(fixer, tag, inputVersion, modVer)`, removes `__context` from the returned tag, sets `DataVersion = modVer`.
   - Call `modifier.modifyTagAfterFix(chunkPos, tag)` and OR its boolean result into `modified`.
5. Call `upgradeChunkTag(tag, defaultVersion, contextTag, targetVersion)` (for `region`, this is a no-op because step 4 already reached `5141`).
6. `modified |= (rawVersion < targetVersion)`.
   - **Subtle `poi` edge case**: If a POI chunk lacks `DataVersion`, `rawVersion` is `-1` (`< 5141`), so `modified` is `true` and it gets written back, while DFU upgrades from `defaultVersion = 1945` → `5141`.
7. If `modified || recreateRegionFiles`: write chunk back (waits on `previousWriteFuture` first, then queues new async write) and count as **converted**. Otherwise do not write and count as **skipped**.
- **Confirmed vanilla `26.4.1` race bug (do NOT reproduce)**:
  - `RegionStorageUpgrader.upgrade()` calls `storage.close()` at the end of each `(dimension, category)` **without** joining `previousWriteFuture` (it only joins `previousWriteFuture` in `onFileFinished()` when `recreateRegionFiles == true`).
  - `IOWorker.close()` immediately sets `shutdownRequested = true` on the caller thread before calling `waitForShutdown()`.
  - `IOWorker`'s `submitTask` lambda checks `if (!shutdownRequested.get())` before executing the `FOREGROUND` `store()` lambda that inserts into `pendingWrites`.
  - If `storage.close()` sets `shutdownRequested = true` before the IO thread runs the **last** queued `store()` task for that `(dimension, category)`, that single write is **silently dropped**, leaving the last rewritten chunk in that dimension/category at its old `DataVersion` (e.g., `3700`)!
  - FastDFU must treat the missing upgrade in vanilla output as a known vanilla race bug (running vanilla with `--recreateRegionFiles` or retrying avoids it in baselines), and FastDFU's own writer must flush/join every write deterministically.

### Post-DFU Mutations (`verifyChunkPos`, `verifyChunkPosAndEraseCache`, and Other Fields)
- `verifyChunkPos(chunkPos, tag)`: reads `xPos` (default `0`) and `zPos` (default `0`); logs a warning if `(xPos, zPos) != chunkPos`. Always returns `false`.
- `verifyChunkPosAndEraseCache(chunkPos, tag)`:
  - Calls `verifyChunkPos`.
  - Removes root `Heightmaps` and `isLightOn` (sets `modified = true` if either existed).
  - Iterates `tag.getListOrEmpty("sections")`: for each element that is a `CompoundTag`, removes `BlockLight` and `SkyLight` (sets `modified = true` if any existed).
  - Returns `modified`.
- **Direct check of `Status`, `below_zero_retrogen`, `UpgradeData`, `blending_data`**: None of `WorldUpgrader`, `RegionStorageUpgrader`, or `SimpleRegionStorage` directly inspect or mutate these fields. Any changes to them come strictly from DFU chunk fixers (note `DataFixers.BLENDING_VERSION = 5122`).

### `--recreateRegionFiles` Behavior
- Uses `RecreatingSimpleRegionStorage`, reading from `<folder>` and writing to sibling `<parent>/new_<folderName>` (e.g., `new_region`, `new_entities`, `new_poi`).
- Writes every existing chunk even if already at `5141`.
- After all chunks in a region file succeed: joins `previousWriteFuture`, deletes the old `.mca`, and moves `new_<folder>/<name>.mca` to `<folder>/<name>.mca` (no copy options). If any chunk in that file returned `false`, logs an error and leaves the old `.mca` untouched.
- On `storage.close()`, closes both workers and deletes the `new_<folderName>` directory.

## 5. Storage Formats & Binary Layouts in `26.4.1`

### Save Directory Layout (Post-FileFix)
```text
<world>/
  level.dat                  (GZip NBT, root compound contains "Data")
  session.lock
  icon.png                   (optional)
  datapacks/
  resourcepacks/resources.zip
  generated/<namespace>/structure/
  data/<namespace>/          (global SavedData, e.g. minecraft/scoreboard.dat,
                              minecraft/maps/{last_id,<id>}.dat,
                              minecraft/game_rules.dat,
                              minecraft/world_gen_settings.dat,
                              minecraft/world_clocks.dat,
                              minecraft/weather.dat,
                              minecraft/custom_boss_events.dat,
                              minecraft/scheduled_events.dat,
                              minecraft/wandering_trader.dat,
                              minecraft/random_sequences.dat,
                              minecraft/stopwatches.dat,
                              <ns>/command_storage.dat)
  players/
    advancements/
    data/<uuid>.dat          (GZip NBT, root compound, DataVersion at root)
    stats/
  dimensions/<namespace>/<path>/
    region/r.<rx>.<rz>.mca   (and optional c.<cx>.<cz>.mcc)
    entities/r.<rx>.<rz>.mca
    poi/r.<rx>.<rz>.mca
    data/<namespace>/        (per-dim SavedData, e.g. minecraft/chunk_tickets.dat,
                              minecraft/raids.dat, minecraft/world_border.dat,
                              the_end: minecraft/ender_dragon_fight.dat)
```

### Region Files (`.mca` and `.mcc`)
- **Header (8192 bytes, 2 sectors of 4096 bytes)**:
  - Bytes `0..4095`: 1024 big-endian `int32` offset entries indexed by `(chunkX & 31) + (chunkZ & 31) * 32`. Packed as `(sectorNumber << 8) | numSectors` (24-bit sector number, 8-bit sector count; `0` = absent).
  - Bytes `4096..8191`: 1024 big-endian `int32` timestamps, updated on write/clear to `(int)(Util.getEpochMillis() / 1000L)`.
- **Chunk Payload (at `sectorNumber * 4096`)**:
  - 4-byte big-endian `int32`: `length = payloadBytes + 1` (includes the 1-byte version ID).
  - 1-byte `versionId` (bit 7 = `0x80` marks external `.mcc` stream).
  - `payloadBytes`: compressed NBT stream (root compound tag with empty name `""`).
- **External Chunks (`.mcc`)**:
  - Triggered when `sizeToSectors(5 + payloadBytes) >= 256` (i.e., `5 + payloadBytes > 255 * 4096 = 1,044,480` bytes).
  - `.mca` stores a 1-sector stub: `[0x00, 0x00, 0x00, 0x01, versionId | 0x80]`.
  - External file path: `<folder>/c.<chunkX>.<chunkZ>.mcc` (chunk coords, **not** region coords), containing raw compressed bytes **without** the 5-byte length+version header. Written via temp file + `REPLACE_EXISTING` move.
  - When a chunk shrinks back below threshold, its old `.mcc` is deleted on commit.
- **Sector Allocation & Padding**:
  - `sizeToSectors(n) = (n + 4095) / 4096`.
  - File length is zero-padded to a multiple of 4096 bytes on `RegionFile.close()` (writes 1 zero byte at `paddedLen - 1`).
  - `RegionFile` opens with `CREATE | READ | WRITE | DSYNC` when `sync=true` (used by `WorldUpgrader`), and calls `FileChannel.force(true)` on `flush()` and `close()`.
  - Invalid header entries (`sector < 2`, `numSectors == 0`, `sector * 4096L > fileSize`) are warned and zeroed in memory on open.

### `RegionFileVersion` Compression IDs
| ID | Option Name | Input Stream | Output Stream | Notes |
| --- | --- | --- | --- | --- |
| `1` | (none) | `GZIPInputStream` + `FastBufferedInputStream` | `GZIPOutputStream` + `BufferedOutputStream` | Read-only legacy option (cannot select in `server.properties`) |
| `2` | `deflate` | `InflaterInputStream` + `FastBufferedInputStream` | `DeflaterOutputStream` + `BufferedOutputStream` | **Default** (`DEFAULT` & `server.properties`); default `Deflater` settings |
| `3` | `none` | `FastBufferedInputStream` | `BufferedOutputStream` | Uncompressed NBT |
| `4` | `lz4` | `LZ4BlockInputStream` + `FastBufferedInputStream` | `LZ4BlockOutputStream` + `BufferedOutputStream` | `net.jpountz.lz4` (`at.yawk.lz4:lz4-java:1.12.1-mojang`, default block stream framing) |
| `127` | (none) | Throws `UnsupportedOperationException` | Throws `UnsupportedOperationException` | `VERSION_CUSTOM`; reader parses a UTF identifier and logs unrecognized/invalid custom compression, returns `null` |

### `NbtIo` & `NbtAccounter`
- Compressed files (`level.dat`, `data/*.dat`, `players/data/*.dat`): GZip (`GZIPInputStream` / `GZIPOutputStream`).
  - `NbtIo.writeCompressed(CompoundTag, Path)` and `NbtIo.write(CompoundTag, Path)` open with `SYNC | WRITE | CREATE | TRUNCATE_EXISTING`.
- Root tag of compound files/chunks: type byte (`10` = `CompoundTag`), empty Modified UTF-8 name (`0x00, 0x00` on write; skipped on read).
- Modified UTF-8 write fallback (`NbtIo.StringFallbackDataOutput`): if `DataOutput.writeUTF` throws `UTFDataFormatException` (e.g., encoded length > 65535 bytes), writes an empty string `""` instead.
- `NbtAccounter` limits:
  - `DEFAULT_NBT_QUOTA` = `2,097,152` bytes (2 MiB) — used by `FileFixerUpper.writeUpdatedLevelData`.
  - `UNCOMPRESSED_NBT_QUOTA` = `104,857,600` bytes (100 MiB) — used by `LevelStorageSource.readLevelDataTagRaw`.
  - `unlimitedHeap()` = `Long.MAX_VALUE` — used by `RegionFileStorage.read`, `RegionFileStorage.scanChunk`, `CompressedNbt.readFile`.
  - `MAX_STACK_DEPTH` = `512` in all three factories.

## 6. `level.dat`, `SavedData`, and Player Data Upgrade Timing

| Artifact | Upgraded During `FileFixerUpper`? | Upgraded During `WorldUpgrader`? | Upgraded on World Load / Lazily? |
| --- | --- | --- | --- |
| `level.dat` | Yes (if `< 4772`: DFU `LEVEL` to `4772`, extract keys, then DFU `LEVEL` to `5141`; if `>= 4772 && < 4899`: DFU `LEVEL` to `5141`). Always runs `LEVEL` to `5141` in `FileFixerUpper.fix()` and returns updated tag. | No | Yes (`Main` calls `saveDataTag` writing `Version`, `version_history`, `DataVersion`, `LastPlayed`, etc.). |
| `world_gen_settings.dat` | Extracted & upgraded to `4772` (if `< 4772`). | No | Read & upgraded to `5141` in `getLevelDataAndDimensions` (`SAVED_DATA_WORLD_GEN_SETTINGS`). |
| `game_rules.dat` | Extracted at `4772`; if singleplayer+hardcore and `< 4899`, upgraded & patched at `4899`. | No | Lazily via `SavedDataStorage` (fallback `LEGACY_DATA_VERSION = 1343`). |
| Other `SavedData` (`scoreboard`, `raids`, `maps`, `chunk_tickets`, `world_border`, `ender_dragon_fight`, etc.) | Moved to new paths; `level.dat`-extracted ones written at `4772`. | No | Lazily via `SavedDataStorage` (`LEGACY_DATA_VERSION = 1343` if missing `DataVersion`). |
| `players/data/<uuid>.dat` | Directory moved; `Player` extracted from `level.dat` only if `Player.UUID` absent (upgraded to `4772`). | No | Lazily via `PlayerDataStorage`. |
| `region/`, `entities/`, `poi/` | Directory moved (and `LegacyStructureFileFix` updates structure chunks to `1493`). | **Yes** (`entities` → `poi` → `region` to `5141`). | Also upgraded lazily on chunk read if not force-upgraded. |

## 7. Known Nondeterministic Fields (For Exact-Diff Verification)
When comparing two vanilla upgrade runs or FastDFU vs vanilla:
1. `.mca` header timestamps (bytes `4096..8191`): written as `(int)(epochMillis / 1000L)` for every rewritten chunk.
2. `level.dat` `Data.LastPlayed`: written as `epochMillis` (long).
3. Zlib/GZip framing bytes (if comparing compressed bytes directly rather than decompressed NBT payloads).
4. `.mca` sector placement/fragmentation (if comparing raw file layout rather than per-chunk NBT).
5. Note: `level.dat` `Data.version_history` appends `5141` if the last entry differs from `5141`.
6. **Vanilla `26.4.1` silent-drop race** (when `--recreateRegionFiles` is false): the last rewritten chunk per `(dimension, category)` can nondeterministically remain at its pre-upgrade `DataVersion` due to `RegionStorageUpgrader.upgrade()` closing `IOWorker` without joining `previousWriteFuture` (see §4).
