package net.notenoughminecraft.fastdfu.nbt;

import java.util.Arrays;
import java.util.Objects;

/**
 * Mutable {@code TAG_List} (ID 9) preserving exact empty-list element types (0..12)
 * and matching Minecraft 26.4.1 heterogeneous-list wrapping/unwrapping semantics.
 */
public final class FastListTag implements FastTag {
    private static final FastTag[] EMPTY_ELEMENTS = new FastTag[0];

    private FastTag[] elements;
    private int size;
    private byte emptyElementType;
    private byte cachedRawType;

    public FastListTag() {
        this(TAG_END);
    }

    public FastListTag(byte emptyElementType) {
        this.elements = EMPTY_ELEMENTS;
        this.size = 0;
        this.emptyElementType = validateElementType(emptyElementType);
        this.cachedRawType = this.emptyElementType;
    }

    public FastListTag(int initialCapacity, byte emptyElementType) {
        this.elements = initialCapacity <= 0 ? EMPTY_ELEMENTS : new FastTag[initialCapacity];
        this.size = 0;
        this.emptyElementType = validateElementType(emptyElementType);
        this.cachedRawType = this.emptyElementType;
    }

    private FastListTag(FastTag[] elements, int size, byte emptyElementType, byte cachedRawType) {
        this.elements = elements;
        this.size = size;
        this.emptyElementType = emptyElementType;
        this.cachedRawType = cachedRawType;
    }

    static FastListTag wrapOwned(FastTag[] elements, int size, byte cachedRawType) {
        return new FastListTag(elements, size, TAG_END, cachedRawType);
    }

    private static byte validateElementType(byte type) {
        if (type < 0 || type > TAG_LONG_ARRAY) {
            throw new IllegalArgumentException("Invalid NBT list element type: " + type);
        }
        return type;
    }

    /**
     * Returns true iff {@code tag} matches Minecraft 26.4.1's heterogeneous list wrapper shape:
     * a single-entry compound whose sole key is the empty string {@code ""}.
     */
    public static boolean isWrapper(FastCompoundTag tag) {
        return tag.size() == 1 && tag.containsKey("");
    }

    /**
     * Unwraps a wrapper-shaped compound as performed by vanilla {@code ListTag.addAndUnwrap}.
     */
    public static FastTag tryUnwrap(FastCompoundTag tag) {
        if (tag.size() == 1) {
            FastTag inner = tag.get("");
            if (inner != null) {
                return inner;
            }
        }
        return tag;
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    /**
     * Returns the declared empty-list element type (0..12) when empty, or the
     * wire element type (common ID if homogeneous, {@link #TAG_COMPOUND} if heterogeneous)
     * when non-empty.
     */
    public byte elementType() {
        if (size == 0) {
            return emptyElementType;
        }
        return identifyRawElementType();
    }

    /**
     * Sets the element type to emit when this list is empty.
     */
    public void setEmptyElementType(byte type) {
        this.emptyElementType = validateElementType(type);
        if (size == 0) {
            this.cachedRawType = this.emptyElementType;
        }
    }

    /**
     * Matches vanilla {@code ListTag.identifyRawElementType()}: returns {@code 0} when empty,
     * the common tag ID when all elements share one ID, or {@code TAG_COMPOUND} (10) when mixed.
     */
    public byte identifyRawElementType() {
        if (size == 0) {
            return TAG_END;
        }
        byte cached = cachedRawType;
        if (cached >= 0) {
            return cached;
        }
        byte raw = elements[0].id();
        for (int i = 1; i < size; i++) {
            if (elements[i].id() != raw) {
                raw = TAG_COMPOUND;
                break;
            }
        }
        this.cachedRawType = raw;
        return raw;
    }

    public FastTag get(int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException(index);
        }
        return elements[index];
    }

