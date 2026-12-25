package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;

/**
 * Atomic 3x3 / 2x2 manual grid crafting tool for complex or modded recipes where {@code craft_item}
 * planner search fails or stalls. Pre-checks materials and bag capacity before opening any screen,
 * clears leftover grid slots, places via {@link GridFillPlanner}, verifies slot 0, extracts output
 * with QUICK_MOVE + PICKUP fallback, stows cursor, and cleans up the grid.
 */
final class CraftGridJob extends Actions.Job {
  private enum Phase {
    PREFLIGHT,
    OPEN_MENU,
    WAIT_MENU_SYNC,
    CLEAR_GRID,
    FILL_GRID,
    WAIT_FILL_SYNC,
    VERIFY_OUTPUT,
    EXTRACT_OUTPUT,
    WAIT_EXTRACT_SYNC,
    PICKUP_FALLBACK,
    WAIT_PICKUP_SYNC,
    WAIT_STOW_SYNC,
    CLEANUP_GRID,
    DONE
  }

  private final CraftGridArgs.Request req;
  private final Navigator nav = new Navigator();
  private final Map<Integer, String> targetSlotFp = new LinkedHashMap<>();
  private final Map<String, Integer> perBatchInputs = new LinkedHashMap<>();
  private Phase phase = Phase.PREFLIGHT;
  private BlockPos tablePos;
  private AbstractContainerMenu ownedMenu;
  private boolean openedByJob, shouldClose, usingDrag, dragFallbackUsed, extractionFallbackUsed;
  private boolean navStarted, waitSync;
  private int remainingTimes, confirmedTimes, totalCrafted, batchSize, totalClicks, totalSyncs;
  private int waitTicks, rounds, pickupRemaining, cursorChunkPicked, stowRetries;
  private long revision, targetContentRev;
  private String outputFp = "", outputItemId = "", finishReason = "", finishCode = "NONE";
  private ItemStack expectedOutput = ItemStack.EMPTY;
  private Map<String, Integer> beforeTake = Map.of();
  private List<GridFillPlanner.ClickGroup> clickGroups = List.of();
  private int groupIdx;
  private HandPreparation hand;
  private int openDelay;

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  CraftGridJob(JsonObject args, Consumer<String> done) {
    super(done);
    this.req = CraftGridArgs.parse(args);
    this.remainingTimes = req.times();
  }

  static boolean isContentSyncSettled(
      long currentContentRev, long requiredContentRev, boolean synchronizedNow) {
    return synchronizedNow && currentContentRev >= requiredContentRev;
  }

  private void requestFreshContentSync() {
    revision = MenuContext.revision();
    long currentContent = MenuContext.contentRevision();
    if (MenuRefresh.request()) {
      targetContentRev = Math.max(targetContentRev, currentContent) + 1;
    } else {
      targetContentRev = currentContent;
    }
    waitTicks = 0;
  }

  private int gridEnd(AbstractContainerMenu m) {
    return m instanceof CraftingMenu ? 9 : 4;
  }

  private Map<Integer, String> effectiveSlots(AbstractContainerMenu m) {
    return m instanceof CraftingMenu ? req.slots() : CraftGridArgs.mapTo2x2Slots(req.slots());
  }

  private static Map<String, Integer> bagCountsByFp() {
    var mc = mc();
    Map<String, Integer> out = new LinkedHashMap<>();
    if (mc.player == null) return out;
    for (var s : mc.player.containerMenu.slots) {
      if (PlayerSlots.isPlayerMainOrHotbar(s, mc.player.getInventory()) && !s.getItem().isEmpty()) {
        out.merge(WorldSense.fingerprint(s.getItem()), s.getItem().getCount(), Integer::sum);
      }
    }
    return out;
  }

  private BlockPos findNearestTable(int radius) {
    var mc = mc();
    BlockPos center = mc.player.blockPosition();
    BlockPos best = null;
    double bestDist = Double.MAX_VALUE;
    for (int dx = -radius; dx <= radius; dx++) {
      for (int dy = -4; dy <= 4; dy++) {
        for (int dz = -radius; dz <= radius; dz++) {
          BlockPos p = center.offset(dx, dy, dz);
          if (!mc.level.hasChunkAt(p)) continue;
          if (mc.level.getBlockState(p).is(Blocks.CRAFTING_TABLE)) {
            double d = p.distSqr(center);
            if (d < bestDist) {
              bestDist = d;
              best = p.immutable();
            }
          }
        }
      }
    }
    return best;
  }

