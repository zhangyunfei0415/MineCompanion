package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Verifies P0/P1 fixes from Phase 1 review: partial ledger proofs, batch outcomes, gating, and fallbacks. */
class Rc4Phase1ReviewFixesTest {

  @Test
  void bilateralPartialProofSettlementAndCancelledOpSummary() {
    var task = new JsonObject();
    task.addProperty("task_id", "task-1");
    task.addProperty("generation", 1L);
    task.addProperty("world", "world|srv");
    task.addProperty("dimension", "minecraft:overworld");
    task.addProperty("status", "paused");
    task.add("delivered", new JsonObject());
    task.add("operations", new JsonArray());

    var op1 =
        OperationLedger.reserve(
            task, 1L, 1, "deposit", "minecraft:iron_ingot#", 8, "chest:1,64,1", "world|srv", "minecraft:overworld");
    assertNotNull(op1);
    String op1Id = op1.get("op_id").getAsString();
    assertTrue(OperationLedger.markDispatched(task, op1Id));

    // Zero-write cancelled op recorded before op1 turns unresolved; excluded from pending summary.
    var op2 =
        OperationLedger.reserve(
            task, 1L, 2, "craft", "minecraft:torch#", 4, "table:0,64,0", "world|srv", "minecraft:overworld");
    assertNotNull(op2);
    String op2Id = op2.get("op_id").getAsString();
    assertTrue(
        OperationLedger.settle(
            task, "task-1", 1L, "world|srv", "minecraft:overworld", op2Id, "cancelled", 0, 0, "zero_write_cancel"));

    assertTrue(
        OperationLedger.settle(
            task, "task-1", 1L, "world|srv", "minecraft:overworld", op1Id, "unresolved", 0, 0, "interrupted"));

    String transferUuid = UUID.randomUUID().toString();
    op1.addProperty("transfer_id", transferUuid);
    op1.addProperty("transfer_fp", "minecraft:iron_ingot#");

    var checkpoints = new LinkedHashMap<String, JsonObject>();
    String cpKey = "minecraft:overworld|material_transfer:" + transferUuid;
    var cp = new JsonObject();
    cp.addProperty("operation", transferUuid);
    cp.addProperty("dimension", "minecraft:overworld");
    cp.addProperty("adapter", "CONTAINER");
    cp.addProperty("deposit", true);
    cp.addProperty("fingerprint", "minecraft:iron_ingot#");
    cp.addProperty("confirmed_count", 0);
    cp.addProperty("uncertain", true);
    cp.addProperty("phase", "transfer_started");
    cp.addProperty("step_count", 8);
    cp.addProperty("prep_task", "task-1");
    cp.addProperty("prep_generation", 1L);
    cp.addProperty("prep_target", "chest:1,64,1");
    cp.addProperty("prep_op", op1Id);
    checkpoints.put(cpKey, cp);

    Instant at = Instant.parse("2026-12-17T02:00:00Z");
    int changed = RecoveryReview.autoReconcile(checkpoints, () -> true, at, r -> 5);
    assertEquals(0, changed);

    var proof = checkpoints.get(cpKey);
    assertEquals("transfer_partial", proof.get("phase").getAsString());
    assertEquals("VERIFIED_PARTIAL", proof.get("source_attribution").getAsString());
    assertEquals(5, proof.get("verified_step").getAsInt());
    assertTrue(proof.get("uncertain").getAsBoolean());
    assertTrue(proof.get("needs_player_review").getAsBoolean());
    assertTrue(TransferAttribution.isHardLock(proof));

    assertTrue(OperationLedger.reconcileLinked(task, proof, "world|srv", "minecraft:overworld"));
    assertEquals(5, task.getAsJsonObject("delivered").get("minecraft:iron_ingot#").getAsInt());
    assertEquals("observed", op1.get("state").getAsString());
    assertEquals(5, op1.get("verified").getAsInt());

    // Re-reconciling the same partial proof must stay idempotent and never double-credit.
    assertFalse(OperationLedger.reconcileLinked(task, proof, "world|srv", "minecraft:overworld"));
    assertEquals(5, task.getAsJsonObject("delivered").get("minecraft:iron_ingot#").getAsInt());

    JsonObject reviewSummary = RecoveryReview.summaryJson("minecraft:overworld", checkpoints);
    assertTrue(reviewSummary.get("needs_player_review").getAsBoolean());

    JsonObject summary = PrepTaskSummary.summarize(task, false);
    JsonObject ops = summary.getAsJsonObject("operations");
    assertEquals(1, ops.get("cancelled").getAsInt());
    assertEquals(1, ops.get("observed").getAsInt());
    assertEquals(0, ops.get("unresolved").getAsInt());
    // Cancelled op is terminal and excluded from pending; observed op1 remains open for remaining 3/8.
    assertEquals(1, summary.getAsJsonArray("pending").size());
    assertEquals(op1Id, summary.getAsJsonArray("pending").get(0).getAsJsonObject().get("op_id").getAsString());
  }

