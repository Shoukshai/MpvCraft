package moe.rakka.mpvcraft.mpv

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_DOUBLE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.file.Path

/** Bindings for the libmpv 2.x client and render APIs. */
internal class MpvLibrary private constructor(private val symbols: SymbolLookup) {
    private fun downcall(name: String, result: MemoryLayout, vararg args: MemoryLayout) =
        LINKER.downcallHandle(symbols.findOrThrow("mpv_$name"), FunctionDescriptor.of(result, *args))

    private fun downcallVoid(name: String, vararg args: MemoryLayout) =
        LINKER.downcallHandle(symbols.findOrThrow("mpv_$name"), FunctionDescriptor.ofVoid(*args))

    private val create = downcall("create", ADDRESS)
    private val initialize = downcall("initialize", JAVA_INT, ADDRESS)
    private val destroy = downcallVoid("terminate_destroy", ADDRESS)
    private val setOption = downcall("set_option_string", JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    private val setProperty = downcall("set_property_string", JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    private val command = downcall("command", JAVA_INT, ADDRESS, ADDRESS)
    private val commandRet = downcall("command_ret", JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    private val freeNodeContents = downcallVoid("free_node_contents", ADDRESS)
    private val getProperty = downcall("get_property_string", ADDRESS, ADDRESS, ADDRESS)
    private val free = downcallVoid("free", ADDRESS)
    private val observe = downcall("observe_property", JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_INT)
    private val hookAdd = downcall("hook_add", JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_INT)
    private val hookContinue = downcall("hook_continue", JAVA_INT, ADDRESS, JAVA_LONG)
    private val waitEvent = downcall("wait_event", ADDRESS, ADDRESS, JAVA_DOUBLE)
    private val wakeup = downcallVoid("wakeup", ADDRESS)
    private val errorString = downcall("error_string", ADDRESS, JAVA_INT)
    private val renderCreate = downcall("render_context_create", JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    private val render = downcall("render_context_render", JAVA_INT, ADDRESS, ADDRESS)
    private val renderUpdate = downcall("render_context_update", JAVA_LONG, ADDRESS)
    private val renderCallback = downcallVoid("render_context_set_update_callback", ADDRESS, ADDRESS, ADDRESS)
    private val renderFree = downcallVoid("render_context_free", ADDRESS)

    fun mpv_create(): MemorySegment? = (create.invokeExact() as MemorySegment).nonNull()
    fun mpv_initialize(ctx: MemorySegment): Int = initialize.invokeExact(ctx) as Int
    fun mpv_terminate_destroy(ctx: MemorySegment) { destroy.invoke(ctx) }

    fun mpv_set_option_string(ctx: MemorySegment, name: String, value: String): Int =
        Arena.ofConfined().use { setOption.invokeExact(ctx, it.allocateFrom(name), it.allocateFrom(value)) as Int }

    fun mpv_set_property_string(ctx: MemorySegment, name: String, value: String): Int =
        Arena.ofConfined().use { setProperty.invokeExact(ctx, it.allocateFrom(name), it.allocateFrom(value)) as Int }

    fun mpv_command(ctx: MemorySegment, args: Array<out String>): Int = Arena.ofConfined().use { arena ->
        command.invokeExact(ctx, commandArgs(arena, args)) as Int
    }

    fun loadFile(ctx: MemorySegment, path: String): Long? = Arena.ofConfined().use { arena ->
        // mpv_node holds an 8-byte union, a format enum, and alignment padding.
        val result = arena.allocate(16, 8)
        val argv = commandArgs(arena, arrayOf("loadfile", path, "replace", "-1", "pause=no"))
        val rc = commandRet.invokeExact(ctx, argv, result) as Int
        if (rc < 0) return null
        try {
            entryId(result)
        } finally {
            freeNodeContents.invoke(result)
        }
    }

    private fun entryId(result: MemorySegment): Long? {
        if (result.get(JAVA_INT, 8) != Mpv.FORMAT_NODE_MAP) return null
        // mpv_node_list is { int num; mpv_node *values; char **keys; }.
        val list = result.get(ADDRESS, 0).reinterpret(24)
        val count = list.get(JAVA_INT, 0)
        val values = list.get(ADDRESS, 8).reinterpret(count * 16L)
        val keys = list.get(ADDRESS, 16).reinterpret(count * ADDRESS.byteSize())
        for (index in 0 until count) {
            if (keys.getAtIndex(ADDRESS, index.toLong()).readCString() != "playlist_entry_id") continue
            val offset = index * 16L
            if (values.get(JAVA_INT, offset + 8) == Mpv.FORMAT_INT64) return values.get(JAVA_LONG, offset)
        }
        return null
    }

    private fun commandArgs(arena: Arena, args: Array<out String>): MemorySegment {
        val argv = arena.allocate(ADDRESS, args.size + 1L)
        args.forEachIndexed { index, arg ->
            argv.setAtIndex(ADDRESS, index.toLong(), arena.allocateFrom(arg))
        }
        return argv
    }

    fun mpv_get_property_string(ctx: MemorySegment, name: String): String? = Arena.ofConfined().use {
        val value = (getProperty.invokeExact(ctx, it.allocateFrom(name)) as MemorySegment).nonNull() ?: return null
        try {
            value.readCString()
        } finally {
            free.invoke(value)
        }
    }

    fun mpv_observe_property(ctx: MemorySegment, id: Long, name: String, format: Int): Int =
        Arena.ofConfined().use { observe.invokeExact(ctx, id, it.allocateFrom(name), format) as Int }

    fun mpv_hook_add(ctx: MemorySegment, name: String, priority: Int): Int =
        Arena.ofConfined().use { hookAdd.invokeExact(ctx, 0L, it.allocateFrom(name), priority) as Int }

    fun mpv_hook_continue(ctx: MemorySegment, event: MemorySegment): Int {
        // mpv_event_hook starts with a name pointer followed by the uint64_t id.
        val id = event.reinterpret(16).get(JAVA_LONG, 8)
        return hookContinue.invokeExact(ctx, id) as Int
    }

    fun mpv_wait_event(ctx: MemorySegment, timeout: Double): MemorySegment? =
        (waitEvent.invokeExact(ctx, timeout) as MemorySegment).nonNull()

    fun mpv_wakeup(ctx: MemorySegment) { wakeup.invoke(ctx) }
    fun mpv_error_string(error: Int): String = (errorString.invokeExact(error) as MemorySegment).readCString()

    fun mpv_render_context_create(out: MemorySegment, ctx: MemorySegment, params: MemorySegment): Int =
        renderCreate.invokeExact(out, ctx, params) as Int

    fun mpv_render_context_render(ctx: MemorySegment, params: MemorySegment): Int =
        render.invokeExact(ctx, params) as Int

    fun mpv_render_context_update(ctx: MemorySegment): Long = renderUpdate.invokeExact(ctx) as Long

    fun mpv_render_context_set_update_callback(ctx: MemorySegment, callback: MemorySegment) {
        renderCallback.invoke(ctx, callback, MemorySegment.NULL)
    }

    fun mpv_render_context_free(ctx: MemorySegment) { renderFree.invoke(ctx) }

    companion object {
        internal val LINKER: Linker = Linker.nativeLinker()
        private var library: MpvLibrary? = null

        @Synchronized
        fun load(errors: MutableList<String>): MpvLibrary? {
            library?.let { return it }
            val override = System.getProperty("mpvcraft.libmpv")?.takeIf(String::isNotBlank)
            val platform = DesktopPlatform.current
            val bundled = if (override == null && platform != null) {
                runCatching { BundledLibmpv.extract(platform) }.onFailure {
                    errors += "bundled libmpv: ${it.message}"
                }.getOrNull()
            } else null
            val candidates = listOfNotNull(override, bundled?.toString(), platform?.libraryName)
                .let { if (override == null) it else listOf(override) }
            for (name in candidates) {
                val arena = Arena.ofShared()
                try {
                    val path = Path.of(name)
                    val lookup = if (override != null || path.isAbsolute) {
                        SymbolLookup.libraryLookup(path.toAbsolutePath(), arena)
                    } else {
                        SymbolLookup.libraryLookup(name, arena)
                    }
                    return MpvLibrary(lookup).also {
                        library = it
                        moe.rakka.mpvcraft.MpvCraft.logger.info("Loaded libmpv from $name")
                    }
                } catch (ex: Exception) {
                    arena.close()
                    errors += "$name: ${ex.message}"
                }
            }
            return null
        }
    }
}

internal fun MemorySegment.nonNull(): MemorySegment? = takeIf { it.address() != 0L }

/** mpv returns NUL-terminated UTF-8 strings without a separate length. */
internal fun MemorySegment.readCString(): String = reinterpret(Long.MAX_VALUE).getString(0)

/** Borrowed structs are valid until the next mpv_wait_event on the same core. */
internal class MpvEvent(pointer: MemorySegment) {
    private val event = pointer.reinterpret(16 + ADDRESS.byteSize())
    val id: Int get() = event.get(JAVA_INT, 0)
    val replyUserdata: Long get() = event.get(JAVA_LONG, 8)
    val data: MemorySegment? get() = event.get(ADDRESS, 16).nonNull()
}

internal class MpvEventProperty(pointer: MemorySegment) {
    private val offset = ADDRESS.byteSize()
    private val property = pointer.reinterpret(3 * offset)
    val format: Int get() = property.get(JAVA_INT, offset)
    val data: MemorySegment? get() = property.get(ADDRESS, 2 * offset).nonNull()
}

internal class MpvEndFile(pointer: MemorySegment) {
    private val event = pointer.reinterpret(32)
    val reason: Int get() = event.get(JAVA_INT, 0)
    val error: Int get() = event.get(JAVA_INT, 4)
    val entryId: Long get() = event.get(JAVA_LONG, 8)
    val insertedEntryId: Long? get() =
        if (event.get(JAVA_INT, 24) > 0) event.get(JAVA_LONG, 16) else null
}

object Mpv {
    // mpv_format
    const val FORMAT_NONE = 0
    const val FORMAT_STRING = 1
    const val FORMAT_FLAG = 3
    const val FORMAT_INT64 = 4
    const val FORMAT_DOUBLE = 5
    const val FORMAT_NODE_MAP = 8

    // mpv_event_id
    const val EVENT_NONE = 0
    const val EVENT_SHUTDOWN = 1
    const val EVENT_LOG_MESSAGE = 2
    const val EVENT_START_FILE = 6
    const val EVENT_FILE_LOADED = 8
    const val EVENT_END_FILE = 7
    const val EVENT_PLAYBACK_RESTART = 21
    const val EVENT_PROPERTY_CHANGE = 22
    const val EVENT_HOOK = 25
    const val END_FILE_EOF = 0
    const val END_FILE_REDIRECT = 5

    // mpv_render_param_type
    const val RENDER_PARAM_INVALID = 0
    const val RENDER_PARAM_API_TYPE = 1
    const val RENDER_PARAM_OPENGL_INIT_PARAMS = 2
    const val RENDER_PARAM_OPENGL_FBO = 3
    const val RENDER_PARAM_FLIP_Y = 4
    const val RENDER_PARAM_ADVANCED_CONTROL = 10
    /** Prevent mpv_render_context_render() from sleeping until the video presentation time. */
    const val RENDER_PARAM_BLOCK_FOR_TARGET_TIME = 12
    const val RENDER_PARAM_SKIP_RENDERING = 13

    // mpv_render_context_update() bitmask
    const val RENDER_UPDATE_FRAME = 1L

    // reply_userdata ids we use for observed properties
    const val OBS_SUB_TEXT = 1L
    const val OBS_WIDTH = 2L
    const val OBS_HEIGHT = 3L
    const val OBS_PAUSE = 4L
    const val OBS_TITLE = 5L
    /** Selected subtitle track id (sid); used to refresh text/native subtitle mode. */
    const val OBS_SID = 6L
    const val OBS_TIME_POS = 7L
    const val OBS_DURATION = 8L
    const val OBS_CACHE_PAUSED = 9L
    const val OBS_CACHE_PERCENT = 10L
}
