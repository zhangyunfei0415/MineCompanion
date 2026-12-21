package dev.mibao.companion.neo.receiptmixins;

import dev.mibao.companion.ModMenuReceipts;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Optional post-handler receipt hook for Sophisticated Core 1.21.1 container sync payloads. */
@Pseudo
@Mixin(
    targets = {
      "net.p3pp3rf1y.sophisticatedcore.network.SyncContainerStacksPayload",
      "net.p3pp3rf1y.sophisticatedcore.network.SyncSlotStackPayload"
    },
    remap = false)
abstract class SophisticatedContainerMixin {
  @Inject(method = "handlePayload", at = @At("HEAD"), require = 1, remap = false)
  private static void companion$beforeHandlePayload(
      @Coerce Object payload, IPayloadContext context, CallbackInfo ci) {
    ModMenuReceipts.beforeHandle(payload, context);
  }

  @Inject(method = "handlePayload", at = @At("RETURN"), require = 1, remap = false)
  private static void companion$onHandlePayload(
      @Coerce Object payload, IPayloadContext context, CallbackInfo ci) {
    ModMenuReceipts.received(payload, context);
  }
}
