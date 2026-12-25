package dev.mibao.companion;

import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/**
 * HEAD+RETURN receipt hook for source-reviewed Sophisticated Core S2C container sync payloads.
 * Captures pre-handler menu identity and slot state on the main thread so RETURN only registers
 * receipts when the bound menu instance actually applied the packet.
 */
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
    if (mc.player == null || mc.player.containerMenu == null) return false;
    if (mc.player
        .containerMenu
        .getClass()
        .getName()
        .equals("com.robertx22.mine_and_slash.capability.player.container.BackpackMenu"))
      return true;
    return isSophisticatedMenuClass(mc.player.containerMenu.getClass());
  }

  private static Object field(Object message, String name) throws ReflectiveOperationException {
    var f = message.getClass().getDeclaredField(name);
    f.setAccessible(true);
    return f.get(message);
  }

  private static Object recordAccessor(Object payload, String name)
      throws ReflectiveOperationException {
    return payload.getClass().getMethod(name).invoke(payload);
  }

  private static boolean isSophisticatedStacksType(String type) {
    return SOPHISTICATED_STACKS_PAYLOAD.equals(type) || SOPHISTICATED_STACKS_MESSAGE.equals(type);
  }

  private static boolean isSophisticatedSlotType(String type) {
    return SOPHISTICATED_SLOT_PAYLOAD.equals(type) || SOPHISTICATED_SLOT_MESSAGE.equals(type);
  }

  public static void beforeHandle(Object payload, IPayloadContext context) {
    PENDING_PRE.remove();
    if (payload == null) return;
    try {
      var mc = Minecraft.getInstance();
      if (mc == null || !mc.isSameThread() || mc.player == null || mc.level == null
          || mc.getConnection() == null) return;
      if (context != null && context.player() != mc.player) return;
      String type = payload.getClass().getName();
      boolean stacks = isSophisticatedStacksType(type);
      boolean slotMsg = isSophisticatedSlotType(type);
      if (!stacks && !slotMsg) return;
      var menu = mc.player.containerMenu;
      if (menu == null || !isSophisticatedMenuClass(menu.getClass())) return;
      int slot = -1;
      ItemStack preRef = ItemStack.EMPTY;
      ItemStack preCopy = ItemStack.EMPTY;
      if (slotMsg) {
        boolean payloadRecord = SOPHISTICATED_SLOT_PAYLOAD.equals(type);
        slot =
            (Integer)
                (payloadRecord ? recordAccessor(payload, "slotNumber") : field(payload, "slotNumber"));
        if (slot >= 0 && slot < menu.slots.size()) {
          preRef = menu.getSlot(slot).getItem();
          preCopy = preRef.copy();
        }
      }
      PENDING_PRE.set(
          new PreHandle(
              payload, menu, menu.containerId, menu.getStateId(), slot, preRef, preCopy));
    } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
      PENDING_PRE.remove();
    }
  }

  public static void received(Object message) {
    received(message, null);
  }

  @SuppressWarnings("unchecked")
  public static void received(Object message, IPayloadContext context) {
    PreHandle pre = PENDING_PRE.get();
    PENDING_PRE.remove();
    if (message == null) return;
    try {
      var mc = Minecraft.getInstance();
      if (mc == null || !mc.isSameThread() || mc.player == null || mc.level == null
          || mc.getConnection() == null) return;
      if (context != null && context.player() != mc.player) return;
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
      boolean payloadRecord =
          SOPHISTICATED_STACKS_PAYLOAD.equals(type) || SOPHISTICATED_SLOT_PAYLOAD.equals(type);
      boolean legacyMessage =
          SOPHISTICATED_STACKS_MESSAGE.equals(type) || SOPHISTICATED_SLOT_MESSAGE.equals(type);
      if (!payloadRecord && !legacyMessage) return;
      if (pre == null || pre.payload() != message) return;
      var menu = mc.player.containerMenu;
      if (menu == null || !isSophisticatedMenuClass(menu.getClass())) return;
      int id = (Integer) (payloadRecord ? recordAccessor(message, "windowId") : field(message, "windowId"));
      int state = (Integer) (payloadRecord ? recordAccessor(message, "stateId") : field(message, "stateId"));
      if (isSophisticatedStacksType(type)) {
        var rawStacks =
            (List<ItemStack>)
                (payloadRecord ? recordAccessor(message, "itemStacks") : field(message, "itemStacks"));
        var values = rawStacks.stream().map(ItemStack::copy).toList();
        var cursor =
            ((ItemStack)
                    (payloadRecord
                        ? recordAccessor(message, "carriedStack")
                        : field(message, "carriedStack")))
                .copy();
        if (values.size() < menu.slots.size() || values.size() > 1024) return;
        var visible = values.subList(0, menu.slots.size());
        if (!confirmContentUpdate(pre.menu(), menu, id, state, visible, cursor)) return;
        MenuContext.content(id, state, visible, cursor);
        PlayerEvidence.content(id, visible);
        PlayerEvidence.cursor(cursor);
      } else {
        int slot =
            (Integer)
                (payloadRecord ? recordAccessor(message, "slotNumber") : field(message, "slotNumber"));
        var stack =
            ((ItemStack) (payloadRecord ? recordAccessor(message, "stack") : field(message, "stack")))
                .copy();
        if (!confirmSlotUpdate(
            pre.menu(),
            pre.stateId(),
            pre.slot(),
            pre.preSlotRef(),
            pre.preSlotCopy(),
            menu,
            id,
            state,
            slot,
            stack)) {
          return;
        }
        MenuContext.slot(id, state, slot, stack);
        PlayerEvidence.slot(id, slot, stack);
      }
    } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
      /* Unsupported versions remain unconfirmed. */
    } finally {
      PENDING_PRE.remove();
    }
  }

  /**
   * Verifies that a full-stacks Sophisticated payload matches the exact menu instance seen at HEAD
   * as well as the carried stack and every visible slot {@code 0..menu.slots.size()-1}.
   */
  static boolean confirmContentUpdate(
      AbstractContainerMenu preMenu,
      AbstractContainerMenu postMenu,
      int packetContainerId,
      int packetStateId,
      List<ItemStack> visible,
      ItemStack carried) {
    if (preMenu == null || postMenu == null || preMenu != postMenu) return false;
    if (packetContainerId != postMenu.containerId || postMenu.getStateId() != packetStateId) {
      return false;
    }
    if (visible == null || visible.size() != postMenu.slots.size()) return false;
    if (!ItemStack.matches(postMenu.getCarried(), carried)) return false;
    for (int i = 0; i < visible.size(); i++) {
      if (!ItemStack.matches(postMenu.getSlot(i).getItem(), visible.get(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Verifies that a single-slot Sophisticated payload actually updated the bound menu instance
   * (blocking menu switches and ignored no-op / skipped packets with identical pre/post values).
   */
  static boolean confirmSlotUpdate(
      AbstractContainerMenu preMenu,
      int preStateId,
      int preSlot,
      ItemStack preSlotRef,
      ItemStack preSlotCopy,
      AbstractContainerMenu postMenu,
      int packetContainerId,
      int packetStateId,
      int slot,
      ItemStack packetStack) {
    if (preMenu == null || postMenu == null || preMenu != postMenu) return false;
    if (preSlot != slot || slot < 0 || slot >= postMenu.slots.size()) return false;
    if (packetContainerId != postMenu.containerId || postMenu.getStateId() != packetStateId) {
      return false;
    }
    ItemStack postSlot = postMenu.getSlot(slot).getItem();
    if (!ItemStack.matches(postSlot, packetStack)) return false;
    boolean stateChanged = preStateId != packetStateId;
    boolean valueChanged = !ItemStack.matches(preSlotCopy, packetStack);
    boolean instanceReplaced = postSlot != preSlotRef;
    return stateChanged || valueChanged || instanceReplaced;
  }
}
