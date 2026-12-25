package dev.mibao.companion;

import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.ItemStack;

/**
 * One owned menu session, paced exact clicks and authoritative verification of both inventories.
 */
final class ContainerJob extends Actions.Job {
  private enum Stage {
    WALK,
    OPEN,
    SETTLE,
    MOVE,
    CLICKS,
    AFTER_CLICK,
    CONFIRM,
    CLOSE,
    REOPEN,
    VERIFY
  }

  private record Click(int slot, int button, boolean returning) {}

  private final Navigator nav = new Navigator();
  private final BlockPos pos;
  private final String filter;
  private final int wanted;
  private final boolean deposit;
  private Stage stage = Stage.WALK;
  private boolean started;
  private int delay, menuId = -1, firstMenu = -1, planned, batchAmount, batchBefore;
  private String block, batchVariant;
  private final Deque<Click> clicks = new ArrayDeque<>();
  private Map<String, Integer> beforePlayer, beforeBox;
  private final Map<String, Integer> plan = new HashMap<>();
  private final Map<String, MaterialTransferOperation> issued = new HashMap<>();
  private AbstractContainerMenu ownedMenu;
  private int batchSourceCount;
  private long firstRevision;
  private final boolean fluent = ExecutionStyle.fluent(RuntimeStrategy.executionStyle());
  private HandPreparation hand;
  private BlockPos blueprintPartner;
  private java.util.function.BiConsumer<Map<String, Integer>, Map<String, Integer>>
      beforeFirstBlueprintClick;

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  ContainerJob(BlockPos pos, String filter, int count, boolean deposit, Consumer<String> done) {
    super(done);
    this.pos = pos;
    this.filter = filter;
    wanted = count;
    this.deposit = deposit;
  }

  /** Blueprint supply only allows the explicitly observed vanilla backing inventory. */
  boolean blueprintStepMatches(BlockPos source, String fingerprint, int count) {
    return !deposit && pos.equals(source) && filter.equals(fingerprint) && wanted == count;
  }

  void blueprintSource(BlockPos partner,
      java.util.function.BiConsumer<Map<String, Integer>, Map<String, Integer>> beforeClick) {
    blueprintPartner = partner;
    beforeFirstBlueprintClick = beforeClick;
  }

