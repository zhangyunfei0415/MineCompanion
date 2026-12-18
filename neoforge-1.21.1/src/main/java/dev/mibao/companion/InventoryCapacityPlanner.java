package dev.mibao.companion;

import java.util.*;

/**
 * Pure inventory & open-menu capacity simulator across crafting, AE bulk transfers, compaction, and
 * staging. Zero {@code net.minecraft.*} dependencies and never drops items on the ground.
 */
public final class InventoryCapacityPlanner {
  public enum RecoveryStrategy {
    NONE_NEEDED,
    SHRINK_BATCH,
    COMPACT_INVENTORY,
    STAGE_TO_CONTAINER,
    BLOCKED
  }

  public record BagSlot(
      int slot,
      String fingerprint,
      int count,
      int maxStack,
      boolean protectedSlot,
      int reservedCount) {
    public boolean usable() {
      return !protectedSlot;
    }

    public int freeRoomFor(String fp) {
      if (protectedSlot || fp == null || fp.isEmpty()) return 0;
      if (count == 0 || fingerprint == null || fingerprint.isEmpty()) return Math.max(1, maxStack);
      if (fp.equals(fingerprint)) return Math.max(0, maxStack - count);
      return 0;
    }
  }

  public record ItemSpec(String fingerprint, int count, int maxStack) {}

  public record OccupancyReport(
      boolean fits,
      int peakSlotsUsed,
      int emptySlotsBefore,
      int emptySlotsAfter,
      int deficitSlots,
      List<String> blockingItems,
      String recommendation) {}

  public record StagingEntry(
      int originSlot, String fingerprint, int count, String containerRef, String purpose) {}

  public record RecoveryPlan(
      RecoveryStrategy strategy,
      int suggestedMaxBatch,
      int deficitSlots,
      List<StagingEntry> stagingManifest,
      List<String> occupyingItems,
      String reason) {}

  private InventoryCapacityPlanner() {}

  public static OccupancyReport simulateOccupancy(
      List<BagSlot> slots,
      Map<String, Integer> removals,
      List<ItemSpec> additions,
      List<ItemSpec> containerReturns,
      ItemSpec cursorReturn) {
    if (slots == null) {
      return new OccupancyReport(false, 0, 0, 0, 1, List.of(), "缺少背包槽位快照");
    }
    List<MutableSlot> sim = new ArrayList<>(slots.size());
    int emptyBefore = 0;
    for (BagSlot s : slots) {
      if (s.count() == 0 && !s.protectedSlot()) emptyBefore++;
      sim.add(new MutableSlot(s));
    }

    // Step 1: Consume unreserved inputs from slots (never consume protected or reserved counts).
    if (removals != null) {
      for (var e : removals.entrySet()) {
        String fp = e.getKey();
        int need = Math.max(0, e.getValue());
        for (MutableSlot ms : sim) {
          if (need == 0) break;
          if (ms.protectedSlot || ms.count == 0 || !fp.equals(ms.fingerprint)) continue;
          int available = Math.max(0, ms.count - ms.reserved);
          int take = Math.min(need, available);
          if (take > 0) {
            ms.count -= take;
            if (ms.count == 0) ms.fingerprint = "";
            need -= take;
          }
        }
        if (need > 0) {
          return new OccupancyReport(
              false,
              usedSlots(sim),
              emptyBefore,
              countEmpty(sim),
              0,
              List.of(fp),
              "可用未保留原料不足：" + fp);
        }
      }
    }

    int peakUsed = usedSlots(sim);

    // Step 2: Merge additions + container returns + cursor return in deterministic order.
    List<ItemSpec> incoming = new ArrayList<>();
    if (additions != null) incoming.addAll(additions);
    if (containerReturns != null) incoming.addAll(containerReturns);
    if (cursorReturn != null && cursorReturn.count() > 0 && !cursorReturn.fingerprint().isEmpty()) {
      incoming.add(cursorReturn);
    }

    int deficit = 0;
    List<String> blockers = new ArrayList<>();
    for (ItemSpec spec : incoming) {
      if (spec == null || spec.count() <= 0 || spec.fingerprint() == null || spec.fingerprint().isEmpty()) {
        continue;
      }
      int remaining = spec.count();
      int maxStack = Math.max(1, spec.maxStack());
      // Prefer partial stacks first so 0 empty slots still succeeds when mergeable!
      for (MutableSlot ms : sim) {
        if (remaining == 0) break;
        if (!ms.protectedSlot && ms.count > 0 && spec.fingerprint().equals(ms.fingerprint)) {
          int room = Math.max(0, Math.min(ms.maxStack, maxStack) - ms.count);
          int add = Math.min(remaining, room);
          ms.count += add;
          remaining -= add;
        }
      }
      for (MutableSlot ms : sim) {
        if (remaining == 0) break;
        if (!ms.protectedSlot && ms.count == 0) {
          int add = Math.min(remaining, maxStack);
          ms.fingerprint = spec.fingerprint();
          ms.maxStack = maxStack;
          ms.count = add;
          remaining -= add;
        }
      }
      peakUsed = Math.max(peakUsed, usedSlots(sim));
      if (remaining > 0) {
        deficit += (remaining + maxStack - 1) / maxStack;
        blockers.add(spec.fingerprint());
      }
    }

    int emptyAfter = countEmpty(sim);
    if (deficit > 0) {
      return new OccupancyReport(
          false,
          peakUsed,
          emptyBefore,
          emptyAfter,
          deficit,
          List.copyOf(blockers),
          "背包峰值空间不足，缺 " + deficit + " 格；需合并整理或暂存非关键物品");
    }
    return new OccupancyReport(true, peakUsed, emptyBefore, emptyAfter, 0, List.of(), "");
  }

