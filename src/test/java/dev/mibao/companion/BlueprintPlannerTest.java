package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class BlueprintPlannerTest {
  @Test
  void onlyAnAbortedProjectCanReleaseUnresolvedWritesAndOptInScaffolds() {
    var cp = new com.google.gson.JsonObject();
    var rows = new com.google.gson.JsonArray();
    rows.add(new com.google.gson.JsonObject());
    cp.addProperty("state", "running");
    cp.add("scaffold_stack", rows);
    cp.add("unresolved_writes", rows);
    cp.addProperty("scaffolds_remaining", 1);
    assertThrows(IllegalArgumentException.class, () -> BlueprintPlanner.releaseAbortedBlockers(cp, false));
    cp.addProperty("state", "aborted");
    var preserve = BlueprintPlanner.releaseAbortedBlockers(cp, false);
    assertFalse(preserve.has("unresolved_writes"));
    assertTrue(preserve.has("scaffold_stack"));
    var relinquish = BlueprintPlanner.releaseAbortedBlockers(cp, true);
    assertEquals("aborted", relinquish.get("state").getAsString());
    assertEquals(0, relinquish.get("scaffolds_remaining").getAsInt());
    assertFalse(relinquish.has("scaffold_stack"));
    assertTrue(cp.has("unresolved_writes"));
    assertTrue(cp.has("scaffold_stack"));
  }

  @Test
  void terminalDifferencesPageIsBoundedReadOnlyAndStablePastTheEnd() {
    var rows = new com.google.gson.JsonArray();
    for (int i = 0; i < 103; i++) {
      var row = new com.google.gson.JsonObject();
      row.addProperty("step_index", i);
      rows.add(row);
    }
    var first = new com.google.gson.JsonObject();
    BlueprintPlanner.addDifferencePage(first, rows, -1, 1000);
    assertEquals(103, first.get("differences_total").getAsInt());
    assertEquals(100, first.get("differences_next_offset").getAsInt());
    first.getAsJsonArray("structure_differences").get(0).getAsJsonObject().addProperty("step_index", -1);
    assertEquals(0, rows.get(0).getAsJsonObject().get("step_index").getAsInt());
    var tail = new com.google.gson.JsonObject();
    BlueprintPlanner.addDifferencePage(tail, rows, 100, 10);
    assertEquals(3, tail.getAsJsonArray("structure_differences").size());
    assertFalse(tail.has("differences_next_offset"));
    BlueprintPlanner.addDifferencePage(tail, rows, Integer.MAX_VALUE, 10);
    assertTrue(tail.getAsJsonArray("structure_differences").isEmpty());
  }

  @Test
  void preservesSingleSlabHalfAndWaterStateInVanillaOnlyPlans() {
    String slab = "minecraft:oak_slab";
    var spec = new BlueprintFormat.BlueprintSpec("vanilla", "nbt", 3, 1, 1, List.of(
        new BlueprintFormat.Voxel(0, 0, 0, slab, Map.of("type", "top", "waterlogged", "false")),
        new BlueprintFormat.Voxel(1, 0, 0, slab, Map.of("type", "bottom", "waterlogged", "false")),
        new BlueprintFormat.Voxel(2, 0, 0, "minecraft:furnace",
            Map.of("facing", "north", "lit", "false"))), Map.of());
    var targets = BlueprintPlanner.allTargets(spec, 0, 64, 0, 0, 0);
    assertEquals(3, targets.size());
    assertEquals(Map.of(slab, 2, "minecraft:furnace", 1), BlueprintPlanner.billOfMaterials(spec));
    var top = targets.stream().filter(t -> t.wx() == 0).findFirst().orElseThrow();
    var bottom = targets.stream().filter(t -> t.wx() == 1).findFirst().orElseThrow();
    assertEquals("top", top.placementState().get("type").getAsString());
    assertEquals("bottom", bottom.placementState().get("type").getAsString());
    assertTrue(BlueprintPlanner.forbidsUpFace(top));
    assertFalse(BlueprintPlanner.forbidsUpFace(bottom));
    assertEquals(BlueprintPlanner.MatchStatus.STATE_MISMATCH,
        BlueprintPlanner.classifyBlock(slab, bottom.targetState(), false, top));
    assertEquals(BlueprintPlanner.MatchStatus.STATE_MISMATCH,
        BlueprintPlanner.classifyBlock(slab, Map.of("type", "top", "waterlogged", "true"), false, top));
  }

  @Test
  void permitsNoResendFromAnUnknownOrMerelyPredictedFirstWrite() {
    var half = BlueprintPlanner.MatchStatus.MERGE_SLAB;
    var matched = BlueprintPlanner.MatchStatus.MATCHED;
    assertFalse(BlueprintPlanner.canSettleWrite("first_slab", half, true, false));
    assertFalse(BlueprintPlanner.canSettleWrite("first_slab", half, false, true));
    assertFalse(BlueprintPlanner.canSettleWrite("block", half, true, true));
    assertFalse(BlueprintPlanner.canSettleWrite("block", BlueprintPlanner.MatchStatus.MISSING, false, true));
    assertFalse(BlueprintPlanner.canSettleWrite("scaffold", matched, true, true));
    assertTrue(BlueprintPlanner.canSettleWrite("first_slab", half, true, true));
    assertTrue(BlueprintPlanner.canSettleWrite("block", matched, false, true));
  }

  @Test
  void countsBothSlabWritesAndPreservesTheFinalStateAcrossResume() {
    String slab = "minecraft:cobblestone_slab";
    var spec = new BlueprintFormat.BlueprintSpec("slab", "nbt", 1, 1, 1,
        List.of(new BlueprintFormat.Voxel(0, 0, 0, slab,
            Map.of("type", "double", "waterlogged", "false"))), Map.of(slab, 1));
    var target = BlueprintPlanner.allTargets(spec, 6, 8, 10, 0, 0).get(0);
    assertEquals(2, BlueprintPlanner.billOfMaterials(spec).get(slab));
    assertEquals(2, BlueprintPlanner.materialRemaining(target,
        BlueprintPlanner.classifyBlock("minecraft:air", Map.of(), true, target)));
    for (String type : List.of("bottom", "top")) {
      var half = BlueprintPlanner.classifyBlock(slab,
          Map.of("type", type, "waterlogged", "false"), false, target);
      assertEquals(BlueprintPlanner.MatchStatus.MERGE_SLAB, half);
      assertEquals(1, BlueprintPlanner.materialRemaining(target, half));
    }
    var matched = BlueprintPlanner.classifyBlock(slab, target.targetState(), false, target);
    assertEquals(BlueprintPlanner.MatchStatus.MATCHED, matched);
    assertEquals(0, BlueprintPlanner.materialRemaining(target, matched));
    assertEquals(BlueprintPlanner.MatchStatus.STATE_MISMATCH, BlueprintPlanner.classifyBlock(
        slab, Map.of("type", "double", "waterlogged", "true"), false, target));
    assertEquals(BlueprintPlanner.MatchStatus.STATE_MISMATCH, BlueprintPlanner.classifyBlock(
        slab, Map.of("type", "bottom", "waterlogged", "true"), false, target));
    assertEquals(BlueprintPlanner.MatchStatus.BLOCKED_EXISTING, BlueprintPlanner.classifyBlock(
        "minecraft:oak_slab", Map.of("type", "bottom"), false, target));
  }

  @Test
  void keepsNonDirectFluidAsATargetAndRefusesCompletionWithAHole() {
    var spec = new BlueprintFormat.BlueprintSpec("water", "nbt", 2, 1, 1, List.of(
        new BlueprintFormat.Voxel(0, 0, 0, "minecraft:water", Map.of("level", "0")),
        new BlueprintFormat.Voxel(1, 0, 0, "minecraft:stone", Map.of())), Map.of());
    assertEquals(2, BlueprintPlanner.allTargets(spec, 0, 0, 0, 0, 0).size());
    assertEquals(Map.of("minecraft:stone", 1), BlueprintPlanner.billOfMaterials(spec));
    assertEquals("partial", BlueprintPlanner.completionState(2, 1, true, false));
    assertEquals("partial", BlueprintPlanner.completionState(2, 2, true, true));
    assertEquals("range_complete", BlueprintPlanner.completionState(2, 2, false, false));
    assertEquals("complete", BlueprintPlanner.completionState(2, 2, true, false));
  }

  @Test
  void mapsAttachedItemsStripsRuntimeStatesAndOrdersBottomUp() {
    var voxels =
        List.of(
            new BlueprintFormat.Voxel(
                0, 1, 0, "minecraft:wall_torch", Map.of("facing", "north", "lit", "true")),
            new BlueprintFormat.Voxel(
                0, 0, 0, "minecraft:oak_slab", Map.of("type", "double", "waterlogged", "true")),
            new BlueprintFormat.Voxel(
                1,
                0,
                0,
                "minecraft:oak_stairs",
                Map.of("facing", "east", "half", "top", "shape", "straight", "waterlogged", "false")));
    var spec =
        new BlueprintFormat.BlueprintSpec(
            "test", "nbt", 2, 2, 1, voxels, Map.of("minecraft:oak_slab", 1));

    var bom =
        BlueprintPlanner.diffBom(
            spec,
            Map.of("minecraft:torch", 1),
            Map.of("minecraft:oak_slab", 1));
    assertEquals(3, bom.size());
    var slabRow = bom.stream().filter(r -> r.itemId().equals("minecraft:oak_slab")).findFirst().orElseThrow();
    assertEquals(2, slabRow.need()); // type=double needs 2 slabs
    assertEquals(1, slabRow.missing());

    var filteredStairs =
        BlueprintPlanner.filterPlacementProperties(voxels.get(2).properties());
    assertEquals("east", filteredStairs.get("facing").getAsString());
    assertEquals("top", filteredStairs.get("half").getAsString());
    assertFalse(filteredStairs.has("shape"));
    assertFalse(filteredStairs.has("waterlogged"));

    var filteredDoubleSlab =
        BlueprintPlanner.filterPlacementProperties(voxels.get(1).properties());
    assertFalse(filteredDoubleSlab.has("type"));

    var queue = BlueprintPlanner.buildOrder(spec, 100, 64, 200, 0, 5);
    assertEquals(3, queue.size());
    assertEquals(64, queue.get(0).wy());
    assertEquals(64, queue.get(1).wy());
    assertEquals(65, queue.get(2).wy());
    assertEquals("minecraft:torch", queue.get(2).itemId());
  }

  @Test
  void prioritizesSupportedRoofPerimeterBeforeUnsupportedCenterAndVerifiesState() {
    // Y=0..2 perimeter wall ring (hollow center at (1, *, 1)), Y=3 solid 3x3 roof including center (1, 3, 1)
    List<BlueprintFormat.Voxel> voxels = new ArrayList<>();
    for (int y = 0; y <= 2; y++) {
      for (int x = 0; x <= 2; x++) {
        for (int z = 0; z <= 2; z++) {
          if (x == 1 && z == 1) continue;
          voxels.add(new BlueprintFormat.Voxel(x, y, z, "minecraft:stone_bricks", Map.of()));
        }
      }
    }
    for (int x = 0; x <= 2; x++) {
      for (int z = 0; z <= 2; z++) {
        voxels.add(
            new BlueprintFormat.Voxel(
                x,
                3,
                z,
                x == 0 ? "minecraft:oak_stairs" : "minecraft:oak_planks",
                x == 0 ? Map.of("facing", "east", "half", "bottom") : Map.of()));
      }
    }
    var spec =
        new BlueprintFormat.BlueprintSpec("hollow-tower", "litematic", 3, 4, 3, voxels, Map.of());
    var queue = BlueprintPlanner.buildOrder(spec, 0, 0, 0, 0, 3);
    int centerRoofIdx = -1;
    int firstRoofIdx = -1;
    BlueprintPlanner.BuildStep stairStep = null;
    for (int i = 0; i < queue.size(); i++) {
      var s = queue.get(i);
      if (s.wy() == 3) {
        if (firstRoofIdx < 0) firstRoofIdx = i;
        if (s.wx() == 1 && s.wz() == 1) centerRoofIdx = i;
        if (s.blockId().equals("minecraft:oak_stairs") && stairStep == null) stairStep = s;
      }
    }
    assertTrue(centerRoofIdx > firstRoofIdx, "unsupported center roof must schedule after perimeter");
    assertNotNull(stairStep);

    assertEquals(
        BlueprintPlanner.MatchStatus.MATCHED,
        BlueprintPlanner.classifyBlock(
            "minecraft:oak_stairs",
            Map.of("facing", "east", "half", "bottom", "waterlogged", "false"),
            false,
            stairStep));
    assertEquals(
        BlueprintPlanner.MatchStatus.STATE_MISMATCH,
        BlueprintPlanner.classifyBlock(
            "minecraft:oak_stairs", Map.of("facing", "west", "half", "bottom"), false, stairStep));
    assertEquals(
        BlueprintPlanner.MatchStatus.MISSING,
        BlueprintPlanner.classifyBlock("minecraft:air", Map.of(), true, stairStep));
    assertEquals(
        BlueprintPlanner.MatchStatus.BLOCKED_EXISTING,
        BlueprintPlanner.classifyBlock("minecraft:cobblestone", Map.of(), false, stairStep));
  }

  @Test
  void ordersRoofLayerInThreeWavesWithAxisLogsAndTopSlabsAfterWallsAndStairs() {
    List<BlueprintFormat.Voxel> voxels = new ArrayList<>();
    // Base Y=2 supporting perimeter
    for (int x = 0; x < 3; x++) {
      for (int z = 0; z < 3; z++) {
        voxels.add(new BlueprintFormat.Voxel(x, 2, z, "minecraft:oak_planks", Map.of()));
      }
    }
    // Roof Y=3 mixing Wave 3 torch, Wave 2 axis=x log & type=top slab, and Wave 1 stairs/planks
    voxels.add(new BlueprintFormat.Voxel(1, 3, 1, "minecraft:torch", Map.of()));
    voxels.add(new BlueprintFormat.Voxel(0, 3, 1, "minecraft:oak_log", Map.of("axis", "x")));
    voxels.add(new BlueprintFormat.Voxel(2, 3, 1, "minecraft:oak_slab", Map.of("type", "top")));
    voxels.add(
        new BlueprintFormat.Voxel(
            1, 3, 0, "minecraft:oak_stairs", Map.of("facing", "south", "half", "bottom")));

    var spec = new BlueprintFormat.BlueprintSpec("porch-layer", "litematic", 3, 4, 3, voxels, Map.of());
    var queue = BlueprintPlanner.buildOrder(spec, 0, 0, 0, 2, 3);

    int wave1StairIdx = -1, wave2LogIdx = -1, wave2TopSlabIdx = -1, wave3TorchIdx = -1;
    BlueprintPlanner.BuildStep stair = null, logX = null, topSlab = null;
    for (int i = 0; i < queue.size(); i++) {
      var s = queue.get(i);
      if (s.wy() != 3) continue;
      switch (s.blockId()) {
        case "minecraft:oak_stairs" -> {
          wave1StairIdx = i;
          stair = s;
        }
        case "minecraft:oak_log" -> {
          wave2LogIdx = i;
          logX = s;
        }
        case "minecraft:oak_slab" -> {
          wave2TopSlabIdx = i;
          topSlab = s;
        }
        case "minecraft:torch" -> wave3TorchIdx = i;
      }
    }
    assertTrue(wave1StairIdx >= 0 && wave2LogIdx > wave1StairIdx);
    assertTrue(wave2TopSlabIdx > wave1StairIdx);
    assertTrue(wave3TorchIdx > wave2LogIdx && wave3TorchIdx > wave2TopSlabIdx);
    assertFalse(BlueprintPlanner.forbidsUpFace(stair));
    assertTrue(BlueprintPlanner.forbidsUpFace(logX));
    assertTrue(BlueprintPlanner.forbidsUpFace(topSlab));
    assertEquals("north", BlueprintPlanner.requiredStanceSide(stair));
  }

  @Test
  void plansLargeFumoScaleBlueprintDeterministicallyWithinSpatialBudget() {
    // 41x27x19 shell (~6,500 voxels) matching Fumo scale
    List<BlueprintFormat.Voxel> voxels = new ArrayList<>();
    for (int y = 0; y < 27; y++) {
      for (int x = 0; x < 41; x++) {
        for (int z = 0; z < 19; z++) {
          if (x == 0 || x == 40 || z == 0 || z == 18 || y == 0 || y == 26) {
            voxels.add(new BlueprintFormat.Voxel(x, y, z, "minecraft:black_concrete", Map.of()));
          }
        }
      }
    }
    var spec =
        new BlueprintFormat.BlueprintSpec("fumo-synth", "litematic", 41, 27, 19, voxels, Map.of());
    long t0 = System.nanoTime();
    var q1 = BlueprintPlanner.buildOrder(spec, 10, -60, 10, 0, 26);
    long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
    var q2 = BlueprintPlanner.buildOrder(spec, 10, -60, 10, 0, 26);

    assertEquals(voxels.size(), q1.size());
    assertEquals(q1, q2);
    assertTrue(elapsedMs < 1500, "large blueprint planning took too long: " + elapsedMs + "ms");
    for (int i = 1; i < q1.size(); i++) {
      assertTrue(q1.get(i).wy() >= q1.get(i - 1).wy(), "must remain layer-monotonic");
    }
  }
}
