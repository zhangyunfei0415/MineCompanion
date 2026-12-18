package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Covers R01, R02, R03, R04, G-28, and PERF-1/2/3 offline gesture & multi-batch craft invariants. */
class Rc3GestureAndBatchCraftTest {
  private static JsonObject json(String raw) {
    return JsonParser.parseString(raw).getAsJsonObject();
  }

  private static GridFillPlanner.SlotState slot(int id, String fp, int count, boolean draggable, boolean allowPlace) {
    return new GridFillPlanner.SlotState(
        id, fp, count, 64, 64, draggable, true, true, allowPlace, false);
  }

  @Test
  void r01DistributeValidationPreservesLegacyAndRejectsBadModesZeroClicks() {
    var legacy = GuiDistributeArgs.parse(json("{\"gui_view\":5,\"source\":10,\"slots\":[1,2,3]}"));
    assertEquals("one_each", legacy.mode());
    assertTrue(legacy.perSlot().isEmpty());

    var even = GuiDistributeArgs.parse(json("{\"gui_view\":5,\"source\":10,\"slots\":[1,2],\"mode\":\"even\"}"));
    assertEquals("even", even.mode());

    var exactScalar =
        GuiDistributeArgs.parse(
            json("{\"gui_view\":5,\"source\":10,\"slots\":[1,2,3],\"mode\":\"exact\",\"per_slot\":16}"));
    assertEquals(List.of(16, 16, 16), exactScalar.perSlot());

    // Invalid inputs throw before any action runs
    for (String bad :
        List.of(
            "{\"gui_view\":5,\"source\":10,\"slots\":[1,2],\"per_slot\":2}",
            "{\"gui_view\":5,\"source\":10,\"slots\":[1],\"mode\":\"even\"}",
            "{\"gui_view\":5,\"source\":10,\"slots\":[1,2],\"mode\":\"exact\"}",
            "{\"gui_view\":5,\"source\":10,\"slots\":[1,2],\"mode\":\"exact\",\"per_slot\":[2]}",
            "{\"gui_view\":5,\"source\":10,\"slots\":[1,2],\"mode\":\"exact\",\"per_slot\":-1}",
            "{\"gui_view\":5,\"source\":10,\"slots\":[1,2],\"mode\":\"exact\",\"per_slot\":1.5}",
            "{\"gui_view\":5,\"source\":10,\"slots\":[1,2],\"extra\":1}")) {
      assertThrows(IllegalArgumentException.class, () -> GuiDistributeArgs.parse(json(bad)), bad);
    }

    // Over-target, mixed fingerprint, and unreturnable non-writable target rejected cleanly
    Map<Integer, GridFillPlanner.SlotState> slots = new LinkedHashMap<>();
    slots.put(10, slot(10, "minecraft:bamboo#", 32, true, true));
    slots.put(1, slot(1, "minecraft:bamboo#", 10, true, true));
    slots.put(2, slot(2, "minecraft:stick#", 1, true, true));
    assertFalse(
        GridFillPlanner.planExact(slots, List.of(10), Map.of(1, 5), "minecraft:bamboo#", true).feasible());
    assertFalse(
        GridFillPlanner.planExact(slots, List.of(10), Map.of(2, 5), "minecraft:bamboo#", true).feasible());
  }

  @Test
  void wholeMovesPreserveOtherIngredientsAcrossBatchGroups() {
    String a = "minecraft:spruce_planks#", b = "minecraft:stick#";
    var slots = Map.of(1, slot(1, "", 0, true, true), 2, slot(2, "", 0, true, true),
        10, slot(10, a, 2, true, true), 11, slot(11, b, 2, true, true));
    var bag = List.of(new InventoryCapacityPlanner.BagSlot(10, a, 2, 64, false, 0),
        new InventoryCapacityPlanner.BagSlot(11, b, 2, 64, false, 0),
        new InventoryCapacityPlanner.BagSlot(12, "", 0, 64, false, 0));
    var plan = CraftBatchPolicy.planGridBatches(2, true, false, 1, 64, bag, slots,
        Map.of(1, a, 2, b), Map.of(a, 1, b, 1), List.of(10, 11), "minecraft:spruce_sign#");
    assertEquals(2, plan.plannedBatches(), plan.rejectReason());
    assertEquals(2, plan.clickGroups().size());
    var sim = GridFillPlanner.simulate(slots, plan.clickGroups());
    assertTrue(sim.valid(), sim.error());
    assertEquals(0, sim.cursorCount());
    assertEquals(Map.of(1, 2, 2, 2, 10, 0, 11, 0), sim.finalCounts());
    assertEquals(a, sim.finalFingerprints().get(1));
    assertEquals(b, sim.finalFingerprints().get(2));
  }

