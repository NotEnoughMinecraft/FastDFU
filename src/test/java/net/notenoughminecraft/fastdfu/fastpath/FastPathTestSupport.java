package net.notenoughminecraft.fastdfu.fastpath;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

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
 * Shared JUnit assertions, diff formatting, and class-isolation checks for fast-path parity tests.
 */
final class FastPathTestSupport {
    private FastPathTestSupport() {
    }

    static void assertClassHasNoMojangDeps(Class<?> clazz) throws IOException {
        String resource = clazz.getSimpleName() + ".class";
        try (InputStream in = clazz.getResourceAsStream(resource)) {
            assertNotNull(in, resource + " resource exists");
            String ascii = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertFalse(ascii.contains("net/minecraft/"), "No net/minecraft reference in " + resource);
            assertFalse(ascii.contains("com/mojang/"), "No com/mojang reference in " + resource);
            assertFalse(ascii.contains("org/apache/logging/"), "No org/apache/logging reference in " + resource);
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

    static void assertExact(String label, FastTag actual, FastTag expected) {
        if (!actual.exactEquals(expected)) {
            fail("FAIL [" + label + "]\n" + firstDiff("root", actual, expected));
        }
    }

    static String firstDiff(String path, FastTag a, FastTag b) {
        if (a.id() != b.id()) {
            return "  type mismatch at " + path + ": actual=" + a.id() + "(" + a + ") vs expected=" + b.id() + "(" + b + ")";
        }
        if (a instanceof FastCompoundTag ca && b instanceof FastCompoundTag cb) {
            for (String k : ca.keySet()) {
                if (!cb.containsKey(k)) {
                    return "  extra key at " + path + "." + k + ": " + ca.get(k);
                }
                FastTag va = ca.get(k);
                FastTag vb = cb.get(k);
                if (!va.exactEquals(vb)) {
                    return firstDiff(path + "." + k, va, vb);
                }
            }
            for (String k : cb.keySet()) {
                if (!ca.containsKey(k)) {
                    return "  missing key at " + path + "." + k + ": " + cb.get(k);
                }
            }
        } else if (a instanceof FastListTag la && b instanceof FastListTag lb) {
            if (la.size() != lb.size()) {
                return "  list size mismatch at " + path + ": actual=" + la.size() + " vs expected=" + lb.size();
            }
            if (la.isEmpty() && la.elementType() != lb.elementType()) {
                return "  empty list elementType mismatch at " + path
                        + ": actual=" + la.elementType() + " vs expected=" + lb.elementType();
            }
            for (int i = 0; i < la.size(); i++) {
                if (!la.get(i).exactEquals(lb.get(i))) {
                    return firstDiff(path + "[" + i + "]", la.get(i), lb.get(i));
                }
            }
        } else {
            return "  value mismatch at " + path + ": actual=" + a + " vs expected=" + b;
        }
        return "  unknown mismatch at " + path;
    }
}
