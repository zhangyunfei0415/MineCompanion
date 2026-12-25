package dev.mibao.companion.neo.receiptmixins;

import dev.mibao.companion.ModMenuReceipts;
import net.minecraft.world.inventory.ResultContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Optional receipt hook for FastWorkbench client-side result slot updates. */
@Pseudo
@Mixin(targets = "dev.shadowsoffire.fastbench.net.RecipePayload$Provider", remap = false)
abstract class FastBenchRecipeMixin {
  @Inject(
      method =
          "updateLastRecipe(Lnet/minecraft/world/inventory/ResultContainer;Lnet/minecraft/world/item/crafting/RecipeHolder;Lnet/minecraft/world/item/ItemStack;)V",
      at = @At("RETURN"),
      require = 1,
      remap = false)
  private static void companion$onUpdateLastRecipe(
      ResultContainer result, RecipeHolder<?> recipe, ItemStack output, CallbackInfo ci) {
    ModMenuReceipts.onFastBenchResult(result, output);
  }
}
