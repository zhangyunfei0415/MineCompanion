package dev.mibao.companion.neo.mixin;

import com.mojang.blaze3d.platform.Window;
import dev.mibao.companion.Companion;
import dev.mibao.companion.VirtualInput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Window.class)
abstract class MinecraftInputMixin {
    @Inject(method = "onFocus(JZ)V", at = @At("HEAD"), require = 1)
    private void minecompanion$physicalFocus(long window, boolean focused, CallbackInfo callback) {
        VirtualInput.focusHookSeen = true;
        Companion.onWindowFocusChanged(focused);
    }
}
