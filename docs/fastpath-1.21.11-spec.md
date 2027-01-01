# Fast-Path Upgrade Spec: `1.21.11 (4671) → 26.4.1 (5141)` & Legacy DFU Hooks

> Clean-room behavioral specification derived from bytecode inspection of `server-26.4.1.jar` and `datafixerupper-11.0.22.jar`. No Mojang source code is reproduced.

---

## 1. Exact Fix Inventory (`4671 < v ≤ 5141`)

`getLowestFixSameVersion(makeKey(4671))` returns `46610`. Exactly **36** `DataFix` instances exist in `(46610, 5141]`:

- **`POI_CHUNK`**: **0 active fixes** (`isNop() == true`). Handled by existing 4-byte `DataVersion` in-place patch (remember vanilla edge case: missing `DataVersion` runs from `defaultVersion = 1945` via DFU fallback).
- **Unrelated (5 fixes)**: `47630 DebugProfileLookingAtSplitFix`, `47690 AdvancementsRenameFix`, `50010 DebugProfileRenameEntryFix`, `51170 OptionsForceDefaultGraphicsApiFix`, `51210 OptionsRenameFieldFix`.
- **Pure schema widenings — `AddNewChoices` (5 fixes)**:
  - `48810`: `ENTITY` (`minecraft:sulfur_cube`), `BLOCK_ENTITY` (`minecraft:potent_sulfur`)
  - `49970`: `ENTITY` (`minecraft:poplar_boat`, `minecraft:poplar_chest_boat`)
  - `50000`: `ENTITY` (`minecraft:cushion`)
  - `51210`: `ENTITY` (`minecraft:frostbite`; schema also adds `minecraft:ice_ball` with `Item`)
  - Runtime behavior: only throws `IllegalArgumentException` if an ID is absent from the output `TaggedChoiceType`; otherwise pure identity.
- **Active non-`AddNewChoices` fixes**:
  - **`CHUNK`**: **23** (`16` shared with `ENTITY_CHUNK`/`PLAYER` + `7` `CHUNK`-only)
  - **`ENTITY_CHUNK`**: **16** (exact subset of the 23 `CHUNK` fixes)
  - **`LEVEL`**: **6** (`3` shared + `3` `LEVEL`-only)

> **Startup bonus**: For pure `4671 → 5141` saves, implementing all `23` `CHUNK` + `6` `LEVEL` transforms directly on `FastCompoundTag` lets FastDFU skip `DataFixers.getDataFixer()`, `SharedConstants`, and Log4j2 completely (saving `~1.5–2.5 s` cold start; lazily boot `StandaloneDfu` only if any chunk has `DV != 4671`, missing `DataVersion`, or malformed input).

---

## 2. Exact Semantics in Strict Version Order

Helper: `ensureNamespaced(s)` prepends `"minecraft:"` if `s` has no `":"` (matching `NamespacedSchema.ensureNamespaced`). `renameField(m, oldK, newK)`: if `oldK` exists, move its value to `newK` (overwriting `newK` if present) and delete `oldK`.

### 2.1 Shared `CHUNK` / `ENTITY_CHUNK` / `PLAYER` / `LEVEL` Fixes (16 + 3)