  @Test
  void singleLayerCanStillUseCheaperIndividualClicks() {
    var slots = new LinkedHashMap<Integer, GridFillPlanner.SlotState>();
    var targets = new LinkedHashMap<Integer, Integer>();
    for (int i = 1; i <= 9; i++) {
      slots.put(i, slot(i, "", 0, true, true));
      targets.put(i, 1);
    }
    slots.put(10, slot(10, "minecraft:bamboo#", 9, true, true));
    var plan = GridFillPlanner.planExact(slots, List.of(10), targets, "minecraft:bamboo#", true);
    assertTrue(plan.feasible(), plan.errorDetail());
    assertEquals(10, plan.totalClicks());
    assertEquals(0, plan.finalCounts().get(10));
  }

  @Test
  void r02Perf1GoldStandardG28CompilesTo52LeftDragClicksAndPreservesNonDragFallback() {
    Map<Integer, GridFillPlanner.SlotState> slots = new LinkedHashMap<>();
    for (int i = 1; i <= 9; i++) slots.put(i, slot(i, "", 0, true, true));
    slots.put(10, slot(10, "minecraft:bamboo#", 64, true, true));
    slots.put(11, slot(11, "minecraft:bamboo#", 64, true, true));
    slots.put(12, slot(12, "minecraft:bamboo#", 64, true, true));
    slots.put(13, slot(13, "minecraft:bamboo#", 64, true, true));

    Map<Integer, Integer> targets = new LinkedHashMap<>();
    for (int i = 1; i <= 9; i++) targets.put(i, 28);

    // Drag enabled: G-28 4x(13 clicks) = 52 clicks!
    var plan =
        GridFillPlanner.planExact(
            slots, List.of(10, 11, 12, 13), targets, "minecraft:bamboo#", true);
    assertTrue(plan.feasible(), plan.errorDetail());
    assertTrue(plan.usedDrag());
    assertEquals(52, plan.totalClicks(), "G-28 gold standard must compile to <= 52 clicks");
    assertEquals(4, plan.groups().size());
    for (int r = 0; r < 4; r++) {
      var group = plan.groups().get(r);
      assertEquals(13, group.clicks().size());
      int expectedCellCount = (r + 1) * 7;
      for (int i = 1; i <= 9; i++) {
        assertEquals(expectedCellCount, group.expectedAfter().get(i));
      }
      assertEquals(1, group.expectedAfter().get(10 + r));
    }
    var sim = GridFillPlanner.simulate(slots, plan.groups());
    assertTrue(sim.valid());
    assertEquals(0, sim.cursorCount());
    assertEquals(4, sim.finalCounts().get(10) + sim.finalCounts().get(11) + sim.finalCounts().get(12) + sim.finalCounts().get(13));

    // Half-stack comparison: 9x56 -> 9x28 = 18 clicks!
    Map<Integer, GridFillPlanner.SlotState> halfSlots = new LinkedHashMap<>();
    List<Integer> halfSources = new ArrayList<>();
    for (int i = 1; i <= 9; i++) {
      halfSlots.put(i, slot(i, "", 0, true, true));
      halfSlots.put(9 + i, slot(9 + i, "minecraft:bamboo#", 56, true, true));
      halfSources.add(9 + i);
    }
    var halfPlan =
        GridFillPlanner.planExact(halfSlots, halfSources, targets, "minecraft:bamboo#", true);
    assertTrue(halfPlan.feasible());
    assertEquals(18, halfPlan.totalClicks());

    // Drag disabled & uneven capacities random conservation
    var noDragPlan =
        GridFillPlanner.planExact(
            slots, List.of(10, 11, 12, 13), targets, "minecraft:bamboo#", false);
    assertTrue(noDragPlan.feasible());
    assertFalse(noDragPlan.usedDrag());
    assertTrue(GridFillPlanner.simulate(slots, noDragPlan.groups()).valid());

    // Randomized conservation across 1, 16, 63, 64 stacks and partial targets
    int[] seeds = {1, 16, 63, 64};
    for (int sCount : seeds) {
      Map<Integer, GridFillPlanner.SlotState> rand = new LinkedHashMap<>();
      rand.put(1, slot(1, "minecraft:spruce_planks#", 3, true, true));
      rand.put(2, slot(2, "", 0, true, true));
      rand.put(10, slot(10, "minecraft:spruce_planks#", sCount, true, true));
      int want = Math.min(20, sCount);
      var rp =
          GridFillPlanner.planExact(
              rand,
              List.of(10),
              Map.of(1, 3 + want / 2, 2, Math.max(1, want - want / 2)),
              "minecraft:spruce_planks#",
              true);
      if (sCount >= want / 2 + Math.max(1, want - want / 2)) {
        assertTrue(rp.feasible());
        assertTrue(GridFillPlanner.simulate(rand, rp.groups()).valid());
      }
    }
  }

