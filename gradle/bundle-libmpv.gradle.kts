import io.airlift.compress.zstd.ZstdInputStream
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

buildscript {
    repositories { mavenCentral() }
    // Only the build uses this pure-Java decompressor to unpack Ubuntu's library archive.
    dependencies {
        classpath("io.airlift:aircompressor:0.27")
        classpath("org.apache.commons:commons-compress:1.28.0")
    }
}

data class NativeAsset(val url: String, val sha256: String)

val unixRelease = "https://github.com/vegidio/binaries-mpv/releases/download/26.10.1"
val windowsRelease = "https://github.com/mpv-player/mpv/releases/download/v0.42.0"
val bundles = linkedMapOf(
    "linux-x86_64" to NativeAsset("$unixRelease/dynamic_linux_x64.zip",
        "73cd17c1102ceabe00989be77dd2903ca892bb25f2f55c1ee063b923490a5a06"),
    "linux-aarch64" to NativeAsset("$unixRelease/dynamic_linux_arm64.zip",
        "34bab7cfab9568b742c21d9d3820b35abbb17132b2ca0d8901e2e1d2d72a313e"),
    "macos-x86_64" to NativeAsset("$unixRelease/dynamic_osx_x64.zip",
        "2732efe189419103d60c36e2e2e2252d4eed0a2124e1c6bc49faa285afa1e23c"),
    "macos-aarch64" to NativeAsset("$unixRelease/dynamic_osx_arm64.zip",
        "37e93dea19e511178b7b6241f275ddefb3f3aea789351c14c4a58ac060e120a3"),
    "windows-x86_64" to NativeAsset("$windowsRelease/libmpv-v0.42.0-x86_64-w64-mingw32-lgpl.zip",
        "8e5f77430efc53ef175804ba6618527e3af0448a0dcabf04d3cc72659d1a6fce"),
    "windows-aarch64" to NativeAsset("$windowsRelease/libmpv-v0.42.0-aarch64-w64-mingw32-lgpl.zip",
        "e5092a8ec0878127fcac2c33d15c566c569bd9dcf13cee4829ae91a2770abbcb"),
)

val displayPackages = mapOf(
    "linux-x86_64" to NativeAsset(
        "https://mirrors.edge.kernel.org/ubuntu/pool/universe/libd/libdisplay-info/libdisplay-info1_0.1.1-2build1_amd64.deb",
        "a3bfce18d53aa9d635d899f1f555e84bbbf2c859d80cef3b4eb1c36b2c772026"),
    "linux-aarch64" to NativeAsset(
        "https://ports.ubuntu.com/ubuntu-ports/pool/universe/libd/libdisplay-info/libdisplay-info1_0.1.1-2build1_arm64.deb",
        "cb9622f90d68ef13e851e8f95dd4a6bd54ae5d746f7911ffd0110b6ac0781680"),
)

val mpvLicense = NativeAsset("https://raw.githubusercontent.com/mpv-player/mpv/v0.41.0/LICENSE.GPL",
    "edaef632cbb643e4e7a221717a6c441a4c1a7c918e6e4d56debc3d8739b233f6")

val output = layout.buildDirectory.dir("generated/libmpv")
val cache = layout.buildDirectory.dir("native-downloads")

fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(file.inputStream(), digest).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(digest.digest())
}

fun fetch(asset: NativeAsset, directory: File, client: HttpClient): File {
    val archive = directory.resolve(asset.url.substringAfterLast('/'))
    if (archive.isFile && sha256(archive) == asset.sha256) return archive
    val temp = Files.createTempFile(directory.toPath(), "libmpv-", ".part")
    try {
        val request = HttpRequest.newBuilder(URI(asset.url)).timeout(Duration.ofMinutes(3))
            .header("User-Agent", "MpvCraft-build").build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofFile(temp))
        check(response.statusCode() == 200) { "Download failed for ${asset.url} (HTTP ${response.statusCode()})" }
        check(sha256(temp.toFile()) == asset.sha256) { "SHA-256 mismatch for ${asset.url}" }
        Files.move(temp, archive.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        return archive
    } finally {
        Files.deleteIfExists(temp)
    }
}

fun ZipOutputStream.entry(name: String, content: java.io.InputStream) {
    putNextEntry(ZipEntry(name).apply { time = 0 })
    content.copyTo(this)
    closeEntry()
}

