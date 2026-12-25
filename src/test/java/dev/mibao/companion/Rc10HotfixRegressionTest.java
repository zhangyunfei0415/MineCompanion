package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;

/** Regression tests for all 7 fixes in MineCompanion 0.9.3rc10 (NeoForge 1.21.1 · NeoNavigator). */
class Rc10HotfixRegressionTest {

  @Test
  void p01_worldTimeTrackerUsesDayTimeClockInsteadOfStaleClientSkyDarken() {
    for (long midnight : new long[] {16_875L, 17_009L, 18_445L}) {
      var snap =
          WorldTimeTracker.computeFromClock(
              midnight, false, true, false, false, 85_634, 1_000L, 1_020L, true, 0L);
      assertEquals(midnight, snap.dayTime());
      assertTrue(snap.isNight(), "expected night at day_time=" + midnight);
      assertTrue(snap.canSleepNow(), "expected sleepable at day_time=" + midnight);
      assertTrue(snap.phantomRisk());
    }

    var rollover =
        WorldTimeTracker.computeFromClock(
            40_875L, false, true, false, false, 0, 100L, 100L, true, 0L);
    assertEquals(16_875L, rollover.dayTime());
    assertTrue(rollover.isNight());
    assertTrue(rollover.canSleepNow());

    var noonClear =
        WorldTimeTracker.computeFromClock(
            6_000L, false, true, false, false, 0, 100L, 100L, true, 0L);
    assertFalse(noonClear.isNight());
    assertFalse(noonClear.canSleepNow());

    var noonThunder =
        WorldTimeTracker.computeFromClock(
            6_000L, false, true, true, true, 0, 100L, 100L, true, 0L);
    assertFalse(noonThunder.isNight());
    assertTrue(noonThunder.canSleepNow());

    var rainDusk =
        WorldTimeTracker.computeFromClock(
            12_010L, false, true, true, false, 0, 100L, 100L, true, 0L);
    assertFalse(rainDusk.isNight());
    assertTrue(rainDusk.canSleepNow());

    var fixedTime =
        WorldTimeTracker.computeFromClock(
            18_000L, true, false, false, false, 0, 100L, 100L, true, 0L);
    assertFalse(fixedTime.isNight());
    assertFalse(fixedTime.canSleepNow());
  }

  @Test
  void p02_pipezHitGeometryAndTransitionsSupportPerpendicularArmAndCoreHits() {
    var armEast = PipezCompat.candidateLocalHitPoints("east", PipezCompat.ClickTarget.ARM);
    assertFalse(armEast.isEmpty());
    for (double[] pt : armEast) {
      assertTrue(
          PipezCompat.isValidPipeHit(pt[0], pt[1], pt[2], "north", "east", PipezCompat.ClickTarget.ARM),
          "perpendicular face hit on east arm should be accepted: " + pt[0] + "," + pt[1] + "," + pt[2]);
    }

    var coreNorth = PipezCompat.candidateLocalHitPoints("north", PipezCompat.ClickTarget.CORE_FACE);
    assertFalse(coreNorth.isEmpty());
    for (double[] pt : coreNorth) {
      assertTrue(
          PipezCompat.isValidPipeHit(
              pt[0], pt[1], pt[2], "north", "north", PipezCompat.ClickTarget.CORE_FACE));
      assertFalse(
          PipezCompat.isValidPipeHit(
              pt[0], pt[1], pt[2], "east", "north", PipezCompat.ClickTarget.CORE_FACE));
    }

    var c2d =
        PipezCompat.planTransitions(
            PipezCompat.SideState.CONNECTED, PipezCompat.TargetMode.DISCONNECT, false, true);
    assertTrue(c2d.valid());
    assertEquals(List.of(PipezCompat.ClickTarget.ARM, PipezCompat.ClickTarget.ARM), c2d.steps());

    var c2e =
        PipezCompat.planTransitions(
            PipezCompat.SideState.CONNECTED, PipezCompat.TargetMode.EXTRACT, false, true);
    assertTrue(c2e.valid());
    assertEquals(List.of(PipezCompat.ClickTarget.ARM), c2e.steps());

    var d2c =
        PipezCompat.planTransitions(
            PipezCompat.SideState.DISCONNECTED, PipezCompat.TargetMode.CONNECT, false, true);
    assertTrue(d2c.valid());
    assertEquals(List.of(PipezCompat.ClickTarget.CORE_FACE), d2c.steps());
  }

