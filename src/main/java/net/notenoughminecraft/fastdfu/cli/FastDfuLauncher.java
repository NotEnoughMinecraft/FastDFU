package net.notenoughminecraft.fastdfu.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import net.notenoughminecraft.fastdfu.dfu.DfuPatchAgent;

/**
 * Executable JAR entry point for {@code java -jar fastdfu.jar} and {@code java -jar fastdfu-standalone.jar}.
 *
 * <p>Resolves Minecraft 26.4.1 server and library jars from:
 * <ol>
 *   <li>An already-populated parent classpath (when launched via {@code -cp ...}).</li>
 *   <li>An explicit override ({@code -Dfastdfu.mcUnpacked} or {@code FASTDFU_MC_UNPACKED}).</li>
 *   <li>Local unpacked jars or {@code server.jar} under {@code .local/mc/26.4.1/} relative to the
 *       working directory or the running jar (unpacked into the OS temp directory).</li>
 *   <li>An existing unpacked cache under the OS temp directory ({@code java.io.tmpdir}).</li>
 *   <li>When auto-download is enabled ({@code FastDFU-Auto-Download: true} manifest attribute in
 *       {@code fastdfu-standalone.jar}, or {@code -Dfastdfu.autoDownload=true}), downloads the
 *       official Minecraft 26.4.1 {@code server.jar} from Mojang into temp, verifies its SHA-1,
 *       unpacks the required jars into temp, and deletes the downloaded {@code server.jar}.</li>
 * </ol>
 *
 * <p>When launched without {@code -javaagent}, loads {@code Fold}, {@code Comp}, and {@code Apply}
 * through {@link DfuPatchAgent#transformClassBytes} inside an isolated child {@link URLClassLoader}
 * so all DFU optimizations remain active with a single {@code java -jar} command.
 */
public final class FastDfuLauncher {
    private static final String MC_VERSION = "26.4.1";
    private static final String MANIFEST_URL = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String SERVER_JAR_REL = "META-INF/versions/" + MC_VERSION + "/server-" + MC_VERSION + ".jar";
    private static final String LIBS_PREFIX = "META-INF/libraries/";
    private static final String READY_MARKER = ".fastdfu-ready";
    private static final String DOWNLOADED_DIR_NAME = "mc-" + MC_VERSION + "-official";
    private static final String AUTO_DOWNLOAD_ATTR = "FastDFU-Auto-Download";
    private static final String MAIN_CLASS = "net.notenoughminecraft.fastdfu.cli.FastDfuMain";
    private static final String LAUNCHER_CLASS = FastDfuLauncher.class.getName();
    private static final String AGENT_CLASS = DfuPatchAgent.class.getName();
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(180);

    private FastDfuLauncher() {
    }

    public static void main(String[] args) {
        if (System.getProperty("log4j2.statusLoggerLevel") == null) {
            System.setProperty("log4j2.statusLoggerLevel", "OFF");
        }
        String[] effectiveArgs = args.length == 0 ? new String[] { "--help" } : args;
        boolean helpOnly = effectiveArgs.length == 1
                && ("-h".equals(effectiveArgs[0]) || "--help".equals(effectiveArgs[0]));

        try {
            ClassLoader current = FastDfuLauncher.class.getClassLoader();
            if (isClassPresent("net.minecraft.SharedConstants", current)) {
                invokeMain(current, effectiveArgs);
                return;
            }

            Path selfPath = resolveSelfPath();
            boolean autoDownload = resolveAutoDownload(selfPath);
            List<Path> mcJars;
            try {
                mcJars = resolveMcJars(selfPath, autoDownload && !helpOnly, !helpOnly);
            } catch (IllegalStateException | IOException e) {
                if (helpOnly) {
                    printFallbackUsage();
                    return;
                }
                throw e;
            }

            URL[] urls = new URL[mcJars.size() + 1];
            urls[0] = selfPath.toUri().toURL();
            for (int i = 0; i < mcJars.size(); i++) {
                urls[i + 1] = mcJars.get(i).toUri().toURL();
            }

            if (!helpOnly) {
                ProgressLogger.log("Starting FastDFU...");
            }
            Thread thread = Thread.currentThread();
            ClassLoader prevTcc = thread.getContextClassLoader();
            try (PatchingUrlClassLoader loader = new PatchingUrlClassLoader(urls, current)) {
                thread.setContextClassLoader(loader);
                invokeMain(loader, effectiveArgs);
            } finally {
                thread.setContextClassLoader(prevTcc);
            }
        } catch (IllegalStateException e) {
            System.err.println("ERROR: " + e.getMessage());
            System.exit(1);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            System.err.println("ERROR: " + cause.getMessage());
            cause.printStackTrace(System.err);
            System.exit(1);
        } catch (Throwable t) {
            System.err.println("ERROR: " + t.getMessage());
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void invokeMain(ClassLoader loader, String[] args)
            throws ClassNotFoundException, NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        Class<?> mainClass = Class.forName(MAIN_CLASS, true, loader);
        Method mainMethod = mainClass.getMethod("main", String[].class);
        mainMethod.invoke(null, (Object) args);
    }

    private static boolean isClassPresent(String binaryName, ClassLoader loader) {
        String resource = binaryName.replace('.', '/') + ".class";
        return loader.getResource(resource) != null;
    }

    private static Path resolveSelfPath() throws URISyntaxException {
        CodeSource source = FastDfuLauncher.class.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            throw new IllegalStateException("Cannot determine location of FastDFU jar.");
        }
        return Path.of(source.getLocation().toURI()).toAbsolutePath().normalize();
    }

