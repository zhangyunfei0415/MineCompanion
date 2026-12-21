package dev.mibao.companion.neo.mixin;

import dev.mibao.companion.AgentPointer;
import dev.mibao.companion.WatchMode;
import dev.mibao.companion.neo.input.InputControl;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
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
        if (InputControl.hasPointerOverride()) {
            callback.setReturnValue(InputControl.mouseX(original));
        } else if (AgentPointer.hasPointerOverride()) {
            callback.setReturnValue(AgentPointer.mouseX(original));
        }
    }

    @Inject(method = "ypos()D", at = @At("RETURN"), cancellable = true, require = 1)
    private void minecompanion$ypos(CallbackInfoReturnable<Double> callback) {
        double original = callback.getReturnValueD();
        if (InputControl.hasPointerOverride()) {
            callback.setReturnValue(InputControl.mouseY(original));
        } else if (AgentPointer.hasPointerOverride()) {
            callback.setReturnValue(AgentPointer.mouseY(original));
        }
    }

    @Inject(method = "isLeftPressed()Z", at = @At("RETURN"), cancellable = true, require = 1)
    private void minecompanion$isLeftPressed(CallbackInfoReturnable<Boolean> callback) {
        int inputState = InputControl.pointerButtonState(0);
        if (inputState >= 0) {
            callback.setReturnValue(inputState == 1);
            return;
        }
        int agentState = AgentPointer.pointerButtonState(0);
        if (agentState >= 0) callback.setReturnValue(agentState == 1);
    }

    @Inject(method = "isRightPressed()Z", at = @At("RETURN"), cancellable = true, require = 1)
    private void minecompanion$isRightPressed(CallbackInfoReturnable<Boolean> callback) {
        int inputState = InputControl.pointerButtonState(1);
        if (inputState >= 0) {
            callback.setReturnValue(inputState == 1);
            return;
        }
        int agentState = AgentPointer.pointerButtonState(1);
        if (agentState >= 0) callback.setReturnValue(agentState == 1);
    }

    @Inject(method = "isMiddlePressed()Z", at = @At("RETURN"), cancellable = true, require = 1)
    private void minecompanion$isMiddlePressed(CallbackInfoReturnable<Boolean> callback) {
        int inputState = InputControl.pointerButtonState(2);
        if (inputState >= 0) {
            callback.setReturnValue(inputState == 1);
            return;
        }
        int agentState = AgentPointer.pointerButtonState(2);
        if (agentState >= 0) callback.setReturnValue(agentState == 1);
    }

    @Inject(method = "turnPlayer(D)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$watchMouse(double timeDelta, CallbackInfo callback) {
        if (InputControl.blockWorldMouse() || WatchMode.blocksWorldMouse()) callback.cancel();
    }

    @Inject(method = "onButton(JLnet/minecraft/client/input/MouseButtonInfo;I)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$physicalButton(long window, MouseButtonInfo buttonInfo, int action,
                                              CallbackInfo callback) {
        if (WatchMode.beforePhysicalMouse(window, buttonInfo.button(), action)) callback.cancel();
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
