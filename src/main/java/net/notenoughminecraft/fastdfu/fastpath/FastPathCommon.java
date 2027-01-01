package net.notenoughminecraft.fastdfu.fastpath;

import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastIntTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastStringTag;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Shared zero-dependency helpers for {@link FastPath1_21_11} and {@link FastPath1_20_6}.
 *
 * <p>Must never reference {@code net.minecraft.*}, {@code com.mojang.*}, or Log4j2 classes.
 */
final class FastPathCommon {
    static final FastIntTag TAG_ONE_INT = FastIntTag.valueOf(1);
    static final String[] ALL_EQUIP_SLOTS = {
            "mainhand", "offhand", "feet", "legs", "chest", "head", "body", "saddle"
    };

    private FastPathCommon() {
    }

    static void renameField(FastCompoundTag tag, String oldKey, String newKey) {
        FastTag val = tag.remove(oldKey);
        if (val != null) {
            tag.put(newKey, val);
        }
    }

    static FastCompoundTag expandBareItemString(FastStringTag itemId) {
        FastCompoundTag expanded = new FastCompoundTag(2);
        expanded.put("id", itemId);
        expanded.put("count", TAG_ONE_INT);
        return expanded;
    }

    static void setEmptyEndIfEmpty(FastListTag list) {
        if (list.isEmpty()) {
            list.setEmptyElementType(FastTag.TAG_END);
        }
    }

    /**
     * Exact match for {@code NamespacedSchema.ensureNamespaced(String)}.
     */
    static String ensureNamespaced(String input) {
        if ("DUMMY".equals(input)) {
            return input;
        }
        int colon = input.indexOf(':');
        if (colon == 0) {
            return "minecraft" + input;
        }
        if (colon > 0) {
            return input;
        }
        return "minecraft:" + input;
    }
}
