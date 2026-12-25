package dev.mibao.companion;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.level.GameType;

/**
 * Uses the same AE client menu actions as a player. Each issued step is checked, never replayed.
 */
public final class AeTransferJob extends Actions.Job {
  private final String item;
  private final int requestedCountArg, depositSlotArg;
  private final boolean deposit;
  private Object menu;
  private String fingerprint;
  private long stored;
  private int requested, resolvedSlot, inventory, completed, delay;
  private boolean sent, stowing, bulkShiftStep, volatileSourceSeen, staleRecoveryMode;
  private int currentStep = 1;
  private int dynamicSettledTotal = 0;
  private String networkIdentity = "unknown";
  private long startRevision;
  private MaterialTransferOperation transfer;
  private com.google.gson.JsonObject recovery;
  private String stowNote = "";
  private CursorStowJob cursorStow;
  private int stowTicks;
  private Map<String, Integer> bagSnapshotBeforeStep = Map.of();

  static boolean hasUnexpectedConcurrentGain(
      Map<String, Integer> before, Map<String, Integer> after, String targetFp, int expectedStep) {
    if (after == null || after.isEmpty()) return false;
    Map<String, Integer> prev = before == null ? Map.of() : before;
    for (var e : after.entrySet()) {
      String fp = e.getKey();
      int gain = e.getValue() - prev.getOrDefault(fp, 0);
      if (gain <= 0) continue;
      if (fp.equals(targetFp)) {
        if (gain > Math.max(0, expectedStep)) return true;
      } else {
        return true;
      }
    }
    return false;
  }

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public AeTransferJob(String item, int count, int slot, boolean deposit, Consumer<String> done) {
    super(done);
    this.item = item;
    requestedCountArg = count;
    depositSlotArg = slot;
    this.deposit = deposit;
    this.requested = count;
    if (!deposit && (count < 1 || count > 64)) throw new IllegalArgumentException("count为1..64");
    if (deposit && count != -1 && (count < 1 || count > 64))
      throw new IllegalArgumentException("count为1..64");
  }

  private int actual() {
    return PlayerEvidence.total(PlayerEvidence.actual(fingerprint));
  }

