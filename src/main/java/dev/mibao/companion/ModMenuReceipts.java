package dev.mibao.companion;

import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;

/** Passive post-handler hook for source-reviewed Sophisticated Core S2C messages. */
public final class ModMenuReceipts {
  private static final String SOPHISTICATED_STACKS_PAYLOAD =
      "net.p3pp3rf1y.sophisticatedcore.network.SyncContainerStacksPayload";
  private static final String SOPHISTICATED_SLOT_PAYLOAD =
      "net.p3pp3rf1y.sophisticatedcore.network.SyncSlotStackPayload";
  private static final String SOPHISTICATED_STACKS_MESSAGE =
      "net.p3pp3rf1y.sophisticatedcore.network.SyncContainerStacksMessage";
  private static final String SOPHISTICATED_SLOT_MESSAGE =
      "net.p3pp3rf1y.sophisticatedcore.network.SyncSlotStackMessage";

  private record PreHandle(
      Object payload,
      AbstractContainerMenu menu,
      int containerId,
      int stateId,
      int slot,
      ItemStack preSlotRef,
      ItemStack preSlotCopy) {}

  private static final ThreadLocal<PreHandle> PENDING_PRE = new ThreadLocal<>();

  public static boolean isFastBenchNoOpResultSlot(String slotClassName, boolean isResultSlot) {
    return isResultSlot
        && "dev.shadowsoffire.fastbench.util.CraftResultSlotExt".equals(slotClassName);
  }

  public static boolean isFastBenchNoOpResultSlot(net.minecraft.world.inventory.Slot slot) {
    return slot != null
        && isFastBenchNoOpResultSlot(
            slot.getClass().getName(),
            slot instanceof net.minecraft.world.inventory.ResultSlot);
  }

  public static void onFastBenchResult(
      net.minecraft.world.inventory.ResultContainer result, ItemStack output) {
    if (result == null) return;
    try {
      var mc = Minecraft.getInstance();
      if (mc == null
          || !mc.isSameThread()
          || mc.player == null
          || mc.level == null
          || mc.getConnection() == null) return;
      var menu = mc.player.containerMenu;
      if (menu == null) return;
      ItemStack copy = output == null ? ItemStack.EMPTY : output.copy();
      for (int i = 0; i < menu.slots.size(); i++) {
        var slot = menu.getSlot(i);
        if (slot.container == result
            && slot instanceof net.minecraft.world.inventory.ResultSlot
            && StackSyncMatcher.appliedMatches(slot.getItem(), copy)) {
          MenuContext.slot(menu.containerId, menu.getStateId(), i, copy);
        }
      }
    } catch (RuntimeException | LinkageError ignored) {
      /* Optional mod receipt stays conservative on unexpected versions. */
    }
  }

  public static boolean isSophisticatedMenuClass(Class<?> cls) {
    for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
      if (c.getName().equals("net.p3pp3rf1y.sophisticatedcore.common.gui.StorageContainerMenuBase")) {
        return true;
      }
    }
    return false;
  }
  public static boolean supported() {
    var mc = Minecraft.getInstance();
    if (mc.player == null) return false;
    if (mc.player
        .containerMenu
        .getClass()
        .getName()
        .equals("com.robertx22.mine_and_slash.capability.player.container.BackpackMenu"))
      return true;
    return sophisticatedMenu(mc.player.containerMenu);
  }

  private static boolean sophisticatedMenu(net.minecraft.world.inventory.AbstractContainerMenu menu) {
    for (Class<?> c = menu.getClass(); c != null; c = c.getSuperclass())
      if (c.getName().equals("net.p3pp3rf1y.sophisticatedcore.common.gui.StorageContainerMenuBase"))
        return true;
    return false;
  }

  private static Object field(Object message, String name) throws ReflectiveOperationException {
    var f = message.getClass().getDeclaredField(name);
    f.setAccessible(true);
    return f.get(message);
  }

  @SuppressWarnings("unchecked")
  public static void received(Object message) {
    try {
      var mc = Minecraft.getInstance();
      if (!mc.isSameThread() || mc.player == null || mc.level == null || mc.getConnection() == null) return;
      String type = message.getClass().getName();
      if (type.startsWith("com.robertx22.mine_and_slash.vanilla_mc.packets.backpack.SetBackpack")) {
        int id = (Integer) field(message, "containerId"),
            state = (Integer) field(message, "stateId");
        if (mc.player.containerMenu.containerId != id) return;
        if (type.endsWith("ContentPacket")) {
          var values =
              ((List<ItemStack>) field(message, "items")).stream().map(ItemStack::copy).toList();
          if (values.size() != mc.player.containerMenu.slots.size()) return;
          var cursor = ((ItemStack) field(message, "carriedItem")).copy();
          MenuContext.content(id, state, values, cursor);
          PlayerEvidence.content(id, values);
          PlayerEvidence.cursor(cursor);
        } else {
          int slot = (Integer) field(message, "slot");
          var value = ((ItemStack) field(message, "itemStack")).copy();
          MenuContext.slot(id, state, slot, value);
          PlayerEvidence.slot(id, slot, value);
        }
        return;
      }
      int id = (Integer) field(message, "windowId"), state = (Integer) field(message, "stateId");
      var menu = mc.player.containerMenu;
      if (id != menu.containerId || menu.getStateId() != state || !sophisticatedMenu(menu)) return;
      if (type.equals("net.p3pp3rf1y.sophisticatedcore.network.SyncContainerStacksMessage")) {
        var values =
            ((List<ItemStack>) field(message, "itemStacks")).stream().map(ItemStack::copy).toList();
        var cursor = ((ItemStack) field(message, "carriedStack")).copy();
        if (values.size() < menu.slots.size() || values.size() > 1024) return;
        var visible = values.subList(0, menu.slots.size());
        if (!ItemStack.matches(menu.getCarried(), cursor)) return;
        for (int i = 0; i < visible.size(); i++)
          if (!ItemStack.matches(menu.getSlot(i).getItem(), visible.get(i))) return;
        MenuContext.content(id, state, visible, cursor);
        PlayerEvidence.content(id, visible);
        PlayerEvidence.cursor(cursor);
      } else if (type.equals("net.p3pp3rf1y.sophisticatedcore.network.SyncSlotStackMessage")) {
        int slot = (Integer) field(message, "slotNumber");
        var stack = ((ItemStack) field(message, "stack")).copy();
        if (slot < 0 || slot >= menu.slots.size()
            || !ItemStack.matches(menu.getSlot(slot).getItem(), stack)) return;
        MenuContext.slot(id, state, slot, stack);
        PlayerEvidence.slot(id, slot, stack);
      }
    } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
      /* Unsupported versions remain unconfirmed. */
    }
  }
}
