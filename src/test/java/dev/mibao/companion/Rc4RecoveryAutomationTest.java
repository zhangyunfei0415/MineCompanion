package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** W3 rc4 automatic settlement and per-target isolation without forged player reviews. */
class Rc4RecoveryAutomationTest {
  @Test
  void previouslyIsolatedTransferGetsFreshEvidenceAndOnlySettlesOnce() {
    var records = new java.util.LinkedHashMap<String,com.google.gson.JsonObject>();
    var rec = new com.google.gson.JsonObject();
    String id = java.util.UUID.randomUUID().toString(), key = "dim|material_transfer:" + id;
    rec.addProperty("operation",id);
    rec.addProperty("dimension","dim");
    rec.addProperty("uncertain",true);
    rec.addProperty("phase","transfer_started");
    rec.addProperty("step_count",5);
    records.put(key,rec);
    var at = java.time.Instant.now();
    assertEquals(0,RecoveryReview.autoReconcile(records,()->true,at));
    assertTrue(records.get(key).get("auto_isolated").getAsBoolean());
    assertEquals(0,RecoveryReview.autoReconcile(records,()->true,at,entry->4));
    assertEquals(0,RecoveryReview.autoReconcile(records,()->false,at,entry->5));
    assertTrue(TransferAttribution.isHardLock(records.get(key)));
    assertEquals(1,RecoveryReview.autoReconcile(records,()->true,at,entry->5));
    assertFalse(TransferAttribution.isHardLock(records.get(key)));
    assertFalse(records.get(key).has("auto_isolated"));
    assertEquals(0,RecoveryReview.autoReconcile(records,()->true,at,entry->5));
  }
  private static JsonObject transfer(
      String operation,
      String fingerprint,
      boolean released,
      String possession,
      String attribution,
      boolean uncertain) {
    JsonObject rec = new JsonObject();
    rec.addProperty("operation", operation);
    rec.addProperty("fingerprint", fingerprint);
    rec.addProperty("adapter", "CHEST");
    rec.addProperty("deposit", false);
    rec.addProperty("dimension", "minecraft:overworld");
    rec.addProperty("uncertain", uncertain);
    rec.addProperty("action_lock_released", released);
    rec.addProperty("possession_state", possession);
    rec.addProperty("source_attribution", attribution);
    rec.addProperty("updated", "2026-12-15T10:00:00Z");
    return rec;
  }

  private static LinkedHashMap<String, JsonObject> fixture() {
    String dimension = "minecraft:overworld";
    var map = new LinkedHashMap<String, JsonObject>();
    map.put(dimension + "|material_transfer:legacy-cobble",
        transfer(UUID.randomUUID().toString(), "minecraft:cobblestone#", false,
            "IN_FLIGHT_OR_UNCONFIRMED", "UNKNOWN_IN_FLIGHT", true));
    map.put(dimension + "|material_transfer:exact-iron",
        transfer(UUID.randomUUID().toString(), "minecraft:iron_ingot#", true,
            "SETTLED_IN_HAND", "VERIFIED_EXACT", true));
    String sugarOperation = UUID.randomUUID().toString();
    var sugar = new JsonObject();
    sugar.addProperty("operation", sugarOperation);
    sugar.addProperty("uncertain", true);
    sugar.addProperty("phase", "submitted_unconfirmed");
    sugar.addProperty("updated", "2026-12-15T10:00:00Z");
    sugar.add("products", new com.google.gson.JsonArray());
    map.put(dimension + "|ae_order:" + sugarOperation, sugar);
    map.put(dimension + "|material_transfer:audit-gold",
        transfer(UUID.randomUUID().toString(), "minecraft:gold_ingot#", true,
            "SETTLED_IN_HAND", "DYNAMIC_UNATTRIBUTED", true));
    var broken = new JsonObject();
    broken.addProperty("uncertain", true);
    broken.addProperty("phase", "transfer_started");
    broken.addProperty("updated", "2026-12-15T10:00:00Z");
    map.put(dimension + "|material_transfer:broken", broken);
    var blueprint = new JsonObject();
    blueprint.addProperty("operation", UUID.randomUUID().toString());
    blueprint.addProperty("uncertain", true);
    blueprint.addProperty("phase", "transfer_started");
    blueprint.addProperty("item", "minecraft:oak_planks");
    blueprint.addProperty("action_lock_released", false);
    map.put(dimension + "|blueprint_prepare", blueprint);
    var remote = new JsonObject();
    remote.addProperty("operation", UUID.randomUUID().toString());
    remote.addProperty("uncertain", true);
    remote.addProperty("phase", "submitted_unconfirmed");
    remote.addProperty("network_identity", "unknown");
    remote.addProperty("updated", "2026-12-15T10:00:00Z");
    map.put("minecraft:the_nether|ae_order:remote", remote);
    return map;
  }

  /** Resolves the migrated operation-keyed entry that replaced a legacy key. */
  private static JsonObject migratedFrom(
      java.util.Map<String, JsonObject> checkpoints, String legacyKey) {
    return checkpoints.entrySet().stream()
        .filter(
            e ->
                e.getValue().has("migrated_from_legacy_key")
                    && legacyKey.equals(e.getValue().get("migrated_from_legacy_key").getAsString()))
        .map(java.util.Map.Entry::getValue)
        .findFirst()
        .orElseThrow();
  }

