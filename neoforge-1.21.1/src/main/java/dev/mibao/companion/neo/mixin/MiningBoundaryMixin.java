package dev.mibao.companion.neo.mixin;

import dev.mibao.companion.MiningExpedition;
import dev.mibao.companion.neo.input.InputControl;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MultiPlayerGameMode.class)
abstract class MiningBoundaryMixin {
    @Inject(method = "startDestroyBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;)Z", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$startDestroyBlock(BlockPos pos, Direction direction, CallbackInfoReturnable<Boolean> callback) {
        if (!InputControl.permitBreak(pos) || !MiningExpedition.permitBreak(pos)) callback.setReturnValue(false);
    }

    @Inject(method = "continueDestroyBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;)Z", at = @At("HEAD"), cancellable = true, require = 1)
    private void minecompanion$continueDestroyBlock(BlockPos pos, Direction direction, CallbackInfoReturnable<Boolean> callback) {
        if (!InputControl.permitBreak(pos) || !MiningExpedition.permitBreak(pos)) callback.setReturnValue(false);
    }
}
