package moe.rakka.mpvcraft.mpv

import com.google.gson.JsonParser
import moe.rakka.mpvcraft.MpvCraft
import moe.rakka.mpvcraft.render.GlStateGuard
import moe.rakka.mpvcraft.render.PlaybackGl
import net.minecraft.network.chat.Component
import org.lwjgl.sdl.SDLVideo
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.foreign.ValueLayout.JAVA_DOUBLE
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.MemorySegment
import org.lwjgl.opengl.GL33C
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the libmpv handle and its OpenGL render context.
 *
 * Threading contract, do not break it:
 *   - [init], [renderFrame] and [shutdown] MUST run on the Minecraft render thread, because
 *     they touch the OpenGL context.
 *   - the event loop updates playback state under playbackLock. It never calls OpenGL.
 */
object MpvPlayer {


    private var lib: MpvLibrary? = null
    private var handle: MemorySegment? = null
    private var renderCtx: MpvGlRenderer? = null
    private var ownerGlContext: Long = 0L

    @Volatile var available: Boolean = false; private set
    @Volatile var failureReason: String? = null; private set
    @Volatile var hasFile: Boolean = false; private set
    /** Resolver executable selected for mpv's ytdl hook, if one was found. */
    @Volatile var ytDlpExecutable: String? = null; private set

    /** Current subtitle line(s) as mpv would have drawn them. May contain '\n'. */
    @Volatile var subtitle: String = ""; private set

    @Volatile var videoWidth: Int = 0; private set
    @Volatile var videoHeight: Int = 0; private set
    @Volatile var paused: Boolean = false; private set
    @Volatile var title: String = ""; private set
    @Volatile var currentSource: String? = null; private set
    @Volatile var positionSeconds: Double = 0.0; private set
    @Volatile var durationSeconds: Double = 0.0; private set
    @Volatile var opening: Boolean = false; private set
    @Volatile var pausedForCache: Boolean = false; private set
    @Volatile var cachePercent: Int? = null; private set