fun ZipOutputStream.packDisplayInfo(pack: File) {
    val added = mutableSetOf<String>()
    ArArchiveInputStream(pack.inputStream().buffered()).use { deb ->
        while (true) {
            val part = deb.nextEntry ?: break
            if (part.name != "data.tar.zst") continue
            TarArchiveInputStream(ZstdInputStream(deb)).use { tar ->
                while (true) {
                    val member = tar.nextEntry ?: break
                    if (!member.isFile) continue
                    val path = when {
                        member.name.endsWith("/libdisplay-info.so.0.1.1") -> "lib/libdisplay-info.so.1"
                        member.name.endsWith("/copyright") -> "licenses/libdisplay-info.txt"
                        else -> continue
                    }
                    entry(path, tar)
                    added += path
                }
            }
            break
        }
    }
    check(added.size == 2) { "libdisplay-info or its license was not found in ${pack.name}" }
}

val bundleLibmpv = tasks.register("bundleLibmpv") {
    description = "Packages pinned libmpv builds for Windows, Linux and macOS."
    inputs.property("artifacts", (bundles.values + displayPackages.values + mpvLicense).map { listOf(it.url, it.sha256) })
    outputs.dir(output)
    doLast {
        val destination = output.get().asFile.resolve("mpvcraft/natives").apply { mkdirs() }
        val cacheDirectory = cache.get().asFile.apply { mkdirs() }
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL).build()
        val license = fetch(mpvLicense, cacheDirectory, client)
        for ((target, bundle) in bundles) {
            val archive = fetch(bundle, cacheDirectory, client)
            val platform = target.substringBefore('-')
            val required = when (platform) {
                "linux" -> "libmpv.so.2"
                "macos" -> "libmpv.2.dylib"
                else -> "libmpv-2.dll"
            }
            val libraries = mutableSetOf<String>()
            val aliases = sortedMapOf<String, String>()
            val packed = destination.resolve("$target.zip")
            ZipOutputStream(packed.outputStream().buffered()).use { zip ->
                ZipFile(archive).use { source ->
                    for (member in source.entries().asSequence().filterNot { it.isDirectory }.sortedBy { it.name }) {
                        val name = member.name.substringAfterLast('/')
                        val isLibrary = when (platform) {
                            // Use the system Vulkan loader. The SDK copy omits Xlib/Wayland surface exports.
                            "linux" -> member.name == "lib/$name" &&
                                (name.endsWith(".so") || ".so." in name) && !name.startsWith("libvulkan.so")
                            "macos" -> member.name == "lib/$name" && name.endsWith(".dylib")
                            else -> name.endsWith(".dll")
                        }
                        if (isLibrary) {
                            source.getInputStream(member).use { input ->
                                if (member.size in 1..255) {
                                    val link = input.readAllBytes().decodeToString()
                                    check(link.matches(Regex("[a-zA-Z0-9_+.\\-]+"))) { "Unexpected link for $name: $link" }
                                    aliases[name] = link
                                } else {
                                    zip.entry("lib/$name", input)
                                    libraries += name
                                }
                            }
                        } else if (name.startsWith("LICENSE")) {
                            source.getInputStream(member).use { zip.entry("licenses/$name", it) }
                        }
                    }
                }
                check(required in libraries || required in aliases) { "$required is missing for $target" }
                val links = aliases.map { (name, initialTarget) ->
                    val visited = mutableSetOf(name)
                    var file = initialTarget
                    while (file in aliases) {
                        check(visited.add(file)) { "Cyclic libmpv alias: $name" }
                        file = aliases.getValue(file)
                    }
                    check(file in libraries) { "Missing libmpv alias target $file for $name" }
                    "$name $file"
                }
                if (links.isNotEmpty()) zip.entry("aliases.txt", links.joinToString("\n").byteInputStream())

                val display = displayPackages[target]
                if (display != null) zip.packDisplayInfo(fetch(display, cacheDirectory, client))
                if (platform != "windows") license.inputStream().use { zip.entry("licenses/mpv-LICENSE.GPL", it) }
                val sourceRepo = bundle.url.substringBefore("/releases/download/")
                val sourceTag = bundle.url.substringAfter("/releases/download/").substringBefore('/')
                val notice = buildString {
                    appendLine("Binary archive: ${bundle.url}")
                    appendLine("SHA-256: ${bundle.sha256}")
                    appendLine("Build and corresponding source: $sourceRepo/tree/$sourceTag")
                    if (display != null) {
                        appendLine("Additional libdisplay-info binary: ${display.url}")
                        appendLine("SHA-256: ${display.sha256}")
                        appendLine("Source: https://launchpad.net/ubuntu/+source/libdisplay-info/0.1.1-2build1")
                    }
                }
                zip.entry("UPSTREAM.txt", notice.byteInputStream())
            }
            destination.resolve("$target.sha256").writeText(sha256(packed))
        }
    }
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(bundleLibmpv)
    from(output)
}