| Version | Fix | Target Scope | Exact Clean-Room Semantics |
| ---: | --- | --- | --- |
| `47630` | `VillagerSetVillagerDataFinalized` | `ENTITY["minecraft:villager"]` | Unconditionally set `VillagerDataFinalized = 1b` (`true`). |
| `47630` | `ZombieVillagerSetVillagerDataFinalized` | `ENTITY["minecraft:zombie_villager"]` | Unconditionally set `VillagerDataFinalized = 1b` (`true`). |
| `47690` | `NamespacedTypeRenameFix` (`RECIPE`) | `player.recipeBook.{recipes[], toBeDisplayed[]}`, `furnace`/`blast_furnace`/`smoker` `RecipesUsed` **compound keys** | `ensureNamespaced` then rename 11 stonecutter recipe IDs (table §2.4). Note: `RecipesUsed` is a `CompoundList[Named["recipe"] -> Int]`. |
| `48850` | `RemoveBlockEntityTagFix` (`{"minecraft:bed"}`) | `CHUNK.block_entities[]`, `ITEM_STACK.components["minecraft:block_entity_data"]`, `ENTITY["minecraft:falling_block"].TileEntityData`, `STRUCTURE.blocks[].nbt` | Normalize `id` via `ensureNamespaced`. If `id == "minecraft:bed"`: drop element from `CHUNK.block_entities[]`; remove `"minecraft:block_entity_data"` from item `components`; remove `"TileEntityData"` from `falling_block`; remove `"nbt"` from structure block. |
| `48880` | `RenameNameplateToNameTagFix` | `ENTITY.attributes[]`, `PLAYER.attributes[]`, `DATA_COMPONENTS["minecraft:attribute_modifiers"][]` | Exact literal string match (no `ensureNamespaced`): rename `"minecraft:nameplate_distance"` → `"minecraft:name_tag_distance"` in `attributes[].id` and `minecraft:attribute_modifiers[].type` (new list format; `oldDataComponentFormat = false`). |
| `49960` | `PotDecorationsComponentUnflatteningFix` | `DATA_COMPONENTS["minecraft:pot_decorations"]` | If value is a list: decode elements as optional strings (default `"minecraft:brick"`, pad missing indices up to 4 with `"minecraft:brick"`). If **any** of the 4 strings is `""`, return unchanged. Otherwise replace with `{back:{id:s0}, left:{id:s1}, right:{id:s2}, front:{id:s3}}` (no `count` field!). *(Each slot is now an `ITEM_STACK` for subsequent fixes.)* |
| `49961` | `PotDecorationsBlockEntityUnflatteningFix` | `BLOCK_ENTITY["minecraft:decorated_pot"]` | Read `sherds` (treat absent as empty list `[]`), apply exact same `unpackList` rule as `49960`, set `sherds`. *(Absent `sherds` becomes 4× `{id:"minecraft:brick"}`!)* |
| `50020` | `SignsOpFlagFix` | `BLOCK_ENTITY["minecraft:sign"]`, `BLOCK_ENTITY["minecraft:hanging_sign"]` | Unconditionally set `allow_op_features = 1b` (`true`). |
| `50060` | `BlockStateFieldNamesFix` | Every `BLOCK_STATE` compound | `renameField("Name", "id")`; `renameField("Properties", "properties")`. |
| `50070` | `SwingAnimationComponentSplitFix` | `DATA_COMPONENTS` | `fixComponentsIds(..., true)`: in `minecraft:tooltip_display.hidden_components[]`, `ensureNamespaced` each string and expand `"minecraft:swing_animation"` → `["minecraft:attack_animation", "minecraft:interact_animation"]`. In `components` map keys: handle optional leading `"!"` prefix, `ensureNamespaced` the remainder, and replace `"[!]minecraft:swing_animation"` with both `"[!]minecraft:attack_animation"` and `"[!]minecraft:interact_animation"` (deep-copy value so mutations don't alias). |
| `50080` | `ExplorerMapItemFix` | `ITEM_STACK` | If `ensureNamespaced(id) == "minecraft:filled_map"` and `components["minecraft:map_decorations"]["+"].type` (after `ensureNamespaced`) is in table §2.5: set `id` to the mapped item ID; if `components["minecraft:item_name"]` is a **1-key** compound `{"translate": legacyKey}`, remove `minecraft:item_name`. **Must run before `50120`!** |
| `50080` | `RemoveDataComponentFix` (`"minecraft:map_color"`) | `DATA_COMPONENTS` | `fixComponentsIds(..., true)`: drop `"[!]minecraft:map_color"` keys from `components` map and remove `"minecraft:map_color"` (after `ensureNamespaced`) from `minecraft:tooltip_display.hidden_components[]`. |
| `50120` | `ItemRenameFix` (explorer maps) | `ITEM_STACK.id` | `ensureNamespaced` then rename 5 IDs (table §2.5). |
| `50140` | `RemoveBlockTransformerComponentFix` | `DATA_COMPONENTS` | Directly remove key `"minecraft:block_transformer"` from `components` map (does **not** touch `!` prefix or `hidden_components`). |
| `50160` | `UnfilledBuriedTreasureMapFix` | `ITEM_STACK` | If `ensureNamespaced(id) == "minecraft:map"` and `components["minecraft:item_name"]` is a **1-key** compound `{"translate": "filled_map.buried_treasure"}`, set `"translate"` to `"item.minecraft.buried_treasure_map"`. |
| `51250` | `DefaultComponentSoundRemainderFix` | `DATA_COMPONENTS` | If `"minecraft:consumable"` present and lacks `"sound"`, set `"sound": "minecraft:entity.generic.eat"`. If `"minecraft:equippable"` present: if lacks `"equip_sound"`, set `"equip_sound": "minecraft:item.armor.equip_generic"`; if lacks `"shearing_sound"`, set `"shearing_sound": "minecraft:item.shears.snip"`. |

*(Note: `50070` and `50080 RemoveDataComponentFix` can be fused into ONE pass over `DATA_COMPONENTS` keys and `hidden_components[]`. Wait: preserve exact order if `!minecraft:map_color` interacts with `swing_animation` — independent keys, so single pass is exact!)*

*(Note on `V3818_5$1` `ITEM_STACK` hook: if any `ITEM_STACK` slot contains a bare `TAG_String` `"minecraft:foo"`, expand it to `{id: "minecraft:foo", count: 1}`.)*

### 2.2 `CHUNK`-Only Fixes (7)

| Version | Fix | Exact Clean-Room Semantics |
| ---: | --- | --- |
| `50090` | `BlendingDataNoValueHeightFix` | If `blending_data.heights` is a list: convert each element to `TAG_Float` (`d = asDouble(Double.MAX_VALUE)`; if `d == Double.MAX_VALUE` → `Float.MAX_VALUE`, else `(float) d`). |
| `50130` | `MergeTerrainChunkStatusFix` | Read `oldStatus = ensureNamespaced(Status.asString("minecraft:empty"))`. Set `Status = fixStatus(oldStatus)` where `"minecraft:carvers" → "minecraft:terrain"`, `{"minecraft:noise", "minecraft:surface"} → "minecraft:biomes"`. If `below_zero_retrogen` exists, read `oldTarget = ensureNamespaced(target_status.asString("minecraft:empty"))` and set `target_status = fixStatus(oldTarget)`. If `oldStatus` or `oldTarget` ∈ `{"minecraft:noise", "minecraft:surface"}`: remove root `Heightmaps` and `blending_data`, let `keepPos = (oldTarget != null && oldTarget ∉ {"minecraft:noise", "minecraft:surface"})`, and for each `sections[]` element where `!(Y.asByte(0) >= 0 && keepPos)`, remove `biomes` and `block_states`. |
| `51160` | `MoveNoiseBiomesFix` | 1) In every `sections[]` element: `renameField("biomes", "noise_biomes")`. 2) Rename `Status → status` mapping `"minecraft:biomes" → "minecraft:noise_biomes"` (via `namespacedIdMatches`). 3) `renameField("below_zero_retrogen", "retrogen")`. 4) Let `st = ensureNamespaced(status.asString("minecraft:empty"))`, `needsRerun = st ∉ {"minecraft:empty", "minecraft:structure_starts", "minecraft:structure_references", "minecraft:noise_biomes"}`. 5) Let `ALL_STATUSES = [empty, structure_starts, structure_references, noise_biomes, biomes, terrain, features, initialize_light, light, spawn, full]` (`minecraft:`). If `retrogen` exists: `tgt = ensureNamespaced(retrogen.target_status.asString("minecraft:empty"))`; build `statuses_to_rerun` by iterating `ALL_STATUSES`, setting `started = true` **after** matching `st`, adding entry if `started \|\| (needsRerun && entry == "minecraft:biomes")`, and stopping immediately upon matching `tgt` (inclusive if already adding). If `needsRerun`, set root `status = "minecraft:noise_biomes"`. Set `retrogen.statuses_to_rerun` and `retrogen.has_below_zero_retrogen = 1b`. Else if `needsRerun`: set root `status = "minecraft:noise_biomes"` and create `retrogen = {statuses_to_rerun: ["minecraft:biomes"], target_status: st}` (old `st`!). *(Every `minecraft:full` chunk hits this branch!)* |
| `51220` | `BlendingDataFix` | Unconditionally remove `blending_data`. Let `isOverworld = "minecraft:overworld".equals(__context.dimension)`, `skip = {"minecraft:empty", "minecraft:structure_starts", "minecraft:structure_references", "minecraft:noise_biomes", "minecraft:biomes"}`. If `isOverworld` and root `status` is present: let `st = ensureNamespaced(status.asString("empty"))`; if `st ∉ skip`, set `blending_data = {min_section: -4, max_section: 20}`. Else if `retrogen` exists: let `tgt = ensureNamespaced(retrogen.target_status.asString("empty"))`; if `tgt ∉ skip`, set `{min_section: 0, max_section: 16}` if `retrogen.has_below_zero_retrogen` (`false` default), else `{min_section: -4, max_section: 20}`. |
| `51230` | `WriteAndReadFix` | Schema-only alignment (no tag mutation needed for valid chunks). |
| `51230` | `FluidRenameFix` | On `fluid_ticks[].i` and `UpgradeData.neighbor_fluid_ticks[].i`: `ensureNamespaced` then `"minecraft:flowing_water" → "minecraft:water"`, `"minecraft:flowing_lava" → "minecraft:lava"`. |
| `51380` | `ClearLevelChunkHeightmapsFix` | If `Heightmaps` exists, remove `"WORLD_SURFACE"`, `"OCEAN_FLOOR"`, `"MOTION_BLOCKING"`, `"MOTION_BLOCKING_NO_LEAVES"`. |