  @Test
  void r03InterruptedMultiBatchAdvancesExactlyConfirmedBatchesWithoutDoubleCredit() {
    // Coalesce 4 identical queued batches and confirm partial 2/4 evaluation
    var before = Map.of("minecraft:bamboo#", 256);
    var perBatch = Map.of("minecraft:bamboo#", 9);
    // Suppose 4 batches were placed (36 bamboo removed from bag), 2 batches extracted (+2 block, 2 remain per cell)
    var afterBag = Map.of("minecraft:bamboo#", 256 - 36, "minecraft:bamboo_block#", 2);
    Map<Integer, Integer> remCells = new LinkedHashMap<>();
    for (int i = 1; i <= 9; i++) remCells.put(i, 2);

    var outcome =
        CraftBatchPolicy.evaluateOutcome(
            4,
            perBatch,
            "minecraft:bamboo_block#",
            1,
            before,
            afterBag,
            remCells,
            9,
            true,
            14,
            2,
            false,
            "");
    assertFalse(outcome.success());
    assertEquals("PARTIAL", outcome.statusCode());
    assertEquals(2, outcome.confirmedBatches());
    assertEquals(2, outcome.producedCountFor("minecraft:bamboo_block"));

    // Queue advancement uses the same pure receipt accounting as the production task.
    List<String> simulatedQueue =
        new ArrayList<>(
            List.of(
                "minecraft:bamboo_block",
                "minecraft:bamboo_block",
                "minecraft:bamboo_block",
                "minecraft:bamboo_block"));
    // Verify the consecutive-batch policy coalesces identical adjacent production batches
    List<RecipePlanner.Batch> prepQueue =
        List.of(
            new RecipePlanner.Batch("minecraft:bamboo_block", List.of("a"), true),
            new RecipePlanner.Batch("minecraft:bamboo_block", List.of("a"), true),
            new RecipePlanner.Batch("minecraft:bamboo_block", List.of("a"), true),
            new RecipePlanner.Batch("minecraft:bamboo_block", List.of("a"), true));
    assertEquals(4, CraftBatchPolicy.countConsecutiveBatches(prepQueue, prepQueue.get(0), true));
    assertEquals(1, CraftBatchPolicy.countConsecutiveBatches(prepQueue, prepQueue.get(0), false));

    int[] batchesDone = {0};
    int[] outputDone = {0};
    int applied =
        CraftBatchPolicy.applyCraftOutcome(
            simulatedQueue,
            "minecraft:bamboo_block",
            "minecraft:bamboo_block",
            outcome,
            n -> batchesDone[0] += n,
            n -> outputDone[0] += n);
    assertEquals(2, applied);
    assertEquals(2, batchesDone[0]);
    assertEquals(2, outputDone[0]);
    assertEquals(2, simulatedQueue.size());

    // Resume second segment for remaining 2 batches
    var outcome2 =
        CraftBatchPolicy.evaluateOutcome(
            2,
            perBatch,
            "minecraft:bamboo_block#",
            1,
            Map.of("minecraft:bamboo#", 220, "minecraft:bamboo_block#", 2),
            Map.of("minecraft:bamboo#", 220 - 18, "minecraft:bamboo_block#", 4),
            Map.of(1, 0, 2, 0, 3, 0, 4, 0, 5, 0, 6, 0, 7, 0, 8, 0, 9, 0),
            9,
            true,
            10,
            2,
            false,
            "");
    assertTrue(outcome2.success());
    assertEquals(2, outcome2.confirmedBatches());
    CraftBatchPolicy.applyCraftOutcome(
        simulatedQueue,
        "minecraft:bamboo_block",
        "minecraft:bamboo_block",
        outcome2,
        n -> batchesDone[0] += n,
        n -> outputDone[0] += n);
    assertEquals(4, batchesDone[0]);
    assertEquals(4, outputDone[0]);
    assertTrue(simulatedQueue.isEmpty());
  }

