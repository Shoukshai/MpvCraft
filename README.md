# MpvCraft

**MpvCraft is a client-side Fabric mod that embeds a libmpv-powered media player directly inside Minecraft.**

Play local videos or supported URLs in-game, move and resize the video independently from Minecraft's UI, select audio/subtitle tracks, browse chapters, and detach supported subtitles into their own HUD layer.

> **Status:** `0.1.0-alpha.3` is currently an unreleased development build. Core playback is usable, but some features are still experimental and may change.

## Screenshots

### Media controls

![MpvCraft media controls](images/menu.png)

### HUD layout editor

![MpvCraft HUD layout editor](images/hud.png)

## Features

- **libmpv-powered playback** inside Minecraft
- Local media files
- Direct media URLs such as `.mp4`, `.m3u8` and `.mpd`
- Optional **yt-dlp** integration for supported webpage URLs
- Fully custom in-game media control interface
- Movable and resizable video HUD
- Adjustable video opacity
- Volume control from 0% to 200%
- Audio track selection
- Subtitle track selection
- Chapter browser
- Vertical video flip
- Native file picker on Windows, macOS and Linux
- Detached text subtitles with:
  - independent position
  - independent scale
  - optional background
  - horizontal centre snapping
- Experimental detached image subtitles, including Blu-ray PGS
- Experimental **Skip Intro / Skip OP** based on chapter metadata
- Folder-backed playlists with name/date sorting and optional auto-next
- Clickable and draggable playback timeline with chapter markers
- Manual external subtitle loading from the media menu
- Independently scrollable settings and media-browser columns
- Minecraft-remappable media key bindings

## Requirements

- Minecraft Java Edition **26.3** on Java 25 with Fabric Loader **0.20.1** or later
- Fabric API **0.166.2+26.3** and Fabric Language Kotlin **1.14.2+kotlin.2.4.21** or compatible updates
- Windows, macOS or glibc-based Linux on x86-64 or ARM64. The Linux bundles target glibc 2.38 or later and use the desktop’s graphics and audio system libraries.
- An OpenGL 3.3-capable driver. With Minecraft set to Vulkan, MpvCraft uses a hidden OpenGL context for libmpv.

# Installation

Install Fabric and put the MpvCraft JAR, Fabric API and Fabric Language Kotlin in the instance's `mods` folder. MpvCraft extracts its bundled libmpv and dependencies on first playback. The same mod JAR supports Minecraft's OpenGL and Vulkan renderers.

To use a custom libmpv 2.x build, set `-Dmpvcraft.libmpv=/absolute/path/to/the/library` in the launcher's JVM arguments.

## Webpage playback

Run `/mpv ytdlp` in a world or on a server. The command checks the official stable release, installs yt-dlp if it is missing, and updates it when a newer version is available. If the selected executable is already current, the command keeps it. The command also sets up Deno when needed for YouTube extraction.

MpvCraft stores managed tools under `mpvcraft/tools` in the instance and uses them on the next playback request. It can also discover an existing tool through `-Dmpvcraft.ytdlp`, the `ytDlpPath` setting, the instance root, `tools/`, `mpvcraft/` or the system `PATH`. When an external copy is outdated, the command installs an updated managed copy and leaves the external executable in place.

Files and direct media URLs play without yt-dlp. Website compatibility depends on yt-dlp and the website.

# Usage

## Main menu

Run:

```text
/mpv
```

to open the MpvCraft control interface.

The menu provides:

- Play / Pause
- Seek -5s / +5s
- Stop
- Skip OP / Skip Intro
- Open Media (file or folder)
- Add external subtitle file
- Volume
- Video visibility
- Subtitle visibility
- Detached subtitle mode
- Subtitle background
- Vertical flip
- Video opacity
- Subtitle track selection
- Audio track selection
- Chapter selection
- Playlist browser, sorting and auto-next controls
- Clickable playback timeline
- HUD editor access

## HUD editor

From the `/mpv` menu, press **Move UI**.

Behavior is contextual:

```text
/mpv -> Move UI -> Esc / Done -> returns to the MpvCraft menu
```

Opening the editor directly behaves differently:

