package dev.mibao.companion;

import java.lang.reflect.Field;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.SlotItemHandler;
import net.neoforged.neoforge.items.wrapper.CombinedInvWrapper;
import net.neoforged.neoforge.items.wrapper.InvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerArmorInvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerMainInvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerOffhandInvWrapper;
import net.neoforged.neoforge.items.wrapper.RangedWrapper;

/**
 * Identifies player inventory slots across vanilla containers and NeoForge {@link SlotItemHandler}
 * wrappers (e.g. Ex Machinis {@code InvWrapper}, {@code PlayerMainInvWrapper}, {@code
 * PlayerInvWrapper}).
 */
public final class PlayerSlots {
  private static final int MAX_WRAPPER_DEPTH = 4;
  private static final Field RANGED_COMPOSE = fieldOrNull(RangedWrapper.class, "compose");
  private static final Field RANGED_MIN_SLOT = fieldOrNull(RangedWrapper.class, "minSlot");
  private static final Field COMBINED_HANDLERS =
      fieldOrNull(CombinedInvWrapper.class, "itemHandler");

  private PlayerSlots() {}

  private static Field fieldOrNull(Class<?> owner, String name) {
    try {
      Field f = owner.getDeclaredField(name);
      f.setAccessible(true);
      return f;
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  public static boolean isPlayer(Slot slot, Inventory playerInv) {
    if (slot == null) return false;
    if (isPlayerContainer(slot.container, playerInv)) return true;
    if (slot instanceof SlotItemHandler sih) {
      return isPlayerItemHandler(sih.getItemHandler(), playerInv, 0);
    }
    return false;
  }

  static boolean isPlayerContainer(Container container, Inventory playerInv) {
    if (container == null) return false;
    if (playerInv != null && container == playerInv) return true;
    if (container instanceof Inventory inv) {
      return playerInv == null || inv == playerInv || inv.player == playerInv.player;
    }
    return false;
  }

  public static boolean isPlayerItemHandler(IItemHandler handler, Inventory playerInv, int depth) {
    if (handler == null || depth > MAX_WRAPPER_DEPTH) return false;
    if (handler instanceof InvWrapper iw) {
      return isPlayerContainer(iw.getInv(), playerInv);
    }
    if (handler instanceof PlayerMainInvWrapper pmw) {
      return isPlayerContainer(pmw.getInventoryPlayer(), playerInv);
    }
    if (handler instanceof PlayerArmorInvWrapper paw) {
      return isPlayerContainer(paw.getInventoryPlayer(), playerInv);
    }
    if (handler instanceof RangedWrapper rw) {
      if (RANGED_COMPOSE == null) return false;
      try {
        Object inner = RANGED_COMPOSE.get(rw);
        return inner instanceof IItemHandler ih
            && isPlayerItemHandler(ih, playerInv, depth + 1);
      } catch (IllegalAccessException | RuntimeException e) {
        return false;
      }
    }
    if (handler instanceof CombinedInvWrapper ciw) {
      if (COMBINED_HANDLERS == null) return false;
      try {
        Object raw = COMBINED_HANDLERS.get(ciw);
        if (!(raw instanceof IItemHandler[] children) || children.length == 0) return false;
        for (IItemHandler child : children) {
          if (!isPlayerItemHandler(child, playerInv, depth + 1)) return false;
        }
        return true;
      } catch (IllegalAccessException | RuntimeException e) {
        return false;
      }
    }
    return false;
  }

  public static int slotIndex(Slot slot, Inventory playerInv) {
    if (!isPlayer(slot, playerInv)) return -1;
    int idx = slot.getContainerSlot();
    if (slot instanceof SlotItemHandler sih && sih.getItemHandler() instanceof RangedWrapper rw) {
      int min = rangedMinSlot(rw);
      if (min > 0) idx += min;
    }
    return idx;
  }

  public static boolean isPlayerMainOrHotbar(Slot slot, Inventory playerInv) {
    if (!isPlayer(slot, playerInv)) return false;
    if (slot instanceof SlotItemHandler sih) {
      IItemHandler h = sih.getItemHandler();
      if (h instanceof PlayerArmorInvWrapper || h instanceof PlayerOffhandInvWrapper) {
        return false;
      }
    }
    int idx = slotIndex(slot, playerInv);
    return idx >= 0 && idx < 36;
  }

  private static int rangedMinSlot(RangedWrapper rw) {
    if (RANGED_MIN_SLOT == null) return 0;
    try {
      return RANGED_MIN_SLOT.getInt(rw);
    } catch (IllegalAccessException | RuntimeException e) {
      return 0;
    }
  }
}
