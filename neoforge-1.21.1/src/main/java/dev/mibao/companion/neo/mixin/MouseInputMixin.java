package dev.mibao.companion.neo.mixin;

import dev.mibao.companion.AgentPointer;
import dev.mibao.companion.WatchMode;
import dev.mibao.companion.neo.input.InputControl;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MouseHandler.class)
abstract class MouseInputMixin {
    @Shadow private double xpos;
    @Shadow private double ypos;

    @Inject(method = "xpos()D", at = @At("RETURN"), cancellable = true, require = 1)
    private void minecompanion$xpos(CallbackInfoReturnable<Double> callback) {
        double original = callback.getReturnValueD();
        double actual = InputControl.mouseX(original);
        if (Double.compare(actual, original) == 0) actual = AgentPointer.mouseX(original);
        if (Double.compare(actual, original) != 0) callback.setReturnValue(actual);
    }

    @Inject(method = "ypos()D", at = @At("RETURN"), cancellable = true, require = 1)
    private void minecompanion$ypos(CallbackInfoReturnable<Double> callback) {
        double original = callback.getReturnValueD();
        double actual = InputControl.mouseY(original);
        if (Double.compare(actual, original) == 0) actual = AgentPointer.mouseY(original);
        if (Double.compare(actual, original) != 0) callback.setReturnValue(actual);
    }

    @Inject(method = "isLeftPressed()Z", at = @At("RETURN"), cancellable = true, require = 1)
    private void minecompanion$isLeftPressed(CallbackInfoReturnable<Boolean> callback) {
        boolean original = callback.getReturnValueZ();
        boolean actual = AgentPointer.mouseButton(InputControl.mouseButton(original, 0), 0);
        if (actual != original) callback.setReturnValue(actual);
    }

    @Inject(method = "isRightPressed()Z", at = @At("RETURN"), cancellable = true, require = 1)
    private void minecompanion$isRightPressed(CallbackInfoReturnable<Boolean> callback) {
        boolean original = callback.getReturnValueZ();
        boolean actual = AgentPointer.mouseButton(InputControl.mouseButton(original, 1), 1);
        if (actual != original) callback.setReturnValue(actual);
    }

    @Inject(method = "isMiddlePressed()Z", at = @At("RETURN"), cancellable = true, require = 1)
    private void minecompanion$isMiddlePressed(CallbackInfoReturnable<Boolean> callback) {
        boolean original = callback.getReturnValueZ();
        boolean actual = AgentPointer.mouseButton(InputControl.mouseButton(original, 2), 2);
        if (actual != original) callback.setReturnValue(actual);
    }

    @Inject(method = "turnPlayer(D)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$watchMouse(double timeDelta, CallbackInfo callback) {
        if (InputControl.blockWorldMouse() || WatchMode.blocksWorldMouse()) callback.cancel();
    }

    @Inject(method = "onPress(JIII)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$physicalButton(long window, int button, int action, int mods,
                                              CallbackInfo callback) {
        if (InputControl.physicalMouseButton(window, action)) callback.cancel();
    }

    @Inject(method = "onScroll(JDD)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$physicalScroll(long window, double horizontal, double vertical,
                                              CallbackInfo callback) {
        if (InputControl.physicalMouse(window)) callback.cancel();
    }

    @Inject(method = "onMove(JDD)V", at = @At("HEAD"), require = 1)
    private void minecompanion$physicalMove(long window, double x, double y, CallbackInfo callback) {
        InputControl.physicalPointerMoved(window, Math.abs(x - xpos) + Math.abs(y - ypos));
    }
}
