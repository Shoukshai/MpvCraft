package moe.rakka.mpvcraft.mpv

import moe.rakka.mpvcraft.MpvCraft
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.zip.ZipInputStream
import kotlin.io.path.isRegularFile

internal object BundledLibmpv {
    private const val RESOURCE_ROOT = "/mpvcraft/natives"

    fun extract(platform: DesktopPlatform): Path? {
        val base = "$RESOURCE_ROOT/${platform.bundleId}"
        val fingerprint = javaClass.getResourceAsStream("$base.sha256")?.bufferedReader()?.use { it.readText().trim() }
            ?: return null
        check(Regex("[a-f0-9]{64}").matches(fingerprint)) { "Invalid native bundle fingerprint" }
        val nativeRoot = MpvCraft.mc.gameDirectory.toPath().toAbsolutePath().resolve("mpvcraft/natives")
        val installed = nativeRoot.resolve("${platform.bundleId}-${fingerprint.take(16)}")
        val library = installed.resolve(platform.libraryName)
        if (library.isRegularFile()) return library

        Files.createDirectories(nativeRoot)
        val stage = Files.createTempDirectory(nativeRoot, ".extract-")
        try {
            val embedded = checkNotNull(javaClass.getResourceAsStream("$base.zip")) {
                "Missing embedded libmpv archive for ${platform.bundleId}"
            }
            val aliasPattern = Regex("[a-zA-Z0-9_.+-]+")
            fun nativeFile(name: String): Path {
                check(aliasPattern.matches(name) && name != "." && name != "..") { "Invalid libmpv archive entry" }
                return stage.resolve(name)
            }
            var aliases = emptyList<String>()
            ZipInputStream(embedded.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.startsWith("lib/")) {
                        Files.copy(zip, nativeFile(entry.name.removePrefix("lib/")))
                    } else if (entry.name == "aliases.txt") {
                        aliases = zip.readAllBytes().decodeToString().lineSequence().filter(String::isNotBlank).toList()
                    }
                }
            }
            for (alias in aliases) {
                val (name, target) = alias.split(' ', limit = 2)
                val destination = nativeFile(name)
                val source = nativeFile(target)
                try {
                    Files.createLink(destination, source)
                } catch (_: UnsupportedOperationException) {
                    Files.copy(source, destination)
                } catch (_: java.io.IOException) {
                    Files.copy(source, destination)
                }
            }
            check(stage.resolve(platform.libraryName).isRegularFile()) { "Native library missing from the archive" }

            // Publish all dependencies together. Another process can win the race with the same bundle.
            try {
                Files.move(stage, installed, ATOMIC_MOVE)
            } catch (error: java.io.IOException) {
                if (!library.isRegularFile()) throw error
            }
            return library
        } finally {
            if (Files.isDirectory(stage)) {
                Files.newDirectoryStream(stage).use { it.forEach(Files::deleteIfExists) }
                Files.deleteIfExists(stage)
            }
        }
    }
}
