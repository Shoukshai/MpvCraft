package moe.rakka.mpvcraft.render

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.opengl.GlTexture
import net.minecraft.client.gui.render.TextureSetup
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.SubmitNodeCollector
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher
import net.minecraft.client.renderer.state.gui.BlitRenderState
import net.minecraft.client.renderer.state.gui.GuiRenderState
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState
import org.lwjgl.opengl.GL33C.*
import org.lwjgl.system.MemoryUtil
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal data class FrameRegion(
    val framebuffer: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

internal abstract class MpvFrameTexture<T : PictureInPictureRenderState>(
    private val label: String,
    private val premultiplied: Boolean = false,
) : PictureInPictureRenderer<T>() {
    private var texture: GpuTexture? = null
    private var view: GpuTextureView? = null
    private var pixels: ByteBuffer? = null
    private var previous: FrameRegion? = null

    protected abstract fun frame(state: T, width: Int, height: Int): FrameRegion?
    protected var newFrame = false
    protected open fun opacity(state: T): Float = 1f

    final override fun prepare(
        state: T,
        gui: GuiRenderState,
        dispatcher: FeatureRenderDispatcher,
        windowScaleFactor: Int,
    ) {
        newFrame = false
        var upload = false
        val region = PlaybackGl.withContext {
            val region = frame(
                state,
                (state.x1() - state.x0()) * windowScaleFactor,
                (state.y1() - state.y0()) * windowScaleFactor,
            ) ?: return@withContext null
            if (newFrame || previous != region) {
                val target = textureFor(region.width, region.height)
                val glTarget = target as? GlTexture
                if (glTarget != null) {
                    copyGl(region, glTarget.glId())
                } else {
                    readPixels(region)
                    upload = true
                }
            }
            region
        }
        // Invalidate the cached crop while a pump-only state is preparing the next cue.
        previous = region
        if (region == null) return
        if (upload) {
            RenderSystem.getDevice().createCommandEncoder()
                .writeToTexture(checkNotNull(texture), checkNotNull(pixels), 0, 0, 0, 0, region.width, region.height)
        }
        blitTexture(state, gui)
    }

    private fun textureFor(width: Int, height: Int): GpuTexture {
        texture?.let { if (it.getWidth(0) == width && it.getHeight(0) == height) return it }
        view?.close()
        texture?.close()
        val device = RenderSystem.getDevice()
        val usage = GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_TEXTURE_BINDING or GpuTexture.USAGE_RENDER_ATTACHMENT
        return device.createTexture(label, usage, GpuFormat.RGBA8_UNORM, width, height, 1, 1).also {
            texture = it
            view = device.createTextureView(it)
        }
    }

    private fun copyGl(region: FrameRegion, destination: Int) {
        val read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING)
        val draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING)
        val scissor = glIsEnabled(GL_SCISSOR_TEST)
        val srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB)
        val framebuffer = glGenFramebuffers()
        try {
            glDisable(GL_SCISSOR_TEST)
            glDisable(GL_FRAMEBUFFER_SRGB)
            glBindFramebuffer(GL_READ_FRAMEBUFFER, region.framebuffer)
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer)
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, destination, 0)
            glBlitFramebuffer(
                region.x, region.y, region.x + region.width, region.y + region.height,
                0, 0, region.width, region.height, GL_COLOR_BUFFER_BIT, GL_NEAREST,
            )
        } finally {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, read)
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw)
            glDeleteFramebuffers(framebuffer)
            if (scissor) glEnable(GL_SCISSOR_TEST)
            if (srgb) glEnable(GL_FRAMEBUFFER_SRGB)
        }
    }

    private fun readPixels(region: FrameRegion) {
        val size = Math.multiplyExact(Math.multiplyExact(region.width, region.height), 4)
        val old = pixels
        val buffer = if (old == null) MemoryUtil.memAlloc(size)
            else if (old.capacity() < size) MemoryUtil.memRealloc(old, size)
            else old
        pixels = buffer
        buffer.clear().limit(size)
        // The helper GL context owns these pack settings. Read bottom row first,
        // matching the texture coordinates used by the OpenGL copy path.
        glBindFramebuffer(GL_READ_FRAMEBUFFER, region.framebuffer)
        try {
            glReadPixels(region.x, region.y, region.width, region.height, GL_RGBA, GL_UNSIGNED_BYTE, buffer)
        } finally {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, 0)
        }
    }

    final override fun blitTexture(state: T, gui: GuiRenderState) {
        val textureView = view ?: return
        val pipeline = if (premultiplied) RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA else RenderPipelines.GUI_TEXTURED
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR)
        val tint = ((opacity(state).coerceIn(0f, 1f) * 255).roundToInt() shl 24) or 0xFFFFFF
        gui.addBlitToCurrentLayer(
            BlitRenderState(
                pipeline, TextureSetup.singleTexture(textureView, sampler), state.pose(),
                state.x0(), state.y0(), state.x1(), state.y1(),
                0f, 1f, 1f, 0f, tint, state.scissorArea(), state.bounds(),
            ),
        )
    }

    // The texture comes directly from libmpv, without submitting Minecraft geometry.
    final override fun renderToTexture(state: T, poseStack: PoseStack, collector: SubmitNodeCollector) = Unit
    final override fun getTextureLabel(): String = label

    override fun close() {
        view?.close()
        texture?.close()
        MemoryUtil.memFree(pixels)
        view = null
        texture = null
        pixels = null
        previous = null
        super.close()
    }
}
