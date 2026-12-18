package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Covers R05, R06, R10, and end-to-end zero-dependency S0 simulation. */
class Rc3MaterialPrepAndCapacityTest {
  @Test
  void r05DatapackOverrideCycleExclusionAndSurplusCarryoverWorkCleanly() {
    var cache = new RecipeDagPlanner.EffectiveRecipeCache();
    // Scope A generation 1: datapack overrides default 3->12 bamboo to 4->21!
    var recipesGen1 =
        List.of(
            new RecipePlanner.Recipe(
                "ftb:bamboo_21",
                "minecraft:bamboo",
                21,
                List.of(Set.of("mysticalagriculture:nature_essence"), Set.of("mysticalagriculture:nature_essence"),
                    Set.of("mysticalagriculture:nature_essence"), Set.of("mysticalagriculture:nature_essence")),
                true),
            new RecipePlanner.Recipe(
                "minecraft:bamboo_block",
                "minecraft:bamboo_block",
                1,
                Collections.nCopies(9, Set.of("minecraft:bamboo")),
                true),
            // Cycle candidate A -> B -> A must never hang
            new RecipePlanner.Recipe("bad:cycle_a", "ex:cyc_a", 1, List.of(Set.of("ex:cyc_b")), false),
            new RecipePlanner.Recipe("bad:cycle_b", "ex:cyc_b", 1, List.of(Set.of("ex:cyc_a")), false));

    // Target 3 bamboo_block (needs 27 bamboo = 2 batches of 21 -> 42 bamboo, leaving 15 bamboo surplus carried over!)
    var dag1 =
        RecipeDagPlanner.expandTargets(
            Map.of("minecraft:bamboo_block", 3),
            Map.of("mysticalagriculture:nature_essence", 10),
            recipesGen1,
            true,
            true,
            cache,
            "serverA",
            1L);
    assertTrue(dag1.feasible());
    assertEquals(15, dag1.remainingSurplus().getOrDefault("minecraft:bamboo", 0));

    // Sample cache invalidation across server switch / reload gen mismatch
    cache.recordSample(
        "serverA",
        1L,
        "ftb:bamboo_21",
        "minecraft:bamboo",
        new RecipeDagPlanner.SampleResult(true, 21, 21, Map.of("mysticalagriculture:nature_essence", 4), Map.of(), "ok"));
    assertTrue(cache.get("serverA", 1L, "ftb:bamboo_21", "minecraft:bamboo").isPresent());
    assertTrue(cache.get("serverB", 1L, "ftb:bamboo_21", "minecraft:bamboo").isEmpty());
    assertTrue(cache.isInvalidatedOnMismatch("serverA", 1L, "ftb:bamboo_21", "minecraft:bamboo", 12));
    assertTrue(cache.get("serverA", 1L, "ftb:bamboo_21", "minecraft:bamboo").isEmpty());

    // Cycle target halts gracefully without infinite recursion
    var cyc =
        RecipeDagPlanner.expandTargets(
            Map.of("ex:cyc_a", 1), Map.of(), recipesGen1, true, true, cache, "serverA", 2L);
    assertFalse(cyc.feasible());
    assertFalse(cyc.cycleRejectedRecipes().isEmpty());
  }

  @Test
  void r06CapacityAllowsMergeOnZeroEmptySlotsAndNeverDropsOnFullBag() {
    List<InventoryCapacityPlanner.BagSlot> zeroEmptyMergeable = new ArrayList<>();
    zeroEmptyMergeable.add(new InventoryCapacityPlanner.BagSlot(0, "minecraft:spruce_planks#", 20, 64, false, 0));
    zeroEmptyMergeable.add(new InventoryCapacityPlanner.BagSlot(1, "minecraft:diamond_pickaxe#", 1, 1, true, 0));
    for (int i = 2; i < 36; i++) {
      zeroEmptyMergeable.add(new InventoryCapacityPlanner.BagSlot(i, "minecraft:stone#", 64, 64, false, 0));
    }
    var mergeReport =
        InventoryCapacityPlanner.simulateOccupancy(
            zeroEmptyMergeable,
            Map.of(),
            List.of(new InventoryCapacityPlanner.ItemSpec("minecraft:spruce_planks#", 12, 64)),
            List.of(),
            null);
    assertTrue(mergeReport.fits(), "0 empty slots must succeed when output merges cleanly into slot 0");
    assertEquals(0, mergeReport.emptySlotsBefore());

    // Truly full bag -> recommends COMPACT or STAGE_TO_CONTAINER, never drop on ground
    List<InventoryCapacityPlanner.BagSlot> trulyFull = new ArrayList<>();
    for (int i = 0; i < 36; i++) {
      trulyFull.add(new InventoryCapacityPlanner.BagSlot(i, "minecraft:cobblestone#", 32, 64, false, 0));
    }
    var compactPlan = InventoryCapacityPlanner.planSpaceRecovery(trulyFull, 2, List.of("缓冲箱"), true);
    assertEquals(InventoryCapacityPlanner.RecoveryStrategy.COMPACT_INVENTORY, compactPlan.strategy());

    List<InventoryCapacityPlanner.BagSlot> nonMergeFull = new ArrayList<>();
    for (int i = 0; i < 36; i++) {
      nonMergeFull.add(new InventoryCapacityPlanner.BagSlot(i, "ex:item_" + i + "#", 1, 1, i == 0, 0));
    }
    var stagePlan = InventoryCapacityPlanner.planSpaceRecovery(nonMergeFull, 1, List.of("缓冲箱"), true);
    assertEquals(InventoryCapacityPlanner.RecoveryStrategy.STAGE_TO_CONTAINER, stagePlan.strategy());
    assertFalse(stagePlan.stagingManifest().isEmpty());
    assertEquals("缓冲箱", stagePlan.stagingManifest().get(0).containerRef());
  }

