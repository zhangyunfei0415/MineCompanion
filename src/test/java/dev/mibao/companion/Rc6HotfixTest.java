package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.world.inventory.ContainerInput;
import org.junit.jupiter.api.Test;

class Rc6HotfixTest {

  @Test
  void platformCandidateStancesAreInteriorFirstAndBoundedEdgeLean() {
    var anchor = new PlatformPlan.Cell(4874, 13037);
    var target = new PlatformPlan.Cell(4875, 13037);
    var stances = PlatformPlan.candidateStances(target, anchor);
    assertEquals(5, stances.size());
    assertFalse(stances.get(0).edgeLean());
    assertEquals(4874.5, stances.get(0).x(), 1e-6);
    assertFalse(stances.get(1).edgeLean());
    assertTrue(PlatformPlan.isSafelyInsideCell(stances.get(1).x(), stances.get(1).z(), anchor));
    assertTrue(stances.get(2).edgeLean());
    assertTrue(stances.get(3).edgeLean());
    assertTrue(stances.get(4).edgeLean());
    assertTrue(PlatformPlan.overlap(stances.get(2).x(), stances.get(2).z(), 0.3, anchor) >= 0.14);
    assertTrue(PlatformPlan.overlap(stances.get(3).x(), stances.get(3).z(), 0.3, anchor) >= 0.11);
    assertTrue(PlatformPlan.overlap(stances.get(4).x(), stances.get(4).z(), 0.3, anchor) >= 0.10);
  }

  @Test
  void platformSlabSideVHandlesFullBottomAndTopAnchors() {
    assertEquals(0.25, PlatformPlan.slabSideV(false, false, true), 1e-6);
    assertEquals(0.75, PlatformPlan.slabSideV(false, false, false), 1e-6);
    assertEquals(0.5, PlatformPlan.slabSideV(true, false, true), 1e-6);
    assertEquals(-1.0, PlatformPlan.slabSideV(false, true, true), 1e-6);
    assertEquals(0.5, PlatformPlan.slabSideV(false, true, false), 1e-6);
    assertEquals(-1.0, PlatformPlan.slabSideV(true, false, false), 1e-6);
  }

  @Test
  void platformRetreatDetectionAndVoidEdgeBridgePlatformSimulation() {
    Set<PlatformPlan.Cell> solid = new HashSet<>();
    for (int x = 4871; x <= 4874; x++) {
      solid.add(new PlatformPlan.Cell(x, 13037));
      solid.add(new PlatformPlan.Cell(x, 13038));
    }
    assertFalse(PlatformPlan.requiresSafeRetreat(4874.5, 13037.5, 0.3, solid::contains));
    assertTrue(PlatformPlan.requiresSafeRetreat(4875.05, 13037.5, 0.3, solid::contains));
    assertTrue(PlatformPlan.requiresSafeRetreat(4874.95, 13037.5, 0.3, solid::contains));

    // Simulate 5x2 east bridge from (4875, 71, 13037)
    var bridgeArea = PlatformPlan.bridge(4875, 71, 13037, "east", 5, 2);
    var bridgeSolid = new HashSet<>(solid);
    var start = new PlatformPlan.Cell(4874, 13037);
    int placed = 0;
    while (placed < 10) {
      var tree = PlatformPlan.walkTree(start, bridgeSolid::contains, 64);
      var layout = PlatformPlan.Layout.of(bridgeArea);
      var next =
          PlatformPlan.nextPlacement(
              layout,
              tree,
              bridgeSolid::contains,
              c -> !bridgeSolid.contains(c),
              (c, nb) ->
                  PlatformPlan.candidateStances(c, nb).stream()
                      .anyMatch(s -> PlatformPlan.overlap(s.x(), s.z(), 0.3, nb) >= 0.07),
              (c, nb) -> c.x() - 4875);
      assertTrue(next.isPresent(), "Bridge stalled at placed=" + placed);
      bridgeSolid.add(next.get().target());
      placed++;
    }
    assertEquals(10, placed);

    // Simulate 6x2 platform from (4874, 71, 13037)
    var platArea = PlatformPlan.rectangle(4874, 71, 13037, 6, 2);
    var platSolid = new HashSet<>(solid);
    int platPlaced = 0;
    while (true) {
      var tree = PlatformPlan.walkTree(start, platSolid::contains, 64);
      var layout = PlatformPlan.Layout.of(platArea);
      var next =
          PlatformPlan.nextPlacement(
              layout,
              tree,
              platSolid::contains,
              c -> !platSolid.contains(c),
              (c, nb) ->
                  PlatformPlan.candidateStances(c, nb).stream()
                      .anyMatch(s -> PlatformPlan.overlap(s.x(), s.z(), 0.3, nb) >= 0.07),
              (c, nb) -> c.x() - 4874);
      if (next.isEmpty()) break;
      platSolid.add(next.get().target());
      platPlaced++;
    }
    assertEquals(10, platPlaced);
  }

