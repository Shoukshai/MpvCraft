package moe.rakka.mpvcraft.render

import moe.rakka.mpvcraft.mpv.MpvBitmapSubtitlePlayer
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.navigation.ScreenRectangle
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState
import org.joml.Matrix3x2f

/** Pumps the bitmap helper and composites only its visible alpha bounds. */
internal class MpvSubtitlePipRenderer :
    MpvFrameTexture<MpvSubtitlePipRenderer.SubtitleRenderState>("mpvcraft_bitmap_subtitles", premultiplied = true) {

    override fun frame(state: SubtitleRenderState, width: Int, height: Int): FrameRegion? {
        val player = MpvBitmapSubtitlePlayer
        if (!player.active) return null
        val prepared = player.prepareForRender()
        val canvasWidth = player.renderCanvasWidth
        val canvasHeight = player.renderCanvasHeight
        val force = player.targetFbo == 0 || player.targetWidth != canvasWidth || player.targetHeight != canvasHeight
        val pending = player.hasPendingRedraw()
        if (prepared && (force || pending) && player.mayRenderNow(force)) {
            newFrame = GlStateGuard.guarded {
                val hasFrame = pending && player.consumePendingRedraw()
                (force || hasFrame) && player.renderFrame(canvasWidth, canvasHeight)
            }
        }
        if (state.pumpOnly || !player.readyForDisplay || player.targetFbo == 0) return null
        val crop = player.visibleCrop ?: return null
        val x = crop.x.coerceIn(0, player.targetWidth - 1)
        val top = crop.y.coerceIn(0, player.targetHeight - 1)
        val cropWidth = crop.width.coerceIn(1, player.targetWidth - x)
        val cropHeight = crop.height.coerceIn(1, player.targetHeight - top)
        return FrameRegion(player.targetFbo, x, player.targetHeight - top - cropHeight, cropWidth, cropHeight)
    }

    override fun getRenderStateClass(): Class<SubtitleRenderState> = SubtitleRenderState::class.java

    data class SubtitleRenderState(
        private val x: Int,
        private val y: Int,
        private val width: Int,
        private val height: Int,
        val pumpOnly: Boolean,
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
        fun draw(context: GuiGraphicsExtractor, x: Int, y: Int, width: Int, height: Int) {
            enqueue(context, x, y, width, height, pumpOnly = false)
        }

        /** Keep libmpv's subtitle helper alive while the current cue is transparent. */
        fun pump(context: GuiGraphicsExtractor) {
            enqueue(context, 0, 0, 1, 1, pumpOnly = true)
        }

        private fun enqueue(
            context: GuiGraphicsExtractor,
            x: Int,
            y: Int,
            width: Int,
            height: Int,
            pumpOnly: Boolean,
        ) {
            if (width <= 0 || height <= 0 || !MpvBitmapSubtitlePlayer.active) return
            val scissor = context.scissorStack.peek()
            val pose = Matrix3x2f(context.pose())
            val rect = ScreenRectangle(x, y, width, height).transformMaxBounds(pose)
            val bounds = scissor?.intersection(rect) ?: rect
            context.guiRenderState.addPicturesInPictureState(
                SubtitleRenderState(
                    rect.left(),
                    rect.top(),
                    rect.width(),
                    rect.height(),
                    pumpOnly,
                    scissor,
                    bounds,
                )
            )
        }
    }
}
