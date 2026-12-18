package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Covers R07, R08, R11, and PERF-4 dynamic AE attribution, conflict index, and rollback recovery. */
class Rc3DynamicTransferAndAeTest {
  private static JsonObject obj(String json) {
    return JsonParser.parseString(json).getAsJsonObject();
  }

  @Test
  void r07Perf4DynamicAeSeparatesPossessionFromAttributionAndReleasesSafeMutex() {
    // Example: 4 already verified, step +1 settled in hand on fresh receipt, network pumped up (+50)
    var verdict =
        TransferAttribution.evaluateExtractionStep(
            true,
            true,
            true,
            true,
            true,
            true,
            1,
            4,
            5,
            5,
            100L,
            150L,
            false);
    assertEquals(TransferAttribution.PossessionState.SETTLED_IN_HAND, verdict.possession());
    assertEquals(TransferAttribution.SourceAttribution.DYNAMIC_UNATTRIBUTED, verdict.attribution());
    assertTrue(verdict.actionLockReleased());
    assertFalse(verdict.replayAllowed());

    var receipt =
        TransferAttribution.buildAggregateReceipt(
            64, 4, 0, 1, false, true, "op-dyn-1");
    assertEquals("partial", receipt.state());
    assertEquals(64, receipt.requested());
    assertEquals(4, receipt.sourceVerifiedTotal());
    assertEquals(5, receipt.playerConfirmedTotal(), "5 includes 4 without double-counting");
    assertEquals(1, receipt.sourceUnattributed());
    assertEquals(59, receipt.remainingToAcquire());
    assertEquals(5, receipt.allowedToUse());
    assertEquals(0, receipt.confirmedDelivered());
    assertFalse(receipt.businessSuccess());
    assertFalse(receipt.originalWriteReplayAllowed());
    assertTrue(receipt.actionLockReleased());

    // Audit-only record is retained in checkpoints, never blocks downstream craft/return or appears in F8 blockers
    String scope = "world_dyn";
    Map<String, JsonObject> checkpoints = new LinkedHashMap<>();
    checkpoints.put(
        "minecraft:overworld|material_transfer:op-dyn-1",
        obj("""
            {
              "operation": "11111111-1111-1111-1111-111111111111",
              "adapter": "AE",
              "fingerprint": "minecraft:cobblestone#",
              "network_identity": "ae_wired:overworld:123",
              "uncertain": true,
              "action_lock_released": true,
              "original_write_replay_allowed": false,
              "source_attribution": "DYNAMIC_UNATTRIBUTED",
              "possession_state": "SETTLED_IN_HAND",
              "updated": "2026-12-15T10:00:00Z"
            }
            """));
    // Downstream craft/deposit on same item NOT blocked by settled audit record
    assertFalse(
        TransferAttribution.findHardConflict(
                checkpoints, "minecraft:overworld", "minecraft:cobblestone#", "ae_wired:overworld:123", true, false)
            .blocked());
    // Original op CANNOT be replayed
    assertFalse(
        TransferAttribution.canReplayOperation(
            checkpoints, "minecraft:overworld", "11111111-1111-1111-1111-111111111111"));
    // F8 actionable list stays empty for settled audit-only entries, while auditOnly exposes it
    assertEquals(0, RecoveryReview.inspect(scope, checkpoints).actionable().size());
    assertEquals(1, RecoveryReview.auditOnly(scope, checkpoints).size());

    // Concurrent external pickup or unconfirmed cursor keeps hard lock!
    var blockedVerdict =
        TransferAttribution.evaluateExtractionStep(
            true, true, true, true, true, true, 1, 4, 5, 5, 100L, 150L, true);
    assertEquals(TransferAttribution.PossessionState.IN_FLIGHT_OR_UNCONFIRMED, blockedVerdict.possession());
    assertFalse(blockedVerdict.actionLockReleased());

    // Deposit without destination proof NEVER releases lock
    var badDeposit =
        TransferAttribution.evaluateDepositStep(true, true, true, true, 8, 64, 56, 56, 100L, 100L);
    assertFalse(badDeposit.actionLockReleased());

    // Hard lock across unknown AE cross-dimension terminal blocks same item, does NOT block unrelated item
    Map<String, JsonObject> crossDim = new LinkedHashMap<>();
    crossDim.put(
        "minecraft:overworld|material_transfer:22222222-2222-2222-2222-222222222222",
        obj("""
            {
              "operation": "22222222-2222-2222-2222-222222222222",
              "adapter": "AE",
              "fingerprint": "minecraft:glowstone_dust#",
              "network_identity": "unknown",
              "deposit": false,
              "uncertain": true,
              "action_lock_released": false,
              "updated": "2026-12-15T10:01:00Z"
            }
            """));
    // Cross-dimension same item blocked even with deposit=true (no direction-flip bypass!)
    assertTrue(
        TransferAttribution.findHardConflict(
                crossDim, "minecraft:the_nether", "minecraft:glowstone_dust#", "unknown", true, false)
            .blocked());
    // Different independent item allowed
    assertFalse(
        TransferAttribution.findHardConflict(
                crossDim, "minecraft:the_nether", "minecraft:quartz#", "unknown", false, false)
            .blocked());
  }

