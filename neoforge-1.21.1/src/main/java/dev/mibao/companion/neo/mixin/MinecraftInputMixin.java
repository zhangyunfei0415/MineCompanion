package dev.mibao.companion.neo.mixin;

import dev.mibao.companion.Companion;
import dev.mibao.companion.VirtualInput;
import dev.mibao.companion.neo.input.InputControl;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Minecraft.class)
abstract class MinecraftInputMixin {
    @Inject(method = "isWindowActive()Z", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$virtualFocus(CallbackInfoReturnable<Boolean> callback) {
        if (InputControl.backgroundFocus() || VirtualInput.focused()) callback.setReturnValue(true);
    }

    @Inject(method = "setWindowActive(Z)V", at = @At("HEAD"), require = 1)
    private void minecompanion$physicalFocus(boolean focused, CallbackInfo callback) {
        Companion.onWindowFocusChanged(focused);
    }
}