  @Override
  void tick() {
    if (++ticks > 1200) {
      finishJson("partial", false, "CRAFT_GRID_TIMEOUT", "部分完成：[CRAFT_GRID_TIMEOUT] craft_grid 超时，已保留现场");
      return;
    }
    var mc = mc();
    if (mc.player == null || mc.level == null) {
      finishJson("failed", false, "NO_WORLD", "失败：世界未就绪");
      return;
    }
    Actions.status = "手摆合成 · 已完成 " + confirmedTimes + "/" + req.times() + " · " + phase;

    switch (phase) {
      case PREFLIGHT -> tickPreflight(mc);
      case OPEN_MENU -> tickOpenMenu(mc);
      case WAIT_MENU_SYNC -> tickWaitMenuSync(mc);
      case CLEAR_GRID -> tickClearGrid(mc, false);
      case FILL_GRID -> tickFillGrid(mc);
      case WAIT_FILL_SYNC -> tickWaitFillSync(mc);
      case VERIFY_OUTPUT -> tickVerifyOutput(mc);
      case EXTRACT_OUTPUT -> tickExtractOutput(mc);
      case WAIT_EXTRACT_SYNC -> tickWaitExtractSync(mc);
      case PICKUP_FALLBACK -> tickPickupFallback(mc);
      case WAIT_PICKUP_SYNC -> tickWaitPickupSync(mc);
      case WAIT_STOW_SYNC -> tickWaitStowSync(mc);
      case CLEANUP_GRID -> tickClearGrid(mc, true);
      case DONE -> finishJson(
          confirmedTimes >= req.times() ? "verified" : (confirmedTimes > 0 ? "partial" : "failed"),
          confirmedTimes >= req.times(),
          finishCode,
          finishReason);
    }
  }

  private void tickPreflight(Minecraft mc) {
    // Resolve slot filters to concrete inventory fingerprints and check raw bag capacity first.
    Map<String, Integer> needByFilter = new LinkedHashMap<>();
    for (String filter : req.slots().values()) needByFilter.merge(filter, 1, Integer::sum);

    Map<String, Integer> availableByFp = new LinkedHashMap<>();
    List<InventoryCapacityPlanner.BagSlot> bagSlots = new ArrayList<>();
    for (int i = 0; i < 36; i++) {
      ItemStack st = mc.player.getInventory().getItem(i);
      String fp = st.isEmpty() ? "" : WorldSense.fingerprint(st);
      if (!fp.isEmpty()) availableByFp.merge(fp, st.getCount(), Integer::sum);
      bagSlots.add(
          new InventoryCapacityPlanner.BagSlot(
              i, fp, st.getCount(), Math.max(1, st.getMaxStackSize()), false, 0));
    }

    Map<String, Integer> consumedFps = new LinkedHashMap<>();
    Map<String, String> filterToFp = new LinkedHashMap<>();
    for (var e : needByFilter.entrySet()) {
      String filter = e.getKey();
      int need = e.getValue();
      String chosenFp = "";
      int chosenCount = 0;
      for (int i = 0; i < 36; i++) {
        ItemStack st = mc.player.getInventory().getItem(i);
        if (st.isEmpty() || !Actions.match(st, filter)) continue;
        String fp = WorldSense.fingerprint(st);
        int avail = availableByFp.getOrDefault(fp, 0) - consumedFps.getOrDefault(fp, 0);
        if (avail >= need && avail > chosenCount) {
          chosenFp = fp;
          chosenCount = avail;
        }
      }
      if (chosenFp.isEmpty()) {
        finishJson(
            "failed",
            false,
            "CRAFT_MATERIALS",
            "失败：[CRAFT_MATERIALS] 背包缺少满足 " + filter + "×" + need + " 的材料，未打开合成界面");
        return;
      }
      filterToFp.put(filter, chosenFp);
      consumedFps.merge(chosenFp, need, Integer::sum);
    }

    // Check output space before opening any screen.
    if (!req.outputItem().isBlank()) {
      int outMax = 64;
      String outFp = req.outputItem();
      for (int i = 0; i < 36; i++) {
        ItemStack st = mc.player.getInventory().getItem(i);
        if (!st.isEmpty() && Actions.match(st, req.outputItem())) {
          outFp = WorldSense.fingerprint(st);
          outMax = Math.max(1, st.getMaxStackSize());
          break;
        }
      }
      var report =
          InventoryCapacityPlanner.simulateOccupancy(
              bagSlots,
              consumedFps,
              List.of(new InventoryCapacityPlanner.ItemSpec(outFp, 1, outMax)),
              List.of(),
              null);
      if (!report.fits()) {
        finishJson(
            "failed",
            false,
            "BAG_FULL",
            "失败：[BAG_FULL] 背包已满且无法容纳 " + req.outputItem() + "，未打开合成界面");
        return;
      }
    } else {
      boolean hasEmptyOrFreed = false;
      for (var s : bagSlots) {
        if (s.count() == 0) {
          hasEmptyOrFreed = true;
          break;
        }
        int used = consumedFps.getOrDefault(s.fingerprint(), 0);
        if (used >= s.count()) {
          hasEmptyOrFreed = true;
          break;
        }
      }
      if (!hasEmptyOrFreed) {
        finishJson(
            "failed",
            false,
            "BAG_FULL",
            "失败：[BAG_FULL] 背包已满（36/36），请先整理或存入部分物品，未打开合成界面");
        return;
      }
    }

    // Decide whether to reuse an already-open crafting screen, open a table, or open 2x2 inventory.
    AbstractContainerMenu cur = mc.player.containerMenu;
    if (mc.gui.screen() instanceof AbstractContainerScreen<?>
        && cur instanceof CraftingMenu
        && (!req.hasTablePos() || MenuContext.matches(new BlockPos(req.tx(), req.ty(), req.tz())))) {
      ownedMenu = cur;
      openedByJob = false;
      shouldClose = req.explicitCloseAfter() && req.closeAfter();
      phase = Phase.WAIT_MENU_SYNC;
      requestFreshContentSync();
      return;
    }

    if (req.hasTablePos()) {
      tablePos = new BlockPos(req.tx(), req.ty(), req.tz());
      openedByJob = true;
      shouldClose = !req.explicitCloseAfter() || req.closeAfter();
      phase = Phase.OPEN_MENU;
      return;
    }

    boolean needs3x3 = !CraftGridArgs.fits2x2(req.slots());
    BlockPos near = findNearestTable(12);
    if (needs3x3 || (near != null && ! (cur instanceof InventoryMenu))) {
      if (near == null && needs3x3) {
        finishJson(
            "failed",
            false,
            "NO_CRAFTING_TABLE",
            "失败：[NO_CRAFTING_TABLE] 需要 3×3 工作台，附近 12 格内未找到；请传 table_pos 或放置工作台");
        return;
      }
      if (near != null) {
        tablePos = near;
        openedByJob = true;
        shouldClose = !req.explicitCloseAfter() || req.closeAfter();
        phase = Phase.OPEN_MENU;
        return;
      }
    }

    if (mc.gui.screen() instanceof InventoryScreen && cur instanceof InventoryMenu) {
      ownedMenu = cur;
      openedByJob = false;
      shouldClose = req.explicitCloseAfter() && req.closeAfter();
    } else {
      mc.gui.setScreen(new InventoryScreen(mc.player));
      ownedMenu = mc.player.inventoryMenu;
      openedByJob = true;
      shouldClose = !req.explicitCloseAfter() || req.closeAfter();
    }
    phase = Phase.WAIT_MENU_SYNC;
    requestFreshContentSync();
  }

