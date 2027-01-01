# Fast-Path Upgrade Spec: `1.20.6 (3839) → 1.21.11 (4671)` (Chain into `FastPath1_21_11`)

> Clean-room behavioral specification derived from bytecode inspection of `server-26.4.1.jar` and `datafixerupper-11.0.22.jar`. No Mojang source code is reproduced. Designed to chain directly into `FastPath1_21_11` (`docs/fastpath-1.21.11-spec.md`) so `1.20.6 → 26.4.1` executes with zero DFU overhead on the common path.

---

## 1. Exact Fix Inventory (`3839 < v ≤ 4671`)

`getLowestFixSameVersion(makeKey(3839))` returns `38330`. Exactly **83** `DataFix` instances exist in `(38330, 4671]`:

- **`POI_CHUNK`**: **0 active fixes** (`isNop() == true`). Handled by existing 4-byte `DataVersion` in-place patch (preserve `1945` DFU fallback when `DataVersion` is missing).
- **`SAVED_DATA_GAME_RULES`**: **0 active fixes**.
- **`SAVED_DATA_WORLD_GEN_SETTINGS`**: **1 fix** (`45410 LegacyBlockRenameFix`: `minecraft:chain → minecraft:iron_chain`).
- **`SAVED_DATA_FORCED_CHUNKS` / `RAIDS` / `WORLD_BORDER`**: `42970 ForcedChunkToTicketFix`, `43090 ChunkTicketUnpackPosFix`, `43090 RaidRenamesDataFix`, `46570 WorldBorderWarningTimeFix` (out of chunk path; leave on DFU fallback for rare legacy saved-data files).
- **Unrelated (8 fixes)**: `39430 OptionsMenuBlurrinessFix`, `43110 AdvancementsRenameFix`, `46500 DebugProfileOverlayReferenceFix`, `46510` 4× `OptionsGraphicsModeSplitFix` + `OptionsSetGraphicsPresetToCustomFix`, `46610 OptionsMusicToastFix`.
- **Pure schema widenings — `AddNewChoices` (11 fixes)**:
  - `40700`: `ENTITY` (`pale_oak_boat`, `pale_oak_chest_boat`)
  - `40710`: `ENTITY` (`creaking`, `creaking_transient`), `BLOCK_ENTITY` (`creaking_heart`)
  - `43020`: `BLOCK_ENTITY` (`test_block`, `test_instance_block`)
  - `44210`: `ENTITY` (`happy_ghast`)
  - `45310`: `ENTITY` (`copper_golem`); `45320`: `BLOCK_ENTITY` (`copper_golem_statue`); `45330`: `BLOCK_ENTITY` (`shelf`)
  - `45430`: `ENTITY` (`mannequin`); `46480`: `ENTITY` (`nautilus`, `zombie_nautilus`); `46560`: `ENTITY` (`camel_husk`, `parched`)
- **Active non-`AddNewChoices` fixes**:
  - **`CHUNK`**: **48** (`47` shared with `ENTITY_CHUNK` + `1` `CHUNK`-only: `45370 ChunkDeleteLightFix`)
  - **`ENTITY_CHUNK`**: **47**
  - **`LEVEL`**: `4`× `FeatureFlagRemoveFix` (`39390`, `40670`, `41800`, `44240`), `45440 LegacyWorldBorderFix`, `45480 WorldSpawnDataFix`, `46580 GameRuleRegistryFix` (plus shared fixes touching `CustomBossEvents.*.Name`).
  - **`PLAYER`-only**: `43030 EntityFallDistanceFloatToDoubleFix`, `43120 PlayerEquipmentFix`, `44240 LocatorBarIconStyleFix`, `45480 PlayerRespawnDataFix`.

