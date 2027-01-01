package net.notenoughminecraft.fastdfu.io;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Shared atomic file replacement and world dimension discovery helpers.
 */
public final class AtomicFiles {
    private static final long PID = ProcessHandle.current().pid();
    private static final AtomicLong TEMP_SEQ = new AtomicLong();

    public record DiscoveredDimension(String id, Path dir) {
    }

    private AtomicFiles() {
    }

    public static void writeAtomic(Path target, byte[] data) throws IOException {
        writeAtomic(target, data, 0, data.length);
    }

    public static void writeAtomic(Path target, byte[] data, int offset, int length) throws IOException {
        Path abs = target.toAbsolutePath();
        Path parent = abs.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = siblingTempPath(abs);
        boolean moved = false;
        try {
            writeFullyToFile(tmp, data, offset, length);
            move(tmp, abs, true);
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public static void move(Path source, Path target, boolean replaceExisting) throws IOException {
        try {
            if (replaceExisting) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } else {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (AtomicMoveNotSupportedException e) {
            if (replaceExisting) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(source, target);
            }
        }
    }

    public static Path siblingTempPath(Path target) {
        String name = "." + target.getFileName() + "." + PID + "." + Thread.currentThread().threadId()
                + "." + TEMP_SEQ.incrementAndGet() + ".tmp";
        return target.resolveSibling(name);
    }

    /**
     * Discovers dimension directories under {@code worldDir/dimensions/<namespace>/<name>},
     * sorted deterministically by namespace and dimension directory name.
     */
    public static List<DiscoveredDimension> discoverDimensions(Path worldDir) throws IOException {
        Path dimsRoot = worldDir.resolve("dimensions");
        List<DiscoveredDimension> dims = new ArrayList<>();
        if (!Files.isDirectory(dimsRoot)) {
            return dims;
        }
        Comparator<Path> byName = Comparator.comparing(p -> p.getFileName().toString());
        try (Stream<Path> namespaces = Files.list(dimsRoot)) {
            for (Path ns : namespaces.sorted(byName).toList()) {
                if (!Files.isDirectory(ns)) {
                    continue;
                }
                String nsName = ns.getFileName().toString();
                try (Stream<Path> names = Files.list(ns)) {
                    for (Path name : names.sorted(byName).toList()) {
                        if (Files.isDirectory(name)) {
                            dims.add(new DiscoveredDimension(nsName + ":" + name.getFileName().toString(), name));
                        }
                    }
                }
            }
        }
        return dims;
    }

    private static void writeFullyToFile(Path path, byte[] data, int offset, int length) throws IOException {
        try (FileChannel ch = FileChannel.open(
                path,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            if (length > 0) {
                ByteBuffer buf = ByteBuffer.wrap(data, offset, length);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
            }
        }
    }
}
