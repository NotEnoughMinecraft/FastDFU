package net.notenoughminecraft.fastdfu.nbt;

import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Dynamic;
import com.mojang.serialization.MapLike;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.EndTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * Standalone main()-based test suite verifying bit-exact parity of FastNBT, FastNbtIo,
 * FastNbtBridge, RawDataVersionPatcher, and FastNbtOps against Minecraft 26.4.1 vanilla NBT.
 */
public final class FastNbtTest {
    private static int passed = 0;

    private FastNbtTest() {}

    public static void main(String[] args) throws Exception {
        testAll12TagsRoundTripAndVanillaParity();
        testFloatDoubleBitExactness();
        testModifiedUtf8AndCesu8();
        testLongStringFallback();
        testEmptyCompoundAndEmptyLists();
        testHeterogeneousLists();
        testCompoundPromotionAndMutations();
        testZeroCopySlicesCopyOnMutate();
        testDepthAndQuotaLimits();
        testMalformedInputs();
        testNonEmptyRootNameSkipped();
        testRawDataVersionPatcher();
        testFastNbtOpsParity();
        testKeyCacheTakeOwnershipAndScratchTrim();
        testStagedDuplicatesAndHoistedLists();
        System.out.println("PASS: all " + passed + " FastNbtTest assertions succeeded.");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAILED: " + msg);
        }
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("FAILED: " + msg + " | expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static void checkBytesEq(byte[] expected, byte[] actual, String msg) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError("FAILED: " + msg + " | len expected=" + expected.length
                    + " actual=" + actual.length);
        }
        passed++;
    }

    private static byte[] vanillaWrite(CompoundTag tag) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            NbtIo.write(tag, dos);
        }
        return baos.toByteArray();
    }

    private static CompoundTag vanillaRead(byte[] bytes) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes))) {
            return NbtIo.read(dis, NbtAccounter.unlimitedHeap());
        }
    }

    private static void testAll12TagsRoundTripAndVanillaParity() throws IOException {
        FastCompoundTag root = new FastCompoundTag();
        root.putInt("DataVersion", 5141);
        root.putByte("b_min", Byte.MIN_VALUE);
        root.putByte("b_max", Byte.MAX_VALUE);
        root.putShort("s_val", (short) -12345);
        root.putInt("i_val", 0xCAFEBABE);
        root.putLong("l_val", 0x0123456789ABCDEFL);
        root.putFloat("f_val", 3.1415927f);
        root.putDouble("d_val", Math.E);
        root.put("ba", FastByteArrayTag.of(new byte[]{0, 1, -1, 127, -128}));
        root.putString("str", "minecraft:stone");
        FastListTag list = new FastListTag();
        list.add(FastIntTag.valueOf(10));
        list.add(FastIntTag.valueOf(20));
        list.add(FastIntTag.valueOf(-30));
        root.put("list", list);
        FastCompoundTag nested = new FastCompoundTag();
        nested.putBoolean("isLightOn", true);
        nested.putString("Name", "minecraft:oak_log");
        root.put("nested", nested);
        root.put("ia", FastIntArrayTag.of(new int[]{1, -2, Integer.MAX_VALUE, Integer.MIN_VALUE}));
        root.put("la", FastLongArrayTag.of(new long[]{0L, -1L, Long.MAX_VALUE, Long.MIN_VALUE}));

        // Round-trip through FastNbtIo.
        byte[] fastBytes = FastNbtIo.write(root);
        FastCompoundTag decoded = FastNbtIo.read(fastBytes, 0, fastBytes.length);
        check(root.exactEquals(decoded), "FastNbtIo round-trip exactEquals");
        check(decoded.exactEquals(root), "FastNbtIo round-trip symmetric exactEquals");
        checkEq(root.hashCode(), decoded.hashCode(), "hashCode preserved");

        // Compare byte-for-byte via vanilla NbtIo.read -> FastNbtBridge -> FastNbtIo.write.
        CompoundTag vanillaFromFastBytes = vanillaRead(fastBytes);
        FastCompoundTag backFromVanilla = FastNbtBridge.fromVanilla(vanillaFromFastBytes);
        check(root.exactEquals(backFromVanilla), "vanilla read -> fromVanilla exactEquals");

        CompoundTag vanillaFromBridge = FastNbtBridge.toVanilla(root);
        byte[] vanillaBytes = vanillaWrite(vanillaFromBridge);
        FastCompoundTag fastFromVanillaBytes = FastNbtIo.read(vanillaBytes, 0, vanillaBytes.length);
        check(root.exactEquals(fastFromVanillaBytes), "vanilla write -> FastNbtIo read exactEquals");

        // Verify single-entry compound wire bytes match vanilla byte-for-byte!
        FastCompoundTag single = new FastCompoundTag();
        single.put("payload", root.get("ia").copy());
        byte[] fSingle = FastNbtIo.write(single);
        byte[] vSingle = vanillaWrite(FastNbtBridge.toVanilla(single));
        checkBytesEq(vSingle, fSingle, "wire bytes match vanilla byte-for-byte");

        // Verify sliced FastIntArrayTag / FastLongArrayTag remained lazy until accessed.
        FastIntArrayTag ia = decoded.getIntArray("ia");
        FastLongArrayTag la = decoded.getLongArray("la");
        FastByteArrayTag ba = decoded.getByteArray("ba");
        check(ia.isSliced(), "FastIntArrayTag stays sliced on read");
        check(la.isSliced(), "FastLongArrayTag stays sliced on read");
        check(ba.isSliced(), "FastByteArrayTag stays sliced on read");
        checkEq(0x7FFFFFFF, ia.get(2), "lazy int read without materializing");
        check(ia.isSliced(), "FastIntArrayTag.get() does not materialize array");
        checkEq(Long.MIN_VALUE, la.get(3), "lazy long read without materializing");
        check(la.isSliced(), "FastLongArrayTag.get() does not materialize array");
    }

    private static void testFloatDoubleBitExactness() throws IOException {
        int posZeroF = Float.floatToRawIntBits(0.0f);
        int negZeroF = Float.floatToRawIntBits(-0.0f);
        int nan1F = 0x7FC01234;
        int nan2F = 0x7FC05678;
        int posInfF = Float.floatToRawIntBits(Float.POSITIVE_INFINITY);
        int negInfF = Float.floatToRawIntBits(Float.NEGATIVE_INFINITY);

        long posZeroD = Double.doubleToRawLongBits(0.0d);
        long negZeroD = Double.doubleToRawLongBits(-0.0d);
        long nan1D = 0x7FF8000000001234L;
        long nan2D = 0x7FF8000000005678L;
        long posInfD = Double.doubleToRawLongBits(Double.POSITIVE_INFINITY);
        long negInfD = Double.doubleToRawLongBits(Double.NEGATIVE_INFINITY);

        check(!FastFloatTag.ofRawBits(posZeroF).exactEquals(FastFloatTag.ofRawBits(negZeroF)), "+0.0f != -0.0f");
        check(!FastFloatTag.valueOf(0.0f).exactEquals(FastFloatTag.valueOf(-0.0f)), "valueOf(+0.0f) != valueOf(-0.0f)");
        check(!FastFloatTag.ofRawBits(nan1F).exactEquals(FastFloatTag.ofRawBits(nan2F)), "distinct float NaN payloads");
        check(!FastDoubleTag.ofRawBits(posZeroD).exactEquals(FastDoubleTag.ofRawBits(negZeroD)), "+0.0d != -0.0d");
        check(!FastDoubleTag.valueOf(0.0d).exactEquals(FastDoubleTag.valueOf(-0.0d)), "valueOf(+0.0d) != valueOf(-0.0d)");
        check(!FastDoubleTag.ofRawBits(nan1D).exactEquals(FastDoubleTag.ofRawBits(nan2D)), "distinct double NaN payloads");
        check(!FastIntTag.valueOf(0).exactEquals(FastShortTag.valueOf((short) 0)), "int 0 != short 0");

        FastCompoundTag root = new FastCompoundTag();
        root.put("pf", FastFloatTag.ofRawBits(posZeroF));
        root.put("nf", FastFloatTag.ofRawBits(negZeroF));
        root.put("n1f", FastFloatTag.ofRawBits(nan1F));
        root.put("n2f", FastFloatTag.ofRawBits(nan2F));
        root.put("pif", FastFloatTag.ofRawBits(posInfF));
        root.put("nif", FastFloatTag.ofRawBits(negInfF));
        root.put("pd", FastDoubleTag.ofRawBits(posZeroD));
        root.put("nd", FastDoubleTag.ofRawBits(negZeroD));
        root.put("n1d", FastDoubleTag.ofRawBits(nan1D));
        root.put("n2d", FastDoubleTag.ofRawBits(nan2D));
        root.put("pid", FastDoubleTag.ofRawBits(posInfD));
        root.put("nid", FastDoubleTag.ofRawBits(negInfD));

        byte[] bytes = FastNbtIo.write(root);
        FastCompoundTag back = FastNbtIo.read(bytes, 0, bytes.length);
        check(root.exactEquals(back), "float/double raw bits preserved across FastNbtIo round-trip");
        checkEq(negZeroF, ((FastFloatTag) back.get("nf")).rawBits(), "-0.0f raw bits");
        checkEq(nan1F, ((FastFloatTag) back.get("n1f")).rawBits(), "nan1f raw bits");
        checkEq(nan2F, ((FastFloatTag) back.get("n2f")).rawBits(), "nan2f raw bits");
        checkEq(negZeroD, ((FastDoubleTag) back.get("nd")).rawBits(), "-0.0d raw bits");
        checkEq(nan1D, ((FastDoubleTag) back.get("n1d")).rawBits(), "nan1d raw bits");
        checkEq(nan2D, ((FastDoubleTag) back.get("n2d")).rawBits(), "nan2d raw bits");

        // Bridge preserves -0.0f/-0.0d (using FloatTag/DoubleTag constructor directly instead of valueOf).
        CompoundTag vanilla = FastNbtBridge.toVanilla(root);
        checkEq(negZeroF, Float.floatToRawIntBits(((FloatTag) vanilla.get("nf")).value()), "bridge preserves -0.0f");
        checkEq(negZeroD, Double.doubleToRawLongBits(((DoubleTag) vanilla.get("nd")).value()), "bridge preserves -0.0d");
        FastCompoundTag roundBridge = FastNbtBridge.fromVanilla(vanilla);
        checkEq(negZeroF, ((FastFloatTag) roundBridge.get("nf")).rawBits(), "bridge round-trip -0.0f");
        checkEq(negZeroD, ((FastDoubleTag) roundBridge.get("nd")).rawBits(), "bridge round-trip -0.0d");

        // Numeric conversion parity with vanilla FloatTag / DoubleTag (floor + saturated byte/short casts).
        float[] floatSamples = {
                0.0f, -0.0f, -1.5f, 1.9f, -128.1f, 127.9f, 300.0f, -300.5f,
                32767.9f, -32768.1f, 40000.0f, -40000.0f,
                Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
                -2147483648.0f, Math.nextDown(-2147483648.0f), 2147483648.0f,
                Math.nextDown((float) Long.MIN_VALUE), (float) Long.MAX_VALUE
        };
        for (float fv : floatSamples) {
            FloatTag vt = FloatTag.valueOf(fv);
            FastFloatTag ft = FastFloatTag.valueOf(fv);
            checkEq(vt.byteValue(), ft.byteValue(), "FloatTag.byteValue parity for " + fv);
            checkEq(vt.shortValue(), ft.shortValue(), "FloatTag.shortValue parity for " + fv);
            checkEq(vt.intValue(), ft.intValue(), "FloatTag.intValue parity for " + fv);
            checkEq(vt.longValue(), ft.longValue(), "FloatTag.longValue parity for " + fv);
        }
        double[] doubleSamples = {
                0.0d, -0.0d, -1.5d, 1.9d, -128.1d, 127.9d, 300.0d, -300.5d,
                32767.9d, -32768.1d, 40000.0d, -40000.0d,
                Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                -2147483648.5d, 2147483648.5d,
                Math.nextDown((double) Long.MIN_VALUE), 1e20d, -1e20d
        };
        for (double dv : doubleSamples) {
            DoubleTag vt = DoubleTag.valueOf(dv);
            FastDoubleTag ft = FastDoubleTag.valueOf(dv);
            checkEq(vt.byteValue(), ft.byteValue(), "DoubleTag.byteValue parity for " + dv);
            checkEq(vt.shortValue(), ft.shortValue(), "DoubleTag.shortValue parity for " + dv);
            checkEq(vt.intValue(), ft.intValue(), "DoubleTag.intValue parity for " + dv);
            checkEq(vt.longValue(), ft.longValue(), "DoubleTag.longValue parity for " + dv);
        }
    }

    private static void testModifiedUtf8AndCesu8() throws IOException {
        String[] samples = {
                "",
                "ascii_only_123",
                "embedded\u0000null\u0000bytes",
                "2byte:\u0080\u00E9\u07FF",
                "3byte:\u0800\u4E2D\u6587\uFFFF",
                "emoji:\uD83D\uDE00\uD83E\uDD80", // 😀🦀 surrogate pairs -> CESU-8
                "mixed\u0000é中\uD83D\uDE80!"
        };

        for (int i = 0; i < samples.length; i++) {
            String s = samples[i];
            FastCompoundTag fc = new FastCompoundTag();
            fc.putString("k_" + s, s);
            byte[] fastBytes = FastNbtIo.write(fc);

            CompoundTag vc = new CompoundTag();
            vc.putString("k_" + s, s);
            byte[] vanillaBytes = vanillaWrite(vc);

            checkBytesEq(vanillaBytes, fastBytes, "MUTF-8 wire bytes match vanilla for sample #" + i);

            FastCompoundTag decoded = FastNbtIo.read(vanillaBytes, 0, vanillaBytes.length);
            checkEq(s, decoded.getString("k_" + s), "MUTF-8 decode value matches sample #" + i);
            check(((FastStringTag) decoded.get("k_" + s)).hasCachedRawMutf8() || s.isEmpty(),
                    "non-empty string caches raw MUTF-8 bytes");
            checkBytesEq(vanillaBytes, FastNbtIo.write(decoded), "MUTF-8 raw cache rewrite matches sample #" + i);
        }

        // Exact 65535-byte boundary (21845 x 3-byte chars).
        String max3Byte = "\u4E2D".repeat(21845);
        checkEq(65535, FastNbtIo.encodedMutf8Length(max3Byte), "max 3-byte MUTF-8 length == 65535");
        FastCompoundTag maxTag = new FastCompoundTag();
        maxTag.putString("max", max3Byte);
        byte[] maxBytes = FastNbtIo.write(maxTag);
        checkEq(max3Byte, vanillaRead(maxBytes).getString("max").orElseThrow(), "65535-byte string readable by vanilla");
        checkEq(max3Byte, FastNbtIo.read(maxBytes, 0, maxBytes.length).getString("max"), "65535-byte string round-trip");

        // Non-canonical MUTF-8 (0x00) vs canonical (0xC0 0x80) decode identically to "\u0000":
        // equals/hashCode must stay transitive and match vanilla StringTag, while exactEquals preserves wire difference.
        byte[] nonCanonicalRaw = {0x00};
        byte[] canonicalRaw = {(byte) 0xC0, (byte) 0x80};
        FastStringTag nonCanonical = FastStringTag.ofDecodedWithRaw("\u0000", nonCanonicalRaw, 0, nonCanonicalRaw.length);
        FastStringTag canonical = FastStringTag.ofDecodedWithRaw("\u0000", canonicalRaw, 0, canonicalRaw.length);
        FastStringTag plain = FastStringTag.valueOf("\u0000");
        check(nonCanonical.equals(canonical), "non-canonical 0x00 equals canonical 0xC0 0x80");
        check(nonCanonical.equals(plain), "non-canonical 0x00 equals valueOf");
        check(canonical.equals(plain), "canonical 0xC0 0x80 equals valueOf");
        checkEq(plain.hashCode(), nonCanonical.hashCode(), "non-canonical hashCode matches valueOf");
        checkEq(plain.hashCode(), canonical.hashCode(), "canonical hashCode matches valueOf");
        check(!nonCanonical.exactEquals(canonical), "exactEquals still distinguishes raw 0x00 vs 0xC0 0x80");
    }

    private static void testLongStringFallback() throws IOException {
        String over65535Ascii = "a".repeat(65536);
        String over65535Multibyte = "\u4E2D".repeat(21846); // 65538 MUTF-8 bytes
        String over65535Nulls = "\u0000".repeat(32768); // 65536 MUTF-8 bytes

        for (String s : new String[]{over65535Ascii, over65535Multibyte, over65535Nulls}) {
            FastCompoundTag fc = new FastCompoundTag();
            fc.putString("big", s);
            byte[] fastBytes = FastNbtIo.write(fc);

            CompoundTag vc = new CompoundTag();
            vc.putString("big", s);
            byte[] vanillaBytes = vanillaWrite(vc);

            checkBytesEq(vanillaBytes, fastBytes, "StringFallbackDataOutput parity for len=" + s.length());
            checkEq("", FastNbtIo.read(fastBytes, 0, fastBytes.length).getString("big"),
                    "oversized string writes empty string");
        }
    }

    private static void testEmptyCompoundAndEmptyLists() throws IOException {
        FastCompoundTag empty = new FastCompoundTag();
        byte[] emptyBytes = FastNbtIo.write(empty);
        checkBytesEq(vanillaWrite(new CompoundTag()), emptyBytes, "empty compound wire bytes");
        check(empty.exactEquals(FastNbtIo.read(emptyBytes, 0, emptyBytes.length)), "empty compound round-trip");

        for (byte elemType = 0; elemType <= FastTag.TAG_LONG_ARRAY; elemType++) {
            FastCompoundTag c = new FastCompoundTag();
            c.put("emptyList", new FastListTag(elemType));
            byte[] bytes = FastNbtIo.write(c);
            FastCompoundTag back = FastNbtIo.read(bytes, 0, bytes.length);
            FastListTag backList = back.getList("emptyList");
            check(backList.isEmpty(), "empty list stays empty for type " + elemType);
            checkEq(elemType, backList.elementType(), "empty list preserves elementType=" + elemType);
            check(c.exactEquals(back), "empty list exactEquals for type " + elemType);

            // Different empty list element types must NOT be exactEqual.
            byte otherType = (byte) ((elemType + 1) % 13);
            FastCompoundTag diff = new FastCompoundTag();
            diff.put("emptyList", new FastListTag(otherType));
            check(!c.exactEquals(diff), "empty list type " + elemType + " != " + otherType);
        }
    }

    private static void testHeterogeneousLists() throws IOException {
        // Mixed types + wrapper-shaped compound {"": "wrapped"} + normal compound {"a": 1}.
        FastListTag mixed = new FastListTag();
        mixed.add(FastIntTag.valueOf(7));
        mixed.add(FastStringTag.valueOf("hello"));
        FastCompoundTag wrapperShaped = new FastCompoundTag();
        wrapperShaped.putString("", "inner");
        mixed.add(wrapperShaped);
        FastCompoundTag normal = new FastCompoundTag();
        normal.putInt("a", 1);
        mixed.add(normal);
        mixed.add(FastDoubleTag.ofRawBits(Double.doubleToRawLongBits(-0.0d)));

        FastCompoundTag root = new FastCompoundTag();
        root.put("mix", mixed);

        byte[] fastBytes = FastNbtIo.write(root);
        // Verify vanilla NbtIo.read produces the exact same structure and rewrites identically.
        CompoundTag vanillaRead = vanillaRead(fastBytes);
        FastCompoundTag fastRead = FastNbtIo.read(fastBytes, 0, fastBytes.length);
        check(root.exactEquals(fastRead), "heterogeneous list round-trips exactEquals");
        checkEq(5, vanillaRead.getListOrEmpty("mix").size(), "vanilla reads 5 heterogeneous elements");
        check(vanillaRead.getListOrEmpty("mix").get(0) instanceof IntTag it && it.value() == 7,
                "vanilla unwraps int element");
        check(vanillaRead.getListOrEmpty("mix").get(2) instanceof CompoundTag ct
                && "inner".equals(ct.getString("").orElse(null)), "vanilla double-unwraps wrapper-shaped compound");
        check(vanillaRead.getListOrEmpty("mix").get(3) instanceof CompoundTag ct2
                && ct2.getInt("a").orElse(0) == 1, "vanilla preserves normal compound");

        // Compare bridge -> vanilla -> write -> FastNbtIo read.
        CompoundTag bridged = FastNbtBridge.toVanilla(root);
        byte[] vanillaBytes = vanillaWrite(bridged);
        FastCompoundTag fromVanillaBytes = FastNbtIo.read(vanillaBytes, 0, vanillaBytes.length);
        check(root.exactEquals(fromVanillaBytes), "bridged heterogeneous list matches via vanilla write");

        // Homogeneous list of compounds containing a wrapper-shaped compound {"": 99}.
        FastListTag compList = new FastListTag();
        FastCompoundTag c1 = new FastCompoundTag();
        c1.putInt("x", 1);
        FastCompoundTag c2 = new FastCompoundTag();
        c2.putInt("", 99);
        compList.add(c1);
        compList.add(c2);
        FastCompoundTag compRoot = new FastCompoundTag();
        compRoot.put("cs", compList);
        byte[] cBytes = FastNbtIo.write(compRoot);
        FastCompoundTag cBack = FastNbtIo.read(cBytes, 0, cBytes.length);
        check(compRoot.exactEquals(cBack), "compound list with wrapper-shaped entry round-trips");
        CompoundTag vcBack = vanillaRead(cBytes);
        check(compRoot.exactEquals(FastNbtBridge.fromVanilla(vcBack)), "compound list matches vanilla NbtIo.read");
    }

    private static void testCompoundPromotionAndMutations() throws IOException {
        FastCompoundTag c = new FastCompoundTag();
        for (int i = 0; i < 16; i++) {
            c.putInt("k" + i, i);
        }
        check(!c.isPromoted(), "compound stays array-backed at 16 entries");
        checkEq(16, c.size(), "size is 16");

        // Overwriting existing key must NOT promote.
        c.putInt("k5", 500);
        check(!c.isPromoted(), "overwrite at 16 entries does not promote");
        checkEq(500, c.getInt("k5", -1), "overwritten value read back");

        // Inserting 17th unique key promotes to hash map.
        c.putInt("k16", 16);
        check(c.isPromoted(), "compound promotes at 17 entries");
        for (int i = 17; i < 200; i++) {
            c.putInt("k" + i, i * 3);
        }
        checkEq(200, c.size(), "size is 200 after inserts");
        checkEq(500, c.getInt("k5", -1), "k5 survived promotion");
        checkEq(199 * 3, c.getInt("k199", -1), "k199 present");

        byte[] bytes = FastNbtIo.write(c);
        FastCompoundTag decoded = FastNbtIo.read(bytes, 0, bytes.length);
        check(decoded.isPromoted(), "decoded 200-entry compound promoted");
        check(c.exactEquals(decoded), "200-entry compound round-trips exactEquals");

        // Test order-independent exactEquals between flat and promoted? Compare 200-entry reverse order.
        FastCompoundTag rev = new FastCompoundTag();
        for (int i = 199; i >= 0; i--) {
            rev.putInt("k" + i, i == 5 ? 500 : (i <= 16 ? i : i * 3));
        }
        check(c.exactEquals(rev), "order-independent exactEquals on 200-entry compounds");
        checkEq(c.hashCode(), rev.hashCode(), "order-independent hashCode on 200-entry compounds");

        // Remove & verify flat compound swap-remove.
        FastCompoundTag small = new FastCompoundTag();
        small.putInt("a", 1);
        small.putInt("b", 2);
        small.putInt("c", 3);
        small.remove("b");
        checkEq(2, small.size(), "small remove size");
        check(small.get("b") == null, "removed key absent");
        checkEq(1, small.getInt("a", -1), "remaining key a");
        checkEq(3, small.getInt("c", -1), "remaining key c");
    }

    private static void testZeroCopySlicesCopyOnMutate() throws IOException {
        FastCompoundTag src = new FastCompoundTag();
        src.put("ba", FastByteArrayTag.of(new byte[]{1, 2, 3, 4}));
        src.put("ia", FastIntArrayTag.of(new int[]{10, 20, 30}));
        src.put("la", FastLongArrayTag.of(new long[]{100L, 200L}));
        byte[] raw = FastNbtIo.write(src);
        byte[] snapshot = raw.clone();

        FastCompoundTag read = FastNbtIo.read(raw, 0, raw.length);
        read.getByteArray("ba").set(1, (byte) 99);
        read.getIntArray("ia").set(1, 999);
        read.getLongArray("la").set(1, 9999L);

        checkBytesEq(snapshot, raw, "mutating sliced tags does NOT corrupt backing read buffer");
        checkEq((byte) 99, read.getByteArray("ba").get(1), "mutated byte visible");
        checkEq(999, read.getIntArray("ia").get(1), "mutated int visible");
        checkEq(9999L, read.getLongArray("la").get(1), "mutated long visible");
    }

    private static void testDepthAndQuotaLimits() throws IOException {
        // Depth 512 exactly must succeed; 513 must throw.
        byte[] ok512 = buildNestedCompounds(512);
        FastCompoundTag okTag = FastNbtIo.read(ok512, 0, ok512.length);
        check(okTag != null, "depth 512 succeeds");

        byte[] bad513 = buildNestedCompounds(513);
        boolean threwDepth = false;
        try {
            FastNbtIo.read(bad513, 0, bad513.length);
        } catch (IOException e) {
            threwDepth = e.getMessage() != null && e.getMessage().contains("depth");
        }
        check(threwDepth, "depth 513 throws IOException");

        // Quota enforcement.
        FastCompoundTag big = new FastCompoundTag();
        big.put("data", FastByteArrayTag.of(new byte[4096]));
        byte[] bigBytes = FastNbtIo.write(big);
        boolean threwQuota = false;
        try {
            FastNbtIo.read(bigBytes, 0, bigBytes.length, 512L, 512);
        } catch (IOException e) {
            threwQuota = e.getMessage() != null && e.getMessage().contains("too big");
        }
        check(threwQuota, "maxBytes quota throws IOException");
    }

    private static byte[] buildNestedCompounds(int depth) {
        FastByteBuffer buf = new FastByteBuffer(depth * 4 + 4);
        buf.putByte(FastTag.TAG_COMPOUND);
        buf.putShort(0); // Root name.
        for (int i = 1; i < depth; i++) {
            buf.putByte(FastTag.TAG_COMPOUND);
            buf.putShort(0);
        }
        for (int i = 0; i < depth; i++) {
            buf.putByte(FastTag.TAG_END);
        }
        return buf.toByteArray();
    }

    private static void testMalformedInputs() {
        // List with elementType = 0 and count > 0 must throw IOException.
        byte[] badList = {
                FastTag.TAG_COMPOUND, 0, 0,
                FastTag.TAG_LIST, 0, 1, 'l',
                FastTag.TAG_END, 0, 0, 0, 2,
                FastTag.TAG_END
        };
        boolean threwList = false;
        try {
            FastNbtIo.read(badList, 0, badList.length);
        } catch (IOException e) {
            threwList = e.getMessage() != null && e.getMessage().contains("Missing type");
        }
        check(threwList, "ListTag with elementType=0 and count>0 throws IOException");

        // IntArray length overflow must throw IOException (not NegativeArraySizeException/OOM).
        byte[] overflowIa = {
                FastTag.TAG_COMPOUND, 0, 0,
                FastTag.TAG_INT_ARRAY, 0, 1, 'a',
                0x40, 0x00, 0x00, 0x00,
                FastTag.TAG_END
        };
        boolean threwOverflow = false;
        try {
            FastNbtIo.read(overflowIa, 0, overflowIa.length);
        } catch (IOException e) {
            threwOverflow = true;
        }
        check(threwOverflow, "IntArray overflow count throws IOException");

        // Regression: truncated TAG_List with huge count must fail bounds check before allocating FastTag[].
        byte[] hugeList = {
                FastTag.TAG_COMPOUND, 0, 0,
                FastTag.TAG_LIST, 0, 1, 'l',
                FastTag.TAG_COMPOUND, 0x05, (byte) 0xF5, (byte) 0xE1, 0x00, // 100,000,000
                FastTag.TAG_END
        };
        boolean threwHugeList = false;
        try {
            FastNbtIo.read(hugeList, 0, hugeList.length);
        } catch (IOException e) {
            threwHugeList = true;
        }
        check(threwHugeList, "Truncated huge ListTag count throws IOException without OOM");

        // Invalid root tag type must throw IOException.
        byte[] nonCompoundRoot = {FastTag.TAG_INT, 0, 0, 0, 0, 0, 1};
        boolean threwRoot = false;
        try {
            FastNbtIo.read(nonCompoundRoot, 0, nonCompoundRoot.length);
        } catch (IOException e) {
            threwRoot = true;
        }
        check(threwRoot, "non-compound root throws IOException");
    }

    private static void testNonEmptyRootNameSkipped() throws IOException {
        byte[] raw = {
                FastTag.TAG_COMPOUND, 0, 4, 'r', 'o', 'o', 't',
                FastTag.TAG_INT, 0, 11, 'D', 'a', 't', 'a', 'V', 'e', 'r', 's', 'i', 'o', 'n',
                0, 0, 0x12, 0x3F,
                FastTag.TAG_END
        };
        FastCompoundTag c = FastNbtIo.read(raw, 0, raw.length);
        checkEq(0x123F, c.getInt("DataVersion", -1), "non-empty root name skipped cleanly");
        checkEq(0x123F, RawDataVersionPatcher.peekDataVersion(raw, 0, raw.length),
                "RawDataVersionPatcher skips non-empty root name");
    }

    private static void testRawDataVersionPatcher() throws IOException {
        // 1. Nested DataVersion inside sub-compound MUST be ignored when top-level absent.
        FastCompoundTag nestedOnly = new FastCompoundTag();
        FastCompoundTag sub = new FastCompoundTag();
        sub.putInt("DataVersion", 1234);
        nestedOnly.put("sub", sub);
        byte[] nestedBytes = FastNbtIo.write(nestedOnly);
        checkEq(RawDataVersionPatcher.ABSENT,
                RawDataVersionPatcher.peekDataVersion(nestedBytes, 0, nestedBytes.length),
                "nested DataVersion ignored -> ABSENT");
        byte[] nestedCopy = nestedBytes.clone();
        check(!RawDataVersionPatcher.patchDataVersionInPlace(nestedCopy, 0, nestedCopy.length, 5141),
                "patch returns false when top-level absent");
        checkBytesEq(nestedBytes, nestedCopy, "failed patch leaves buffer untouched");

        // 2. Wrong type for top-level DataVersion -> INVALID and patch false.
        FastCompoundTag wrongType = new FastCompoundTag();
        wrongType.putShort("DataVersion", (short) 4671);
        byte[] wrongBytes = FastNbtIo.write(wrongType);
        checkEq(RawDataVersionPatcher.INVALID,
                RawDataVersionPatcher.peekDataVersion(wrongBytes, 0, wrongBytes.length),
                "wrong type DataVersion -> INVALID");
        check(!RawDataVersionPatcher.patchDataVersionInPlace(wrongBytes.clone(), 0, wrongBytes.length, 5141),
                "patch returns false on wrong type");

        // 3. Valid top-level DataVersion surrounded by arrays, lists, nested compounds (incl. nested DataVersion).
        FastCompoundTag valid = new FastCompoundTag();
        valid.put("sub", sub);
        FastListTag sections = new FastListTag();
        FastCompoundTag sec = new FastCompoundTag();
        sec.put("DataVersion", FastIntTag.valueOf(999));
        sec.put("BlockLight", FastByteArrayTag.of(new byte[2048]));
        sections.add(sec);
        valid.put("sections", sections);
        valid.put("ints", FastIntArrayTag.of(new int[]{1, 2, 3, 4}));
        valid.put("longs", FastLongArrayTag.of(new long[]{5L, 6L, 7L}));
        valid.putInt("DataVersion", 4671);
        valid.putString("extra", "hello\u0000world");
        valid.putInt("xPos", -7);

        byte[] raw = FastNbtIo.write(valid);
        byte[] orig = raw.clone();
        checkEq(4671, RawDataVersionPatcher.peekDataVersion(raw, 0, raw.length), "peek valid 4671");
        checkEq(-7, RawDataVersionPatcher.peekTopLevelInt(raw, 0, raw.length, "xPos".getBytes(StandardCharsets.UTF_8)),
                "peekTopLevelInt xPos == -7");

        // Embed slice with non-zero offset.
        byte[] padded = new byte[raw.length + 13];
        System.arraycopy(raw, 0, padded, 7, raw.length);
        checkEq(4671, RawDataVersionPatcher.peekDataVersion(padded, 7, raw.length), "peek with offset 7");
        check(RawDataVersionPatcher.patchDataVersionInPlace(padded, 7, raw.length, 5141), "patch with offset 7");
        checkEq(5141, RawDataVersionPatcher.peekDataVersion(padded, 7, raw.length), "peek patched 5141");

        // Verify ONLY the 4 DataVersion bytes changed across the entire buffer!
        int diffCount = 0;
        for (int i = 0; i < raw.length; i++) {
            if (orig[i] != padded[7 + i]) {
                diffCount++;
            }
        }
        check(diffCount > 0 && diffCount <= 4, "patch changed only DataVersion bytes (diffCount=" + diffCount + ")");
        FastCompoundTag reparsed = FastNbtIo.read(padded, 7, raw.length);
        checkEq(5141, reparsed.getInt("DataVersion", -1), "reparsed top-level DataVersion is 5141");
        checkEq(1234, reparsed.getCompound("sub").getInt("DataVersion", -1), "nested sub.DataVersion untouched");
        checkEq(999, ((FastCompoundTag) reparsed.getList("sections").get(0)).getInt("DataVersion", -1),
                "section DataVersion untouched");

        // 4. Truncated buffer returns INVALID and does not mutate.
        byte[] truncated = Arrays.copyOf(raw, raw.length - 1);
        byte[] truncSnap = truncated.clone();
        checkEq(RawDataVersionPatcher.INVALID,
                RawDataVersionPatcher.peekDataVersion(truncated, 0, truncated.length),
                "truncated buffer -> INVALID");
        check(!RawDataVersionPatcher.patchDataVersionInPlace(truncated, 0, truncated.length, 5141),
                "patch on truncated buffer returns false");
        checkBytesEq(truncSnap, truncated, "truncated buffer completely unmutated");
    }

    private static void testFastNbtOpsParity() {
        FastNbtOps fo = FastNbtOps.INSTANCE;
        NbtOps vo = NbtOps.INSTANCE;

        // Primitives & empty.
        check(fo.empty() == FastEndTag.INSTANCE, "empty is FastEndTag");
        checkEq(vo.createNumeric(42).getId(), fo.createNumeric(42).id(), "createNumeric produces DoubleTag");
        checkEq(vo.createBoolean(true).getId(), fo.createBoolean(true).id(), "createBoolean produces ByteTag");
        checkEq(vo.getBooleanValue(ByteTag.valueOf((byte) 1)).result(),
                fo.getBooleanValue(FastByteTag.ONE).result(), "getBooleanValue(1)");
        checkEq(vo.getBooleanValue(DoubleTag.valueOf(Double.NaN)).result(),
                fo.getBooleanValue(FastDoubleTag.valueOf(Double.NaN)).result(), "getBooleanValue(NaN) == true");
        checkEq(vo.getBooleanValue(DoubleTag.valueOf(-0.0d)).result(),
                fo.getBooleanValue(FastDoubleTag.valueOf(-0.0d)).result(), "getBooleanValue(-0.0) == false");
        checkEq(vo.getNumberValue(StringTag.valueOf("x")).isError(),
                fo.getNumberValue(FastStringTag.valueOf("x")).isError(), "getNumberValue on string errors");
        checkEq(vo.getStringValue(IntTag.valueOf(1)).isError(),
                fo.getStringValue(FastIntTag.valueOf(1)).isError(), "getStringValue on int errors");

        // mergeToList: EndTag, empty ByteArray, non-empty ByteArray + Byte (stays ByteArray), + String (promotes to List).
        FastTag baEmpty = FastByteArrayTag.of(new byte[0]);
        check(fo.mergeToList(baEmpty, FastByteTag.valueOf((byte) 1)).result().orElseThrow() instanceof FastListTag,
                "empty ByteArrayTag + byte -> FastListTag (matches vanilla)");
        check(vo.mergeToList(new ByteArrayTag(new byte[0]), ByteTag.valueOf((byte) 1)).result().orElseThrow() instanceof ListTag,
                "confirm vanilla empty ByteArrayTag + byte -> ListTag");

        FastTag baNonEmpty = FastByteArrayTag.of(new byte[]{1, 2});
        FastTag baMergedByte = fo.mergeToList(baNonEmpty, FastByteTag.valueOf((byte) 3)).result().orElseThrow();
        check(baMergedByte instanceof FastByteArrayTag && ((FastByteArrayTag) baMergedByte).length() == 3,
                "non-empty ByteArray + byte stays ByteArray");
        FastTag baMergedStr = fo.mergeToList(baNonEmpty, FastStringTag.valueOf("oops")).result().orElseThrow();
        check(baMergedStr instanceof FastListTag && ((FastListTag) baMergedStr).size() == 3,
                "non-empty ByteArray + string promotes to FastListTag");

        FastTag iaNonEmpty = FastIntArrayTag.of(new int[]{10, 20});
        check(fo.mergeToList(iaNonEmpty, FastIntTag.valueOf(30)).result().orElseThrow() instanceof FastIntArrayTag,
                "non-empty IntArray + int stays IntArray");
        check(fo.mergeToList(iaNonEmpty, FastLongTag.valueOf(30L)).result().orElseThrow() instanceof FastListTag,
                "non-empty IntArray + long promotes to FastListTag");

        FastTag laNonEmpty = FastLongArrayTag.of(new long[]{100L});
        check(fo.mergeToList(laNonEmpty, FastLongTag.valueOf(200L)).result().orElseThrow() instanceof FastLongArrayTag,
                "non-empty LongArray + long stays LongArray");
        check(fo.mergeToList(laNonEmpty, FastIntTag.valueOf(200)).result().orElseThrow() instanceof FastListTag,
                "non-empty LongArray + int promotes to FastListTag");

        check(fo.mergeToList(FastIntTag.valueOf(5), FastIntTag.valueOf(6)).isError(),
                "mergeToList on int errors");

        // getList & getStream over all CollectionTag equivalents.
        AtomicInteger byteCount = new AtomicInteger();
        fo.getList(baNonEmpty).result().orElseThrow().accept(t -> byteCount.incrementAndGet());
        checkEq(2, byteCount.get(), "getList iterates ByteArrayTag");
        checkEq(2L, fo.getStream(iaNonEmpty).result().orElseThrow().count(), "getStream over IntArrayTag");
        checkEq(1L, fo.getStream(laNonEmpty).result().orElseThrow().count(), "getStream over LongArrayTag");

        // createByteList uses 0..capacity() (matching vanilla NbtOps).
        ByteBuffer bb = ByteBuffer.wrap(new byte[]{1, 2, 3, 4});
        bb.position(1).limit(3);
        FastByteArrayTag fbb = (FastByteArrayTag) fo.createByteList(bb);
        ByteArrayTag vbb = (ByteArrayTag) vo.createByteList(bb);
        checkBytesEq(vbb.getAsByteArray(), fbb.toByteArray(), "createByteList reads 0..capacity() like vanilla");

        // getByteBuffer on sliced tag exposes arrayOffset 0 & exact length.
        byte[] backing = {9, 9, 10, 20, 30, 9};
        FastByteArrayTag sliced = FastByteArrayTag.slice(backing, 2, 3);
        ByteBuffer outBb = fo.getByteBuffer(sliced).result().orElseThrow();
        checkEq(3, outBb.remaining(), "getByteBuffer remaining on slice");
        checkEq(0, outBb.arrayOffset(), "getByteBuffer arrayOffset 0 on slice");
        checkEq((byte) 10, outBb.get(0), "getByteBuffer slice content");

        // IntStream / LongStream.
        FastTag createdIa = fo.createIntList(IntStream.of(3, 4, 5));
        check(Arrays.equals(new int[]{3, 4, 5}, fo.getIntStream(createdIa).result().orElseThrow().toArray()),
                "IntStream round-trip");
        FastTag createdLa = fo.createLongList(LongStream.of(6L, 7L));
        check(Arrays.equals(new long[]{6L, 7L}, fo.getLongStream(createdLa).result().orElseThrow().toArray()),
                "LongStream round-trip");

        // Map operations: createMap ignores non-string keys, mergeToMap reports invalid keys, getMap/remove/mapBuilder.
        FastTag createdMap = fo.createMap(Stream.of(
                Pair.of(FastStringTag.valueOf("a"), FastIntTag.valueOf(1)),
                Pair.of(FastIntTag.valueOf(99), FastIntTag.valueOf(2))
        ));
        checkEq(1, ((FastCompoundTag) createdMap).size(), "createMap skips non-string keys");
        checkEq(1, ((FastCompoundTag) createdMap).getInt("a", -1), "createMap keeps string key");

        Map<FastTag, FastTag> mixedKeys = new HashMap<>();
        mixedKeys.put(FastStringTag.valueOf("b"), FastIntTag.valueOf(2));
        mixedKeys.put(FastIntTag.valueOf(7), FastIntTag.valueOf(3));
        DataResult<FastTag> badMerge = fo.mergeToMap(createdMap, mixedKeys);
        check(badMerge.isError(), "mergeToMap with non-string key returns error");
        checkEq(2, ((FastCompoundTag) badMerge.resultOrPartial().orElseThrow()).getInt("b", -1),
                "mergeToMap partial result retains valid entries");

        MapLike<FastTag> ml = fo.getMap(createdMap).result().orElseThrow();
        checkEq(FastIntTag.valueOf(1), ml.get("a"), "MapLike.get(String)");
        checkEq(FastIntTag.valueOf(1), ml.get(FastStringTag.valueOf("a")), "MapLike.get(FastStringTag)");
        FastCompoundTag mergedFast = (FastCompoundTag) fo.mergeToMap(fo.empty(), ml).result().orElseThrow();
        check(mergedFast.exactEquals(createdMap), "mergeToMap(empty, FastMapLike)");

        FastCompoundTag removed = (FastCompoundTag) fo.remove(mergedFast, "a");
        checkEq(0, removed.size(), "remove returns copy without key");
        checkEq(1, mergedFast.size(), "remove does not mutate input");

        // Dynamic convertTo round-trip FastNbtOps <-> NbtOps!
        FastCompoundTag complex = new FastCompoundTag();
        complex.putInt("i", 42);
        complex.putString("s", "abc\u0000\uD83D\uDE00");
        complex.put("ba", FastByteArrayTag.of(new byte[]{1, 2}));
        complex.put("ia", FastIntArrayTag.of(new int[]{3, 4}));
        complex.put("la", FastLongArrayTag.of(new long[]{5L, 6L}));
        FastListTag l = new FastListTag();
        l.add(FastFloatTag.valueOf(1.5f));
        l.add(FastDoubleTag.valueOf(2.5d));
        complex.put("l", l);

        Tag convertedToVanilla = new Dynamic<>(fo, complex).convert(vo).getValue();
        FastTag convertedBack = new Dynamic<>(vo, convertedToVanilla).convert(fo).getValue();
        check(complex.exactEquals(convertedBack), "Dynamic convertTo FastNbtOps <-> NbtOps lossless");

        // Dynamic mapBuilder check.
        FastTag built = fo.mapBuilder()
                .add("x", fo.createInt(10))
                .add("y", fo.createString("hi"))
                .build(fo.empty())
                .result().orElseThrow();
        checkEq(10, ((FastCompoundTag) built).getInt("x", -1), "mapBuilder x");
        checkEq("hi", ((FastCompoundTag) built).getString("y"), "mapBuilder y");

        check(fo.mergeToList(fo.empty(), List.of(FastIntTag.valueOf(1), FastIntTag.valueOf(2)))
                .result().orElseThrow() instanceof FastListTag fl && fl.size() == 2, "mergeToList(empty, List)");
    }

    private static void testKeyCacheTakeOwnershipAndScratchTrim() throws IOException {
        // 1. Expanded FastKeyCache lookup + cached FastStringTag identity in FastNbtOps.
        String[] newlyCached = {"p", "t", "i", "Blocks", "waterlogged", "UUIDMost", "honey_level", "cauldron"};
        FastCompoundTag kcTag = new FastCompoundTag();
        for (int idx = 0; idx < newlyCached.length; idx++) {
            kcTag.putInt(newlyCached[idx], idx);
        }
        byte[] kcBytes = FastNbtIo.write(kcTag);
        FastCompoundTag kcRead = FastNbtIo.read(kcBytes, 0, kcBytes.length);
        for (String k : newlyCached) {
            byte[] utf8 = k.getBytes(StandardCharsets.UTF_8);
            String interned = FastKeyCache.lookup(utf8, 0, utf8.length);
            check(interned != null && interned.equals(k), "FastKeyCache contains " + k);
            check(kcRead.containsKey(k), "read compound contains " + k);
        }
        FastTag[] seenKey1 = new FastTag[1];
        FastTag[] seenKey2 = new FastTag[1];
        FastNbtOps.INSTANCE.getMapEntries(kcRead).result().orElseThrow().accept((k, v) -> {
            if (((FastStringTag) k).value().equals("p")) seenKey1[0] = k;
        });
        FastNbtOps.INSTANCE.getMapEntries(kcRead).result().orElseThrow().accept((k, v) -> {
            if (((FastStringTag) k).value().equals("p")) seenKey2[0] = k;
        });
        check(seenKey1[0] != null && seenKey1[0] == seenKey2[0], "FastNbtOps reuses cached FastStringTag for key 'p'");
        check(((FastStringTag) seenKey1[0]).hasCachedRawMutf8(), "cached key FastStringTag carries raw MUTF-8 bytes");

        // 2. FastNbtBridge.fromVanillaTakeOwnership shares backing primitive arrays (zero clone).
        byte[] baArr = {1, 2, 3};
        int[] iaArr = {10, 20};
        long[] laArr = {100L, 200L};
        CompoundTag vc = new CompoundTag();
        vc.putByteArray("ba", baArr);
        vc.putIntArray("ia", iaArr);
        vc.putLongArray("la", laArr);
        FastListTag dummy = new FastListTag();
        dummy.add(FastIntTag.valueOf(1));
        vc.put("list", FastNbtBridge.toVanillaTag(dummy));
        FastCompoundTag owned = FastNbtBridge.fromVanillaTakeOwnership(vc);
        check(owned.getByteArray("ba").getAsByteArray() == baArr, "takeOwnership shares byte[]");
        check(owned.getIntArray("ia").getAsIntArray() == iaArr, "takeOwnership shares int[]");
        check(owned.getLongArray("la").getAsLongArray() == laArr, "takeOwnership shares long[]");

        // 3. Single-pass MUTF-8 boundary: 21845 mixed chars & 21846 ASCII chars.
        String mixed21845 = "a\u0000\u4E2D".repeat(7281) + "xy"; // length = 21845
        checkEq(21845, mixed21845.length(), "mixed21845 length");
        String ascii21846 = "b".repeat(21846);
        FastCompoundTag strTag = new FastCompoundTag();
        strTag.putString("m", mixed21845);
        strTag.putString("a", ascii21846);
        byte[] strBytes = FastNbtIo.write(strTag);
        FastCompoundTag strBack = FastNbtIo.read(strBytes, 0, strBytes.length);
        checkEq(mixed21845, strBack.getString("m"), "single-pass MUTF-8 21845 mixed round-trip");
        checkEq(ascii21846, strBack.getString("a"), "21846 ASCII round-trip");

        // 4. Thread-local scratch buffer handles > 1 MiB write + trim without corrupting next small write.
        FastCompoundTag huge = new FastCompoundTag();
        huge.put("blob", FastByteArrayTag.of(new byte[1_500_000]));
        byte[] hugeBytes = FastNbtIo.write(huge);
        checkEq(1_500_000, FastNbtIo.read(hugeBytes, 0, hugeBytes.length).getByteArray("blob").length(),
                "huge >1 MiB scratch write round-trip");
        byte[] smallBytes = FastNbtIo.write(kcTag);
        check(kcTag.exactEquals(FastNbtIo.read(smallBytes, 0, smallBytes.length)),
                "small write after scratch trim intact");
    }

    private static void testStagedDuplicatesAndHoistedLists() throws IOException {
        // 1. Duplicate keys in staged compound (both cached and uncached, plus nested compound).
        FastByteBuffer raw = new FastByteBuffer(512);
        raw.putByte(FastTag.TAG_COMPOUND);
        raw.putShort(0);
        // Cached duplicate: "DataVersion" 100 -> 5141
        raw.putByte(FastTag.TAG_INT);
        raw.putMutf8WithFallback("DataVersion");
        raw.putInt(100);
        // Uncached duplicate: "dup_custom" "first" -> "second"
        raw.putByte(FastTag.TAG_STRING);
        raw.putMutf8WithFallback("dup_custom");
        raw.putMutf8WithFallback("first");
        // Nested compound with its own duplicate key (tests staging base isolation)
        raw.putByte(FastTag.TAG_COMPOUND);
        raw.putMutf8WithFallback("nested");
        raw.putByte(FastTag.TAG_INT);
        raw.putMutf8WithFallback("x");
        raw.putInt(1);
        raw.putByte(FastTag.TAG_INT);
        raw.putMutf8WithFallback("x");
        raw.putInt(9);
        raw.putByte(FastTag.TAG_END);
        // Overwrite outer cached & uncached keys
        raw.putByte(FastTag.TAG_INT);
        raw.putMutf8WithFallback("DataVersion");
        raw.putInt(5141);
        raw.putByte(FastTag.TAG_STRING);
        raw.putMutf8WithFallback("dup_custom");
        raw.putMutf8WithFallback("second");
        raw.putByte(FastTag.TAG_END);

        byte[] dupBytes = raw.toByteArray();
        FastCompoundTag dupTag = FastNbtIo.read(dupBytes, 0, dupBytes.length);
        checkEq(3, dupTag.size(), "staged dup compound size == 3");
        checkEq(5141, dupTag.getInt("DataVersion", -1), "cached dup last-wins");
        checkEq("second", dupTag.getString("dup_custom"), "uncached dup last-wins");
        checkEq(1, dupTag.getCompound("nested").size(), "nested staged dup size == 1");
        checkEq(9, dupTag.getCompound("nested").getInt("x", -1), "nested dup last-wins");

        // 16 unique keys + 17th duplicate must NOT promote.
        FastByteBuffer boundary = new FastByteBuffer(512);
        boundary.putByte(FastTag.TAG_COMPOUND);
        boundary.putShort(0);
        for (int i = 0; i < 16; i++) {
            boundary.putByte(FastTag.TAG_INT);
            boundary.putMutf8WithFallback("u" + i);
            boundary.putInt(i);
        }
        boundary.putByte(FastTag.TAG_INT);
        boundary.putMutf8WithFallback("u3");
        boundary.putInt(333);
        boundary.putByte(FastTag.TAG_END);
        byte[] bBytes = boundary.toByteArray();
        FastCompoundTag bTag = FastNbtIo.read(bBytes, 0, bBytes.length);
        check(!bTag.isPromoted(), "16 unique + 1 dup stays flat");
        checkEq(16, bTag.size(), "16 unique + 1 dup size == 16");
        checkEq(333, bTag.getInt("u3", -1), "16 unique + 1 dup value updated");

        // 2. All hoisted readList element types (BYTE, SHORT, INT, LONG, FLOAT, DOUBLE, STRING, COMPOUND).
        FastCompoundTag lists = new FastCompoundTag();
        FastListTag lb = new FastListTag(); lb.add(FastByteTag.valueOf((byte) -5)); lb.add(FastByteTag.valueOf((byte) 12));
        FastListTag ls = new FastListTag(); ls.add(FastShortTag.valueOf((short) -300)); ls.add(FastShortTag.valueOf((short) 400));
        FastListTag li = new FastListTag(); li.add(FastIntTag.valueOf(-100000)); li.add(FastIntTag.valueOf(200000));
        FastListTag ll = new FastListTag(); ll.add(FastLongTag.valueOf(-1234567890123L)); ll.add(FastLongTag.valueOf(9876543210987L));
        FastListTag lf = new FastListTag(); lf.add(FastFloatTag.ofRawBits(Float.floatToRawIntBits(-0.0f))); lf.add(FastFloatTag.ofRawBits(0x7FC01111));
        FastListTag ld = new FastListTag(); ld.add(FastDoubleTag.ofRawBits(Double.doubleToRawLongBits(-0.0d))); ld.add(FastDoubleTag.ofRawBits(0x7FF8000000002222L));
        FastListTag lst = new FastListTag(); lst.add(FastStringTag.valueOf("minecraft:stone")); lst.add(FastStringTag.valueOf("a\u0000b\uD83D\uDE00"));
        FastListTag lc = new FastListTag();
        FastCompoundTag c1 = new FastCompoundTag(); c1.putInt("x", 1);
        FastCompoundTag c2 = new FastCompoundTag(); c2.putInt("x", 2);
        lc.add(c1); lc.add(c2);
        lists.put("b", lb); lists.put("s", ls); lists.put("i", li); lists.put("l", ll);
        lists.put("f", lf); lists.put("d", ld); lists.put("st", lst); lists.put("c", lc);

        byte[] lBytes = FastNbtIo.write(lists);
        FastCompoundTag lRead = FastNbtIo.read(lBytes, 0, lBytes.length);
        check(lists.exactEquals(lRead), "all hoisted list types round-trip exactEquals");
        checkEq(FastTag.TAG_BYTE, lRead.getList("b").elementType(), "byte list elementType");
        checkEq(FastTag.TAG_SHORT, lRead.getList("s").elementType(), "short list elementType");
        checkEq(FastTag.TAG_INT, lRead.getList("i").elementType(), "int list elementType");
        checkEq(FastTag.TAG_LONG, lRead.getList("l").elementType(), "long list elementType");
        checkEq(FastTag.TAG_FLOAT, lRead.getList("f").elementType(), "float list elementType");
        checkEq(FastTag.TAG_DOUBLE, lRead.getList("d").elementType(), "double list elementType");
        checkEq(FastTag.TAG_STRING, lRead.getList("st").elementType(), "string list elementType");
        checkEq(FastTag.TAG_COMPOUND, lRead.getList("c").elementType(), "compound list elementType");

        // Second read hits thread-local StringValueCache for "minecraft:stone" and returns identical immutable tag!
        FastCompoundTag lRead2 = FastNbtIo.read(lBytes, 0, lBytes.length);
        check(lRead.getList("st").get(0) == lRead2.getList("st").get(0),
                "string value cache returns identical FastStringTag across reads");
    }
}