> **Pragmatic hybrid strategy**: Implementing all simple/common fixes directly on `FastCompoundTag` handles **~99.9%+** of `1.20.6` chunks with zero DFU. For the **3 rare complex cases** below, immediately return `false` / trigger per-chunk lazy fallback to `StandaloneDfu` unless implemented directly:
> 1. `minecraft:trial_spawner` containing both `normal_config` and `ominous_config` (`40610 TrialSpawnerConfigInRegistryFix` — 14 vanilla trial chamber config structs).
> 2. Any `TEXT_COMPONENT` string containing valid JSON (`{...}`, `[...]`, `"..."`) for `42900 UnflattenTextComponentFix` + `42910 LegacyHoverEventFix` (`GsonHelper.toStableString` placeholder!) — *note: include a tiny handler for plain `{"text":"..."}` / `""` / `{"translate":"..."}` because signs/books often carry simple JSON strings!*
> 3. Any `ENTITY["minecraft:banner"]` or `ITEM_STACK["minecraft:white_banner"]` with `components["minecraft:item_name"]` (`40540 OminousBannerRarityFix` rare case, trivial to inline or fallback).

---

## 2. Exact Semantics in Strict Version Order

### 2.1 `CHUNK` / `ENTITY_CHUNK` / `PLAYER` Fixes (48 `CHUNK`, 47 `ENTITY_CHUNK`)