  private void tickOpenMenu(Minecraft mc) {
    if (tablePos == null || !mc.level.hasChunkAt(tablePos)) {
      finishJson("failed", false, "UNLOADED_TARGET", "失败：[UNLOADED_TARGET] 工作台坐标未加载");
      return;
    }
    if (!mc.level.getBlockState(tablePos).is(Blocks.CRAFTING_TABLE)) {
      finishJson("failed", false, "NOT_CRAFTING_TABLE", "失败：[NOT_CRAFTING_TABLE] 指定坐标不是工作台");
      return;
    }
    if (mc.player.containerMenu instanceof CraftingMenu && MenuContext.matches(tablePos)) {
      ownedMenu = mc.player.containerMenu;
      phase = Phase.WAIT_MENU_SYNC;
      requestFreshContentSync();
      return;
    }
    if (Reach.interact(tablePos) == null) {
      if (!navStarted) {
        navStarted = true;
        if (!nav.startForInteraction(tablePos)) {
          finishJson("failed", false, "OUT_OF_REACH", "失败：" + nav.error());
          return;
        }
      }
      int r = nav.tick();
      if (r < 0) {
        finishJson("failed", false, "OUT_OF_REACH", "失败：" + nav.error());
      }
      return;
    }
    nav.stop();
    if (hand == null) hand = new HandPreparation(tablePos);
    int hr = hand.tick();
    if (hr < 0) {
      finishJson("failed", false, "HAND_PREP", "失败：" + hand.error);
      return;
    }
    if (hr == 0) return;
    if (openDelay++ % 20 == 0) Actions.open(tablePos);
    if (openDelay > 100) {
      finishJson("failed", false, "OPEN_FAILED", "失败：工作台 5 秒内未打开");
    }
  }