  @Override
  void tick() {
    try {
      if (mc().gameMode.getPlayerMode() != GameType.SURVIVAL)
        throw new IllegalArgumentException("AE物资验收先使用生存模式，避免创造复制混入");
      if (menu == null) {
        if (!AeTerminalBridge.available() || mc().gui.screen() == null)
          throw new IllegalArgumentException("先打开AE终端");
        menu = mc().player.containerMenu;
        if (!mc().player.containerMenu.getCarried().isEmpty())
          throw new IllegalArgumentException("先收好鼠标物品");
        networkIdentity = AeTerminalBridge.networkIdentityHint();
        if (Store.config.wirelessTerminalAdapt) {
          var binding = WirelessTerminalAdapter.currentBinding();
          if (binding.isWirelessMenu()) {
            var caps = WirelessTerminalAdapter.inspectOpenMenu();
            if (!binding.valid() || (!deposit && !caps.canFetch()) || (deposit && !caps.canDeposit())) {
              throw new IllegalArgumentException(
                  "[WIRELESS_TERMINAL_UNAVAILABLE] "
                      + (binding.invalidReason().isBlank()
                          ? caps.fallbackAdvice()
                          : binding.invalidReason()));
            }
          }
        }
        if (item.contains("#sha256:") && reconcileExisting(item)) return;
        if (deposit) {
          List<AeTransferProof.DepositSlot> matching = new ArrayList<>();
          for (int i = 0; i < 36; i++) {
            var st = mc().player.getInventory().getItem(i);
            if (!st.isEmpty() && Actions.match(st, item)) {
              matching.add(new AeTransferProof.DepositSlot(i, st.getCount()));
            }
          }
          var choice = AeTransferProof.selectDepositSlot(matching, depositSlotArg, requestedCountArg);
          if (!choice.error().isEmpty()) throw new IllegalArgumentException(choice.error());
          resolvedSlot = choice.slot();
          requested = choice.count();
          var s = mc().player.getInventory().getItem(resolvedSlot);
          fingerprint = WorldSense.fingerprint(s);
        } else {
          var e = AeTerminalBridge.find(item);
          fingerprint = WorldSense.fingerprint(e.stack());
          if (e.stored() < requested) throw new IllegalArgumentException("AE库存不足");
        }
        if (reconcileExisting(fingerprint)) return;
        MaterialTransferOperation.requireSourceClear(dimension, fingerprint, false, networkIdentity, deposit);
        inventory = actual();
        stored = AeTerminalBridge.amount(fingerprint);
        PlayerEvidence.begin();
        if (!deposit) {
          int capacity = 0,
              stackLimit = AeTerminalBridge.find(fingerprint).stack().getMaxStackSize();
          for (int i = 0; i < 36; i++) {
            var s = mc().player.getInventory().getItem(i);
            if (s.isEmpty()) capacity += stackLimit;
            else if (Actions.match(s, fingerprint)) capacity += s.getMaxStackSize() - s.getCount();
          }
          if (capacity < requested) throw new IllegalArgumentException("背包可用容量不足");
        }
      }
      if (menu != mc().player.containerMenu) throw new IllegalArgumentException("AE菜单已变化，已发动作不重放");
      if (recovery != null) {
        verifyRecovery();
        return;
      }
      if (!sent) {
        bagSnapshotBeforeStep = PlayerEvidence.actual("*");
        if (deposit) {
          int index = -1;
          for (int i = 0; i < mc().player.containerMenu.slots.size(); i++) {
            var s = mc().player.containerMenu.getSlot(i);
            if (PlayerSlots.isPlayer(s, mc().player.getInventory()) && PlayerSlots.slotIndex(s, mc().player.getInventory()) == resolvedSlot) {
              index = i;
              break;
            }
          }
          if (index < 0) throw new IllegalArgumentException("当前菜单没有该玩家槽");
          currentStep = requested;
          bulkShiftStep = false;
          startRevision = PlayerEvidence.revision;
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
          var entry = AeTerminalBridge.find(fingerprint);
          var source = entry.serial();
          int remaining = Math.max(1, requested - completed);
          int stackCap = (int) Math.min(entry.stored(), entry.stack().getMaxStackSize());
          boolean tryBulk =
              Store.config.aeBulkFetch
                  && !volatileSourceSeen
                  && stackCap > 1
                  && remaining >= stackCap
                  && AeTerminalBridge.supportsBulkShift()
                  && InventoryCapacityPlanner.simulateOccupancy(
                          bagSlotsSnapshot(),
                          Map.of(),
                          List.of(
                              new InventoryCapacityPlanner.ItemSpec(
                                  fingerprint, stackCap, Math.max(1, entry.stack().getMaxStackSize()))),
                          List.of(),
                          null)
                      .fits();
          currentStep = tryBulk ? stackCap : 1;
          bulkShiftStep = tryBulk;
          startRevision = PlayerEvidence.revision;
          transfer.begin(currentStep, completed, inventory, stored);
          sent = true;
          AeTerminalBridge.interaction(source, tryBulk ? "SHIFT_CLICK" : "PICKUP_SINGLE");
          if (tryBulk) stowing = true;
        }
        delay = 0;
        if (deposit || bulkShiftStep) MenuRefresh.request();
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
            "部分完成：AE已确认 "
                + completed
                + " / "
                + requested
                + "；双方数量未共同确认，原操作 " + transfer.reference()
                + "。请查看ae_inventory 与 observe。"
                + (stowNote.isBlank() ? "" : " 鼠标收回步骤：" + stowNote);
        finish(report);
        return;
      }
      if (delay % 4 != 0) return;
      int step = deposit ? requested : currentStep;
      int expected = inventory + (deposit ? -step : step);
      long expectedNetwork = stored + (deposit ? step : -step);
      int actualNow = actual();
      int serverNow = PlayerEvidence.total(PlayerEvidence.confirmed(fingerprint));
      long networkNow = AeTerminalBridge.amount(fingerprint);
      boolean cursorEmpty = mc().player.containerMenu.getCarried().isEmpty();
      boolean concurrentMutation =
          hasUnexpectedConcurrentGain(
              bagSnapshotBeforeStep, PlayerEvidence.actual("*"), fingerprint, step);
      var verdict =
          deposit
              ? TransferAttribution.evaluateDepositStep(
                  PlayerEvidence.revision > startRevision,
                  true,
                  true,
                  cursorEmpty,
                  step,
                  inventory,
                  actualNow,
                  serverNow,
                  stored,
                  networkNow)
              : TransferAttribution.evaluateExtractionStep(
                  PlayerEvidence.revision > startRevision,
                  true,
                  true,
                  stowing && cursorStow == null,
                  cursorEmpty,
                  PlayerEvidence.cursorConfirmed(),
                  step,
                  inventory,
                  actualNow,
                  serverNow,
                  stored,
                  networkNow,
                  concurrentMutation);

      if (verdict.attribution() == TransferAttribution.SourceAttribution.DYNAMIC_UNATTRIBUTED
          && verdict.actionLockReleased()
          && !deposit
          && delay >= 20) {
        volatileSourceSeen = true;
        var receipt =
            TransferAttribution.buildAggregateReceipt(
                requested, completed, 0, step, false, false, transfer.reference());
        boolean savedRelease =
            transfer.settleDynamicUnattributed(
                step, receipt.sourceVerifiedTotal(), receipt.playerConfirmedTotal(), receipt.toJson());
        if (!savedRelease) {
          var finalReceipt =
              TransferAttribution.buildAggregateReceipt(
                  requested, completed, 0, step, false, false, transfer.reference());
          finish(finalReceipt.toJson().toString());
          return;
        }
        dynamicSettledTotal += step;
        completed += step;
        if (completed >= requested) {
          var doneJson = new com.google.gson.JsonObject();
          doneJson.addProperty("state", "verified");
          doneJson.addProperty("business_success", true);
          doneJson.addProperty("requested", requested);
          doneJson.addProperty("confirmed_delivered", completed);
          doneJson.addProperty("dynamic_settled_total", dynamicSettledTotal);
          doneJson.addProperty("dynamic_source_confirmed", true);
          doneJson.addProperty("action_lock_released", true);
          doneJson.addProperty("original_write_replay_allowed", false);
          finish(
              "成功：AE取出 "
                  + completed
                  + "（动态AE入库并发下由服务端背包精确增量核验放行，未重发旧点击）。"
                  + doneJson);
          return;
        }
        inventory = actualNow;
        stored = networkNow;
        PlayerEvidence.begin();
        sent = false;
        stowing = false;
        bulkShiftStep = false;
        return;
      }
      if (verdict.attribution() == TransferAttribution.SourceAttribution.VERIFIED_EXACT && cursorEmpty) {
        transfer.confirm();
        completed += step;
        if (completed == requested) {
          finish(
              "成功：AE"
                  + (deposit ? "存入" : "取出")
                  + " "
                  + completed
                  + (deposit ? "（来自背包槽位 " + resolvedSlot + "）" : "")
                  + "；客户端网络数量与服务器背包变化共同核对。未使用创造复制。");
          return;
        }
        inventory = expected;
        stored = expectedNetwork;
        PlayerEvidence.begin();
        sent = false;
        stowing = false;
        bulkShiftStep = false;
        return;
      }
    } catch (RuntimeException | LinkageError e) {
      finish((sent ? "部分完成：原操作 " + transfer.reference() + " 可能已生效；" : "失败：")
          + e.getMessage() + "；没有自动重试。");
    }
  }