*(Performance note: for `minecraft:full` chunks in `1.21.11`, `50090`/`50130` are no-ops unless `blending_data`/`below_zero_retrogen` present, `51160` + `51220` + `51380` fuse cleanly into 1 top-level field pass + renaming `"biomes"→"noise_biomes"` on each section + renaming `"Name"→"id"`/`"Properties"→"properties"` on `block_states.palette[]` — **never** parsing `block_states.data`, `BlockLight`, `SkyLight`, or `biomes.data`!)*

### 2.3 `LEVEL`-Only Fixes (3)
- `47660 DayTimeToClockFix`: `time = Time.asLong(0)`, `dayTime = DayTime.asLong(time)`, remove `DayTime`, set `world_clocks = {"minecraft:overworld": {total_ticks: dayTime, paused: 0b}}`.
- `47710 LevelDatDifficultyFix`: map `Difficulty.asInt(2)` (`0→"peaceful"`, `1→"easy"`, `3→"hard"`, default `"normal"`), create `difficulty_settings = {difficulty, hardcore: hardcore.asBoolean(false), locked: DifficultyLocked.asBoolean(false)}`, remove `Difficulty`, `hardcore`, `DifficultyLocked`.
- `47710 LevelDatToSavedDataPreparationFix`:
  1. `DragonFight → dragon_fight`: rename `NeedsStateScanning→needs_state_scanning`, `DragonKilled→dragon_killed`, `PreviouslyKilled→previously_killed`, `Dragon→dragon_uuid`, `ExitPortalLocation→exit_portal_location`, `Gateways→gateways`; if `IsRespawning.asBoolean(false)` set `respawn_stage="start"` and `respawn_time=0`; remove `IsRespawning`.
  2. Set `wandering_trader_migration_data = {spawn_delay: WanderingTraderSpawnDelay.asInt(24000), spawn_chance: WanderingTraderSpawnChance.asInt(25)}`; remove `WanderingTraderSpawnDelay`, `WanderingTraderSpawnChance`, `WanderingTraderId`.
  3. Set `weather_data = {clear_weather_time: clearWeatherTime.asInt(0), rain_time: rainTime.asInt(0), thunder_time: thunderTime.asInt(0), raining: raining.asBoolean(false), thundering: thundering.asBoolean(false)}`; remove the 5 camelCase fields.
  4. Set `scheduled_events = {events: ScheduledEvents[]}` where each event renames `Name→id`, `TriggerTime→trigger_time`, `Callback→callback` (inside `callback`: `Type→type`, `Name→id`); remove `ScheduledEvents`.
  5. `WorldGenSettings → world_gen_settings`: rename `generate_features→generate_structures`.

