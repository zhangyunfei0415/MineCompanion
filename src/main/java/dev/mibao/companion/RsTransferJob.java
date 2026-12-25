package dev.mibao.companion;

import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.level.GameType;

/**
 * Uses the same RS client menu actions as a player. Each issued step is checked, never replayed.
 */
public final class RsTransferJob extends Actions.Job {
  private final String item;
  private final int requested, depositSlot;
  private final boolean deposit;
  private Object menu;
  private String fingerprint;
  private long stored;
  private int inventory, completed, delay;
  private boolean sent, stowing;
  private MaterialTransferOperation transfer;
  private com.google.gson.JsonObject recovery;
  private String stowNote = "";
  private CursorStowJob cursorStow;
  private int stowTicks;

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public RsTransferJob(String item, int count, int slot, boolean deposit, Consumer<String> done) {
    super(done);
    this.item = item;
    requested = count;
    depositSlot = slot;
    this.deposit = deposit;
    if (count < 1 || count > 64) throw new IllegalArgumentException("count为1..64");
  }

  private int actual() {
    return PlayerEvidence.total(PlayerEvidence.actual(fingerprint));
  }

  @Override
  void tick() {
    try {
      if (mc().gameMode.getPlayerMode() != GameType.SURVIVAL)
        throw new IllegalArgumentException("RS物资验收先使用生存模式，避免创造复制混入");
      if (menu == null) {
        if (!RsTerminalBridge.available() || mc().gui.screen() == null)
          throw new IllegalArgumentException("先打开RS终端");
        menu = mc().player.containerMenu;
        if (!mc().player.containerMenu.getCarried().isEmpty())
          throw new IllegalArgumentException("先收好鼠标物品");
        if (item.contains("#sha256:") && reconcileExisting(item)) return;
        if (deposit) {
          if (depositSlot < 0 || depositSlot > 35)
            throw new IllegalArgumentException("inventory_slot为0..35");
          var s = mc().player.getInventory().getItem(depositSlot);
          if (s.isEmpty() || s.getCount() != requested || !Actions.match(s, item))
            throw new IllegalArgumentException("存入须指定实际数量等于count的整组背包物品，不自动拆分");
          fingerprint = WorldSense.fingerprint(s);
        } else {
          var e = RsTerminalBridge.find(item);
          fingerprint = WorldSense.fingerprint(e.stack());
          if (e.stored() < requested) throw new IllegalArgumentException("RS库存不足");
        }
        if (reconcileExisting(fingerprint)) return;
        MaterialTransferOperation.requireSourceClear(dimension, fingerprint);
        inventory = actual();
        stored = RsTerminalBridge.amount(fingerprint);
        PlayerEvidence.begin();
        if (!deposit) {
          int capacity = 0,
              stackLimit = RsTerminalBridge.find(fingerprint).stack().getMaxStackSize();
          for (int i = 0; i < 36; i++) {
            var s = mc().player.getInventory().getItem(i);
            if (s.isEmpty()) capacity += stackLimit;
            else if (Actions.match(s, fingerprint)) capacity += s.getMaxStackSize() - s.getCount();
          }
          if (capacity < requested) throw new IllegalArgumentException("背包可用容量不足");
        }
      }
      if (menu != mc().player.containerMenu) throw new IllegalArgumentException("RS菜单已变化，已发动作不重放");
      if (recovery != null) {
        verifyRecovery();
        return;
      }
      if (!sent) {
        if (deposit) {
          int index = -1;
          for (int i = 0; i < mc().player.containerMenu.slots.size(); i++) {
            var s = mc().player.containerMenu.getSlot(i);
            if (PlayerSlots.isPlayer(s, mc().player.getInventory()) && PlayerSlots.slotIndex(s, mc().player.getInventory()) == depositSlot) {
              index = i;
              break;
            }
          }
          if (index < 0) throw new IllegalArgumentException("当前菜单没有该玩家槽");
          transfer.begin(requested, completed, inventory, stored);
          sent = true;
          mc().gameMode
              .handleContainerInput(
                  mc().player.containerMenu.containerId,
                  index,
                  0,
                  ContainerInput.QUICK_MOVE,
                  mc().player);
        } else {
          var source = RsTerminalBridge.find(fingerprint).id();
          transfer.begin(1, completed, inventory, stored);
          sent = true;
          RsTerminalBridge.interaction(source, "PICKUP_SINGLE");
        }
        delay = 0;
        if (deposit) MenuRefresh.request();
        return;
      }
      if (cursorStow != null) {
        if (++stowTicks <= 80) {
          cursorStow.tick();
        } else {
          cursorStow.stop();
          cursorStow = null;
          stowNote = "鼠标收回未取得服务器确认，保留现场";
        }
        return;
      }
      if (!deposit
          && !stowing
          && PlayerEvidence.cursorConfirmed()
          && Actions.match(mc().player.containerMenu.getCarried(), fingerprint)
          && mc().player.containerMenu.getCarried().getCount() == 1) {
        stowing = true;
        delay = 0;
        stowTicks = 0;
        cursorStow =
            new CursorStowJob(
                result -> {
                  stowNote = result;
                  cursorStow = null;
                });
        cursorStow.managed = true;
        return;
      }
      if (++delay > 100) {
        String report =
            "部分完成：RS已确认 "
                + completed
                + " / "
                + requested
                + "；双方数量未共同确认，原操作 " + transfer.reference()
                + "。请查看rs_inventory 与 observe。"
                + (stowNote.isBlank() ? "" : " 鼠标收回步骤：" + stowNote);
        finish(report);
        return;
      }
      if (delay % 4 != 0) return;
      int step = deposit ? requested : 1;
      int expected = inventory + (deposit ? -step : step);
      long expectedNetwork = stored + (deposit ? step : -step);
      int actualNow = actual();
      int serverNow = PlayerEvidence.total(PlayerEvidence.confirmed(fingerprint));
      long networkNow = RsTerminalBridge.proofAmount(fingerprint);
      boolean exact =
          AeTransferProof.confirmed(
              PlayerEvidence.revision > 0,
              deposit,
              step,
              inventory,
              actualNow,
              serverNow,
              stored,
              networkNow);
      // Player-side evidence establishes possession. Attribution requires both sides.
      boolean playerOnly =
          !exact
              && !deposit
              && stowing
              && delay >= 80
              && mc().player.containerMenu.getCarried().isEmpty()
              && PlayerEvidence.revision > 0
              && actualNow - inventory == step
              && serverNow == actualNow;
      if (playerOnly) {
        finish("部分完成：服务器已核对背包增加 " + step + " 个；来源仍待核实。"
            + "已确认来源累计 " + completed + " / " + requested + "，原操作 " + transfer.reference());
        return;
      }
      if (exact && mc().player.containerMenu.getCarried().isEmpty()) {
        transfer.confirm();
        completed += step;
        if (completed == requested) {
          finish(
              "成功：RS"
                  + (deposit ? "存入" : "取出")
                  + " "
                  + completed
                  + "；客户端网络数量与服务器背包变化共同核对。未使用创造复制。");
          return;
        }
        inventory = expected;
        stored = expectedNetwork;
        PlayerEvidence.begin();
        sent = false;
        stowing = false;
        return;
      }
    } catch (RuntimeException | LinkageError e) {
      finish((sent ? "部分完成：原操作 " + transfer.reference() + " 可能已生效；" : "失败：")
          + e.getMessage() + "；没有自动重试。");
    }
  }

