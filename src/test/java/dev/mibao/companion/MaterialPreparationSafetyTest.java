package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class MaterialPreparationSafetyTest {
  @Test
  void directFuelRequiresAllThreeAuthorizations() {
    assertEquals("", BlueprintPrepareArgs.validate(object("""
        {"furnace":{"x":2,"y":80,"z":0},"fuel":"minecraft:coal","max_fuel":2}
        """)));
    for (String invalid : List.of(
        "{\"fuel\":\"minecraft:coal\",\"max_fuel\":1}",
        """
        {"furnace":{"x":2,"y":80,"z":0},"fuel":"coal","max_fuel":2}
        """,
        """
        {"furnace":{"x":2,"y":80,"z":0},"fuel":"minecraft:coal","max_fuel":0}
        """,
        """
        {"furnace":{"x":2,"y":80,"z":0},"fuel":"minecraft:coal"}
        """))
      assertTrue(BlueprintPrepareArgs.validate(object(invalid)).startsWith("[INVALID_ARGUMENT]"));
  }

  @Test
  void smeltingUsesObservedYieldAndFuelDurationWithoutExceedingBudget() {
    assertEquals(new BlueprintSmeltBudget.Batch(3, 1, 6),
        BlueprintSmeltBudget.batch(5, 10, 1, 200, 1600, 2, 64));
    assertEquals(new BlueprintSmeltBudget.Batch(2, 2, 2),
        BlueprintSmeltBudget.batch(5, 10, 2, 200, 200, 1, 64));
    assertEquals(new BlueprintSmeltBudget.Batch(0, 0, 0),
        BlueprintSmeltBudget.batch(5, 10, 1, 200, 100, 1, 64));
    assertEquals(new BlueprintSmeltBudget.Batch(3, 1, 63),
        BlueprintSmeltBudget.batch(64, 10, 1, 200, 1600, 21, 64));
  }

  @Test
  void verifiedFurnaceHeatStaysLimitedToTheOriginalMenuAndFuel() {
    assertFalse(BlueprintSmeltBudget.usableFurnaceFuel(false, true, 0, false, 0));
    assertFalse(BlueprintSmeltBudget.usableFurnaceFuel(false, false, 1, true, 1));
    assertTrue(BlueprintSmeltBudget.usableFurnaceFuel(true, true, 0, false, 0));
    assertTrue(BlueprintSmeltBudget.usableFurnaceFuel(true, true, 1, true, 1));
    assertFalse(BlueprintSmeltBudget.usableFurnaceFuel(true, true, 1, false, 1));
    assertFalse(BlueprintSmeltBudget.usableFurnaceFuel(true, true, 2, true, 1));
  }

  @Test
  void terminalRecoveryRequiresTheOriginalSessionEvenIfTheOperationIdSurvives() {
    assertTrue(MaterialTransferProof.sameSession("id", "world/dimension", 1,
        "id", "world/dimension", 1));
    assertFalse(MaterialTransferProof.sameSession("id", "world/dimension", 1,
        "id", "world/dimension", 2));
    assertFalse(MaterialTransferProof.sameSession("id", "world/dimension", 1,
        "id", "another/world", 1));
  }

  @Test
  void aeOrderRejectsReplayAfterViewCountTerminalAndScopeChange() {
    var pending = object("""
        {"operation":"issued-operation","uncertain":true,"products":["minecraft:glass#sha256:example"]}
        """);
    var persisted = Map.of("minecraft:overworld|ae_order:issued-operation", pending);
    var next = object("""
        {"kind":"CraftConfirmMenu","menu_id":55,"plan":[
          {"fingerprint":"minecraft:glass#sha256:example","craft":32,"stored":140}]}
        """);
    assertSame(pending, AeOrderGuard.conflict(persisted, AeOrderGuard.possibleProducts(null, next)));
    assertNull(AeOrderGuard.conflict(persisted, List.of("minecraft:smooth_stone#sha256:example")));
    pending.addProperty("uncertain", false);
    assertNull(AeOrderGuard.conflict(persisted, AeOrderGuard.possibleProducts(null, next)));
  }

  @Test
  void unknownAeProductsNeverProveThatTheNewIntentIsIndependent() {
    var pending = object("""
        {"operation":"unknown-output","uncertain":true,"products":[]}
        """);
    var persisted = Map.of("minecraft:overworld|ae_order:unknown-output", pending);
    assertSame(pending, AeOrderGuard.conflict(persisted, List.of("irrelevant?")));
    var unsupported = object("""
        {"plan":[{"kind":"unsupported-component","craft":1},{"fingerprint":"other","craft":0}]}
        """);
    assertTrue(AeOrderGuard.possibleProducts(null, unsupported).isEmpty());
    var known = object("""
        {"plan":[{"fingerprint":"actual","craft":2},{"fingerprint":"intermediate","craft":1}]}
        """);
    assertEquals(List.of("actual"), AeOrderGuard.possibleProducts(
        object("{\"fingerprint\":\"actual\",\"requested\":1}"), known));
  }

  private static JsonObject object(String source) {
    return JsonParser.parseString(source).getAsJsonObject();
  }

  @Test
  void localReviewRequiresTheOriginalWorldOperationAndVersion() {
    var original = object("""
        {"operation":"096b0379-91e4-4552-8b23-73d87604fa95","uncertain":true,"updated":"original"}
        """);
    String key = "minecraft:overworld|ae_order:096b0379-91e4-4552-8b23-73d87604fa95";
    var selection = RecoveryReview.select("world-one", key, original);
    assertNotNull(selection);
    assertNull(RecoveryReview.verified(selection, "world-two", original, Instant.EPOCH));
    assertNull(RecoveryReview.verified(selection, "disconnected", original, Instant.EPOCH));
    var updated = original.deepCopy();
    updated.addProperty("updated", "new-version");
    assertNull(RecoveryReview.verified(selection, "world-one", updated, Instant.EPOCH));
    updated = original.deepCopy();
    updated.addProperty("operation", "a513b654-9952-4c08-b495-bfa68fcd050c");
    assertNull(RecoveryReview.verified(selection, "world-one", updated, Instant.EPOCH));
    var verified = RecoveryReview.verified(selection, "world-one", original, Instant.EPOCH);
    assertNotNull(verified);
    assertTrue(original.get("uncertain").getAsBoolean());
    assertFalse(verified.get("uncertain").getAsBoolean());
    assertEquals("player_reviewed", verified.get("phase").getAsString());
    assertFalse(verified.has("business_success"));
    assertFalse(verified.has("production_complete"));
    assertNull(RecoveryReview.verified(selection, "world-one", verified, Instant.EPOCH));
  }

  @Test
  void localReviewIncludesOnlyPendingOrderAndMaterialRecords() {
    var pending = object("""
        {"operation":"096b0379-91e4-4552-8b23-73d87604fa95","uncertain":true,"updated":"original"}
        """);
    assertTrue(RecoveryReview.reviewable("minecraft:overworld|material_transfer:minecraft:glass", pending));
    assertTrue(RecoveryReview.reviewable("minecraft:overworld|blueprint_prepare", pending));
    assertFalse(RecoveryReview.reviewable("minecraft:overworld|production", pending));
    pending.remove("operation");
    assertFalse(RecoveryReview.reviewable("minecraft:overworld|blueprint_prepare", pending));
  }

  @Test
  void mixedTypeAePlanAllowsIndependentCoolingCellAndPausedRecoveryUnblocksReview() {
    var ledger = new LinkedHashMap<String, JsonObject>();
    ledger.put(
        "s|" + AeOrderGuard.KEY + "coil",
        object("""
            {"operation":"b1400e8a-0000-0000-0000-000000000001","uncertain":true,"products":["ae2:coil#sha256:c"]}
            """));
    var requested = object("""
        {"id":"ae2:cooling_cell_4k","requested":1,"fingerprint":"ae2:cooling_cell_4k#sha256:k"}
        """);
    var target =
        AeOrderGuard.boundTarget(
            requested, "craft_amount_menu", "s", "minecraft:overworld", "t", 1, 2, true);
    var mixedPlan = object("""
        {
          "plan_truncated":false,
          "plan":[
            {"craft":1000,"kind":"AEFluidKey","exact_item_comparison_supported":false,"client_description":"Molten Glass"},
            {"craft":1,"kind":"AEItemKey","exact_item_comparison_supported":true,"fingerprint":"ae2:cooling_cell_4k#sha256:k"}
          ]
        }
        """);
    var decision = AeOrderGuard.evaluate(target, mixedPlan, ledger);
    assertTrue(decision.allowed());
    assertTrue(decision.unknownNonItemKinds().contains("AEFluidKey"));

    var pausedClear =
        RecoveryReview.classifyBusy(
            true, true, false, "", false, true, true, true, true, true, true, false, false);
    assertFalse(pausedClear.blocked());
    assertFalse(pausedClear.hasActiveWriter());
  }
}
