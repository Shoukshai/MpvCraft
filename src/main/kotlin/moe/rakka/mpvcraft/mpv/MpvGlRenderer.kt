package moe.rakka.mpvcraft.mpv

import org.lwjgl.opengl.GL33C
import org.lwjgl.sdl.SDLVideo
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.atomic.AtomicBoolean

/** Owns the render context and all memory retained by libmpv's callbacks. */
internal class MpvGlRenderer(
    private val library: MpvLibrary,
    handle: MemorySegment,
    private val frameReady: AtomicBoolean,
) : AutoCloseable {
    private val arena = Arena.ofShared()
    private val context: MemorySegment
    private val fbo = arena.allocate(JAVA_INT, 4)
    private val flip = arena.allocate(JAVA_INT)
    private val renderParams = params(
        arena,
        Mpv.RENDER_PARAM_OPENGL_FBO to fbo,
        Mpv.RENDER_PARAM_FLIP_Y to flip,
        Mpv.RENDER_PARAM_BLOCK_FOR_TARGET_TIME to arena.allocateFrom(JAVA_INT, 0),
    )

    init {
        var created = MemorySegment.NULL
        try {
            val linker = MpvLibrary.LINKER
            val lookup = MethodHandles.lookup()
            val addressType = MemorySegment::class.java
            val getProc = linker.upcallStub(
                lookup.findVirtual(javaClass, "getProcAddress", MethodType.methodType(addressType, addressType, addressType))
                    .bindTo(this),
                FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS),
                arena,
            )
            val update = linker.upcallStub(
                lookup.findVirtual(javaClass, "onUpdate", MethodType.methodType(Void.TYPE, addressType)).bindTo(this),
                FunctionDescriptor.ofVoid(ADDRESS),
                arena,
            )
            context = Arena.ofConfined().use { call ->
                val init = call.allocate(ADDRESS, 2)
                init.setAtIndex(ADDRESS, 0, getProc)
                val options = params(
                    call,
                    Mpv.RENDER_PARAM_API_TYPE to call.allocateFrom("opengl"),
                    Mpv.RENDER_PARAM_OPENGL_INIT_PARAMS to init,
                )
                val out = call.allocate(ADDRESS)
                val result = library.mpv_render_context_create(out, handle, options)
                check(result >= 0) { library.mpv_error_string(result) }
                out.get(ADDRESS, 0)
            }
            created = context
            library.mpv_render_context_set_update_callback(context, update)
        } catch (error: Throwable) {
            if (created.address() != 0L) library.mpv_render_context_free(created)
            arena.close()
            throw error
        }
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    private fun getProcAddress(ignored: MemorySegment, name: MemorySegment): MemorySegment =
        MemorySegment.ofAddress(SDLVideo.SDL_GL_GetProcAddress(name.readCString()))

    @Suppress("unused", "UNUSED_PARAMETER")
    private fun onUpdate(ignored: MemorySegment) {
        frameReady.set(true)
    }

    fun update(): Long = library.mpv_render_context_update(context)

    fun render(framebuffer: Int, width: Int, height: Int, flipY: Boolean): Int {
        fbo.setAtIndex(JAVA_INT, 0, framebuffer)
        fbo.setAtIndex(JAVA_INT, 1, width)
        fbo.setAtIndex(JAVA_INT, 2, height)
        fbo.setAtIndex(JAVA_INT, 3, GL33C.GL_RGBA8)
        flip.set(JAVA_INT, 0, if (flipY) 1 else 0)
        return library.mpv_render_context_render(context, renderParams)
    }

    override fun close() {
        library.mpv_render_context_set_update_callback(context, MemorySegment.NULL)
        library.mpv_render_context_free(context)
        arena.close()
    }

    private fun params(arena: Arena, vararg entries: Pair<Int, MemorySegment>): MemorySegment {
        // mpv_render_param is an int followed by an aligned pointer. The final zero entry terminates the array.
        val alignment = ADDRESS.byteAlignment()
        val stride = alignment + ADDRESS.byteSize()
        val buffer = arena.allocate(stride * (entries.size + 1), alignment)
        entries.forEachIndexed { index, (type, value) ->
            val start = index * stride
            buffer.set(JAVA_INT, start, type)
            buffer.set(ADDRESS, start + alignment, value)
        }
        return buffer
    }
}
