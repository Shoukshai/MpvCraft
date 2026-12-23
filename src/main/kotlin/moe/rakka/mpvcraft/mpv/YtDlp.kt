package moe.rakka.mpvcraft.mpv

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import moe.rakka.mpvcraft.MpvCraft
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

internal object YtDlp {
    private val versionPattern = Regex("""^(\d{4})\.(\d{1,2})\.(\d{1,2})(?:\.(\d{1,8}))?""")
    private val denoVersionPattern = Regex("""^deno (\d+)\.(\d+)\.\d+""")
    private val http by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL).build()
    }
    @Volatile private var verifiedDeno: Path? = null

    val hasVerifiedDeno: Boolean
        get() = verifiedDeno?.let(::usable) == true

    data class Result(val status: String, val version: String, val jsAvailable: Boolean)

    private fun directory(): Path = MpvCraft.mc.gameDirectory.toPath().resolve("mpvcraft/tools").toAbsolutePath()

    fun locate(): Path? {
        val platform = DesktopPlatform.current ?: return null
        val names = if (platform.windows) listOf("yt-dlp.exe", "yt-dlp_x86.exe") else listOf("yt-dlp")
        val game = MpvCraft.mc.gameDirectory.toPath().toAbsolutePath()
        val candidates = sequence {
            yield(directory().resolve(names.first()))
            for (setting in listOf(System.getProperty("mpvcraft.ytdlp"), MpvCraft.config.ytDlpPath)) {
                val path = setting?.trim()?.takeIf(String::isNotEmpty) ?: continue
                runCatching { Path.of(path).toAbsolutePath() }.getOrNull()?.let { yield(it) }
            }
            for (name in names) {
                yield(game.resolve(name))
                yield(game.resolve("tools").resolve(name))
                yield(game.resolve("mpvcraft").resolve(name))
                yieldAll(onPath(name))
            }
        }
        return candidates.firstOrNull(::usable)
    }

    fun deno(): Path? {
        verifiedDeno?.takeIf(::usable)?.let { return it }
        val platform = DesktopPlatform.current ?: return null
        val name = if (platform.windows) "deno.exe" else "deno"
        return (sequenceOf(directory().resolve(name)) + onPath(name)).firstOrNull(::usable)
    }

    /** Called on a worker thread. The live mpv core is updated by the caller on the game thread. */
    @Synchronized
    fun installOrUpdate(): Result {
        val platform = DesktopPlatform.current ?: throw IOException("Unsupported operating system or CPU")
        val installed = locate()
        val installedVersion = installed?.let(::version)
        val release = latest("yt-dlp/yt-dlp")
        val tag = release.get("tag_name").asString
        val targetVersion = versionNumber(tag) ?: throw IOException("Unrecognized release version $tag")
        val status = when {
            installedVersion != null && versionNumber(installedVersion)!! >= targetVersion -> "current"
            else -> {
                val directory = Files.createDirectories(directory())
                val executable = directory.resolve(if (platform.windows) "yt-dlp.exe" else "yt-dlp")
                stage(directory, if (platform.windows) ".exe" else ".bin") { candidate ->
                    download(release, "yt-dlp/yt-dlp", platform.ytDlpAsset, candidate)
                    makeExecutable(candidate)
                    check(version(candidate)?.let(::versionNumber) == targetVersion) {
                        "Downloaded yt-dlp failed its version check"
                    }
                    Files.move(candidate, executable, ATOMIC_MOVE, REPLACE_EXISTING)
                }
                if (installed == null) "installed" else "updated"
            }
        }
        val jsAvailable = runCatching { ensureDeno() }.onFailure {
            MpvCraft.logger.warn("yt-dlp JavaScript runtime setup failed", it)
        }.isSuccess
        return Result(status, if (status == "current") installedVersion!! else tag, jsAvailable)
    }

    @Synchronized
    internal fun ensureDeno() {
        if (hasVerifiedDeno) return
        val platform = DesktopPlatform.current ?: throw IOException("Unsupported operating system or CPU")
        val name = if (platform.windows) "deno.exe" else "deno"
        val target = directory().resolve(name)
        val existing = (sequenceOf(target) + onPath(name)).firstOrNull { usable(it) && supportedDeno(it) }
        if (existing != null) {
            verifiedDeno = existing
            return
        }

        val triple = when (platform.os) {
            "windows" -> "pc-windows-msvc"
            "macos" -> "apple-darwin"
            else -> "unknown-linux-gnu"
        }
        val directory = Files.createDirectories(directory())
        stage(directory, ".zip") { archive ->
            download(latest("denoland/deno"), "denoland/deno", "deno-${platform.arch}-$triple.zip", archive)
            stage(directory, if (platform.windows) ".exe" else ".bin") { candidate ->
                ZipFile(archive.toFile()).use { zip ->
                    val entry = zip.getEntry(name) ?: throw IOException("Deno executable missing from archive")
                    zip.getInputStream(entry).use { Files.copy(it, candidate, REPLACE_EXISTING) }
                }
                makeExecutable(candidate)
                check(supportedDeno(candidate)) { "Downloaded Deno failed its version check" }
                Files.move(candidate, target, ATOMIC_MOVE, REPLACE_EXISTING)
            }
        }
        verifiedDeno = target
    }

    private fun supportedDeno(path: Path): Boolean {
        val output = versionOutput(path) ?: return false
        val match = denoVersionPattern.find(output) ?: return false
        val major = match.groupValues[1].toInt()
        return major > 2 || (major == 2 && match.groupValues[2].toInt() >= 3)
    }

    private fun version(path: Path): String? =
        versionOutput(path)?.lineSequence()?.firstOrNull()?.trim()?.takeIf { versionNumber(it) != null }

    private fun versionOutput(path: Path): String? {
        return try {
            val process = ProcessBuilder(path.toString(), "--version")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                if (!process.waitFor(10, TimeUnit.SECONDS) || process.exitValue() != 0) return null
                process.inputStream.reader(Charsets.UTF_8).use { reader ->
                    val buffer = CharArray(512)
                    val read = reader.read(buffer)
                    if (read > 0) String(buffer, 0, read) else null
                }
            } finally {
                if (process.isAlive) process.destroyForcibly()
                process.inputStream.close()
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun versionNumber(value: String): Long? = versionPattern.find(value)?.groupValues?.let {
        (it[1].toLong() * 10000 + it[2].toLong() * 100 + it[3].toLong()) * 100_000_000 +
            (it[4].toLongOrNull() ?: 0)
    }

    private fun onPath(name: String): Sequence<Path> = System.getenv("PATH").orEmpty()
        .splitToSequence(File.pathSeparatorChar)
        .filter(String::isNotBlank)
        .mapNotNull { runCatching { Path.of(it).resolve(name).toAbsolutePath() }.getOrNull() }

    private fun usable(file: Path): Boolean = file.isRegularFile() && file.isExecutable()

    private fun latest(repository: String): JsonObject {
        val url = URI("https://api.github.com/repos/$repository/releases/latest")
        val response = http.send(request(url), HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) { "GitHub $repository release lookup returned HTTP ${response.statusCode()}" }
        return JsonParser.parseString(response.body()).asJsonObject
    }

    private fun request(uri: URI): HttpRequest = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofMinutes(2)).header("User-Agent", "MpvCraft").GET().build()

    private fun download(release: JsonObject, repository: String, assetName: String, destination: Path) {
        val asset = release.getAsJsonArray("assets").asSequence().map { it.asJsonObject }
            .firstOrNull { it.get("name").asString == assetName }
            ?: throw IOException("No $assetName in the latest $repository release")
        val url = asset.get("browser_download_url").asString
        val expected = asset.get("digest")?.asString.orEmpty()
        check(url.startsWith("https://github.com/$repository/releases/download/") &&
            Regex("sha256:[a-f0-9]{64}").matches(expected)) { "Invalid release asset metadata for $assetName" }

        val response = http.send(request(URI(url)), HttpResponse.BodyHandlers.ofFile(destination))
        check(response.statusCode() == 200) { "Download of $assetName returned HTTP ${response.statusCode()}" }
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(destination), digest).use { input ->
            input.transferTo(java.io.OutputStream.nullOutputStream())
        }
        check(HexFormat.of().formatHex(digest.digest()) == expected.removePrefix("sha256:")) {
            "Invalid checksum for $assetName"
        }
    }

    private fun makeExecutable(file: Path) {
        if (DesktopPlatform.current?.windows == false && !file.toFile().setExecutable(true, true)) {
            throw IOException("Could not make $file executable")
        }
    }

    private fun stage(directory: Path, suffix: String, action: (Path) -> Unit) {
        val temporary = Files.createTempFile(directory, ".download-", suffix)
        try {
            action(temporary)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