  @Test
  void r10AndS0EndToEndMaterialPrepThreeModesSelfAliasAndZeroDepSprucePlan() {
    // 1. Exact B1 three quantity-mode numbers: target=128, init=20, aiDelivered=60, player=12, removed=32, current=60
    var removed32 = new MaterialPrepPlan.LineLedger("minecraft:spruce_stairs", 128, 20, 60, 60, 12, 32, 0);
    assertEquals(68, MaterialPrepPlan.computeLineDeficit(MaterialPrepPlan.QuantityMode.TARGET_STOCK, removed32));
    assertEquals(68, MaterialPrepPlan.computeLineDeficit(MaterialPrepPlan.QuantityMode.DELTA_DELIVERY, removed32));
    assertEquals(36, MaterialPrepPlan.computeLineDeficit(MaterialPrepPlan.QuantityMode.CANNON_CONSUMPTION, removed32));

    // When removed = 0 -> current = 20 + 60 + 12 = 92
    var removed0 = new MaterialPrepPlan.LineLedger("minecraft:spruce_stairs", 128, 20, 92, 60, 12, 0, 0);
    assertEquals(36, MaterialPrepPlan.computeLineDeficit(MaterialPrepPlan.QuantityMode.TARGET_STOCK, removed0));
    assertEquals(68, MaterialPrepPlan.computeLineDeficit(MaterialPrepPlan.QuantityMode.DELTA_DELIVERY, removed0));
    assertEquals(36, MaterialPrepPlan.computeLineDeficit(MaterialPrepPlan.QuantityMode.CANNON_CONSUMPTION, removed0));

    // 2. Self-alias & cross-dimension ambiguity detection
    var chestSrcRenamed = new MaterialPrepPlan.PhysicalContainer("木材箱", "minecraft:overworld", 10, 64, 20, "minecraft:chest", false, Map.of());
    var chestDestSame = new MaterialPrepPlan.PhysicalContainer("建筑箱", "minecraft:overworld", 10, 64, 20, "minecraft:chest", false, Map.of());
    var selfAlias =
        MaterialPrepPlan.build(
            "p1",
            MaterialPrepPlan.QuantityMode.TARGET_STOCK,
            1,
            List.of(removed0),
            Set.of(),
            Map.of(),
            List.of(chestSrcRenamed),
            chestDestSame,
            Map.of(),
            Map.of(),
            List.of(),
            true,
            true,
            null,
            "s",
            1L);
    assertTrue(selfAlias.circularAliasDetected());
    assertTrue(selfAlias.error().contains("[CONTAINER_SELF_ALIAS]"));

    var dim2Chest = new MaterialPrepPlan.PhysicalContainer("建筑箱", "minecraft:the_nether", 10, 64, 20, "minecraft:chest", true, Map.of());
    assertTrue(
        MaterialPrepPlan.detectAmbiguousRef("建筑箱", List.of(chestDestSame, dim2Chest))
            .contains("[CONTAINER_ALIAS_AMBIGUOUS]"));

    // 3. Zero-mod S0 fixture: 64 spruce_log -> 128 spruce_stairs + 64 spruce_planks cleanly using intermediate plank surplus!
    List<RecipePlanner.Recipe> vanillaSpruceRecipes =
        List.of(
            new RecipePlanner.Recipe("minecraft:spruce_planks", "minecraft:spruce_planks", 4, List.of(Set.of("minecraft:spruce_log")), false),
            new RecipePlanner.Recipe(
                "minecraft:spruce_stairs",
                "minecraft:spruce_stairs",
                4,
                Collections.nCopies(6, Set.of("minecraft:spruce_planks")),
                true));
    var sourceBox =
        new MaterialPrepPlan.PhysicalContainer(
            "原木箱", "minecraft:overworld", 2, 64, 2, "minecraft:chest", true, Map.of("minecraft:spruce_log", 64));
    var destBox =
        new MaterialPrepPlan.PhysicalContainer(
            "建筑箱", "minecraft:overworld", 6, 64, 2, "minecraft:chest", true, Map.of());
    var s0 =
        MaterialPrepPlan.build(
            "s0-plan",
            MaterialPrepPlan.QuantityMode.TARGET_STOCK,
            1,
            List.of(
                new MaterialPrepPlan.LineLedger("minecraft:spruce_stairs", 128, 0, 0, 0, 0, 0, 0),
                new MaterialPrepPlan.LineLedger("minecraft:spruce_planks", 64, 0, 0, 0, 0, 0, 0)),
            Set.of(),
            Map.of(),
            List.of(sourceBox),
            destBox,
            Map.of(),
            Map.of(),
            vanillaSpruceRecipes,
            true,
            true,
            new RecipeDagPlanner.EffectiveRecipeCache(),
            "s0-scope",
            1L);
    assertEquals("", s0.error());
    assertTrue(s0.missing().isEmpty(), "S0 must be 100% feasible with zero AE/RS/JEI mods");
    assertTrue(s0.blocked().isEmpty());
    // 64 logs -> 256 planks; 192 planks -> 128 stairs; exact 64 planks surplus fulfills second line!
    assertEquals(2, s0.lines().size());
    assertTrue(s0.lines().stream().allMatch(l -> l.status() == MaterialPrepPlan.LineStatus.READY));
  }

