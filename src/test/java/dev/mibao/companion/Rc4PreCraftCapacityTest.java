package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** W4 rc4 capacity recovery for a craft whose inputs stay in an existing stack while output needs a slot. */
class Rc4PreCraftCapacityTest {
  private static List<InventoryCapacityPlanner.BagSlot> fullBagWithPlanks() {
    List<InventoryCapacityPlanner.BagSlot> slots = new ArrayList<>();
    slots.add(
        new InventoryCapacityPlanner.BagSlot(
            0, "minecraft:spruce_planks#", 64, 64, false, 0));
    for (int i = 1; i < 36; i++) {
      slots.add(
          new InventoryCapacityPlanner.BagSlot(
              i, "minecraft:dirt#" + i, 64, 64, false, 0));
    }
    return slots;
  }

  @Test
  void fullBagCrafWithSurvivingInputStackReportsOneSlotDeficit() {
    var slots = fullBagWithPlanks();
    var removals = Map.of("minecraft:spruce_planks#", 6);
    var addition =
        List.of(new InventoryCapacityPlanner.ItemSpec("minecraft:spruce_stairs#", 4, 64));
    var report =
        InventoryCapacityPlanner.simulateOccupancy(slots, removals, addition, List.of(), null);
    assertFalse(report.fits());
    assertEquals(1, report.deficitSlots());
    assertEquals(0, report.emptySlotsBefore());

    var plan =
        InventoryCapacityPlanner.planSpaceRecovery(slots, 1, List.of("建筑暂存箱"), true);
    assertEquals(InventoryCapacityPlanner.RecoveryStrategy.STAGE_TO_CONTAINER, plan.strategy());
    assertEquals(1, plan.stagingManifest().size());
    assertEquals("建筑暂存箱", plan.stagingManifest().get(0).containerRef());
    assertFalse(plan.stagingManifest().get(0).fingerprint().isBlank());
  }

  @Test
  void noEmptySlotButCompatiblePartialStackStillFitsOutput() {
    var slots = new ArrayList<>(fullBagWithPlanks());
    slots.set(0, new InventoryCapacityPlanner.BagSlot(0, "minecraft:spruce_planks#", 64, 64, false, 0));
    // Replace one stack by a partial output stack and keep 6 planks consumed from the wood stack.
    slots.set(1, new InventoryCapacityPlanner.BagSlot(1, "minecraft:spruce_stairs#", 60, 64, false, 0));
    slots.set(
        2,
        new InventoryCapacityPlanner.BagSlot(
            2,
            "minecraft:oak_log#",
            6,
            64,
            false,
            0));
    var removals = new LinkedHashMap<String, Integer>();
    removals.put("minecraft:oak_log#", 6);
    var addition =
        List.of(new InventoryCapacityPlanner.ItemSpec("minecraft:spruce_stairs#", 4, 64));
    var report =
        InventoryCapacityPlanner.simulateOccupancy(slots, removals, addition, List.of(), null);
    assertTrue(report.fits(), report.recommendation());
    assertEquals(0, report.deficitSlots());
  }

  @Test
  void protectedRecipeInputsAreNeverChosenForStaging() {
    var slots = fullBagWithPlanks();
    var plan =
        InventoryCapacityPlanner.planSpaceRecovery(
            slots, 1, List.of("建筑暂存箱"), true, java.util.Set.of("minecraft:spruce_planks"));
    assertEquals(InventoryCapacityPlanner.RecoveryStrategy.STAGE_TO_CONTAINER, plan.strategy());
    assertEquals("minecraft:dirt#1", plan.stagingManifest().get(0).fingerprint());
    var blocked =
        InventoryCapacityPlanner.planSpaceRecovery(
            slots,
            1,
            List.of("建筑暂存箱"),
            true,
            java.util.Set.of("minecraft:spruce_planks", "minecraft:dirt"));
    assertEquals(InventoryCapacityPlanner.RecoveryStrategy.BLOCKED, blocked.strategy());
  }

  @Test
  void protectedSlotsCannotBeReclaimedOrOverwritten() {
    List<InventoryCapacityPlanner.BagSlot> slots = new ArrayList<>();
    for (int i = 0; i < 36; i++) {
      slots.add(
          new InventoryCapacityPlanner.BagSlot(
              i,
              i == 0 ? "minecraft:spruce_planks#" : "minecraft:dirt#" + i,
              i == 0 ? 64 : 1,
              64,
              true,
              0));
    }
    var report =
        InventoryCapacityPlanner.simulateOccupancy(
            slots,
            Map.of("minecraft:spruce_planks#", 6),
            List.of(new InventoryCapacityPlanner.ItemSpec("minecraft:spruce_stairs#", 4, 64)),
            List.of(),
            null);
    assertFalse(report.fits());
    assertEquals(
        InventoryCapacityPlanner.RecoveryStrategy.BLOCKED,
        InventoryCapacityPlanner.planSpaceRecovery(slots, 1, List.of("temporary"), true).strategy());
  }
}
