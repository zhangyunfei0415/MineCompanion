package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Unit tests covering all 6 MineCompanion 0.9.3rc9 survival & automation modules. */
class Rc9SurvivalAutomationTest {

  @Test
  void durabilitySnapshotsAndCriticalReserveThresholdsMatchSpec() {
    var warn = ToolDurabilityPolicy.inspect(213, 250);
    assertEquals(37, warn.remaining());
    assertEquals(14.8, warn.durabilityPct(), 0.05);
    assertTrue(warn.lowWarning());
    assertFalse(warn.criticalStop());

    var critPct = ToolDurabilityPolicy.inspect(238, 250);
    assertEquals(12, critPct.remaining());
    assertEquals(4.8, critPct.durabilityPct(), 0.05);
    assertTrue(critPct.lowWarning());
    assertTrue(critPct.criticalStop());

    var critFloor = ToolDurabilityPolicy.inspect(245, 250);
    assertEquals(5, critFloor.remaining());
    assertTrue(critFloor.criticalStop());

    var healthy = ToolDurabilityPolicy.inspect(200, 250);
    assertEquals(50, healthy.remaining());
    assertFalse(healthy.lowWarning());
    assertFalse(healthy.criticalStop());

    assertEquals(13, ToolDurabilityPolicy.effectiveReserve(250, 1, false));
    assertEquals(1, ToolDurabilityPolicy.effectiveReserve(250, 1, true));
    assertEquals(5, ToolDurabilityPolicy.effectiveReserve(50, 1, false));
  }

  @Test
  void noProgressGuardCatchesHammerNetherrackLoopWithoutPickaxeFalsePositive() {
    ToolNoProgressGuard guard = new ToolNoProgressGuard(3);

    // Compressed hammer smashing uncompressed netherrack dropping netherrack -> strikes & triggers.
    boolean np1 =
        ToolNoProgressGuard.isNoProgressLoss(
            "exdeorum:compressed_iron_hammer",
            "minecraft:netherrack",
            1,
            true,
            1,
            Set.of("minecraft:netherrack"),
            false);
    assertTrue(np1);
    assertEquals(
        ToolNoProgressGuard.Verdict.STRIKE,
        guard.record("exdeorum:compressed_iron_hammer", "minecraft:netherrack", true).verdict());
    assertEquals(
        ToolNoProgressGuard.Verdict.STRIKE,
        guard.record("exdeorum:compressed_iron_hammer", "minecraft:netherrack", true).verdict());
    assertEquals(
        ToolNoProgressGuard.Verdict.TRIGGERED,
        guard.record("exdeorum:compressed_iron_hammer", "minecraft:netherrack", true).verdict());
    assertTrue(guard.isTripped("exdeorum:compressed_iron_hammer", "minecraft:netherrack"));

    // Switching block resets the strike counter.
    assertFalse(guard.isTripped("exdeorum:compressed_iron_hammer", "minecraft:cobblestone"));
    assertEquals(
        ToolNoProgressGuard.Verdict.OK,
        guard.record("exdeorum:compressed_iron_hammer", "minecraft:cobblestone", false).verdict());

    // Normal pickaxe mining cobblestone dropping cobblestone MUST NOT trigger.
    assertFalse(
        ToolNoProgressGuard.isNoProgressLoss(
            "minecraft:iron_pickaxe",
            "minecraft:cobblestone",
            1,
            true,
            1,
            Set.of("minecraft:cobblestone"),
            false));

    // Zero drops with durability loss triggers on strike 3.
    ToolNoProgressGuard zeroGuard = new ToolNoProgressGuard(3);
    assertTrue(
        ToolNoProgressGuard.isNoProgressLoss(
            "minecraft:stone_pickaxe", "minecraft:obsidian", 1, true, 0, Set.of(), false));
    assertEquals(
        ToolNoProgressGuard.Verdict.STRIKE,
        zeroGuard.record("minecraft:stone_pickaxe", "minecraft:obsidian", true).verdict());
    assertEquals(
        ToolNoProgressGuard.Verdict.STRIKE,
        zeroGuard.record("minecraft:stone_pickaxe", "minecraft:obsidian", true).verdict());
    assertEquals(
        ToolNoProgressGuard.Verdict.TRIGGERED,
        zeroGuard.record("minecraft:stone_pickaxe", "minecraft:obsidian", true).verdict());
  }

