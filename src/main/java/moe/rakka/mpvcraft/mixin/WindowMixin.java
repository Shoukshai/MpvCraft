package moe.rakka.mpvcraft.mixin;

import com.mojang.blaze3d.platform.Window;
import moe.rakka.mpvcraft.render.PlaybackGl;
import org.lwjgl.sdl.SDL_Event;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Window.class)
abstract class WindowMixin {
    @Inject(method = "handleEvent(Lorg/lwjgl/sdl/SDL_Event;)V", at = @At("HEAD"), cancellable = true)
    private void mpvcraft$ignorePlaybackWindow(SDL_Event event, CallbackInfo ci) {
        if (PlaybackGl.ownsWindowEvent(event)) ci.cancel();
    }
}
