package dev.mibao.companion;

import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;

/**
 * Auto-stow the cursor, then send Esc ({@code back}) or close the item screen. Used by {@code
 * gui_back}/{@code close_screen} so a user who still holds an item is not stuck: the native paths
 * reject a non-empty cursor. A craft-grid close still refuses instead of discarding items.
 */
final class GuiExitJob extends Actions.Job {
  private final boolean back;
  private boolean stowIssued, stowed, refreshRequested, closeResyncRequested;
  private long stowBefore;
  private int stowTarget = -1, waitTicks, closeResyncTicks;
  private String stowNote = "";

  GuiExitJob(boolean back, Consumer<String> done) {
    super(done);
    this.back = back;
  }

  @Override
  void tick() {
    var mc = Minecraft.getInstance();
    if (mc.player == null) {
      finish("失败：玩家不可用。");
      return;
    }
    if (mc.gui.screen() == null) {
      finish(back ? "成功：已在世界。" : "界面已经关闭。");
      return;
    }
    AbstractContainerMenu menu = mc.player.containerMenu;
    ItemStack carried = menu.getCarried();
    if (!stowIssued) {
      if (carried.isEmpty()) {
        stowed = true;
      } else {
        stowTarget = MenuClickJob.stowPlan(menu, carried).slot();
        if (stowTarget < 0) {
          finish("失败：" + StowLadder.receipt(StowLadder.report(0, false, false, StowLadder.BLOCKED, ""), -1));
          return;
        }
        if (!MenuContext.targetConfirmed(stowTarget)) {
          if (!refreshRequested && MenuRefresh.request()) {
            refreshRequested = true;
            return;
          }
          if (++waitTicks <= 40) return;
          // Never call back() while the cursor still holds the stack: it rejects CURSOR_OCCUPIED.
          finish(
              "失败：[MENU_UNCONFIRMED] 收回目标槽或鼠标物品尚无一致服务器快照（mismatch="
                  + MenuContext.diagnoseSync()
                  + (back
                      ? "）；鼠标仍持有物品，未执行界面返回；请先 stow_cursor 收好鼠标物品后再返回。"
                      : "）；未关闭界面。"));
          return;
        }
        if (!stowed) {
          stowBefore = MenuContext.revision();
          Actions.status = "GUI退出 · 自动收回鼠标物品";
          Actions.click(stowTarget, 0, ContainerInput.PICKUP);
          stowIssued = true;
          return;
        }
      }
    } else if (!stowed) {
      if (carried.isEmpty()
          && MenuContext.revision() > stowBefore
          && MenuContext.targetConfirmed(stowTarget)) {
        stowed = true;
        stowNote = "已自动收回鼠标物品到玩家槽位 " + stowTarget + "；";
      } else {
        ++ticks;
        if (ticks > 80) finish("部分完成：自动收回鼠标物品已发送但没有服务器一致确认，未关闭界面；请核对后再操作。");
        return;
      }
    }
    if (!back
        && mc.gui.screen()
            instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?>
        && !MenuContext.synchronizedNow()
        && MenuRefresh.supported()
        && closeResyncTicks < 25) {
      if (!closeResyncRequested || closeResyncTicks == 12) {
        closeResyncRequested = MenuRefresh.request() || closeResyncRequested;
      }
      closeResyncTicks++;
      Actions.status = "GUI退出 · 等待菜单重同步";
      return;
    }
    Actions.status = "GUI退出 · 发送关闭";
    if (back) finish(stowNote + ScreenInput.back());
    else finish(stowNote + close());
  }

  private String close() {
    var mc = Minecraft.getInstance();
    var screen = mc.gui.screen();
    if (screen == null) return "界面已经关闭。";
    if (screen instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?>) {
      var step = ScreenCloseLadder.classify(closeFacts(mc));
      if (!step.mayClose()) {
        if (step.needsResync()) MenuRefresh.request();
        return "失败：" + ScreenCloseLadder.refusal(step);
      }
      mc.player.closeContainer();
      return "物品界面已关闭；服务器结果请重新observe核对。";
    }
    screen.onClose();
    return "界面关闭请求已发送（非物品界面使用Esc/onClose），请重新观察。";
  }

  private static ScreenCloseLadder.Facts closeFacts(Minecraft mc) {
    var menu = mc.player.containerMenu;
    var carried = menu.getCarried();
    var inventory = mc.player.getInventory();
    int free = 0;
    for (int i = 0; i < 36; i++) if (inventory.getItem(i).isEmpty()) free++;
    int pending = 0;
    boolean returnsOnClose =
        menu instanceof net.minecraft.world.inventory.ItemCombinerMenu
            || menu instanceof net.minecraft.world.inventory.GrindstoneMenu
            || menu instanceof net.minecraft.world.inventory.EnchantmentMenu
            || menu instanceof net.minecraft.world.inventory.StonecutterMenu
            || menu instanceof net.minecraft.world.inventory.LoomMenu
            || menu instanceof net.minecraft.world.inventory.CartographyTableMenu
            || menu instanceof net.minecraft.world.inventory.MerchantMenu
            || menu instanceof net.minecraft.world.inventory.BeaconMenu;
    boolean inputsHold = !InventorySession.canClose();
    if (returnsOnClose)
      for (var slot : menu.slots)
        if (!PlayerSlots.isPlayer(slot, inventory)
            && !(slot.container instanceof net.minecraft.world.inventory.ResultContainer)
            && !(slot instanceof net.minecraft.world.inventory.MerchantResultSlot)
            && !slot.getItem().isEmpty()) pending++;
    return new ScreenCloseLadder.Facts(
        true,
        true,
        MenuContext.synchronizedNow(),
        carried.isEmpty(),
        inputsHold,
        menu instanceof net.minecraft.world.inventory.BeaconMenu,
        returnsOnClose,
        free,
        pending);
  }


  @Override
  String interrupted() {
    return "自动收回/返回已停止；未确认的操作请核对界面与鼠标物品。";
  }
}