  @Test
  void healthRecoveryAllowsSelfRescueAndSafeEatPitchTiltsUp() {
    assertTrue(HealthRecovery.allowed("eat_food"));
    assertTrue(HealthRecovery.allowed("select_slot"));
    assertTrue(HealthRecovery.allowed("look_at"));
    assertTrue(HealthRecovery.allowed("move_inventory"));
    assertTrue(HealthRecovery.allowed("unstick"));
    assertTrue(HealthRecovery.allowed("swim_out"));
    assertFalse(HealthRecovery.allowed("break_block"));
    assertFalse(HealthRecovery.allowed("hunt_mobs"));
    assertFalse(HealthRecovery.allowed("build_bridge"));

    assertEquals(
        "unstick_from_hazard", HealthRecovery.recommendNextAction(true, true, true, 10, false));
    assertEquals("eat_food", HealthRecovery.recommendNextAction(false, true, true, 11, false));
    assertEquals(
        "wait_for_natural_regen", HealthRecovery.recommendNextAction(false, false, true, 19, false));
    assertEquals(
        "need_food_or_healing", HealthRecovery.recommendNextAction(false, false, false, 10, false));
    assertEquals(
        "stow_cursor_and_close_screen",
        HealthRecovery.recommendNextAction(false, false, true, 10, true));

    assertEquals(-60.0f, EatJob.safeEatPitch(15.0f, true));
    assertEquals(-55.0f, EatJob.safeEatPitch(-55.0f, true));
    assertEquals(15.0f, EatJob.safeEatPitch(15.0f, false));
  }

  @Test
  void worldTimeTrackerComputesNightSleepAndPhantomRisk() {
    var night =
        WorldTimeTracker.compute(
            37_000L, true, false, true, false, 48_000, 1000L, 1020L, true, 0L);
    assertEquals(13_000L, night.dayTime());
    assertTrue(night.isNight());
    assertTrue(night.canSleepNow());
    assertTrue(night.phantomRisk());
    assertEquals(2.0, night.nightsWithoutSleep(), 0.05);
    assertEquals("server_stats", night.source());

    var extrap =
        WorldTimeTracker.compute(
            37_000L, true, false, true, false, 47_500, 1000L, 1600L, true, 0L);
    assertEquals(48_100, extrap.ticksSinceRest());
    assertTrue(extrap.phantomRisk());
    assertEquals("server_stats_extrapolated", extrap.source());

    var nether =
        WorldTimeTracker.compute(18_000L, false, false, false, false, 0, 100L, 100L, true, 0L);
    assertFalse(nether.canSleepNow());
    assertFalse(nether.phantomRisk());
  }

  @Test
  void productionFullBagPrecheckAndCraftGridArgsWork() {
    List<InventoryCapacityPlanner.BagSlot> fullBag =
        java.util.stream.IntStream.range(0, 36)
            .mapToObj(
                i ->
                    new InventoryCapacityPlanner.BagSlot(
                        i, "minecraft:cobblestone", 64, 64, false, 0))
            .toList();
    assertFalse(
        ProductionTask.precheckBatchBagCapacity(
            fullBag,
            Map.of("minecraft:cobblestone", 1),
            new InventoryCapacityPlanner.ItemSpec("exdeorum:dust", 1, 64)));

    // Partial output stack allows merge even when 36/36 slots are occupied.
    List<InventoryCapacityPlanner.BagSlot> mergeableBag = new java.util.ArrayList<>(fullBag);
    mergeableBag.set(
        0, new InventoryCapacityPlanner.BagSlot(0, "exdeorum:dust", 10, 64, false, 0));
    assertTrue(
        ProductionTask.precheckBatchBagCapacity(
            mergeableBag,
            Map.of("minecraft:cobblestone", 1),
            new InventoryCapacityPlanner.ItemSpec("exdeorum:dust", 1, 64)));

    // Completely emptying one input stack frees a slot for a new output.
    List<InventoryCapacityPlanner.BagSlot> freeingBag = new java.util.ArrayList<>(fullBag);
    freeingBag.set(
        5, new InventoryCapacityPlanner.BagSlot(5, "minecraft:gravel", 1, 64, false, 0));
    assertTrue(
        ProductionTask.precheckBatchBagCapacity(
            freeingBag,
            Map.of("minecraft:gravel", 1),
            new InventoryCapacityPlanner.ItemSpec("exdeorum:dust", 1, 64)));

    JsonObject valid2x2 = new JsonObject();
    JsonObject s2 = new JsonObject();
    s2.addProperty("1", "minecraft:oak_planks");
    s2.addProperty("4", "minecraft:oak_planks");
    valid2x2.add("slots", s2);
    valid2x2.addProperty("times", 4);
    var parsed = CraftGridArgs.parse(valid2x2);
    assertEquals(4, parsed.times());
    assertTrue(CraftGridArgs.fits2x2(parsed.slots()));
    assertEquals(
        Map.of(1, "minecraft:oak_planks", 3, "minecraft:oak_planks"),
        CraftGridArgs.mapTo2x2Slots(parsed.slots()));

    JsonObject invalidSlot = new JsonObject();
    JsonObject bad = new JsonObject();
    bad.addProperty("10", "minecraft:oak_planks");
    invalidSlot.add("slots", bad);
    assertThrows(IllegalArgumentException.class, () -> CraftGridArgs.parse(invalidSlot));

    JsonObject badTimes = valid2x2.deepCopy();
    badTimes.addProperty("times", 0);
    assertThrows(IllegalArgumentException.class, () -> CraftGridArgs.parse(badTimes));
  }