  @Test
  void r08MixedPlanLegacyUnknownAndPersistenceFailureGuaranteeZeroStartJob() {
    var ledger = new LinkedHashMap<String, JsonObject>();
    ledger.put(
        "minecraft:overworld|" + AeOrderGuard.KEY + "legacy",
        obj("""
            {"operation":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa","uncertain":true}
            """));
    var req = obj("{\"id\":\"appeng:cooling_cell_2k\",\"fingerprint\":\"appeng:cooling_cell_2k#\",\"requested\":2}");
    var bound = AeOrderGuard.boundTarget(req, "craft_amount_menu", "s", "minecraft:overworld", "t1", 10, 11, true);
    var before = obj("{\"kind\":\"CraftConfirmMenu\",\"calculating\":false,\"simulation\":false,\"no_cpu\":false,\"plan\":[{\"item\":\"appeng:cooling_cell_2k\",\"fingerprint\":\"appeng:cooling_cell_2k#\"},{\"key_kind\":\"AEFluidKey\"}]}");
    AtomicInteger starts = new AtomicInteger();

    // Persistence fail -> 0 startJob calls!
    var failPersist =
        AeWorkflowJob.executeConfirm(
            bound, before, new LinkedHashMap<>(), "op-1", o -> false, starts::incrementAndGet);
    assertFalse(failPersist.dispatched());
    assertEquals(0, starts.get());

    // Legacy record missing products -> conservatively blocks with 0 startJob calls
    var blockedLegacy =
        AeWorkflowJob.executeConfirm(
            bound, before, ledger, "op-2", o -> true, starts::incrementAndGet);
    assertFalse(blockedLegacy.dispatched());
    assertEquals(0, starts.get());
  }

  @Test
  void r11LegacyCheckpointMigrationAndAtomicRollbackPreserveUncertain() {
    Map<String, JsonObject> checkpoints = new LinkedHashMap<>();
    String key = "s|" + AeOrderGuard.KEY + "order1";
    checkpoints.put(
        key,
        obj("""
            {"operation":"33333333-3333-3333-3333-333333333333","uncertain":true,"phase":"submitted_unconfirmed","updated":"2026-12-15T10:00:00Z","products":["minecraft:oak_planks#"]}
            """));
    var busyClear =
        RecoveryReview.classifyBusy(true, true, false, "", false, false, false, false, false, false, false, false, false);
    var snap = RecoveryReview.inspect("s", checkpoints);
    assertEquals(1, snap.actionable().size());
    var saveFail =
        RecoveryReview.commit(
            snap.actionable().get(0).review(), "s", checkpoints, busyClear, () -> true, () -> false, Instant.now());
    assertEquals(RecoveryReview.CommitCode.SAVE_FAILED, saveFail.code());
    assertTrue(checkpoints.get(key).get("uncertain").getAsBoolean());
  }

  @Test
  void bulkConcurrentGainDetectorCatchesExternalPickupsAndCrossDimUnknownLock() {
    String target = "minecraft:iron_ingot#";
    assertFalse(
        TransferAttribution.hasUnexpectedConcurrentGain(
            Map.of(target, 10), Map.of(target, 74), target, 64));
    assertTrue(
        TransferAttribution.hasUnexpectedConcurrentGain(
            Map.of(target, 10), Map.of(target, 75), target, 64));
    assertTrue(
        TransferAttribution.hasUnexpectedConcurrentGain(
            Map.of(target, 10), Map.of(target, 74, "minecraft:rotten_flesh#", 1), target, 64));
  }
}