  private void tickWaitMenuSync(Minecraft mc) {
    if (ownedMenu == null || mc.player.containerMenu != ownedMenu) {
      finishJson("failed", false, "MENU_CHANGED", "失败：合成界面意外切换");
      return;
    }
    if (isContentSyncSettled(
        MenuContext.contentRevision(), targetContentRev, MenuContext.synchronizedNow())) {
      phase = Phase.CLEAR_GRID;
      waitSync = false;
      waitTicks = 0;
      return;
    }
    if (++waitTicks == 25 || waitTicks == 55) MenuRefresh.request();
    if (waitTicks > 80) {
      finishJson("failed", false, "MENU_SYNC_TIMEOUT", "失败：[MENU_SYNC_TIMEOUT] 合成界面未同步");
    }
  }

  private void tickClearGrid(Minecraft mc, boolean finalCleanup) {
    AbstractContainerMenu m = mc.player.containerMenu;
    if (m != ownedMenu) {
      finishJson("partial", false, "MENU_CHANGED", "部分完成：清格期间界面切换");
      return;
    }
    if (waitSync) {
      if (isContentSyncSettled(
          MenuContext.contentRevision(), targetContentRev, MenuContext.synchronizedNow())) {
        totalSyncs++;
        waitSync = false;
        waitTicks = 0;
      } else {
        if (++waitTicks == 25 || waitTicks == 55) MenuRefresh.request();
        if (waitTicks > 80) {
          finishJson("partial", false, "MENU_SYNC_TIMEOUT", "部分完成：[MENU_SYNC_TIMEOUT] 清格等待同步超时");
        }
        return;
      }
    }
    if (!m.getCarried().isEmpty()) {
      int stowSlot = MenuClickJob.stowPlan(m, m.getCarried()).slot();
      if (stowSlot < 0) {
        finishJson("partial", false, "BAG_FULL", "部分完成：[BAG_FULL] 无法收回鼠标物品，保留界面");
        return;
      }
      Actions.click(stowSlot, 0, ContainerInput.PICKUP);
      totalClicks++;
      GuiContext.invalidate();
      requestFreshContentSync();
      waitSync = true;
      return;
    }
    int end = gridEnd(m);
    for (int i = 1; i <= end; i++) {
      if (m.getSlot(i).hasItem()) {
        Actions.click(i, 0, ContainerInput.QUICK_MOVE);
        totalClicks++;
        GuiContext.invalidate();
        requestFreshContentSync();
        waitSync = true;
        return;
      }
    }
    if (finalCleanup) {
      phase = Phase.DONE;
    } else {
      phase = Phase.FILL_GRID;
      waitTicks = 0;
    }
  }

