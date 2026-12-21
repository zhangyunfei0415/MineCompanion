package dev.mibao.companion;

import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;

/**
 * Stow only into real player slots; AE proxy slot churn is irrelevant.
 *
 * <p>Retries are idempotent: a second click is issued only while the cursor is confirmed non-empty
 * and the previous attempt has settled, and a partial merge that leaves a remainder simply becomes
 * the next attempt instead of a terminal "背包满" failure.
 */
public final class CursorStowJob extends Actions.Job {
  private static final int MAX_ATTEMPTS = 4;

  private Object menu;
  private int clickSlot = -1;
  private int attempts;
  private String lastKind = StowLadder.BLOCKED;
  private ItemStack expected;
  private long settledAt;

  public CursorStowJob(Consumer<String> done) {
    super(done);
  }

  @Override
  void tick() {
    var mc = Minecraft.getInstance();
    var m = mc.player.containerMenu;
    var carried = m.getCarried();
    if (menu == null) {
      if (carried.isEmpty()) {
        finish("鼠标没有持有物品。");
        return;
      }
      var plan = MenuClickJob.stowPlan(m, carried);
      if (plan.slot() < 0) {
        finish("失败：" + StowLadder.receipt(StowLadder.report(attempts, false, false, StowLadder.BLOCKED, ""), -1));
        return;
      }
      click(mc, m, carried, plan);
      return;
    }
    if (menu != m) {
      finish("部分完成：菜单已变，先观察，不重发点击。");
      return;
    }
    if (CursorEvidence.serverAge() >= 0 && m.getCarried().isEmpty() && PlayerEvidence.cursorConfirmed()) {
      var receipt = StowLadder.report(attempts, true, true, lastKind, "");
      finish(StowLadder.receipt(receipt, clickSlot) + confirmation(mc));
      return;
    }
    // Wait for the click to settle before deciding whether another attempt is needed.
    if (++ticks < 6) return;
    ticks = 0;
    if (attempts >= MAX_ATTEMPTS) {
      finish("部分完成：" + StowLadder.receipt(StowLadder.report(attempts, false, false, lastKind, ""), clickSlot)
          + "；已达本任务重试上限，保留现场。");
      return;
    }
    if (m.getCarried().isEmpty() && !PlayerEvidence.cursorConfirmed()) {
      finish("部分完成：客户端鼠标已清空但服务器尚未确认；保留现场，请重新observe核对。");
      return;
    }
    if (m.getCarried().isEmpty()) return; // predicted empty; the receipt decides on the next tick
    if (MenuContext.revision() <= settledAt) return; // nothing settled yet
    var plan = MenuClickJob.stowPlan(m, m.getCarried());
    if (plan.slot() < 0) {
      finish("失败：" + StowLadder.receipt(StowLadder.report(attempts, false, false, StowLadder.BLOCKED, ""), -1));
      return;
    }
    click(mc, m, m.getCarried(), plan);
  }

  private void click(Minecraft mc, Object m, ItemStack carried, StowLadder.Option plan) {
    attempts++;
    lastKind = plan.kind();
    expected = carried.copy();
    var target = (net.minecraft.world.inventory.AbstractContainerMenu) m;
    int before = target.getSlot(plan.slot()).getItem().getCount();
    expected.setCount(Math.min(target.getSlot(plan.slot()).getMaxStackSize(), before + carried.getCount()));
    clickSlot = plan.slot();
    menu = m;
    settledAt = MenuContext.revision();
    PlayerEvidence.begin();
    Actions.status = "收回鼠标物品 · 第 " + attempts + " 次尝试";
    mc.gameMode.handleContainerInput(target.containerId, plan.slot(), 0, ContainerInput.PICKUP, mc.player);
    GuiContext.invalidate();
    MenuRefresh.request();
  }

  private String confirmation(Minecraft mc) {
    if (expected == null) return "";
    var slot = mc.player.containerMenu.getSlot(clickSlot);
    if (ItemStack.matches(expected, slot.getItem())) return "；目标槽数量与预期一致。";
    return "；目标槽实际为 " + slot.getItem().getCount() + " 个，请重新observe核对。";
  }
}