    private static boolean resolveAutoDownload(Path selfPath) {
        String override = firstNonBlank(
                System.getProperty("fastdfu.autoDownload"),
                System.getenv("FASTDFU_AUTO_DOWNLOAD"));
        if (override != null) {
            return Boolean.parseBoolean(override);
        }
        if (!Files.isRegularFile(selfPath)) {
            return false;
        }
        try (JarFile jar = new JarFile(selfPath.toFile(), false)) {
            Manifest mf = jar.getManifest();
            if (mf == null) {
                return false;
            }
            Attributes attrs = mf.getMainAttributes();
            return "true".equalsIgnoreCase(attrs.getValue(AUTO_DOWNLOAD_ATTR));
        } catch (IOException ignored) {
            return false;
        }
    }

    private static List<Path> resolveMcJars(Path selfPath, boolean autoDownload, boolean logResolution)
            throws IOException, InterruptedException {
        String explicit = firstNonBlank(
                System.getProperty("fastdfu.mcUnpacked"),
                System.getenv("FASTDFU_MC_UNPACKED"));
        if (explicit != null) {
            Path dir = Path.of(explicit).toAbsolutePath().normalize();
            List<Path> jars = collectUnpackedJars(dir);
            if (jars == null) {
                throw new IllegalStateException(
                        "FASTDFU_MC_UNPACKED directory does not contain unpacked Minecraft "
                                + MC_VERSION + " jars: " + dir);
            }
            if (logResolution) {
                ProgressLogger.log("Using Minecraft " + MC_VERSION + " jars from " + dir);
            }
            return jars;
        }

        Path jarDir = Files.isDirectory(selfPath) ? selfPath : selfPath.getParent();
        Path cwd = Path.of("").toAbsolutePath().normalize();
        List<Path> unpackedCandidates = new ArrayList<>();
        unpackedCandidates.add(cwd.resolve(".local/mc/" + MC_VERSION + "/unpacked"));
        if (jarDir != null) {
            unpackedCandidates.add(jarDir.resolve(".local/mc/" + MC_VERSION + "/unpacked"));
            Path parent = jarDir.getParent();
            if (parent != null) {
                unpackedCandidates.add(parent.resolve(".local/mc/" + MC_VERSION + "/unpacked"));
                Path grandParent = parent.getParent();
                if (grandParent != null) {
                    unpackedCandidates.add(grandParent.resolve(".local/mc/" + MC_VERSION + "/unpacked"));
                }
            }
        }
        for (Path dir : unpackedCandidates) {
            List<Path> jars = collectUnpackedJars(dir);
            if (jars != null) {
                if (logResolution) {
                    ProgressLogger.log("Using local Minecraft " + MC_VERSION + " jars from " + dir);
                }
                return jars;
            }
        }

        List<Path> serverCandidates = new ArrayList<>();
        String mcDirEnv = System.getenv("FASTDFU_MC_DIR");
        if (mcDirEnv != null && !mcDirEnv.isBlank()) {
            serverCandidates.add(Path.of(mcDirEnv).toAbsolutePath().normalize().resolve(MC_VERSION + "/server.jar"));
        }
        serverCandidates.add(cwd.resolve(".local/mc/" + MC_VERSION + "/server.jar"));
        if (jarDir != null) {
            Path parent = jarDir.getParent();
            if (parent != null) {
                serverCandidates.add(parent.resolve(".local/mc/" + MC_VERSION + "/server.jar"));
                Path grandParent = parent.getParent();
                if (grandParent != null) {
                    serverCandidates.add(grandParent.resolve(".local/mc/" + MC_VERSION + "/server.jar"));
                }
            }
            serverCandidates.add(jarDir.resolve("server.jar"));
        }
        serverCandidates.add(cwd.resolve("server.jar"));

        Path tempRoot = resolveTempCacheRoot();
        for (Path candidate : serverCandidates) {
            if (Files.isRegularFile(candidate)) {
                String hash = sha256File(candidate);
                Path cacheDir = tempRoot.resolve("mc-" + MC_VERSION + "-" + hash.substring(0, 12));
                if (logResolution) {
                    ProgressLogger.log("Found local server.jar at " + candidate);
                }
                return extractServerBundle(candidate, cacheDir, hash, logResolution);
            }
        }

        Path downloadedDir = tempRoot.resolve(DOWNLOADED_DIR_NAME);
        List<Path> cached = readReadyCache(downloadedDir);
        if (cached != null) {
            if (logResolution) {
                ProgressLogger.log("Using cached Minecraft " + MC_VERSION + " jars from " + downloadedDir);
            }
            return cached;
        }

        if (autoDownload) {
            return downloadAndExtractOfficialServer(tempRoot, downloadedDir);
        }

        throw new IllegalStateException(
                "Could not find Minecraft " + MC_VERSION + " server jars.\n"
                        + "Use build/libs/fastdfu-0.1.0-standalone.jar (auto-downloads to temp), or run:\n"
                        + "  ./gradlew prepareVanilla\n"
                        + "or place server.jar at .local/mc/" + MC_VERSION + "/server.jar "
                        + "(or set FASTDFU_MC_UNPACKED).");
    }