  private List<InventoryCapacityPlanner.BagSlot> bagSlotsSnapshot() {
    List<InventoryCapacityPlanner.BagSlot> list = new ArrayList<>(36);
    for (int i = 0; i < 36; i++) {
      var s = mc().player.getInventory().getItem(i);
      list.add(
          new InventoryCapacityPlanner.BagSlot(
              i,
              s.isEmpty() ? "" : WorldSense.fingerprint(s),
              s.getCount(),
              Math.max(1, s.getMaxStackSize()),
              !s.isEmpty() && LogisticsRuntime.protectedItem(s),
              0));
    }
    return list;
  }

  private boolean reconcileExisting(String key) {
    transfer =
        new MaterialTransferOperation(dimension, key, "AE", MenuContext.source(), deposit, networkIdentity);
    var old = transfer.pending();
    if (old == null) return false;
    if (!transfer.canReconcile(old)) {
      if (!deposit && "AE".equals(Agent.str(old, "adapter", ""))) {
        staleRecoveryMode = true;
        fingerprint = key;
        recovery = old;
        PlayerEvidence.begin();
        MenuRefresh.request();
        return true;
      }
      throw new IllegalArgumentException("原操作 " + transfer.reference()
          + " 的原终端会话已失效或不匹配，请在工作台恢复记录核实；未再次派发");
    }
    staleRecoveryMode = false;
    fingerprint = key;
    recovery = old;
    PlayerEvidence.begin();
    MenuRefresh.request();
    return true;
  }

