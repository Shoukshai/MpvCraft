package moe.rakka.mpvcraft.hud

import moe.rakka.mpvcraft.mpv.MpvPlayer
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.network.chat.Component
import net.minecraft.util.Util

internal object MpvLoadingBar {
    val visible: Boolean
        get() = MpvPlayer.opening || (MpvPlayer.hasFile && MpvPlayer.pausedForCache)

    fun draw(g: GuiGraphicsExtractor, x: Int, y: Int, width: Int, physicalPixels: Boolean = false) {
        if (width < 24) return
        val percent = MpvPlayer.cachePercent.takeIf { MpvPlayer.pausedForCache }
        val label = when {
            percent != null -> Component.translatable("hud.mpvcraft.buffering_percent", percent)
            MpvPlayer.pausedForCache -> Component.translatable("hud.mpvcraft.buffering")
            else -> Component.translatable("hud.mpvcraft.opening")
        }.string
        val margin = 5
        val trackX = x + margin
        val trackY = y + 15
        val trackWidth = width - 2 * margin
        g.fill(x, y, x + width, y + 22, 0xE6121922.toInt())
        MpvUi.draw(g, MpvUi.clip(label, trackWidth, size = 9), trackX, y + 2, -1,
            size = 9, physicalPixels = physicalPixels)
        g.fill(trackX, trackY, trackX + trackWidth, trackY + 3, 0xFF344651.toInt())
        val fillWidth = percent?.let { trackWidth * it / 100 } ?: (trackWidth / 4).coerceAtLeast(1)
        val start = if (percent != null) 0 else {
            val phase = Util.getMillis() % 1600
            ((trackWidth - fillWidth) * minOf(phase, 1600 - phase) / 800).toInt()
        }
        if (fillWidth > 0) {
            g.fill(trackX + start, trackY, trackX + start + fillWidth, trackY + 3, 0xFF2DA8F4.toInt())
        }
    }
}
