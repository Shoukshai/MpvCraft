package moe.rakka.mpvcraft.render

import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GLCapabilities
import org.lwjgl.sdl.SDLError.SDL_GetError
import org.lwjgl.sdl.SDLEvents.SDL_EVENT_WINDOW_DESTROYED
import org.lwjgl.sdl.SDLEvents.SDL_EVENT_WINDOW_FIRST
import org.lwjgl.sdl.SDLEvents.SDL_EVENT_WINDOW_LAST
import org.lwjgl.sdl.SDLVideo.*
import org.lwjgl.sdl.SDL_Event

/** Supplies a private, hidden OpenGL context when Minecraft is using Vulkan. */
internal object PlaybackGl {
    private var window = 0L
    private var windowId = 0
    private var context = 0L
    private var capabilities: GLCapabilities? = null

    // Minecraft 26.3 dispatches SDL window events to its main window regardless of ID.
    // Keep the ID until the destroy event so queued resizes are harmless even on GL init failure.
    @JvmStatic
    fun ownsWindowEvent(event: SDL_Event): Boolean {
        val type = event.type()
        if (windowId == 0 || type !in SDL_EVENT_WINDOW_FIRST..SDL_EVENT_WINDOW_LAST) return false
        if (event.window().windowID() != windowId) return false
        if (type == SDL_EVENT_WINDOW_DESTROYED) windowId = 0
        return true
    }

    fun <T> withContext(action: () -> T): T {
        // Under OpenGL, reuse the game's current context for GPU-to-GPU copies.
        if (SDL_GL_GetCurrentContext() != 0L) return action()
        try {
            if (context == 0L) create()
            else check(SDL_GL_MakeCurrent(window, context)) { SDL_GetError() ?: "SDL OpenGL operation failed" }
            GL.setCapabilities(capabilities)
            return action()
        } finally {
            if (window != 0L) SDL_GL_MakeCurrent(window, 0)
            GL.setCapabilities(null)
        }
    }

    private fun create() {
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_MAJOR_VERSION, 3)
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_MINOR_VERSION, 3)
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GL_CONTEXT_PROFILE_CORE)
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_FLAGS, SDL_GL_CONTEXT_FORWARD_COMPATIBLE_FLAG)
        window = SDL_CreateWindow("MpvCraft", 1, 1, SDL_WINDOW_OPENGL or SDL_WINDOW_HIDDEN)
        check(window != 0L) { SDL_GetError() ?: "SDL OpenGL operation failed" }
        try {
            windowId = SDL_GetWindowID(window)
            check(windowId != 0) { SDL_GetError() ?: "Could not identify the playback window" }
            context = SDL_GL_CreateContext(window)
            check(context != 0L) { SDL_GetError() ?: "SDL OpenGL operation failed" }
            capabilities = GL.createCapabilities()
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    fun close() {
        if (context != 0L) SDL_GL_DestroyContext(context)
        if (window != 0L) SDL_DestroyWindow(window)
        context = 0L
        window = 0L
        capabilities = null
    }
}