  @Test
  void p03_craftGridWaitsForFreshContentRevisionAndPlansMultiMaterialLayouts() {
    assertFalse(CraftGridJob.isContentSyncSettled(5L, 6L, true));
    assertFalse(CraftGridJob.isContentSyncSettled(6L, 6L, false));
    assertTrue(CraftGridJob.isContentSyncSettled(6L, 6L, true));
    assertTrue(CraftGridJob.isContentSyncSettled(7L, 6L, true));

    // diamond_pickaxe layout (3 diamonds at 1,2,3 + 2 sticks at 5,8)
    verifyMultiMaterialPlan(
        Map.of(1, "minecraft:diamond", 2, "minecraft:diamond", 3, "minecraft:diamond"),
        Map.of(5, "minecraft:stick", 8, "minecraft:stick"),
        Map.of(10, Map.entry("minecraft:diamond", 3), 11, Map.entry("minecraft:stick", 2)));

    // powah:dielectric_casing layout (4 iron + 2 vertical rods + 2 horizontal rods)
    verifyMultiMaterialPlan(
        Map.of(
            1, "minecraft:iron_ingot",
            3, "minecraft:iron_ingot",
            7, "minecraft:iron_ingot",
            9, "minecraft:iron_ingot"),
        Map.of(
            2, "powah:dielectric_rod_horizontal",
            4, "powah:dielectric_rod",
            6, "powah:dielectric_rod",
            8, "powah:dielectric_rod_horizontal"),
        Map.of(
            10, Map.entry("minecraft:iron_ingot", 4),
            11, Map.entry("powah:dielectric_rod_horizontal", 2),
            12, Map.entry("powah:dielectric_rod", 2)));
  }

