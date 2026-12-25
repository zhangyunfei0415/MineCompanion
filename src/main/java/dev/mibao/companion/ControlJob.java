package dev.mibao.companion;

import java.util.function.Consumer;
import net.minecraft.client.Minecraft;

/** Short leases follow current in-game bindings. Opening inventory verifies the actual screen. */
public final class ControlJob extends Actions.Job {
  private final String action, key, modifiers;
  private final SneakHold sneak = new SneakHold();
  private final int duration;
  private final InventorySession inventory = new InventorySession();
  private long lease, closeRevision;
  private boolean started;
  private net.minecraft.world.phys.Vec3 before;

  public ControlJob(String action, String key, int duration, Consumer<String> done) {
    super(done);
    this.action = action;
    this.key = key;
    this.duration = InputPolicy.ticks(duration);
    this.modifiers = "";
  }

  public ControlJob(
      String action, String key, String modifiers, int duration, Consumer<String> done) {
    super(done);
    this.action = action;
    this.key = key;
    this.modifiers = InputPolicy.modifiers(modifiers);
    this.duration = InputPolicy.ticks(duration);
  }

  @Override
  void tick() {
    var mc = Minecraft.getInstance();
    String blocked = inputRefusal(LocalDialogue.editing, Companion.inputFocusPermitted());
    if (mc.player == null || mc.level != world || epoch != Agent.epoch) {
      finish("[INPUT_BLOCKED] No matching player/world" );
      return;
    }
    if (!blocked.isEmpty()) {
      finish("[" + blocked + "] Input not authorized");
      return;
    }
    if (action.equals("open_inventory")) {
      Actions.status = "打开背包 · 等待真实界面与服务器快照";
      int r = inventory.tick();
      if (r > 0) finish("成功：玩家背包已打开，已取得完整服务器槽位快照。");
      else if (r < 0) finish("失败：" + inventory.error);
      return;
    }
    if (action.equals("close_screen")) {
      if (mc.gui.screen() == null) {
        finish("界面已经关闭。");
        return;
      }
      if (SignEditor.active()) {
        mc.gui.screen().onClose();
        GuiContext.invalidate();
        finish("成功：告示牌编辑已正常关闭；文字保存另核实");
        return;
      }
      if (ScreenInput.ftb()
          || Store.config.fullGameControl
              && !(mc.gui.screen()
                  instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen)) {
        if (!mc.player.containerMenu.getCarried().isEmpty()) {
          finish("失败：鼠标仍持有物品，请先收好再退出任务书。");
          return;
        }
        mc.gui.screen().onClose();
        GuiContext.invalidate();
        finish(
            mc.gui.screen() == null ? "成功：任务书已关闭，回到世界。" : "已调用任务书正常返回；当前仍有界面，请重新input_capabilities核对。");
        return;
      }
      if (!(mc.gui.screen()
          instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen)) {
        finish("失败：当前不是背包/容器界面，请人工返回游戏。");
        return;
      }
      // Closing sends the normal close packet, not a slot mutation or a production verdict.
      // A custom menu's absent full resync must not trap an empty cursor in the UI.
      if (!MenuRefresh.supported()) {
        if (!InventorySession.canClose()) {
          finish("失败：鼠标或合成栏还有物品，请先收好，避免关闭时丢物。");
          return;
        }
        mc.player.closeContainer();
        GuiContext.invalidate();
        finish(mc.gui.screen() == null ? "成功：已正常关闭自定义物品界面；未核实的生产/库存结果仍保持未核实。" : "失败：界面未关闭。");
        return;
      }
      if (!started) {
        closeRevision = MenuContext.revision();
        started = true;
        if (MenuRefresh.request()) return;
      }
      if (!MenuContext.synchronizedNow()
          || (MenuRefresh.supported() && MenuContext.revision() <= closeRevision)) {
        ++ticks;
        if (!MenuContext.synchronizedNow() && (ticks == 15 || ticks == 45)) {
          MenuRefresh.request();
        }
        if (!MenuRefresh.vanillaWhitelisted() && ticks > 40 && InventorySession.canClose()) {
          mc.player.closeContainer();
          GuiContext.invalidate();
          finish(
              mc.gui.screen() == null
                  ? "成功：已关闭自定义物品界面（重同步超时）；未核实的生产/库存结果仍保持未核实。"
                  : "失败：界面未关闭。");
          return;
        }
        if (ticks > 100) finish("失败：没有一致的服务器菜单快照，保持界面；请核对鼠标物品（" + MenuContext.diagnoseSync() + "）。");
        return;
      }
      if (!InventorySession.canClose()) {
        finish("失败：鼠标或合成栏还有物品，请先收好，避免关闭时丢物。");
        return;
      }
      mc.player.closeContainer();
      GuiContext.invalidate();
      finish(mc.gui.screen() == null ? "成功：已关闭物品界面。" : "失败：界面未关闭。");
      return;
    }
    if (started && mc.gui.screen() != null) {
      finish("输入已释放；已观察到界面打开：" + mc.gui.screen().getTitle().getString() + "。功能结果待核验，不自动重按切换键。");
      return;
    }
    if (started && lease != PlayerControls.generation) {
      finish("部分完成：按键控制已释放（暂停或自卫），未继续按住；请重新观察。");
      return;
    }
    if (!started) {
      if (mc.gui.screen() != null
          || mc.player.containerMenu != mc.player.inventoryMenu
          || !Companion.inputFocusPermitted()) {
        finish("失败：[WRONG_CONTEXT] 请回到游戏世界；后台输入关闭时才要求前台焦点。");
        return;
      }
      before = mc.player.position();
      lease = PlayerControls.generation;
      started = true;
      if (action.equals("mod_key")) {
        if (!PlayerControls.pressMod(key, modifiers)) {
          finish("[MOD_KEY_DENIED] Key input was not dispatched");
          return;
        }
      } else if (action.equals("sprint")) {
        PlayerControls.motionState(true, false, true, false);
      } else if (!action.equals("sneak")) {
        PlayerControls.hold(PlayerControls.motion(action));
      }
      Actions.status = "按键操作 · " + action + "（最多" + duration + "刻）";
      return;
    }
    if (mc.gui.screen() != null || !Companion.inputFocusPermitted()) {
      finish("操作按键已释放；界面或焦点发生变化，效果待观察。");
      return;
    }
    if (action.equals("sneak") && !sneak.holdReady("ControlJob")) {
      if (sneak.failed()) finish("[SNEAK_UNAVAILABLE] Sneak overlay not confirmed");
      return;
    }
    if (++ticks >= duration)
      finish(
          "输入已发送并释放，功能结果未核验："
              + action
              + "；实际位移 "
              + String.format(
                  java.util.Locale.ROOT, "%.2f", mc.player.position().distanceTo(before))
              + " 格。动作效果仍需结合现场核验。");
  }

  static String inputRefusal(boolean editing, boolean focusPermitted) {
    return editing || !focusPermitted ? "INPUT_BLOCKED" : "";
  }

  @Override
  void stop() {
    sneak.release();
    if (started && lease == PlayerControls.generation && !action.equals("sneak")) {
      PlayerControls.release();
    }
  }
}
