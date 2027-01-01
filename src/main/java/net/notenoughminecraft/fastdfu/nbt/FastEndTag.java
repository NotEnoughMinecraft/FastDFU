package net.notenoughminecraft.fastdfu.nbt;

/**
 * Singleton representation of {@code TAG_End} (ID 0), also used as {@link FastNbtOps#empty()}.
 */
public final class FastEndTag implements FastTag {
    public static final FastEndTag INSTANCE = new FastEndTag();

    private FastEndTag() {}

    @Override
    public byte id() {
        return TAG_END;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        return other == INSTANCE;
    }

    @Override
    public FastEndTag copy() {
        return this;
    }

    @Override
    public boolean equals(Object obj) {
        return obj == INSTANCE;
    }

    @Override
    public int hashCode() {
        return 0;
    }

    @Override
    public String toString() {
        return "END";
    }
}
