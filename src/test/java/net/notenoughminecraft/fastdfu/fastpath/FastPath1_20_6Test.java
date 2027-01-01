package net.notenoughminecraft.fastdfu.fastpath;

import com.mojang.datafixers.DSL;
import com.mojang.datafixers.DataFixer;
import com.mojang.serialization.Dynamic;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.notenoughminecraft.fastdfu.dfu.StandaloneDfu;
import net.notenoughminecraft.fastdfu.io.ByteSlice;
import net.notenoughminecraft.fastdfu.io.McaFile;
import net.notenoughminecraft.fastdfu.io.RegionCodec;
import net.notenoughminecraft.fastdfu.nbt.FastByteArrayTag;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastFloatTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntArrayTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastLongArrayTag;
import net.notenoughminecraft.fastdfu.nbt.FastNbtBridge;
import net.notenoughminecraft.fastdfu.nbt.FastNbtIo;
import net.notenoughminecraft.fastdfu.nbt.FastStringTag;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Exhaustive parity, bailout-safety, and microbenchmark test suite comparing
 * {@link FastPath1_20_6} (chained into {@link FastPath1_21_11}) bit-for-bit against vanilla
 * {@link DataFixers#getDataFixer()} from {@code 3839 -> 5141}.
 */
public final class FastPath1_20_6Test {
    private static int passed = 0;
    private static int failed = 0;
    private static DataFixer fixer;

    public static void main(String[] args) throws Exception {
        StandaloneDfu.ensureInitialized();
        fixer = DataFixers.getDataFixer();

        testZeroMojangDependency();
        testAttributesAndModifiers();
        testFoodLockModelAndTooltip();
        testVariantComponentsAndPainting();
        testEntitiesDropChancesSaddleEquipment();
        testBoatsPotionsSalmonInlinePosAndMisc();
        testBlockEntitiesAndLocksAndJigsaw();
        testTextComponentsAndHoverClickEvents();
        testLightHeightmapsAndChainRename();
        testEntityChunks();
        testBailoutsLeaveInputUnmutated();
        testRealSeedWorldAndBenchmark();

        System.out.printf("%nFastPath1_20_6Test: %d passed, %d failed%n", passed, failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void testZeroMojangDependency() throws IOException {
        FastPathTestSupport.assertClassHasNoMojangDeps(FastPath1_20_6.class, FastPath1_20_6Test::assertTrue);
        assertTrue("canHandleChunk(3839)", FastPath1_20_6.canHandleChunk(3839));
        assertTrue("!canHandleChunk(3838)", !FastPath1_20_6.canHandleChunk(3838));
        assertTrue("!canHandleChunk(4671)", !FastPath1_20_6.canHandleChunk(4671));
        assertTrue("canHandleEntityChunk(3839)", FastPath1_20_6.canHandleEntityChunk(3839));
        assertTrue("!canHandleEntityChunk(3700)", !FastPath1_20_6.canHandleEntityChunk(3700));
    }

    private static void testAttributesAndModifiers() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastCompoundTag zombie = entity("minecraft:zombie");
        FastCompoundTag a1 = new FastCompoundTag();
        a1.putString("Name", "minecraft:generic.movement_speed");
        a1.putDouble("Base", 0.23);
        FastCompoundTag m1 = mod(new int[]{0x91AEAA56, 0x376B4498, 0x935B2F7F, 0x68070635}, "Speed", 0.2, 1);
        FastCompoundTag m2 = mod(new int[]{1, 2, 3, 4}, "Random spawn bonus", 0.1, 0);
        FastCompoundTag m3 = mod(new int[]{5, 6, 7, 8}, "Random spawn bonus", 0.25, 2); // sums amount!
        FastCompoundTag m4 = mod(new int[]{0x11223344, 0x55667788, 0x99AABBCC, 0xDDEEFF00}, "Custom", 1.5, 9);
        FastCompoundTag m5 = new FastCompoundTag();
        m5.putString("Name", "MissingUUID");
        m5.putDouble("Amount", 3.0);
        m5.putInt("Operation", 2);
        a1.put("Modifiers", listOf(m1, m2, m3, m4, m5));

        FastCompoundTag a2 = new FastCompoundTag();
        a2.putString("Name", "minecraft:horse.jump_strength");
        a2.putDouble("Base", 0.7);
        a2.put("Modifiers", new FastListTag(FastTag.TAG_COMPOUND));

        FastCompoundTag a3 = new FastCompoundTag();
        a3.putString("Name", "minecraft:player.block_interaction_range");
        a3.putDouble("Base", 4.5);

        FastCompoundTag a4 = new FastCompoundTag();
        a4.putString("Name", "minecraft:zombie.spawn_reinforcements");
        a4.putDouble("Base", 0.1);

        zombie.put("Attributes", listOf(a1, a2, a3, a4));

        // 41870 EntityAttributeBaseValueFix (all 6 mobs: matching vs non-matching).
        FastCompoundTag v = entity("minecraft:villager");
        v.put("Attributes", listOf(simpleAttr("minecraft:generic.follow_range", 48.0)));
        FastCompoundTag bee = entity("minecraft:bee");
        bee.put("Attributes", listOf(simpleAttr("generic.follow_range", 48.0)));
        FastCompoundTag allay = entity("minecraft:allay");
        allay.put("Attributes", listOf(simpleAttr("minecraft:follow_range", 48.0)));
        FastCompoundTag llama = entity("minecraft:llama");
        llama.put("Attributes", listOf(simpleAttr("minecraft:generic.follow_range", 40.0)));
        FastCompoundTag pb = entity("minecraft:piglin_brute");
        pb.put("Attributes", listOf(simpleAttr("minecraft:generic.follow_range", 16.0)));
        FastCompoundTag warden = entity("minecraft:warden");
        warden.put("Attributes", listOf(simpleAttr("minecraft:generic.follow_range", 16.0)));
        FastCompoundTag vNoMatch = entity("minecraft:villager");
        vNoMatch.put("Attributes", listOf(simpleAttr("minecraft:generic.follow_range", 32.0)));

        // Item component attribute_modifiers (40550 oldDataComponentFormat=true BEFORE 43070 unwrap!).
        FastCompoundTag itemComps = new FastCompoundTag();
        FastCompoundTag am = new FastCompoundTag();
        am.putBoolean("show_in_tooltip", false);
        FastCompoundTag im1 = new FastCompoundTag();
        im1.put("uuid", FastIntArrayTag.of(new int[]{0xCB3F55D3, 0x645C4F38, 0xA4979C13, 0xA33DB5CF}));
        im1.putString("name", "Weapon");
        im1.putDouble("amount", 6.0);
        im1.putString("operation", "add_value");
        im1.putString("type", "minecraft:generic.attack_damage");
        am.put("modifiers", listOf(im1));
        itemComps.put("minecraft:attribute_modifiers", am);
        zombie.put("HandItems", listOf(item("minecraft:diamond_sword", itemComps), new FastCompoundTag()));

        c.put("entities", listOf(zombie, v, bee, allay, llama, pb, warden, vNoMatch));
        checkChunk("attributes 39450+40550+41870+43070", c, "minecraft:overworld", false);
    }

    private static void testFoodLockModelAndTooltip() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastListTag items = new FastListTag(FastTag.TAG_COMPOUND);

        // 40590 FoodToConsumableFix with effects + using_converts_to + eat_seconds.
        FastCompoundTag fComps = new FastCompoundTag();
        FastCompoundTag food = new FastCompoundTag();
        food.putFloat("eat_seconds", 2.5f);
        food.putInt("nutrition", 4);
        FastCompoundTag eff1 = new FastCompoundTag();
        FastCompoundTag innerEff = new FastCompoundTag();
        innerEff.putString("id", "minecraft:regeneration");
        eff1.put("effect", innerEff);
        eff1.putFloat("probability", 0.5f);
        FastCompoundTag eff2 = new FastCompoundTag(); // no effect key
        food.put("effects", listOf(eff1, eff2));
        food.put("using_converts_to", item("minecraft:chain"));
        fComps.put("minecraft:food", food);
        items.add(item("minecraft:suspicious_stew", fComps));

        // 40590 FoodToConsumableFix empty food (default 1.6f, empty on_consume_effects).
        FastCompoundTag fEmpty = new FastCompoundTag();
        fEmpty.put("minecraft:food", new FastCompoundTag());
        items.add(item("minecraft:apple", fEmpty));

        // 40640 fire_resistant + !fire_resistant + hidden_components + 41750 equippable/custom_model_data + 46490 consumable.animation.
        FastCompoundTag mComps = new FastCompoundTag();
        mComps.put("minecraft:fire_resistant", new FastCompoundTag());
        mComps.put("!fire_resistant", new FastCompoundTag());
        FastCompoundTag eq = new FastCompoundTag();
        eq.putString("model", "minecraft:iron");
        mComps.put("minecraft:equippable", eq);
        mComps.putInt("minecraft:custom_model_data", 42);
        FastCompoundTag cons = new FastCompoundTag();
        cons.putString("animation", "spear");
        mComps.put("minecraft:consumable", cons);
        FastCompoundTag td = new FastCompoundTag();
        td.put("hidden_components", listOf(FastStringTag.valueOf("fire_resistant"), FastStringTag.valueOf("lock")));
        mComps.put("minecraft:tooltip_display", td);
        items.add(item("minecraft:netherite_chestplate", mComps));

        // 40680 + 41760 locks on item components.
        FastCompoundTag l1 = new FastCompoundTag();
        l1.putString("minecraft:lock", "My \"Key\" \\ 1");
        items.add(item("minecraft:stick", l1));
        FastCompoundTag l2 = new FastCompoundTag();
        l2.putString("minecraft:lock", "");
        items.add(item("minecraft:stick", l2));
        FastCompoundTag l3 = new FastCompoundTag();
        l3.putInt("minecraft:lock", 99);
        items.add(item("minecraft:stick", l3));

        // 43070 TooltipDisplayComponentFix (all components + hide_additional_tooltip + hide_tooltip).
        FastCompoundTag tComps = new FastCompoundTag();
        FastCompoundTag cpo = new FastCompoundTag();
        cpo.putBoolean("show_in_tooltip", false);
        FastCompoundTag pred = new FastCompoundTag();
        pred.putString("blocks", "minecraft:chain");
        cpo.put("predicates", listOf(pred));
        tComps.put("minecraft:can_place_on", cpo);
        FastCompoundTag cb = new FastCompoundTag();
        cb.putBoolean("show_in_tooltip", false);
        cb.put("predicates", listOf(pred.copy()));
        tComps.put("minecraft:can_break", cb);
        FastCompoundTag trim = new FastCompoundTag();
        trim.putBoolean("show_in_tooltip", false);
        trim.putString("pattern", "minecraft:spire");
        tComps.put("minecraft:trim", trim);
        FastCompoundTag unb = new FastCompoundTag();
        unb.putBoolean("show_in_tooltip", false);
        tComps.put("minecraft:unbreakable", unb);
        FastCompoundTag dye = new FastCompoundTag();
        dye.putInt("rgb", 0xFF00AA);
        dye.putBoolean("show_in_tooltip", false);
        tComps.put("minecraft:dyed_color", dye);
        FastCompoundTag ench = new FastCompoundTag();
        FastCompoundTag levels = new FastCompoundTag();
        levels.putInt("minecraft:sharpness", 5);
        ench.put("levels", levels);
        ench.putBoolean("show_in_tooltip", false);
        tComps.put("minecraft:enchantments", ench);
        FastCompoundTag sench = new FastCompoundTag();
        sench.put("levels", levels.copy());
        sench.putBoolean("show_in_tooltip", true);
        tComps.put("minecraft:stored_enchantments", sench);
        FastCompoundTag jb = new FastCompoundTag();
        jb.putString("song", "minecraft:cat");
        jb.putBoolean("show_in_tooltip", false);
        tComps.put("minecraft:jukebox_playable", jb);
        tComps.put("minecraft:hide_tooltip", new FastCompoundTag());
        tComps.put("minecraft:hide_additional_tooltip", new FastCompoundTag());
        tComps.put("minecraft:potion_contents", new FastCompoundTag());
        tComps.put("minecraft:fireworks", new FastCompoundTag());
        tComps.put("minecraft:map_id", FastIntTag.valueOf(7));
        items.add(item("minecraft:diamond_pickaxe", tComps));

        FastCompoundTag chest = be("minecraft:chest");
        chest.put("Items", items);
        c.put("block_entities", listOf(chest));
        checkChunk("food/lock/model/tooltip/46490", c, "minecraft:overworld", false);
    }

    private static void testVariantComponentsAndPainting() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastListTag items = new FastListTag(FastTag.TAG_COMPOUND);

        // salmon_bucket
        FastCompoundTag sBed = new FastCompoundTag();
        sBed.putString("type", "large");
        FastCompoundTag sc = new FastCompoundTag();
        sc.put("minecraft:bucket_entity_data", sBed);
        items.add(item("minecraft:salmon_bucket", sc));

        // axolotl_bucket (0..4)
        for (int v = 0; v <= 4; v++) {
            FastCompoundTag bed = new FastCompoundTag();
            bed.putInt("Variant", v);
            FastCompoundTag ac = new FastCompoundTag();
            ac.put("minecraft:bucket_entity_data", bed);
            items.add(item("minecraft:axolotl_bucket", ac));
        }

        // tropical_fish_bucket (all 12 patterns + colors)
        int[] patterns = {0, 1, 256, 257, 512, 513, 768, 769, 1024, 1025, 1280, 1281};
        for (int i = 0; i < patterns.length; i++) {
            int variant = patterns[i] | ((i % 16) << 16) | (((i * 3) % 16) << 24);
            FastCompoundTag bed = new FastCompoundTag();
            bed.putInt("BucketVariantTag", variant);
            FastCompoundTag tc = new FastCompoundTag();
            tc.put("minecraft:bucket_entity_data", bed);
            items.add(item("minecraft:tropical_fish_bucket", tc));
        }

        // painting (entity_data removed when only id+variant vs kept when extra key exists)
        FastCompoundTag p1 = new FastCompoundTag();
        p1.putString("id", "minecraft:painting");
        p1.putString("variant", "minecraft:kebab");
        FastCompoundTag pc1 = new FastCompoundTag();
        pc1.put("minecraft:entity_data", p1);
        items.add(item("minecraft:painting", pc1));

        FastCompoundTag p2 = new FastCompoundTag();
        p2.putString("id", "minecraft:painting");
        p2.putString("variant", "minecraft:aztec");
        p2.putBoolean("Glowing", true);
        FastCompoundTag pc2 = new FastCompoundTag();
        pc2.put("minecraft:entity_data", p2);
        items.add(item("minecraft:painting", pc2));

        FastCompoundTag chest = be("minecraft:chest");
        chest.put("Items", items);
        c.put("block_entities", listOf(chest));
        checkChunk("42990 variants and painting", c, "minecraft:overworld", false);
    }

    private static void testEntitiesDropChancesSaddleEquipment() {
        FastCompoundTag c = baseChunk("minecraft:full");

        // Zombie with ArmorDropChances (mix of 0.085f and custom), HandDropChances, body_armor_drop_chance, ArmorItems, HandItems, body_armor_item.
        FastCompoundTag z = entity("minecraft:zombie");
        z.put("ArmorDropChances", listOf(
                FastFloatTag.valueOf(0.085f), FastFloatTag.valueOf(0.5f),
                FastFloatTag.valueOf(0.085f), FastFloatTag.valueOf(1.0f)));
        z.put("HandDropChances", listOf(FastFloatTag.valueOf(0.25f), FastFloatTag.valueOf(0.085f)));
        z.putFloat("body_armor_drop_chance", 0.75f);
        z.put("ArmorItems", listOf(
                new FastCompoundTag(), item("minecraft:chain"),
                new FastCompoundTag(), item("minecraft:diamond_helmet")));
        z.put("HandItems", listOf(item("minecraft:iron_sword"), new FastCompoundTag()));
        z.put("body_armor_item", item("minecraft:wolf_armor"));
        z.putFloat("FallDistance", 3.5f);

        // Mob with all 0.085f drop chances and empty items -> omits drop_chances & equipment.
        FastCompoundTag skel = entity("minecraft:skeleton");
        skel.put("ArmorDropChances", listOf(
                FastFloatTag.valueOf(0.085f), FastFloatTag.valueOf(0.085f),
                FastFloatTag.valueOf(0.085f), FastFloatTag.valueOf(0.085f)));
        skel.put("HandDropChances", listOf(FastFloatTag.valueOf(0.085f), FastFloatTag.valueOf(0.085f)));
        skel.put("ArmorItems", listOf(new FastCompoundTag(), new FastCompoundTag()));
        skel.put("HandItems", listOf(new FastCompoundTag(), new FastCompoundTag()));

        // Horse with SaddleItem -> saddle + drop_chances.saddle=2.0f -> equipment.saddle.
        FastCompoundTag horse = entity("minecraft:horse");
        horse.put("SaddleItem", item("minecraft:saddle"));

        // Pig with Saddle=1b, Strider with Saddle=0b.
        FastCompoundTag pig = entity("minecraft:pig");
        pig.putBoolean("Saddle", true);
        FastCompoundTag strider = entity("minecraft:strider");
        strider.putBoolean("Saddle", false);

        c.put("entities", listOf(z, skel, horse, pig, strider));
        checkChunk("42930+43000+43010+43030", c, "minecraft:overworld", false);
    }

    private static void testBoatsPotionsSalmonInlinePosAndMisc() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastListTag ents = new FastListTag(FastTag.TAG_COMPOUND);

        // All boat & chest_boat types + default oak.
        String[] types = {null, "oak", "spruce", "birch", "jungle", "acacia", "cherry", "dark_oak", "mangrove", "bamboo"};
        for (String t : types) {
            FastCompoundTag b = entity("minecraft:boat");
            if (t != null) {
                b.putString("Type", t);
            }
            ents.add(b);
            FastCompoundTag cb = entity("minecraft:chest_boat");
            if (t != null) {
                cb.putString("Type", t);
            }
            cb.put("Items", listOf(item("minecraft:chain")));
            ents.add(cb);
        }

        // ThrownPotionSplitFix.
        FastCompoundTag p1 = entity("minecraft:potion");
        p1.put("Item", item("minecraft:lingering_potion"));
        FastCompoundTag p2 = entity("minecraft:potion");
        p2.put("Item", item("minecraft:splash_potion"));
        FastCompoundTag p3 = entity("minecraft:potion");
        ents.add(p1);
        ents.add(p2);
        ents.add(p3);

        // Salmon size fix.
        FastCompoundTag s1 = entity("minecraft:salmon");
        FastCompoundTag s2 = entity("minecraft:salmon");
        s2.putString("type", "small");
        FastCompoundTag s3 = entity("minecraft:salmon");
        s3.putString("type", "large");
        ents.add(s1);
        ents.add(s2);
        ents.add(s3);

        // tnt_minecart TNTFuse -> fuse + area_effect_cloud potion_duration_scale + locator_bar_icon.
        FastCompoundTag tm = entity("minecraft:tnt_minecart");
        tm.putInt("TNTFuse", 80);
        FastCompoundTag aec = entity("minecraft:area_effect_cloud");
        FastCompoundTag li = new FastCompoundTag();
        li.putInt("color", 0xFF0000);
        aec.put("locator_bar_icon", li);
        ents.add(tm);
        ents.add(aec);

        // 43140 InlineBlockPosFormatFix.
        FastCompoundTag vex = entity("minecraft:vex");
        vex.putInt("LifeTicks", 100);
        vex.putInt("BoundX", 1);
        vex.putInt("BoundY", 2);
        vex.putInt("BoundZ", 3);
        FastCompoundTag phantom = entity("minecraft:phantom");
        phantom.putInt("Size", 2);
        phantom.putInt("AX", 4);
        phantom.putInt("AY", 100);
        phantom.putInt("AZ", -5);
        FastCompoundTag turtle = entity("minecraft:turtle");
        turtle.putInt("TravelPosX", 10); // partial TravelPos still removed!
        turtle.putInt("HomePosX", 20);
        turtle.putInt("HomePosY", 64);
        turtle.putInt("HomePosZ", 30);
        turtle.putBoolean("HasEgg", true);
        FastCompoundTag frame = entity("minecraft:item_frame");
        frame.putInt("TileX", 5);
        frame.putInt("TileY", 65);
        frame.putInt("TileZ", -2);
        frame.putInt("SleepingX", 7);
        frame.putInt("SleepingY", 66);
        frame.putInt("SleepingZ", 8);
        ents.add(vex);
        ents.add(phantom);
        ents.add(turtle);
        ents.add(frame);

        c.put("entities", ents);
        checkChunk("boats/potions/salmon/inlinePos/misc", c, "minecraft:overworld", false);
    }

    private static void testBlockEntitiesAndLocksAndJigsaw() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastListTag bes = new FastListTag(FastTag.TAG_COMPOUND);

        // Jukebox (positive, zero, negative ticks).
        FastCompoundTag jb1 = be("minecraft:jukebox");
        jb1.putBoolean("IsPlaying", true);
        jb1.putLong("TickCount", 250L);
        jb1.putLong("RecordStartTick", 100L);
        jb1.put("RecordItem", item("minecraft:chain"));
        FastCompoundTag jb2 = be("minecraft:jukebox");
        jb2.putLong("TickCount", 100L);
        jb2.putLong("RecordStartTick", 150L);
        bes.add(jb1);
        bes.add(jb2);

        // Furnaces (CookTime, CookTimeTotal, BurnTime -> lit_time_remaining + lit_total_time).
        for (String fid : new String[]{"minecraft:furnace", "minecraft:smoker", "minecraft:blast_furnace"}) {
            FastCompoundTag f = be(fid);
            f.putShort("CookTime", (short) 10);
            f.putShort("CookTimeTotal", (short) 200);
            f.putShort("BurnTime", (short) 1600);
            bes.add(f);
        }

        // Locks on chests (valid, empty, non-string, broken).
        FastCompoundTag ch1 = be("minecraft:chest");
        ch1.putString("Lock", "Secret \"Key\"");
        FastCompoundTag ch2 = be("minecraft:chest");
        ch2.putString("Lock", "");
        FastCompoundTag ch3 = be("minecraft:chest");
        ch3.putInt("Lock", 5);
        FastCompoundTag ch4 = be("minecraft:chest");
        FastCompoundTag brokenInner = new FastCompoundTag();
        brokenInner.putString("minecraft:custom_name", "\"\"");
        FastCompoundTag broken = new FastCompoundTag();
        broken.put("components", brokenInner);
        ch4.put("lock", broken);
        bes.add(ch1);
        bes.add(ch2);
        bes.add(ch3);
        bes.add(ch4);

        // Jigsaw final_state (45410 FLAT_BLOCK_STATE).
        for (String fs : new String[]{"minecraft:chain", "chain", "chain[axis=y,waterlogged=false]", "minecraft:stone"}) {
            FastCompoundTag j = be("minecraft:jigsaw");
            j.putString("final_state", fs);
            bes.add(j);
        }

        // Piston with chain blockState.
        FastCompoundTag p = be("minecraft:piston");
        p.put("blockState", blockState("minecraft:chain", "axis", "y"));
        bes.add(p);

        // Trial spawner with only normal_config (must NOT bail out!).
        FastCompoundTag ts = be("minecraft:trial_spawner");
        ts.put("normal_config", new FastCompoundTag());
        bes.add(ts);

        c.put("block_entities", bes);
        checkChunk("BEs jukebox/furnace/locks/jigsaw/piston", c, "minecraft:overworld", false);
    }

    private static void testTextComponentsAndHoverClickEvents() {
        FastCompoundTag c = baseChunk("minecraft:full");
        FastCompoundTag sign = be("minecraft:sign");
        FastCompoundTag front = new FastCompoundTag();
        front.put("messages", listOf(
                FastStringTag.valueOf(""),
                FastStringTag.valueOf("\"\""),
                FastStringTag.valueOf("\"hello\""),
                FastStringTag.valueOf("{\"text\":\"Sign Line\"}")));
        front.put("filtered_messages", listOf(FastStringTag.valueOf("plain text")));
        sign.put("front_text", front);

        // Compound text components with stringified flags, hoverEvent, clickEvent.
        FastCompoundTag td = entity("minecraft:text_display");
        FastCompoundTag root = new FastCompoundTag();
        root.putString("text", "root");
        root.putString("bold", "true");
        root.putString("italic", "false");
        root.putString("underlined", "TRUE");
        root.putString("strikethrough", "nope");
        root.putString("obfuscated", "true");

        FastCompoundTag heText = new FastCompoundTag();
        heText.putString("action", "show_text");
        heText.put("value", FastStringTag.valueOf("{\"text\":\"Legacy\"}"));
        root.put("hoverEvent", heText);

        FastCompoundTag ceUrl = new FastCompoundTag();
        ceUrl.putString("action", "open_url");
        ceUrl.putString("value", "https://example.com");
        root.put("clickEvent", ceUrl);

        FastCompoundTag ex1 = new FastCompoundTag();
        FastCompoundTag heItem = new FastCompoundTag();
        heItem.putString("action", "show_item");
        heItem.put("contents", item("minecraft:chain"));
        ex1.put("hoverEvent", heItem);
        FastCompoundTag ceBadUrl = new FastCompoundTag();
        ceBadUrl.putString("action", "open_url");
        ceBadUrl.putString("value", "ftp://example.com");
        ex1.put("clickEvent", ceBadUrl);

        FastCompoundTag ex2 = new FastCompoundTag();
        FastCompoundTag heEnt = new FastCompoundTag();
        heEnt.putString("action", "show_entity");
        FastCompoundTag entContents = new FastCompoundTag();
        entContents.putString("id", "00000000-0000-0000-0000-000000000001");
        entContents.putString("type", "pig");
        entContents.put("name", FastStringTag.valueOf("\"Mr Pig\""));
        heEnt.put("contents", entContents);
        ex2.put("hoverEvent", heEnt);
        FastCompoundTag ceCmd = new FastCompoundTag();
        ceCmd.putString("action", "run_command");
        ceCmd.putString("value", "/say hi");
        ex2.put("clickEvent", ceCmd);

        FastCompoundTag ex3 = new FastCompoundTag();
        FastCompoundTag ceBadCmd = new FastCompoundTag();
        ceBadCmd.putString("action", "suggest_command");
        ceBadCmd.putString("value", "/say §a");
        ex3.put("clickEvent", ceBadCmd);

        FastCompoundTag ex4 = new FastCompoundTag();
        FastCompoundTag cePage = new FastCompoundTag();
        cePage.putString("action", "change_page");
        cePage.putString("value", "0");
        ex4.put("clickEvent", cePage);

        FastCompoundTag ex5 = new FastCompoundTag();
        FastCompoundTag ceBadPage = new FastCompoundTag();
        ceBadPage.putString("action", "change_page");
        ceBadPage.putString("value", "abc");
        ex5.put("clickEvent", ceBadPage);

        FastCompoundTag ex6 = new FastCompoundTag();
        FastCompoundTag ceFile = new FastCompoundTag();
        ceFile.putString("action", "open_file");
        ceFile.putString("value", "/tmp/a.txt");
        ex6.put("clickEvent", ceFile);

        root.put("extra", listOf(ex1, ex2, ex3, ex4, ex5, ex6));
        td.put("text", root);

        c.put("block_entities", listOf(sign));
        checkChunk("text components 42900 strings", c, "minecraft:overworld", false);

        FastCompoundTag compoundText = baseChunk("minecraft:full");
        compoundText.put("entities", listOf(td));
        checkBailout("compound TEXT_COMPONENT at 3839", compoundText);
    }

    private static void testLightHeightmapsAndChainRename() {
        FastCompoundTag c = baseChunk("minecraft:full");
        c.putBoolean("isLightOn", true);
        FastListTag secs = new FastListTag(FastTag.TAG_COMPOUND);
        FastCompoundTag sec = new FastCompoundTag();
        sec.putByte("Y", (byte) 0);
        sec.put("BlockLight", FastByteArrayTag.of(new byte[]{1, 2, 3}));
        sec.put("SkyLight", FastByteArrayTag.of(new byte[]{4, 5, 6}));
        FastCompoundTag bs = new FastCompoundTag();
        bs.put("palette", listOf(
                blockState("minecraft:chain", "axis", "y"),
                blockState("chain", "waterlogged", "true"),
                blockState("minecraft:creaking_heart", "active", "true"),
                blockState("minecraft:creaking_heart", "active", "false"),
                blockState("minecraft:test_block", "test_block_mode", "log")));
        bs.put("data", FastLongArrayTag.of(new long[]{0L}));
        sec.put("block_states", bs);
        secs.add(sec);
        c.put("sections", secs);

        FastCompoundTag bt = new FastCompoundTag();
        bt.putString("i", "minecraft:chain");
        c.put("block_ticks", listOf(bt));
        FastCompoundTag ud = new FastCompoundTag();
        FastCompoundTag nbt = new FastCompoundTag();
        nbt.putString("i", "chain");
        ud.put("neighbor_block_ticks", listOf(nbt));
        c.put("UpgradeData", ud);

        checkChunk("45370 light delete + 42940/43050/45410", c, "minecraft:overworld", false);
        checkChunk("45370 light delete eraseCache=true", c, "minecraft:overworld", true);
    }

    private static void testEntityChunks() {
        FastCompoundTag ec = new FastCompoundTag();
        ec.putInt("DataVersion", 3839);
        FastCompoundTag pig = entity("minecraft:pig");
        pig.putBoolean("Saddle", true);
        pig.putFloat("FallDistance", 2.0f);
        ec.put("Entities", listOf(pig));
        checkEntityChunk("entity chunk pig saddle", ec);

        FastCompoundTag empty = new FastCompoundTag();
        empty.putInt("DataVersion", 3839);
        empty.put("Entities", new FastListTag(FastTag.TAG_COMPOUND));
        checkEntityChunk("entity chunk empty", empty);
    }

    private static void testBailoutsLeaveInputUnmutated() {
        // 1. trial_spawner with both normal_config and ominous_config.
        FastCompoundTag c1 = baseChunk("minecraft:full");
        FastCompoundTag ts = be("minecraft:trial_spawner");
        ts.put("normal_config", new FastCompoundTag());
        ts.put("ominous_config", new FastCompoundTag());
        c1.put("block_entities", listOf(ts));
        checkBailout("trial_spawner both configs", c1);

        // 2. white_banner item with minecraft:item_name.
        FastCompoundTag c2 = baseChunk("minecraft:full");
        FastCompoundTag bc = new FastCompoundTag();
        bc.putString("minecraft:item_name", "{\"translate\":\"block.minecraft.ominous_banner\"}");
        FastCompoundTag chest = be("minecraft:chest");
        chest.put("Items", listOf(item("minecraft:white_banner", bc)));
        c2.put("block_entities", listOf(chest));
        checkBailout("white_banner ominous", c2);

        // 3. banner block entity with minecraft:item_name.
        FastCompoundTag c3 = baseChunk("minecraft:full");
        FastCompoundTag ban = be("minecraft:banner");
        ban.put("components", bc.copy());
        c3.put("block_entities", listOf(ban));
        checkBailout("banner BE ominous", c3);

        // 4. Complex JSON text string.
        FastCompoundTag c4 = baseChunk("minecraft:full");
        FastCompoundTag s4 = be("minecraft:sign");
        FastCompoundTag f4 = new FastCompoundTag();
        f4.put("messages", listOf(FastStringTag.valueOf("{\"text\":\"hi\",\"color\":\"red\"}")));
        s4.put("front_text", f4);
        c4.put("block_entities", listOf(s4));
        checkBailout("complex JSON sign text", c4);

        // 5. Legacy hoverEvent with value + non-show_text.
        FastCompoundTag c5 = baseChunk("minecraft:full");
        FastCompoundTag td5 = entity("minecraft:text_display");
        FastCompoundTag root5 = new FastCompoundTag();
        FastCompoundTag he5 = new FastCompoundTag();
        he5.putString("action", "show_item");
        he5.putString("value", "{id:\"minecraft:stone\"}");
        root5.put("hoverEvent", he5);
        td5.put("text", root5);
        c5.put("entities", listOf(td5));
        checkBailout("legacy hoverEvent show_item.value", c5);

        // 6. Post-3839 entity ID.
        FastCompoundTag c6 = baseChunk("minecraft:full");
        c6.put("entities", listOf(entity("minecraft:creaking")));
        checkBailout("post-3839 entity creaking", c6);

        // 7. Regression: painting/variant and non-string lock must not bypass nested bailout checks.
        FastCompoundTag c7 = baseChunk("minecraft:full");
        FastCompoundTag pComps = new FastCompoundTag();
        pComps.putString("minecraft:painting/variant", "minecraft:kebab");
        pComps.putString("minecraft:custom_name", "{\"text\":\"hi\",\"color\":\"red\"}");
        FastCompoundTag pChest = be("minecraft:chest");
        pChest.put("Items", listOf(item("minecraft:painting", pComps)));
        c7.put("block_entities", listOf(pChest));
        checkBailout("painting/variant does not bypass nested text bailout", c7);

        FastCompoundTag c8 = baseChunk("minecraft:full");
        FastCompoundTag lComps = new FastCompoundTag();
        lComps.putInt("minecraft:lock", 42);
        lComps.putString("minecraft:custom_name", "{\"text\":\"hi\",\"color\":\"red\"}");
        FastCompoundTag lChest = be("minecraft:chest");
        lChest.put("Items", listOf(item("minecraft:chest", lComps)));
        c8.put("block_entities", listOf(lChest));
        checkBailout("non-string lock does not bypass nested text bailout", c8);

        // 8. Regression: food.using_converts_to moved to minecraft:use_remainder must only upgrade once.
        FastCompoundTag c9 = baseChunk("minecraft:full");
        FastCompoundTag remComps = new FastCompoundTag();
        remComps.putInt("minecraft:custom_model_data", 42);
        remComps.putString("minecraft:lock", "key");
        FastCompoundTag remFood = new FastCompoundTag();
        remFood.putInt("nutrition", 2);
        remFood.putFloat("saturation", 1.0f);
        remFood.putFloat("eat_seconds", 3.0f);
        remComps.put("minecraft:food", remFood);
        FastCompoundTag outerFood = new FastCompoundTag();
        outerFood.putInt("nutrition", 4);
        outerFood.putFloat("saturation", 2.0f);
        outerFood.put("using_converts_to", item("minecraft:apple", remComps));
        FastCompoundTag outerComps = new FastCompoundTag();
        outerComps.put("minecraft:food", outerFood);
        FastCompoundTag fChest = be("minecraft:chest");
        fChest.put("Items", listOf(item("minecraft:mushroom_stew", outerComps)));
        c9.put("block_entities", listOf(fChest));
        checkChunk("food.using_converts_to upgraded exactly once", c9, "minecraft:overworld", false);
    }

    private static void testRealSeedWorldAndBenchmark() throws Exception {
        Path worldDir = Path.of(".local/runs/seed-worlds/1.20.6");
        if (!Files.isDirectory(worldDir)) {
            System.out.println("SKIP real 1.20.6 seed world test: not found");
            return;
        }
        String[][] dims = {
                {"minecraft:overworld", ""},
                {"minecraft:the_nether", "DIM-1"},
                {"minecraft:the_end", "DIM1"}
        };
        int realChunks = 0;
        int realChunksFast = 0;
        int realChunksBail = 0;
        int realEntities = 0;
        int realEntitiesFast = 0;
        int realEntitiesBail = 0;
        int mismatches = 0;
        List<FastCompoundTag> benchSamples = new ArrayList<>();
        List<String> benchDims = new ArrayList<>();

        for (String[] dimInfo : dims) {
            String dimId = dimInfo[0];
            Path dimRoot = dimInfo[1].isEmpty() ? worldDir : worldDir.resolve(dimInfo[1]);
            Path regionDir = dimRoot.resolve("region");
            if (Files.isDirectory(regionDir)) {
                List<Path> mcaFiles;
                try (var stream = Files.list(regionDir)) {
                    mcaFiles = stream.filter(p -> p.toString().endsWith(".mca")).sorted().toList();
                }
                for (Path mca : mcaFiles) {
                    McaFile.RegionCoords coords = McaFile.parseRegionFileName(mca.getFileName().toString());
                    if (coords == null) {
                        continue;
                    }
                    McaFile file = McaFile.read(mca, coords.rx(), coords.rz());
                    for (McaFile.ChunkSlot slot : file.presentChunks()) {
                        ByteSlice raw = RegionCodec.decompress(
                                slot.versionId(), slot.payload(), slot.payloadOffset(), slot.payloadLength());
                        FastCompoundTag orig = FastNbtIo.read(raw.data(), raw.offset(), raw.length());
                        if (orig.getInt("DataVersion", -1) != 3839) {
                            continue;
                        }
                        FastCompoundTag fastIn = orig.copy();
                        FastCompoundTag fastOut = FastPath1_20_6.tryUpgradeChunkTo5141(fastIn, 3839, dimId, false);
                        realChunks++;
                        if (fastOut == null) {
                            realChunksBail++;
                            if (!fastIn.exactEquals(orig)) {
                                mismatches++;
                                System.err.println("BAILOUT MUTATED " + mca.getFileName()
                                        + " (" + slot.chunkX() + "," + slot.chunkZ() + ")");
                            }
                            continue;
                        }
                        realChunksFast++;
                        if (benchSamples.size() < 256) {
                            benchSamples.add(orig.copy());
                            benchDims.add(dimId);
                        }
                        CompoundTag vanIn = FastNbtBridge.toVanilla(orig);
                        CompoundTag ctx = new CompoundTag();
                        ctx.putString("dimension", dimId);
                        vanIn.put("__context", ctx);
                        CompoundTag vanOut = updateDfu(DataFixTypes.CHUNK, vanIn, 3839, 5141);
                        vanOut.remove("__context");
                        vanOut.putInt("DataVersion", 5141);
                        FastCompoundTag vanFast = FastNbtBridge.fromVanilla(vanOut);
                        if (!fastOut.exactEquals(vanFast)) {
                            mismatches++;
                            if (mismatches <= 5) {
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
                List<Path> entFiles;
                try (var stream = Files.list(entDir)) {
                    entFiles = stream.filter(p -> p.toString().endsWith(".mca")).sorted().toList();
                }
                for (Path mca : entFiles) {
                    McaFile.RegionCoords coords = McaFile.parseRegionFileName(mca.getFileName().toString());
                    if (coords == null) {
                        continue;
                    }
                    McaFile file = McaFile.read(mca, coords.rx(), coords.rz());
                    for (McaFile.ChunkSlot slot : file.presentChunks()) {
                        ByteSlice raw = RegionCodec.decompress(
                                slot.versionId(), slot.payload(), slot.payloadOffset(), slot.payloadLength());
                        FastCompoundTag orig = FastNbtIo.read(raw.data(), raw.offset(), raw.length());
                        if (orig.getInt("DataVersion", -1) != 3839) {
                            continue;
                        }
                        FastCompoundTag fastIn = orig.copy();
                        FastCompoundTag fastOut = FastPath1_20_6.tryUpgradeEntityChunkTo5141(fastIn, 3839);
                        realEntities++;
                        if (fastOut == null) {
                            realEntitiesBail++;
                            if (!fastIn.exactEquals(orig)) {
                                mismatches++;
                            }
                            continue;
                        }
                        realEntitiesFast++;
                        CompoundTag vanOut = updateDfu(DataFixTypes.ENTITY_CHUNK, FastNbtBridge.toVanilla(orig), 3839, 5141);
                        vanOut.putInt("DataVersion", 5141);
                        FastCompoundTag vanFast = FastNbtBridge.fromVanilla(vanOut);
                        if (!fastOut.exactEquals(vanFast)) {
                            mismatches++;
                            if (mismatches <= 5) {
                                System.err.println("REAL ENTITY MISMATCH " + mca.getFileName()
                                        + " (" + slot.chunkX() + "," + slot.chunkZ() + ")");
                                printFirstDiff("root", fastOut, vanFast);
                            }
                        }
                    }
                }
            }
        }
        assertTrue("Real 1.20.6 parity (region=" + realChunksFast + "/" + realChunks
                + " fast, " + realChunksBail + " bail; entities=" + realEntitiesFast + "/" + realEntities
                + " fast, " + realEntitiesBail + " bail; mismatches=" + mismatches + ")",
                mismatches == 0 && realChunksFast > 0);
        System.out.printf("Real 1.20.6 parity: region=%d/%d fast (%d bail), entities=%d/%d fast (%d bail), mismatches=%d%n",
                realChunksFast, realChunks, realChunksBail, realEntitiesFast, realEntities, realEntitiesBail, mismatches);

        // Microbenchmark on up to 256 fast-path real 1.20.6 chunks.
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
            for (int i = 0; i < n; i++) {
                FastPath1_20_6.tryUpgradeChunkTo5141(benchSamples.get(i).copy(), 3839, benchDims.get(i), false);
                updateDfu(DataFixTypes.CHUNK, vanSamples.get(i).copy(), 3839, 5141);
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
                    FastCompoundTag r = FastPath1_20_6.tryUpgradeChunkTo5141(
                            fastCopies.get(base + i), 3839, benchDims.get(i), false);
                    sink += r.size();
                }
            }
            long fastNs = System.nanoTime() - t0;

            long t1 = System.nanoTime();
            int vanSink = 0;
            for (int i = 0; i < n; i++) {
                vanSink += updateDfu(DataFixTypes.CHUNK, vanSamples.get(i), 3839, 5141).size();
            }
            long vanNs = System.nanoTime() - t1;
            double fastUs = (fastNs / (double) (n * iters)) / 1000.0;
            double vanUs = (vanNs / (double) n) / 1000.0;
            System.out.printf("Microbench (%d real 1.20.6 chunks, sink=%d/%d): FastPath1_20_6 = %.2f us/chunk, Vanilla DFU = %.2f us/chunk, Speedup = %.1fx%n",
                    n, sink, vanSink, fastUs, vanUs, vanUs / fastUs);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static void checkChunk(String name, FastCompoundTag input, String dim, boolean eraseCache) {
        FastCompoundTag fastOut = FastPath1_20_6.tryUpgradeChunkTo5141(input.copy(), 3839, dim, eraseCache);
        assertTrue("CHUNK " + name + " took fast path", fastOut != null);
        if (fastOut == null) {
            return;
        }
        CompoundTag vanIn = FastNbtBridge.toVanilla(input);
        if (dim != null) {
            CompoundTag ctx = new CompoundTag();
            ctx.putString("dimension", dim);
            vanIn.put("__context", ctx);
        }
        CompoundTag vanOut = updateDfu(DataFixTypes.CHUNK, vanIn, 3839, 5141);
        if (dim != null) {
            vanOut.remove("__context");
        }
        if (eraseCache) {
            FastPathTestSupport.eraseVanillaCache(vanOut);
        }
        vanOut.putInt("DataVersion", 5141);
        assertExact("CHUNK " + name, fastOut, FastNbtBridge.fromVanilla(vanOut));
    }

    private static void checkEntityChunk(String name, FastCompoundTag input) {
        FastCompoundTag fastOut = FastPath1_20_6.tryUpgradeEntityChunkTo5141(input.copy(), 3839);
        assertTrue("ENTITY_CHUNK " + name + " took fast path", fastOut != null);
        if (fastOut == null) {
            return;
        }
        CompoundTag vanOut = updateDfu(DataFixTypes.ENTITY_CHUNK, FastNbtBridge.toVanilla(input), 3839, 5141);
        vanOut.putInt("DataVersion", 5141);
        assertExact("ENTITY_CHUNK " + name, fastOut, FastNbtBridge.fromVanilla(vanOut));
    }

    private static void checkBailout(String name, FastCompoundTag input) {
        FastCompoundTag snapshot = input.copy();
        FastCompoundTag out = FastPath1_20_6.tryUpgradeChunkTo5141(input, 3839, "minecraft:overworld", false);
        assertTrue("BAILOUT " + name + " returned null", out == null);
        assertExact("BAILOUT " + name + " left input unmutated", input, snapshot);
    }

    private static CompoundTag updateDfu(DataFixTypes type, CompoundTag tag, int from, int to) {
        DSL.TypeReference ref = switch (type) {
            case CHUNK -> References.CHUNK;
            case ENTITY_CHUNK -> References.ENTITY_CHUNK;
            default -> throw new IllegalArgumentException("Unexpected: " + type);
        };
        Dynamic<net.minecraft.nbt.Tag> out = fixer.update(ref, new Dynamic<>(NbtOps.INSTANCE, tag), from, to);
        return (CompoundTag) out.getValue();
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
        FastPathTestSupport.printFirstDiff(path, a, b);
    }

    private static FastCompoundTag baseChunk(String status) {
        FastCompoundTag c = new FastCompoundTag();
        c.putInt("DataVersion", 3839);
        c.putInt("xPos", 0);
        c.putInt("zPos", 0);
        c.putInt("yPos", -4);
        if (status != null) {
            c.putString("Status", status);
        }
        return c;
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

    private static FastCompoundTag mod(int[] uuid, String name, double amount, int op) {
        FastCompoundTag m = new FastCompoundTag();
        m.put("UUID", FastIntArrayTag.of(uuid));
        m.putString("Name", name);
        m.putDouble("Amount", amount);
        m.putInt("Operation", op);
        return m;
    }

    private static FastCompoundTag simpleAttr(String name, double base) {
        FastCompoundTag a = new FastCompoundTag();
        a.putString("Name", name);
        a.putDouble("Base", base);
        return a;
    }

    private static FastListTag listOf(FastTag... tags) {
        FastListTag list = new FastListTag();
        for (FastTag t : tags) {
            list.add(t);
        }
        return list;
    }
}
