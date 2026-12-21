package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Independent NeoForge unit tests for P0-A: mixed-type AE2 craft plans (items + fluid/gas/unknown
 * intermediates), independent product unblocking, and AeWorkflowJob pre-dispatch guards.
 */
class AeOrderGuardAndWorkflowTest {
  private static JsonObject obj(String json) {
    return JsonParser.parseString(json).getAsJsonObject();
  }

  private static JsonObject nifuAeroCoilPending() {
    return obj("""
        {
          "operation": "b1400e8a-aaaa-4444-bbbb-111122223333",
          "uncertain": true,
          "phase": "submitted_unconfirmed",
          "updated": "2026-12-13T10:00:00Z",
          "products": ["ae2:spatial_cell_component_128#sha256:coil"],
          "dimension": "minecraft:overworld"
        }
        """);
  }

  private static JsonObject mixedCoolingCellPlan(boolean truncated) {
    return obj("""
        {
          "menu_id": 42,
          "state_id": 7,
          "calculating": false,
          "startable": true,
          "submit_error": "",
          "plan_truncated": %s,
          "plan": [
            {
              "stored": 4,
              "missing": 0,
              "craft": 4,
              "available": true,
              "used_amount": 4,
              "kind": "AEItemKey",
              "exact_item_comparison_supported": true,
              "fingerprint": "appeng:calculation_processor#sha256:proc"
            },
            {
              "stored": 0,
              "missing": 0,
              "craft": 1000,
              "available": true,
              "used_amount": 1000,
              "kind": "AEFluidKey",
              "exact_item_comparison_supported": false,
              "client_description": "Molten Quartz Glass"
            },
            {
              "stored": 0,
              "missing": 0,
              "craft": 1,
              "available": true,
              "used_amount": 1,
              "kind": "AEItemKey",
              "exact_item_comparison_supported": true,
              "fingerprint": "ae2:cooling_cell_4k#sha256:cooling"
            }
          ]
        }
        """.formatted(truncated));
  }

  @Test
  void allowsIndependentCoolingCellOrderEvenWithFluidRowAndPendingCoilOrder() {
    Map<String, JsonObject> ledger = new LinkedHashMap<>();
    ledger.put("scope1|" + AeOrderGuard.KEY + "coil", nifuAeroCoilPending());

    JsonObject requested = obj("""
        {"id": "ae2:cooling_cell_4k", "requested": 1, "fingerprint": "ae2:cooling_cell_4k#sha256:cooling"}
        """);
    var target =
        AeOrderGuard.boundTarget(
            requested, "craft_amount_menu", "scope1", "minecraft:overworld", "t-1", 41, 42, true);
    var plan = mixedCoolingCellPlan(false);
    var decision = AeOrderGuard.evaluate(target, plan, ledger);

    assertTrue(decision.allowed(), "Independent cooling_cell must not be blocked by pending coil order");
    assertEquals(AeOrderGuard.ConflictKind.NONE, decision.conflictKind());
    assertTrue(decision.unknownNonItemKinds().contains("AEFluidKey"));
    assertTrue(decision.knownCandidates().contains("ae2:cooling_cell_4k#sha256:cooling"));
    assertTrue(decision.planComplete());
  }

  @Test
  void surfacesSharedIntermediatesWithoutFalseBlocking() {
    Map<String, JsonObject> ledger = new LinkedHashMap<>();
    var pending = obj("""
        {
          "operation": "b1400e8a-aaaa-4444-bbbb-111122223333",
          "uncertain": true,
          "products": ["ae2:other_cell#sha256:other", "appeng:calculation_processor#sha256:proc"]
        }
        """);
    ledger.put("scope1|" + AeOrderGuard.KEY + "other", pending);

    JsonObject requested = obj("""
        {"id": "ae2:cooling_cell_4k", "requested": 1, "fingerprint": "ae2:cooling_cell_4k#sha256:cooling"}
        """);
    var target =
        AeOrderGuard.boundTarget(
            requested, "craft_amount_menu", "scope1", "minecraft:overworld", "t-1", 41, 42, true);
    var decision = AeOrderGuard.evaluate(target, mixedCoolingCellPlan(false), ledger);

    assertTrue(decision.allowed());
    assertTrue(decision.sharedIntermediates().contains("appeng:calculation_processor#sha256:proc"));
  }

