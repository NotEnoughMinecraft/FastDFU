package net.notenoughminecraft.fastdfu.nbt;

/**
 * Sealed interface for all six numeric NBT tag types.
 */
public sealed interface FastNumericTag extends FastTag permits
        FastByteTag,
        FastShortTag,
        FastIntTag,
        FastLongTag,
        FastFloatTag,
        FastDoubleTag {

    byte byteValue();

    short shortValue();

    int intValue();

    long longValue();

    float floatValue();

    double doubleValue();

    Number box();
}