  private void tickFillGrid(Minecraft mc) {
    AbstractContainerMenu m = mc.player.containerMenu;
    if (m != ownedMenu) {
      finishJson("partial", false, "MENU_CHANGED", "部分完成：摆料前界面改变");
      return;
    }
    if (++rounds > 16) {
      finishCode = "MAX_ROUNDS";
      finishReason = "部分完成：超过 16 轮合成上限";
      phase = Phase.CLEANUP_GRID;
      return;
    }
    Map<Integer, String> eff = effectiveSlots(m);
    targetSlotFp.clear();
    perBatchInputs.clear();
    Map<String, String> chosenByFilter = new LinkedHashMap<>();
    Map<String, Integer> bagFpAvail = bagCountsByFp();
    Map<String, Integer> reservedUse = new LinkedHashMap<>();
    for (var e : eff.entrySet()) {
      String filter = e.getValue();
      String fp = chosenByFilter.get(filter);
      if (fp == null) {
        int bestAvail = 0;
        for (int n = 0; n < m.slots.size(); n++) {
          var slot = m.getSlot(n);
          if (!PlayerSlots.isPlayerMainOrHotbar(slot, mc.player.getInventory())) continue;
          ItemStack st = slot.getItem();
          if (st.isEmpty() || !Actions.match(st, filter)) continue;
          String cand = WorldSense.fingerprint(st);
          int avail = bagFpAvail.getOrDefault(cand, 0) - reservedUse.getOrDefault(cand, 0);
          if (avail > bestAvail) {
            bestAvail = avail;
            fp = cand;
          }
        }
        if (fp == null) {
          if (confirmedTimes > 0) {
            finishCode = "NONE";
            finishReason = "成功：已按当前材料合成 " + confirmedTimes + " 次（材料已用尽）";
          } else {
            finishCode = "CRAFT_MATERIALS";
            finishReason = "失败：[CRAFT_MATERIALS] 缺少 " + filter;
          }
          phase = Phase.CLEANUP_GRID;
          return;
        }
        chosenByFilter.put(filter, fp);
      }
      targetSlotFp.put(e.getKey(), fp);
      perBatchInputs.merge(fp, 1, Integer::sum);
      reservedUse.merge(fp, 1, Integer::sum);
    }

    int maxBatches = remainingTimes;
    for (var e : perBatchInputs.entrySet()) {
      maxBatches = Math.min(maxBatches, bagFpAvail.getOrDefault(e.getKey(), 0) / Math.max(1, e.getValue()));
    }
    if (maxBatches < 1) {
      finishCode = confirmedTimes > 0 ? "NONE" : "CRAFT_MATERIALS";
      finishReason = confirmedTimes > 0 ? "成功：已完成 " + confirmedTimes + " 次" : "失败：[CRAFT_MATERIALS] 材料不足";
      phase = Phase.CLEANUP_GRID;
      return;
    }

    Map<Integer, GridFillPlanner.SlotState> states = new LinkedHashMap<>();
    List<Integer> authBagSlots = new ArrayList<>();
    for (int i = 1; i <= gridEnd(m); i++) {
      var s = m.getSlot(i);
      ItemStack st = s.getItem();
      states.put(
          i,
          new GridFillPlanner.SlotState(
              i,
              st.isEmpty() ? "" : WorldSense.fingerprint(st),
              st.getCount(),
              64,
              Math.min(64, s.getMaxStackSize()),
              m.canDragTo(s),
              true,
              s.mayPickup(mc.player),
              true,
              false));
    }
    for (int n = 0; n < m.slots.size(); n++) {
      var s = m.getSlot(n);
      if (!PlayerSlots.isPlayerMainOrHotbar(s, mc.player.getInventory())) continue;
      ItemStack st = s.getItem();
      String fp = st.isEmpty() ? "" : WorldSense.fingerprint(st);
      if (s.mayPickup(mc.player) && s.mayPlace(st)) authBagSlots.add(n);
      states.put(
          n,
          new GridFillPlanner.SlotState(
              n,
              fp,
              st.getCount(),
              Math.max(1, st.getMaxStackSize()),
              s.getMaxStackSize(),
              m.canDragTo(s),
              true,
              s.mayPickup(mc.player),
              s.mayPlace(st),
              false));
    }

    boolean allowDrag = Store.config.craftGestures && !dragFallbackUsed;
    Map<String, List<Integer>> fpCells = new LinkedHashMap<>();
    for (var e : targetSlotFp.entrySet()) {
      fpCells.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
    }
    for (int tryB = maxBatches; tryB >= 1; tryB--) {
      Map<Integer, GridFillPlanner.SlotState> working = new LinkedHashMap<>(states);
      List<GridFillPlanner.ClickGroup> all = new ArrayList<>();
      boolean anyDrag = false;
      boolean ok = true;
      for (var entry : fpCells.entrySet()) {
        String fp = entry.getKey();
        List<Integer> srcs = new ArrayList<>();
        for (int n : authBagSlots) {
          var st = working.get(n);
          if (st != null && st.count() > 0 && fp.equals(st.fingerprint())) srcs.add(n);
        }
        Map<Integer, Integer> targets = new LinkedHashMap<>();
        for (int c : entry.getValue()) targets.put(c, tryB);
        var plan = GridFillPlanner.planExact(working, srcs, targets, fp, allowDrag);
        if (!plan.feasible()) {
          ok = false;
          break;
        }
        all.addAll(plan.groups());
        anyDrag |= plan.usedDrag();
        for (var upd : plan.finalCounts().entrySet()) {
          var old = working.get(upd.getKey());
          if (old != null && old.count() != upd.getValue()) {
            int c = upd.getValue();
            working.put(
                upd.getKey(),
                new GridFillPlanner.SlotState(
                    old.slot(),
                    c == 0 ? "" : fp,
                    c,
                    old.maxStack(),
                    old.slotLimit(),
                    old.draggable(),
                    old.visible(),
                    old.allowPickup(),
                    old.allowPlace(),
                    old.protectedSlot()));
          }
        }
      }
      if (ok && !all.isEmpty()) {
        batchSize = tryB;
        clickGroups = all;
        groupIdx = 0;
        usingDrag = anyDrag;
        dispatchNextGroup(m);
        return;
      }
    }
    finishCode = "CRAFT_PLAN_FAILED";
    finishReason = "失败：[CRAFT_PLAN_FAILED] 无法生成安全的精准摆料方案";
    phase = Phase.CLEANUP_GRID;
  }

