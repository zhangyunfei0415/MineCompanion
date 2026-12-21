package dev.mibao.companion.neo.mixin;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import dev.mibao.companion.VirtualInput;
import dev.mibao.companion.neo.input.InputControl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(InputConstants.class)
abstract class InputConstantsMixin {
    @Inject(method = "isKeyDown(Lcom/mojang/blaze3d/platform/Window;I)Z", at = @At("HEAD"), cancellable = true, require = 1)
    private static void minecompanion$virtualKey(Window window, int key, CallbackInfoReturnable<Boolean> callback) {
        long handle = window.handle();
        if (VirtualInput.passthrough(handle)) return;
        int state = VirtualInput.keyState(handle, key);
        if (state < 0 && !VirtualInput.modifierKey(key)) state = InputControl.keyState(handle, key);
        if (state >= 0) callback.setReturnValue(state != 0);
    }
}