  private boolean reconcileExisting(String key) {
    transfer = new MaterialTransferOperation(dimension, key, "RS", MenuContext.source(), deposit);
    var old = transfer.pending();
    if (old == null) return false;
    if (!transfer.canReconcile(old))
      throw new IllegalArgumentException("原操作 " + transfer.reference()
          + " 的原终端会话已失效或不匹配，请在工作台恢复记录核实；未再次派发");
    fingerprint = key;
    recovery = old;
    PlayerEvidence.begin();
    MenuRefresh.request();
    return true;
  }

  private void verifyRecovery() {
    if (++delay > 100) {
      finish("部分完成：原操作 " + transfer.reference() + " 缺少双侧证据，仍待核实。");
      return;
    }
    if (delay % 4 != 0 || !mc().player.containerMenu.getCarried().isEmpty()) return;
    int before = recovery.get("held_before").getAsInt();
    long sourceBefore = recovery.get("source_before").getAsLong();
    int step = recovery.get("step_count").getAsInt();
    if (AeTransferProof.confirmed(
        PlayerEvidence.revision > 0, deposit, step, before, actual(),
        PlayerEvidence.total(PlayerEvidence.confirmed(fingerprint)), sourceBefore,
        RsTerminalBridge.proofAmount(fingerprint))) {
      var ref = transfer.reference();
      transfer.confirm();
      finish("已核实原操作 " + ref + " 的 " + step + " 个物品。本次未派发新转移。");
    }
  }

  @Override
  void stop() {
    if (cursorStow != null) cursorStow.stop();
    cursorStow = null;
    super.stop();
  }

  @Override
  String interrupted() {
    return sent ? "RS操作已停止。原操作 " + transfer.reference()
        + " 待核实，重新观察双方数量。" : "";
  }
}