  @Test
  void r04QuickMoveNoEffectSwitchesOnceWhileLateReceiptHaltsZeroRetry() {
    var fallback =
        CraftBatchPolicy.decideExtractionAfterQuickMove(true, true, true, true, true, false);
    assertTrue(fallback.allowFallback());
    assertEquals("PICKUP_CURSOR_STACK", fallback.strategy());

    // Already fell back once -> never fallback/retry twice
    var secondAttempt =
        CraftBatchPolicy.decideExtractionAfterQuickMove(true, true, true, true, true, true);
    assertFalse(secondAttempt.allowFallback());
    assertEquals("HALT", secondAttempt.strategy());

    // Delayed / unconfirmed server receipt -> NEVER switch to PICKUP
    var lateReceipt =
        CraftBatchPolicy.decideExtractionAfterQuickMove(false, true, true, true, true, false);
    assertFalse(lateReceipt.allowFallback());
    assertEquals("HALT", lateReceipt.strategy());

    // Partial/mismatched cursor (e.g. cursor holds 54 mycelium) -> NEVER switch
    var cursorMismatch =
        CraftBatchPolicy.decideExtractionAfterQuickMove(true, false, true, true, true, false);
    assertFalse(cursorMismatch.allowFallback());
    assertEquals("HALT", cursorMismatch.strategy());
  }

  @Test
  void sixteenStackIngredientCapsPlannedBatchesAndDragFallbackRequiresExactUnchangedPreconditions() {
    String pearl = "minecraft:ender_pearl#";
    var slots = new LinkedHashMap<Integer, GridFillPlanner.SlotState>();
    slots.put(1, new GridFillPlanner.SlotState(1, "", 0, 16, 16, true, true, true, true, false));
    slots.put(10, new GridFillPlanner.SlotState(10, pearl, 16, 16, 16, true, true, true, true, false));
    slots.put(11, new GridFillPlanner.SlotState(11, pearl, 16, 16, 16, true, true, true, true, false));
    slots.put(12, new GridFillPlanner.SlotState(12, "", 0, 64, 64, true, true, true, true, false));
    var bag =
        List.of(
            new InventoryCapacityPlanner.BagSlot(10, pearl, 16, 16, false, 0),
            new InventoryCapacityPlanner.BagSlot(11, pearl, 16, 16, false, 0),
            new InventoryCapacityPlanner.BagSlot(12, "", 0, 64, false, 0));

    var plan =
        CraftBatchPolicy.planGridBatches(
            20,
            true,
            true,
            1,
            64,
            bag,
            slots,
            Map.of(1, pearl),
            Map.of(pearl, 1),
            List.of(10, 11),
            "minecraft:ender_eye#");
    assertEquals(16, plan.plannedBatches(), "16-stackable grid cell must cap plannedBatches to 16, not 20");
    var sim = GridFillPlanner.simulate(slots, plan.clickGroups());
    assertTrue(sim.valid(), sim.error());
    assertEquals(0, sim.cursorCount());
    assertEquals(16, sim.finalCounts().get(1));

    assertTrue(CraftBatchPolicy.shouldFallbackFromDrag(true, false, true, true, true, true, true));
    assertFalse(CraftBatchPolicy.shouldFallbackFromDrag(true, true, true, true, true, true, true));
    assertFalse(CraftBatchPolicy.shouldFallbackFromDrag(false, false, true, true, true, true, true));
    assertFalse(CraftBatchPolicy.shouldFallbackFromDrag(true, false, true, false, true, true, true));
    assertFalse(CraftBatchPolicy.shouldFallbackFromDrag(true, false, true, true, false, true, true));
    assertFalse(CraftBatchPolicy.shouldFallbackFromDrag(true, false, true, true, true, false, true));
    assertFalse(CraftBatchPolicy.shouldFallbackFromDrag(true, false, true, true, true, true, false));
  }
}
