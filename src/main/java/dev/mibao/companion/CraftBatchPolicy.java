package dev.mibao.companion;

import java.util.*;
import java.util.function.IntConsumer;

/**
 * Pure planning and receipt rules for a single opened vanilla crafting grid. No Minecraft classes
 * are referenced so the packaged Forge JAR tests can exercise the same decisions as the runtime
 * executor.
 */
final class CraftBatchPolicy {
  record ExtractionDecision(String strategy, boolean allowFallback, String reason) {}

  record CoalescedPlan(
      int plannedBatches,
      Map<String, Integer> perBatchInputs,
      List<GridFillPlanner.ClickGroup> clickGroups,
      boolean usedDrag,
      String rejectReason) {}

  record CraftOutcome(
      boolean success,
      String statusCode,
      String message,
      int requestedBatches,
      int confirmedBatches,
      Map<String, Integer> consumed,
      Map<String, Integer> produced,
      Map<String, Integer> surplus,
      boolean gridEmpty,
      boolean cursorEmpty,
      int clicks,
      int syncs) {
    int producedCountFor(String itemIdOrFp) {
      if (itemIdOrFp == null || itemIdOrFp.isEmpty() || produced == null) return 0;
      if (produced.containsKey(itemIdOrFp)) return produced.get(itemIdOrFp);
      int total = 0;
      for (var e : produced.entrySet()) {
        if (e.getKey().equals(itemIdOrFp) || e.getKey().startsWith(itemIdOrFp + "#")) {
          total += e.getValue();
        }
      }
      return total;
    }
  }

  private CraftBatchPolicy() {}

  static ExtractionDecision decideExtractionAfterQuickMove(
      boolean hasFreshReceipt,
      boolean cursorEmpty,
      boolean gridUnchangedAtPlannedCount,
      boolean outputStillMatches,
      boolean inventoryUnchangedFromFilled,
      boolean fallbackAlreadyUsed) {
    if (hasFreshReceipt
        && cursorEmpty
        && gridUnchangedAtPlannedCount
        && outputStillMatches
        && inventoryUnchangedFromFilled
        && !fallbackAlreadyUsed) {
      return new ExtractionDecision(
          "PICKUP_CURSOR_STACK", true, "服务器确认QUICK_MOVE未生效，切换为PICKUP叠取一次");
    }
    if (!hasFreshReceipt) {
      return new ExtractionDecision("HALT", false, "未取得本次动作之后的新鲜服务器回执，禁止切换或重取");
    }
    return new ExtractionDecision("HALT", false, "存在部分或非预期变动，保留现场核对");
  }

  static boolean shouldFallbackFromDrag(
      boolean usingDrag,
      boolean dragFallbackUsed,
      boolean isCraftingMenu,
      boolean outputEmpty,
      boolean gridEmpty,
      boolean bagUnchanged,
      boolean sourcesUnchanged) {
    return usingDrag
        && !dragFallbackUsed
        && isCraftingMenu
        && outputEmpty
        && gridEmpty
        && bagUnchanged
        && sourcesUnchanged;
  }

