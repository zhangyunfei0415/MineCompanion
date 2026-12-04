package dev.mibao.companion.neo.mixin;

import dev.mibao.companion.Companion;
import dev.mibao.companion.VirtualInput;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftInputMixin {
    @Inject(method = "setWindowActive(Z)V", at = @At("HEAD"), require = 1)
    private void minecompanion$physicalFocus(boolean focused, CallbackInfo callback) {
        VirtualInput.focusHookSeen = true;
        Companion.onWindowFocusChanged(focused);
    }
}