  @Override
  void tick() {
    if (++ticks > 6000) {
      finish("失败：容器操作超时；可能已有部分转移，请核对现场。");
      return;
    }
    Actions.status =
        (deposit ? "存入" : "取出")
            + filter
            + " "
            + planned
            + "/"
            + wanted
            + " · "
            + switch (stage) {
              case WALK -> "寻找交互站位";
              case OPEN, REOPEN -> "打开目标";
              case SETTLE -> "读取界面";
              case CONFIRM -> "确认槽位更新";
              case CLOSE, VERIFY -> "重开核对";
              default -> "转移物品";
            };
    if (stage == Stage.WALK) {
      if (!started) {
        started = true;
        block = BuiltInRegistries.BLOCK.getKey(mc().level.getBlockState(pos).getBlock()).toString();
        if (Reach.hit(pos) == null && !nav.startForInteraction(pos)) {
          finish("失败：[TRANSFER_NOT_STARTED] " + nav.error());
          return;
        }
      }
      if (Reach.hit(pos) != null) {
        stage = Stage.OPEN;
        delay = 0;
        return;
      }
      int r = nav.tick();
      if (r < 0) {
        finish("失败：[TRANSFER_NOT_STARTED] " + nav.error());
        return;
      }
      if (r > 0) {
        stage = Stage.OPEN;
        delay = 0;
      }
      return;
    }
    if (!mc().level.hasChunkAt(pos)
        || !block.equals(
            BuiltInRegistries.BLOCK.getKey(mc().level.getBlockState(pos).getBlock()).toString())) {
      finish("失败：目标方块已改变或区块卸载；停止操作。");
      return;
    }
    if (blueprintPartner != null
        && !BlueprintPrepareJob.sameStorage(pos, blueprintPartner)) {
      finish("失败：[TRANSFER_NOT_STARTED] 授权原版容器连接已改变。");
      return;
    }
    if (stage == Stage.OPEN || stage == Stage.REOPEN) {
      if (mc().player.containerMenu != mc().player.inventoryMenu) {
        if (!MenuContext.matches(pos)) {
          finish("失败：打开的菜单无法关联到目标方块。");
          return;
        }
        menuId = mc().player.containerMenu.containerId;
        ownedMenu = mc().player.containerMenu;
        if (stage == Stage.REOPEN && menuId == firstMenu) {
          finish("失败：未取得新菜单会话，不能验证库存。");
          return;
        }
        stage = stage == Stage.OPEN ? Stage.SETTLE : Stage.VERIFY;
        delay = 0;
        return;
      }
      if (hand == null) hand = new HandPreparation(pos);
      int ready = hand.tick();
      if (ready < 0) {
        finish("失败：打开前准备空手未完成：" + hand.error);
        return;
      }
      if (ready == 0) return;
      hand = null;
      if (delay++ % 20 == 0) Actions.open(pos);
      if (delay > 100) finish("失败：目标未打开；可能被上盖挡住、锁定、距离变化或不支持该容器。");
      return;
    }
    if (stage == Stage.CLOSE) {
      if (++delay >= 3) {
        stage = Stage.REOPEN;
        delay = 0;
      }
      return;
    }
    if (!MenuContext.matches(pos) || mc().player.containerMenu.containerId != menuId) {
      finish("失败：操作期间菜单已切换或关闭，旧槽位编号作废。");
      return;
    }
    var menu = mc().player.containerMenu;
    if (blueprintPartner != null
        && (menu.getClass() != ChestMenu.class
            || ((ChestMenu) menu).getRowCount() != (pos.equals(blueprintPartner) ? 3 : 6))) {
      finish("失败：菜单无法证实为授权的原版容器，不点击。");
      return;
    }
    if (stage == Stage.CONFIRM) {
      if (MenuContext.revision() > firstRevision
          && MenuContext.synchronizedNow()
          && menu.getCarried().isEmpty()) {
        var proof =
            TransferProof.verify(
                beforePlayer, beforeBox, counts(true), counts(false), plan, deposit);
        if (proof.verified()) {
          complete(proof, false);
          return;
        }
      }
      if (++delay == 5) MenuRefresh.request();
      if (delay >= 25) {
        mc().player.closeContainer();
        stage = Stage.CLOSE;
        delay = 0;
      }
      return;
    }
    if (stage == Stage.SETTLE || stage == Stage.VERIFY) {
      if (++delay < 6) return;
      if (!MenuContext.synchronizedNow()) {
        if (delay > 100) finish("失败：等待服务器完整槽位同步超时（" + MenuContext.syncStatus() + "）；不确认库存或转移成功。");
        return;
      }
      if (!menu.getCarried().isEmpty()) {
        finish("失败：鼠标上仍有物品，请先放回再继续。");
        return;
      }
      WorldSense.rememberInventory(pos);
      if (stage == Stage.VERIFY) {
        var proof =
            TransferProof.verify(
                beforePlayer, beforeBox, counts(true), counts(false), plan, deposit);
        complete(proof, true);
        return;
      }
      boolean lootrAllowed =
          Store.data != null
              && Store.data.duty != null
              && Store.data.duty.preferLootrContainers
              && VolatileTagPolicy.isLootrContainer(block);
      boolean genericStorage =
          MenuContext.kind().equals("storage")
              && (Rules.standardStorage(block)
                  || lootrAllowed
                  || MenuContext.isSafeGenericStorageMenu());
      if (!genericStorage && !ModMenuReceipts.supported()) {
        finish(
            "失败：界面已观察并记忆，但该方块/菜单尚未适配自动取放；"
                + AdapterHint.sentence(MenuContext.adapterFamily())
                + "请使用 observe 检查槽位，或反馈该机器/仓储界面。");
        return;
      }
      firstMenu = menuId;
      firstRevision = MenuContext.revision();
      beforePlayer = counts(true);
      beforeBox = counts(false);
      if (blueprintPartner == null && filter.contains("#sha256:") && reconcile(filter)) return;
      stage = Stage.MOVE;
      return;
    }
    if (stage == Stage.CLICKS) {
      Click next = clicks.pollFirst();
      if (next != null) {
        var cursor = menu.getCarried();
        if (next.returning && cursor.isEmpty()) {
        } else {
          if (next.slot == sourceSlot && !next.returning && cursor.isEmpty()) {
            var source = menu.slots.get(sourceSlot).getItem();
            if (source.isEmpty()
                || source.getCount() != batchSourceCount
                || !WorldSense.fingerprint(source).equals(batchVariant)) {
              finish("失败：源槽位在点击前已改变，未继续操作。");
              return;
            }
            var recorded = issued.get(batchVariant);
            if (recorded == null) {
              try {
                MaterialTransferOperation.requireSourceClear(
                    dimension, batchVariant, blueprintPartner != null);
              } catch (IllegalArgumentException pending) {
                finish(pending.getMessage());
                return;
              }
              if (blueprintPartner == null) {
                var operation = operation(batchVariant);
                operation.begin(plan.get(batchVariant), 0, beforePlayer.getOrDefault(batchVariant, 0),
                    beforeBox.getOrDefault(batchVariant, 0));
                issued.put(batchVariant, operation);
              }
            } else {
              recorded.extend(plan.get(batchVariant));
            }
          }
          if (!next.returning && clicks.size() > 0 && cursor.isEmpty() && planned > 0) {
            // The first click of a batch takes from its source; later clicks require that cursor
            // item.
            if (next.slot != sourceSlot) {
              beginVerify();
              return;
            }
          }
          if (!cursor.isEmpty() && !WorldSense.fingerprint(cursor).equals(batchVariant)) {
            finish("失败：鼠标物品与本批次不符，已停止并关闭界面归还物品。");
            return;
          }
          if (!cursor.isEmpty() && !next.returning && !menu.slots.get(next.slot).mayPlace(cursor)) {
            beginVerify();
            return;
          }
          if (!cursor.isEmpty() && next.slot != sourceSlot) {
            var dest = menu.slots.get(next.slot);
            var stack = dest.getItem();
            int needed = next.button == 0 ? cursor.getCount() : 1;
            if (!stack.isEmpty() && !NeoItemCompat.isSameItemSameTags(stack, cursor)
                || Math.min(dest.getMaxStackSize(cursor), cursor.getMaxStackSize())
                        - stack.getCount()
                    < needed) {
              beginVerify();
              return;
            }
          }
          if (next.returning && !sourceAccepts(menu, cursor)) {
            // The emptied source was refilled (hopper/pickup): never swap the cursor with it.
            cursorAnomaly = true;
            beginVerify();
            return;
          }
          if (beforeFirstBlueprintClick != null) {
            beforeFirstBlueprintClick.accept(beforeBox, beforePlayer);
            beforeFirstBlueprintClick = null;
          }
          Actions.click(next.slot, next.button, ContainerInput.PICKUP);
        }
      }
      if (clicks.isEmpty()) {
        stage = Stage.AFTER_CLICK;
        delay = 0;
      }
      return;
    }
    if (stage == Stage.AFTER_CLICK) {
      if (++delay < 5) return;
      if (!menu.getCarried().isEmpty()) {
        cursorAnomaly = true;
        beginVerify();
        return;
      }
      int delta = counts(true).values().stream().mapToInt(Integer::intValue).sum() - batchBefore;
      if (delta != (deposit ? -batchAmount : batchAmount)) {
        beginVerify();
        return;
      }
      stage = Stage.MOVE;
      return;
    }
    if (planned >= wanted) {
      beginVerify();
      return;
    }
    if (!menu.getCarried().isEmpty()) {
      finish("失败：鼠标物品未归位，停止自动取放。");
      return;
    }
    Slot from = null;
    int fromId = -1, toId = -1, amount = 0;
    for (int i = 0; i < menu.slots.size() && from == null; i++) {
      Slot s = menu.slots.get(i);
      boolean player = PlayerSlots.isPlayer(s, mc().player.getInventory());
      ItemStack stack = s.getItem();
      if (player != deposit || !s.mayPickup(mc().player) || !Actions.match(stack, filter)) continue;
      if (player && PlayerSlots.slotIndex(s, mc().player.getInventory()) >= 36) continue;
      if (deposit
          && (filter.isBlank() || filter.equals("*"))
          && (NeoItemCompat.hasTag(stack) || stack.isDamageableItem())) continue;
      for (int j = 0; j < menu.slots.size(); j++) {
        Slot dest = menu.slots.get(j);
        boolean destPlayer = PlayerSlots.isPlayer(dest, mc().player.getInventory());
        if (destPlayer == deposit
            || destPlayer && PlayerSlots.slotIndex(dest, mc().player.getInventory()) >= 36
            || !dest.mayPlace(stack)) continue;
        ItemStack other = dest.getItem();
        if (!other.isEmpty() && !NeoItemCompat.isSameItemSameTags(stack, other)) continue;
        int maxCap =
            !destPlayer && ModMenuReceipts.isSophisticatedMenuClass(menu.getClass())
                ? dest.getMaxStackSize(stack)
                : Math.min(dest.getMaxStackSize(stack), stack.getMaxStackSize());
        int space = maxCap - other.getCount();
        if (space <= 0) continue;
        from = s;
        fromId = i;
        toId = j;
        amount = Math.min(Math.min(space, stack.getCount()), wanted - planned);
        break;
      }
    }
    if (from == null) {
      boolean available =
          menu.slots.stream()
              .anyMatch(
                  s ->
                      PlayerSlots.isPlayer(s, mc().player.getInventory()) == deposit
                          && s.mayPickup(mc().player)
                          && Actions.match(s.getItem(), filter));
      shortage = available ? (deposit ? "目标容器已满或没有允许放入的兼容槽位" : "背包已满或没有兼容槽位") : "源库存缺货：没有更多匹配物品";
      if (planned == 0) {
        int cSlots = 0, cEmpty = 0;
        for (var s : menu.slots) {
          if (!PlayerSlots.isPlayer(s, mc().player.getInventory())) {
            cSlots++;
            if (!s.hasItem()) cEmpty++;
          }
        }
        String targetKey = WorldMemory.key(dimension, pos.getX(), pos.getY(), pos.getZ());
        Actions.lastTransfer =
            new TransferReceipt(
                targetKey,
                filter,
                deposit,
                0,
                counts(false).values().stream().mapToInt(Integer::intValue).sum(),
                epoch);
        Store.save();
        mc().player.closeContainer();
        String fullHint =
            deposit && cSlots > 0 && cEmpty == 0
                ? " [CONTAINER_FULL] 容器剩余空槽 0/" + cSlots
                : "（容器剩余空槽 " + cEmpty + "/" + cSlots + "）";
        finish("未转移：" + shortage + fullHint + "；已确认本步转移0个，已更新容器记录。");
      } else beginVerify();
      return;
    }
    batchBefore = counts(true).values().stream().mapToInt(Integer::intValue).sum();
    batchAmount = amount;
    batchVariant = WorldSense.fingerprint(from.getItem());
    batchSourceCount = from.getItem().getCount();
    sourceSlot = fromId;
    plan.merge(batchVariant, amount, Integer::sum);
    planned += amount;
    clicks.add(new Click(fromId, 0, false));
    if (amount == from.getItem().getCount()) clicks.add(new Click(toId, 0, false));
    else for (int i = 0; i < amount; i++) clicks.add(new Click(toId, 1, false));
    clicks.add(new Click(fromId, 0, true));
    stage = Stage.CLICKS;
  }

