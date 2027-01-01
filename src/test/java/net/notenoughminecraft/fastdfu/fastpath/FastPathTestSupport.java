package net.notenoughminecraft.fastdfu.fastpath;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.notenoughminecraft.fastdfu.nbt.FastCompoundTag;
import net.notenoughminecraft.fastdfu.nbt.FastListTag;
import net.notenoughminecraft.fastdfu.nbt.FastTag;

/**
 * Shared test assertions, diff printing, and class-isolation checks for fast-path parity tests.
 */
final class FastPathTestSupport {
    private FastPathTestSupport() {
    }

    static void assertClassHasNoMojangDeps(Class<?> clazz, java.util.function.BiConsumer<String, Boolean> assertTrue)
            throws IOException {
        String resource = clazz.getSimpleName() + ".class";
        try (InputStream in = clazz.getResourceAsStream(resource)) {
            assertTrue.accept(resource + " resource exists", in != null);
            if (in == null) {
                return;
            }
            String ascii = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue.accept("No net/minecraft reference in " + resource, !ascii.contains("net/minecraft/"));
            assertTrue.accept("No com/mojang reference in " + resource, !ascii.contains("com/mojang/"));
            assertTrue.accept("No org/apache/logging reference in " + resource, !ascii.contains("org/apache/logging/"));
        }
    }

    static void eraseVanillaCache(CompoundTag chunk) {
        chunk.remove("Heightmaps");
        chunk.remove("isLightOn");
        ListTag sections = chunk.getListOrEmpty("sections");
        for (Tag el : sections) {
            if (el instanceof CompoundTag sec) {
                sec.remove("BlockLight");
                sec.remove("SkyLight");
            }
        }
    }

    static void printFirstDiff(String path, FastTag a, FastTag b) {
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
}