  private void dispatchNextGroup(AbstractContainerMenu m) {
    var group = clickGroups.get(groupIdx);
    for (var c : group.clicks()) {
      Actions.click(c.slot(), c.button(), ContainerInput.valueOf(c.type()));
      totalClicks++;
    }
    GuiContext.invalidate();
    requestFreshContentSync();
    phase = Phase.WAIT_FILL_SYNC;
  }

  private void tickWaitFillSync(Minecraft mc) {
    AbstractContainerMenu m = mc.player.containerMenu;
    if (m != ownedMenu) {
      finishJson("partial", false, "MENU_CHANGED", "部分完成：摆料期间界面改变");
      return;
    }
    if (isContentSyncSettled(
        MenuContext.contentRevision(), targetContentRev, MenuContext.synchronizedNow())) {
      totalSyncs++;
      var g = clickGroups.get(groupIdx);
      String mismatch = "";
      if (g.requiresEmptyCursorAfter() && !m.getCarried().isEmpty()) {
        mismatch =
            "cursor="
                + BuiltInRegistries.ITEM.getKey(m.getCarried().getItem())
                + "×"
                + m.getCarried().getCount();
      } else {
        for (var e : g.expectedAfter().entrySet()) {
          int actual = m.getSlot(e.getKey()).getItem().getCount();
          if (actual != e.getValue()) {
            mismatch =
                "slot="
                    + e.getKey()
                    + " expected="
                    + e.getValue()
                    + " actual="
                    + actual
                    + " cursor="
                    + (m.getCarried().isEmpty()
                        ? "empty"
                        : BuiltInRegistries.ITEM.getKey(m.getCarried().getItem())
                            + "×"
                            + m.getCarried().getCount());
            break;
          }
        }
      }
      if (!mismatch.isEmpty()) {
        if (usingDrag && !dragFallbackUsed) {
          dragFallbackUsed = true;
          waitSync = false;
          waitTicks = 0;
          phase = Phase.CLEAR_GRID;
          return;
        }
        finishCode = "CRAFT_CHANGED";
        finishReason =
            "部分完成：[CRAFT_CHANGED] 摆料同步与预期不一致（group="
                + groupIdx
                + " "
                + mismatch
                + " contentRev="
                + MenuContext.contentRevision()
                + " rev="
                + MenuContext.revision()
                + "），已清格保留现场";
        phase = Phase.CLEANUP_GRID;
        return;
      }
      groupIdx++;
      if (groupIdx < clickGroups.size()) {
        dispatchNextGroup(m);
      } else {
        waitTicks = 0;
        phase = Phase.VERIFY_OUTPUT;
      }
      return;
    }
    if (++waitTicks == 25 || waitTicks == 55) MenuRefresh.request();
    if (waitTicks > 80) {
      finishCode = "MENU_SYNC_TIMEOUT";
      finishReason = "部分完成：[MENU_SYNC_TIMEOUT] 摆料等待同步超时";
      phase = Phase.CLEANUP_GRID;
    }
  }

  private void tickVerifyOutput(Minecraft mc) {
    AbstractContainerMenu m = mc.player.containerMenu;
    if (m != ownedMenu) {
      finishJson("partial", false, "MENU_CHANGED", "部分完成：核验输出期间界面改变");
      return;
    }
    if (MenuContext.contentRevision() < targetContentRev) {
      if (++waitTicks == 25 || waitTicks == 55) MenuRefresh.request();
      if (waitTicks > 80) {
        finishCode = "MENU_SYNC_TIMEOUT";
        finishReason = "部分完成：[MENU_SYNC_TIMEOUT] 核验输出等待同步超时";
        phase = Phase.CLEANUP_GRID;
      }
      return;
    }
    ItemStack slot0 = m.getSlot(0).getItem();
    if (slot0.isEmpty()) {
      if (++waitTicks == 8 || waitTicks == 16) requestFreshContentSync();
      if (waitTicks > 24) {
        finishCode = "CRAFT_NO_OUTPUT";
        finishReason = "失败：[CRAFT_NO_OUTPUT] 摆料后输出槽 0 为空（请核对配方形状或材料）";
        phase = Phase.CLEANUP_GRID;
      }
      return;
    }
    if (!req.outputItem().isBlank() && !Actions.match(slot0, req.outputItem())) {
      String actualId = BuiltInRegistries.ITEM.getKey(slot0.getItem()).toString();
      finishCode = "CRAFT_OUTPUT_MISMATCH";
      finishReason =
          "失败：[CRAFT_OUTPUT_MISMATCH] 预期 " + req.outputItem() + "，实际槽0为 " + actualId;
      phase = Phase.CLEANUP_GRID;
      return;
    }
    expectedOutput = slot0.copy();
    outputFp = WorldSense.fingerprint(expectedOutput);
    outputItemId = BuiltInRegistries.ITEM.getKey(expectedOutput.getItem()).toString();
    beforeTake = bagCountsByFp();
    extractionFallbackUsed = false;
    phase = Phase.EXTRACT_OUTPUT;
  }