| Version | Fix | Scope | Exact Clean-Room Semantics |
| ---: | --- | --- | --- |
| `39380` | `ProjectileStoredWeaponFix` | `ENTITY[arrow, spectral_arrow]` | Schema-only `writeAndRead` adding `weapon` (`ITEM_STACK`) field (no-op on tag bytes; just traverse `weapon` as `ITEM_STACK` from `39380` onward!). |
| `39450` | `AttributeModifierIdFix` | `ENTITY`, `PLAYER`, `DATA_COMPONENTS` | **Entity/Player**: `renameAndFixField("Attributes", "attributes")`; each entry renames `Name→id`, `Base→base`, `Modifiers→modifiers`. Each modifier renames `UUID→uuid`, `Name→name`, `Amount→amount`, `Operation→operation` (`0→"add_value"`, `1→"add_multiplied_base"`, `2→"add_multiplied_total"`, default `"invalid"`). **ItemStack `components["minecraft:attribute_modifiers"].modifiers[]`**: run same `fixModifiers`. Dedupe in insertion order keyed by resolved `id`: `ID_MAP.get(uuidFromIntArray(uuid))` (Table §3.1) else `NAME_MAP.get(name)` (Table §3.2 — **if key already present in map, ADD `amount` as `double`!**) else `"minecraft:" + uuid.toString().toLowerCase(ROOT)` (or `"minecraft:unknown"` if `uuid` missing or length ≠ 4). Drop `uuid` and `name`. |
| `39450` | `JukeboxTicksSinceSongStartedFix` | `BE["minecraft:jukebox"]` | `ticks = TickCount.asLong(0) - RecordStartTick.asLong(0)`. Remove `IsPlaying`, `TickCount`, `RecordStartTick`. If `ticks > 0`, set `ticks_since_song_started = ticks` (`TAG_Long`). |
| `40540` | `OminousBannerRarityFix` | `BE["minecraft:banner"]`, `ITEM["minecraft:white_banner"]` | If `components["minecraft:item_name"]` is a JSON string whose `translate` key is sole entry `"block.minecraft.ominous_banner"`, rewrite `item_name` to canonical JSON `{"translate":"block.minecraft.ominous_banner"}` and set `components["minecraft:rarity"] = "uncommon"`. |
| `40550` | `AttributeIdPrefixFix` | `ENTITY`, `PLAYER`, `DATA_COMPONENTS` | **`oldDataComponentFormat = true`** (`components["minecraft:attribute_modifiers"].modifiers[].type`, `attributes[].id`). `ensureNamespaced`, then strip prefix `minecraft:{generic., horse., player., zombie.}` → `"minecraft:" + suffix`. *(Must run before `43070` unwraps `modifiers`!)* |
| `40590` | `FoodToConsumableFix` | `DATA_COMPONENTS` | If `"minecraft:food"` present: `eatSecs = eat_seconds.asFloat(1.6f)`; map each `effects[]` entry to `{type:"minecraft:apply_effects", effects:[entry.effect if present], probability: entry.probability.asFloat(1.0f)}`; copy `using_converts_to` (if present) → root `minecraft:use_remainder`; remove `eat_seconds`, `effects`, `using_converts_to` from `minecraft:food`; set `minecraft:consumable = {consume_seconds: eatSecs, on_consume_effects: mappedList}` *(creates empty list even if `effects` absent!)*. |
| `40610` | `TrialSpawnerConfigInRegistryFix` | `BE["minecraft:trial_spawner"]` | If both `normal_config` and `ominous_config` present, match normalized pair against 14 vanilla trial chamber keys (Table §3.3). **Fallback to DFU when both fields exist.** |
| `40640` | `FireResistantToDamageResistantComponentFix` | `DATA_COMPONENTS` | `DataComponentRemainderFix`: rename `"[!]minecraft:fire_resistant" → "[!]minecraft:damage_resistant"` (and `hidden_components[]`); replace positive value with `{types:"#minecraft:is_fire"}`. |
| `40670` | `BoatSplitFix` | `ENTITY[boat, chest_boat]` | Read `Type` string (default oak). Map `spruce, birch, jungle, acacia, cherry, dark_oak, mangrove` → `minecraft:<var>_boat`/`_chest_boat`; `bamboo` → `minecraft:bamboo_raft`/`_chest_raft`; else `minecraft:oak_boat`/`_chest_boat`. Remove `Type`, set `id`. |
| `40680` | `LockComponentPredicateFix` | `DATA_COMPONENTS` | `DataComponentRemainderFix` on `"minecraft:lock"`. If value is non-string or `""`, **remove** `"minecraft:lock"`; else replace with `{components:{"minecraft:custom_name":"\"<escaped>\""}}` (escape `\`→`\\`, `"`→`\"`). |
| `40680` | `ContainerBlockEntityLockPredicateFix` | All `BLOCK_ENTITY` | `renameAndFixField("Lock", "lock")` using exact `fixLock` rule above (removes `lock` if non-string or `""`). |
| `40810` | `EntitySalmonSizeFix` | `ENTITY["minecraft:salmon"]` | Read `type.asString("medium")`. If not `"large"`, unconditionally set `type = "medium"`. |
| `41730` | `EntityFieldsRenameFix` | `ENTITY["minecraft:tnt_minecart"]` | `renameField("TNTFuse", "fuse")`. |
| `41750` | `EquippableAssetRenameFix` | `DATA_COMPONENTS` | Inside `minecraft:equippable`: `renameField("model", "asset_id")`. |
| `41750` | `CustomModelDataExpandFix` | `DATA_COMPONENTS` | If `minecraft:custom_model_data` present: replace with `{floats: [val.asNumber(0f).floatValue()]}` (`TAG_Float` list). |
| `41760` | `InvalidBlockEntityLockFix` | All `BLOCK_ENTITY` | If `lock` is a 1-key map `{components: {"minecraft:custom_name": "\"\""}}` (both outer and `components` strictly size 1), remove `lock`. |
| `41760` | `InvalidLockComponentFix` | `DATA_COMPONENTS` | Same predicate on `components["minecraft:lock"]` (`DataComponentRemainderFix`). |
| `41810` | `BlockEntityFurnaceBurnTimeFix` (×3) | `BE[furnace, smoker, blast_furnace]` | `renameField("CookTime", "cooking_time_spent")`; `renameField("CookTimeTotal", "cooking_total_time")`; `renameField("BurnTime", "lit_time_remaining")`; if `lit_time_remaining` present, copy its value to `lit_total_time`. |
| `41870` | `EntityAttributeBaseValueFix` (×6) | `ENTITY` (6 mobs) | In `attributes[]` where `id == "minecraft:follow_range"` (`ensureNamespaced` via `namespacedIdMatches`!), remap `base` if exact `==`: `villager` `48→16`, `bee` `48→16`, `allay` `48→16`, `llama` `40→16`, `piglin_brute` `16→12`, `warden` `16→24`. |
| `42900` | `UnflattenTextComponentFix` | All `TEXT_COMPONENT` | Parse JSON string with `LenientJsonParser`; if non-null JSON, convert to NBT tag; else keep original string. **Fallback to DFU on non-trivial JSON.** |
| `42910` | `LegacyHoverEventFix` | All `TEXT_COMPONENT` | On compound text components with `hoverEvent.value` present: if `action == "show_text"`, rename `value→contents`; else replace with `{action:"show_text", contents:{text:"Legacy hoverEvent: <stableJson>"}}`. **Fallback to DFU for non-`show_text` legacy hoverEvents.** |
| `42910` | `TextComponentStringifiedFlagsFix` | All `TEXT_COMPONENT` | On compound text components, convert string values of `bold`, `italic`, `underlined`, `strikethrough`, `obfuscated` via `Boolean.parseBoolean` to `TAG_Byte` (`0b`/`1b`). |
| `42920` | `TextComponentHoverAndClickEventFix` | All `TEXT_COMPONENT` | Only on compounds containing `hoverEvent` or `clickEvent`: `hoverEvent → hover_event` (`show_text`: `contents→value`; `show_item`: flatten `contents.{id,count,components}`; `show_entity`: flatten `contents.{id→uuid, type→id, name}`); `clickEvent → click_event` (`open_url`: keep only `http`/`https` URI, `value→url`; `open_file`: `value→path`; `run_command`/`suggest_command`: keep only chars `!=167 && >=32 && !=127`, `value→command`; `change_page`: parse int `>=1` else drop, `value→page`). |
| `42930` | `DropChancesFormatFix` | All `ENTITY` | Parse `ArmorDropChances[0..3]→{feet,legs,chest,head}`, `HandDropChances[0..1]→{mainhand,offhand}`, `body_armor_drop_chance→body` (default `0.085f`). Always remove all 3 legacy fields. Omit any slot `== 0.085f`. Set `drop_chances` only if non-empty. *(Must run before `43000`!)* |
| `42940` | `LegacyBlockPropertyRenameAndFix` | Every `BLOCK_STATE` | If `Name == "minecraft:creaking_heart"` and `Properties.active` exists: rename to `creaking_heart_state` (`"true"→"awake"`, else `"uprooted"`). |
| `42960` | `AreaEffectCloudDurationScaleFix` | `ENTITY["minecraft:area_effect_cloud"]` | Unconditionally set `potion_duration_scale = 0.25f`. |
| `42990` | `EntitySpawnerItemVariantComponentFix` | `ITEM_STACK` | `salmon_bucket`: move `bucket_entity_data.type → minecraft:salmon/size`. `axolotl_bucket`: move `Variant` (`1→wild,2→gold,3→cyan,4→blue,else→lucy`) → `minecraft:axolotl/variant`. `tropical_fish_bucket`: move `BucketVariantTag` (`&0xFFFF` pattern 12-way switch, `>>16 & 0xFF` base_color, `>>24 & 0xFF` pattern_color via dyeColorIdToName) → `minecraft:tropical_fish/{pattern,base_color,pattern_color}`. `painting`: if `minecraft:entity_data.id == "minecraft:painting"`, move `variant → minecraft:painting/variant`; delete `minecraft:entity_data` if only `id`(+`variant`) remained! |
| `43000` | `SaddleEquipmentSlotFix` | `ENTITY` (10 mobs) | `SADDLE_ITEM` (`horse`, `skeleton_horse`, `zombie_horse`, `donkey`, `mule`, `camel`, `llama`, `trader_llama`): if `SaddleItem` exists, rename to `saddle` and set `drop_chances.saddle = 2.0f`. `SADDLE_FLAG` (`pig`, `strider`): remove `Saddle`; if `asBoolean(false)`, set `saddle = {id:"minecraft:saddle", count:1}` and `drop_chances.saddle = 2.0f`. *(Must run before `43010`!)* |
| `43010` | `EquipmentFormatFix` | `ENTITY` (via `ENTITY_EQUIPMENT`) | Convert `ArmorItems[0..3]→{feet,legs,chest,head}`, `HandItems[0..1]→{mainhand,offhand}`, `body_armor_item→body`, `saddle→saddle`. Remove all 4 legacy fields. Drop any slot missing `"id"`. Set `equipment` compound only if ≥ 1 slot survives. |
| `43030` | `EntityFallDistanceFloatToDoubleFix` | `ENTITY`, `PLAYER` | `renameAndFixField("FallDistance", "fall_distance", d -> (double) asFloat(0f))`. |
| `43050` | `LegacyBlockPropertyRenameAndFix` | Every `BLOCK_STATE` | If `Name == "minecraft:test_block"` and `Properties.test_block_mode` exists: rename to `mode` (value unchanged). |
| `43060` | `ThrownPotionSplitFix` | `ENTITY["minecraft:potion"]` | If `ensureNamespaced(Item.id) == "minecraft:lingering_potion"` → `id = "minecraft:lingering_potion"`, else `"minecraft:splash_potion"`. |
| `43070` | `TooltipDisplayComponentFix` | `DATA_COMPONENTS` | Collect `hidden = new HashSet<>()`. For `can_place_on`/`can_break`: if `predicates` present, replace component value with `predicates` and add key if `show_in_tooltip == false`. For `trim`/`unbreakable`: strip `show_in_tooltip` (add key if `false`). Unwrap `dyed_color.rgb`, `attribute_modifiers.modifiers`, `enchantments.levels`, `stored_enchantments.levels`, `jukebox_playable.song` (stripping `show_in_tooltip`, adding key if `false`). Remove `minecraft:hide_tooltip` (`hideTooltip = present`) and `minecraft:hide_additional_tooltip` (if present, add any present keys from the 17-item list §3.4). If `!hidden.isEmpty() \|\| hideTooltip`, set `minecraft:tooltip_display = {hide_tooltip: hideTooltip, hidden_components: hidden}`. |
| `43120` | `PlayerEquipmentFix` | `PLAYER` | Move `Inventory[]` items with `Slot` ∈ `{100→feet, 101→legs, 102→chest, 103→head, -106→offhand}` into `equipment` (removing `Slot`). **Unconditionally sets `equipment`** even if empty `{}`! |
| `43140` | `InlineBlockPosFormatFix` | `ENTITY`, `PLAYER` | All entities/players: `Sleeping{X,Y,Z}→sleeping_pos` (if all 3 numeric). `vex`: `LifeTicks→life_ticks`, `Bound{X,Y,Z}→bound_pos`. `phantom`: `Size→size`, `A{X,Y,Z}→anchor_pos`. `turtle`: **always remove** `TravelPos{X,Y,Z}`, `HomePos{X,Y,Z}→home_pos`, `HasEgg→has_egg`. `item_frame`/`glow_item_frame`/`painting`/`leash_knot`: `Tile{X,Y,Z}→block_pos`. `player`: `Spawn{X,Y,Z}`→`respawn.{pos, angle←SpawnAngle, dimension←SpawnDimension, forced←SpawnForced}`, `enteredNetherPosition.{x,y,z}`→`entered_nether_pos` double list `[x,y,z]` (default `0.0`). |
| `44200` | `NamedEntityConvertUncheckedFix` | `ENTITY["minecraft:area_effect_cloud"]` | Schema-only (adds `custom_particle` traversal field; no tag mutation). |
| `44240` | `LocatorBarIconStyleFix` | `ENTITY`, `PLAYER` | If `locator_bar_icon` exists, set `locator_bar_icon.style = "minecraft:default"`. |
| `45350` | `CopperGolemWeatherStateFix` | `ENTITY["minecraft:copper_golem"]` | If `weather_state` exists, map `asInt(0)`: `1→"exposed"`, `2→"weathered"`, `3→"oxidized"`, else `"unaffected"`. |
| `45370` | `ChunkDeleteLightFix` | `CHUNK` only | Unconditionally remove root `isLightOn` and per-section `BlockLight`, `SkyLight`! |
| `45410` | `LegacyBlockRenameFix` | `BLOCK_NAME`, `BLOCK_STATE`, `FLAT_BLOCK_STATE` | `ensureNamespaced` lookup: `"minecraft:chain" → "minecraft:iron_chain"`. *(Includes `jigsaw.final_state`, `block_ticks[].i`, `UpgradeData.neighbor_block_ticks[].i`, `can_break`/`can_place_on` `blocks`!)* |
| `45410` | `ItemRenameFix` | `ITEM_NAME` | `ensureNamespaced` lookup: `"minecraft:chain" → "minecraft:iron_chain"`. |
| `46490` | `TridentAnimationFix` | `DATA_COMPONENTS` | If `minecraft:consumable.animation` is `"spear"`, change to `"trident"`. |

*(Note: verify `41870` `EntityAttributeBaseValueFix` uses `namespacedIdMatches` on `attributes[].id`, and `40550` strips prefixes before `41870` runs — exact ordering!)*

### 2.2 `LEVEL`-Only Fixes (7)
- `39390`, `40670`, `41800`, `44240` `FeatureFlagRemoveFix`: remove `minecraft:update_1_21`, `minecraft:bundle`, `minecraft:winter_drop`, `minecraft:locator_bar` from `enabled_features[]` and append removed entries to `removed_features[]` (only set `removed_features` if non-empty).
- `45440 LegacyWorldBorderFix`: pack 9 `Border*` fields (defaults: `CenterX/Z=0.0`, `Size=5.9999968E7`, `LerpTime=0L`, `LerpTarget=0.0`, `SafeZone=5.0`, `DamagePerBlock=0.2`, `WarningBlocks=5`, `WarningTime=15`) into `world_border` compound and remove the 9 old fields.
- `45480 WorldSpawnDataFix`: pack `SpawnX/Y/Z` (int, default `0`) + `SpawnAngle` (float, default `0`) into `spawn = {dimension:"minecraft:overworld", pos:[x,y,z], yaw:angle, pitch:0.0f}` and remove the 4 old fields.
- `46580 GameRuleRegistryFix`: rename `GameRules → game_rules`; combine `doFireTick` (`"true"`) + `allowFireTicksAwayFromPlayer` (`"false"`) into `minecraft:fire_spread_radius_around_player` (`0` if `!doFireTick`, omit if `128`, `-1` if `allowFireTicksAwayFromPlayer`); remove `spawnChunkRadius`, `entitiesWithPassengersCanUsePortals`, `gameLoopFunction`; rename/parse 40+ camelCase string game rules to snake_case `minecraft:*` int/bool tags (recommend keeping `46580` on DFU fallback for the 1-shot `level.dat` call or copying the exact 48-entry table from bytecode!).

---

## 3. Lookup Tables

### 3.1 `39450` `AttributeModifierIdFix.ID_MAP` (40 UUIDs)
- `736565d2-e1a7-403d-a3f8-1aeb3e302542` → `minecraft:creative_mode_block_range`
- `98491ef6-97b1-4584-ae82-71a8cc85cf73` → `minecraft:creative_mode_entity_range`
- `91AEAA56-376B-4498-935B-2F7F68070635` → `minecraft:effect.speed`
- `7107DE5E-7CE8-4030-940E-514C1F160890` → `minecraft:effect.slowness`
- `AF8B6E3F-3328-4C0A-AA36-5BA2BB9DBEF3` → `minecraft:effect.haste`
- `55FCED67-E92A-486E-9800-B47F202C4386` → `minecraft:effect.mining_fatigue`
- `648D7064-6A60-4F59-8ABE-C2C23A6DD7A9` → `minecraft:effect.strength`
- `C0105BF3-AEF8-46B0-9EBC-92943757CCBE` → `minecraft:effect.jump_boost`
- `22653B89-116E-49DC-9B6B-9971489B5BE5` → `minecraft:effect.weakness`
- `5D6F0BA2-1186-46AC-B896-C61C5CEE99CC` → `minecraft:effect.health_boost`
- `EAE29CF0-701E-4ED6-883A-96F798F3DAB5` → `minecraft:effect.absorption`
- `03C3C89D-7037-4B42-869F-B146BCB64D2E` → `minecraft:effect.luck`
- `CC5AF142-2BD2-4215-B636-2605AED11727` → `minecraft:effect.unluck`
- `6555be74-63b3-41f1-a245-77833b3c2562` → `minecraft:evil`
- `1eaf83ff-7207-4596-b37a-d7a07b3ec4ce` → `minecraft:powder_snow`
- `662A6B8D-DA3E-4C1C-8813-96EA6097278D` → `minecraft:sprinting`
- `020E0DFB-87AE-4653-9556-831010E291A0` → `minecraft:attacking`
- `766bfa64-11f3-11ea-8d71-362b9e155667` → `minecraft:baby`
- `7E0292F2-9434-48D5-A29F-9583AF7DF27F` → `minecraft:covered`
- `9e362924-01de-4ddd-a2b2-d0f7a405a174` → `minecraft:suffocating`
- `5CD17E52-A79A-43D3-A529-90FDE04B181E` → `minecraft:drinking`
- `B9766B59-9566-4402-BC1F-2EE2A276D836` → `minecraft:baby`
- `49455A49-7EC5-45BA-B886-3B90B23A1718` → `minecraft:attacking`
- `845DB27C-C624-495F-8C9F-6020A9A58B6B` → `minecraft:armor.boots`
- `D8499B04-0E66-4726-AB29-64469D734E0D` → `minecraft:armor.leggings`
- `9F3D476D-C118-4544-8365-64846904B48E` → `minecraft:armor.chestplate`
- `2AD3F246-FEE1-4E67-B886-69FD380BB150` → `minecraft:armor.helmet`
- `C1C72771-8B8E-BA4A-ACE0-81A93C8928B2` → `minecraft:armor.body`
- `b572ecd2-ac0c-4071-abde-9594af072a37` → `minecraft:enchantment.fire_protection`
- `40a9968f-5c66-4e2f-b7f4-2ec2f4b3e450` → `minecraft:enchantment.blast_protection`
- `07a65791-f64d-4e79-86c7-f83932f007ec` → `minecraft:enchantment.respiration`
- `60b1b7db-fffd-4ad0-817c-d6c6a93d8a45` → `minecraft:enchantment.aqua_affinity`
- `11dc269a-4476-46c0-aff3-9e17d7eb6801` → `minecraft:enchantment.depth_strider`
- `87f46a96-686f-4796-b035-22e16ee9e038` → `minecraft:enchantment.soul_speed`
- `b9716dbd-50df-4080-850e-70347d24e687` → `minecraft:enchantment.soul_speed`
- `92437d00-c3a7-4f2e-8f6c-1f21585d5dd0` → `minecraft:enchantment.swift_sneak`
- `5d3d087b-debe-4037-b53e-d84f3ff51f17` → `minecraft:enchantment.sweeping_edge`
- `3ceb37c0-db62-46b5-bd02-785457b01d96` → `minecraft:enchantment.efficiency`
- `CB3F55D3-645C-4F38-A497-9C13A33DB5CF` → `minecraft:base_attack_damage`
- `FA233E1C-4180-4865-B01B-BCCE9785ACA3` → `minecraft:base_attack_speed`
*(Note: 40 `put` calls total — `baby`, `attacking`, and `soul_speed` each have 2 UUIDs.)*

### 3.2 `39450` `AttributeModifierIdFix.NAME_MAP` (5 entries)
- `"Random spawn bonus"` → `"minecraft:random_spawn_bonus"`
- `"Random zombie-spawn bonus"` → `"minecraft:zombie_random_spawn_bonus"`
- `"Leader zombie bonus"` → `"minecraft:leader_zombie_bonus"`
- `"Zombie reinforcement callee charge"` → `"minecraft:reinforcement_callee_charge"`
- `"Zombie reinforcement caller charge"` → `"minecraft:reinforcement_caller_charge"`

### 3.3 `40610` `VanillaTrialChambers` (14 keys — trigger DFU fallback if both configs present)
`breeze`, `melee/{husk,spider,zombie}`, `ranged/{poison_skeleton,skeleton,stray}`, `slow_ranged/{poison_skeleton,skeleton,stray}`, `small_melee/{baby_zombie,cave_spider,silverfish,slime}` (all prefixed `minecraft:trial_chamber/`).

### 3.4 `43070` `CONVERTED_ADDITIONAL_TOOLTIP_TYPES` (17 entries)
`banner_patterns`, `bees`, `block_entity_data`, `block_state`, `bundle_contents`, `charged_projectiles`, `container`, `container_loot`, `firework_explosion`, `fireworks`, `instrument`, `map_id`, `painting/variant`, `pot_decorations`, `potion_contents`, `tropical_fish/pattern`, `written_book_content` (all prefixed `minecraft:`).

---

## 4. Schema Differences vs `V5123` (Watch These When Traversing `3839`!)

In addition to every path in `docs/fastpath-1.21.11-spec.md` §3, `3839 → 4671` **transitions** these fields mid-stream (must be traversed in the right form before & after each transition fix!):
- `ITEM_STACK` `minecraft:food.using_converts_to` (pre-`40590`) → `minecraft:use_remainder` (post-`40590`).
- `ENTITY` `ArmorItems[]`, `HandItems[]`, `body_armor_item`, `SaddleItem` (pre-`43000`/`43010`) → `equipment.{mainhand,offhand,feet,legs,chest,head,body,saddle}` (post-`43010`).
- `ENTITY` `minecraft:potion.Item` (pre-`43060`) → `minecraft:splash_potion` / `minecraft:lingering_potion` (post-`43060`).
- `ENTITY` `minecraft:boat` / `minecraft:chest_boat` (`Items[]`) (pre-`40670`) → wood-specific boat/raft choices (post-`40670`).
- `ENTITY` `minecraft:area_effect_cloud.custom_particle` added at `44200`.
- `TEXT_COMPONENT`: `String` (pre-`42900`) → compound with `hoverEvent.{action,contents}` (pre-`42920`) → `hover_event.{action,value/id/...}` (post-`42920`).
- `minecraft:decorated_pot.sherds` and `minecraft:pot_decorations` are still string lists throughout `3839 → 4671` (unflattened later in `FastPath1_21_11`).
- `PLAYER`: `Inventory[]` armor/offhand slots move into `equipment` at `43120`; `Spawn{X,Y,Z}` moves into `respawn` at `43140` (`angle → yaw`, `pitch = 0f` at `45480`).
- `FLAT_BLOCK_STATE`: `minecraft:jigsaw.final_state` (`45410`).

---

## 5. Implementation Notes & Parity Verification Plan

1. **Chain cleanly**: `FastPath1_20_6.upgradeChunk(tag, 3839, dim, eraseCache)` runs `3839 → 4671` in-place (stamping `4671`), then calls `FastPath1_21_11.upgradeChunk(tag, 4671, dim, eraseCache)` (stamping `5141`).
   - **Bonus optimization**: `45370 ChunkDeleteLightFix` already removes `isLightOn`, `BlockLight`, `SkyLight` unconditionally on `1.20.6` chunks! And `51380` clears `Heightmaps` — zero need to read or copy light arrays.
2. **Test parity strictly** with `FastTag.exactEquals(...)` against vanilla `DataFixers.getDataFixer()` on:
   - All `4,066`+ real region chunks + `54` entity chunks in `.local/runs/seed-worlds/1.20.6/`.
   - Synthetic fixtures covering every single fix in §2 (especially `AttributeModifierIdFix` duplicate-name summing, `40550` before `43070`, `42930` → `43000` → `43010` ordering, `40680` → `41760` lock ordering, `40590` `using_converts_to`, `43060` potion split, `40670` boat split, `42940`/`43050` block properties, `45410` `jigsaw.final_state`!).
   - Fallback tests verifying `trial_spawner` (both configs) and complex `hoverEvent` fall back seamlessly to `StandaloneDfu` and match bit-for-bit!