    private static List<Path> collectUnpackedJars(Path unpackedDir) throws IOException {
        Path serverJar = unpackedDir.resolve(SERVER_JAR_REL);
        Path libsDir = unpackedDir.resolve(LIBS_PREFIX);
        if (!Files.isRegularFile(serverJar) || !Files.isDirectory(libsDir)) {
            return null;
        }
        List<Path> jars = new ArrayList<>();
        jars.add(serverJar);
        try (Stream<Path> walk = Files.walk(libsDir)) {
            walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"))
                    .sorted(Comparator.comparing(Path::toString))
                    .forEach(jars::add);
        }
        return jars.size() > 1 ? jars : null;
    }

    private static List<Path> downloadAndExtractOfficialServer(Path tempRoot, Path targetDir)
            throws IOException, InterruptedException {
        Files.createDirectories(tempRoot);
        ProgressLogger.log("Minecraft " + MC_VERSION
                + " server.jar not found locally; downloading to temp (" + targetDir + ")...");

        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();

        ProgressLogger.log("Fetching Mojang version manifest...");
        String manifestJson = fetchText(client, MANIFEST_URL);
        String versionMetaUrl = findVersionMetaUrl(manifestJson, MC_VERSION);
        ProgressLogger.log("Fetching Minecraft " + MC_VERSION + " metadata...");
        String versionJson = fetchText(client, versionMetaUrl);
        ServerDownloadInfo info = parseServerDownloadInfo(versionJson);

        String suffix = ProcessHandle.current().pid() + "-" + System.nanoTime();
        Path tmpJar = tempRoot.resolve("server-" + MC_VERSION + "-" + suffix + ".jar.tmp");
        try {
            long dlStart = System.nanoTime();
            DownloadResult dl = downloadFileWithSha1(client, info.url(), tmpJar, info.expectedSize());
            if (!info.sha1().equalsIgnoreCase(dl.sha1())) {
                throw new IOException("SHA-1 mismatch for downloaded server.jar (expected "
                        + info.sha1() + ", got " + dl.sha1() + ")");
            }
            double dlSec = (System.nanoTime() - dlStart) / 1_000_000_000.0;
            ProgressLogger.log("Verified server.jar (" + ProgressLogger.formatBytes(dl.bytes())
                    + ", SHA-1 ok, " + ProgressLogger.formatDuration(dlSec) + ").");
            return extractServerBundle(tmpJar, targetDir, info.sha1().toLowerCase(Locale.ROOT), true);
        } finally {
            // Executed after JarFile inside extractServerBundle() is closed (required on Windows).
            try {
                if (Files.deleteIfExists(tmpJar)) {
                    ProgressLogger.log("Removed temporary server.jar.");
                }
            } catch (IOException ignored) {
                // Best-effort cleanup of temp download file.
            }
        }
    }

