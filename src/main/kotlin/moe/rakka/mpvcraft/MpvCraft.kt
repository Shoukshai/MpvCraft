package moe.rakka.mpvcraft

import moe.rakka.mpvcraft.command.MpvCommand
import moe.rakka.mpvcraft.config.MpvConfig
import moe.rakka.mpvcraft.hud.MpvHud
import moe.rakka.mpvcraft.hud.MpvUi
import moe.rakka.mpvcraft.input.MpvKeyMappings
import moe.rakka.mpvcraft.mpv.MpvBitmapSubtitlePlayer
import moe.rakka.mpvcraft.mpv.MpvPlayer
import moe.rakka.mpvcraft.mpv.MpvPlaylist
import moe.rakka.mpvcraft.render.PlaybackGl
import moe.rakka.mpvcraft.render.MpvPipRenderer
import moe.rakka.mpvcraft.render.MpvSubtitlePipRenderer
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements
import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
import net.minecraft.resources.Identifier.fromNamespaceAndPath
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.Logger

object MpvCraft : ClientModInitializer {

    const val MOD_ID = "mpvcraft"

    val logger: Logger = LogManager.getLogger("MpvCraft")

    @JvmStatic
    val mc: Minecraft = Minecraft.getInstance()

    lateinit var config: MpvConfig
        private set

    private val HUD_LAYER: Identifier = fromNamespaceAndPath(MOD_ID, "video")

    override fun onInitializeClient() {
        config = MpvConfig.load()
        MpvPlayer.flipY = config.flipY
        MpvPlayer.hwdec = config.hwdec

        PictureInPictureRendererRegistry.register {
            MpvPipRenderer()
        }
        PictureInPictureRendererRegistry.register {
            MpvSubtitlePipRenderer()
        }

        HudElementRegistry.attachElementBefore(VanillaHudElements.SLEEP, HUD_LAYER, MpvHud::render)

        MpvPlaylist.initializeFromConfig()
        MpvCommand.register()
        MpvKeyMappings.register()
        ClientTickEvents.END_CLIENT_TICK.register {
            MpvCommand.tick()
            MpvPlaylist.tick()
        }

        // The player creates its libmpv render context on first playback.

        ClientLifecycleEvents.CLIENT_STOPPING.register {
            config.save()
            MpvUi.clearCache()
            try {
                if (MpvPlayer.available) {
                    PlaybackGl.withContext {
                        MpvPlayer.shutdown()
                        MpvBitmapSubtitlePlayer.shutdown()
                    }
                }
            } finally {
                PlaybackGl.close()
            }
        }

        logger.info("MpvCraft ready. Use /mpv to open the control menu.")
    }
}