  static CoalescedPlan planGridBatches(
      int requestedBatches,
      boolean multiBatchEnabled,
      boolean allowDrag,
      int outputPerBatch,
      int outputMaxStack,
      List<InventoryCapacityPlanner.BagSlot> bagSlots,
      Map<Integer, GridFillPlanner.SlotState> slotStates,
      Map<Integer, String> cellToFp,
      Map<String, Integer> perBatchInputs,
      List<Integer> authorizedBagSlots,
      String outputFp) {
    int cap = Math.max(1, requestedBatches);
    if (!multiBatchEnabled || outputMaxStack <= 1) cap = 1;

    Map<String, Integer> bagUsable = new LinkedHashMap<>();
    if (bagSlots != null) {
      for (var bs : bagSlots) {
        if (!bs.protectedSlot()
            && bs.count() > 0
            && bs.fingerprint() != null
            && !bs.fingerprint().isEmpty()) {
          int usable = Math.max(0, bs.count() - bs.reservedCount());
          bagUsable.merge(bs.fingerprint(), usable, Integer::sum);
        }
      }
    }
    if (perBatchInputs != null) {
      for (var e : perBatchInputs.entrySet()) {
        int avail = bagUsable.getOrDefault(e.getKey(), 0);
        int need = Math.max(1, e.getValue());
        cap = Math.min(cap, avail / need);
      }
    }
    for (int cell : cellToFp.keySet()) {
      var st = slotStates.get(cell);
      if (st == null || !st.writableTarget()) {
        return new CoalescedPlan(
            0, perBatchInputs, List.of(), false, "[CRAFT_GRID_BLOCKED] 合成格不可写入");
      }
      cap = Math.min(cap, st.effectiveCap());
    }
    if (cap >= 1 && bagSlots != null && !bagSlots.isEmpty()) {
      int bagCap =
          InventoryCapacityPlanner.maxCraftOutputBatches(
              bagSlots,
              perBatchInputs,
              new InventoryCapacityPlanner.ItemSpec(
                  outputFp, outputPerBatch, Math.max(1, outputMaxStack)),
              cap);
      if (bagCap <= 0) {
        return new CoalescedPlan(
            0,
            perBatchInputs,
            List.of(),
            false,
            "[CRAFT_BAG_CAPACITY] 背包没有可安全容纳成品的空间；先整理或暂存，绝不丢地");
      }
      cap = Math.min(cap, bagCap);
    }
    if (cap < 1) {
      return new CoalescedPlan(
          0, perBatchInputs, List.of(), false, "[CRAFT_MATERIALS] 可用普通材料或背包空间不足");
    }

    Map<String, List<Integer>> fpCells = new LinkedHashMap<>();
    for (var e : cellToFp.entrySet()) {
      fpCells.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
    }

    for (int tryBatches = cap; tryBatches >= 1; tryBatches--) {
      Map<Integer, GridFillPlanner.SlotState> working = new LinkedHashMap<>(slotStates);
      List<GridFillPlanner.ClickGroup> allGroups = new ArrayList<>();
      boolean anyDrag = false;
      boolean ok = true;
      for (var entry : fpCells.entrySet()) {
        String fp = entry.getKey();
        List<Integer> targetCells = entry.getValue();
        List<Integer> matchingSources = new ArrayList<>();
        for (int s : authorizedBagSlots) {
          var st = working.get(s);
          if (st != null
              && st.count() > 0
              && fp.equals(st.fingerprint())
              && st.allowPickup()
              && !st.protectedSlot()) {
            matchingSources.add(s);
          }
        }
        Map<Integer, Integer> targets = new LinkedHashMap<>();
        for (int cell : targetCells) targets.put(cell, tryBatches);
        GridFillPlanner.Plan p =
            GridFillPlanner.planExact(working, matchingSources, targets, fp, allowDrag);
        if (!p.feasible()) {
          ok = false;
          break;
        }
        allGroups.addAll(p.groups());
        anyDrag |= p.usedDrag();
        for (var upd : p.finalCounts().entrySet()) {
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
      if (ok && !allGroups.isEmpty()) {
        return new CoalescedPlan(tryBatches, perBatchInputs, List.copyOf(allGroups), anyDrag, "");
      }
    }
    return new CoalescedPlan(
        0, perBatchInputs, List.of(), false, "[CRAFT_PLAN_FAILED] 无法生成安全的精准摆料方案");
  }

  static CraftOutcome evaluateOutcome(
      int plannedBatches,
      Map<String, Integer> perBatchInputs,
      String outputFp,
      int outputPerBatch,
      Map<String, Integer> beforeBag,
      Map<String, Integer> actualBag,
      Map<Integer, Integer> remainingActiveCells,
      int totalActiveCells,
      boolean cursorEmpty,
      int clicks,
      int syncs,
      boolean fallbackUsed,
      String note) {
    return evaluateOutcome(
        plannedBatches,
        plannedBatches,
        perBatchInputs,
        outputFp,
        outputPerBatch,
        beforeBag,
        actualBag,
        remainingActiveCells,
        totalActiveCells,
        cursorEmpty,
        clicks,
        syncs,
        fallbackUsed,
        note);
  }

  static CraftOutcome evaluateOutcome(
      int requestedBatches,
      int plannedBatches,
      Map<String, Integer> perBatchInputs,
      String outputFp,
      int outputPerBatch,
      Map<String, Integer> beforeBag,
      Map<String, Integer> actualBag,
      Map<Integer, Integer> remainingActiveCells,
      int totalActiveCells,
      boolean cursorEmpty,
      int clicks,
      int syncs,
      boolean fallbackUsed,
      String note) {
    Set<String> involved = new HashSet<>(perBatchInputs.keySet());
    involved.add(outputFp);

    boolean allGridEmpty =
        remainingActiveCells.size() == totalActiveCells
            && remainingActiveCells.values().stream().allMatch(c -> c == 0);
    if (cursorEmpty && allGridEmpty) {
      Map<String, Integer> totalConsumed = new LinkedHashMap<>();
      perBatchInputs.forEach((k, v) -> totalConsumed.put(k, Math.multiplyExact(v, plannedBatches)));
      int producedTotal = Math.multiplyExact(plannedBatches, outputPerBatch);
      Map<String, Integer> surplus = computeSurplus(beforeBag, actualBag, totalConsumed, outputFp);
      try {
        var expected = ProductionProof.crafted(beforeBag, totalConsumed, outputFp, producedTotal);
        if (InventoryTolerance.confirms(expected, actualBag, involved)) {
          String msg =
              "成功：批量制作并核实 "
                  + plannedBatches
                  + " 批（总产出 ×"
                  + producedTotal
                  + "，点击="
                  + clicks
                  + "，同步="
                  + syncs
                  + "）；"
                  + (fallbackUsed ? "已降级恢复路径；" : "")
                  + note
                  + "相关材料与产物增量经服务器同步核对。";
          return new CraftOutcome(
              true,
              "VERIFIED",
              msg,
              requestedBatches,
              plannedBatches,
              Map.copyOf(totalConsumed),
              Map.of(outputFp, producedTotal),
              Map.copyOf(surplus),
              true,
              true,
              clicks,
              syncs);
        }
      } catch (IllegalArgumentException ignored) {
      }
    }

    int confirmed = 0;
    if (cursorEmpty && remainingActiveCells.size() == totalActiveCells) {
      for (int k = plannedBatches - 1; k >= 1; k--) {
        int expectedRemainingInCell = plannedBatches - k;
        boolean cellsMatch =
            remainingActiveCells.values().stream().allMatch(c -> c == expectedRemainingInCell);
        if (!cellsMatch) continue;
        int outDelta = actualBag.getOrDefault(outputFp, 0) - beforeBag.getOrDefault(outputFp, 0);
        if (outDelta != Math.multiplyExact(k, outputPerBatch)) continue;
        boolean inputsMatch = true;
        for (var e : perBatchInputs.entrySet()) {
          int expectedBagDrop = Math.multiplyExact(plannedBatches, e.getValue());
          int actualBagDrop = beforeBag.getOrDefault(e.getKey(), 0) - actualBag.getOrDefault(e.getKey(), 0);
          if (actualBagDrop != expectedBagDrop) {
            inputsMatch = false;
            break;
          }
        }
        if (inputsMatch) {
          confirmed = k;
          break;
        }
      }
    }

    Map<String, Integer> confirmedConsumed = new LinkedHashMap<>();
    Map<String, Integer> confirmedProduced = new LinkedHashMap<>();
    if (confirmed > 0) {
      final int doneBatches = confirmed;
      perBatchInputs.forEach((k, v) -> confirmedConsumed.put(k, Math.multiplyExact(v, doneBatches)));
      confirmedProduced.put(outputFp, Math.multiplyExact(doneBatches, outputPerBatch));
    }
    Map<String, Integer> surplus = computeSurplus(beforeBag, actualBag, confirmedConsumed, outputFp);
    String code = confirmed > 0 ? "PARTIAL" : "UNCONFIRMED";
    String msg =
        "部分完成：仅核实完成 "
            + confirmed
            + " / "
            + plannedBatches
            + " 批（clicks="
            + clicks
            + ", syncs="
            + syncs
            + "）；"
            + (cursorEmpty ? "" : "鼠标仍有物品，")
            + "保留界面，不重复制作。";
    return new CraftOutcome(
        false,
        code,
        msg,
        requestedBatches,
        confirmed,
        Map.copyOf(confirmedConsumed),
        Map.copyOf(confirmedProduced),
        Map.copyOf(surplus),
        allGridEmpty,
        cursorEmpty,
        clicks,
        syncs);
  }

  private static Map<String, Integer> computeSurplus(
      Map<String, Integer> beforeBag,
      Map<String, Integer> actualBag,
      Map<String, Integer> consumed,
      String outputFp) {
    Map<String, Integer> surplus = new LinkedHashMap<>();
    if (actualBag == null) return surplus;
    for (var entry : actualBag.entrySet()) {
      String fp = entry.getKey();
      if (fp == null || fp.equals(outputFp)) continue;
      int before = beforeBag == null ? 0 : beforeBag.getOrDefault(fp, 0);
      int used = consumed == null ? 0 : consumed.getOrDefault(fp, 0);
      int expected = Math.max(0, before - used);
      int extra = entry.getValue() - expected;
      if (extra > 0) surplus.put(fp, extra);
    }
    return surplus;
  }

  static int applyCraftOutcome(
      List<String> recipeIds,
      String expectedRecipeId,
      String targetItemId,
      CraftOutcome outcome,
      IntConsumer addBatches,
      IntConsumer addVerifiedOutput) {
    if (recipeIds == null || outcome == null || outcome.confirmedBatches() <= 0) return 0;
    int popped = 0;
    int targetBatches = outcome.confirmedBatches();
    while (popped < targetBatches && !recipeIds.isEmpty()) {
      String head = recipeIds.get(0);
      if (expectedRecipeId != null && !head.equals(expectedRecipeId)) break;
      recipeIds.remove(0);
      popped++;
    }
    if (popped > 0) {
      addBatches.accept(popped);
      int produced = outcome.producedCountFor(targetItemId);
      if (produced > 0) addVerifiedOutput.accept(produced);
    }
    return popped;
  }

  static int countConsecutiveBatches(
      List<RecipePlanner.Batch> batches, RecipePlanner.Batch head, boolean multiBatchEnabled) {
    if (!multiBatchEnabled || batches == null || batches.isEmpty() || head == null) return 1;
    int count = 0;
    for (var b : batches) {
      if (b.recipeId().equals(head.recipeId())
          && b.usesTable() == head.usesTable()
          && b.ingredients().equals(head.ingredients())
          && count < 64) {
        count++;
      } else {
        break;
      }
    }
    return Math.max(1, count);
  }

  static int coalesceHeadCount(List<String> recipeIds, boolean multiBatchEnabled, int maxRepeats) {
    if (recipeIds == null || recipeIds.isEmpty()) return 0;
    if (!multiBatchEnabled || maxRepeats <= 1) return 1;
    String targetId = recipeIds.get(0);
    int n = 0;
    for (String id : recipeIds) {
      if (!id.equals(targetId) || n >= maxRepeats) break;
      n++;
    }
    return Math.max(1, n);
  }
}