    private static String fetchText(HttpClient client, String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() / 100 != 2) {
            throw new IOException("HTTP " + resp.statusCode() + " fetching " + url);
        }
        return resp.body();
    }

    private record DownloadResult(String sha1, long bytes) {
    }

    private static DownloadResult downloadFileWithSha1(HttpClient client, String url, Path dest, long expectedSize)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .GET()
                .build();
        HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() / 100 != 2) {
            throw new IOException("HTTP " + resp.statusCode() + " downloading " + url);
        }
        long totalSize = expectedSize > 0
                ? expectedSize
                : resp.headers().firstValueAsLong("Content-Length").orElse(-1L);

        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }

        byte[] buf = new byte[65536];
        long total = 0;
        long startNanos = System.nanoTime();
        ProgressLogger.LiveLine live = new ProgressLogger.LiveLine();
        if (totalSize > 0) {
            live.update("Downloading server.jar: 0% (0 B/" + ProgressLogger.formatBytes(totalSize)
                    + ") | -- | ETA --", true);
        } else {
            live.update("Downloading server.jar: 0 B | --", true);
        }
        try (InputStream in = resp.body(); OutputStream out = Files.newOutputStream(dest)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) {
                    continue;
                }
                md.update(buf, 0, n);
                out.write(buf, 0, n);
                total += n;
                double elapsedSec = (System.nanoTime() - startNanos) / 1_000_000_000.0;
                String speed = elapsedSec > 0.05
                        ? ProgressLogger.formatBytes((long) (total / elapsedSec)) + "/s"
                        : "--";
                if (totalSize > 0) {
                    int pct = Math.min(99, (int) ((total * 100L) / totalSize));
                    String eta = ProgressLogger.formatEta(total, totalSize, elapsedSec);
                    live.update("Downloading server.jar: " + pct + "% ("
                            + ProgressLogger.formatBytes(total) + "/" + ProgressLogger.formatBytes(totalSize)
                            + ") | " + speed + " | ETA " + eta, false);
                } else {
                    live.update("Downloading server.jar: " + ProgressLogger.formatBytes(total)
                            + " | " + speed, false);
                }
            }
        }
        double elapsedSec = (System.nanoTime() - startNanos) / 1_000_000_000.0;
        String speed = elapsedSec > 0.001
                ? ProgressLogger.formatBytes((long) (total / elapsedSec)) + "/s"
                : "--";
        if (totalSize > 0) {
            live.finish("Downloaded server.jar: 100% ("
                    + ProgressLogger.formatBytes(total) + "/" + ProgressLogger.formatBytes(totalSize)
                    + ") in " + ProgressLogger.formatDuration(elapsedSec) + " (" + speed + ")");
        } else {
            live.finish("Downloaded server.jar: " + ProgressLogger.formatBytes(total)
                    + " in " + ProgressLogger.formatDuration(elapsedSec) + " (" + speed + ")");
        }
        return new DownloadResult(HexFormat.of().formatHex(md.digest()), total);
    }

    private record ServerDownloadInfo(String url, String sha1, long expectedSize) {
    }

    @SuppressWarnings("unchecked")
    private static String findVersionMetaUrl(String manifestJson, String targetId) throws IOException {
        Object root = MiniJson.parse(manifestJson);
        if (!(root instanceof Map<?, ?> map)) {
            throw new IOException("Invalid Mojang version manifest JSON.");
        }
        Object versionsObj = map.get("versions");
        if (!(versionsObj instanceof List<?> versions)) {
            throw new IOException("Mojang version manifest missing 'versions' array.");
        }
        for (Object item : versions) {
            if (item instanceof Map<?, ?> ver && targetId.equals(ver.get("id"))) {
                Object url = ver.get("url");
                if (url instanceof String s && !s.isBlank()) {
                    return s;
                }
            }
        }
        throw new IOException("Minecraft version '" + targetId + "' not found in Mojang manifest.");
    }

    private static ServerDownloadInfo parseServerDownloadInfo(String versionJson) throws IOException {
        Object root = MiniJson.parse(versionJson);
        if (!(root instanceof Map<?, ?> map)) {
            throw new IOException("Invalid Minecraft version metadata JSON.");
        }
        if (!(map.get("downloads") instanceof Map<?, ?> downloads)
                || !(downloads.get("server") instanceof Map<?, ?> server)) {
            throw new IOException("Version metadata missing downloads.server entry.");
        }
        Object url = server.get("url");
        Object sha1 = server.get("sha1");
        if (!(url instanceof String urlStr) || urlStr.isBlank()
                || !(sha1 instanceof String sha1Str) || sha1Str.isBlank()) {
            throw new IOException("Version metadata downloads.server missing url or sha1.");
        }
        long size = -1L;
        if (server.get("size") instanceof Number num) {
            size = num.longValue();
        }
        return new ServerDownloadInfo(urlStr, sha1Str.toLowerCase(Locale.ROOT), size);
    }

    private static List<Path> extractServerBundle(Path serverJar, Path cacheDir, String markerHash, boolean logProgress)
            throws IOException {
        try (JarFile jar = new JarFile(serverJar.toFile(), false)) {
            List<String> entries = new ArrayList<>();
            if (jar.getEntry(SERVER_JAR_REL) == null) {
                throw new IllegalStateException(
                        "Found " + serverJar + ", but it does not contain " + SERVER_JAR_REL);
            }
            entries.add(SERVER_JAR_REL);
            Enumeration<JarEntry> en = jar.entries();
            List<String> libs = new ArrayList<>();
            while (en.hasMoreElements()) {
                JarEntry e = en.nextElement();
                String name = e.getName();
                if (!e.isDirectory() && name.startsWith(LIBS_PREFIX) && name.endsWith(".jar")) {
                    libs.add(name);
                }
            }
            libs.sort(String::compareTo);
            entries.addAll(libs);

            if (!isCacheReady(cacheDir, markerHash, entries)) {
                extractEntriesToCache(jar, entries, cacheDir, markerHash, logProgress);
            } else if (logProgress) {
                ProgressLogger.log("Using cached unpacked jars from " + cacheDir);
            }
            return toPaths(cacheDir, entries);
        }
    }

    private static List<Path> readReadyCache(Path cacheDir) {
        Path marker = cacheDir.resolve(READY_MARKER);
        if (!Files.isRegularFile(marker)) {
            return null;
        }
        try {
            List<String> lines = Files.readAllLines(marker, StandardCharsets.UTF_8);
            if (lines.size() < 2) {
                return null;
            }
            String hash = lines.get(0).trim();
            if (hash.isEmpty()) {
                return null;
            }
            List<String> entries = new ArrayList<>(lines.size() - 1);
            for (int i = 1; i < lines.size(); i++) {
                String rel = lines.get(i).trim();
                if (rel.isEmpty()) {
                    continue;
                }
                if (!Files.isRegularFile(resolveSafe(cacheDir, rel))) {
                    return null;
                }
                entries.add(rel);
            }
            return entries.size() > 1 ? toPaths(cacheDir, entries) : null;
        } catch (IOException | IllegalArgumentException ignored) {
            return null;
        }
    }

    private static boolean isCacheReady(Path cacheDir, String expectedHash, List<String> entries) {
        Path marker = cacheDir.resolve(READY_MARKER);
        if (!Files.isRegularFile(marker)) {
            return false;
        }
        try {
            List<String> lines = Files.readAllLines(marker, StandardCharsets.UTF_8);
            if (lines.isEmpty() || !expectedHash.equals(lines.get(0).trim())) {
                return false;
            }
        } catch (IOException e) {
            return false;
        }
        for (String rel : entries) {
            if (!Files.isRegularFile(resolveSafe(cacheDir, rel))) {
                return false;
            }
        }
        return true;
    }

    private static void extractEntriesToCache(
            JarFile jar, List<String> entries, Path cacheDir, String hash, boolean logProgress)
            throws IOException {
        Path parent = cacheDir.getParent();
        Files.createDirectories(parent);
        String suffix = ProcessHandle.current().pid() + "-" + System.nanoTime();
        Path tmpDir = parent.resolve(cacheDir.getFileName().toString() + ".tmp-" + suffix);
        Files.createDirectories(tmpDir);

        long totalBytes = 0L;
        boolean allSizesKnown = true;
        for (String rel : entries) {
            JarEntry entry = jar.getJarEntry(rel);
            if (entry == null) {
                throw new IOException("Missing entry in server.jar: " + rel);
            }
            long sz = entry.getSize();
            if (sz < 0) {
                allSizesKnown = false;
            } else {
                totalBytes += sz;
            }
        }

        ProgressLogger.LiveLine live = logProgress ? new ProgressLogger.LiveLine() : null;
        long startNanos = System.nanoTime();
        int totalFiles = entries.size();
        if (live != null) {
            String sizeInfo = allSizesKnown && totalBytes > 0
                    ? " (" + ProgressLogger.formatBytes(totalBytes) + ")"
                    : "";
            ProgressLogger.log("Unpacking " + totalFiles + " jars" + sizeInfo + " to " + cacheDir + "...");
            live.resetTimer();
        }

        long extractedBytes = 0L;
        int extractedFiles = 0;
        byte[] copyBuf = new byte[65536];
        try {
            for (String rel : entries) {
                JarEntry entry = jar.getJarEntry(rel);
                if (entry == null) {
                    throw new IOException("Missing entry in server.jar: " + rel);
                }
                Path dest = resolveSafe(tmpDir, rel);
                Files.createDirectories(dest.getParent());
                try (InputStream in = jar.getInputStream(entry); OutputStream out = Files.newOutputStream(dest)) {
                    int n;
                    while ((n = in.read(copyBuf)) >= 0) {
                        if (n == 0) {
                            continue;
                        }
                        out.write(copyBuf, 0, n);
                        extractedBytes += n;
                    }
                }
                extractedFiles++;
                if (live != null && extractedFiles < totalFiles) {
                    double elapsedSec = (System.nanoTime() - startNanos) / 1_000_000_000.0;
                    if (allSizesKnown && totalBytes > 0) {
                        int pct = Math.min(99, (int) ((extractedBytes * 100L) / totalBytes));
                        String eta = ProgressLogger.formatEta(extractedBytes, totalBytes, elapsedSec);
                        live.update("Unpacking server.jar: " + pct + "% ("
                                + extractedFiles + "/" + totalFiles + " jars, "
                                + ProgressLogger.formatBytes(extractedBytes) + "/"
                                + ProgressLogger.formatBytes(totalBytes) + ") | ETA " + eta, false);
                    } else {
                        int pct = Math.min(99, (int) ((extractedFiles * 100L) / totalFiles));
                        String eta = ProgressLogger.formatEta(extractedFiles, totalFiles, elapsedSec);
                        live.update("Unpacking server.jar: " + pct + "% ("
                                + extractedFiles + "/" + totalFiles + " jars) | ETA " + eta, false);
                    }
                }
            }
            StringBuilder markerContent = new StringBuilder(hash.length() + entries.size() * 64);
            markerContent.append(hash).append('\n');
            for (String rel : entries) {
                markerContent.append(rel).append('\n');
            }
            Files.writeString(tmpDir.resolve(READY_MARKER), markerContent.toString(), StandardCharsets.UTF_8);

            if (Files.exists(cacheDir)) {
                if (isCacheReady(cacheDir, hash, entries)) {
                    return;
                }
                deleteRecursively(cacheDir);
            }
            try {
                Files.move(tmpDir, cacheDir, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpDir, cacheDir);
            } catch (IOException e) {
                if (isCacheReady(cacheDir, hash, entries)) {
                    return;
                }
                throw e;
            }
            if (live != null) {
                double elapsedSec = (System.nanoTime() - startNanos) / 1_000_000_000.0;
                live.finish("Unpacked " + totalFiles + " jars ("
                        + ProgressLogger.formatBytes(extractedBytes) + ") in "
                        + ProgressLogger.formatDuration(elapsedSec) + " (cache: " + cacheDir + ").");
            }
        } finally {
            if (Files.exists(tmpDir)) {
                deleteRecursively(tmpDir);
            }
        }
    }

    private static List<Path> toPaths(Path root, List<String> entries) {
        List<Path> paths = new ArrayList<>(entries.size());
        for (String rel : entries) {
            paths.add(resolveSafe(root, rel));
        }
        return paths;
    }

    private static Path resolveSafe(Path root, String relative) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path resolved = normalizedRoot.resolve(relative).normalize();
        if (!resolved.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException("Unsafe archive entry path: " + relative);
        }
        return resolved;
    }

    private static Path resolveTempCacheRoot() {
        String explicit = firstNonBlank(
                System.getProperty("fastdfu.cacheDir"),
                System.getenv("FASTDFU_CACHE_DIR"));
        if (explicit != null) {
            return Path.of(explicit).toAbsolutePath().normalize();
        }
        Path tmpBase = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return tmpBase.resolve("fastdfu");
        }
        String user = System.getProperty("user.name", "");
        String safeUser = user.replaceAll("[^A-Za-z0-9._-]", "_");
        return tmpBase.resolve(safeUser.isEmpty() ? "fastdfu" : "fastdfu-" + safeUser);
    }

    private static String sha256File(Path path) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            try (InputStream in = Files.newInputStream(path)) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) {
                        md.update(buf, 0, n);
                    }
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteRecursively(Path dir) {
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Best-effort cleanup of temp cache directory.
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        return null;
    }

    private static void printFallbackUsage() {
        System.out.println("""
                Usage: java -jar fastdfu-0.1.0-standalone.jar --world <dir> [options]

                Options:
                  --world <dir>                Source world directory
                  --out <dir>                  Destination directory (default: modify --world in-place)
                  --threads <N>                Worker threads (default: availableProcessors)
                  --deflate-level <-1|0..12>   Zlib/gzip level (-1 = JDK default, default: 4)
                  --compression <mode>         keep | deflate | lz4 | none | gzip (default: keep)
                  --eraseCache                 Remove Heightmaps, isLightOn, BlockLight, SkyLight
                  --recreateRegionFiles        Rewrite all valid chunks even if already at 26.4.1
                  --mode <fast|exact-dfu>      fast (default) or exact-dfu parity mode
                  --fixed-epoch-ms <ms>        Deterministic timestamp for LastPlayed and .mca headers
                  --use-fast-nbtops [mode]     auto (default: >=1452) | true (when omitted) | false
                  --split-1452                 Split <1452 chunks into NbtOps(->1452) + FastNbtOps(->target)
                  --stats <json-path>          Write JSON performance stats to file
                  --aot-warmup                 Warm classes for Java 25 -XX:AOTCacheOutput and exit""");
    }

    /** Minimal RFC 8259 JSON parser used before Gson/server jars are downloaded. */
    private static final class MiniJson {
        private final String src;
        private int pos;

        private MiniJson(String src) {
            this.src = src;
        }

        static Object parse(String json) throws IOException {
            MiniJson p = new MiniJson(json);
            Object val = p.readValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IOException("Trailing characters in JSON at index " + p.pos);
            }
            return val;
        }

        private Object readValue() throws IOException {
            skipWs();
            if (pos >= src.length()) {
                throw new IOException("Unexpected end of JSON");
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't' -> expectLiteral("true", Boolean.TRUE);
                case 'f' -> expectLiteral("false", Boolean.FALSE);
                case 'n' -> expectLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield readNumber();
                    }
                    throw new IOException("Unexpected JSON character '" + c + "' at index " + pos);
                }
            };
        }

        private Map<String, Object> readObject() throws IOException {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (!peek('"')) {
                    throw new IOException("Expected string key at index " + pos);
                }
                String key = readString();
                skipWs();
                expect(':');
                map.put(key, readValue());
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek('}')) {
                    pos++;
                    return map;
                } else {
                    throw new IOException("Expected ',' or '}' at index " + pos);
                }
            }
        }

        private List<Object> readArray() throws IOException {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(readValue());
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek(']')) {
                    pos++;
                    return list;
                } else {
                    throw new IOException("Expected ',' or ']' at index " + pos);
                }
            }
        }

        private String readString() throws IOException {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new IOException("Unterminated escape sequence in JSON string");
                    }
                    char e = src.charAt(pos++);
                    switch (e) {
                        case '"', '\\', '/' -> sb.append(e);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > src.length()) {
                                throw new IOException("Truncated \\u escape in JSON string");
                            }
                            sb.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IOException("Invalid JSON escape '\\" + e + "'");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IOException("Unterminated JSON string");
        }

        private Number readNumber() throws IOException {
            int start = pos;
            if (peek('-')) {
                pos++;
            }
            while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                pos++;
            }
            boolean isFloat = false;
            if (peek('.')) {
                isFloat = true;
                pos++;
                while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                    pos++;
                }
            }
            if (peek('e') || peek('E')) {
                isFloat = true;
                pos++;
                if (peek('+') || peek('-')) {
                    pos++;
                }
                while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                    pos++;
                }
            }
            String token = src.substring(start, pos);
            try {
                return isFloat ? Double.parseDouble(token) : Long.parseLong(token);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid JSON number: " + token, e);
            }
        }

        private Object expectLiteral(String lit, Object value) throws IOException {
            if (!src.startsWith(lit, pos)) {
                throw new IOException("Expected '" + lit + "' at index " + pos);
            }
            pos += lit.length();
            return value;
        }

        private void expect(char expected) throws IOException {
            if (pos >= src.length() || src.charAt(pos) != expected) {
                throw new IOException("Expected '" + expected + "' at index " + pos);
            }
            pos++;
        }

        private boolean peek(char ch) {
            return pos < src.length() && src.charAt(pos) == ch;
        }

        private void skipWs() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }

    private static final class PatchingUrlClassLoader extends URLClassLoader {
        static {
            registerAsParallelCapable();
        }

        PatchingUrlClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) {
                    if (resolve) {
                        resolveClass(loaded);
                    }
                    return loaded;
                }

                if (LAUNCHER_CLASS.equals(name) || AGENT_CLASS.equals(name)) {
                    return super.loadClass(name, resolve);
                }

                if (name.startsWith("net.notenoughminecraft.fastdfu.")) {
                    Class<?> cls = findClass(name);
                    if (resolve) {
                        resolveClass(cls);
                    }
                    return cls;
                }

                if (!DfuPatchAgent.isTransformerInstalled() && DfuPatchAgent.isPatchTarget(name)) {
                    Class<?> patched = findAndPatchClass(name);
                    if (patched != null) {
                        if (resolve) {
                            resolveClass(patched);
                        }
                        return patched;
                    }
                }

                return super.loadClass(name, resolve);
            }
        }

        private Class<?> findAndPatchClass(String binaryName) throws ClassNotFoundException {
            String internalName = binaryName.replace('.', '/');
            String resourcePath = internalName + ".class";
            URL url = findResource(resourcePath);
            if (url == null) {
                return null;
            }
            byte[] raw;
            try (InputStream in = url.openStream()) {
                raw = in.readAllBytes();
            } catch (IOException e) {
                throw new ClassNotFoundException("Failed to read " + binaryName, e);
            }
            byte[] transformed = DfuPatchAgent.transformClassBytes(internalName, raw);
            byte[] finalBytes = transformed != null ? transformed : raw;
            definePackageIfMissing(binaryName);
            CodeSource codeSource = new CodeSource(url, (CodeSigner[]) null);
            return defineClass(binaryName, finalBytes, 0, finalBytes.length, codeSource);
        }

        private void definePackageIfMissing(String binaryName) {
            int dot = binaryName.lastIndexOf('.');
            if (dot < 0) {
                return;
            }
            String pkgName = binaryName.substring(0, dot);
            if (getDefinedPackage(pkgName) == null) {
                try {
                    definePackage(pkgName, null, null, null, null, null, null, null);
                } catch (IllegalArgumentException ignored) {
                    // Already defined concurrently.
                }
            }
        }
    }
}