  private int sourceSlot = -1;
  private boolean cursorAnomaly;
  private String shortage = "源物品不足或目标空间不足";

  private Map<String, Integer> counts(boolean player) {
    Map<String, Integer> result = new HashMap<>();
    for (var slot : mc().player.containerMenu.slots) {
      if (PlayerSlots.isPlayer(slot, mc().player.getInventory()) != player
          || player && PlayerSlots.slotIndex(slot, mc().player.getInventory()) >= 36) continue;
      var s = slot.getItem();
      if (Actions.match(s, filter))
        result.merge(WorldSense.fingerprint(s), s.getCount(), Integer::sum);
    }
    return result;
  }

  private void returnCursor() {
    var menu = mc().player.containerMenu;
    if (menu != ownedMenu
        || sourceSlot < 0
        || sourceSlot >= menu.slots.size()
        || menu.getCarried().isEmpty()) return;
    var cursor = menu.getCarried();
    if (sourceAccepts(menu, cursor)) {
      Actions.click(sourceSlot, 0, ContainerInput.PICKUP);
      return;
    }
    // The source holds a foreign stack: return to another empty slot on the same side instead.
    cursorAnomaly = true;
    if (!WorldSense.fingerprint(cursor).equals(batchVariant)) return;
    boolean sourcePlayer = PlayerSlots.isPlayer(menu.slots.get(sourceSlot), mc().player.getInventory());
    for (int i = 0; i < menu.slots.size(); i++) {
      var s = menu.slots.get(i);
      boolean player = PlayerSlots.isPlayer(s, mc().player.getInventory());
      if (player != sourcePlayer
          || player && PlayerSlots.slotIndex(s, mc().player.getInventory()) >= 36
          || s.hasItem()
          || !s.mayPlace(cursor)
          || Math.min(s.getMaxStackSize(cursor), cursor.getMaxStackSize()) < cursor.getCount())
        continue;
      Actions.click(i, 0, ContainerInput.PICKUP);
      return;
    }
  }