  private static void verifyMultiMaterialPlan(
      Map<Integer, String> primaryTargets,
      Map<Integer, String> secondaryTargets,
      Map<Integer, Map.Entry<String, Integer>> sources) {
    Map<Integer, GridFillPlanner.SlotState> working = new LinkedHashMap<>();
    for (int i = 1; i <= 9; i++) {
      working.put(i, new GridFillPlanner.SlotState(i, "", 0, 64, 64, true, true, true, true, false));
    }
    for (var e : sources.entrySet()) {
      working.put(
          e.getKey(),
          new GridFillPlanner.SlotState(
              e.getKey(),
              e.getValue().getKey(),
              e.getValue().getValue(),
              64,
              64,
              true,
              true,
              true,
              true,
              false));
    }
    Map<String, List<Integer>> byItem = new LinkedHashMap<>();
    primaryTargets.forEach((slot, id) -> byItem.computeIfAbsent(id, k -> new ArrayList<>()).add(slot));
    secondaryTargets.forEach((slot, id) -> byItem.computeIfAbsent(id, k -> new ArrayList<>()).add(slot));

    for (var entry : byItem.entrySet()) {
      String fp = entry.getKey();
      List<Integer> srcs = new ArrayList<>();
      for (var s : working.values()) {
        if (s.slot() >= 10 && s.count() > 0 && fp.equals(s.fingerprint())) srcs.add(s.slot());
      }
      Map<Integer, Integer> targets = new LinkedHashMap<>();
      for (int slot : entry.getValue()) targets.put(slot, 1);
      var plan = GridFillPlanner.planExact(working, srcs, targets, fp, true);
      assertTrue(plan.feasible(), "plan must be feasible for " + fp + ": " + plan.errorDetail());
      for (var upd : plan.finalCounts().entrySet()) {
        var old = working.get(upd.getKey());
        if (old != null && old.count() != upd.getValue()) {
          working.put(
              upd.getKey(),
              new GridFillPlanner.SlotState(
                  old.slot(),
                  upd.getValue() == 0 ? "" : fp,
                  upd.getValue(),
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
    primaryTargets.forEach((slot, id) -> assertEquals(1, working.get(slot).count()));
    secondaryTargets.forEach((slot, id) -> assertEquals(1, working.get(slot).count()));
  }

  @Test
  void p11_exMachinisEmptyVerificationAllowsEmptyAndBlocksNonEmpty() {
    assertTrue(MiningJob.isExMachinisOrSyncedEmptyMachine("exmachinis:flux_hammer"));
    assertTrue(MiningJob.isExMachinisOrSyncedEmptyMachine("exmachinis:flux_sieve"));
    assertTrue(MiningJob.isExMachinisOrSyncedEmptyMachine("exmachinis:flux_compactor"));
    assertTrue(MiningJob.isExMachinisOrSyncedEmptyMachine("exmachinis:item_buffer"));

    assertTrue(
        BreakPolicy.denial("exmachinis:flux_hammer", true, true, true, false, false, false, false)
            .startsWith("[UNSUPPORTED_MACHINE]"));
    assertEquals(
        "",
        BreakPolicy.denial("exmachinis:flux_hammer", true, true, true, true, false, false, true));

    CompoundTag emptyExM = new CompoundTag();
    CompoundTag invEmpty = new CompoundTag();
    invEmpty.put("Items", new ListTag());
    CompoundTag upgEmpty = new CompoundTag();
    upgEmpty.put("Items", new ListTag());
    emptyExM.put("inventory", invEmpty);
    emptyExM.put("upgrades", upgEmpty);
    assertTrue(MiningJob.isCompoundEmptyMachineNbt(emptyExM));

    CompoundTag withUpgrade = emptyExM.copy();
    ListTag upgItems = new ListTag();
    CompoundTag stack = new CompoundTag();
    stack.putString("id", "exmachinis:gold_upgrade");
    upgItems.add(stack);
    withUpgrade.getCompound("upgrades").orElseThrow().put("Items", upgItems);
    assertFalse(MiningJob.isCompoundEmptyMachineNbt(withUpgrade));

    CompoundTag withInput = emptyExM.copy();
    ListTag invItems = new ListTag();
    CompoundTag cobble = new CompoundTag();
    cobble.putString("id", "minecraft:cobblestone");
    invItems.add(cobble);
    withInput.getCompound("inventory").orElseThrow().put("Items", invItems);
    assertFalse(MiningJob.isCompoundEmptyMachineNbt(withInput));

    assertFalse(MiningJob.isCompoundEmptyMachineNbt(new CompoundTag()));
  }

  @Test
  void p21_productionTaskFastFailsFullBagAndPrefersCanonicalVanillaStickRecipe() {
    var planner =
        new RecipePlanner(
            List.of(
                new RecipePlanner.Recipe(
                    "reliquary:witch_hat_to_stick",
                    "minecraft:stick",
                    4,
                    List.of(Set.of("reliquary:witch_hat")),
                    false),
                new RecipePlanner.Recipe(
                    "minecraft:stick",
                    "minecraft:stick",
                    4,
                    List.of(
                        Set.of("minecraft:oak_planks", "minecraft:spruce_planks"),
                        Set.of("minecraft:oak_planks", "minecraft:spruce_planks")),
                    false)));
    var needs = planner.diagnoseDirectNeeds("minecraft:stick", 4, Map.of());
    assertFalse(needs.containsKey("reliquary:witch_hat"));
    assertEquals(2, needs.get("minecraft:oak_planks"));

    List<InventoryCapacityPlanner.BagSlot> fullBag =
        IntStream.range(0, 36)
            .mapToObj(
                i ->
                    new InventoryCapacityPlanner.BagSlot(
                        i, "minecraft:cobblestone", 64, 64, false, 0))
            .toList();
    assertTrue(ProductionTask.bagFullForNewOutput(fullBag, "minecraft:stick"));

    List<InventoryCapacityPlanner.BagSlot> mergeable = new ArrayList<>(fullBag);
    mergeable.set(0, new InventoryCapacityPlanner.BagSlot(0, "minecraft:stick", 12, 64, false, 0));
    assertFalse(ProductionTask.bagFullForNewOutput(mergeable, "minecraft:stick"));

    List<InventoryCapacityPlanner.BagSlot> withEmpty = new ArrayList<>(fullBag);
    withEmpty.set(35, new InventoryCapacityPlanner.BagSlot(35, "", 0, 64, false, 0));
    assertFalse(ProductionTask.bagFullForNewOutput(withEmpty, "minecraft:stick"));
  }

  @Test
  void p22_toolNoProgressGuardCatchesGroundDropUnchangedCobblestoneOnHammer() {
    ToolNoProgressGuard guard = new ToolNoProgressGuard(3);
    boolean np =
        ToolNoProgressGuard.isNoProgressLoss(
            "exdeorum:compressed_iron_hammer",
            "minecraft:cobblestone",
            1,
            true,
            0,
            Set.of(),
            true,
            Set.of("minecraft:cobblestone"));
    assertTrue(np);
    assertEquals(
        ToolNoProgressGuard.Verdict.STRIKE,
        guard.record("exdeorum:compressed_iron_hammer", "minecraft:cobblestone", true).verdict());
    assertEquals(
        ToolNoProgressGuard.Verdict.STRIKE,
        guard.record("exdeorum:compressed_iron_hammer", "minecraft:cobblestone", true).verdict());
    assertEquals(
        ToolNoProgressGuard.Verdict.TRIGGERED,
        guard.record("exdeorum:compressed_iron_hammer", "minecraft:cobblestone", true).verdict());

    // Crushing cobblestone into gravel MUST NOT trigger.
    assertFalse(
        ToolNoProgressGuard.isNoProgressLoss(
            "exdeorum:compressed_iron_hammer",
            "minecraft:cobblestone",
            1,
            true,
            0,
            Set.of(),
            true,
            Set.of("minecraft:gravel")));

    // Normal pickaxe mining cobblestone MUST NOT trigger.
    assertFalse(
        ToolNoProgressGuard.isNoProgressLoss(
            "minecraft:iron_pickaxe",
            "minecraft:cobblestone",
            1,
            true,
            0,
            Set.of(),
            true,
            Set.of("minecraft:cobblestone")));
  }

  @Test
  void p23_lowDurabilityWarningAlwaysCoversCriticalStopThreshold() {
    var goldAt5 = ToolDurabilityPolicy.inspect(27, 32);
    assertEquals(5, goldAt5.remaining());
    assertEquals(15.6, goldAt5.durabilityPct(), 0.05);
    assertTrue(goldAt5.criticalStop());
    assertTrue(goldAt5.lowWarning());

    var goldAt6 = ToolDurabilityPolicy.inspect(26, 32);
    assertEquals(6, goldAt6.remaining());
    assertFalse(goldAt6.criticalStop());
    assertFalse(goldAt6.lowWarning());
  }
}
