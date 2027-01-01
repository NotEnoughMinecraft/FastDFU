package net.notenoughminecraft.fastdfu.nbt;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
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
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

import java.util.Map;

/**
 * Lossless converter between {@link FastTag} and Minecraft 26.4.1's {@code net.minecraft.nbt.Tag}.
 *
 * <p>Uses {@code new FloatTag(...)} / {@code new DoubleTag(...)} instead of {@code valueOf(...)}
 * because vanilla's {@code valueOf} folds {@code -0.0} into {@code ZERO} ({@code +0.0}).
 * Heterogeneous {@link FastListTag}s map directly element-by-element because vanilla 26.4.1
 * {@link ListTag} also stores heterogeneous elements unwrapped in memory.
 */
public final class FastNbtBridge {
    private FastNbtBridge() {}

    public static CompoundTag toVanilla(FastCompoundTag src) {
        CompoundTag dst = new CompoundTag();
        Object2ObjectOpenHashMap<String, FastTag> map = src.rawMap();
        if (map != null) {
            for (Map.Entry<String, FastTag> e : map.object2ObjectEntrySet()) {
                dst.put(e.getKey(), toVanillaTag(e.getValue()));
            }
        } else {
            String[] keys = src.rawKeys();
            FastTag[] values = src.rawValues();
            int n = src.rawSize();
            for (int i = 0; i < n; i++) {
                dst.put(keys[i], toVanillaTag(values[i]));
            }
        }
        return dst;
    }

    @SuppressWarnings("removal")
    public static Tag toVanillaTag(FastTag src) {
        return switch (src) {
            case FastEndTag ignored -> EndTag.INSTANCE;
            case FastByteTag b -> ByteTag.valueOf(b.value());
            case FastShortTag s -> ShortTag.valueOf(s.value());
            case FastIntTag i -> IntTag.valueOf(i.value());
            case FastLongTag l -> LongTag.valueOf(l.value());
            // Use constructor directly so -0.0f/-0.0d and NaN payloads are not folded into ZERO.
            case FastFloatTag f -> new FloatTag(Float.intBitsToFloat(f.rawBits()));
            case FastDoubleTag d -> new DoubleTag(Double.longBitsToDouble(d.rawBits()));
            case FastByteArrayTag ba -> new ByteArrayTag(ba.toByteArray());
            case FastStringTag st -> StringTag.valueOf(st.value());
            case FastListTag list -> {
                ListTag dst = new ListTag();
                int n = list.size();
                FastTag[] elems = list.rawElements();
                for (int i = 0; i < n; i++) {
                    dst.add(toVanillaTag(elems[i]));
                }
                yield dst;
            }
            case FastCompoundTag c -> toVanilla(c);
            case FastIntArrayTag ia -> new IntArrayTag(ia.toIntArray());
            case FastLongArrayTag la -> new LongArrayTag(la.toLongArray());
        };
    }

    public static FastCompoundTag fromVanilla(CompoundTag src) {
        FastCompoundTag dst = new FastCompoundTag(src.size());
        for (Map.Entry<String, Tag> e : src.entrySet()) {
            dst.putUnique(e.getKey(), fromVanillaTag(e.getValue()));
        }
        return dst;
    }

    /**
     * Converts {@code src} without cloning {@code ByteArray}/{@code IntArray}/{@code LongArray}
     * backing arrays. Callers must discard {@code src} and avoid mutating its array tags afterward.
     */
    public static FastCompoundTag fromVanillaTakeOwnership(CompoundTag src) {
        FastCompoundTag dst = new FastCompoundTag(src.size());
        for (Map.Entry<String, Tag> e : src.entrySet()) {
            dst.putUnique(e.getKey(), fromVanillaTagTakeOwnership(e.getValue()));
        }
        return dst;
    }

    public static FastTag fromVanillaTag(Tag src) {
        return switch (src) {
            case EndTag ignored -> FastEndTag.INSTANCE;
            case ByteTag b -> FastByteTag.valueOf(b.value());
            case ShortTag s -> FastShortTag.valueOf(s.value());
            case IntTag i -> FastIntTag.valueOf(i.value());
            case LongTag l -> FastLongTag.valueOf(l.value());
            case FloatTag f -> FastFloatTag.ofRawBits(Float.floatToRawIntBits(f.value()));
            case DoubleTag d -> FastDoubleTag.ofRawBits(Double.doubleToRawLongBits(d.value()));
            case ByteArrayTag ba -> FastByteArrayTag.of(ba.getAsByteArray().clone());
            case StringTag st -> FastStringTag.valueOf(st.value());
            case ListTag list -> {
                int n = list.size();
                FastListTag dst = new FastListTag(n, FastTag.TAG_END);
                for (int i = 0; i < n; i++) {
                    dst.add(fromVanillaTag(list.get(i)));
                }
                yield dst;
            }
            case CompoundTag c -> fromVanilla(c);
            case IntArrayTag ia -> FastIntArrayTag.of(ia.getAsIntArray().clone());
            case LongArrayTag la -> FastLongArrayTag.of(la.getAsLongArray().clone());
            default -> throw new IllegalArgumentException("Unsupported vanilla Tag type: " + src.getClass());
        };
    }

    /**
     * Converts {@code src} without cloning primitive array tags. Callers must discard {@code src}.
     */
    public static FastTag fromVanillaTagTakeOwnership(Tag src) {
        return switch (src) {
            case EndTag ignored -> FastEndTag.INSTANCE;
            case ByteTag b -> FastByteTag.valueOf(b.value());
            case ShortTag s -> FastShortTag.valueOf(s.value());
            case IntTag i -> FastIntTag.valueOf(i.value());
            case LongTag l -> FastLongTag.valueOf(l.value());
            case FloatTag f -> FastFloatTag.ofRawBits(Float.floatToRawIntBits(f.value()));
            case DoubleTag d -> FastDoubleTag.ofRawBits(Double.doubleToRawLongBits(d.value()));
            case ByteArrayTag ba -> FastByteArrayTag.of(ba.getAsByteArray());
            case StringTag st -> FastStringTag.valueOf(st.value());
            case ListTag list -> {
                int n = list.size();
                FastListTag dst = new FastListTag(n, FastTag.TAG_END);
                for (int i = 0; i < n; i++) {
                    dst.add(fromVanillaTagTakeOwnership(list.get(i)));
                }
                yield dst;
            }
            case CompoundTag c -> fromVanillaTakeOwnership(c);
            case IntArrayTag ia -> FastIntArrayTag.of(ia.getAsIntArray());
            case LongArrayTag la -> FastLongArrayTag.of(la.getAsLongArray());
            default -> throw new IllegalArgumentException("Unsupported vanilla Tag type: " + src.getClass());
        };
    }
}
