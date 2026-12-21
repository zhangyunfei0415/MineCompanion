package dev.mibao.companion.neo.mixin;

import dev.mibao.companion.WatchMode;
import dev.mibao.companion.neo.input.InputControl;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = KeyboardHandler.class, priority = 1200)
abstract class KeyboardInputMixin {
    @Inject(method = "keyPress(JILnet/minecraft/client/input/KeyEvent;)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$physicalKey(long window, int action, KeyEvent event,
                                           CallbackInfo callback) {
        if (WatchMode.physicalKey(window, event.key(), event.scancode(), action, event.modifiers())) {
            callback.cancel();
        }
    }

    @Inject(method = "charTyped(JLnet/minecraft/client/input/CharacterEvent;)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$localText(long window, CharacterEvent event, CallbackInfo callback) {
        if (WatchMode.character(window, event.codepoint(), 0)
                || InputControl.character(window, event.codepoint())) {
            callback.cancel();
        }
    }
}