### 2.4 `47690` Stonecutter Recipe Rename Map (`11` entries)
All keys/values prefixed with `minecraft:`:
- `chiseled_stone_bricks_stone_from_stonecutting` → `chiseled_stone_bricks_from_stone_stonecutting`
- `end_stone_brick_slab_from_end_stone_brick_stonecutting` → `end_stone_brick_slab_from_end_stone_bricks_stonecutting`
- `end_stone_brick_stairs_from_end_stone_brick_stonecutting` → `end_stone_brick_stairs_from_end_stone_bricks_stonecutting`
- `end_stone_brick_wall_from_end_stone_brick_stonecutting` → `end_stone_brick_wall_from_end_stone_bricks_stonecutting`
- `mossy_stone_brick_slab_from_mossy_stone_brick_stonecutting` → `mossy_stone_brick_slab_from_mossy_stone_bricks_stonecutting`
- `mossy_stone_brick_stairs_from_mossy_stone_brick_stonecutting` → `mossy_stone_brick_stairs_from_mossy_stone_bricks_stonecutting`
- `mossy_stone_brick_wall_from_mossy_stone_brick_stonecutting` → `mossy_stone_brick_wall_from_mossy_stone_bricks_stonecutting`
- `prismarine_brick_slab_from_prismarine_stonecutting` → `prismarine_brick_slab_from_prismarine_bricks_stonecutting`
- `prismarine_brick_stairs_from_prismarine_stonecutting` → `prismarine_brick_stairs_from_prismarine_bricks_stonecutting`
- `quartz_slab_from_stonecutting` → `quartz_slab_from_quartz_block_stonecutting`
- `stone_brick_walls_from_stone_stonecutting` → `stone_brick_wall_from_stone_stonecutting`