  @Test
  void settlesOnlyExplicitEvidenceAndIsolatesTheRestWithoutClearingHardLocks() {
    var checkpoints = fixture();
    int changed =
        RecoveryReview.autoReconcile(checkpoints, () -> true, Instant.parse("2026-12-17T01:00:00Z"));
    assertEquals(2, changed);
    var exact = migratedFrom(checkpoints, "minecraft:overworld|material_transfer:exact-iron");
    var audit = migratedFrom(checkpoints, "minecraft:overworld|material_transfer:audit-gold");
    assertEquals("auto_reconciled", exact.get("phase").getAsString());
    assertFalse(exact.get("uncertain").getAsBoolean());
    assertEquals("auto_reconciled", audit.get("phase").getAsString());
    assertEquals("automation", exact.get("reviewed_by").getAsString());

    assertFalse(checkpoints.containsKey("minecraft:overworld|material_transfer:legacy-cobble"));
    var migrated =
        checkpoints.entrySet().stream()
            .filter(
                e ->
                    e.getKey().startsWith("minecraft:overworld|material_transfer:")
                        && e.getValue().has("migrated_from_legacy_key"))
            .findFirst()
            .orElseThrow();
    assertEquals(
        "minecraft:overworld|material_transfer:legacy-cobble",
        migrated.getValue().get("migrated_from_legacy_key").getAsString());
    assertEquals(
        "minecraft:overworld|material_transfer:"
            + migrated.getValue().get("operation").getAsString(),
        migrated.getKey());

    for (String key :
        java.util.List.of(
            migrated.getKey(),
            "minecraft:overworld|material_transfer:broken",
            "minecraft:overworld|blueprint_prepare",
            "minecraft:overworld|ae_order:"
                + checkpoints.entrySet().stream()
                    .filter(e -> e.getKey().contains("|ae_order:") && e.getKey().contains("overworld"))
                    .findFirst().orElseThrow().getValue().get("operation").getAsString(),
            "minecraft:the_nether|ae_order:remote")) {
      assertTrue(checkpoints.get(key).get("auto_isolated").getAsBoolean(), key);
      assertTrue(checkpoints.get(key).get("uncertain").getAsBoolean(), "hard lock must remain: " + key);
      assertFalse(checkpoints.get(key).has("player_reviewed"), "automation must not forge a review");
    }
    var snapshot = RecoveryReview.inspect("minecraft:overworld", checkpoints);
    assertEquals(4, snapshot.actionable().size());
    assertEquals(5, snapshot.anomalies().size());
    var summary = RecoveryReview.summaryJson("minecraft:overworld", checkpoints);
    assertTrue(summary.get("needs_player_review").getAsBoolean());
    assertEquals(4, summary.get("required_f8_clicks").getAsInt());
    assertEquals(2, summary.get("auto_reconciled").getAsInt());
    assertEquals(5, summary.get("auto_isolated").getAsInt());
    String human = RecoveryReview.humanSummary(snapshot);
    assertTrue(human.contains("待处理订单与物料：4 项"), human);
    assertTrue(human.contains("自动隔离/异常检查点：5 项"), human);

    var conflict =
        TransferAttribution.findHardConflict(
            checkpoints, "minecraft:overworld", "minecraft:cobblestone#", "", false, false);
    assertTrue(conflict.blocked(), "an isolated in-flight transfer must keep its same-target lock");
    assertEquals(
        0,
        RecoveryReview.autoReconcile(
                checkpoints, () -> true, Instant.parse("2026-12-17T01:01:00Z")),
        "upgrade must be idempotent");

    var busyClear =
        RecoveryReview.classifyBusy(
            true, true, false, "", false, false, false, false, false, false, false, false, false);
    var first = snapshot.actionable().get(0);
    var commit =
        RecoveryReview.commit(
            first.review(),
            "minecraft:overworld",
            checkpoints,
            busyClear,
            () -> true,
            () -> true,
            Instant.parse("2026-12-17T01:02:00Z"));
    assertEquals(RecoveryReview.CommitCode.CONFIRMED, commit.code());
    assertEquals(4, commit.beforeCount());
    assertEquals(3, commit.afterCount());
    var afterCommit = RecoveryReview.summaryJson("minecraft:overworld", checkpoints);
    assertEquals(3, afterCommit.get("required_f8_clicks").getAsInt());
    assertTrue(afterCommit.get("needs_player_review").getAsBoolean());
    var committedRec = checkpoints.get(first.review().key());
    assertEquals("player_reviewed", committedRec.get("phase").getAsString());
    assertTrue(
        checkpoints.containsKey("minecraft:overworld|player_reviewed:" + first.review().operation()));
    assertFalse(committedRec.get("uncertain").getAsBoolean());
  }

  @Test
  void failedPersistenceRollsBackEveryAutomaticMutation() {
    var checkpoints = fixture();
    var before = new LinkedHashMap<String, JsonObject>();
    checkpoints.forEach((key, value) -> before.put(key, value.deepCopy()));
    int changed =
        RecoveryReview.autoReconcile(checkpoints, () -> false, Instant.parse("2026-12-17T01:00:00Z"));
    assertEquals(0, changed);
    assertEquals(before, checkpoints);
    assertTrue(checkpoints.values().stream().noneMatch(r -> r.has("auto_reconciled_at") || r.has("auto_isolated")));
  }
}