  private boolean sourceAccepts(AbstractContainerMenu menu, ItemStack cursor) {
    var source = menu.slots.get(sourceSlot);
    var in = source.getItem();
    return WorldSense.fingerprint(cursor).equals(batchVariant)
        && source.mayPlace(cursor)
        && (in.isEmpty() || NeoItemCompat.isSameItemSameTags(in, cursor))
        && Math.min(source.getMaxStackSize(cursor), cursor.getMaxStackSize()) - in.getCount()
            >= cursor.getCount();
  }

  private void beginVerify() {
    clicks.clear();
    returnCursor();
    delay = 0;
    if (fluent) {
      stage = Stage.CONFIRM;
      return;
    }
    mc().player.closeContainer();
    stage = Stage.CLOSE;
  }

  private void complete(TransferProof.Result proof, boolean reopened) {
    boolean verified = proof.verified() && !cursorAnomaly;
    String targetKey = WorldMemory.key(dimension, pos.getX(), pos.getY(), pos.getZ());
    if (verified)
      Actions.lastTransfer =
          new TransferReceipt(
              targetKey,
              filter,
              deposit,
              proof.moved(),
              counts(false).values().stream().mapToInt(Integer::intValue).sum(),
              epoch);
    if (verified) {
      issued.values().forEach(MaterialTransferOperation::confirm);
      WorldSense.rememberInventory(pos);
    }
    int cSlots = -1, cEmpty = -1;
    var activeMenu = mc().player != null ? mc().player.containerMenu : null;
    if (activeMenu != null) {
      cSlots = 0;
      cEmpty = 0;
      for (var s : activeMenu.slots) {
        if (!PlayerSlots.isPlayer(s, mc().player.getInventory())) {
          cSlots++;
          if (!s.hasItem()) cEmpty++;
        }
      }
    }
    mc().player.closeContainer();
    Store.save();
    finish(
        ToolResultLedger.containerReceiptJson(
            verified,
            deposit,
            reopened,
            cursorAnomaly,
            proof.moved(),
            wanted,
            filter,
            targetKey,
            shortage,
            cSlots,
            cEmpty));
  }

