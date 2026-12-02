package dev.mibao.companion;

import java.util.*;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.world.item.ItemStack;

/**
 * Sync-stable ItemStack comparator that compares native 1.21.1 components strictly when identical
 * and strips only explicitly allowlisted volatile energy/fluid/chemical/progress components during
 * whole-inventory / whole-menu snapshot verification.
 */
public final class StackSyncMatcher {
  private static final Set<String> VOLATILE_COMPONENT_IDS =
      Set.of(
          "ae2:stored_energy",
          "mekanism:energy",
          "mekanism:fluids",
          "mekanism:chemicals",
          "mekanism:gases",
          "mekanism:infuse_types",
          "mekanism:pigments",
          "mekanism:slurries",
          "powah:energy",
          "thermal:energy",
          "industrialforegoing:energy",
          "enderio:energy",
          "fluxnetworks:energy",
          "justdirethings:forge_energy");

  private StackSyncMatcher() {}

  public static boolean isVolatileComponentKey(String componentKey) {
    if (componentKey == null || componentKey.isEmpty()) return false;
    String id = componentKey.startsWith("!") ? componentKey.substring(1) : componentKey;
    return VOLATILE_COMPONENT_IDS.contains(id);
  }

  public static boolean syncStable(ItemStack a, ItemStack b) {
    return syncStable(a, b, NeoItemCompat.liveRegistryAccess().orElse(null));
  }

  public static boolean syncStable(ItemStack a, ItemStack b, HolderLookup.Provider registries) {
    if (a == null || b == null) return (a == null || a.isEmpty()) && (b == null || b.isEmpty());
    if (a.isEmpty() && b.isEmpty()) return true;
    if (a.isEmpty() || b.isEmpty()) return false;
    if (a.getItem() != b.getItem() || a.getCount() != b.getCount()) return false;
    if (ItemStack.isSameItemSameComponents(a, b)) return true;
    Optional<CompoundTag> pa = NeoItemCompat.encodePatchStrict(a, registries);
    Optional<CompoundTag> pb = NeoItemCompat.encodePatchStrict(b, registries);
    if (pa.isEmpty() || pb.isEmpty()) return false;
    CompoundTag ta = stripVolatileComponents(pa.get());
    CompoundTag tb = stripVolatileComponents(pb.get());
    return Objects.equals(ta, tb);
  }

  public static boolean isVolatileOnlyMismatch(ItemStack a, ItemStack b) {
    return isVolatileOnlyMismatch(a, b, NeoItemCompat.liveRegistryAccess().orElse(null));
  }

  public static boolean isVolatileOnlyMismatch(
      ItemStack a, ItemStack b, HolderLookup.Provider registries) {
    return a != null && b != null && !a.isEmpty() && !b.isEmpty()
        && !ItemStack.isSameItemSameComponents(a, b)
        && syncStable(a, b, registries);
  }

  public static String itemId(ItemStack stack) {
    if (stack == null || stack.isEmpty()) return "empty";
    return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
  }

  public static String describeDiff(ItemStack server, ItemStack client) {
    boolean se = server == null || server.isEmpty();
    boolean ce = client == null || client.isEmpty();
    if (se && ce) return "matched";
    if (se) return "empty!=" + itemId(client) + "x" + client.getCount();
    if (ce) return itemId(server) + "x" + server.getCount() + "!=empty";
    if (isVolatileOnlyMismatch(server, client)) return itemId(client) + "[volatile_nbt]";
    if (server.getItem() != client.getItem())
      return itemId(server) + "!=" + itemId(client);
    if (server.getCount() != client.getCount())
      return itemId(server) + "(" + server.getCount() + "!=" + client.getCount() + ")";
    return itemId(client) + "[nbt_diff]";
  }

  private static CompoundTag stripVolatileComponents(CompoundTag patch) {
    if (patch == null || patch.isEmpty()) return null;
    CompoundTag out = new CompoundTag();
    for (String key : patch.getAllKeys()) {
      if (isVolatileComponentKey(key)) continue;
      Tag value = patch.get(key);
      if ("minecraft:custom_data".equals(key) && value instanceof CompoundTag custom) {
        CompoundTag cleanCustom = stripVolatile(custom, "");
        if (cleanCustom != null && !cleanCustom.isEmpty()) out.put(key, cleanCustom);
      } else if (value != null) {
        out.put(key, value.copy());
      }
    }
    return out.isEmpty() ? null : out;
  }

  private static CompoundTag stripVolatile(CompoundTag src, String parentKey) {
    if (src == null || src.isEmpty()) return null;
    CompoundTag out = new CompoundTag();
    for (String key : src.getAllKeys()) {
      if (VolatileTagPolicy.isVolatileKey(parentKey, key)) continue;
      Tag value = src.get(key);
      if (value instanceof CompoundTag child) {
        CompoundTag cleanChild = stripVolatile(child, key);
        if (cleanChild != null && !cleanChild.isEmpty()) out.put(key, cleanChild);
        else if (!("BlockEntityTag".equals(key)
            || "mekData".equals(key)
            || "EntityTag".equals(key)
            || "ForgeCaps".equals(key))) {
          out.put(key, new CompoundTag());
        }
      } else if (value != null) {
        out.put(key, value.copy());
      }
    }
    return out.isEmpty() ? null : out;
  }
}
