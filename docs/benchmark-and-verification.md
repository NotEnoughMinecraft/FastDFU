# FastDFU Benchmark and Verification Report

All numbers below were measured directly on a quiet VM against Minecraft Java Edition `26.4.1` (`world_version: 5141`) using `scripts/run_e2e_suite.sh --boot-check` and `scripts/verify_diff.py`. No Minecraft jars, assets, worlds, or NBT payloads are committed to this repository; all test fixtures and run outputs live under `.local/`.

## 1. Environment & Methodology

- **Hardware**: 4 vCPU `Intel(R) Xeon(R) CPU @ 2.30GHz`, 15 GiB RAM, Linux kernel `6.18.65`
- **Toolchain**: OpenJDK 25 (FastDFU and `26.4.1`), OpenJDK 21 (`1.12.2`–`1.21.11` seed world generation — Java 8/17 not required), Python 3.12 (stdlib harness & verifier), `libdeflate 1.19` (`1.19-1build1.1`) via Java 25 Panama FFM
- **Seed worlds**: Generated via `scripts/gen_vanilla_worlds.sh` with deterministic seed `1234567890` (`default` for `<=1.18`, `minecraft:normal` for `>=1.19`), forcing chunks across Overworld, Nether, and End for `1.16.5+`:
  - `1.12.2` (`DV=1343`): 625 chunks (4.5 MiB, spawn area + `data/Mineshaft.dat` + legacy village files)
  - `1.16.5` (`DV=2586`): 1,932 chunks (12 MiB, Overworld/Nether/End + 8 POI chunks)
  - `1.20.4` (`DV=3700`): 4,404 chunks (22 MiB, 3 dims, 64 entity + 3 POI chunks)
  - `1.20.6` (`DV=3839`): 4,120 chunks (20 MiB, 3 dims, 43 entity + 1 POI chunk)
  - `1.21.11` (`DV=4671`): 4,122 chunks (20 MiB, 3 dims, 46 entity chunks, 4 empty 0-byte `poi/*.mca`)
  - `1.21.11-large` (`DV=4671`): 9,172 chunks (51 MiB, 60 `.mca` files, 16 Overworld regions, 131 entity + 37 POI chunks)
  - `26.4.1` (`DV=5141`): 4,137 chunks (21 MiB, 3 dims, 61 entity chunks)