  @Test
  void dagTriesAlternativeLogVariantsComputesStepFetchNeedsAndGatesLimitedResume() {
    var altRecipes =
        List.of(
            new RecipePlanner.Recipe(
                "minecraft:a_planks_from_stripped",
                "minecraft:spruce_planks",
                4,
                List.of(Set.of("minecraft:stripped_spruce_log")),
                false),
            new RecipePlanner.Recipe(
                "minecraft:spruce_planks_from_log",
                "minecraft:spruce_planks",
                4,
                List.of(Set.of("minecraft:spruce_log")),
                false));

    var dag =
        RecipeDagPlanner.expandTargets(
            Map.of("minecraft:spruce_planks", 16),
            Map.of("minecraft:spruce_log", 4),
            altRecipes,
            false,
            true,
            new RecipeDagPlanner.EffectiveRecipeCache(),
            "s0-alt",
            1L);
    assertTrue(dag.feasible(), "Unavailable first recipe must fall through to available spruce_log recipe");
    assertEquals(1, dag.steps().size());
    assertEquals("minecraft:spruce_planks_from_log", dag.steps().get(0).recipeId());

    // Step requires 48 batches (16 already in bag, 48 in chest -> must fetch remaining 32 spruce_log!)
    var step48 = new RecipeDagPlanner.DagStep("minecraft:spruce_planks_from_log", "minecraft:spruce_planks", 48, 192, false);
    assertEquals(
        Map.of("minecraft:spruce_log", 48),
        RecipeDagPlanner.missingBagIngredientsForStep(
            step48, altRecipes, Map.of(), Map.of("minecraft:spruce_log", 64)));
    assertEquals(
        Map.of("minecraft:spruce_log", 32),
        RecipeDagPlanner.missingBagIngredientsForStep(
            step48, altRecipes, Map.of("minecraft:spruce_log", 16), Map.of("minecraft:spruce_log", 48)));

    // Contract validation: start allows plan_id alone OR blueprint + destination
    assertEquals(
        "",
        MaterialPrepArgs.validate(
            JsonParser.parseString("{\"action\":\"start\",\"plan_id\":\"plan_1\"}").getAsJsonObject()));
    assertEquals(
        "",
        MaterialPrepArgs.validate(
            JsonParser.parseString(
                    "{\"action\":\"start\",\"blueprint\":{\"name\":\"house\"},\"destination\":{\"ref\":\"建筑箱\"}}")
                .getAsJsonObject()));

    // LIMITED without allowContainers must block start/resume even when destination is omitted via task_id
    Store.Config limitedNoContainers = new Store.Config();
    limitedNoContainers.permission = "LIMITED";
    limitedNoContainers.allowContainers = false;
    limitedNoContainers.allowGui = true;
    PreDispatchGate.Env env =
        new PreDispatchGate.Env() {
          @Override public boolean enabled() { return true; }
          @Override public boolean recovering() { return false; }
          @Override public Store.Config config() { return limitedNoContainers; }
          @Override public CommandProfile commands() { return new CommandProfile(); }
          @Override public boolean recoveryAllows(String tool) { return false; }
          @Override public boolean needsInputPermission(String tool) { return false; }
          @Override public boolean playerCommand(String command, CommandProfile profile) { return false; }
          @Override public boolean askApproved() { return false; }
        };
    var resumeArgs = JsonParser.parseString("{\"action\":\"resume\",\"task_id\":\"prep_abc\"}").getAsJsonObject();
    var denied = PreDispatchGate.check("material_prep", resumeArgs, env);
    assertEquals(PreDispatchGate.Kind.REFUSED, denied.kind());
    assertTrue(denied.message().contains("[PERMISSION_REQUIRED]"));
  }
}