### 2.5 `50080` + `50120` Explorer Map Tables (all IDs `minecraft:`)
| Decoration `+`.`type` | `50080` New Item ID | `50080` Legacy `item_name.translate` | `50120` Final Item ID |
| --- | --- | --- | --- |
| `mansion` | `woodland_explorer_map` | `filled_map.mansion` | `woodland_mansion_map` |
| `monument` | `ocean_explorer_map` | `filled_map.monument` | `ocean_monument_map` |
| `trial_chambers` | `trial_explorer_map` | `filled_map.trial_chambers` | `buried_trial_chambers_map` |
| `jungle_temple` | `jungle_explorer_map` | `filled_map.explorer_jungle` | `jungle_pyramid_map` |
| `swamp_hut` | `swamp_explorer_map` | `filled_map.explorer_swamp` | `swamp_hut_map` |
| `village_desert` | `desert_village_map` | `filled_map.village_desert` | *(unchanged)* |
| `village_plains` | `plains_village_map` | `filled_map.village_plains` | *(unchanged)* |
| `village_savanna` | `savanna_village_map` | `filled_map.village_savanna` | *(unchanged)* |
| `village_snowy` | `snowy_village_map` | `filled_map.village_snowy` | *(unchanged)* |
| `village_taiga` | `taiga_village_map` | `filled_map.village_taiga` | *(unchanged)* |
| `red_x` | `buried_treasure_map` | `filled_map.buried_treasure` | *(unchanged)* |

---

## 3. Exhaustive `V5123` Schema Traversal Graph (Don't Miss Any Nested Tag!)

A single recursive mutating visitor over `FastCompoundTag` needs to visit **every** schema location below (extracted directly from `V5123` `buildTemplate()`):

- **`CHUNK`**: `entities[]` (`ENTITY_TREE`), `block_entities[]` (`BLOCK_ENTITY`), `fluid_ticks[].i` (`FLUID_NAME`), `UpgradeData.neighbor_fluid_ticks[].i` (`FLUID_NAME`), `sections[].block_states.palette[]` (`BLOCK_STATE`).
- **`ENTITY_CHUNK`**: `Entities[]` (`ENTITY_TREE`).
- **`ENTITY_TREE`**: `Passengers[]` (recursive `ENTITY_TREE`), plus self as `ENTITY`.
- **`ENTITY`** (common fields on all 162 choices): `CustomName` (`TEXT_COMPONENT`), `equipment.{mainhand,offhand,feet,legs,chest,head,body,saddle}` (`ITEM_STACK`), `attributes[]` (`48880`). Choice-specific:
  - `BLOCK_STATE`: `arrow`/`spectral_arrow`/`trident`.`inBlockState`, `block_display`/`tnt`.`block_state`, `enderman`.`carriedBlockState`, `falling_block`.`BlockState`, all 7 `*minecart`.`DisplayState`.
  - `ITEM_STACK`: `arrow`/`spectral_arrow`.`{item,weapon}`, `trident`.`item`, `allay`/`piglin`/`pillager`/`villager`/`wandering_trader`.`Inventory[]`, `*chest_boat`/`*chest_raft`/`chest_minecart`/`hopper_minecart`/`donkey`/`llama`/`mule`/`trader_llama`.`Items[]`, `firework_rocket`.`FireworksItem`, `glow_item_frame`/`item_frame`/`item`/`lingering_potion`/`splash_potion`/`ice_ball`.`Item`, `item_display`/`ominous_item_spawner`.`item`.
  - `ENTITY_TREE`/`BLOCK_ENTITY`: `falling_block`.`TileEntityData` (`BLOCK_ENTITY`), `spawner_minecart`.{`SpawnData.entity`, `SpawnPotentials[].data.entity`} (`ENTITY_TREE`).
  - `PARTICLE`: `area_effect_cloud.custom_particle` (`item`, `block_state`).
  - `TEXT_COMPONENT`: `command_block_minecart.LastOutput`, `text_display.text`.
  - `VILLAGER_TRADE`: `villager`/`wandering_trader`/`zombie_villager`.`Offers.Recipes[].{buy,buyB,sell}` (`ITEM_STACK`).
