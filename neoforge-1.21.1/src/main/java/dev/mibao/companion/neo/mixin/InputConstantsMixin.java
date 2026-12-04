package dev.mibao.companion.neo.mixin;

import dev.mibao.companion.VirtualInput;
import dev.mibao.companion.neo.input.InputControl;
import com.mojang.blaze3d.platform.InputConstants;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(InputConstants.class)
abstract class InputConstantsMixin {
    @Inject(method = "isKeyDown(JI)Z", at = @At("HEAD"), cancellable = true, require = 1)
    private static void minecompanion$virtualKey(long window, int key, CallbackInfoReturnable<Boolean> callback) {
        if (VirtualInput.passthrough(window)) return;
        int state = VirtualInput.keyState(window, key);
        if (state < 0 && !VirtualInput.modifierKey(key)) state = InputControl.keyState(window, key);
        if (state >= 0) callback.setReturnValue(state != 0);
    }
}