    private val playbackLock = Any()
    private var requestedEntryId: Long? = null
    private var startedEntryId: Long? = null
    private var cancelledEntryId: Long? = null
    // Accessed on the game thread. Stopping or replacing a load invalidates its setup callback.
    private var pendingYouTubeSetup: Any? = null
    private const val YTDLP_RESULT = "user-data/mpv/ytdl/json-subprocess-result"
    private val diagnosticUrl = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)

    private val naturalEndCounter = AtomicLong(0L)
    val naturalEndSerial: Long
        get() = naturalEndCounter.get()

    enum class SubtitlePresentation {
        /** No subtitle track is currently selected. */
        NONE,
        /** Text subtitle exposed through sub-text and drawn by MpvCraft. */
        DETACHED_TEXT,
        /** Bitmap subtitle (PGS/DVD/DVB/XSUB) rendered by mpv into the video frame. */
        NATIVE_IMAGE,
        /** Bitmap subtitle rendered by a synchronized transparent secondary libmpv core. */
        DETACHED_IMAGE,
    }

    @Volatile var subtitlePresentation: SubtitlePresentation = SubtitlePresentation.NONE
        private set

    val usesNativeImageSubtitles: Boolean
        get() = subtitlePresentation == SubtitlePresentation.NATIVE_IMAGE

    val usesDetachedImageSubtitles: Boolean
        get() = subtitlePresentation == SubtitlePresentation.DETACHED_IMAGE

    val usesImageSubtitles: Boolean
        get() = usesNativeImageSubtitles || usesDetachedImageSubtitles

    private val frameReady = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val subtitlePresentationDirty = AtomicBoolean(true)
    private var appliedNativeSubVisibility: Boolean? = null
    private var appliedSubEnabled: Boolean? = null
    private var appliedSubAttached: Boolean? = null
    private var lastDetachedClockSyncNanos: Long = 0L

    private var eventThread: Thread? = null

    /** Flip the image vertically. MC draws y-down, GL is y-up, so this is normally true. */
    var flipY: Boolean = true

    /**
     * Hardware decoding mode, passed straight to mpv.
     *
     * Defaults to off. On Windows the GL interop paths (d3d11va, dxva2) expect an
     * ANGLE or EGL context, and Minecraft runs on plain desktop WGL, so asking for
     * hardware decoding there tends to produce exactly the kind of texture-format
     * error and later crash this mod was hitting. Software decoding is fine up to
     * 1080p. If you want to experiment, "d3d11va-copy" is the safe one to try: it
     * decodes on the GPU and copies back, so no interop is involved.
     */
    var hwdec: String = "no"

    // -------------------------------------------------------------------

    /** Safe to call repeatedly. Returns true once mpv is usable. */
    fun init(): Boolean {
        if (available) return true
        if (failureReason != null) return false
        return try {
            PlaybackGl.withContext(::initialize)
        } catch (error: Exception) {
            fail("Could not initialize OpenGL for libmpv: ${error.message}")
            false
        }
    }

    private fun initialize(): Boolean {

        val errors = mutableListOf<String>()
        val library = MpvLibrary.load(errors)
        if (library == null) {
            fail("libmpv not found. Tried:\n  " + errors.joinToString("\n  "))
            return false
        }
        lib = library

        val h = library.mpv_create()
        if (h == null) {
            fail("mpv_create() returned NULL")
            return false
        }

        // vo=libmpv is what enables the render API. Without it mpv opens its own window.
        library.mpv_set_option_string(h, "vo", "libmpv")
        library.mpv_set_option_string(h, "hwdec", hwdec)
        library.mpv_set_option_string(h, "terminal", "no")
        library.mpv_set_option_string(h, "idle", "yes")
        library.mpv_set_option_string(h, "keep-open", "no")
        library.mpv_set_option_string(h, "osc", "no")
        library.mpv_set_option_string(h, "input-default-bindings", "no")

        // Web-page URLs are not media streams by themselves. mpv's ytdl hook asks
        // yt-dlp to resolve supported pages into the actual HLS/DASH/media URLs.
        // Direct http(s) media URLs still bypass yt-dlp and are opened normally.
        library.mpv_set_option_string(h, "ytdl", "yes")
        library.mpv_set_option_string(h, "ytdl-format", "bestvideo+bestaudio/best")
        updateResolver(library, h, initializing = true)

        // Allow the UI/command volume control to use the requested 0..200% range.
        library.mpv_set_option_string(h, "volume-max", "200")
        // libmpv normally wakes the render callback ahead of the presentation time and
        // mpv_render_context_render() then sleeps until that PTS. Doing that on the
        // Minecraft render thread hard-caps the whole game to the video FPS. A zero
        // timing offset asks mpv to wake us at presentation time instead. The explicit
        // BLOCK_FOR_TARGET_TIME=0 render parameter below is the second half of the
        // guarantee: the game thread must never be used as mpv's frame timer.
        library.mpv_set_option_string(h, "video-timing-offset", "0")
        // We draw the subtitles ourselves, so mpv must not burn them into the frame.
        library.mpv_set_option_string(h, "sub-visibility", "no")

        // Optional native-side diagnostics without making normal runs noisy:
        //   -Dmpvcraft.mpvLog=run/mpv.log
        // This must be configured before mpv_initialize().
        System.getProperty("mpvcraft.mpvLog")
            ?.takeIf { it.isNotBlank() }
            ?.let { logPath ->
                library.mpv_set_option_string(h, "msg-level", "all=debug")
                library.mpv_set_option_string(h, "log-file", logPath)
            }

        val rc = library.mpv_initialize(h)
        if (rc < 0) {
            library.mpv_terminate_destroy(h)
            lib = null
            fail("mpv_initialize failed: ${library.mpv_error_string(rc)}")
            return false
        }
        handle = h

        val currentGlContext = SDLVideo.SDL_GL_GetCurrentContext()
        if (currentGlContext == 0L) {
            handle = null
            library.mpv_terminate_destroy(h)
            lib = null
            fail("Cannot create libmpv OpenGL renderer: no OpenGL context is current")
            return false
        }
        ownerGlContext = currentGlContext

        // mpv's OpenGL API requires a near-default GL state even during
        // mpv_render_context_create(). Minecraft normally has many bindings active,
        // so isolate initialization just like an ordinary video frame.
        if (!GlStateGuard.guarded { createRenderContext(library, h) }) {
            ownerGlContext = 0L
            handle = null
            library.mpv_terminate_destroy(h)
            lib = null
            return false
        }

        library.mpv_observe_property(h, Mpv.OBS_SUB_TEXT, "sub-text", Mpv.FORMAT_STRING)
        library.mpv_observe_property(h, Mpv.OBS_WIDTH, "dwidth", Mpv.FORMAT_INT64)
        library.mpv_observe_property(h, Mpv.OBS_HEIGHT, "dheight", Mpv.FORMAT_INT64)
        library.mpv_observe_property(h, Mpv.OBS_PAUSE, "pause", Mpv.FORMAT_FLAG)
        library.mpv_observe_property(h, Mpv.OBS_TITLE, "media-title", Mpv.FORMAT_STRING)
        library.mpv_observe_property(h, Mpv.OBS_SID, "sid", Mpv.FORMAT_STRING)
        library.mpv_observe_property(h, Mpv.OBS_TIME_POS, "time-pos", Mpv.FORMAT_DOUBLE)
        library.mpv_observe_property(h, Mpv.OBS_DURATION, "duration", Mpv.FORMAT_DOUBLE)
        library.mpv_observe_property(h, Mpv.OBS_CACHE_PAUSED, "paused-for-cache", Mpv.FORMAT_FLAG)
        library.mpv_observe_property(h, Mpv.OBS_CACHE_PERCENT, "cache-buffering-state", Mpv.FORMAT_DOUBLE)

        // END_FILE is queued before these hooks. Let the event loop read the
        // resolver result before ytdl_hook clears it at C priority 0 (Lua 50).
        library.mpv_hook_add(h, "on_after_end_file", -10)
        stopping.set(false)
        startEventLoop(library, h)

        available = true
        MpvCraft.logger.info("libmpv initialized")
        return true
    }

    private fun createRenderContext(library: MpvLibrary, h: MemorySegment): Boolean = try {
        renderCtx = MpvGlRenderer(library, h, frameReady)
        true
    } catch (error: Exception) {
        fail("libmpv render context: ${error.message}")
        false
    }

    private fun startEventLoop(library: MpvLibrary, h: MemorySegment) {
        val t = Thread({
            while (!stopping.get()) {
                val evPtr = try {
                    library.mpv_wait_event(h, -1.0)
                } catch (t: Throwable) {
                    if (!stopping.get()) MpvCraft.logger.error("mpv event loop died", t)
                    return@Thread
                } ?: continue

                // mpv_wakeup() returns EVENT_NONE. Check the stop flag before
                // touching the event so shutdown can join this thread before the
                // native handle is destroyed.
                if (stopping.get()) return@Thread

                val ev = MpvEvent(evPtr)
                if (ev.id == Mpv.EVENT_SHUTDOWN) return@Thread
                if (ev.id == Mpv.EVENT_HOOK) {
                    ev.data?.let { library.mpv_hook_continue(h, it) }
                    continue
                }
                synchronized(playbackLock) {
                    when (ev.id) {
                        Mpv.EVENT_START_FILE -> {
                            startedEntryId = ev.data?.reinterpret(JAVA_LONG.byteSize())?.get(JAVA_LONG, 0)
                            if (isCurrentEntry(startedEntryId)) opening = true
                        }
                        Mpv.EVENT_FILE_LOADED -> if (isCurrentEntry(startedEntryId)) {
                            hasFile = true
                            subtitlePresentationDirty.set(true)
                        }
                        Mpv.EVENT_PLAYBACK_RESTART -> if (isCurrentEntry(startedEntryId)) opening = false
                        Mpv.EVENT_END_FILE -> ev.data?.let { handleEndFile(MpvEndFile(it), library) }
                        Mpv.EVENT_PROPERTY_CHANGE -> if (isCurrentEntry(startedEntryId)) {
                            ev.data?.let { handleProperty(ev.replyUserdata, it) }
                        }
                    }
                }
            }
        }, "mpvcraft-events")
        t.isDaemon = true
        t.start()
        eventThread = t
    }

    private fun isCurrentEntry(id: Long?): Boolean =
        id != null && id != cancelledEntryId && (requestedEntryId == null || requestedEntryId == id)

    private fun handleEndFile(event: MpvEndFile, library: MpvLibrary) {
        if (event.entryId == startedEntryId) startedEntryId = null
        if (!isCurrentEntry(event.entryId)) return
        val source = currentSource
        val error = if (event.error < 0) {
            resolverError(source) ?: library.mpv_error_string(event.error)
        } else null
        clearMedia()
        requestedEntryId = if (event.reason == Mpv.END_FILE_REDIRECT) event.insertedEntryId else null
        if (requestedEntryId != null) {
            currentSource = source
            opening = true
        } else if (event.reason == Mpv.END_FILE_EOF && event.error == 0) {
            naturalEndCounter.incrementAndGet()
        } else if (error != null) {
            showPlaybackError(error)
        }
    }

    private fun resolverError(source: String?): String? {
        if (source == null || (!looksLikeWebPage(source) && !source.startsWith("ytdl://"))) return null
        val status = getProperty("$YTDLP_RESULT/status")?.toIntOrNull() ?: return null
        if (status == 0) return null
        val lines = resolverResultString("stderr").orEmpty().lineSequence().map(String::trim)
        val detail = lines.firstOrNull { it.startsWith("ERROR:", ignoreCase = true) }
            ?: lines.firstOrNull { it.isNotBlank() }
        return detail?.let(::diagnosticDetail)
            ?: resolverResultString("error_string")?.takeIf { it == "init" }?.let {
                "yt-dlp could not be started"
            }
    }

    // mpv prints strings from user-data as JSON, including quotes and escapes.
    private fun resolverResultString(field: String): String? =
        getProperty("$YTDLP_RESULT/$field")?.let { runCatching { JsonParser.parseString(it).asString }.getOrDefault(it) }

    private fun diagnosticDetail(value: String): String =
        diagnosticUrl.replace(value, "[URL]").take(400)

    private fun showPlaybackError(detail: String) {
        MpvCraft.logger.warn("Playback failed: $detail")
        playbackNotice(Component.translatable("command.mpvcraft.playback.failed", detail))
    }

    private fun playbackNotice(message: Component) {
        val client = MpvCraft.mc
        client.schedule {
            client.gui.hud.chat.addClientSystemMessage(Component.literal("[mpv] ").append(message))
        }
    }

    private fun clearMedia() {
        currentSource = null
        hasFile = false
        opening = false
        paused = false
        pausedForCache = false
        cachePercent = null
        positionSeconds = 0.0
        durationSeconds = 0.0
        subtitle = ""
        title = ""
        subtitlePresentation = SubtitlePresentation.NONE
        subtitlePresentationDirty.set(true)
    }

    private fun handleProperty(id: Long, dataPtr: MemorySegment) {
        val prop = MpvEventProperty(dataPtr)
        val d = prop.data ?: run {
            // property became unavailable
            if (id == Mpv.OBS_SUB_TEXT) subtitle = ""
            if (id == Mpv.OBS_CACHE_PAUSED) pausedForCache = false
            if (id == Mpv.OBS_CACHE_PERCENT) cachePercent = null
            return
        }
        when (prop.format) {
            // For STRING the payload is a char**, so one extra dereference.
            Mpv.FORMAT_STRING -> {
                val str = d.reinterpret(ADDRESS.byteSize()).get(ADDRESS, 0).nonNull()?.readCString() ?: ""
                when (id) {
                    Mpv.OBS_SUB_TEXT -> subtitle = str
                    Mpv.OBS_TITLE -> title = str
                    Mpv.OBS_SID -> subtitlePresentationDirty.set(true)
                }
            }
            Mpv.FORMAT_INT64 -> {
                val v = d.reinterpret(JAVA_LONG.byteSize()).get(JAVA_LONG, 0).toInt()
                when (id) {
                    Mpv.OBS_WIDTH -> if (v > 0 && v != videoWidth) {
                        videoWidth = v
                        subtitlePresentationDirty.set(true)
                    }
                    Mpv.OBS_HEIGHT -> if (v > 0 && v != videoHeight) {
                        videoHeight = v
                        subtitlePresentationDirty.set(true)
                    }
                }
            }
            Mpv.FORMAT_FLAG -> {
                val v = d.reinterpret(JAVA_INT.byteSize()).get(JAVA_INT, 0) != 0
                when (id) {
                    Mpv.OBS_PAUSE -> paused = v
                    Mpv.OBS_CACHE_PAUSED -> pausedForCache = v
                }
            }
            Mpv.FORMAT_DOUBLE -> {
                val v = d.reinterpret(JAVA_DOUBLE.byteSize()).get(JAVA_DOUBLE, 0)
                when (id) {
                    Mpv.OBS_TIME_POS -> positionSeconds = if (v.isFinite()) v.coerceAtLeast(0.0) else 0.0
                    Mpv.OBS_DURATION -> durationSeconds = if (v.isFinite()) v.coerceAtLeast(0.0) else 0.0
                    Mpv.OBS_CACHE_PERCENT -> cachePercent = v.takeIf(Double::isFinite)?.toInt()?.coerceIn(0, 100)
                }
            }
        }
    }

    // -------------------------------------------------------------------

    /** Cheap, GL-free check used by the PIP renderer on every Minecraft frame. */
    fun hasPendingRedraw(): Boolean = frameReady.get()

    /**
     * Consumes an mpv update notification. Render thread only, and call this from
     * inside [GlStateGuard]: mpv_render_context_update() is part of the render API
     * and is allowed to touch renderer resources even though ADVANCED_CONTROL is off.
     */
    fun consumePendingRedraw(): Boolean {
        val ctx = renderCtx ?: return false
        if (!hasOwningGlContext()) return false

        // If another callback races this update it flips frameReady back to true,
        // so the following Minecraft frame will consume the next notification.
        if (!frameReady.getAndSet(false)) return false
        ctx.update()
        return true
    }

    /** Framebuffer mpv draws into. Ours, not Minecraft's. */
    var targetFbo: Int = 0; private set
    private var targetTex: Int = 0
    var targetWidth: Int = 0; private set
    var targetHeight: Int = 0; private set

    /**
     * Allocates or resizes the offscreen surface mpv renders into.
     *
     * We deliberately do not hand mpv a Minecraft framebuffer. Minecraft's PIP
     * target carries a depth attachment and an internal format we do not control,
     * and mpv assumes it owns the target for the duration of the frame. Owning our
     * own RGBA8 colour-only FBO removes both unknowns, and the result gets blitted
     * across afterwards, which costs one GPU-side copy and nothing in RAM.
     */
    private fun ensureTarget(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        if (targetFbo != 0 && targetWidth == width && targetHeight == height) return true

        releaseTarget()

        // A non-zero GL_PIXEL_UNPACK_BUFFER changes a null TexImage pointer into
        // an offset inside that PBO. Minecraft can legitimately leave one bound,
        // so make this allocation independent of caller state as well as the guard.
        GL33C.glBindBuffer(GL33C.GL_PIXEL_UNPACK_BUFFER, 0)

        val tex = GL33C.glGenTextures()
        GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, tex)
        GL33C.glTexImage2D(
            GL33C.GL_TEXTURE_2D, 0, GL33C.GL_RGBA8, width, height, 0,
            GL33C.GL_RGBA, GL33C.GL_UNSIGNED_BYTE, null as java.nio.ByteBuffer?
        )
        GL33C.glTexParameteri(GL33C.GL_TEXTURE_2D, GL33C.GL_TEXTURE_MIN_FILTER, GL33C.GL_LINEAR)
        GL33C.glTexParameteri(GL33C.GL_TEXTURE_2D, GL33C.GL_TEXTURE_MAG_FILTER, GL33C.GL_LINEAR)
        GL33C.glTexParameteri(GL33C.GL_TEXTURE_2D, GL33C.GL_TEXTURE_WRAP_S, GL33C.GL_CLAMP_TO_EDGE)
        GL33C.glTexParameteri(GL33C.GL_TEXTURE_2D, GL33C.GL_TEXTURE_WRAP_T, GL33C.GL_CLAMP_TO_EDGE)

        val fbo = GL33C.glGenFramebuffers()
        GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, fbo)
        GL33C.glFramebufferTexture2D(
            GL33C.GL_FRAMEBUFFER, GL33C.GL_COLOR_ATTACHMENT0, GL33C.GL_TEXTURE_2D, tex, 0
        )

        val status = GL33C.glCheckFramebufferStatus(GL33C.GL_FRAMEBUFFER)
        if (status != GL33C.GL_FRAMEBUFFER_COMPLETE) {
            MpvCraft.logger.error("mpv target framebuffer incomplete: 0x${status.toString(16)}")
            GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, 0)
            GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, 0)
            GL33C.glDeleteFramebuffers(fbo)
            GL33C.glDeleteTextures(tex)
            return false
        }

        // mpv_render_context_render() expects default-ish incoming state and will
        // bind the FBO supplied in MPV_RENDER_PARAM_OPENGL_FBO itself.
        GL33C.glBindFramebuffer(GL33C.GL_FRAMEBUFFER, 0)
        GL33C.glBindTexture(GL33C.GL_TEXTURE_2D, 0)

        targetFbo = fbo
        targetTex = tex
        targetWidth = width
        targetHeight = height
        return true
    }

    private fun releaseTarget() {
        if (targetFbo != 0) GL33C.glDeleteFramebuffers(targetFbo)
        if (targetTex != 0) GL33C.glDeleteTextures(targetTex)
        targetFbo = 0
        targetTex = 0
        targetWidth = 0
        targetHeight = 0
    }

    /**
     * Draws the current frame into our own framebuffer. Render thread only.
     *
     * The caller must wrap this in GlStateGuard: mpv rebinds programs, VAOs and
     * textures without restoring them, and Minecraft's cached GL state does not
     * survive that.
     *
     * Returns true if [targetFbo] now holds a frame.
     */
    fun renderFrame(width: Int, height: Int): Boolean {
        val lib = lib ?: return false
        val ctx = renderCtx ?: return false
        if (!hasOwningGlContext()) {
            MpvCraft.logger.error("Refusing libmpv render: Minecraft's owning OpenGL context is not current")
            return false
        }
        if (!ensureTarget(width, height)) return false
        val rc = ctx.render(targetFbo, width, height, flipY)
        if (rc < 0) {
            MpvCraft.logger.warn("mpv render failed: ${lib.mpv_error_string(rc)}")
            return false
        }
        return true
    }

    // -------------------------------------------------------------------

    fun command(vararg args: String): Int {
        val lib = lib ?: return -1
        val h = handle ?: return -1
        return lib.mpv_command(h, args)
    }

    /**
     * Reads any mpv property as a string. Works for sub-properties too, which is
     * how track enumeration below avoids having to parse mpv's node format.
     * The returned native string is owned by mpv, hence the mpv_free.
     */
    fun getProperty(name: String): String? {
        val lib = lib ?: return null
        val h = handle ?: return null
        return lib.mpv_get_property_string(h, name)
    }

    /**
     * Keeps subtitle rendering on the correct path for the selected track.
     *
     * Text tracks are exposed through `sub-text` and drawn by MpvCraft. Bitmap
     * tracks (PGS/VobSub/DVB/XSUB) have two paths:
     *  - attached: mpv composites them into the primary video FBO;
     *  - detached: a second synchronized libmpv core renders only the bitmap
     *    subtitle layer to a transparent FBO, keeping the original PGS palette,
     *    timing and placement without OCR or a second video decode.
     *
     * The detached image path is deliberately local-media first. Webpage URLs can
     * resolve to different internal track ids on a second ytdl session, so image
     * tracks on those sources safely stay attached instead of silently desyncing.
     */
    fun syncSubtitlePresentation(enabled: Boolean, attached: Boolean, force: Boolean = false) {
        if (!available || !hasFile) {
            subtitlePresentation = SubtitlePresentation.NONE
            MpvBitmapSubtitlePlayer.deactivate()
            return
        }

        // A helper failure is discovered lazily from the render thread. Force one
        // re-evaluation so the next frame falls back to native attached subtitles.
        if (subtitlePresentation == SubtitlePresentation.DETACHED_IMAGE &&
            !MpvBitmapSubtitlePlayer.canRenderCurrentSource
        ) {
            subtitlePresentationDirty.set(true)
        }

        val configChanged = appliedSubEnabled != enabled || appliedSubAttached != attached
        if (!force && !subtitlePresentationDirty.get() && !configChanged) {
            if (subtitlePresentation == SubtitlePresentation.DETACHED_IMAGE) syncDetachedImageClock()
            return
        }
        subtitlePresentationDirty.set(false)
        appliedSubEnabled = enabled
        appliedSubAttached = attached

        // current-tracks normally exposes codec/id directly, but fall back to
        // track-list for muxers/builds where one of those sub-properties is
        // temporarily unavailable. This matters for embedded Blu-ray PGS tracks.
        val selectedSub = tracks().firstOrNull { it.type == "sub" && it.selected }
        val codec = getProperty("current-tracks/sub/codec").orEmpty()
            .ifBlank { selectedSub?.codec.orEmpty() }
        val sid = getProperty("current-tracks/sub/id")?.toIntOrNull() ?: selectedSub?.id
        val image = isImageSubtitleCodec(codec)
        val source = currentSource
        val externalSubtitle = selectedExternalSubtitleFilename()
        val externalSupported = externalSubtitle == null || MpvBitmapSubtitlePlayer.supportsSource(externalSubtitle)

        // A user explicitly toggling detached bitmap subtitles should retry a
        // recoverable failure from the previous helper attempt. Permanent libmpv
        // initialization failures remain latched.
        if (force && image && !attached && enabled) MpvBitmapSubtitlePlayer.retryCurrentSource()

        val dimensionsReady = videoWidth > 0 && videoHeight > 0
        val detachedImageAllowed = image && !attached && enabled && sid != null && dimensionsReady &&
            MpvBitmapSubtitlePlayer.supportsSource(source) && externalSupported &&
            MpvBitmapSubtitlePlayer.canRenderCurrentSource

        subtitlePresentation = when {
            codec.isBlank() -> SubtitlePresentation.NONE
            image && detachedImageAllowed -> SubtitlePresentation.DETACHED_IMAGE
            image -> SubtitlePresentation.NATIVE_IMAGE
            else -> SubtitlePresentation.DETACHED_TEXT
        }

        if (subtitlePresentation == SubtitlePresentation.DETACHED_IMAGE) {
            MpvBitmapSubtitlePlayer.configure(
                source = source,
                sid = sid,
                enabled = true,
                externalSubtitle = externalSubtitle,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
            )
            syncDetachedImageClock(force = true)
        } else {
            // If the user still asked for detached bitmap subtitles and the
            // helper just failed, keep that recoverable reason latched. This
            // prevents an attach/detach retry loop every HUD frame and lets the
            // /mpv menu explain the exact fallback. Switching mode/file clears it.
            val preserveBitmapFailure = image && enabled && !attached &&
                MpvBitmapSubtitlePlayer.failureReason != null
            MpvBitmapSubtitlePlayer.deactivate(clearFailure = !preserveBitmapFailure)
        }

        // Only the native-image path enters the primary video output. Text and
        // detached-image subtitles remain hidden there so they cannot be doubled.
        val nativeVisible = enabled && subtitlePresentation == SubtitlePresentation.NATIVE_IMAGE
        if (appliedNativeSubVisibility != nativeVisible || force || configChanged) {
            setProperty("sub-visibility", if (nativeVisible) "yes" else "no")
            appliedNativeSubVisibility = nativeVisible
        }

        if (image) {
            // sub-text is empty for image subtitles; remove stale text immediately.
            subtitle = ""
        }
    }

    private fun selectedExternalSubtitleFilename(): String? {
        val count = getProperty("track-list/count")?.toIntOrNull() ?: return null
        for (i in 0 until count) {
            if (getProperty("track-list/$i/type") != "sub") continue
            if (getProperty("track-list/$i/selected") != "yes") continue
            return getProperty("track-list/$i/external-filename")?.takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun syncDetachedImageClock(force: Boolean = false) {
        if (subtitlePresentation != SubtitlePresentation.DETACHED_IMAGE) return
        val now = System.nanoTime()
        if (!force && now - lastDetachedClockSyncNanos < 75_000_000L) return
        lastDetachedClockSyncNanos = now

        val time = getProperty("time-pos")?.toDoubleOrNull() ?: return
        val speed = getProperty("speed")?.toDoubleOrNull() ?: 1.0
        val delay = getProperty("sub-delay")?.toDoubleOrNull() ?: 0.0
        MpvBitmapSubtitlePlayer.updateClock(time, paused, speed, delay)
    }

    fun setSubtitlesEnabled(enabled: Boolean, attached: Boolean) {
        syncSubtitlePresentation(enabled, attached, force = true)
    }

    private fun isImageSubtitleCodec(codec: String): Boolean {
        val c = codec.lowercase()
        return c == "hdmv_pgs_subtitle" ||
            c == "dvd_subtitle" ||
            c == "dvb_subtitle" ||
            c == "xsub" ||
            c.contains("pgs")
    }

    data class Track(
        val id: Int,
        val type: String,
        val title: String,
        val lang: String,
        val codec: String,
        val selected: Boolean,
    ) {
        val imageSubtitle: Boolean
            get() {
                val c = codec.lowercase()
                return type == "sub" && (
                    c == "hdmv_pgs_subtitle" || c == "dvd_subtitle" ||
                    c == "dvb_subtitle" || c == "xsub" || c.contains("pgs")
                )
            }

        /** Something readable for a button label. */
        fun label(): String {
            val parts = mutableListOf<String>()
            if (lang.isNotBlank()) parts += lang
            if (title.isNotBlank()) parts += title
            if (parts.isEmpty() && codec.isNotBlank()) parts += codec
            if (parts.isEmpty()) parts += "track $id"
            val base = parts.joinToString(" - ")
            return if (imageSubtitle) "$base [image]" else base
        }
    }

    /**
     * Enumerates the tracks of the loaded file.
     *
     * Queried through the indexed track-list/N/... sub-properties rather than
     * reading track-list as a node, so everything stays plain strings and there
     * is no serialization format to depend on.
     */
    fun tracks(): List<Track> {
        val count = getProperty("track-list/count")?.toIntOrNull() ?: return emptyList()
        return (0 until count).mapNotNull { i ->
            val id = getProperty("track-list/$i/id")?.toIntOrNull() ?: return@mapNotNull null
            Track(
                id = id,
                type = getProperty("track-list/$i/type") ?: "?",
                title = getProperty("track-list/$i/title").orEmpty(),
                lang = getProperty("track-list/$i/lang").orEmpty(),
                codec = getProperty("track-list/$i/codec").orEmpty(),
                selected = getProperty("track-list/$i/selected") == "yes",
            )
        }
    }

    /** [type] is mpv's own naming: "sub", "audio" or "video". [id] null disables it. */
    fun selectTrack(type: String, id: Int?) {
        val prop = when (type) {
            "sub" -> "sid"
            "audio" -> "aid"
            else -> "vid"
        }
        setProperty(prop, id?.toString() ?: "no")
        if (type == "sub") subtitlePresentationDirty.set(true)
    }

    data class Chapter(
        val index: Int,
        val title: String,
        val time: Double,
    ) {
        fun label(): String {
            val total = time.coerceAtLeast(0.0).toInt()
            val minutes = total / 60
            val seconds = total % 60
            val name = title.ifBlank { "Chapter ${index + 1}" }
            return "%02d:%02d  %s".format(minutes, seconds, name)
        }
    }

    /** Enumerates chapter metadata exposed by mpv's chapter-list sub-properties. */
    fun chapters(): List<Chapter> {
        val count = getProperty("chapter-list/count")?.toIntOrNull() ?: return emptyList()
        return (0 until count).mapNotNull { i ->
            val time = getProperty("chapter-list/$i/time")?.toDoubleOrNull() ?: return@mapNotNull null
            Chapter(
                index = i,
                title = getProperty("chapter-list/$i/title").orEmpty(),
                time = time,
            )
        }
    }

    fun currentChapterIndex(): Int = getProperty("chapter")?.toIntOrNull() ?: -1

    fun selectChapter(index: Int) {
        if (index >= 0) setProperty("chapter", index.toString())
    }

    fun previousChapter() = command("add", "chapter", "-1")
    fun nextChapter() = command("add", "chapter", "1")

    /**
     * Finds the most likely chapter immediately after an opening/intro.
     *
     * Anime releases often name the opening chapter explicitly. If they do not,
     * the conventional fallback requested by MpvCraft is the start of chapter 4
     * (index 3), i.e. immediately after the third chapter. Never seek backwards.
     */
    fun introTarget(chapterList: List<Chapter> = chapters()): Chapter? {
        if (chapterList.isEmpty()) return null

        val namedOpening = chapterList.indexOfFirst { chapter ->
            val t = chapter.title.trim().lowercase()
            t == "op" ||
                t.startsWith("op ") ||
                t.contains("opening") ||
                t.contains("intro") ||
                t.contains("オープニング")
        }

        val targetIndex = when {
            namedOpening >= 0 && namedOpening + 1 < chapterList.size -> namedOpening + 1
            chapterList.size >= 4 -> 3
            else -> return null
        }
        return chapterList[targetIndex]
    }

    /** Seeks past the detected intro and returns the destination, or null if no seek was made. */
    fun skipIntro(): Chapter? {
        val list = chapters()
        val target = introTarget(list) ?: return null
        val now = getProperty("time-pos")?.toDoubleOrNull() ?: 0.0
        if (now >= target.time - 0.25) return null
        selectChapter(target.index)
        return target
    }

    fun volume(): Int = getProperty("volume")?.toFloatOrNull()?.toInt() ?: 0

    fun setProperty(name: String, value: String) {
        val lib = lib ?: return
        val h = handle ?: return
        lib.mpv_set_property_string(h, name, value)
    }

    fun load(path: String) {
        if (!init()) return
        val replacingSetup = pendingYouTubeSetup != null
        pendingYouTubeSetup = null
        if (isYouTubeUrl(path) && (ytDlpExecutable == null || !YtDlp.hasVerifiedDeno)) {
            prepareYouTube(path)
            return
        }
        if (looksLikeWebPage(path) && ytDlpExecutable == null) {
            MpvCraft.logger.warn(
                "Opening a web-page URL without a detected yt-dlp executable. " +
                    "Run /mpv ytdlp to install the page resolver."
            )
        }
        if (!submitLoad(path) && replacingSetup) synchronized(playbackLock) { clearMedia() }
    }

    private fun prepareYouTube(path: String) {
        stop()
        val setup = Any()
        pendingYouTubeSetup = setup
        synchronized(playbackLock) {
            currentSource = path
            opening = true
        }
        val client = MpvCraft.mc
        Thread.ofVirtual().name("mpvcraft-youtube-setup").start {
            val result = runCatching {
                if (YtDlp.locate() == null) YtDlp.installOrUpdate().jsAvailable else {
                    YtDlp.ensureDeno()
                    true
                }
            }.onFailure { MpvCraft.logger.warn("YouTube resolver setup failed", it) }
            client.schedule {
                if (pendingYouTubeSetup !== setup) return@schedule
                pendingYouTubeSetup = null
                refreshYtDlp()
                if (ytDlpExecutable == null) {
                    synchronized(playbackLock) { clearMedia() }
                    val detail = result.exceptionOrNull()?.message ?: "yt-dlp unavailable"
                    showPlaybackError(diagnosticDetail(detail))
                    return@schedule
                }
                if (result.getOrNull() != true) {
                    playbackNotice(Component.translatable("command.mpvcraft.ytdlp.js_unavailable"))
                }
                if (!submitLoad(path)) synchronized(playbackLock) { clearMedia() }
            }
        }
    }

    private fun submitLoad(path: String): Boolean {
        val library = lib ?: return false
        val h = handle ?: return false
        synchronized(playbackLock) {
            // mpv's resolver publishes one subprocess result per core. Clear the
            // previous status so a load that bypasses yt-dlp cannot reuse an old error.
            library.mpv_set_property_string(h, "$YTDLP_RESULT/status", "")
            // Complete the request before processing START_FILE or END_FILE. An
            // old file ending after replacement must leave the new loading state alone.
            val id = library.loadFile(h, path)
            if (id == null) {
                showPlaybackError("libmpv rejected the media load request")
                return false
            }
            clearMedia()
            requestedEntryId = id
            currentSource = path
            opening = true
            appliedNativeSubVisibility = null
        }
        MpvBitmapSubtitlePlayer.deactivate()
        return true
    }

    fun togglePause() = command("cycle", "pause")
    fun stop() {
        pendingYouTubeSetup = null
        synchronized(playbackLock) {
            command("stop")
            cancelledEntryId = requestedEntryId ?: startedEntryId ?: cancelledEntryId
            requestedEntryId = null
            clearMedia()
            appliedNativeSubVisibility = null
        }
        MpvBitmapSubtitlePlayer.deactivate()
        MpvPlaylist.cancelPendingAdvance()
    }

    fun seek(seconds: Int) = command("seek", seconds.toString(), "relative")
    fun seekAbsolute(seconds: Double) {
        val duration = durationSeconds
        val target = if (duration > 0.0) seconds.coerceIn(0.0, duration) else seconds.coerceAtLeast(0.0)
        command("seek", "%.3f".format(java.util.Locale.ROOT, target), "absolute+exact")
    }

    fun addSubtitle(path: String): Boolean {
        val rc = command("sub-add", path, "select")
        if (rc >= 0) subtitlePresentationDirty.set(true)
        return rc >= 0
    }

    fun cycleSubTrack() = command("cycle", "sid")
    fun cycleAudioTrack() = command("cycle", "aid")
    fun setVolume(v: Int) = setProperty("volume", v.coerceIn(0, 200).toString())


    fun refreshYtDlp() {
        val library = lib ?: return
        val h = handle ?: return
        updateResolver(library, h, initializing = false)
    }

    private fun updateResolver(library: MpvLibrary, h: MemorySegment, initializing: Boolean) {
        val executable = YtDlp.locate()?.toString()
        val scriptOptions = buildList {
            add("ytdl_hook-try_ytdl_first=yes")
            executable?.let { add("ytdl_hook-ytdl_path=${mpvQuoted(it)}") }
        }.joinToString(",")
        val deno = YtDlp.deno()
        val set = if (initializing) library::mpv_set_option_string else library::mpv_set_property_string
        val jsOptions = deno?.let { "js-runtimes=${mpvQuoted("deno:$it")}" }.orEmpty()
        set(h, "ytdl-raw-options", jsOptions)
        val result = set(h, "script-opts", scriptOptions)
        if (result >= 0) {
            ytDlpExecutable = executable
            executable?.let { MpvCraft.logger.info("yt-dlp resolver: $it") }
        } else {
            MpvCraft.logger.warn("Could not configure yt-dlp resolver: ${library.mpv_error_string(result)}")
        }
    }

    // mpv's key/value options use a UTF-8 byte count for %length% escapes.
    private fun mpvQuoted(value: String): String = "%${value.toByteArray(Charsets.UTF_8).size}%$value"

    private fun isYouTubeUrl(value: String): Boolean {
        val uri = runCatching { URI(value.removePrefix("ytdl://")) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() !in setOf("https", "http")) return false
        val host = uri.host?.trimEnd('.')?.lowercase() ?: return false
        return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")
    }

    private fun looksLikeWebPage(value: String): Boolean {
        val lower = value.trim().lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        val clean = lower.substringBefore('?').substringBefore('#')
        val direct = listOf(
            ".m3u8", ".mpd", ".mp4", ".mkv", ".webm", ".mov", ".avi",
            ".mp3", ".m4a", ".aac", ".flac", ".ogg", ".opus",
        )
        return direct.none { clean.endsWith(it) }
    }

    /** Aspect ratio of the loaded video, 16/9 as a fallback. */
    fun aspect(): Float =
        if (videoWidth > 0 && videoHeight > 0) videoWidth.toFloat() / videoHeight.toFloat() else 16f / 9f

    fun shutdown() {
        pendingYouTubeSetup = null
        val library = lib ?: return
        val h = handle

        // Stop new renders first, then wake and join the event thread. Destroying
        // the mpv_handle while mpv_wait_event() still owns it is a native UAF race.
        available = false
        stopping.set(true)
        if (h != null) library.mpv_wakeup(h)

        val t = eventThread
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        eventThread = null

        val ctx = renderCtx
        val hasOwnerContext = hasOwningGlContext()
        var renderContextFreed = ctx == null
        if (ctx != null) {
            if (hasOwnerContext) {
                GlStateGuard.guarded {
                    releaseTarget()
                    ctx.close()
                }
                renderContextFreed = true
            } else {
                // render.h requires the exact same GL context used at creation, not
                // merely any current context. Freeing with the wrong context is UB.
                MpvCraft.logger.error(
                    "Skipping libmpv OpenGL teardown because its owning GL context is not current"
                )
            }
        } else if (hasOwnerContext) {
            releaseTarget()
        }

        // The render context must be gone before the mpv core is destroyed. When
        // GL teardown had to be skipped above, leave the core allocated too; the
        // process is already exiting and the OS will reclaim it safely.
        if (renderContextFreed) {
            h?.let { library.mpv_terminate_destroy(it) }
        }

        renderCtx = null
        ownerGlContext = 0L
        handle = null
        lib = null
        frameReady.set(false)
        requestedEntryId = null
        startedEntryId = null
        cancelledEntryId = null
        clearMedia()
        appliedNativeSubVisibility = null
        appliedSubEnabled = null
        appliedSubAttached = null
    }

    private fun hasOwningGlContext(): Boolean =
        ownerGlContext != 0L && SDLVideo.SDL_GL_GetCurrentContext() == ownerGlContext

    private fun fail(msg: String) {
        failureReason = msg
        available = false
        MpvCraft.logger.error(msg)
    }
}
