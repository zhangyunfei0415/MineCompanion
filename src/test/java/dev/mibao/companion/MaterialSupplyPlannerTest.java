package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

class MaterialSupplyPlannerTest {
  private static RecipePlanner.Recipe recipe(
      String product, int output, boolean table, String input, int count) {
    return new RecipePlanner.Recipe(product, product, output,
        Collections.nCopies(count, Set.of(input)), table);
  }

  private static final Map<String, Integer> WORKSHOP =
      Map.of("chest", 2, "slab", 6, "furnace", 1, "table", 1, "planks", 4);
  private static final List<RecipePlanner.Recipe> RECIPES = List.of(
      recipe("planks", 4, false, "log", 1),
      recipe("chest", 1, true, "planks", 8),
      recipe("slab", 6, true, "cobble", 3),
      recipe("furnace", 1, true, "cobble", 8),
      recipe("table", 1, false, "planks", 4));

  @Test
  void vanillaWorkshopReservesOneSharedLedger() {
    var plan = MaterialSupplyPlanner.plan(WORKSHOP, Map.of("log", 6, "cobble", 11), RECIPES, true);
    assertTrue(plan.missing().isEmpty());
    assertEquals(Map.of("log", 6, "cobble", 11), plan.requiredStock());
    assertEquals(11, plan.batches().size());

    var constrained = MaterialSupplyPlanner.plan(WORKSHOP,
        Map.of("log", 6, "cobble", 8), RECIPES, true);
    assertFalse(constrained.missing().isEmpty());
    assertTrue(constrained.requiredStock().get("cobble") <= 8);
  }

  @Test
  void batchSurplusAndBackpackTargetsArePreserved() {
    var plan = MaterialSupplyPlanner.plan(Map.of("chest", 1, "planks", 1),
        Map.of("log", 3, "planks", 1), RECIPES, true);
    assertTrue(plan.missing().isEmpty());
    assertEquals(Map.of("log", 2, "planks", 1), plan.requiredStock());
    assertEquals(3, plan.batches().size());

    var changed = MaterialSupplyPlanner.plan(Map.of("slab", 5), Map.of("cobble", 6),
        List.of(recipe("slab", 4, true, "cobble", 3)), true);
    assertEquals(2, changed.batches().size());
    assertEquals(Map.of("cobble", 6), changed.requiredStock());
  }

  @Test
  void absentTableAndUnseededCycleNeverScheduleWrites() {
    var noTable = MaterialSupplyPlanner.plan(Map.of("slab", 6), Map.of("cobble", 11),
        RECIPES, false);
    assertTrue(noTable.batches().isEmpty());
    assertEquals(Map.of("slab", 6), noTable.missing());
    var cycle = MaterialSupplyPlanner.plan(Map.of("a", 1), Map.of(), List.of(
        recipe("a", 1, false, "b", 1), recipe("b", 1, false, "a", 1)), true);
    assertTrue(cycle.batches().isEmpty());
    assertEquals(Map.of("a", 1), cycle.missing());
  }

  @Test
  void alreadyHeldSlabsPreventAnotherBatch() {
    var plan = MaterialSupplyPlanner.plan(Map.of("slab", 5),
        Map.of("slab", 6, "cobble", 9), RECIPES, true);
    assertTrue(plan.batches().isEmpty());
    assertTrue(plan.missing().isEmpty());
    assertEquals(Map.of("slab", 5), plan.requiredStock());
  }

  @Test
  void alternateGoalOrderCanPreserveTheOnlyExactIngredient() {
    var inputOptions = new RecipePlanner.Recipe("alternate", "a_flexible", 1,
        List.of(Set.of("first", "second")), false);
    var exact = recipe("z_requires_first", 1, false, "first", 1);
    var plan = MaterialSupplyPlanner.plan(
        Map.of("a_flexible", 1, "z_requires_first", 1), Map.of("first", 1, "second", 1),
        List.of(inputOptions, exact), true);
    assertTrue(plan.missing().isEmpty());
    assertEquals(Map.of("first", 1, "second", 1), plan.requiredStock());
  }