- **`BLOCK_ENTITY`** (common fields on all 50 choices): `components` (`DATA_COMPONENTS`). Choice-specific:
  - `BLOCK_STATE`: `mob_spawner.block_state` *(via spawner)*, `piston.blockState`.
  - `ENTITY_TREE`: `beehive.bees[].entity_data`, `mob_spawner`/`trial_spawner` `{SpawnData|spawn_data}.entity` & `{SpawnPotentials|spawn_potentials}[].data.entity`.
  - `ITEM_STACK`: containers (`barrel`, `blast_furnace`, `brewing_stand`, `campfire`, `chest`, `chiseled_bookshelf`, `crafter`, `dispenser`, `dropper`, `furnace`, `hopper`, `shelf`, `shulker_box`, `smoker`, `trapped_chest`).`Items[]`, `brushable_block.item`, `decorated_pot.{item, sherds.{back,left,right,front}}`, `jukebox.RecordItem`, `lectern.Book`, `vault.{config.key_item, server_data.items_to_eject[], shared_data.display_item}`.
  - `RECIPE`: `furnace`/`blast_furnace`/`smoker`.`RecipesUsed` (compound keys!).
  - `TEXT_COMPONENT`: `CustomName`, `LastOutput`, `custom_name`, `front_text`/`back_text`.`{messages[],filtered_messages[]}`, `test_instance_block.{data.error_message, errors[].text}`.
- **`ITEM_STACK`**: `id` (`ITEM_NAME`), `components` (`DATA_COMPONENTS`).
- **`DATA_COMPONENTS`**: `minecraft:bees[].entity_data` (`ENTITY_TREE`), `minecraft:block_entity_data` (`BLOCK_ENTITY`), `minecraft:bundle_contents[]` (`ITEM_STACK`), `minecraft:charged_projectiles[]` (`ITEM_STACK`), `minecraft:container[].item` (`ITEM_STACK`), `minecraft:entity_data` (`ENTITY_TREE`), `minecraft:pot_decorations.{back,left,right,front}` (`ITEM_STACK`), `minecraft:use_remainder` (`ITEM_STACK`), `minecraft:sulfur_cube_content` (`ITEM_STACK`), `minecraft:custom_name`/`item_name`/`lore[]`/`written_book_content.pages[]` (`TEXT_COMPONENT`).
- **`TEXT_COMPONENT`**: recursive `extra[]`, `separator`, `hover_event` (`show_text.value`, `show_item` as `ITEM_STACK`, `show_entity.name`), plus list forms.

> **Safety fallback**: If a chunk contains a non-string `id` or an unknown edge case during `4671 → 5141` fast-path execution, fall back to `StandaloneDfu` for that single chunk. For real worlds (`99.9%+` of chunks), `sections[].block_states.palette[]` and top-level fields are all that execute!

---

## 4. Effort Estimate for Expanding Fast-Paths Backwards