  private void verifyRecovery() {
    int maxWait = staleRecoveryMode ? 60 : 100;
    if (++delay > maxWait) {
      finish("部分完成：原操作 " + transfer.reference() + " 缺少安全核验条件，仍待核实；可在F8工作台恢复记录人工处理。");
      return;
    }
    if (delay % 4 != 0 || !mc().player.containerMenu.getCarried().isEmpty()) return;
    int before = recovery.get("held_before").getAsInt();
    long sourceBefore = recovery.get("source_before").getAsLong();
    int step = recovery.get("step_count").getAsInt();
    int actualNow = actual();
    int serverNow = PlayerEvidence.total(PlayerEvidence.confirmed(fingerprint));
    long netNow = AeTerminalBridge.amount(fingerprint);
    if (staleRecoveryMode) {
      String recNet = Agent.str(recovery, "network_identity", "");
      String recDim = Agent.str(recovery, "dimension", dimension);
      boolean netOrDimOk =
          (!recNet.isBlank() && !"unknown".equals(recNet) && recNet.equals(networkIdentity))
              || recDim.equals(dimension);
      var stale =
          TransferAttribution.evaluateStaleAeFetchRecovery(
              Agent.str(recovery, "adapter", ""),
              deposit,
              AeTerminalBridge.available(),
              mc().player.containerMenu.getCarried().isEmpty(),
              MenuContext.synchronizedNow(),
              PlayerEvidence.revision > 0,
              step,
              before,
              actualNow,
              serverNow,
              sourceBefore,
              netNow,
              netOrDimOk);
      if (stale.canUnlock()) {
        var ref = transfer.reference();
        if (transfer.settleStaleRecovery(stale.targetPhase(), stale.message())) {
          finish("成功：已通过当前终端与服务端背包只读核验解除原操作 " + ref + "（" + stale.message() + "），未重放旧点击。");
        } else {
          finish("部分完成：原操作 " + ref + " 核验通过但保存状态失败，保留现场未重派。");
        }
      }
      return;
    }
    if (AeTransferProof.confirmed(
        PlayerEvidence.revision > 0, deposit, step, before, actualNow, serverNow, sourceBefore, netNow)) {
      var ref = transfer.reference();
      transfer.confirm();
      finish("已核实原操作 " + ref + " 的 " + step + " 个物品。本次未派发新转移。");
      return;
    }
    if (!deposit
        && delay >= 20
        && PlayerEvidence.revision > 0
        && actualNow - before == step
        && serverNow == actualNow
        && !hasUnexpectedConcurrentGain(
            bagSnapshotBeforeStep, PlayerEvidence.actual("*"), fingerprint, step)) {
      var ref = transfer.reference();
      var receipt =
          TransferAttribution.buildAggregateReceipt(
              step, 0, 0, step, false, true, ref);
      if (transfer.settleDynamicUnattributed(step, 0, step, receipt.toJson())) {
        finish("成功：原操作 " + ref + " 经动态入库并发背包增量核验已结清 " + step + " 件，未重发旧点击。");
      }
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
    return sent ? "AE操作已停止。原操作 " + transfer.reference()
        + " 待核实，重新观察双方数量。" : "";
  }
}