  @Test
  void heldGapAndProvenSourceQuantityDiffer() {
    assertEquals(7, MaterialTransferProof.heldGap(25, 18));
    assertEquals(0, MaterialTransferProof.verifiedWithdrawal(20, 5, 18, 40, 40));
    assertEquals(0, MaterialTransferProof.verifiedWithdrawal(20, 5, 18, 40, 20));
    assertEquals(0, MaterialTransferProof.verifiedWithdrawal(20, 5, 5, 40, 40));
    assertEquals(13, MaterialTransferProof.verifiedWithdrawal(20, 5, 18, 40, 27));
  }

  @Test
  void laterInventoryAndFurnaceSlotsCannotStandInForTheOriginalReceipt() {
    var late = JsonParser.parseString("""
        {"synchronized":true,"output_observed":6,"output_taken_confirmed":0}
        """).getAsJsonObject();
    assertFalse(MaterialTransferProof.originalSmeltTake(late, 6));
    late.addProperty("output_taken_confirmed", 6);
    late.addProperty("synchronized", false);
    assertFalse(MaterialTransferProof.originalSmeltTake(late, 6));
    late.addProperty("synchronized", true);
    assertTrue(MaterialTransferProof.originalSmeltTake(late, 6));
  }

  @Test
  void smeltedIntermediateUsesOnlyTheAmountNeededByTheFinalRecipe() {
    var goals = Map.of("iron_block", 1);
    var supplies = Map.of("raw_iron", 20, "coal", 3);
    var recipes = List.of(recipe("iron_block", 1, true, "iron_ingot", 9),
        recipe("iron_ingot", 9, false, "iron_block", 1));
    var baseline = MaterialSupplyPlanner.plan(goals, supplies, recipes, true);
    var candidate = BlueprintSmeltBudget.batch(Integer.MAX_VALUE, 20, 3, 200, 1600, 1, 64);
    assertEquals(20, candidate.output());
    int useful = MaterialSupplyPlanner.smeltProductNeeded(goals, supplies, recipes, true,
        baseline, "raw_iron", "coal", "iron_ingot", candidate);
    assertEquals(9, useful);
    assertEquals(new BlueprintSmeltBudget.Batch(9, 2, 9),
        BlueprintSmeltBudget.batch(useful, 20, 3, 200, 1600, 1, 64));
    var withoutTable = MaterialSupplyPlanner.plan(goals, supplies, recipes, false);
    assertEquals(0, MaterialSupplyPlanner.smeltProductNeeded(goals, supplies, recipes, false,
        withoutTable, "raw_iron", "coal", "iron_ingot", candidate));
  }

  @Test
  void terminalAndPhysicalOffersDoNotDoubleCountTheSameBackingStock() {
    var held = Map.of("stone", 1);
    var visibleBox = List.of(Map.of("stone", 6));
    assertEquals(Map.of("stone", 7), MaterialSupplyPlanner.stock(held, visibleBox, null));
    assertEquals(Map.of("stone", 7),
        MaterialSupplyPlanner.stock(held, visibleBox, Map.of("stone", 6)));
    assertEquals(0, MaterialTransferProof.verifiedWithdrawal(1, 1, 2, 1, -1));
    assertEquals(3, MaterialTransferProof.verifiedTransfer(4, 7, 4, 10, 13, true));
  }

  @Test
  void sourceArgumentsBoundTerminalAndCoordinateAuthority() {
    assertEquals("", BlueprintPrepareArgs.validate(JsonParser.parseString("""
        {"sources":[{"x":1,"y":2,"z":3},{"x":4,"y":5,"z":6,"kind":"rs"}],
         "table":{"x":0,"y":2,"z":0}}
        """).getAsJsonObject()));
    for (String invalid : List.of(
        """
        {"sources":[{"x":0,"y":2,"z":0,"kind":"ae2"},{"x":1,"y":2,"z":0,"kind":"rs"}]}
        """,
        """
        {"sources":[{"x":0,"y":2,"z":0,"kind":"ae2"},{"x":0,"y":2,"z":0}]}
        """,
        """
        {"sources":[{"x":0,"y":2.5,"z":0}]}
        """,
        """
        {"table":{"x":"0","y":2,"z":0}}
        """,
        """
        {"reconcile":"wrong-reference"}
        """))
      assertTrue(BlueprintPrepareArgs.validate(JsonParser.parseString(invalid).getAsJsonObject())
          .startsWith("[INVALID_ARGUMENT]"), invalid);
  }
}
