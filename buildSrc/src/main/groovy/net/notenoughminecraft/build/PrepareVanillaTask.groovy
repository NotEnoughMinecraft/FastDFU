package net.notenoughminecraft.build

import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

abstract class PrepareVanillaTask extends DefaultTask {
    private static final String MANIFEST_URL = 'https://piston-meta.mojang.com/mc/game/version_manifest_v2.json'
    private static final String LIBS_PREFIX = 'META-INF/libraries/'

    @Input
    abstract Property<String> getMcVersion()

    @Input
    abstract Property<Boolean> getAllowFetch()

    @Internal
    abstract DirectoryProperty getMcDir()

    @OutputDirectory
    abstract DirectoryProperty getUnpackedDir()

    @TaskAction
    void prepare() {
        String ver = mcVersion.get()
        String serverJarRel = "META-INF/versions/${ver}/server-${ver}.jar"
        File cacheRoot = mcDir.get().asFile
        File unpacked = unpackedDir.get().asFile
        File serverJar = new File(unpacked, serverJarRel)
        File libsDir = new File(unpacked, LIBS_PREFIX)

        if (isReady(serverJar, libsDir)) {
            return
        }

        File verDir = new File(cacheRoot, ver)
        File bundlerJar = new File(verDir, 'server.jar')
        if (!bundlerJar.isFile()) {
            if (!allowFetch.get()) {
                throw new GradleException(
                    "Missing unpacked Minecraft ${ver} jars under ${unpacked} and missing ${bundlerJar}. " +
                    "Run without --offline to download automatically."
                )
            }
            downloadServerJar(ver, cacheRoot, verDir, bundlerJar)
        }

        unpackBundle(bundlerJar, unpacked, serverJarRel)
    }

    static boolean isReady(File serverJar, File libsDir) {
        if (!serverJar.isFile() || !libsDir.isDirectory()) {
            return false
        }
        boolean found = false
        libsDir.eachFileRecurse { f ->
            if (f.isFile() && f.name.endsWith('.jar')) {
                found = true
            }
        }
        return found
    }

    private void downloadServerJar(String ver, File cacheRoot, File verDir, File bundlerJar) {
        verDir.mkdirs()
        File manifestFile = new File(cacheRoot, 'version_manifest_v2.json')
        if (!manifestFile.isFile() || manifestFile.length() == 0L || System.getenv('REFRESH_MANIFEST') == '1') {
            logger.lifecycle('Fetching Mojang version manifest...')
            downloadFile(MANIFEST_URL, manifestFile)
        }

        def manifest = new JsonSlurper().parse(manifestFile, 'UTF-8')
        def verEntry = manifest.versions?.find { it.id == ver }
        if (verEntry == null || !verEntry.url) {
            throw new GradleException("Minecraft version '${ver}' not found in Mojang manifest.")
        }

        File metaFile = new File(verDir, 'version.json')
        if (!metaFile.isFile() || metaFile.length() == 0L) {
            downloadFile(verEntry.url.toString(), metaFile)
        }

        def meta = new JsonSlurper().parse(metaFile, 'UTF-8')
        String srvUrl = meta.downloads.server.url.toString()
        String srvSha1 = meta.downloads.server.sha1.toString().toLowerCase(Locale.ROOT)

        if (bundlerJar.isFile() && bundlerJar.length() > 0L && sha1Hex(bundlerJar) == srvSha1) {
            return
        }

        logger.lifecycle("[${ver}] Downloading server.jar...")
        File tmpJar = new File(verDir, 'server.jar.tmp')
        try {
            downloadFile(srvUrl, tmpJar)
            String gotSha1 = sha1Hex(tmpJar)
            if (gotSha1 != srvSha1) {
                throw new GradleException("SHA-1 mismatch for ${ver} (expected ${srvSha1}, got ${gotSha1})")
            }
            Files.move(tmpJar.toPath(), bundlerJar.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (tmpJar.exists()) {
                tmpJar.delete()
            }
        }
        logger.lifecycle("[${ver}] Downloaded and verified: ${bundlerJar}")
    }

    private void unpackBundle(File bundlerJar, File unpacked, String serverJarRel) {
        logger.lifecycle("Unpacking ${bundlerJar} -> ${unpacked}")
        if (unpacked.exists()) {
            unpacked.deleteDir()
        }
        unpacked.mkdirs()

        def rootPath = unpacked.toPath().toAbsolutePath().normalize()
        new ZipFile(bundlerJar).withCloseable { zf ->
            if (zf.getEntry(serverJarRel) == null) {
                throw new GradleException("${bundlerJar} does not contain ${serverJarRel}")
            }
            zf.entries().each { entry ->
                String name = entry.name
                if (entry.directory) {
                    return
                }
                boolean wanted = name == serverJarRel
                    || name == 'META-INF/versions.list'
                    || name == 'META-INF/libraries.list'
                    || (name.startsWith(LIBS_PREFIX) && name.endsWith('.jar'))
                if (!wanted) {
                    return
                }
                def targetPath = rootPath.resolve(name).normalize()
                if (!targetPath.startsWith(rootPath)) {
                    throw new GradleException("Unsafe archive entry path: ${name}")
                }
                Files.createDirectories(targetPath.parent)
                zf.getInputStream(entry).withCloseable { input ->
                    Files.copy(input, targetPath, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private static void downloadFile(String urlStr, File dest) {
        dest.parentFile.mkdirs()
        File tmp = new File(dest.parentFile, dest.name + '.tmp')
        try {
            URI.create(urlStr).toURL().withInputStream { input ->
                tmp.withOutputStream { out ->
                    input.transferTo(out)
                }
            }
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }

    private static String sha1Hex(File file) {
        MessageDigest md = MessageDigest.getInstance('SHA-1')
        file.withInputStream { input ->
            byte[] buf = new byte[65536]
            int n
            while ((n = input.read(buf)) >= 0) {
                if (n > 0) {
                    md.update(buf, 0, n)
                }
            }
        }
        return md.digest().collect { String.format('%02x', it & 0xff) }.join()
    }
}
