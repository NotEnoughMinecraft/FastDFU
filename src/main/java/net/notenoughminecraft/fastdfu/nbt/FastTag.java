package net.notenoughminecraft.fastdfu.nbt;

/**
 * Sealed root interface for FastDFU's compact, bit-exact NBT DOM.
 */
public sealed interface FastTag permits
        FastEndTag,
        FastNumericTag,
        FastByteArrayTag,
        FastStringTag,
        FastListTag,
        FastCompoundTag,
        FastIntArrayTag,
        FastLongArrayTag {

    byte TAG_END = 0;
    byte TAG_BYTE = 1;
    byte TAG_SHORT = 2;
    byte TAG_INT = 3;
    byte TAG_LONG = 4;
    byte TAG_FLOAT = 5;
    byte TAG_DOUBLE = 6;
    byte TAG_BYTE_ARRAY = 7;
    byte TAG_STRING = 8;
    byte TAG_LIST = 9;
    byte TAG_COMPOUND = 10;
    byte TAG_INT_ARRAY = 11;
    byte TAG_LONG_ARRAY = 12;

    /**
     * Returns the NBT binary tag ID (0..12).
     */
    byte id();

    /**
     * Checks strict structural and bit-exact equality against {@code other}:
     * tag IDs must match, floats/doubles compare raw IEEE-754 bits
     * ({@code -0.0 != +0.0} and distinct NaN payloads differ), empty lists
     * compare their declared element types, arrays compare element-by-element,
     * and compounds compare key-value sets regardless of insertion order.
     */
    boolean exactEquals(FastTag other);

    /**
     * Returns a deep copy of this tag (immutable tags return {@code this}).
     */
    FastTag copy();
}