  @Test
  void craftBatchOutcomeAndCapacityPlannerStayExact() {
    CraftBatchPolicy.CraftOutcome outcome =
        CraftBatchPolicy.evaluateOutcome(
            16,
            4,
            Map.of("minecraft:oak_planks#", 2),
            "minecraft:stick#",
            4,
            Map.of("minecraft:oak_planks#", 10),
            Map.of("minecraft:oak_planks#", 2, "minecraft:stick#", 16),
            Map.of(1, 0, 2, 0, 3, 0, 4, 0),
            4,
            true,
            12,
            2,
            false,
            "");
    assertTrue(outcome.success());
    assertEquals(16, outcome.requestedBatches());
    assertEquals(4, outcome.confirmedBatches());
    assertEquals(8, outcome.consumed().get("minecraft:oak_planks#"));
    assertEquals(16, outcome.produced().get("minecraft:stick#"));

    List<InventoryCapacityPlanner.BagSlot> fullBag = new ArrayList<>();
    for (int i = 0; i < 35; i++) {
      fullBag.add(new InventoryCapacityPlanner.BagSlot(i, "ex:junk_" + i + "#", 1, 1, false, 0));
    }
    fullBag.add(new InventoryCapacityPlanner.BagSlot(35, "minecraft:diamond#", 4, 64, false, 0));

    var stagePlan =
        InventoryCapacityPlanner.planSpaceRecovery(
            fullBag, 3, List.of("缓冲箱"), false, Set.of("minecraft:diamond"));
    assertEquals(InventoryCapacityPlanner.RecoveryStrategy.STAGE_TO_CONTAINER, stagePlan.strategy());
    assertEquals(3, stagePlan.stagingManifest().size());
    assertTrue(
        stagePlan.stagingManifest().stream().noneMatch(e -> e.fingerprint().contains("diamond")));

    List<InventoryCapacityPlanner.BagSlot> allProtected = new ArrayList<>();
    for (int i = 0; i < 36; i++) {
      allProtected.add(new InventoryCapacityPlanner.BagSlot(i, "minecraft:diamond#", 1, 1, false, 0));
    }
    var blockedPlan =
        InventoryCapacityPlanner.planSpaceRecovery(
            allProtected, 2, List.of("缓冲箱"), false, Set.of("minecraft:diamond"));
    assertEquals(InventoryCapacityPlanner.RecoveryStrategy.BLOCKED, blockedPlan.strategy());
  }

  @Test
  void aerialGuardBottleFillAndOfflineBrewKeyEnforceSafety() {
    var unexpectedRise =
        FlightProtectionPolicy.evaluate(
            new FlightProtectionPolicy.Observation(false, false, false, false, true, 4.0, 20, false));
    assertTrue(unexpectedRise.releaseOwnInputs());

    var startedInAir =
        FlightProtectionPolicy.evaluate(
            new FlightProtectionPolicy.Observation(true, false, false, true, true, 2.0, 20, false));
    assertFalse(startedInAir.releaseOwnInputs());

    var noRoom = BottleFillPolicy.plan(3, 0, 3, 1, 1, true, true, true, 3);
    assertFalse(noRoom.ready());
    assertEquals("NO_BAG_SPACE_FOR_WATER_BOTTLES", noRoom.code());

    var enoughRoom = BottleFillPolicy.plan(3, 0, 3, 1, 2, true, true, true, 3);
    assertTrue(enoughRoom.ready());
    assertEquals(3, enoughRoom.fillCount());

    String waterKey = BrewRecipePlan.offlineBottleKey("water");
    assertNotNull(waterKey);
    assertFalse(waterKey.isBlank());
    assertTrue(waterKey.contains("minecraft:potion"));
  }