- **Vanilla reference**: `scripts/run_vanilla_upgrade.sh --recreate-region-files` running `26.4.1` `server.jar --nogui --forceUpgrade --recreateRegionFiles`, sending `stop` upon `Done (`.
  - Why `--recreateRegionFiles` is mandatory for a deterministic vanilla reference: see Section 6 (Bug #1).
  - `upgrade_phase_ms` measures from `Forcing world upgrade!` through `World optimization finished`. `total_wall_ms` covers full process lifetime including `FileFixerUpper` and clean shutdown.
- **FastDFU command**: `java --enable-native-access=ALL-UNNAMED -Dlog4j2.statusLoggerLevel=OFF -javaagent:build/fastdfu.jar -XX:AOTCache=build/fastdfu.aot -cp ... net.notenoughminecraft.fastdfu.cli.FastDfuMain --threads 4 --deflate-level 4 --fixed-epoch-ms 1798790000000 --stats ...` (hardlink staging copy included in `TOTAL`).
- **Strict diff verifier**: `scripts/verify_diff.py` (Python 3 stdlib only, 17/17 synthetic unit tests passing in `scripts/test_verify_diff.py`). Preserves exact tag type IDs, raw IEEE-754 float/double bit patterns (`-0.0` vs `+0.0`, NaN payloads), raw Modified UTF-8/CESU-8 bytes, empty `ListTag` element types, list ordering, duplicate compound key rejection, external `.mcc` chunks, and codecs `1` (GZip), `2` (Zlib), `3` (None), and `4` (LZ4Block + XXHash32 `& 0x0FFFFFFF`). Header metadata (timestamps, compression ID, external flag, sector layout, `.dat` wrapper) is tracked separately from semantic NBT equality.

## 2. Unit Test Suites

All 4 Java test suites (`scripts/build.sh --test`) compile with zero errors/warnings and pass:

| Suite | Result |
|---|---|
| `IoCodecTest` | **20/20 passed** (libdeflate + JDK fallback, LZ4, gzip multi-member, `.mca`/`.mcc`) |
| `FastNbtTest` | **258/258 passed** (all 12 tags, raw float/double bits, MUTF-8/CESU-8, staged reads, `FastKeyCache`, `FastNbtOps`) |
| `FastPath1_21_11Test` | **300/300 passed** (all 23 `CHUNK`, 16 `ENTITY_CHUNK`, 6 `LEVEL`, `PLAYER` fixes + live schema audit) |
| `FastPath1_20_6Test` | **46/46 passed** (all 48 `CHUNK`, 47 `ENTITY_CHUNK` fixes + bailout safety + full `1.20.6` seed world) |
| `test_verify_diff.py` | **17/17 passed** |

## 3. Main Benchmark & Parity Results (4 Cores, Deflate L4, AOT)

| World | Chunks | FastPath / Bail | Vanilla `total` / `upgrade` | FastDFU `total` / `pipeline` | Speedup (`total` / `pipe`) | Throughput (`pipe`) | Peak RSS | Parity vs Vanilla |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| `1.12.2` (`1343`) | 625 | `0` / `0` | 37.28 s / 20.47 s | **14.06 s / 10.68 s** | **2.7× / 1.9×** | 58.5 ch/s (0.4 MiB/s) | 1,849 MiB | **625/625** (`mism=0`) |
| `1.16.5` (`2586`) | 1,932 | `0` / `0` | 51.83 s / 26.11 s | **10.79 s / 7.70 s** | **4.8× / 3.4×** | 250.9 ch/s (1.5 MiB/s) | 1,769 MiB | **1,932/1,932** (`mism=0`) |
| `1.20.4` (`3700`) | 4,404 | `0` / `0` | 62.44 s / 43.36 s | **8.78 s / 5.80 s** | **7.1× / 7.5×** | 758.7 ch/s (3.7 MiB/s) | 1,292 MiB | **4,404/4,404** (`mism=0`) |
| `1.20.6` (`3839`) | 4,120 | `4,119` / `0` (+1 POI) | 72.34 s / 47.06 s | **2.59 s / 0.80 s** | **28.0× / 58.6×** | **5,126.9 ch/s** (24.5 MiB/s) | 388 MiB | **4,120/4,120** (`mism=0`) |
| `1.21.11` (`4671`) | 4,122 | `4,122` / `0` | 61.58 s / 44.05 s | **0.94 s / 0.78 s** | **65.4× / 56.5×** | **5,287.2 ch/s** (24.8 MiB/s) | **264 MiB** | **4,122/4,122** (`mism=0`) |
| `1.21.11-large` (`4671`) | 9,172 | `9,135` / `0` (+37 POI) | 112.40 s / 93.33 s | **1.67 s / 1.51 s** | **67.4× / 61.9×** | **6,084.3 ch/s** (33.3 MiB/s) | **353 MiB** | **9,172/9,172** (`mism=0`) |
| `26.4.1` (`5141`, skip) | 4,137 | `0` / `0` (all skipped) | — | **0.31 s / 0.18 s** | — | **22,561.8 ch/s** (110.8 MiB/s) | **173 MiB** | **4,137/4,137** (`mism=0`) |

Total across all 7 real worlds: **28,512 / 28,512 chunks semantically identical** (`0` mismatches, `0` errors).

### Per-Stage Timing Breakdown (ms)

| World | `copy` | `init` | `fileFix` | `prewarm` | `entities` | `poi` | `region` | `pipeline` | `total` | Read → Written (MiB) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `1.12.2` | 13.5 | 775.6 | 2,857.1 | 508.5 | 0.0 | 0.0 | 10,677.9 | 10,681.9 | 14,062.8 | 4.39 → 4.52 |
| `1.16.5` | 15.2 | 768.9 | 2,375.9 | 694.5 | 0.0 | 21.8 | 7,671.1 | 7,699.8 | 10,787.5 | 11.44 → 9.45 |
| `1.20.4` | 16.9 | 730.7 | 1,908.5 | 1,051.5 | 2,840.2 | 5.4 | 2,948.6 | 5,804.8 | 8,783.5 | 21.60 → 20.52 |
| `1.20.6` | 21.4 | 762.2 | 1,761.2 | 0.0 | 28.6 | 0.9 | 763.5 | 803.6 | 2,588.0 | 19.72 → 18.84 |
| `1.21.11` | 21.5 | 0.0 | 137.7 | 0.0 | 40.8 | 0.9 | 726.0 | 779.6 | 941.6 | 19.34 → 19.28 |
| `1.21.11-large` | 33.6 | 0.0 | 123.0 | 0.0 | 59.7 | 12.2 | 1,422.9 | 1,507.5 | 1,666.8 | 50.20 → 50.21 |
| `26.4.1` | 20.3 | 0.0 | 107.1 | 0.0 | 21.9 | 0.0 | 146.5 | 183.4 | 313.6 | 20.31 → 0.00 |

### Additional Modes & Ablations

| Run | Mode / Flags | `total` | `pipeline` | Throughput | Peak RSS | Result |
|---|---|---:|---:|---:|---:|---|
| `1.21.11` | no `-javaagent`, no AOT (`copy=520.5 ms`) | 1,466.0 ms | 721 ms | 5,715.9 ch/s | 244.3 MiB | `4,122/4,122` fp, `bail=0` |
| `1.21.11` | no `-javaagent`, with AOT (`copy=557.3 ms`) | 1,570.7 ms | 779 ms | 5,294.0 ch/s | 237.6 MiB | `4,122/4,122` fp, `bail=0` |
| `1.21.11-large` | no `-javaagent`, no AOT, deflate L4 (`copy=553.6 ms`) | 2,319.7 ms | 1,523 ms | 6,021.6 ch/s | 318.8 MiB | 50.20 → 50.21 MiB (`1.000×`) |
| `1.21.11-large` | no `-javaagent`, no AOT, deflate **L1** (`copy=526.3 ms`) | 2,158.0 ms | 1,399 ms | **6,559.2 ch/s** (35.9 MiB/s) | 391.2 MiB | 50.20 → 51.39 MiB (`1.024×`) |
| `1.21.11` | `--mode exact-dfu` vs `fast` | 6,499.0 ms | 3,581 ms | 1,151.2 ch/s | 1,150.3 MiB | **57/57 files, 4,122/4,122 chunks `SEMANTIC_MATCH`** |
| `1.21.11` | `--eraseCache` (`fast` vs `exact-dfu`) | 904.1 ms vs 6,963.7 ms | 749 ms vs 3,918 ms | — | 259.1 vs 1,162.4 MiB | **57/57 files, 4,122/4,122 chunks `SEMANTIC_MATCH`** |
| `26.4.1` | `--recreateRegionFiles --compression lz4` | 921.5 ms | 774.4 ms | 5,342 ch/s | 450.3 MiB | **4,137/4,137 chunks `SEMANTIC_MATCH`** |

Note on `L1` vs `L4`: on `1.21.11-large`, `deflate -1` (L1) speeds up the region phase by ~9.0% (`1,442.0 → 1,313.4 ms`) at +2.4% output size (`50.21 → 51.39 MiB`). `L4` remains the default for parity-friendly size.

Note on non-region file diffs vs `vanilla-out/*-recreate/world`: `26.4.1`'s `Main` does not exit after `--forceUpgrade` and proceeds into `DedicatedServer`, which re-saves `level.dat` (`version_history`, `Time`, `LastPlayed`, `difficulty_settings`), `level.dat_old`, `session.lock`, and several `data/minecraft/*.dat` files (`weather`, `world_clocks`, `world_gen_settings`, `chunk_tickets`, `world_border`, `scoreboard`, `stopwatches`, `game_rules`) at `DataVersion=5141`. FastDFU stops immediately after upgrading, matching vanilla's `FileFixerUpper` outputs directly.

## 4. Determinism Verification (`--strict-all-meta`)

| Tool & World | Flag | Files | Chunks | Header / Wrapper Meta Diffs |
|---|---|---:|---:|---|
| Vanilla `1.20.4` (no recreate) | — | 44/49 match | 4,401/4,404 raw equal | 3 raced last-slot chunks (Bug #1) + `timestamps` + `LastPlayed` |
| Vanilla `1.20.4-recreate` | `--recreateRegionFiles` | 47/49 match | **4,404/4,404 raw equal** | `LastPlayed` + `timestamps` only |
| **FastDFU `1.20.4`** | `--fixed-epoch-ms 1700000000000` | **45/45 raw equal** | **4,404/4,404 raw equal** | **All `0`** (`timestamps`, `compression`, `external_flag`, `sector_layout`, `dat_wrapper`) |
| **FastDFU `1.21.11`** | `--fixed-epoch-ms 1798790000000` | **57/57 raw equal** | **4,122/4,122 raw equal** | **All `0`** |

## 5. Edge-Case Torture Suite (10 Synthetic Saves)

Generated by `scripts/gen_edge_cases.py` under `.local/runs/edge-cases/` and diffed against vanilla `26.4.1 --forceUpgrade --recreateRegionFiles` (`.local/runs/vanilla-edge-out/`). All 10 FastDFU runs exited `0` with `0` errors:

| Save | Chunks | FastDFU Time | Status vs Vanilla | Notes |
|---|---:|---:|---|---|
| `codecs` | 5/5 | 184.8 ms | **SEMANTIC_MATCH** | `gzip` (1), `zlib` (2), `none` (3), `lz4` `0x20` compressed, and `lz4` `0x10` raw all decoded and upgraded cleanly |
| `mixed-dv` | 8/8 | 3,921.7 ms | **SEMANTIC_MATCH** | Single `.mca` containing `absent(-1)`, `1343`, `1945`, `2586`, `3700`, `3839`, `4671`, `5141` |
| `poi-edge` | 5/5 | 3,153.6 ms | **SEMANTIC_MATCH** | `poi/r.0.0.mca` with `absent(-1)→1945`, `3700`, `4671`, `5141` |
| `sparse-corrupt` | 3/3 | 180.8 ms | **SEMANTIC_MATCH** | Sparse `(31,31)`, 0-byte `r.6.6.mca`, 2 valid slots + 4 corrupt header slots safely ignored |
| `filefixer-torture` | 6/6 | 5,253.0 ms | **SEMANTIC_MATCH** | `1493` (`Iglu`, `TeDP`, `TeJP`, `TeSH`, `Fortress`, `EndCity`), `4772` moves (`command_storage`, `maps/{0,last_id}`, `raids`, `chunk_tickets`, `resourcepacks/resources.zip` byte-identical, UUID-less `Player` → `00000000-...`, `world_border` nether `/8.0`), `4773` `structure/test.nbt`, `4899` `spectators_generate_chunks=1b` |
| `filefixer-player-uuid` | 1/1 | 3,959.5 ms | **SEMANTIC_MATCH** | `Player.UUID` preserved as `singleplayer_uuid`, `players/data/` empty |
| `erase-cache` | 2/2 | 192.0 ms | **SEMANTIC_MATCH** | Stripped `Heightmaps`, `isLightOn`, `BlockLight`, `SkyLight` on both `DV=4671` and `DV=5141` |
| `external-mcc` | 3/4 | 257.5 ms | **Vanilla Bug #2** | FastDFU upgraded `(0,0)` to `DV=5141` (`c.0.0.mcc`, `1,131,555 B`), kept `(1,0)` external under `keep`, deflated `(2,0)` (`1,044,480 B`) & `(3,0)` (`1,044,481 B`) inline, and deleted stale `c.3.0.mcc`. Under `--compression deflate`, `(1,0)` also shrank inline and `c.1.0.mcc` was deleted cleanly (only `c.0.0.mcc` + `r.0.0.mca` remained). |
| `nbt-edge` | 1/2 | 210.4 ms | **Lossless FastDFU** | `chunk(1,0)` (mismatched `xPos=99,zPos=-77`) warned & matched 100%; `chunk(0,0)` preserved `mutf8_nul`, `cesu8_emoji`, `max_str_65535`, `hetero_list`, `big_compound_24`. All 16 diffs are FastDFU preserving `empty_1..empty_12` list element types and `-0.0f`/`-0.0d`/`nan_f`/`nan_d` raw IEEE-754 bits, which vanilla `ListTag`/`FloatTag.valueOf`/`DoubleTag.valueOf` fold to `End(0)`/`+0.0`/canonical `NaN`. (Strings `>65535` MUTF-8 bytes cannot exist in valid on-disk binary NBT.) |
| `custom-dim` | 1/2 | 172.3 ms | **Vanilla quirk** | Overworld matched 100%; FastDFU upgraded `dimensions/testns/custom_dim/region/r.0.0.mca` to `DV=5141`, whereas vanilla `WorldUpgrader` only iterates server-loaded dimensions and left it at `4671`. |

## 6. Real Vanilla `26.4.1` Bugs Discovered During Verification

1. **Dropped last chunk write without `--recreateRegionFiles`**: `RegionStorageUpgrader.upgrade()` calls `storage.close()` at the end of each `(dimension, category)` without joining `previousWriteFuture` (it only joins inside `onFileFinished()` when `recreateRegionFiles == true`). `IOWorker.close()` sets `shutdownRequested = true` before `waitForShutdown()`, silently discarding the last queued chunk's `store()` lambda if the caller races ahead of the IO thread. Confirmed in `1.20.4` run1 vs run2 (3 dropped last-slot chunks) and eliminated in vanilla runs by passing `--recreateRegionFiles`. FastDFU's deterministic batch writer does not have this bug.
2. **Dropped external `.mcc` updates with `--recreateRegionFiles`**: In `external-mcc`, vanilla wrote the upgraded oversized chunk `[0, 0]` (`1,131,497 B`) to `new_region/c.0.0.mcc`, moved only `r.0.0.mca` back to `region/`, and left the old `DV=4671` `region/c.0.0.mcc` on disk (plus orphaned `c.1.0.mcc` and `c.3.0.mcc` after chunks deflated inline). FastDFU's `McaFile.writeAll` atomically updates `.mcc` files and deletes stale ones when chunks shrink inline.

## 7. Real Vanilla `26.4.1` Server Boot Checks

All 6 FastDFU-upgraded worlds from `scripts/run_e2e_suite.sh --boot-check` booted cleanly to `Done (...)! For help, type "help"` and stopped with `rc=0` and zero `ERROR`/`Exception`/`Corrupt`/`Failed`/`FATAL` log lines:

| World | Boot OK | Exit Code | Bad Log Lines |
|---|---|---:|---:|
| `1.12.2` | `true` | `0` | `0` |
| `1.16.5` | `true` | `0` | `0` |
| `1.20.4` | `true` | `0` | `0` |
| `1.20.6` | `true` | `0` | `0` |
| `1.21.11` | `true` | `0` | `0` |
| `1.21.11-large` | `true` | `0` | `0` |

## 8. Reproducing

```bash
./scripts/fetch-vanilla.sh
./scripts/build.sh --test --aot
python3 scripts/test_verify_diff.py
./scripts/gen_vanilla_worlds.sh
./scripts/gen_vanilla_worlds.sh --profile large 1.21.11
python3 scripts/gen_edge_cases.py
for v in 1.12.2 1.16.5 1.20.4 1.20.6 1.21.11 1.21.11-large; do
  ./scripts/run_vanilla_upgrade.sh --name "${v}-recreate" --recreate-region-files ".local/runs/seed-worlds/${v}"
done
./scripts/run_e2e_suite.sh --boot-check
```
