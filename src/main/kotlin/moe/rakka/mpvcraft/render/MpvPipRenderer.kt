package moe.rakka.mpvcraft.render

import moe.rakka.mpvcraft.mpv.MpvPlayer
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.navigation.ScreenRectangle
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState
import org.joml.Matrix3x2f

/** PiP state extraction adapted from Odin's NVGPIPRenderer (BSD 3-Clause). */
internal class MpvPipRenderer : MpvFrameTexture<MpvPipRenderer.MpvRenderState>("mpvcraft_video") {
    override fun frame(state: MpvRenderState, width: Int, height: Int): FrameRegion? {
        if (!MpvPlayer.available || !MpvPlayer.hasFile || width <= 0 || height <= 0) return null
        val resized = MpvPlayer.targetWidth != width || MpvPlayer.targetHeight != height
        if (resized || MpvPlayer.targetFbo == 0 || MpvPlayer.hasPendingRedraw()) {
            newFrame = GlStateGuard.guarded {
                MpvPlayer.consumePendingRedraw()
                MpvPlayer.renderFrame(width, height)
            }
        }
        if (MpvPlayer.targetFbo == 0) return null
        return FrameRegion(MpvPlayer.targetFbo, 0, 0, MpvPlayer.targetWidth, MpvPlayer.targetHeight)
    }

    override fun opacity(state: MpvRenderState): Float = state.opacity
    override fun getRenderStateClass(): Class<MpvRenderState> = MpvRenderState::class.java

    data class MpvRenderState(
        private val x: Int,
        private val y: Int,
        private val width: Int,
        private val height: Int,
        val opacity: Float,
        private val scissor: ScreenRectangle?,
        private val bounds: ScreenRectangle?,
    ) : PictureInPictureRenderState {
        override fun scale(): Float = 1f
        override fun x0(): Int = x
        override fun y0(): Int = y
        override fun x1(): Int = x + width
        override fun y1(): Int = y + height
        override fun scissorArea(): ScreenRectangle? = scissor
        override fun bounds(): ScreenRectangle? = bounds
    }

    companion object {
        /**
         * Queues the video quad for drawing at the given rectangle.
         *
         * PictureInPictureRenderState has no pose field: x0/y0/x1/y1 must already
         * be in final GUI coordinates. MpvHud deliberately draws in physical-pixel
         * space by applying 1/guiScale to the pose, so forwarding the untransformed
         * physical rectangle made Minecraft apply guiScale a second time. The
         * result was exactly the observed 2x video / mismatched editor outline.
         */
        fun draw(
            context: GuiGraphicsExtractor,
            x: Int,
            y: Int,
            width: Int,
            height: Int,
            opacity: Float = 1f,
        ) {
            if (width <= 0 || height <= 0) return
            val scissor = context.scissorStack.peek()
            val pose = Matrix3x2f(context.pose())
            val rect = ScreenRectangle(x, y, width, height).transformMaxBounds(pose)
            val bounds = scissor?.intersection(rect) ?: rect

            context.guiRenderState.addPicturesInPictureState(
                MpvRenderState(
                    rect.left(),
                    rect.top(),
                    rect.width(),
                    rect.height(),
                    opacity.coerceIn(0f, 1f),
                    scissor,
                    bounds,
                )
            )
        }
    }
}