```text
/mpv hud -> Esc / Done -> returns directly to gameplay
```

Inside the HUD editor:

- drag the video to move it
- scroll over the video to resize it
- drag detached subtitles independently
- scroll over detached subtitles to resize them
- move a detached subtitle near the horizontal centre to enable persistent centre snapping

Text and supported bitmap subtitles keep their horizontal centre alignment as subsequent subtitle cues change width.

## Key bindings

MpvCraft registers normal Minecraft key mappings, so every binding can be changed from Minecraft's Controls menu.

Default bindings:

- **Left Arrow** - seek backward 5 seconds
- **Right Arrow** - seek forward 5 seconds
- **K** - Play / Pause

---

# Commands

```text
/mpv
```

Open the main MpvCraft menu.

```text
/mpv hud
```

Open the HUD layout editor directly. `/mpv layout` also opens it.

```text
/mpv play <path-or-url>
```

Load a local file or URL.

Example:

```text
/mpv play C:\Videos\episode.mkv
```

or:

```text
/mpv play https://example.com/video.m3u8
```

Additional commands:

```text
/mpv pause
/mpv stop
/mpv subs
/mpv audio
/mpv volume <0-200>
/mpv sub <file>
/mpv skipintro
/mpv ytdlp
/mpv cmd <mpv command>
```

`/mpv cmd` is an escape hatch for commands understood by mpv.

Example:

```text
/mpv cmd set speed 1.5
```

---

# Subtitles

## Text subtitles

Regular text subtitles can either stay attached to the video or be rendered as a separate Minecraft HUD element.

Detached text subtitles support:

- independent position
- independent scale
- configurable background
- horizontal centre snapping

## Bitmap / image subtitles

MpvCraft also contains experimental support for image-based subtitles such as:

- Blu-ray PGS
- VobSub / DVD subtitles
- DVB subtitles
- XSUB

mpv does not expose these subtitles as text. To detach them, MpvCraft uses a second muted libmpv core which renders the selected subtitle track onto a transparent surface.

MpvCraft then:

1. detects the visible non-transparent subtitle area
2. crops the transparent canvas
3. composites only the visible cue into Minecraft
4. allows that cue to be moved, resized and centre-snapped independently

This helper renderer is intentionally resolution- and update-rate-limited so it does not behave like a second full-resolution video renderer.

> [!WARNING]
> Detached bitmap subtitles are currently **experimental**.
>
> Compatibility can vary depending on the file, subtitle codec and libmpv build.

Detached bitmap subtitles are currently intended primarily for **local media files**.

Web/yt-dlp sources keep bitmap subtitles attached because a second network/resolver session cannot reliably guarantee identical track topology.

---

# Chapters and Skip Intro

MpvCraft reads chapter metadata from the loaded media and exposes chapters in the control menu.

The **Skip Intro / Skip OP** feature attempts to locate an opening using chapter metadata.

If a clearly named opening chapter is unavailable, fallback behavior may depend on the media's chapter structure.

> [!WARNING]
> **Skip Intro / Skip OP is experimental.**
>
> It may skip to the wrong location when chapters are missing, unnamed, unusual, or structured differently from expected.

---

# URL playback

There are two different URL cases.

## Direct media URLs

URLs that directly point to media can normally be passed straight to libmpv:

```text
https://example.com/video.mp4
https://example.com/master.m3u8
https://example.com/manifest.mpd
```

## Webpage URLs

A URL such as:

```text
https://example.com/watch/some-video
```

usually points to an HTML page, not directly to the video stream.

For supported websites, mpv's `ytdl_hook` can ask **yt-dlp** to resolve the page into the underlying media stream.

Unsupported sites, DRM-protected content, authentication requirements, anti-bot systems, or site-specific player logic may prevent playback.

MpvCraft does not implement DRM circumvention.

---

# Configuration

MpvCraft stores its configuration at:

```text
.minecraft/config/mpvcraft.json
```

Current settings include:

- video position
- video width
- video visibility
- video opacity
- detached subtitle position
- detached subtitle scale
- subtitle horizontal centre snap
- subtitle visibility
- subtitle background
- detached/attached subtitle mode
- bitmap subtitle scale and offset
- menu position
- volume
- vertical flip
- mpv hardware decoder option
- optional yt-dlp path
- playlist sort mode and direction
- playlist auto-next

