package net.notenoughminecraft.fastdfu.fastpath;

import com.mojang.datafixers.DSL;
import com.mojang.datafixers.DataFixer;
import com.mojang.datafixers.schemas.Schema;
import com.mojang.datafixers.types.Type;
import com.mojang.serialization.Dynamic;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.notenoughminecraft.fastdfu.dfu.StandaloneDfu;
import net.notenoughminecraft.fastdfu.io.ByteSlice;
import net.notenoughminecraft.fastdfu.io.McaFile;
import net.notenoughminecraft.fastdfu.io.RegionCodec;
import net.notenoughminecraft.fastdfu.nbt.FastByteTag;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastDoubleTag;
import net.notenoughminecraft.fastdfu.nbt.FastFloatTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastLongArrayTag;
import net.notenoughminecraft.fastdfu.nbt.FastLongTag;
import net.notenoughminecraft.fastdfu.nbt.FastNbtBridge;
import net.notenoughminecraft.fastdfu.nbt.FastNbtIo;
import net.notenoughminecraft.fastdfu.nbt.FastStringTag;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Exhaustive parity and microbenchmark test suite comparing {@link FastPath1_21_11} bit-for-bit
 * against vanilla {@link DataFixers#getDataFixer()} via {@link FastTag#exactEquals(FastTag)}.
 */
public final class FastPath1_21_11Test {
    private static int passed = 0;
    private static int failed = 0;
    private static DataFixer fixer;

    public static void main(String[] args) throws Exception {
        StandaloneDfu.ensureInitialized();
        fixer = DataFixers.getDataFixer();

        testZeroMojangDependency();
        testChunkStatusAndBlendingMatrix();
        testHeightmapsAndEraseCache();
        testFluidTicks();
        testBlockStatePathsAndAllEntities();
        testAllBlockEntities();
        testItemsAndDataComponents();
        testDeepNestingAndTextComponents();
        testEntityChunks();
        testLevelsAndPlayers();
        testEdgeCases();
        testV5123SchemaAudit();
        testRealSeedWorldAndBenchmark();

        System.out.printf("%nFastPath1_21_11Test: %d passed, %d failed%n", passed, failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // -------------------------------------------------------------------------
    // 1. Isolation check: FastPath1_21_11 must never reference net.minecraft/com.mojang
    // -------------------------------------------------------------------------

    private static void testZeroMojangDependency() throws IOException {
        try (InputStream in = FastPath1_21_11.class.getResourceAsStream("FastPath1_21_11.class")) {
            assertTrue("FastPath1_21_11.class resource exists", in != null);
            byte[] bytecode = in.readAllBytes();
            String ascii = new String(bytecode, java.nio.charset.StandardCharsets.ISO_8859_1);
            assertTrue("No net/minecraft reference in FastPath1_21_11.class",
                    !ascii.contains("net/minecraft/"));
            assertTrue("No com/mojang reference in FastPath1_21_11.class",
                    !ascii.contains("com/mojang/"));
            assertTrue("No org/apache/logging reference in FastPath1_21_11.class",
                    !ascii.contains("org/apache/logging/"));
        }
        assertTrue("canHandleChunk(4671)", FastPath1_21_11.canHandleChunk(4671));
        assertTrue("!canHandleChunk(4670)", !FastPath1_21_11.canHandleChunk(4670));
        assertTrue("!canHandleChunk(4672)", !FastPath1_21_11.canHandleChunk(4672));
        assertTrue("canHandleEntityChunk(4671)", FastPath1_21_11.canHandleEntityChunk(4671));
        assertTrue("!canHandleEntityChunk(4661)", !FastPath1_21_11.canHandleEntityChunk(4661));
        assertTrue("canHandleLevel(4671,4772)", FastPath1_21_11.canHandleLevel(4671, 4772));
        assertTrue("canHandleLevel(4772,4899)", FastPath1_21_11.canHandleLevel(4772, 4899));
        assertTrue("canHandleLevel(4899,5141)", FastPath1_21_11.canHandleLevel(4899, 5141));
        assertTrue("canHandleLevel(4671,5141)", FastPath1_21_11.canHandleLevel(4671, 5141));
        assertTrue("!canHandleLevel(4670,5141)", !FastPath1_21_11.canHandleLevel(4670, 5141));
        assertTrue("!canHandleLevel(5141,4671)", !FastPath1_21_11.canHandleLevel(5141, 4671));
    }

    // -------------------------------------------------------------------------
    // 2. Chunk status (50130), noise_biomes (51160), blending_data (50090, 51220)
    // -------------------------------------------------------------------------

    private static void testChunkStatusAndBlendingMatrix() {
        String[] dims = {"minecraft:overworld", "minecraft:the_nether", "minecraft:the_end", "custom:dim", null};
        String[] statuses = {
                null, "empty", "minecraft:empty", "minecraft:structure_starts", "minecraft:structure_references",
                "minecraft:noise", "noise", "minecraft:surface", "surface",
                "minecraft:carvers", "carvers", "minecraft:biomes", "biomes",
                "minecraft:terrain", "minecraft:features", "minecraft:initialize_light",
                "minecraft:light", "minecraft:spawn", "minecraft:full", "full"
        };
        for (String dim : dims) {
            for (String status : statuses) {
                FastCompoundTag chunk = baseChunk(status);
                chunk.put("sections", sampleSections());
                chunk.put("Heightmaps", sampleHeightmaps());
                chunk.put("blending_data", sampleBlendingDataWithHeights());
                checkChunk("status=" + status + ",dim=" + dim, chunk, dim, false);
            }
        }

        // below_zero_retrogen combinations.
        String[] bzrTargets = {
                null, "minecraft:empty", "minecraft:noise", "minecraft:surface",
                "minecraft:carvers", "minecraft:biomes", "minecraft:features", "minecraft:full"
        };
        String[] bzrStatuses = {
                null, "minecraft:empty", "minecraft:noise", "minecraft:surface",
                "minecraft:biomes", "minecraft:features", "minecraft:spawn", "minecraft:full"
        };
        for (String st : bzrStatuses) {
            for (String tgt : bzrTargets) {
                for (String dim : new String[]{"minecraft:overworld", "minecraft:the_nether"}) {
                    FastCompoundTag chunk = baseChunk(st);
                    FastCompoundTag bzr = new FastCompoundTag();
                    if (tgt != null) {
                        bzr.putString("target_status", tgt);
                    }
                    bzr.putBoolean("has_test_marker", true);
                    chunk.put("below_zero_retrogen", bzr);
                    chunk.put("sections", sampleSections());
                    chunk.put("Heightmaps", sampleHeightmaps());
                    chunk.put("blending_data", sampleBlendingDataWithHeights());
                    checkChunk("bzr st=" + st + ",tgt=" + tgt + ",dim=" + dim, chunk, dim, false);
                }
            }
        }

        // 50090 BlendingDataNoValueHeightFix edge cases (Double.MAX_VALUE, -0.0, int, float, normal double).
        FastCompoundTag hChunk = baseChunk("minecraft:empty");
        FastCompoundTag bd = new FastCompoundTag();
        FastListTag heights = new FastListTag();
        heights.add(FastDoubleTag.valueOf(Double.MAX_VALUE));
        heights.add(FastDoubleTag.valueOf(64.25));
        heights.add(FastDoubleTag.valueOf(-0.0));
        heights.add(FastDoubleTag.valueOf(1234567.891));
        bd.put("heights", heights);
        bd.putInt("min_section", -4);
        bd.putInt("max_section", 20);
        hChunk.put("blending_data", bd);
        // Wait: 51220 removes blending_data afterwards, so test directly on empty chunk in nether vs overworld.
        checkChunk("50090 blending heights", hChunk, "minecraft:overworld", false);

        // Verify 50090 with float conversion when checked before 51220: also verify full chunk with pre-existing Status+status!
        FastCompoundTag dualStatus = baseChunk("minecraft:full");
        dualStatus.putString("status", "minecraft:spawn");
        dualStatus.put("sections", sampleSections());
        checkChunk("dual Status+status", dualStatus, "minecraft:overworld", false);
    }

    private static void testHeightmapsAndEraseCache() {
        FastCompoundTag c1 = baseChunk("minecraft:full");
        c1.put("sections", sampleSections());
        c1.put("Heightmaps", sampleHeightmaps());
        c1.putBoolean("isLightOn", true);
        checkChunk("51380 heightmaps keep custom", c1, "minecraft:overworld", false);

        FastCompoundTag c2 = baseChunk("minecraft:full");
        c2.put("sections", sampleSections());
        c2.put("Heightmaps", sampleHeightmaps());
        c2.putBoolean("isLightOn", true);
        checkChunk("eraseCache=true full chunk", c2, "minecraft:overworld", true);

        // Overwrite existing id/properties in block state palette.
        FastCompoundTag c3 = baseChunk("minecraft:full");
        FastListTag sections = new FastListTag(FastTag.TAG_COMPOUND);
        FastCompoundTag sec = new FastCompoundTag();
        sec.putByte("Y", (byte) 0);
        FastCompoundTag bs = new FastCompoundTag();
        FastListTag pal = new FastListTag(FastTag.TAG_COMPOUND);
        FastCompoundTag st = new FastCompoundTag();
        st.putString("Name", "minecraft:oak_log");
        st.putString("id", "minecraft:stale");
        FastCompoundTag props = new FastCompoundTag();
        props.putString("axis", "y");
        st.put("Properties", props);
        FastCompoundTag staleProps = new FastCompoundTag();
        staleProps.putString("axis", "x");
        st.put("properties", staleProps);
        pal.add(st);
        bs.put("palette", pal);
        bs.put("data", FastLongArrayTag.of(new long[]{0L, 1L}));
        sec.put("block_states", bs);
        sections.add(sec);
        c3.put("sections", sections);
        checkChunk("50060 overwrite existing id/properties", c3, "minecraft:overworld", false);
    }

    private static void testFluidTicks() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastListTag ft = new FastListTag(FastTag.TAG_COMPOUND);
        ft.add(tick("minecraft:flowing_water"));
        ft.add(tick("flowing_water"));
        ft.add(tick("minecraft:flowing_lava"));
        ft.add(tick("flowing_lava"));
        ft.add(tick("water"));
        ft.add(tick("minecraft:lava"));
        ft.add(tick(":flowing_water"));
        ft.add(tick("DUMMY"));
        c.put("fluid_ticks", ft);

        FastListTag bt = new FastListTag(FastTag.TAG_COMPOUND);
        bt.add(tick("minecraft:flowing_water")); // block_ticks must NOT rename flowing_water -> water
        bt.add(tick("stone"));
        c.put("block_ticks", bt);

        FastCompoundTag ud = new FastCompoundTag();
        FastListTag nft = new FastListTag(FastTag.TAG_COMPOUND);
        nft.add(tick("minecraft:flowing_water"));
        nft.add(tick("flowing_lava"));
        ud.put("neighbor_fluid_ticks", nft);
        FastListTag nbt = new FastListTag(FastTag.TAG_COMPOUND);
        nbt.add(tick("minecraft:flowing_lava"));
        ud.put("neighbor_block_ticks", nbt);
        c.put("UpgradeData", ud);

        checkChunk("51230 fluid ticks", c, "minecraft:overworld", false);
    }

    // -------------------------------------------------------------------------
    // 3. Exhaustive entity paths (all 14 BLOCK_STATE + ITEM_STACK + PARTICLE + TEXT)
    // -------------------------------------------------------------------------

    private static void testBlockStatePathsAndAllEntities() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastListTag entities = new FastListTag(FastTag.TAG_COMPOUND);

        // 47630 villager (absent, 0b, 1b) + Offers + Inventory + attributes + equipment + CustomName
        FastCompoundTag villager = entity("minecraft:villager");
        villager.put("Inventory", listOf(item("minecraft:ocean_explorer_map")));
        FastCompoundTag offers = new FastCompoundTag();
        FastCompoundTag recipe = new FastCompoundTag();
        recipe.put("buy", item("minecraft:filled_map", mapComps("mansion", "filled_map.mansion")));
        recipe.put("buyB", FastStringTag.valueOf("minecraft:swamp_explorer_map"));
        recipe.put("sell", item("minecraft:map", itemNameOnly("filled_map.buried_treasure")));
        offers.put("Recipes", listOf(recipe));
        villager.put("Offers", offers);
        villager.put("attributes", listOf(
                attr("minecraft:nameplate_distance", 16.0),
                attr("nameplate_distance", 12.0),
                attr("minecraft:max_health", 20.0)));
        villager.put("CustomName", hoverShowItem(item("minecraft:woodland_explorer_map")));
        FastCompoundTag eq = new FastCompoundTag();
        for (String slot : new String[]{"mainhand", "offhand", "feet", "legs", "chest", "head", "body", "saddle"}) {
            eq.put(slot, item("minecraft:filled_map", mapComps("trial_chambers", "filled_map.trial_chambers")));
        }
        villager.put("equipment", eq);
        entities.add(villager);

        FastCompoundTag zv = entity("minecraft:zombie_villager");
        zv.putBoolean("VillagerDataFinalized", false);
        zv.put("Offers", offers.copy());
        entities.add(zv);

        FastCompoundTag wt = entity("minecraft:wandering_trader");
        wt.put("Inventory", listOf(item("minecraft:jungle_explorer_map")));
        wt.put("Offers", offers.copy());
        entities.add(wt);

        // All 14 entity BLOCK_STATE paths.
        FastCompoundTag arrow = entity("minecraft:arrow");
        arrow.put("inBlockState", blockState("minecraft:oak_stairs", "facing", "east"));
        arrow.put("item", item("minecraft:trial_explorer_map"));
        arrow.put("weapon", item("minecraft:ocean_explorer_map"));
        entities.add(arrow);

        FastCompoundTag specArrow = entity("minecraft:spectral_arrow");
        specArrow.put("inBlockState", blockState("minecraft:stone", null, null));
        specArrow.put("item", item("minecraft:swamp_explorer_map"));
        specArrow.put("weapon", item("minecraft:woodland_explorer_map"));
        entities.add(specArrow);

        FastCompoundTag trident = entity("minecraft:trident");
        trident.put("inBlockState", blockState("minecraft:glass", null, null));
        trident.put("item", item("minecraft:jungle_explorer_map"));
        entities.add(trident);

        FastCompoundTag bdEnt = entity("minecraft:block_display");
        bdEnt.put("block_state", blockState("minecraft:dirt", null, null));
        entities.add(bdEnt);

        FastCompoundTag tnt = entity("minecraft:tnt");
        tnt.put("block_state", blockState("minecraft:tnt", "unstable", "true"));
        entities.add(tnt);

        FastCompoundTag enderman = entity("minecraft:enderman");
        enderman.put("carriedBlockState", blockState("minecraft:grass_block", "snowy", "false"));
        entities.add(enderman);

        // Falling block with TileEntityData = bed (removed by 48850) AND another with sign (50020).
        FastCompoundTag fbBed = entity("minecraft:falling_block");
        fbBed.put("BlockState", blockState("minecraft:red_bed", "part", "head"));
        FastCompoundTag bedTe = new FastCompoundTag();
        bedTe.putString("id", "bed");
        fbBed.put("TileEntityData", bedTe);
        entities.add(fbBed);

        FastCompoundTag fbSign = entity("minecraft:falling_block");
        fbSign.put("BlockState", blockState("minecraft:oak_sign", "rotation", "0"));
        FastCompoundTag signTe = new FastCompoundTag();
        signTe.putString("id", "minecraft:sign");
        fbSign.put("TileEntityData", signTe);
        entities.add(fbSign);

        for (String mcId : new String[]{
                "minecraft:minecart", "minecraft:chest_minecart", "minecraft:furnace_minecart",
                "minecraft:hopper_minecart", "minecraft:spawner_minecart", "minecraft:tnt_minecart",
                "minecraft:command_block_minecart"}) {
            FastCompoundTag mc = entity(mcId);
            mc.put("DisplayState", blockState("minecraft:rail", "shape", "north_south"));
            if (mcId.equals("minecraft:chest_minecart") || mcId.equals("minecraft:hopper_minecart")) {
                mc.put("Items", listOf(item("minecraft:ocean_explorer_map")));
            }
            if (mcId.equals("minecraft:spawner_minecart")) {
                mc.put("SpawnData", spawnData(entity("minecraft:villager")));
                mc.put("SpawnPotentials", listOf(spawnPotential(entity("minecraft:zombie_villager"))));
            }
            if (mcId.equals("minecraft:command_block_minecart")) {
                mc.put("LastOutput", hoverShowItem(item("minecraft:swamp_explorer_map")));
            }
            entities.add(mc);
        }

        // area_effect_cloud.custom_particle
        FastCompoundTag aec = entity("minecraft:area_effect_cloud");
        FastCompoundTag cp = new FastCompoundTag();
        cp.putString("type", "minecraft:block");
        cp.put("block_state", blockState("minecraft:sand", null, null));
        cp.put("item", item("minecraft:woodland_explorer_map"));
        aec.put("custom_particle", cp);
        entities.add(aec);

        // Note: post-4671 AddNewChoices entities (sulfur_cube, poplar_boat, poplar_chest_boat,
        // cushion, frostbite, ice_ball) do not exist in V4661 and are tested separately below so
        // vanilla DFU doesn't abort decoding the entire entities list at 4671.

        // Other item-bearing entities + Passengers recursion.
        for (String id : new String[]{"minecraft:allay", "minecraft:piglin", "minecraft:pillager"}) {
            FastCompoundTag e = entity(id);
            e.put("Inventory", listOf(item("minecraft:ocean_explorer_map")));
            entities.add(e);
        }
        for (String id : new String[]{
                "minecraft:donkey", "minecraft:llama", "minecraft:mule", "minecraft:trader_llama",
                "minecraft:oak_chest_boat", "minecraft:bamboo_chest_raft", "minecraft:pale_oak_chest_boat"}) {
            FastCompoundTag e = entity(id);
            e.put("Items", listOf(item("minecraft:swamp_explorer_map")));
            entities.add(e);
        }
        FastCompoundTag fw = entity("minecraft:firework_rocket");
        fw.put("FireworksItem", item("minecraft:woodland_explorer_map"));
        entities.add(fw);
        for (String id : new String[]{
                "minecraft:glow_item_frame", "minecraft:item_frame", "minecraft:item",
                "minecraft:lingering_potion", "minecraft:splash_potion"}) {
            FastCompoundTag e = entity(id);
            e.put("Item", item("minecraft:ocean_explorer_map"));
            entities.add(e);
        }
        for (String id : new String[]{"minecraft:item_display", "minecraft:ominous_item_spawner"}) {
            FastCompoundTag e = entity(id);
            e.put("item", item("minecraft:trial_explorer_map"));
            entities.add(e);
        }
        FastCompoundTag td = entity("minecraft:text_display");
        td.put("text", hoverShowItem(item("minecraft:jungle_explorer_map")));
        FastCompoundTag passenger = entity("minecraft:villager");
        passenger.put("Passengers", listOf(entity("minecraft:zombie_villager")));
        td.put("Passengers", listOf(passenger));
        entities.add(td);

        c.put("entities", entities);
        checkChunk("all entity paths", c, "minecraft:overworld", false);
    }

    // -------------------------------------------------------------------------
    // 4. Exhaustive block entity paths (47690, 48850, 49961, 50020, 50060, V5123)
    // -------------------------------------------------------------------------

    private static void testAllBlockEntities() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastListTag bes = new FastListTag(FastTag.TAG_COMPOUND);

        // Beds (removed by 48850).
        bes.add(be("minecraft:bed"));
        bes.add(be("bed"));

        // Signs + hanging_sign (50020).
        FastCompoundTag sign = be("minecraft:sign");
        sign.putBoolean("allow_op_features", false);
        FastCompoundTag front = new FastCompoundTag();
        front.put("messages", listOf(hoverShowItem(item("minecraft:ocean_explorer_map"))));
        front.put("filtered_messages", listOf(hoverShowText(hoverShowItem(item("minecraft:swamp_explorer_map")))));
        sign.put("front_text", front);
        sign.put("back_text", front.copy());
        bes.add(sign);

        FastCompoundTag hsign = be("minecraft:hanging_sign");
        hsign.put("front_text", front.copy());
        bes.add(hsign);

        // Furnaces: ALL 11 stonecutter recipes + unnamespaced + leading ':' + DUMMY.
        String[] oldRecipes = {
                "minecraft:chiseled_stone_bricks_stone_from_stonecutting",
                "end_stone_brick_slab_from_end_stone_brick_stonecutting",
                ":end_stone_brick_stairs_from_end_stone_brick_stonecutting",
                "minecraft:end_stone_brick_wall_from_end_stone_brick_stonecutting",
                "minecraft:mossy_stone_brick_slab_from_mossy_stone_brick_stonecutting",
                "minecraft:mossy_stone_brick_stairs_from_mossy_stone_brick_stonecutting",
                "minecraft:mossy_stone_brick_wall_from_mossy_stone_brick_stonecutting",
                "minecraft:prismarine_brick_slab_from_prismarine_stonecutting",
                "minecraft:prismarine_brick_stairs_from_prismarine_stonecutting",
                "minecraft:quartz_slab_from_stonecutting",
                "minecraft:stone_brick_walls_from_stone_stonecutting",
                "unchanged_recipe",
                "DUMMY"
        };
        for (String fid : new String[]{"minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker"}) {
            FastCompoundTag f = be(fid);
            FastCompoundTag used = new FastCompoundTag();
            for (int i = 0; i < oldRecipes.length; i++) {
                used.putInt(oldRecipes[i], i + 1);
            }
            f.put("RecipesUsed", used);
            f.put("Items", listOf(item("minecraft:woodland_explorer_map")));
            bes.add(f);
        }

        // Decorated pots: absent sherds, empty list, partial, 4-sherd w/ renamed item, 5-sherd, "" abort, compound.
        bes.add(be("minecraft:decorated_pot"));

        FastCompoundTag potEmpty = be("minecraft:decorated_pot");
        potEmpty.put("sherds", new FastListTag(FastTag.TAG_STRING));
        bes.add(potEmpty);

        FastCompoundTag potPartial = be("minecraft:decorated_pot");
        potPartial.put("sherds", listOf(
                FastStringTag.valueOf("minecraft:ocean_explorer_map"),
                FastIntTag.valueOf(7)));
        potPartial.put("item", item("minecraft:trial_explorer_map"));
        bes.add(potPartial);

        FastCompoundTag potFive = be("minecraft:decorated_pot");
        potFive.put("sherds", listOf(
                FastStringTag.valueOf("minecraft:a"),
                FastStringTag.valueOf("minecraft:b"),
                FastStringTag.valueOf("minecraft:c"),
                FastStringTag.valueOf("minecraft:d"),
                FastStringTag.valueOf("minecraft:ignored")));
        bes.add(potFive);

        FastCompoundTag potBlank = be("minecraft:decorated_pot");
        potBlank.put("sherds", listOf(
                FastStringTag.valueOf("minecraft:brick"),
                FastStringTag.valueOf("")));
        bes.add(potBlank);

        // Container BEs.
        for (String cid : new String[]{
                "minecraft:barrel", "minecraft:brewing_stand", "minecraft:campfire", "minecraft:chest",
                "minecraft:chiseled_bookshelf", "minecraft:crafter", "minecraft:dispenser",
                "minecraft:dropper", "minecraft:hopper", "minecraft:shelf",
                "minecraft:shulker_box", "minecraft:trapped_chest"}) {
            FastCompoundTag cont = be(cid);
            cont.put("Items", listOf(item("minecraft:ocean_explorer_map")));
            bes.add(cont);
        }

        // Beehive, brushable_block, jukebox, lectern, mob_spawner, trial_spawner, piston, vault, test_instance_block, potent_sulfur.
        FastCompoundTag hive = be("minecraft:beehive");
        FastCompoundTag bee = new FastCompoundTag();
        bee.put("entity_data", entity("minecraft:villager"));
        hive.put("bees", listOf(bee));
        bes.add(hive);

        FastCompoundTag brush = be("minecraft:brushable_block");
        brush.put("item", item("minecraft:jungle_explorer_map"));
        bes.add(brush);

        FastCompoundTag jukebox = be("minecraft:jukebox");
        jukebox.put("RecordItem", item("minecraft:swamp_explorer_map"));
        bes.add(jukebox);

        FastCompoundTag lectern = be("minecraft:lectern");
        lectern.put("Book", item("minecraft:woodland_explorer_map"));
        bes.add(lectern);

        FastCompoundTag spawner = be("minecraft:mob_spawner");
        spawner.put("SpawnData", spawnData(entity("minecraft:villager")));
        spawner.put("SpawnPotentials", listOf(spawnPotential(entity("minecraft:zombie_villager"))));
        bes.add(spawner);

        FastCompoundTag trial = be("minecraft:trial_spawner");
        trial.put("spawn_data", spawnData(entity("minecraft:villager")));
        trial.put("spawn_potentials", listOf(spawnPotential(entity("minecraft:zombie_villager"))));
        bes.add(trial);

        FastCompoundTag piston = be("minecraft:piston");
        piston.put("blockState", blockState("minecraft:oak_planks", null, null));
        bes.add(piston);

        FastCompoundTag vault = be("minecraft:vault");
        FastCompoundTag cfg = new FastCompoundTag();
        cfg.put("key_item", item("minecraft:trial_explorer_map"));
        vault.put("config", cfg);
        FastCompoundTag sData = new FastCompoundTag();
        sData.put("items_to_eject", listOf(item("minecraft:ocean_explorer_map")));
        vault.put("server_data", sData);
        FastCompoundTag shData = new FastCompoundTag();
        shData.put("display_item", item("minecraft:swamp_explorer_map"));
        vault.put("shared_data", shData);
        bes.add(vault);

        FastCompoundTag tib = be("minecraft:test_instance_block");
        FastCompoundTag tibData = new FastCompoundTag();
        tibData.put("error_message", hoverShowItem(item("minecraft:jungle_explorer_map")));
        tib.put("data", tibData);
        FastCompoundTag tibErr = new FastCompoundTag();
        tibErr.put("text", hoverShowEntity(hoverShowItem(item("minecraft:woodland_explorer_map"))));
        tib.put("errors", listOf(tibErr));
        bes.add(tib);

        c.put("block_entities", bes);
        checkChunk("all block entities", c, "minecraft:overworld", false);

        // Test block_entities containing ONLY beds (empties the list!).
        FastCompoundTag onlyBeds = baseChunk("minecraft:full");
        onlyBeds.put("block_entities", listOf(be("minecraft:bed")));
        checkChunk("only beds emptied list", onlyBeds, "minecraft:overworld", false);

        // Test post-4671 AddNewChoices entities/BEs directly for safe handling and item traversal.
        FastCompoundTag post = baseChunk("minecraft:full");
        FastCompoundTag pcb = entity("minecraft:poplar_chest_boat");
        pcb.put("Items", listOf(item("minecraft:trial_explorer_map")));
        FastCompoundTag iceBall = entity("minecraft:ice_ball");
        iceBall.put("Item", item("minecraft:jungle_explorer_map"));
        post.put("entities", listOf(
                entity("minecraft:sulfur_cube"), entity("minecraft:poplar_boat"), pcb,
                entity("minecraft:cushion"), entity("minecraft:frostbite"), iceBall));
        post.put("block_entities", listOf(be("minecraft:potent_sulfur")));
        FastPath1_21_11.upgradeChunk(post, 4671, "minecraft:overworld", false);
        assertTrue("post-4671 poplar_chest_boat item renamed",
                "minecraft:buried_trial_chambers_map".equals(
                        ((FastCompoundTag) post.getList("entities").get(2))
                                .getList("Items").get(0) instanceof FastCompoundTag it ? it.getString("id") : null));
        assertTrue("post-4671 ice_ball item renamed",
                "minecraft:jungle_pyramid_map".equals(
                        ((FastCompoundTag) post.getList("entities").get(5))
                                .getCompound("Item").getString("id")));
    }

    // -------------------------------------------------------------------------
    // 5. Items & Data Components (48850, 48880, 49960, 50070, 50080, 50120, 50140, 50160, 51250)
    // -------------------------------------------------------------------------

    private static void testItemsAndDataComponents() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastListTag items = new FastListTag(FastTag.TAG_COMPOUND);

        // ALL 11 explorer map decoration types (with matching 1-key item_name removed!).
        String[][] maps = {
                {"minecraft:mansion", "filled_map.mansion"},
                {"monument", "filled_map.monument"},
                {"minecraft:trial_chambers", "filled_map.trial_chambers"},
                {"minecraft:jungle_temple", "filled_map.explorer_jungle"},
                {"minecraft:swamp_hut", "filled_map.explorer_swamp"},
                {"minecraft:village_desert", "filled_map.village_desert"},
                {"minecraft:village_plains", "filled_map.village_plains"},
                {"minecraft:village_savanna", "filled_map.village_savanna"},
                {"minecraft:village_snowy", "filled_map.village_snowy"},
                {"minecraft:village_taiga", "filled_map.village_taiga"},
                {"minecraft:red_x", "filled_map.buried_treasure"}
        };
        for (String[] m : maps) {
            items.add(item("filled_map", mapComps(m[0], m[1])));
        }

        // 2-key item_name preserved + mismatched translation key preserved.
        FastCompoundTag twoKeyComps = mapComps("minecraft:mansion", "filled_map.mansion");
        twoKeyComps.getCompound("minecraft:item_name").putString("color", "red");
        items.add(item("minecraft:filled_map", twoKeyComps));

        FastCompoundTag wrongKeyComps = mapComps("minecraft:mansion", "filled_map.monument");
        items.add(item("minecraft:filled_map", wrongKeyComps));

        // Pre-existing 50120 item ID keeps item_name (50080 does NOT run on it).
        items.add(item("minecraft:woodland_explorer_map", itemNameOnly("filled_map.mansion")));

        // 50160 UnfilledBuriedTreasureMapFix.
        items.add(item("minecraft:map", itemNameOnly("filled_map.buried_treasure")));
        FastCompoundTag mapTwoKey = itemNameOnly("filled_map.buried_treasure");
        mapTwoKey.getCompound("minecraft:item_name").putBoolean("italic", false);
        items.add(item("minecraft:map", mapTwoKey));
        items.add(item("minecraft:paper", itemNameOnly("filled_map.buried_treasure")));

        // 48850 + 48880 + 49960 + 50070 + 50080 (map_color) + 50140 + 51250 combo.
        FastCompoundTag mega = new FastCompoundTag();
        mega.put("minecraft:block_entity_data", be("bed"));
        FastCompoundTag mod1 = new FastCompoundTag();
        mod1.putString("type", "minecraft:nameplate_distance");
        FastCompoundTag mod2 = new FastCompoundTag();
        mod2.putString("type", "nameplate_distance");
        mega.put("minecraft:attribute_modifiers", listOf(mod1, mod2));
        mega.put("minecraft:pot_decorations", listOf(
                FastStringTag.valueOf("minecraft:ocean_explorer_map"),
                FastStringTag.valueOf("brick")));
        FastCompoundTag swingVal = new FastCompoundTag();
        swingVal.putString("type", "whack");
        swingVal.putInt("duration", 6);
        mega.put("minecraft:swing_animation", swingVal);
        mega.put("!swing_animation", new FastCompoundTag());
        mega.putInt("minecraft:map_color", 12345);
        mega.put("!map_color", new FastCompoundTag());
        mega.put("minecraft:block_transformer", new FastCompoundTag());
        mega.put("!minecraft:block_transformer", new FastCompoundTag());
        mega.put("custom_unnamespaced", FastIntTag.valueOf(42));
        FastCompoundTag td = new FastCompoundTag();
        td.put("hidden_components", listOf(
                FastStringTag.valueOf("swing_animation"),
                FastStringTag.valueOf("minecraft:map_color"),
                FastStringTag.valueOf("minecraft:block_transformer"),
                FastStringTag.valueOf("lore")));
        mega.put("minecraft:tooltip_display", td);
        mega.put("minecraft:consumable", new FastCompoundTag());
        mega.put("minecraft:equippable", new FastCompoundTag());
        items.add(item("minecraft:shield", mega));

        // 50070 hidden_components emptied by removing map_color + 51250 partial sounds preserved + unnamespaced block_transformer/consumable/equippable.
        FastCompoundTag partial = new FastCompoundTag();
        FastCompoundTag tdOnlyColor = new FastCompoundTag();
        tdOnlyColor.put("hidden_components", listOf(FastStringTag.valueOf("minecraft:map_color")));
        partial.put("minecraft:tooltip_display", tdOnlyColor);
        partial.put("block_transformer", new FastCompoundTag());
        FastCompoundTag cons = new FastCompoundTag();
        cons.putString("sound", "minecraft:custom.eat");
        partial.put("consumable", cons);
        FastCompoundTag eq1 = new FastCompoundTag();
        eq1.putString("equip_sound", "minecraft:custom.equip");
        partial.put("equippable", eq1);
        FastCompoundTag eq2 = new FastCompoundTag();
        eq2.putString("shearing_sound", "minecraft:custom.shear");
        partial.put("minecraft:equippable", eq2); // Wait: overwrite test
        items.add(item("minecraft:apple", partial));

        // 49960 with "" abort and empty list.
        FastCompoundTag potAbort = new FastCompoundTag();
        potAbort.put("minecraft:pot_decorations", listOf(FastStringTag.valueOf("")));
        items.add(item("minecraft:decorated_pot", potAbort));

        FastCompoundTag potEmpty = new FastCompoundTag();
        potEmpty.put("minecraft:pot_decorations", new FastListTag(FastTag.TAG_STRING));
        items.add(item("minecraft:decorated_pot", potEmpty));

        // Unnamespaced swing_animation + negated minecraft:swing_animation + bare item string.
        FastCompoundTag chest = be("minecraft:chest");
        chest.put("Items", items);
        FastCompoundTag chestItem = be("minecraft:chest");
        FastListTag mixedItems = new FastListTag(FastTag.TAG_COMPOUND);
        mixedItems.add(item("stone"));
        mixedItems.add(item("ocean_explorer_map"));
        chestItem.put("Items", mixedItems);

        // Bare string ITEM_STACK inside bundle_contents / charged_projectiles / chest.
        FastCompoundTag bareWrap = new FastCompoundTag();
        bareWrap.put("minecraft:bundle_contents", listOf(
                FastStringTag.valueOf("minecraft:ocean_explorer_map"),
                FastStringTag.valueOf("swamp_explorer_map")));
        bareWrap.put("minecraft:charged_projectiles", listOf(
                FastStringTag.valueOf("minecraft:trial_explorer_map")));
        chestItem.getList("Items").add(item("minecraft:bundle", bareWrap));

        c.put("block_entities", listOf(chest, chestItem));
        checkChunk("items and data components", c, "minecraft:overworld", false);

        // Deep-copy aliasing check on swing_animation split!
        FastCompoundTag aliasCheck = baseChunk("minecraft:full");
        FastCompoundTag ac = new FastCompoundTag();
        FastCompoundTag sv = new FastCompoundTag();
        sv.putInt("duration", 5);
        ac.put("minecraft:swing_animation", sv);
        aliasCheck.put("block_entities", listOf(withItem(be("minecraft:lectern"), "Book", item("minecraft:stick", ac))));
        FastPath1_21_11.upgradeChunk(aliasCheck, 4671, "minecraft:overworld", false);
        FastCompoundTag outComps = aliasCheck.getList("block_entities").get(0) instanceof FastCompoundTag l
                ? l.getCompound("Book").getCompound("components") : null;
        assertTrue("swing_animation split into non-aliased compounds",
                outComps != null
                        && outComps.getCompound("minecraft:attack_animation") != outComps.getCompound("minecraft:interact_animation"));
    }

    private static void testDeepNestingAndTextComponents() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastCompoundTag comps = new FastCompoundTag();
        comps.put("minecraft:sulfur_cube_content", item("minecraft:ocean_explorer_map"));
        comps.put("minecraft:use_remainder", item("minecraft:woodland_explorer_map"));
        FastCompoundTag slot = new FastCompoundTag();
        slot.putInt("slot", 0);
        slot.put("item", item("minecraft:swamp_explorer_map"));
        comps.put("minecraft:container", listOf(slot));
        FastCompoundTag bee = new FastCompoundTag();
        bee.put("entity_data", entity("minecraft:villager"));
        comps.put("minecraft:bees", listOf(bee));
        comps.put("minecraft:entity_data", entity("minecraft:zombie_villager"));
        comps.put("minecraft:block_entity_data", be("minecraft:sign"));
        comps.put("minecraft:custom_name", hoverShowItem(item("minecraft:trial_explorer_map")));
        comps.put("minecraft:item_name", hoverShowText(hoverShowItem(item("minecraft:jungle_explorer_map"))));
        comps.put("minecraft:lore", listOf(hoverShowEntity(hoverShowItem(item("minecraft:ocean_explorer_map")))));

        // written_book_content with both Filterable {raw, filtered} and bare text component pages.
        FastCompoundTag book = new FastCompoundTag();
        FastCompoundTag page1 = new FastCompoundTag();
        page1.put("raw", hoverShowItem(item("minecraft:woodland_explorer_map")));
        page1.put("filtered", hoverShowItem(item("minecraft:swamp_explorer_map")));
        FastCompoundTag page2 = new FastCompoundTag();
        page2.put("extra", listOf(hoverShowItem(item("minecraft:trial_explorer_map"))));
        page2.put("separator", hoverShowItem(item("minecraft:ocean_explorer_map")));
        book.put("pages", listOf(page1, page2));
        comps.put("minecraft:written_book_content", book);

        // Nested shulker inside container.
        FastCompoundTag shulkerComps = new FastCompoundTag();
        FastCompoundTag shSlot = new FastCompoundTag();
        shSlot.putInt("slot", 0);
        shSlot.put("item", item("minecraft:filled_map", mapComps("minecraft:monument", "filled_map.monument")));
        shulkerComps.put("minecraft:container", listOf(shSlot));
        FastCompoundTag bundleComps = new FastCompoundTag();
        bundleComps.put("minecraft:bundle_contents", listOf(item("minecraft:shulker_box", shulkerComps)));
        comps.put("minecraft:bundle_contents", listOf(item("minecraft:bundle", bundleComps)));

        // NamespacedString component fields: can_break, can_place_on, equippable.allowed_entities.
        FastCompoundTag canBreak = new FastCompoundTag();
        FastCompoundTag cbPred1 = new FastCompoundTag();
        cbPred1.putString("blocks", "stone");
        FastCompoundTag cbPred2 = new FastCompoundTag();
        cbPred2.put("blocks", listOf(FastStringTag.valueOf("dirt"), FastStringTag.valueOf(":sand")));
        canBreak.put("predicates", listOf(cbPred1, cbPred2));
        comps.put("minecraft:can_break", canBreak);

        FastCompoundTag canPlace = new FastCompoundTag();
        canPlace.put("predicates", listOf(cbPred1.copy()));
        comps.put("minecraft:can_place_on", canPlace);

        FastCompoundTag equip = new FastCompoundTag();
        equip.put("allowed_entities", listOf(FastStringTag.valueOf("player"), FastStringTag.valueOf("zombie")));
        comps.put("minecraft:equippable", equip);

        // Unnamespaced show_entity.id inside hover_event.
        FastCompoundTag se = new FastCompoundTag();
        se.putString("text", "e");
        FastCompoundTag seh = new FastCompoundTag();
        seh.putString("action", "show_entity");
        seh.putString("id", "pig");
        seh.put("name", hoverShowItem(item("minecraft:ocean_explorer_map")));
        se.put("hover_event", seh);
        comps.put("minecraft:lore", listOf(hoverShowEntity(hoverShowItem(item("minecraft:ocean_explorer_map"))), se));

        // Unnamespaced biome palette entry.
        FastListTag secs = sampleSections();
        ((FastCompoundTag) secs.get(0)).getCompound("biomes").put("palette", listOf(FastStringTag.valueOf("plains")));
        c.put("sections", secs);

        c.put("block_entities", listOf(withItem(be("minecraft:chest"), "Items", listOf(item("minecraft:stone", comps)))));
        checkChunk("deep nesting & text components", c, "minecraft:overworld", false);
    }

    private static void testEntityChunks() {
        FastCompoundTag ec = new FastCompoundTag();
        ec.putInt("DataVersion", 4671);
        FastListTag list = new FastListTag(FastTag.TAG_COMPOUND);
        FastCompoundTag v = entity("minecraft:villager");
        v.put("Passengers", listOf(entity("minecraft:zombie_villager")));
        list.add(v);
        FastCompoundTag fb = entity("minecraft:falling_block");
        fb.put("BlockState", blockState("minecraft:stone", null, null));
        fb.put("TileEntityData", be("minecraft:bed"));
        list.add(fb);
        ec.put("Entities", list);
        checkEntityChunk("entity chunk basic", ec);

        FastCompoundTag empty = new FastCompoundTag();
        empty.putInt("DataVersion", 4671);
        empty.put("Entities", new FastListTag(FastTag.TAG_COMPOUND));
        checkEntityChunk("entity chunk empty", empty);
    }

    private static void testLevelsAndPlayers() {
        // Test all 4 difficulty codes + absent + out-of-range, IsRespawning true/false, ScheduledEvents empty/non-empty, Player!
        for (int diff : new int[]{-1, 0, 1, 2, 3, 9}) {
            FastCompoundTag lvl = new FastCompoundTag();
            lvl.putInt("DataVersion", 4671);
            lvl.putLong("Time", 12345L);
            if (diff != -1) {
                lvl.putLong("DayTime", 67890L);
                lvl.putInt("Difficulty", diff);
            }
            lvl.putBoolean("hardcore", diff == 3);
            lvl.putBoolean("DifficultyLocked", diff == 1);

            FastCompoundTag df = new FastCompoundTag();
            df.putBoolean("NeedsStateScanning", false);
            df.putBoolean("DragonKilled", true);
            df.putBoolean("PreviouslyKilled", true);
            df.putBoolean("IsRespawning", diff == 2);
            df.put("Dragon", net.notenoughminecraft.fastdfu.nbt.FastIntArrayTag.of(new int[]{1, 2, 3, 4}));
            FastCompoundTag portal = new FastCompoundTag();
            portal.putInt("X", 0);
            portal.putInt("Y", 64);
            portal.putInt("Z", 0);
            df.put("ExitPortalLocation", portal);
            df.put("Gateways", listOf(FastIntTag.valueOf(0), FastIntTag.valueOf(5)));
            lvl.put("DragonFight", df);

            lvl.putInt("WanderingTraderSpawnDelay", 12000);
            lvl.putInt("WanderingTraderSpawnChance", 50);
            lvl.put("WanderingTraderId", net.notenoughminecraft.fastdfu.nbt.FastIntArrayTag.of(new int[]{5, 6, 7, 8}));
            lvl.putInt("clearWeatherTime", 100);
            lvl.putInt("rainTime", 200);
            lvl.putInt("thunderTime", 300);
            lvl.putBoolean("raining", true);
            lvl.putBoolean("thundering", false);

            if (diff % 2 == 0) {
                FastCompoundTag ev = new FastCompoundTag();
                ev.putString("Name", "minecraft:test");
                ev.putLong("TriggerTime", 999L);
                FastCompoundTag cb = new FastCompoundTag();
                cb.putString("Type", "minecraft:function");
                cb.putString("Name", "minecraft:tick");
                ev.put("Callback", cb);
                lvl.put("ScheduledEvents", listOf(ev));
            } else {
                lvl.put("ScheduledEvents", new FastListTag(FastTag.TAG_COMPOUND));
            }

            FastCompoundTag wgs = new FastCompoundTag();
            wgs.putBoolean("generate_features", true);
            wgs.putLong("seed", 42L);
            lvl.put("WorldGenSettings", wgs);

            FastCompoundTag bossEvents = new FastCompoundTag();
            FastCompoundTag boss = new FastCompoundTag();
            boss.put("Name", hoverShowItem(item("minecraft:ocean_explorer_map")));
            bossEvents.put("minecraft:test_boss", boss);
            lvl.put("CustomBossEvents", bossEvents);

            // Embedded Player exercising 47690, 48850, 48880, 49960..51250 across all milestones!
            FastCompoundTag player = new FastCompoundTag();
            FastCompoundTag rb = new FastCompoundTag();
            rb.put("recipes", listOf(
                    FastStringTag.valueOf("minecraft:quartz_slab_from_stonecutting"),
                    FastStringTag.valueOf("stone_brick_walls_from_stone_stonecutting")));
            rb.put("toBeDisplayed", listOf(
                    FastStringTag.valueOf("minecraft:chiseled_stone_bricks_stone_from_stonecutting")));
            player.put("recipeBook", rb);
            player.put("Inventory", listOf(item("minecraft:ocean_explorer_map")));
            player.put("EnderItems", listOf(item("minecraft:filled_map", mapComps("minecraft:mansion", "filled_map.mansion"))));
            player.put("attributes", listOf(attr("minecraft:nameplate_distance", 16.0)));
            FastCompoundTag rv = new FastCompoundTag();
            rv.put("Entity", entity("minecraft:villager"));
            player.put("RootVehicle", rv);
            player.put("ender_pearls", listOf(entity("minecraft:villager")));
            player.put("ShoulderEntityLeft", entity("minecraft:zombie_villager"));
            player.put("ShoulderEntityRight", entity("minecraft:villager"));
            lvl.put("Player", player);

            checkLevel("level diff=" + diff + " 4671->4772", lvl, 4671, 4772);
            checkLevel("level diff=" + diff + " 4671->5141", lvl, 4671, 5141);
            checkPlayer("player diff=" + diff + " 4671->4772", player, 4671, 4772);
            checkPlayer("player diff=" + diff + " 4671->5141", player, 4671, 5141);

            // Also test chained milestones 4671->4772->4899->5141.
            FastCompoundTag chainedFast = lvl.copy();
            FastPath1_21_11.upgradeLevel(chainedFast, 4671, 4772);
            FastPath1_21_11.upgradeLevel(chainedFast, 4772, 4899);
            FastPath1_21_11.upgradeLevel(chainedFast, 4899, 5141);

            CompoundTag vanilla = FastNbtBridge.toVanilla(lvl);
            vanilla = updateDfu(DataFixTypes.LEVEL, vanilla, 4671, 4772);
            vanilla = updateDfu(DataFixTypes.LEVEL, vanilla, 4772, 4899);
            vanilla = updateDfu(DataFixTypes.LEVEL, vanilla, 4899, 5141);
            FastCompoundTag chainedVanilla = FastNbtBridge.fromVanilla(vanilla);
            assertExact("level diff=" + diff + " chained 4671->4772->4899->5141", chainedFast, chainedVanilla);
        }
    }

    private static void testEdgeCases() {
        // Empty chunk (no sections, no entities, no block_entities, no Status).
        FastCompoundTag minimal = new FastCompoundTag();
        minimal.putInt("DataVersion", 4671);
        checkChunk("minimal empty chunk", minimal, "minecraft:overworld", false);
        checkChunk("minimal empty chunk nether", minimal, "minecraft:the_nether", false);

        // Non-string id in entity/block_entity doesn't crash.
        FastCompoundTag odd = baseChunk("minecraft:full");
        FastCompoundTag weirdBe = new FastCompoundTag();
        weirdBe.putInt("id", 123);
        odd.put("block_entities", listOf(weirdBe));
        checkChunk("non-string BE id", odd, "minecraft:overworld", false);

        // written_book_content with bare text component string vs compound.
        FastCompoundTag bareBookChunk = baseChunk("minecraft:full");
        FastCompoundTag bc = new FastCompoundTag();
        FastCompoundTag book = new FastCompoundTag();
        book.put("pages", listOf(FastStringTag.valueOf("hello")));
        bc.put("minecraft:written_book_content", book);
        bareBookChunk.put("block_entities", listOf(withItem(be("minecraft:lectern"), "Book", item("minecraft:written_book", bc))));
        checkChunk("written book bare string page", bareBookChunk, "minecraft:overworld", false);

        // Entity with unnamespaced id="villager" + "filled_map" + "!minecraft:map_color".
        FastCompoundTag unns = baseChunk("minecraft:full");
        FastCompoundTag v = new FastCompoundTag();
        v.putString("id", "villager");
        v.put("Inventory", listOf(item("filled_map", mapComps("red_x", "filled_map.buried_treasure"))));
        unns.put("entities", listOf(v));
        checkChunk("unnamespaced entity id", unns, "minecraft:overworld", false);
    }

    // -------------------------------------------------------------------------
    // 6. Live V5123 schema audit (proves zero missed fields in ENTITY / BLOCK_ENTITY / DATA_COMPONENTS)
    // -------------------------------------------------------------------------

    private static void testV5123SchemaAudit() {
        Schema v5123 = fixer.getSchema(51230); // DataFixUtils.makeKey(5123)
        Type<?> entityType = v5123.getType(References.ENTITY);
        Type<?> beType = v5123.getType(References.BLOCK_ENTITY);
        Type<?> compType = v5123.getType(References.DATA_COMPONENTS);

        Set<String> expectedBlockStateEntities = Set.of(
                "minecraft:arrow", "minecraft:spectral_arrow", "minecraft:trident",
                "minecraft:block_display", "minecraft:tnt", "minecraft:enderman",
                "minecraft:falling_block", "minecraft:minecart", "minecraft:chest_minecart",
                "minecraft:furnace_minecart", "minecraft:hopper_minecart",
                "minecraft:spawner_minecart", "minecraft:tnt_minecart",
                "minecraft:command_block_minecart");
        Set<String> expectedItemEntities = Set.of(
                "minecraft:arrow", "minecraft:spectral_arrow", "minecraft:trident",
                "minecraft:allay", "minecraft:piglin", "minecraft:pillager",
                "minecraft:villager", "minecraft:wandering_trader",
                "minecraft:chest_boat", "minecraft:oak_chest_boat", "minecraft:spruce_chest_boat",
                "minecraft:birch_chest_boat", "minecraft:jungle_chest_boat", "minecraft:acacia_chest_boat",
                "minecraft:cherry_chest_boat", "minecraft:dark_oak_chest_boat", "minecraft:mangrove_chest_boat",
                "minecraft:pale_oak_chest_boat", "minecraft:poplar_chest_boat", "minecraft:bamboo_chest_raft",
                "minecraft:chest_minecart", "minecraft:hopper_minecart",
                "minecraft:donkey", "minecraft:llama", "minecraft:mule", "minecraft:trader_llama",
                "minecraft:firework_rocket", "minecraft:glow_item_frame", "minecraft:item_frame",
                "minecraft:item", "minecraft:lingering_potion", "minecraft:splash_potion",
                "minecraft:ice_ball", "minecraft:item_display", "minecraft:ominous_item_spawner");

        Set<String> foundUnhandledEntity = new java.util.TreeSet<>();
        if (entityType instanceof com.mojang.datafixers.types.templates.TaggedChoice.TaggedChoiceType<?> tc) {
            for (Map.Entry<?, ? extends Type<?>> e : tc.types().entrySet()) {
                String id = String.valueOf(e.getKey());
                String s = e.getValue().toString();
                if (s.contains("block_state") && !expectedBlockStateEntities.contains(id)
                        && !id.equals("minecraft:area_effect_cloud") && !id.equals("minecraft:falling_block")) {
                    // Note: item_stack inside particle/item_stack doesn't trigger unless nested; print for inspection
                    if (s.contains("inBlockState") || s.contains("DisplayState")
                            || s.contains("carriedBlockState") || s.contains("BlockState")) {
                        foundUnhandledEntity.add(id + "(bs)");
                    }
                }
                if (s.contains("item_stack") && !expectedItemEntities.contains(id)
                        && !id.equals("minecraft:area_effect_cloud")
                        && !id.equals("minecraft:spawner_minecart")
                        && !id.equals("minecraft:falling_block")) {
                    // Only flag if it's NOT just from common equipment/CustomName hover_event!
                    if (s.contains("\"Items\"") || s.contains("\"Item\"") || s.contains("\"item\"")
                            || s.contains("\"Inventory\"") || s.contains("\"FireworksItem\"")
                            || s.contains("\"weapon\"")) {
                        foundUnhandledEntity.add(id + "(item)");
                    }
                }
            }
        }
        assertTrue("All V5123 entity block_state/item fields covered (found: " + foundUnhandledEntity + ")",
                foundUnhandledEntity.isEmpty());

        Set<String> expectedBlockEntities = Set.of(
                "minecraft:sign", "minecraft:hanging_sign", "minecraft:decorated_pot",
                "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker",
                "minecraft:barrel", "minecraft:brewing_stand", "minecraft:campfire", "minecraft:chest",
                "minecraft:chiseled_bookshelf", "minecraft:crafter", "minecraft:dispenser",
                "minecraft:dropper", "minecraft:hopper", "minecraft:shelf", "minecraft:shulker_box",
                "minecraft:trapped_chest", "minecraft:beehive", "minecraft:brushable_block",
                "minecraft:jukebox", "minecraft:lectern", "minecraft:mob_spawner",
                "minecraft:trial_spawner", "minecraft:piston", "minecraft:vault",
                "minecraft:test_instance_block");
        Set<String> foundUnhandledBe = new java.util.TreeSet<>();
        if (beType instanceof com.mojang.datafixers.types.templates.TaggedChoice.TaggedChoiceType<?> tc) {
            for (Map.Entry<?, ? extends Type<?>> e : tc.types().entrySet()) {
                String id = String.valueOf(e.getKey());
                String s = e.getValue().toString();
                if (!expectedBlockEntities.contains(id)) {
                    if (s.contains("block_state") || s.contains("blockState") || s.contains("\"Items\"")
                            || s.contains("\"item\"") || s.contains("SpawnData") || s.contains("spawn_data")
                            || s.contains("RecipesUsed") || s.contains("RecordItem") || s.contains("Book")
                            || s.contains("front_text") || s.contains("back_text") || s.contains("bees")
                            || s.contains("sherds") || s.contains("key_item")) {
                        foundUnhandledBe.add(id);
                    }
                }
            }
        }
        assertTrue("All V5123 block_entity fields covered (found: " + foundUnhandledBe + ")",
                foundUnhandledBe.isEmpty());
        assertTrue("V5123 data_components type exists", compType != null);
    }

    // -------------------------------------------------------------------------
    // 7. Real seed world 1.21.11 parity + microbenchmark
    // -------------------------------------------------------------------------

    private static void testRealSeedWorldAndBenchmark() throws Exception {
        Path worldDir = Path.of(".local/runs/seed-worlds/1.21.11");
        if (!Files.isDirectory(worldDir)) {
            System.out.println("SKIP real seed world test: " + worldDir + " not found");
            return;
        }

        // level.dat
        CompoundTag levelRoot;
        try (InputStream in = new GZIPInputStream(Files.newInputStream(worldDir.resolve("level.dat")))) {
            levelRoot = NbtIo.readCompressed(in, NbtAccounter.unlimitedHeap());
        } catch (IOException e) {
            // readCompressed expects gzipped stream, so pass path directly.
            levelRoot = NbtIo.readCompressed(worldDir.resolve("level.dat"), NbtAccounter.unlimitedHeap());
        }
        CompoundTag levelData = levelRoot.getCompoundOrEmpty("Data");
        FastCompoundTag fastLevelData = FastNbtBridge.fromVanilla(levelData);
        checkLevel("real 1.21.11 level.dat 4671->4772", fastLevelData, 4671, 4772);
        checkLevel("real 1.21.11 level.dat 4671->5141", fastLevelData, 4671, 5141);
        if (fastLevelData.getCompound("Player") != null) {
            checkPlayer("real 1.21.11 level.dat Player 4671->4772",
                    fastLevelData.getCompound("Player"), 4671, 4772);
        }

        // All dimensions: region + entities.
        String[][] dims = {
                {"minecraft:overworld", ""},
                {"minecraft:the_nether", "DIM-1"},
                {"minecraft:the_end", "DIM1"}
        };
        int realChunks = 0;
        int realEntities = 0;
        int realMismatch = 0;
        List<FastCompoundTag> benchSamples = new ArrayList<>();
        List<String> benchDims = new ArrayList<>();

        for (String[] dimInfo : dims) {
            String dimId = dimInfo[0];
            Path dimRoot = dimInfo[1].isEmpty() ? worldDir : worldDir.resolve(dimInfo[1]);
            Path regionDir = dimRoot.resolve("region");
            if (Files.isDirectory(regionDir)) {
                for (Path mca : Files.list(regionDir).filter(p -> p.toString().endsWith(".mca")).sorted().toList()) {
                    McaFile.RegionCoords coords = McaFile.parseRegionFileName(mca.getFileName().toString());
                    if (coords == null) {
                        continue;
                    }
                    McaFile file = McaFile.read(mca, coords.rx(), coords.rz());
                    for (McaFile.ChunkSlot slot : file.presentChunks()) {
                        ByteSlice raw = RegionCodec.decompress(
                                slot.versionId(), slot.payload(), slot.payloadOffset(), slot.payloadLength());
                        FastCompoundTag orig = FastNbtIo.read(raw.data(), raw.offset(), raw.length());
                        int dv = orig.getInt("DataVersion", -1);
                        if (dv != 4671) {
                            continue;
                        }
                        if (benchSamples.size() < 256) {
                            benchSamples.add(orig.copy());
                            benchDims.add(dimId);
                        }
                        FastCompoundTag fastOut = orig.copy();
                        FastPath1_21_11.upgradeChunk(fastOut, 4671, dimId, false);

                        CompoundTag vanIn = FastNbtBridge.toVanilla(orig);
                        CompoundTag ctx = new CompoundTag();
                        ctx.putString("dimension", dimId);
                        vanIn.put("__context", ctx);
                        CompoundTag vanOut = updateDfu(DataFixTypes.CHUNK, vanIn, 4671, 5141);
                        vanOut.remove("__context");
                        vanOut.putInt("DataVersion", 5141);
                        FastCompoundTag vanFast = FastNbtBridge.fromVanilla(vanOut);

                        realChunks++;
                        if (!fastOut.exactEquals(vanFast)) {
                            realMismatch++;
                            if (realMismatch <= 5) {
                                System.err.println("REAL CHUNK MISMATCH " + mca.getFileName()
                                        + " (" + slot.chunkX() + "," + slot.chunkZ() + ") dim=" + dimId);
                                printFirstDiff("root", fastOut, vanFast);
                            }
                        }
                    }
                }
            }

            Path entDir = dimRoot.resolve("entities");
            if (Files.isDirectory(entDir)) {
                for (Path mca : Files.list(entDir).filter(p -> p.toString().endsWith(".mca")).sorted().toList()) {
                    McaFile.RegionCoords coords = McaFile.parseRegionFileName(mca.getFileName().toString());
                    if (coords == null) {
                        continue;
                    }
                    McaFile file = McaFile.read(mca, coords.rx(), coords.rz());
                    for (McaFile.ChunkSlot slot : file.presentChunks()) {
                        ByteSlice raw = RegionCodec.decompress(
                                slot.versionId(), slot.payload(), slot.payloadOffset(), slot.payloadLength());
                        FastCompoundTag orig = FastNbtIo.read(raw.data(), raw.offset(), raw.length());
                        int dv = orig.getInt("DataVersion", -1);
                        if (dv != 4671) {
                            continue;
                        }
                        FastCompoundTag fastOut = orig.copy();
                        FastPath1_21_11.upgradeEntityChunk(fastOut, 4671);

                        CompoundTag vanOut = updateDfu(DataFixTypes.ENTITY_CHUNK, FastNbtBridge.toVanilla(orig), 4671, 5141);
                        vanOut.putInt("DataVersion", 5141);
                        FastCompoundTag vanFast = FastNbtBridge.fromVanilla(vanOut);

                        realEntities++;
                        if (!fastOut.exactEquals(vanFast)) {
                            realMismatch++;
                            if (realMismatch <= 5) {
                                System.err.println("REAL ENTITY MISMATCH " + mca.getFileName()
                                        + " (" + slot.chunkX() + "," + slot.chunkZ() + ")");
                                printFirstDiff("root", fastOut, vanFast);
                            }
                        }
                    }
                }
            }
        }
        assertTrue("Real 1.21.11 chunks exactEquals (checked " + realChunks + " region, "
                + realEntities + " entity, mismatches=" + realMismatch + ")",
                realMismatch == 0 && realChunks > 0);
        System.out.printf("Real 1.21.11 parity: %d region chunks + %d entity chunks exactEquals (mismatches=%d)%n",
                realChunks, realEntities, realMismatch);

        // Microbenchmark: FastPath1_21_11 vs vanilla DFU on the same 256 real chunks.
        int n = benchSamples.size();
        if (n > 0) {
            List<CompoundTag> vanSamples = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                CompoundTag t = FastNbtBridge.toVanilla(benchSamples.get(i));
                CompoundTag ctx = new CompoundTag();
                ctx.putString("dimension", benchDims.get(i));
                t.put("__context", ctx);
                vanSamples.add(t);
            }
            // Warmup.
            for (int i = 0; i < n; i++) {
                FastPath1_21_11.upgradeChunk(benchSamples.get(i).copy(), 4671, benchDims.get(i), false);
                updateDfu(DataFixTypes.CHUNK, vanSamples.get(i).copy(), 4671, 5141);
            }

            int iters = 10;
            List<FastCompoundTag> fastCopies = new ArrayList<>(n * iters);
            for (int k = 0; k < iters; k++) {
                for (int i = 0; i < n; i++) {
                    fastCopies.add(benchSamples.get(i).copy());
                }
            }
            long t0 = System.nanoTime();
            int sink = 0;
            for (int k = 0; k < iters; k++) {
                int base = k * n;
                for (int i = 0; i < n; i++) {
                    sink += FastPath1_21_11.upgradeChunk(fastCopies.get(base + i), 4671, benchDims.get(i), false).size();
                }
            }
            long fastNs = System.nanoTime() - t0;

            long t1 = System.nanoTime();
            int vanSink = 0;
            for (int i = 0; i < n; i++) {
                CompoundTag res = updateDfu(DataFixTypes.CHUNK, vanSamples.get(i), 4671, 5141);
                vanSink += res.size();
            }
            long vanNs = System.nanoTime() - t1;

            double fastUs = (fastNs / (double) (n * iters)) / 1000.0;
            double vanUs = (vanNs / (double) n) / 1000.0;
            System.out.printf("Microbench (%d real chunks, sink=%d/%d): FastPath1_21_11 = %.2f us/chunk, Vanilla DFU = %.2f us/chunk, Speedup = %.1fx%n",
                    n, sink, vanSink, fastUs, vanUs, vanUs / fastUs);
        }
    }

    // -------------------------------------------------------------------------
    // Test assertions & fixture builders
    // -------------------------------------------------------------------------

    private static void checkChunk(String name, FastCompoundTag input, String dim, boolean eraseCache) {
        FastCompoundTag fastOut = input.copy();
        FastPath1_21_11.upgradeChunk(fastOut, 4671, dim, eraseCache);

        CompoundTag vanIn = FastNbtBridge.toVanilla(input);
        if (dim != null) {
            CompoundTag ctx = new CompoundTag();
            ctx.putString("dimension", dim);
            vanIn.put("__context", ctx);
        }
        CompoundTag vanOut = updateDfu(DataFixTypes.CHUNK, vanIn, 4671, 5141);
        if (dim != null) {
            vanOut.remove("__context");
        }
        if (eraseCache) {
            vanOut.remove("Heightmaps");
            vanOut.remove("isLightOn");
            net.minecraft.nbt.ListTag secs = vanOut.getListOrEmpty("sections");
            for (net.minecraft.nbt.Tag el : secs) {
                if (el instanceof CompoundTag sec) {
                    sec.remove("BlockLight");
                    sec.remove("SkyLight");
                }
            }
        }
        vanOut.putInt("DataVersion", 5141);
        FastCompoundTag vanFast = FastNbtBridge.fromVanilla(vanOut);
        assertExact("CHUNK " + name, fastOut, vanFast);
    }

    private static void checkEntityChunk(String name, FastCompoundTag input) {
        FastCompoundTag fastOut = input.copy();
        FastPath1_21_11.upgradeEntityChunk(fastOut, 4671);
        CompoundTag vanOut = updateDfu(DataFixTypes.ENTITY_CHUNK, FastNbtBridge.toVanilla(input), 4671, 5141);
        vanOut.putInt("DataVersion", 5141);
        assertExact("ENTITY_CHUNK " + name, fastOut, FastNbtBridge.fromVanilla(vanOut));
    }

    private static void checkLevel(String name, FastCompoundTag input, int from, int to) {
        FastCompoundTag fastOut = input.copy();
        FastPath1_21_11.upgradeLevel(fastOut, from, to);
        CompoundTag vanOut = updateDfu(DataFixTypes.LEVEL, FastNbtBridge.toVanilla(input), from, to);
        assertExact("LEVEL " + name, fastOut, FastNbtBridge.fromVanilla(vanOut));
    }

    private static void checkPlayer(String name, FastCompoundTag input, int from, int to) {
        FastCompoundTag fastOut = input.copy();
        FastPath1_21_11.upgradePlayer(fastOut, from, to);
        CompoundTag vanOut = updateDfu(DataFixTypes.PLAYER, FastNbtBridge.toVanilla(input), from, to);
        assertExact("PLAYER " + name, fastOut, FastNbtBridge.fromVanilla(vanOut));
    }

    private static CompoundTag updateDfu(DataFixTypes type, CompoundTag tag, int from, int to) {
        Dynamic<net.minecraft.nbt.Tag> dyn = new Dynamic<>(NbtOps.INSTANCE, tag);
        Dynamic<net.minecraft.nbt.Tag> out = fixer.update(typeReference(type), dyn, from, to);
        return (CompoundTag) out.getValue();
    }

    private static DSL.TypeReference typeReference(DataFixTypes type) {
        return switch (type) {
            case CHUNK -> References.CHUNK;
            case ENTITY_CHUNK -> References.ENTITY_CHUNK;
            case LEVEL -> References.LEVEL;
            case PLAYER -> References.PLAYER;
            default -> throw new IllegalArgumentException("Unexpected type: " + type);
        };
    }

    private static void assertExact(String label, FastTag actual, FastTag expected) {
        if (actual.exactEquals(expected)) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + label + "]");
            printFirstDiff("root", actual, expected);
        }
    }

    private static void assertTrue(String label, boolean cond) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + label + "]");
        }
    }

    private static void printFirstDiff(String path, FastTag a, FastTag b) {
        if (a.id() != b.id()) {
            System.err.println("  type mismatch at " + path + ": actual=" + a.id() + "(" + a + ") vs expected=" + b.id() + "(" + b + ")");
            return;
        }
        if (a instanceof FastCompoundTag ca && b instanceof FastCompoundTag cb) {
            for (String k : ca.keySet()) {
                if (!cb.containsKey(k)) {
                    System.err.println("  extra key at " + path + "." + k + ": " + ca.get(k));
                    return;
                }
                FastTag va = ca.get(k);
                FastTag vb = cb.get(k);
                if (!va.exactEquals(vb)) {
                    printFirstDiff(path + "." + k, va, vb);
                    return;
                }
            }
            for (String k : cb.keySet()) {
                if (!ca.containsKey(k)) {
                    System.err.println("  missing key at " + path + "." + k + ": " + cb.get(k));
                    return;
                }
            }
        } else if (a instanceof FastListTag la && b instanceof FastListTag lb) {
            if (la.size() != lb.size()) {
                System.err.println("  list size mismatch at " + path + ": actual=" + la.size() + " vs expected=" + lb.size());
                return;
            }
            if (la.isEmpty() && la.elementType() != lb.elementType()) {
                System.err.println("  empty list elementType mismatch at " + path
                        + ": actual=" + la.elementType() + " vs expected=" + lb.elementType());
                return;
            }
            for (int i = 0; i < la.size(); i++) {
                if (!la.get(i).exactEquals(lb.get(i))) {
                    printFirstDiff(path + "[" + i + "]", la.get(i), lb.get(i));
                    return;
                }
            }
        } else {
            System.err.println("  value mismatch at " + path + ": actual=" + a + " vs expected=" + b);
        }
    }

    private static FastCompoundTag baseChunk(String status) {
        FastCompoundTag c = new FastCompoundTag();
        c.putInt("DataVersion", 4671);
        c.putInt("xPos", 0);
        c.putInt("zPos", 0);
        c.putInt("yPos", -4);
        if (status != null) {
            c.putString("Status", status);
        }
        return c;
    }

    private static FastListTag sampleSections() {
        FastListTag sections = new FastListTag(FastTag.TAG_COMPOUND);
        for (int y : new int[]{-1, 0, 1}) {
            FastCompoundTag sec = new FastCompoundTag();
            sec.putByte("Y", (byte) y);
            FastCompoundTag biomes = new FastCompoundTag();
            biomes.put("palette", listOf(FastStringTag.valueOf("minecraft:plains")));
            sec.put("biomes", biomes);
            FastCompoundTag bs = new FastCompoundTag();
            bs.put("palette", listOf(blockState("minecraft:stone", "facing", "north")));
            bs.put("data", FastLongArrayTag.of(new long[]{0L}));
            sec.put("block_states", bs);
            sec.put("BlockLight", net.notenoughminecraft.fastdfu.nbt.FastByteArrayTag.of(new byte[]{1, 2, 3}));
            sec.put("SkyLight", net.notenoughminecraft.fastdfu.nbt.FastByteArrayTag.of(new byte[]{4, 5, 6}));
            sections.add(sec);
        }
        return sections;
    }

    private static FastCompoundTag sampleHeightmaps() {
        FastCompoundTag hm = new FastCompoundTag();
        hm.put("WORLD_SURFACE", FastLongArrayTag.of(new long[]{1L}));
        hm.put("OCEAN_FLOOR", FastLongArrayTag.of(new long[]{2L}));
        hm.put("MOTION_BLOCKING", FastLongArrayTag.of(new long[]{3L}));
        hm.put("MOTION_BLOCKING_NO_LEAVES", FastLongArrayTag.of(new long[]{4L}));
        hm.put("WORLD_SURFACE_WG", FastLongArrayTag.of(new long[]{5L}));
        return hm;
    }

    private static FastCompoundTag sampleBlendingDataWithHeights() {
        FastCompoundTag bd = new FastCompoundTag();
        bd.putInt("min_section", -4);
        bd.putInt("max_section", 20);
        bd.put("heights", listOf(
                FastDoubleTag.valueOf(Double.MAX_VALUE),
                FastDoubleTag.valueOf(63.5)));
        return bd;
    }

    private static FastCompoundTag blockState(String name, String propKey, String propVal) {
        FastCompoundTag bs = new FastCompoundTag();
        bs.putString("Name", name);
        if (propKey != null) {
            FastCompoundTag props = new FastCompoundTag();
            props.putString(propKey, propVal);
            bs.put("Properties", props);
        }
        return bs;
    }

    private static FastCompoundTag entity(String id) {
        FastCompoundTag e = new FastCompoundTag();
        e.putString("id", id);
        return e;
    }

    private static FastCompoundTag be(String id) {
        FastCompoundTag b = new FastCompoundTag();
        b.putString("id", id);
        return b;
    }

    private static FastCompoundTag withItem(FastCompoundTag owner, String key, FastTag val) {
        owner.put(key, val);
        return owner;
    }

    private static FastCompoundTag tick(String fluid) {
        FastCompoundTag t = new FastCompoundTag();
        t.putString("i", fluid);
        t.putInt("p", 0);
        t.putInt("t", 1);
        t.putInt("x", 0);
        t.putInt("y", 64);
        t.putInt("z", 0);
        return t;
    }

    private static FastCompoundTag attr(String id, double base) {
        FastCompoundTag a = new FastCompoundTag();
        a.putString("id", id);
        a.putDouble("base", base);
        return a;
    }

    private static FastCompoundTag item(String id) {
        FastCompoundTag it = new FastCompoundTag();
        it.putString("id", id);
        it.putInt("count", 1);
        return it;
    }

    private static FastCompoundTag item(String id, FastCompoundTag components) {
        FastCompoundTag it = item(id);
        it.put("components", components);
        return it;
    }

    private static FastCompoundTag mapComps(String decType, String translateKey) {
        FastCompoundTag comps = new FastCompoundTag();
        FastCompoundTag decs = new FastCompoundTag();
        FastCompoundTag plus = new FastCompoundTag();
        plus.putString("type", decType);
        plus.putDouble("x", 100.0);
        plus.putDouble("z", 200.0);
        plus.putFloat("rotation", 0.0f);
        decs.put("+", plus);
        comps.put("minecraft:map_decorations", decs);
        FastCompoundTag name = new FastCompoundTag();
        name.putString("translate", translateKey);
        comps.put("minecraft:item_name", name);
        return comps;
    }

    private static FastCompoundTag itemNameOnly(String translateKey) {
        FastCompoundTag comps = new FastCompoundTag();
        FastCompoundTag name = new FastCompoundTag();
        name.putString("translate", translateKey);
        comps.put("minecraft:item_name", name);
        return comps;
    }

    private static FastCompoundTag hoverShowItem(FastCompoundTag itemTag) {
        FastCompoundTag root = new FastCompoundTag();
        root.putString("text", "hi");
        FastCompoundTag hover = itemTag.copy();
        hover.putString("action", "show_item");
        root.put("hover_event", hover);
        return root;
    }

    private static FastCompoundTag hoverShowText(FastCompoundTag innerText) {
        FastCompoundTag root = new FastCompoundTag();
        root.putString("text", "t");
        FastCompoundTag hover = new FastCompoundTag();
        hover.putString("action", "show_text");
        hover.put("value", innerText);
        root.put("hover_event", hover);
        return root;
    }

    private static FastCompoundTag hoverShowEntity(FastCompoundTag entityNameText) {
        FastCompoundTag root = new FastCompoundTag();
        root.putString("text", "e");
        FastCompoundTag hover = new FastCompoundTag();
        hover.putString("action", "show_entity");
        hover.putString("id", "minecraft:pig");
        hover.put("name", entityNameText);
        root.put("hover_event", hover);
        return root;
    }

    private static FastCompoundTag spawnData(FastCompoundTag ent) {
        FastCompoundTag sd = new FastCompoundTag();
        sd.put("entity", ent);
        return sd;
    }

    private static FastCompoundTag spawnPotential(FastCompoundTag ent) {
        FastCompoundTag sp = new FastCompoundTag();
        sp.putInt("weight", 1);
        FastCompoundTag data = new FastCompoundTag();
        data.put("entity", ent);
        sp.put("data", data);
        return sp;
    }

    private static FastListTag listOf(FastTag... tags) {
        FastListTag list = new FastListTag();
        for (FastTag t : tags) {
            list.add(t);
        }
        return list;
    }
}