  @Test
  void pipezSideStatesTransitionsAndHitGeometryMatchPipeBlock() {
    assertEquals(PipezCompat.SideState.CONNECTED, PipezCompat.computeSideState(true, false, false));
    assertEquals(
        PipezCompat.SideState.EXTRACTING, PipezCompat.computeSideState(true, true, false));
    assertEquals(
        PipezCompat.SideState.DISCONNECTED, PipezCompat.computeSideState(false, false, true));
    assertEquals(PipezCompat.SideState.NONE, PipezCompat.computeSideState(false, false, false));

    assertEquals(
        List.of(PipezCompat.ClickTarget.ARM),
        PipezCompat.planTransitions(
                PipezCompat.SideState.CONNECTED, PipezCompat.TargetMode.EXTRACT, false, true)
            .steps());
    assertEquals(
        List.of(PipezCompat.ClickTarget.ARM, PipezCompat.ClickTarget.ARM),
        PipezCompat.planTransitions(
                PipezCompat.SideState.CONNECTED, PipezCompat.TargetMode.DISCONNECT, false, true)
            .steps());
    assertEquals(
        List.of(PipezCompat.ClickTarget.ARM, PipezCompat.ClickTarget.CORE_FACE),
        PipezCompat.planTransitions(
                PipezCompat.SideState.EXTRACTING, PipezCompat.TargetMode.CONNECT, false, true)
            .steps());
    assertEquals(
        List.of(PipezCompat.ClickTarget.ARM),
        PipezCompat.planTransitions(
                PipezCompat.SideState.EXTRACTING, PipezCompat.TargetMode.DISCONNECT, false, true)
            .steps());
    assertEquals(
        List.of(PipezCompat.ClickTarget.CORE_FACE),
        PipezCompat.planTransitions(
                PipezCompat.SideState.DISCONNECTED, PipezCompat.TargetMode.CONNECT, false, true)
            .steps());
    assertEquals(
        List.of(PipezCompat.ClickTarget.CORE_FACE, PipezCompat.ClickTarget.ARM),
        PipezCompat.planTransitions(
                PipezCompat.SideState.DISCONNECTED, PipezCompat.TargetMode.EXTRACT, false, true)
            .steps());

    assertEquals(
        List.of(PipezCompat.ClickTarget.ARM),
        PipezCompat.planTransitions(
                PipezCompat.SideState.CONNECTED, PipezCompat.TargetMode.DISCONNECT, true, true)
            .steps());
    var badPipeExtract =
        PipezCompat.planTransitions(
            PipezCompat.SideState.CONNECTED, PipezCompat.TargetMode.EXTRACT, true, true);
    assertFalse(badPipeExtract.valid());
    assertTrue(badPipeExtract.error().contains("[PIPE_EXTRACT_INVALID_ON_PIPE]"));

    for (double[] pt : PipezCompat.candidateLocalHitPoints("east", PipezCompat.ClickTarget.ARM)) {
      assertTrue(PipezCompat.hitMatchesArm(pt[0], pt[1], pt[2], "east"));
    }
    for (double[] pt :
        PipezCompat.candidateLocalHitPoints("east", PipezCompat.ClickTarget.CORE_FACE)) {
      assertFalse(PipezCompat.hitMatchesArm(pt[0], pt[1], pt[2], "east"));
    }
  }