  private MaterialTransferOperation operation(String variant) {
    return new MaterialTransferOperation(dimension, variant, "CONTAINER", pos, deposit);
  }

  private boolean reconcile(String variant) {
    var operation = operation(variant);
    var old = operation.pending();
    if (old == null) return false;
    if (!operation.canReconcile(old)) {
      finish("部分完成：原操作 " + operation.reference()
          + " 的原容器会话已失效或不匹配，请在工作台恢复记录核实；未再次派发");
      return true;
    }
    int verified = MaterialTransferProof.verifiedTransfer(old.get("step_count").getAsInt(),
        old.get("held_before").getAsInt(), beforePlayer.getOrDefault(variant, 0),
        old.get("source_before").getAsLong(), beforeBox.getOrDefault(variant, 0), deposit);
    var ref = operation.reference();
    if (verified > 0) {
      operation.confirm();
      finish("已核实原操作 " + ref + " 的 " + verified + " 个物品。本次未派发新转移。");
    } else {
      finish("部分完成：原操作 " + ref + " 缺少双侧证据，仍待核实。");
    }
    return true;
  }

  @Override
  void stop() {
    if (hand != null) hand.stop();
    clicks.clear();
    nav.stop();
    // Closing returns a carried stack through vanilla's server handling. Never send a new click on
    // F9.
    if (mc().player != null && mc().player.containerMenu == ownedMenu) mc().player.closeContainer();
    super.stop();
  }

  @Override
  String interrupted() {
    return planned > 0 ? "容器任务已中断：可能已有部分物品转移；没有完成重开核对，请检查双方实际数量。" : "";
  }
}