## Hardware decoding

Hardware decoding is disabled by default:

```json
"hwdec": "no"
```

Some Windows hardware decoders need a different type of OpenGL context to share GPU textures with libmpv.

If software decoding is too slow, an advanced user can experiment with a copy-back decoder such as:

```json
"hwdec": "d3d11va-copy"
```

Compatibility depends on the system and GPU driver.

---

# Current alpha limitations

`0.1.0-alpha.3` is an unreleased alpha development build and is not a stable release.

Known or expected limitations include:

- detached bitmap/PGS subtitles are experimental
- Skip Intro / Skip OP is experimental
- some unusual subtitle tracks may render incorrectly
- bitmap subtitle detaching is mainly intended for local files
- webpage URL compatibility depends on mpv and yt-dlp
- DRM-protected media is not supported
- unusual chapter or track metadata may not be interpreted correctly
- performance can vary depending on the OS, GPU, driver and libmpv build

Bug reports and compatibility feedback are welcome.

When reporting an issue, please include when relevant:

- Minecraft version
- Fabric Loader version
- Fabric API version
- Fabric Language Kotlin version
- operating system
- CPU/GPU
- libmpv build/version
- media container/codec
- subtitle codec
- steps to reproduce

---

# Building from source

## Requirements

- JDK 25
- Git

Clone the repository and run:

### Linux / macOS

```bash
./gradlew build
```

### Windows

```bat
gradlew.bat build
```

The compiled mod JAR will be produced under:

```text
build/libs/
```

For development, the Minecraft client can be launched with:

```bash
./gradlew runClient
```

or on Windows:

```bat
gradlew.bat runClient
```

---

# Development transparency

MpvCraft uses generative AI as a development assistant.

Generative AI has been used for parts of the custom UI implementation, code refactoring/reformatting, and documentation.

The project's architecture, feature design, libmpv/Fabric integration, testing, debugging, compatibility work, and final review are handled by the project maintainer.

Some implementation code may originate from AI-assisted generation, but it is reviewed, modified, tested, and integrated into the codebase before being published. Raw, unreviewed AI-generated code is not intentionally committed to the repository.

---

# Technical notes

MpvCraft calls libmpv through Java 25's Foreign Function & Memory API. The Minecraft launcher enables native access for 26.3. Custom launch scripts can pass `--enable-native-access=ALL-UNNAMED`.

Under OpenGL, libmpv renders into a mod-owned framebuffer and MpvCraft copies the result to the HUD texture on the GPU. Under Vulkan, a hidden OpenGL context renders the frame and MpvCraft transfers the changed pixels through a reusable CPU buffer into a RenderPearl texture. The Vulkan transfer adds bandwidth and can cost more at large HUD sizes.

Both renderers composite opacity in the Minecraft GUI pipeline. Bitmap subtitles use a secondary libmpv core, and MpvCraft composites the visible alpha crop.

---

# License and credits

MpvCraft is distributed under the **BSD 3-Clause License**.

See [LICENSE](LICENSE).

Parts of:

- `MpvPipRenderer`
- HUD drag/scroll interaction

are adapted from **Odin** by odtheking under the BSD 3-Clause License:

- https://github.com/odtheking/OdinFabric

The required attribution is retained in the source and project license.

MpvCraft dynamically links to the GPL libmpv 0.41.0 builds for [Linux and macOS](https://github.com/vegidio/binaries-mpv/tree/26.10.1) and the LGPL [mpv 0.42.0 builds for Windows](https://github.com/mpv-player/mpv/releases/tag/v0.42.0). Each platform archive inside `mpvcraft/natives/` includes the libmpv license and the upstream binary, build and source references in `UPSTREAM.txt`. The build script pins each native archive by SHA-256.

## Related projects

- mpv: https://mpv.io/
- mpv source: https://github.com/mpv-player/mpv
- mpv installation guide: https://mpv.io/installation/
- yt-dlp: https://github.com/yt-dlp/yt-dlp
- Fabric: https://fabricmc.net/