  private void tickExtractOutput(Minecraft mc) {
    AbstractContainerMenu m = mc.player.containerMenu;
    if (batchSize == 1 || expectedOutput.getMaxStackSize() > 1) {
      Actions.click(0, 0, ContainerInput.QUICK_MOVE);
      totalClicks++;
      GuiContext.invalidate();
      requestFreshContentSync();
      phase = Phase.WAIT_EXTRACT_SYNC;
    } else {
      pickupRemaining = batchSize;
      cursorChunkPicked = 0;
      stowRetries = 0;
      phase = Phase.PICKUP_FALLBACK;
    }
  }

  private void tickWaitExtractSync(Minecraft mc) {
    AbstractContainerMenu m = mc.player.containerMenu;
    if (isContentSyncSettled(
        MenuContext.contentRevision(), targetContentRev, MenuContext.synchronizedNow())) {
      totalSyncs++;
      if (!m.getCarried().isEmpty()) {
        stowRetries = 0;
        phase = Phase.WAIT_STOW_SYNC;
        waitSync = false;
        return;
      }
      int gained = bagCountsByFp().getOrDefault(outputFp, 0) - beforeTake.getOrDefault(outputFp, 0);
      if (gained > 0) {
        int outPerBatch = Math.max(1, expectedOutput.getCount());
        int timesDone = Math.max(1, Math.min(batchSize, gained / outPerBatch));
        confirmedTimes += timesDone;
        remainingTimes = Math.max(0, remainingTimes - timesDone);
        totalCrafted += gained;
        if (remainingTimes > 0) {
          phase = Phase.CLEAR_GRID;
          waitSync = false;
          waitTicks = 0;
        } else {
          finishCode = "NONE";
          finishReason = "成功：手摆合成已核验 " + outputItemId + " ×" + totalCrafted;
          phase = Phase.CLEANUP_GRID;
        }
        return;
      }
      if (!extractionFallbackUsed && m.getSlot(0).hasItem()) {
        extractionFallbackUsed = true;
        pickupRemaining = batchSize;
        cursorChunkPicked = 0;
        stowRetries = 0;
        phase = Phase.PICKUP_FALLBACK;
        return;
      }
      finishCode = "BAG_FULL";
      finishReason = "部分完成：[BAG_FULL] 取出输出未产生新增库存，保留现场";
      phase = Phase.CLEANUP_GRID;
      return;
    }
    if (++waitTicks == 25 || waitTicks == 55) MenuRefresh.request();
    if (waitTicks > 80) {
      finishCode = "MENU_SYNC_TIMEOUT";
      finishReason = "部分完成：[MENU_SYNC_TIMEOUT] 取出输出等待同步超时";
      phase = Phase.CLEANUP_GRID;
    }
  }

  private void tickPickupFallback(Minecraft mc) {
    AbstractContainerMenu m = mc.player.containerMenu;
    int maxOnCursor = Math.max(1, expectedOutput.getMaxStackSize() / Math.max(1, expectedOutput.getCount()));
    ItemStack carried = m.getCarried();
    boolean canPick =
        pickupRemaining > 0
            && cursorChunkPicked < maxOnCursor
            && m.getSlot(0).hasItem()
            && (carried.isEmpty()
                || (ItemStack.isSameItemSameComponents(carried, expectedOutput)
                    && carried.getCount() + expectedOutput.getCount() <= expectedOutput.getMaxStackSize()));
    if (canPick) {
      Actions.click(0, 0, ContainerInput.PICKUP);
      totalClicks++;
      pickupRemaining--;
      cursorChunkPicked++;
      GuiContext.invalidate();
      requestFreshContentSync();
      phase = Phase.WAIT_PICKUP_SYNC;
      return;
    }
    if (!carried.isEmpty()) {
      waitSync = false;
      phase = Phase.WAIT_STOW_SYNC;
      return;
    }
    int gained = bagCountsByFp().getOrDefault(outputFp, 0) - beforeTake.getOrDefault(outputFp, 0);
    if (gained > 0) {
      int outPerBatch = Math.max(1, expectedOutput.getCount());
      int timesDone = Math.max(1, Math.min(batchSize, gained / outPerBatch));
      confirmedTimes += timesDone;
      remainingTimes = Math.max(0, remainingTimes - timesDone);
      totalCrafted += gained;
      if (remainingTimes > 0) {
        phase = Phase.CLEAR_GRID;
        waitSync = false;
        waitTicks = 0;
        return;
      }
      finishCode = "NONE";
      finishReason = "成功：手摆合成已核验 " + outputItemId + " ×" + totalCrafted;
    } else {
      finishCode = "EXTRACT_FAILED";
      finishReason = "部分完成：PICKUP 取出未产生新增库存";
    }
    phase = Phase.CLEANUP_GRID;
  }