  @Test
  void dismantleOverstackAndContainerFullReceiptBehaveSafely() {
    assertTrue(DismantleCatalog.allows("mekanism:basic_universal_cable"));
    assertTrue(DismantleCatalog.allows("powah:thermo_generator_starter"));
    assertTrue(DismantleCatalog.allows("powah:energy_cable_nitro"));
    assertTrue(DismantleCatalog.allows("powah:energizing_rod_basic"));
    assertFalse(DismantleCatalog.allows("geore:budding_iron"));
    assertFalse(DismantleCatalog.allows("minecraft:spawner"));
    assertFalse(DismantleCatalog.allows("exmachinis:flux_hammer"));

    assertTrue(
        BreakPolicy.denial(
                "exmachinis:flux_hammer", true, true, true, false, false, false, false)
            .contains("[UNSUPPORTED_MACHINE]"));
    assertTrue(
        BreakPolicy.denial(
                "exmachinis:flux_hammer", true, true, false, true, false, false, true)
            .contains("[CONFIRM_REQUIRED]"));
    assertEquals(
        "",
        BreakPolicy.denial(
            "exmachinis:flux_hammer", true, true, true, true, false, false, true));
    assertTrue(
        BreakPolicy.denial(
                "geore:budding_iron", true, true, true, true, true, false, true)
            .contains("[BLOCK_PROTECTED]"));

    assertTrue(MenuClickJob.allowsOverstackQuickMove(true, true));
    assertFalse(MenuClickJob.allowsOverstackQuickMove(false, true));
    assertFalse(MenuClickJob.allowsOverstackQuickMove(true, false));

    // Overstack QUICK_MOVE: 128 diamonds -> 64 left + 64 moved to player inventory.
    var empty = new MenuClickVerdict.SlotSnap(0, false, false, "", 0, 64);
    var pCursor = new MenuClickVerdict.SlotSnap(-1, false, false, "", 0, 64);
    var rPartial =
        MenuClickVerdict.classifyQuickMove(
            MenuClickVerdict.MenuKind.TWO_PARTITION_STORAGE,
            0,
            List.of(
                new MenuClickVerdict.SlotSnap(0, false, false, "minecraft:diamond", 128, 256),
                new MenuClickVerdict.SlotSnap(1, true, false, "", 0, 64)),
            List.of(
                new MenuClickVerdict.SlotSnap(0, false, false, "minecraft:diamond", 64, 256),
                new MenuClickVerdict.SlotSnap(1, true, false, "minecraft:diamond", 64, 64)),
            pCursor,
            pCursor,
            true,
            true);
    assertEquals(MenuClickVerdict.Status.VERIFIED, rPartial.status());
    assertEquals(64, rPartial.actualMoved());
    assertEquals(64, rPartial.remaining());

    // Overstack full transfer: 128 -> 0 across two 64-stacks in player inventory.
    var rFull =
        MenuClickVerdict.classifyQuickMove(
            MenuClickVerdict.MenuKind.TWO_PARTITION_STORAGE,
            0,
            List.of(
                new MenuClickVerdict.SlotSnap(0, false, false, "minecraft:diamond", 128, 256),
                new MenuClickVerdict.SlotSnap(1, true, false, "", 0, 64),
                new MenuClickVerdict.SlotSnap(2, true, false, "", 0, 64)),
            List.of(
                empty,
                new MenuClickVerdict.SlotSnap(1, true, false, "minecraft:diamond", 64, 64),
                new MenuClickVerdict.SlotSnap(2, true, false, "minecraft:diamond", 64, 64)),
            pCursor,
            pCursor,
            true,
            true);
    assertEquals(MenuClickVerdict.Status.VERIFIED, rFull.status());
    assertEquals(128, rFull.actualMoved());
    assertEquals(0, rFull.remaining());

    JsonObject receipt =
        JsonParser.parseString(
                ToolResultLedger.containerReceiptJson(
                    true,
                    true,
                    false,
                    false,
                    0,
                    64,
                    "minecraft:cobblestone",
                    "overworld@0,64,0",
                    "目标容器已满",
                    54,
                    0))
            .getAsJsonObject();
    assertEquals(54, receipt.get("container_slots").getAsInt());
    assertEquals(0, receipt.get("container_empty").getAsInt());
    assertTrue(receipt.get("container_full").getAsBoolean());
    assertEquals("CONTAINER_FULL", receipt.get("reason_code").getAsString());
  }
}