  @Test
  void blocksSameProductPendingOrderAndTruncatedOrUnprovenPlans() {
    Map<String, JsonObject> ledger = new LinkedHashMap<>();
    var samePending = obj("""
        {
          "operation": "c9990e8a-aaaa-4444-bbbb-111122223333",
          "uncertain": true,
          "products": ["ae2:cooling_cell_4k#sha256:cooling"]
        }
        """);
    ledger.put("scope1|" + AeOrderGuard.KEY + "cooling", samePending);

    JsonObject requested = obj("""
        {"id": "ae2:cooling_cell_4k", "requested": 1, "fingerprint": "ae2:cooling_cell_4k#sha256:cooling"}
        """);
    var bound =
        AeOrderGuard.boundTarget(
            requested, "craft_amount_menu", "scope1", "minecraft:overworld", "t-1", 41, 42, true);

    var sameConflict = AeOrderGuard.evaluate(bound, mixedCoolingCellPlan(false), ledger);
    assertFalse(sameConflict.allowed());
    assertEquals(AeOrderGuard.ConflictKind.SAME_TARGET_PENDING, sameConflict.conflictKind());

    ledger.clear();
    var truncated = AeOrderGuard.evaluate(bound, mixedCoolingCellPlan(true), ledger);
    assertFalse(truncated.allowed());
    assertEquals(AeOrderGuard.ConflictKind.PLAN_TRUNCATED, truncated.conflictKind());

    var unbound =
        AeOrderGuard.boundTarget(
            requested, "craft_amount_menu", "scope1", "minecraft:overworld", "t-1", 41, 42, false);
    assertFalse(AeOrderGuard.evaluate(unbound, mixedCoolingCellPlan(false), ledger).allowed());

    JsonObject wrongItem = obj("""
        {"id": "minecraft:diamond_block", "requested": 1, "fingerprint": "minecraft:diamond_block#sha256:dia"}
        """);
    var unproven =
        AeOrderGuard.boundTarget(
            wrongItem, "craft_amount_menu", "scope1", "minecraft:overworld", "t-1", 41, 42, true);
    var unprovenDecision = AeOrderGuard.evaluate(unproven, mixedCoolingCellPlan(false), ledger);
    assertFalse(unprovenDecision.allowed());
    assertEquals(AeOrderGuard.ConflictKind.TARGET_UNPROVEN_IN_PLAN, unprovenDecision.conflictKind());
  }

  @Test
  void executeConfirmNeverCallsStartJobOnPrecheckSubmitErrorOrPersistFailure() {
    Map<String, JsonObject> ledger = new LinkedHashMap<>();
    JsonObject requested = obj("""
        {"id": "ae2:cooling_cell_4k", "requested": 1, "fingerprint": "ae2:cooling_cell_4k#sha256:cooling"}
        """);
    var bound =
        AeOrderGuard.boundTarget(
            requested, "craft_amount_menu", "scope1", "minecraft:overworld", "t-1", 41, 42, true);
    AtomicInteger starts = new AtomicInteger();

    var errPlan = mixedCoolingCellPlan(false);
    errPlan.addProperty("submit_error", "missing CPU");
    var submitErrOutcome =
        AeWorkflowJob.executeConfirm(
            bound, errPlan, ledger, "op-1", rec -> true, starts::incrementAndGet);
    assertFalse(submitErrOutcome.sentOnce());
    assertEquals(0, starts.get());

    var persistFailOutcome =
        AeWorkflowJob.executeConfirm(
            bound, mixedCoolingCellPlan(false), ledger, "op-2", rec -> false, starts::incrementAndGet);
    assertFalse(persistFailOutcome.sentOnce());
    assertEquals(0, starts.get());

    var okOutcome =
        AeWorkflowJob.executeConfirm(
            bound, mixedCoolingCellPlan(false), ledger, "op-3", rec -> true, starts::incrementAndGet);
    assertTrue(okOutcome.dispatched());
    assertTrue(okOutcome.sentOnce());
    assertEquals(1, starts.get());
  }
}
