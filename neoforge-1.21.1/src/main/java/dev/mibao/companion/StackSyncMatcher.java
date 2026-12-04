package dev.mibao.companion;

import java.util.*;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.world.item.ItemStack;

/**
 * Sync-stable ItemStack comparator that compares native 1.21.1 components strictly when identical
 * and strips only explicitly allowlisted volatile energy/progress counters and normalises numeric
 * fluid/chemical amounts during whole-inventory / whole-menu snapshot verification. The identity
 * of a stored substance (which fluid / chemical / gas) is never discarded.
 */
public final class StackSyncMatcher {
  /** Components whose whole payload is a pure energy counter and may be dropped. */
  private static final Set<String> VOLATILE_COMPONENT_IDS =
      Set.of(
          "ae2:stored_energy",
          "mekanism:energy",
          "powah:energy",
          "thermal:energy",
          "industrialforegoing:energy",
          "enderio:energy",
          "fluxnetworks:energy",
          "justdirethings:forge_energy");

  /**
   * Components that carry a stored substance (fluid / chemical / gas ...). Their identity keys
   * (ids, tank layout) are always compared; only numeric {@code amount} fields are normalised.
   */
  private static final Set<String> SUBSTANCE_COMPONENT_IDS =
      Set.of(
          "mekanism:fluids",
          "mekanism:chemicals",
          "mekanism:gases",
          "mekanism:infuse_types",
          "mekanism:pigments",
          "mekanism:slurries");

  /** custom_data keys holding a substance: identity kept, numeric amounts dropped. */
  private static final Set<String> SUBSTANCE_CUSTOM_KEYS =
      Set.of(
          "Fluid",
          "FluidName",
          "Gas",
          "GasName",
          "Tank",
          "Tanks",
          "FluidTanks",
          "GasTanks",
          "InfusionTanks",
          "PigmentTanks",
          "SlurryTanks");

  private StackSyncMatcher() {}

  /** True when the whole component may be ignored (pure energy counter). */
  public static boolean isVolatileComponentKey(String componentKey) {
    if (componentKey == null || componentKey.isEmpty()) return false;
    return VOLATILE_COMPONENT_IDS.contains(stripBang(componentKey));
  }

  /** True when the component carries substance identity that must be preserved when comparing. */
  public static boolean isSubstanceComponentKey(String componentKey) {
    if (componentKey == null || componentKey.isEmpty()) return false;
    return SUBSTANCE_COMPONENT_IDS.contains(stripBang(componentKey));
  }

  private static String stripBang(String key) {
    return key.startsWith("!") ? key.substring(1) : key;
  }

  /**
   * True when {@code applied} (what the client now holds) reproduces {@code packet} (what the
   * server sent): same item, same components and same count. Used to decide whether a container
   * packet was actually applied before a receipt is recorded.
   */
  public static boolean appliedMatches(ItemStack applied, ItemStack packet) {
    boolean ae = applied == null || applied.isEmpty();
    boolean pe = packet == null || packet.isEmpty();
    if (ae || pe) return ae && pe;
    return ItemStack.isSameItemSameComponents(applied, packet)
        && applied.getCount() == packet.getCount();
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

  /** Package-visible for tests: normalises an encoded component patch for sync comparison. */
  static CompoundTag stripVolatileComponents(CompoundTag patch) {
    if (patch == null || patch.isEmpty()) return null;
    CompoundTag out = new CompoundTag();
    for (String key : patch.getAllKeys()) {
      if (isVolatileComponentKey(key)) continue;
      Tag value = patch.get(key);
      if (isSubstanceComponentKey(key)) {
        // Keep substance identity (ids / tank layout); drop only the quantities.
        Tag norm = value == null ? null : normalizeSubstance(value);
        out.put(key, norm == null ? new CompoundTag() : norm);
      } else if ("minecraft:custom_data".equals(key) && value instanceof CompoundTag custom) {
        CompoundTag cleanCustom = stripVolatile(custom, "");
        if (cleanCustom != null && !cleanCustom.isEmpty()) out.put(key, cleanCustom);
      } else if (value != null) {
        out.put(key, value.copy());
      }
    }
    return out.isEmpty() ? null : out;
  }

  /**
   * Copies a substance tag, removing numeric quantities (any key whose name contains "amount") so
   * that fill-level changes are tolerated while the fluid/chemical ids, tank count and structure
   * still have to match. Returns null for a bare numeric value.
   */
  private static Tag normalizeSubstance(Tag src) {
    if (src instanceof NumericTag) return null;
    if (src instanceof CompoundTag compound) {
      CompoundTag out = new CompoundTag();
      for (String key : compound.getAllKeys()) {
        Tag child = compound.get(key);
        if (child == null) continue;
        if (child instanceof NumericTag && key.toLowerCase(Locale.ROOT).contains("amount")) continue;
        out.put(key, child.copy());
        if (child instanceof CompoundTag || child instanceof ListTag) {
          Tag norm = normalizeSubstance(child);
          if (norm != null) out.put(key, norm);
        }
      }
      return out;
    }
    if (src instanceof ListTag list) {
      ListTag out = new ListTag();
      for (Tag element : list) {
        if (element instanceof CompoundTag || element instanceof ListTag) {
          Tag norm = normalizeSubstance(element);
          out.add(norm == null ? element.copy() : norm);
        } else {
          out.add(element.copy());
        }
      }
      return out;
    }
    return src.copy();
  }

  private static CompoundTag stripVolatile(CompoundTag src, String parentKey) {
    if (src == null || src.isEmpty()) return null;
    CompoundTag out = new CompoundTag();
    for (String key : src.getAllKeys()) {
      Tag value = src.get(key);
      if (VolatileTagPolicy.isVolatileKey(parentKey, key)) {
        // A volatile-looking key may still carry which substance is stored: keep identity.
        if (value != null && SUBSTANCE_CUSTOM_KEYS.contains(key) && !(value instanceof NumericTag)) {
          Tag norm = normalizeSubstance(value);
          if (norm != null) out.put(key, norm);
        }
        continue;
      }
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
