package moe.rakka.mpvcraft.mpv

import java.util.Locale

internal enum class DesktopPlatform(val os: String, val arch: String, val ytDlpAsset: String) {
    LINUX_X64("linux", "x86_64", "yt-dlp_linux"),
    LINUX_ARM64("linux", "aarch64", "yt-dlp_linux_aarch64"),
    WINDOWS_X64("windows", "x86_64", "yt-dlp.exe"),
    WINDOWS_ARM64("windows", "aarch64", "yt-dlp_arm64.exe"),
    MAC_X64("macos", "x86_64", "yt-dlp_macos"),
    MAC_ARM64("macos", "aarch64", "yt-dlp_macos");

    val windows get() = os == "windows"
    val bundleId get() = "$os-$arch"
    val libraryName get() = when (os) {
        "macos" -> "libmpv.2.dylib"
        "windows" -> "libmpv-2.dll"
        else -> "libmpv.so.2"
    }

    companion object {
        val current: DesktopPlatform? = run {
            val name = System.getProperty("os.name").lowercase(Locale.ROOT)
            val os = when {
                name.startsWith("windows") -> "windows"
                name.startsWith("mac") || name == "darwin" -> "macos"
                name.startsWith("linux") -> "linux"
                else -> name
            }
            val arch = when (val value = System.getProperty("os.arch").lowercase(Locale.ROOT)) {
                "amd64" -> "x86_64"
                "arm64" -> "aarch64"
                else -> value
            }
            entries.firstOrNull { it.os == os && it.arch == arch }
        }
    }
}