  private void tickWaitPickupSync(Minecraft mc) {
    if (isContentSyncSettled(
        MenuContext.contentRevision(), targetContentRev, MenuContext.synchronizedNow())) {
      totalSyncs++;
      phase = Phase.PICKUP_FALLBACK;
      return;
    }
    if (++waitTicks == 25 || waitTicks == 55) MenuRefresh.request();
    if (waitTicks > 80) {
      finishCode = "MENU_SYNC_TIMEOUT";
      finishReason = "部分完成：[MENU_SYNC_TIMEOUT] PICKUP 同步超时";
      phase = Phase.CLEANUP_GRID;
    }
  }

  private void tickWaitStowSync(Minecraft mc) {
    AbstractContainerMenu m = mc.player.containerMenu;
    if (waitSync) {
      if (isContentSyncSettled(
          MenuContext.contentRevision(), targetContentRev, MenuContext.synchronizedNow())) {
        totalSyncs++;
        waitSync = false;
        if (!m.getCarried().isEmpty()) {
          if (++stowRetries > 4) {
            finishJson("partial", false, "BAG_FULL", "部分完成：[BAG_FULL] 收回产物后鼠标仍非空");
            return;
          }
          return;
        }
        cursorChunkPicked = 0;
        phase = Phase.PICKUP_FALLBACK;
        return;
      }
      if (++waitTicks == 25 || waitTicks == 55) MenuRefresh.request();
      if (waitTicks > 80) {
        finishJson("partial", false, "MENU_SYNC_TIMEOUT", "部分完成：收回产物同步超时");
      }
      return;
    }
    if (m.getCarried().isEmpty()) {
      cursorChunkPicked = 0;
      phase = Phase.PICKUP_FALLBACK;
      return;
    }
    int stowSlot = MenuClickJob.stowPlan(m, m.getCarried()).slot();
    if (stowSlot < 0) {
      finishJson("partial", false, "BAG_FULL", "部分完成：[BAG_FULL] 背包无可用空格存放产物");
      return;
    }
    Actions.click(stowSlot, 0, ContainerInput.PICKUP);
    totalClicks++;
    GuiContext.invalidate();
    requestFreshContentSync();
    waitSync = true;
  }

  private void finishJson(String status, boolean ok, String code, String msg) {
    var mc = mc();
    boolean gridCleared = true;
    boolean cursorEmpty = true;
    if (mc != null && mc.player != null && mc.player.containerMenu != null) {
      var m = mc.player.containerMenu;
      cursorEmpty = m.getCarried().isEmpty();
      if (m instanceof CraftingMenu || m instanceof InventoryMenu) {
        for (int i = 1; i <= gridEnd(m); i++) {
          if (m.getSlot(i).hasItem()) {
            gridCleared = false;
            break;
          }
        }
      }
      if (shouldClose && openedByJob && cursorEmpty && m == ownedMenu) {
        mc.player.closeContainer();
      }
    }
    JsonObject out = new JsonObject();
    out.addProperty("source", "craft_grid");
    out.addProperty("status", status);
    out.addProperty("business_success", ok);
    out.addProperty("reason_code", code);
    out.addProperty("crafted_item", outputItemId);
    out.addProperty("crafted_count", totalCrafted);
    out.addProperty("requested_times", req.times());
    out.addProperty("confirmed_times", confirmedTimes);
    out.addProperty("grid_cleared", gridCleared);
    out.addProperty("cursor_empty", cursorEmpty);
    out.addProperty("clicks", totalClicks);
    out.addProperty("syncs", totalSyncs);
    out.addProperty("summary", msg);
    finish(out.toString());
  }

  @Override
  void stop() {
    nav.stop();
    if (hand != null) hand.stop();
    super.stop();
  }

  @Override
  String interrupted() {
    return "手摆合成已中断；已完成 " + confirmedTimes + "/" + req.times() + " 次，请检查合成栏及鼠标。";
  }
}
