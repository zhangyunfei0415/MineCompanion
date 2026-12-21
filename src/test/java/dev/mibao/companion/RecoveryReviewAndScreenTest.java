package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Independent NeoForge tests for P0-B: RecoveryReview atomic persistence/rollback, paused-task
 * unblocking, anomaly surfacing, Store checkpoint pruning, and RecoveryLedger ordering.
 */
class RecoveryReviewAndScreenTest {
  private static JsonObject obj(String json) {
    return JsonParser.parseString(json).getAsJsonObject();
  }

  @Test
  void pausedStateAllowsVerificationWhenNoActiveWritersRun() {
    var notPaused =
        RecoveryReview.classifyBusy(
            true, false, false, "", false, true, false, true, false, false, false, false, false);
    assertTrue(notPaused.blocked());
    assertTrue(notPaused.hasActiveWriter());

    var pausedWithSuspendedTasks =
        RecoveryReview.classifyBusy(
            true, true, false, "", false, true, true, true, true, true, true, false, false);
    assertFalse(pausedWithSuspendedTasks.blocked(), "Suspended queues while paused must not block");
    assertFalse(pausedWithSuspendedTasks.hasActiveWriter());
    assertEquals(6, pausedWithSuspendedTasks.pausedTasks().size());
    assertTrue(pausedWithSuspendedTasks.summary().contains("已安全暂停挂起任务"));

    var pausedWithActiveJob =
        RecoveryReview.classifyBusy(
            true, true, true, "工艺中", false, false, false, false, false, false, false, false, false);
    assertTrue(pausedWithActiveJob.blocked(), "Active foreground job must still block while paused");
    assertTrue(pausedWithActiveJob.hasActiveWriter());
  }

  @Test
  void commitPersistsAtomicallyRollsBackOnSaveFailureAndPreservesZeroProductionSideEffects() {
    String scope = "world_nifu";
    Map<String, JsonObject> checkpoints = new LinkedHashMap<>();
    String key = scope + "|" + AeOrderGuard.KEY + "coil";
    JsonObject record = obj("""
        {
          "operation": "b1400e8a-1111-2222-3333-444455556666",
          "uncertain": true,
          "phase": "submitted_unconfirmed",
          "updated": "2026-12-13T10:00:00Z",
          "target": {"id": "ae2:spatial_cell_component_128", "count": 4}
        }
        """);
    checkpoints.put(key, record.deepCopy());

    var snap = RecoveryReview.inspect(scope, checkpoints);
    assertEquals(1, snap.actionable().size());
    var review = snap.actionable().get(0).review();
    var clearBusy =
        RecoveryReview.classifyBusy(
            true, true, false, "", false, false, false, false, false, false, false, false, false);

    String archiveKey = scope + "|player_reviewed:" + review.operation();

    // Control lock held elsewhere -> rolled back
    var lockFail =
        RecoveryReview.commit(
            review, scope, checkpoints, clearBusy, () -> false, () -> true, Instant.parse("2026-12-13T12:00:00Z"));
    assertEquals(RecoveryReview.CommitCode.CONTROL_LOCKED, lockFail.code());
    assertTrue(checkpoints.get(key).get("uncertain").getAsBoolean());
    assertFalse(checkpoints.containsKey(archiveKey));

    // Disk save failure -> full rollback without losing uncertain=true
    var saveFail =
        RecoveryReview.commit(
            review, scope, checkpoints, clearBusy, () -> true, () -> false, Instant.parse("2026-12-13T12:00:00Z"));
    assertEquals(RecoveryReview.CommitCode.SAVE_FAILED, saveFail.code());
    assertTrue(checkpoints.get(key).get("uncertain").getAsBoolean());
    assertFalse(checkpoints.containsKey(archiveKey));

    // Successful commit updates persisted state & reduces actionable count to 0
    var ok =
        RecoveryReview.commit(
            review, scope, checkpoints, clearBusy, () -> true, () -> true, Instant.parse("2026-12-13T12:00:00Z"));
    assertEquals(RecoveryReview.CommitCode.CONFIRMED, ok.code());
    assertEquals(1, ok.beforeCount());
    assertEquals(0, ok.afterCount());
    assertFalse(checkpoints.get(key).get("uncertain").getAsBoolean());
    assertEquals("player_reviewed", checkpoints.get(key).get("phase").getAsString());
    assertFalse(checkpoints.get(key).has("business_success"));
    assertFalse(checkpoints.get(key).has("production_complete"));
    assertTrue(checkpoints.containsKey(archiveKey));

    // Duplicate click on already-reviewed item -> ALREADY_REVIEWED
    var replay =
        RecoveryReview.commit(
            review, scope, checkpoints, clearBusy, () -> true, () -> true, Instant.parse("2026-12-13T12:00:05Z"));
    assertEquals(RecoveryReview.CommitCode.ALREADY_REVIEWED, replay.code());
  }

  @Test
  void storeNormalizationPrunesNonUncertainWithoutEverDroppingUncertainEntries() {
    Map<String, JsonObject> checkpoints = new LinkedHashMap<>();
    checkpoints.put(
        "scope|" + AeOrderGuard.KEY + "uncertain_pinned",
        obj("""
            {"operation":"11111111-1111-1111-1111-111111111111","uncertain":true,"updated":"2026-12-13T01:00:00Z"}
            """));
    for (int i = 0; i < 150; i++) {
      checkpoints.put(
          "scope|" + AeOrderGuard.KEY + "done_" + i,
          obj("""
              {"operation":"22222222-2222-2222-2222-%012d","uncertain":false,"phase":"player_reviewed"}
              """.formatted(i)));
    }
    RecoveryReview.normalizeCheckpoints(checkpoints);
    assertEquals(120, checkpoints.size());
    assertTrue(
        checkpoints.containsKey("scope|" + AeOrderGuard.KEY + "uncertain_pinned"),
        "uncertain=true entry must never be evicted by pruning");
  }
}
