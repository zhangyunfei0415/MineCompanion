package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.item.ItemStack;

/**
 * Uses the native screen callback (with NeoForge pre/post mouse events) for custom/virtual slots
 * and middle-click sorting mods; no guessed offsets or blind retries.
 */
final class GuiSlotTargetJob extends Actions.Job {
  private final long view;
  private final int slot, button;
  private Object screen, menu;
  private ItemStack before = ItemStack.EMPTY, cursor = ItemStack.EMPTY;
  private List<ItemStack> beforeAll = List.of();
  private long revision;
  private boolean hoverStarted, probeStarted, sent, handled, preCanceled, hoveredMatched;
  private boolean resyncRequested;
  private int hoverTicks;
  private double clickX, clickY;

  GuiSlotTargetJob(long view, int slot, int button, Consumer<String> done) {
    super(done);
    if (button < 0 || button > 2)
      throw new IllegalArgumentException("[INVALID_ARGUMENT] button=0/1/2");
    this.view = view;
    this.slot = slot;
    this.button = button;
  }

  @Override
  void tick() {
    var mc = Minecraft.getInstance();
    if (!sent) {
      if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> s))
        throw new IllegalArgumentException("[WRONG_CONTEXT] 需要容器界面");
      if (!hoverStarted) {
        GuiContext.validateSlot(view, slot);
        var target = mc.player.containerMenu.getSlot(slot);
        if (button == 2
            && !ScreenMouseDispatch.allowMiddleClick(
                mc.player.hasInfiniteMaterials(),
                target.hasItem(),
                mc.player.containerMenu.getCarried().isEmpty())) {
          if (!mc.player.containerMenu.getCarried().isEmpty()) {
            throw new IllegalArgumentException(
                "[CURSOR_OCCUPIED] 中键操作/整理前请先 stow_cursor 收好鼠标物品");
          }
          throw new IllegalArgumentException(
              "[CREATIVE_CLONE_BLOCKED] 创造模式禁止对非空槽发中键以免复制物品");
        }
        clickX = s.getGuiLeft() + target.x + 8;
        clickY = s.getGuiTop() + target.y + 8;
        if (!target.isActive() || clickX < 0 || clickY < 0 || clickX >= s.width || clickY >= s.height)
          throw new IllegalArgumentException("[TARGET_OFFSCREEN] 槽位不可见，未点击");
        screen = s;
        menu = mc.player.containerMenu;
        AgentPointer.beginProbe(clickX, clickY);
        probeStarted = true;
        hoverStarted = true;
        if (button != 2 && s.getSlotUnderMouse() == target) {
          // Already hovered; dispatch immediately below.
        } else {
          return;
        }
      }
      if (screen != mc.gui.screen() || menu != mc.player.containerMenu) {
        endProbeIfActive();
        finish("部分完成：界面或菜单已变化，未发送点击。");
        return;
      }
      var target = mc.player.containerMenu.getSlot(slot);
      int maxHoverWait = button == 2 ? 4 : 1;
      if (s.getSlotUnderMouse() != target && hoverTicks < maxHoverWait) {
        hoverTicks++;
        return;
      }
      hoveredMatched = s.getSlotUnderMouse() == target;
      before = target.getItem().copy();
      cursor = mc.player.containerMenu.getCarried().copy();
      beforeAll = mc.player.containerMenu.slots.stream().map(sl -> sl.getItem().copy()).toList();
      revision = MenuContext.revision();
      try {
        var clickRes = ScreenMouseDispatch.click(s, clickX, clickY, button);
        preCanceled = clickRes.preCanceled();
        handled = clickRes.handled();
        ScreenMouseDispatch.release(s, clickX, clickY, button);
      } finally {
        endProbeIfActive();
      }
      sent = true;
      MenuContext.consumeObservation();
      GuiContext.invalidate();
      return;
    }
    ++ticks;
    if (button == 2 && ticks == 3 && !resyncRequested && !MenuContext.synchronizedNow()) {
      resyncRequested = MenuRefresh.request();
    }
    if (ticks < 12) return;
    if (button == 2 && !MenuContext.synchronizedNow() && ticks < 25) return;

    var out = new JsonObject();
    out.addProperty("status", "dispatched");
    out.addProperty("button", button);
    out.addProperty("hovered_slot_matched", hoveredMatched);
    out.addProperty("event_intercepted", preCanceled);
    out.addProperty("native_handled", handled);
    out.addProperty("business_success", false);
    boolean same = screen == mc.gui.screen() && menu == mc.player.containerMenu;
    out.addProperty("same_menu", same);
    if (same) {
      var curMenu = mc.player.containerMenu;
      var actual = curMenu.getSlot(slot).getItem();
      int changedSlots = 0;
      for (int i = 0; i < Math.min(beforeAll.size(), curMenu.slots.size()); i++) {
        if (!ItemStack.matches(beforeAll.get(i), curMenu.getSlot(i).getItem())) changedSlots++;
      }
      out.addProperty("changed_slots_count", changedSlots);
      out.addProperty("target_changed", !ItemStack.matches(before, actual));
      out.addProperty("cursor_changed", !ItemStack.matches(cursor, curMenu.getCarried()));
      out.addProperty("server_menu_updated", MenuContext.revision() > revision);
      out.addProperty("menu_sync", MenuContext.syncStatus());
      out.add("target", Actions.item(actual));
      out.add("cursor", Actions.item(curMenu.getCarried()));
    }
    out.addProperty(
        "next",
        button == 2
            ? "重新inspect_gui核对槽位顺序与数量；event_intercepted=true表示整理Mod已拦截中键事件。未重复点击。"
            : "重新inspect_gui核对；虚拟配方更改不一定移动cursor。未重复点击。编码后核对样板NBT。");
    finish(out.toString());
  }

  private void endProbeIfActive() {
    if (probeStarted) {
      probeStarted = false;
      AgentPointer.endProbe();
    }
  }

  @Override
  void stop() {
    endProbeIfActive();
  }
}
