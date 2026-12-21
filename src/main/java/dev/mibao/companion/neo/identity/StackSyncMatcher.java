package dev.mibao.companion.neo.identity;

import net.minecraft.core.HolderLookup;
import net.minecraft.world.item.ItemStack;

public final class StackSyncMatcher {
  private StackSyncMatcher() {}

  /** For comparing synchronized snapshots only. Count remains part of the comparison. */
  public static boolean syncStable(ItemStack a, ItemStack b, HolderLookup.Provider registries) {
    boolean aEmpty = a == null || a.isEmpty();
    boolean bEmpty = b == null || b.isEmpty();
    if (aEmpty || bEmpty) return aEmpty && bEmpty;
    if (a.getItem() != b.getItem() || a.getCount() != b.getCount()) return false;
    var left = ItemIdentity.encodedPatch(a, registries, false);
    var right = ItemIdentity.encodedPatch(b, registries, false);
    return left.isPresent() && right.isPresent()
        && VolatileComponentPolicy.normalize(left.get())
            .equals(VolatileComponentPolicy.normalize(right.get()));
  }
}