  @Test
  void approvalBindingStationTicketRevocationAndNotFoundContracts() {
    var argsWithStation =
        JsonParser.parseString(
                """
                {
                  "action": "start",
                  "items": [{"item": "minecraft:iron_ingot", "target": 4}],
                  "destination": {"x": 0, "y": 64, "z": 0},
                  "stations": [{"kind": "machine", "x": 12, "y": 70, "z": -5}]
                }
                """)
            .getAsJsonObject();
    var movedStation = argsWithStation.deepCopy();
    movedStation.getAsJsonArray("stations").get(0).getAsJsonObject().addProperty("x", 13);

    var b =
        ApprovalBindingPolicy.bind(
            "world|s", "minecraft:overworld", 10L, "material_prep", argsWithStation, 1000L);
    assertEquals("", ApprovalBindingPolicy.check(b, "world|s", "minecraft:overworld", 10L, "material_prep", argsWithStation, 2000L));
    assertEquals("APPROVAL_ARGS_CHANGED", ApprovalBindingPolicy.check(b, "world|s", "minecraft:overworld", 10L, "material_prep", movedStation, 2000L));
    assertEquals("APPROVAL_EPOCH_CHANGED", ApprovalBindingPolicy.check(b, "world|s", "minecraft:overworld", 11L, "material_prep", argsWithStation, 2000L));

    // Forge unit tests intentionally run without Minecraft classes. Exercise the pure ticket
    // policy that Agent's recordStationApproval/allowsStationWrite/revokeTaskApproval delegate to.
    var ticket = StationApprovalPolicy.issue(argsWithStation, "ctx-a", "world|s", 10L);
    assertTrue(StationApprovalPolicy.matches(ticket, argsWithStation, "ctx-a", "world|s", 10L));
    assertFalse(StationApprovalPolicy.matches(ticket, movedStation, "ctx-a", "world|s", 10L));
    assertFalse(StationApprovalPolicy.matches(ticket, argsWithStation, "ctx-a", "world|s", 11L));
    assertFalse(StationApprovalPolicy.matches(ticket, argsWithStation, "ctx-b", "world|s", 10L));
    assertFalse(StationApprovalPolicy.matches(ticket, argsWithStation, "ctx-a", "world|other", 10L));
    assertFalse(StationApprovalPolicy.matches(StationApprovalPolicy.NONE, argsWithStation, "ctx-a", "world|s", 10L));

    var statusResp = PrepTaskSummary.summarize(null, false);
    assertEquals("not_found", statusResp.get("status").getAsString());
  }

  @Test
  void temporaryFacilityRecordTracksAndReclaimsWithoutDuplicates() {
    List<JsonObject> ledger = new ArrayList<>();
    Instant t0 = Instant.parse("2026-12-17T03:00:00Z");
    TemporaryFacilityRecord.record(
        ledger, "prep-1", "minecraft:overworld", 10, 65, 20, "minecraft:scaffolding", "scaffold", true, t0);
    TemporaryFacilityRecord.record(
        ledger, "prep-1", "minecraft:overworld", 10, 65, 20, "minecraft:scaffolding", "scaffold", true, t0.plusSeconds(5));
    assertEquals(1, ledger.size());
    assertEquals(1, TemporaryFacilityRecord.activeInDimension(ledger, "minecraft:overworld").size());
    assertEquals(0, TemporaryFacilityRecord.activeInDimension(ledger, "minecraft:the_nether").size());

    assertTrue(
        TemporaryFacilityRecord.markReclaimed(
            ledger, "minecraft:overworld", 10, 65, 20, t0.plusSeconds(10)));
    assertEquals(0, TemporaryFacilityRecord.activeInDimension(ledger, "minecraft:overworld").size());
    assertFalse(
        TemporaryFacilityRecord.markReclaimed(
            ledger, "minecraft:overworld", 10, 65, 20, t0.plusSeconds(12)));
  }
}