  public static int maxCraftOutputBatches(
      List<BagSlot> slots,
      Map<String, Integer> perBatchInputs,
      ItemSpec perBatchOutput,
      int maxRequested) {
    int cap = Math.max(0, maxRequested);
    for (int n = cap; n >= 1; n--) {
      Map<String, Integer> rem = new LinkedHashMap<>();
      if (perBatchInputs != null) {
        for (var e : perBatchInputs.entrySet()) {
          rem.put(e.getKey(), Math.multiplyExact(e.getValue(), n));
        }
      }
      ItemSpec out =
          new ItemSpec(
              perBatchOutput.fingerprint(),
              Math.multiplyExact(perBatchOutput.count(), n),
              perBatchOutput.maxStack());
      if (simulateOccupancy(slots, rem, List.of(out), List.of(), null).fits()) {
        return n;
      }
    }
    return 0;
  }

  public static RecoveryPlan planSpaceRecovery(
      List<BagSlot> slots,
      int neededEmptySlots,
      List<String> authorizedStagingContainers,
      boolean canCompactInventory) {
    return planSpaceRecovery(
        slots, neededEmptySlots, authorizedStagingContainers, canCompactInventory, Set.of());
  }

  /**
   * Recovery may never select explicitly protected ingredient/output item IDs for staging.
   * The caller still gets a bounded BLOCKED result when only protected stacks occupy the bag.
   */
  public static RecoveryPlan planSpaceRecovery(
      List<BagSlot> slots,
      int neededEmptySlots,
      List<String> authorizedStagingContainers,
      boolean canCompactInventory,
      java.util.Set<String> protectedItemIds) {
    if (neededEmptySlots <= 0) {
      return new RecoveryPlan(RecoveryStrategy.NONE_NEEDED, 64, 0, List.of(), List.of(), "");
    }
    int currentEmpty = 0;
    Map<String, Integer> countsByFp = new LinkedHashMap<>();
    Map<String, Integer> stacksByFp = new LinkedHashMap<>();
    Map<String, Integer> maxStackByFp = new LinkedHashMap<>();
    for (BagSlot s : slots) {
      if (s.protectedSlot()) continue;
      if (s.count() == 0) currentEmpty++;
      else {
        countsByFp.merge(s.fingerprint(), s.count(), Integer::sum);
        stacksByFp.merge(s.fingerprint(), 1, Integer::sum);
        maxStackByFp.put(s.fingerprint(), Math.max(1, s.maxStack()));
      }
    }
    int deficit = Math.max(0, neededEmptySlots - currentEmpty);
    if (deficit == 0) {
      return new RecoveryPlan(RecoveryStrategy.NONE_NEEDED, 64, 0, List.of(), List.of(), "");
    }

    int recoverableByMerge = 0;
    List<String> occupying = new ArrayList<>();
    for (var e : countsByFp.entrySet()) {
      String fp = e.getKey();
      int total = e.getValue();
      int stacks = stacksByFp.getOrDefault(fp, 0);
      int maxS = maxStackByFp.getOrDefault(fp, 64);
      int minStacks = (total + maxS - 1) / maxS;
      recoverableByMerge += Math.max(0, stacks - minStacks);
      occupying.add(fp + "×" + total);
    }

    if (canCompactInventory && recoverableByMerge >= deficit) {
      return new RecoveryPlan(
          RecoveryStrategy.COMPACT_INVENTORY,
          1,
          deficit,
          List.of(),
          List.copyOf(occupying),
          "可通过合并同类半组释放 " + recoverableByMerge + " 格");
    }

    if (authorizedStagingContainers != null && !authorizedStagingContainers.isEmpty()) {
      String targetContainer = authorizedStagingContainers.get(0);
      List<StagingEntry> manifest = new ArrayList<>();
      int freed = 0;
      for (BagSlot s : slots) {
        if (freed >= deficit) break;
        if (!s.protectedSlot()
            && s.count() > 0
            && s.reservedCount() == 0
            && s.fingerprint() != null
            && !s.fingerprint().isEmpty()) {
          String itemId = s.fingerprint().split("#", 2)[0];
          if (protectedItemIds != null && protectedItemIds.contains(itemId)) continue;
          manifest.add(
              new StagingEntry(
                  s.slot(),
                  s.fingerprint(),
                  s.count(),
                  targetContainer,
                  "material_prep_temporary_staging"));
          freed++;
        }
      }
      if (freed >= deficit && !manifest.isEmpty()) {
        return new RecoveryPlan(
            RecoveryStrategy.STAGE_TO_CONTAINER,
            1,
            deficit,
            List.copyOf(manifest),
            List.copyOf(occupying),
            "建议向已授权暂存箱 " + targetContainer + " 暂存 " + manifest.size() + " 组以腾出空间（绝不丢地）");
      }
    }

    return new RecoveryPlan(
        RecoveryStrategy.BLOCKED,
        0,
        deficit,
        List.of(),
        List.copyOf(occupying),
        "背包空间不足：缺 " + deficit + " 格（当前占位：" + String.join("、", occupying) + "），且无可用合并或已授权暂存箱");
  }

  private static int usedSlots(List<MutableSlot> slots) {
    int n = 0;
    for (MutableSlot ms : slots) if (ms.count > 0) n++;
    return n;
  }

  private static int countEmpty(List<MutableSlot> slots) {
    int n = 0;
    for (MutableSlot ms : slots) if (!ms.protectedSlot && ms.count == 0) n++;
    return n;
  }

  private static final class MutableSlot {
    String fingerprint;
    int count;
    int maxStack;
    final boolean protectedSlot;
    final int reserved;

    MutableSlot(BagSlot s) {
      this.fingerprint = s.fingerprint() == null ? "" : s.fingerprint();
      this.count = Math.max(0, s.count());
      this.maxStack = Math.max(1, s.maxStack());
      this.protectedSlot = s.protectedSlot();
      this.reserved = Math.max(0, s.reservedCount());
    }
  }
}
