package dev.mibao.companion;

import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;

/** Forge 1.20.1 compatibility shim mirroring {@code neoforge-1.21.1} {@code NeoItemCompat}. */
public final class NeoItemCompat {
  private NeoItemCompat() {}

  public static boolean hasTag(ItemStack stack) {
    return stack != null && !stack.isEmpty() && stack.hasTag();
  }

  public static String tagString(ItemStack stack, int maxLen) {
    if (!hasTag(stack)) return "";
    CompoundTag tag = stack.getTag();
    return tag == null ? "" : Rules.clean(tag.toString(), maxLen);
  }

  public static boolean isSameItemSameTags(ItemStack a, ItemStack b) {
    return ItemStack.isSameItemSameTags(a, b);
  }

  public static CompoundTag blockEntityTag(BlockEntity be) {
    return be == null ? null : be.saveWithoutMetadata();
  }

  public static double blockReach() {
    var mc = Minecraft.getInstance();
    if (mc != null && mc.player != null) {
      return mc.player.getBlockReach();
    }
    if (mc != null && mc.gameMode != null) {
      return mc.gameMode.getPickRange();
    }
    return 4.5;
  }
}