  @Test
  void autoActionScreenExemptionAndDrainableBlockEntityParsing() {
    assertTrue(GeneratorPolicy.isAllowedAutoActionScreen(false, false, false, true));
    assertTrue(GeneratorPolicy.isAllowedAutoActionScreen(true, true, true, true));
    assertFalse(GeneratorPolicy.isAllowedAutoActionScreen(false, true, true, true));
    assertFalse(GeneratorPolicy.isAllowedAutoActionScreen(true, true, false, true));
    assertFalse(GeneratorPolicy.isAllowedAutoActionScreen(true, true, true, false));

    assertTrue(
        GeneratorPolicy.hasDrainableBlockEntityEntry(
            "contents", "[{Slot:0,id:\"minecraft:dirt\"},{Slot:1,id:\"minecraft:air\"}]"));
    assertFalse(
        GeneratorPolicy.hasDrainableBlockEntityEntry(
            "contents", "[{Slot:0,id:\"minecraft:air\"},{Slot:1,id:\"minecraft:empty\"}]"));
    assertTrue(
        GeneratorPolicy.hasDrainableBlockEntityEntry(
            "contents", "[{Slot:0,id:\"ae2:1k_storage_cell\"}]"));
    assertFalse(
        GeneratorPolicy.hasDrainableBlockEntityEntry("contents", "[{Slot:0,Count:0b}]"));
    assertTrue(GeneratorPolicy.hasDrainableBlockEntityEntry("contents", "minecraft:dirt"));
    assertFalse(GeneratorPolicy.hasDrainableBlockEntityEntry("contents", "minecraft:air"));
    assertFalse(GeneratorPolicy.hasDrainableBlockEntityEntry("contents", "{}"));
    assertFalse(GeneratorPolicy.hasDrainableBlockEntityEntry("contents", "[]"));
    assertFalse(
        GeneratorPolicy.hasDrainableBlockEntityEntry("mesh", "{id:\"exdeorum:string_mesh\"}"));
    assertTrue(GeneratorPolicy.hasDrainableBlockEntityEntry("progress", "0.3f"));
    assertFalse(GeneratorPolicy.hasDrainableBlockEntityEntry("progress", "0.0f"));
  }

  @Test
  void guiSlotResolvesActionAliasAndForcesRefreshOnQuickMoveAndCrafting() {
    JsonObject onlyAction = new JsonObject();
    onlyAction.addProperty("action", "quick_move");
    assertEquals("QUICK_MOVE", Agent.resolveSlotClickType(onlyAction));

    JsonObject onlyType = new JsonObject();
    onlyType.addProperty("type", "swap");
    assertEquals("SWAP", Agent.resolveSlotClickType(onlyType));

    JsonObject empty = new JsonObject();
    assertEquals("PICKUP", Agent.resolveSlotClickType(empty));

    JsonObject matching = new JsonObject();
    matching.addProperty("type", "QUICK_MOVE");
    matching.addProperty("action", "quick_move");
    assertEquals("QUICK_MOVE", Agent.resolveSlotClickType(matching));

    JsonObject conflict = new JsonObject();
    conflict.addProperty("type", "PICKUP");
    conflict.addProperty("action", "QUICK_MOVE");
    assertThrows(IllegalArgumentException.class, () -> Agent.resolveSlotClickType(conflict));

    assertTrue(MenuClickJob.shouldForceRefresh("FLUENT", ContainerInput.QUICK_MOVE, false, false));
    assertTrue(MenuClickJob.shouldForceRefresh("FLUENT", ContainerInput.PICKUP, true, false));
    assertTrue(MenuClickJob.shouldForceRefresh("FLUENT", ContainerInput.PICKUP, false, true));
    assertFalse(MenuClickJob.shouldForceRefresh("FLUENT", ContainerInput.PICKUP, false, false));
    assertTrue(MenuClickJob.shouldForceRefresh("STRICT", ContainerInput.PICKUP, false, false));
  }

  @Test
  void bucketVerificationSupportsBlockEntityTankAndInfiniteSourceRefill() {
    assertTrue(
        ItemOnBlockOperation.verifyVanillaBucket(false, false, false, true, false, true, false));
    assertTrue(
        ItemOnBlockOperation.verifyVanillaBucket(true, false, false, false, true, true, false));
    assertFalse(
        ItemOnBlockOperation.verifyVanillaBucket(false, false, false, true, false, false, false));
    assertFalse(
        ItemOnBlockOperation.verifyVanillaBucket(false, false, false, true, false, true, true));
    assertTrue(ItemOnBlockOperation.verifyModdedFluidUse(true, false, true, false, false));
    assertTrue(ItemOnBlockOperation.verifyModdedFluidUse(true, false, false, true, false));
    assertFalse(ItemOnBlockOperation.verifyModdedFluidUse(false, true, true, true, true));
  }

  @Test
  void toolDurabilityPolicyCatchesPickleTweaksBrokenToolsAndModifierLimit() {
    assertTrue(ToolDurabilityPolicy.isBroken(true, 130, 129, 0, false, false));
    assertTrue(ToolDurabilityPolicy.isBroken(true, 130, 50, 0, true, false));
    assertTrue(ToolDurabilityPolicy.isBroken(true, 130, 128, 0, false, true));
    assertFalse(ToolDurabilityPolicy.isBroken(true, 130, 50, 1, false, false));
    assertFalse(ToolDurabilityPolicy.isBroken(true, 1, 0, 0, false, false));
    assertTrue(ToolDurabilityPolicy.hasBrokenMarker("{Broken:1b}", "", List.of()));
    assertTrue(ToolDurabilityPolicy.hasBrokenMarker("{tic_broken:true}", "", List.of()));
    assertTrue(ToolDurabilityPolicy.hasBrokenMarker("", "Your 石锤 is broken!", List.of()));
    assertTrue(ToolDurabilityPolicy.hasBrokenMarker("", "", List.of("已损坏")));
    assertFalse(ToolDurabilityPolicy.hasBrokenMarker("{Damage:50}", "Stone Hammer", List.of("OK")));
    assertEquals(300, MiningJob.MODIFIER_MAX_TICKS);
  }
}