    public FastTag set(int index, FastTag tag) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException(index);
        }
        Objects.requireNonNull(tag, "ListTag element");
        FastTag old = elements[index];
        elements[index] = tag;
        if (old.id() != tag.id()) {
            cachedRawType = -1;
        }
        return old;
    }

    public void add(FastTag tag) {
        Objects.requireNonNull(tag, "ListTag element");
        ensureCapacity(size + 1);
        byte tid = tag.id();
        if (size == 0) {
            cachedRawType = tid;
        } else if (cachedRawType >= 0 && cachedRawType != tid) {
            cachedRawType = TAG_COMPOUND;
        }
        elements[size++] = tag;
    }

    public void add(int index, FastTag tag) {
        if (index < 0 || index > size) {
            throw new IndexOutOfBoundsException(index);
        }
        Objects.requireNonNull(tag, "ListTag element");
        ensureCapacity(size + 1);
        if (index < size) {
            System.arraycopy(elements, index, elements, index + 1, size - index);
        }
        elements[index] = tag;
        byte tid = tag.id();
        if (size == 0) {
            cachedRawType = tid;
        } else if (cachedRawType >= 0 && cachedRawType != tid) {
            cachedRawType = TAG_COMPOUND;
        }
        size++;
    }

    /**
     * Adds an element, unwrapping single-entry {@code {"": elem}} wrapper compounds
     * identically to vanilla {@code ListTag.addAndUnwrap}.
     */
    public void addAndUnwrap(FastTag tag) {
        if (tag instanceof FastCompoundTag c) {
            add(tryUnwrap(c));
        } else {
            add(tag);
        }
    }

    public FastTag remove(int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException(index);
        }
        FastTag old = elements[index];
        int moved = size - index - 1;
        if (moved > 0) {
            System.arraycopy(elements, index + 1, elements, index, moved);
        }
        elements[--size] = null;
        if (size == 0) {
            cachedRawType = emptyElementType;
        } else {
            cachedRawType = -1;
        }
        return old;
    }

    public void clear() {
        Arrays.fill(elements, 0, size, null);
        size = 0;
        emptyElementType = TAG_END;
        cachedRawType = TAG_END;
    }

    public void addAll(FastListTag other) {
        if (other.size == 0) {
            return;
        }
        ensureCapacity(size + other.size);
        System.arraycopy(other.elements, 0, elements, size, other.size);
        size += other.size;
        cachedRawType = -1;
    }

    public FastListTag shallowCopy() {
        FastTag[] copied = size == 0 ? EMPTY_ELEMENTS : Arrays.copyOf(elements, size);
        return new FastListTag(copied, size, emptyElementType, cachedRawType);
    }

    /**
     * Copies this list with backing capacity {@code max(size, minCapacity)} so callers appending
     * a known number of elements avoid an immediate resize copy.
     */
    FastListTag shallowCopyWithCapacity(int minCapacity) {
        int cap = Math.max(size, minCapacity);
        FastTag[] copied = cap == 0 ? EMPTY_ELEMENTS : Arrays.copyOf(elements, cap);
        return new FastListTag(copied, size, emptyElementType, cachedRawType);
    }

    /**
     * Returns direct backing array reference for internal zero-alloc iteration (valid for indices {@code 0..size-1}).
     */
    FastTag[] rawElements() {
        return elements;
    }

    private void ensureCapacity(int minCapacity) {
        if (minCapacity > elements.length) {
            int newCap = Math.max(minCapacity, Math.max(4, elements.length << 1));
            elements = Arrays.copyOf(elements, newCap);
        }
    }

    @Override
    public byte id() {
        return TAG_LIST;
    }

    @Override
    public boolean exactEquals(FastTag other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof FastListTag o) || this.size != o.size) {
            return false;
        }
        if (this.size == 0) {
            return this.emptyElementType == o.emptyElementType;
        }
        for (int i = 0; i < size; i++) {
            if (!this.elements[i].exactEquals(o.elements[i])) {
                return false;
            }
        }
        return true;
    }

    @Override
    public FastListTag copy() {
        if (size == 0) {
            return new FastListTag(emptyElementType);
        }
        FastTag[] copied = new FastTag[size];
        for (int i = 0; i < size; i++) {
            copied[i] = elements[i].copy();
        }
        return new FastListTag(copied, size, emptyElementType, cachedRawType);
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof FastListTag o && exactEquals(o);
    }

    @Override
    public int hashCode() {
        if (size == 0) {
            return 31 + emptyElementType;
        }
        int h = 1;
        for (int i = 0; i < size; i++) {
            h = 31 * h + elements[i].hashCode();
        }
        return h;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < size; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(elements[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}