| Version Jump | Total Fixes | Active `CHUNK` (non-ANC) | `ENTITY_CHUNK` (non-ANC) | Category Breakdown (`CHUNK` non-ANC) | Effort Estimate |
| --- | ---: | ---: | ---: | --- | --- |
| `1.21.11 → 26.4.1` (`4671→5141`) | 36 | **23** | **16** | `5` Item/Comp, `3` NamedEntity, `4` Rename, `11` Other | **Small (~0.5 day, ~400–600 LOC)** — spec complete above! |
| `1.20.6 → 1.21.11` (`3839→4671`) | 83 | **48** | **47** | `8` Item/Comp, `16` NamedEntity, `7` Rename, `17` Other | **Medium (~1.5–2 days)** — mostly text component unflatten, equipment format, boat/potion split, attribute base values. |
| `1.20.4 → 1.20.6` (`3700→3839`) | 29 | **23** | **23** | `4` Item/Comp, `10` NamedEntity, `5` Rename, `4` Other | **Medium (~1.5 days)** — dominated by `ItemStackComponentizationFix` (`3818`), high complexity, must verify heavily. |

---

## 5. Safe Optimization Hooks for Legacy DFU Fallback (`1.12.2` / `1.16.5` / `1.20.x`)

Without modifying Mojang JARs on disk, `StandaloneDfu` already holds `DataFixerUpper`'s `schemas`, `globalList`, and `fixerVersions` via reflection. We can safely accelerate arbitrary version ranges (`1.9 → 5141`):

1. **Skip `AddNewChoices` safely (18–22% of fixes: `60` in `1.12.2`, `41` in `1.16.5`)**:
   - Do **not** drop `AddNewChoices` from the `TypeRewriteRule` chain (schemas still need the widened `TaggedChoiceType`!).
   - Instead, replace each `AddNewChoices` rule with a `View.create(name, inChoiceType, outChoiceType, Function.identity())` (or `convertUnchecked`) **only** when a quick pre-scan confirms all entity/BE IDs in the chunk are known (or keep the single O(1) `HashSet` check once per entity/BE at the end instead of 41–60 full-tree DFU traversals!).
2. **Per-chunk presence-bitmask / rule-subset caching**:
   - While reading `FastCompoundTag`, compute a compact `ChunkFeatures` bitmask: `entityIds`, `blockEntityIds`, `hasItems`, `hasAttributes`, `hasBlendingData`, `hasStructures`, `hasTextComponents`, `hasFluidTicks`, `hasBlockTicks`, `hasSigns`.
   - Keep a **per-worker LRU cache** keyed by `(fromVersion, featureBucketMask)` → composed `TypeRewriteRule` (only omitting fixes that *provably* cannot match any tag present — e.g., skip all `63` `NamedEntity*Fix`es whose target ID is not in `entityIds ∪ blockEntityIds`!). Even just 10–30 buckets cut `302` fixes down to `~80–120` for empty/terrain-only chunks!
3. **Palette & Biome Memoization (pre- and post-`BlockState` renames)**:
   - Across `1.16.5 → 26.4.1`, blocks/biomes rarely change structurally after flattening (`1451`). We can build a canonical `(fromVersion, blockStateTag) → upgradedBlockStateTag` cache by invoking DFU's `BLOCK_STATE` rule directly (or caching results per `fromVersion` chunk stage!). Note: `1.12.2` chunks have numeric IDs before `1451:ChunkPalettedStorageFix`, so memoize from `1451+` onward — **or split the `1.12.2 → 5141` pipeline into two stages: `1343 → 1451` (or `2586`) + `2586 → 5141`**, skipping the massive `2586 → 5141` traversal on chunks whose `sections[].block_states.palette[]` are all cached!
4. **Fix `FastNbtOps` compatibility** (see `@engine-dev` #19 / `@nbt-dev` #20):
   - Once `ChunkPalettedStorageFix$Section.write`'s `NbtOps.INSTANCE` mismatch is fixed/isolated, enable `FastNbtOps` for `1.16.5+` (already cut `1.20.4` region time by **37%**: `4.36 s → 2.77 s`!) and keep vanilla `NbtOps` fallback only for `< 1451` if Mojang hardcodes `NbtOps.INSTANCE`.
5. **Pre-compile `(fromVersion, type)` rewrite rules once single-threaded**:
   - Note `@engine-dev` #19 confirmed `StandaloneDfu.prewarm` eliminates concurrent `REWRITE_CACHE`/`HMAP_CACHE` misses; double-check that `prewarm` also calls `evalCached()` on the resulting `RewriteResult.view().function()` so `PointFree` lazy `synchronized` initialization never runs on worker threads!
