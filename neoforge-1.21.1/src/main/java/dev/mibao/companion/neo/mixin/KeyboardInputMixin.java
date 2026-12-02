package dev.mibao.companion.neo.mixin;

import dev.mibao.companion.WatchMode;
import dev.mibao.companion.neo.input.InputControl;
import net.minecraft.client.KeyboardHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = KeyboardHandler.class, priority = 1200)
abstract class KeyboardInputMixin {
    @Inject(method = "keyPress(JIIII)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$physicalKey(long window, int key, int scan, int action, int mods,
                                           CallbackInfo callback) {
        if (InputControl.keyboard(window, key, scan, action)
                || WatchMode.key(window, key, scan, action, mods)) {
            callback.cancel();
        }
    }

    @Inject(method = "charTyped(JII)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$localText(long window, int codePoint, int mods, CallbackInfo callback) {
        if (InputControl.character(window, codePoint)
                || WatchMode.character(window, codePoint, mods)) {
            callback.cancel();
        }
    }
}
