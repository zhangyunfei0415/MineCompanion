package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** W2 rc4 task identity, idempotency, capacity and write-ahead ledger invariants. */
class Rc4TaskCheckpointTest {
  @Test
  void lateExactReceiptIsBoundToParentAndNeverDoubleCredited() {
    String item = "minecraft:iron_ingot", fp = item + "#sha256:variant";
    var start = ProductionCheckpoint.begin(new LinkedHashMap<>(), "k", spec(item, 8),"p","h","w","d");
    var task = start.existing();
    var op = OperationLedger.reserve(task,1,1,"deposit",item,5,"d|1,2,3","w","d");
    var ref = op.get("op_id").getAsString();
    op.addProperty("transfer_id","transfer-1");
    op.addProperty("transfer_fp",fp);
    assertTrue(OperationLedger.markDispatched(task, ref));
    assertTrue(OperationLedger.settle(task,start.taskId(),1,"w","d",ref,"unresolved",0,0,"timeout"));
    var proof = com.google.gson.JsonParser.parseString("""
      {"phase":"auto_reconciled","uncertain":false,"adapter":"CONTAINER",
       "dimension":"d","prep_target":"d|1,2,3","prep_generation":1,"operation":"transfer-1",
       "auto_resolved_from_phase":"transfer_started","source_attribution":"VERIFIED_EXACT",
       "step_count":5,"verified_step":5,"confirmed_count":0,"deposit":true}
      """).getAsJsonObject();
    proof.addProperty("prep_task",start.taskId());
    proof.addProperty("prep_op",ref);
    proof.addProperty("fingerprint",fp);
    for (String key : java.util.List.of("prep_task","operation","prep_generation","deposit",
        "prep_target","verified_step","step_count","fingerprint","source_attribution")) {
      var changed = proof.deepCopy();
      changed.addProperty(key, "mismatch");
      assertFalse(OperationLedger.reconcileLinked(task, changed, "w", "d"), key);
    }
    assertFalse(OperationLedger.reconcileLinked(task, proof, "another", "d"));
    assertTrue(OperationLedger.hasUnresolved(task));
    assertTrue(OperationLedger.reconcileLinked(task, proof, "w", "d"));
    assertFalse(OperationLedger.reconcileLinked(task, proof, "w", "d"));
    assertFalse(OperationLedger.hasUnresolved(task));
    assertEquals(5, task.getAsJsonObject("delivered").get(item).getAsInt());
  }

  @Test
  void restartAfterFiveDepositsCreditsExactlyFiveAndReservesOnlyThree() {
    var tasks = new LinkedHashMap<String, JsonObject>();
    var start = ProductionCheckpoint.begin(tasks, "k", spec("minecraft:iron_ingot", 8),
        "p","hash","w","d");
    String id = start.taskId(), item = "minecraft:iron_ingot";
    var task = start.existing();
    var op = OperationLedger.reserve(task,1,1,"deposit",item,8,"d|1,2,3","w","d");
    var ref = op.get("op_id").getAsString();
    assertTrue(OperationLedger.markDispatched(task,ref));
    assertTrue(OperationLedger.settle(task,id,1,"w","d",ref,"verified",5,5,"receipt"));
    assertFalse(OperationLedger.settle(task,id,1,"w","d",ref,"verified",5,5,"duplicate"));
    var loaded = com.google.gson.JsonParser.parseString(task.toString()).getAsJsonObject();
    assertTrue(ProductionCheckpoint.prepareResume(loaded,"w","d"));
    int credited = loaded.getAsJsonObject("delivered").get(item).getAsInt();
    assertEquals(5, credited);
    int left = MaterialPrepPlan.computeLineDeficit(MaterialPrepPlan.QuantityMode.DELTA_DELIVERY,
        new MaterialPrepPlan.LineLedger(item,8,0,5,credited,0,0,0));
    assertEquals(3, left);
    var next = OperationLedger.reserve(loaded,2,1,"deposit",item,left,"d|1,2,3","w","d");
    assertTrue(OperationLedger.conflicts(loaded,"w","d",item,"d|1,2,3"));
    assertFalse(OperationLedger.conflicts(loaded,"w","d",item,"d|2,2,3"));
    assertFalse(OperationLedger.conflicts(loaded,"w2","d",item,"d|1,2,3"));
    String nextId = next.get("op_id").getAsString();
    assertTrue(OperationLedger.markDispatched(loaded,nextId));
    assertTrue(OperationLedger.settle(loaded,id,2,"w","d",nextId,"verified",3,3,"receipt"));
    assertTrue(ProductionCheckpoint.prepareResume(loaded,"w","d"));
    assertEquals(8, loaded.getAsJsonObject("delivered").get(item).getAsInt());
  }

  @Test
  void stoppedCleanTaskReleasesCapacityButPendingRecordIsNeverPruned() {
    var task = new JsonObject();
    task.addProperty("status","stopped");
    assertTrue(ProductionCheckpoint.isTerminal(task));
    OperationLedger.reserve(task,1,1,"fetch","iron",3,"box","w","d");
    assertFalse(ProductionCheckpoint.isTerminal(task));
    task.addProperty("status","failed");
    assertFalse(ProductionCheckpoint.isTerminal(task));
  }
  private static JsonObject spec(String item, int count) {
    JsonObject o = new JsonObject();
    o.addProperty("action", "start");
    o.addProperty("quantity_mode", "delta_delivery");
    var items = new JsonArray();
    var entry = new JsonObject();
    entry.addProperty("item", item);
    entry.addProperty("target", count);
    items.add(entry);
    o.add("items", items);
    var dest = new JsonObject();
    dest.addProperty("ref", "交付箱");
    o.add("destination", dest);
    return o;
  }

  @Test
  void sameKeyAndSpecReturnsOriginalInstanceWhileNewKeyIsIndependent() {
    var tasks = new LinkedHashMap<String, JsonObject>();
    var first =
        ProductionCheckpoint.begin(
            tasks, "order-1", spec("minecraft:torch", 4), "p1", "h1", "world|mine", "minecraft:overworld");
    assertEquals("CREATED", first.code());
    var again =
        ProductionCheckpoint.begin(
            tasks, "order-1", spec("minecraft:torch", 4), "p1", "h1", "world|mine", "minecraft:overworld");
    assertEquals("EXISTING", again.code());
    assertEquals(first.taskId(), again.taskId());
    assertEquals(1, tasks.size());

    var other =
        ProductionCheckpoint.begin(
            tasks, "order-2", spec("minecraft:torch", 4), "p2", "h2", "world|mine", "minecraft:overworld");
    assertEquals("CREATED", other.code());
    assertNotEquals(first.taskId(), other.taskId());
    assertEquals(2, tasks.size());
  }

  @Test
  void sameKeyDifferentArgumentsOrDimensionIsRejected() {
    var tasks = new LinkedHashMap<String, JsonObject>();
    ProductionCheckpoint.begin(
        tasks, "order-1", spec("minecraft:torch", 4), "p1", "h1", "world|mine", "minecraft:overworld");
    var conflict =
        ProductionCheckpoint.begin(
            tasks, "order-1", spec("minecraft:torch", 5), "p1", "h1", "world|mine", "minecraft:overworld");
    assertEquals("IDEMPOTENCY_CONFLICT", conflict.code());
    assertEquals(1, tasks.size());
    var dimensionConflict =
        ProductionCheckpoint.begin(
            tasks, "order-1", spec("minecraft:torch", 4), "p1", "h1", "world|mine", "minecraft:the_nether");
    assertEquals("IDEMPOTENCY_CONFLICT", dimensionConflict.code());
  }

  @Test
  void activeTasksAreNeverEvictedAtThirtyThree() {
    // Build a deterministic map of 32 active records through the public API.
    var active = new LinkedHashMap<String, JsonObject>();
    for (int i = 0; i < 32; i++) {
      var begun =
          ProductionCheckpoint.begin(
              active, "active-" + i, spec("minecraft:torch", 4), "p", "h", "world|mine", "minecraft:overworld");
      assertEquals("CREATED", begun.code());
    }
    assertEquals(32, active.size());
    var refused =
        ProductionCheckpoint.begin(
            active, "active-32", spec("minecraft:torch", 4), "p", "h", "world|mine", "minecraft:overworld");
    assertEquals("TASK_LIMIT", refused.code());
    assertEquals(32, active.size());
    assertEquals(32, ProductionCheckpoint.countActive(active));
    assertTrue(active.values().stream().allMatch(r -> "running".equals(r.get("status").getAsString())));
  }

  @Test
  void onlyTerminalHistoryIsPrunedAndUnresolvedKeepsAnActiveSlot() {
    var tasks = new LinkedHashMap<String, JsonObject>();
    for (int i = 0; i < 32; i++) {
      var begun =
          ProductionCheckpoint.begin(
              tasks, "prune-" + i, spec("minecraft:torch", 4), "p", "h", "world|mine", "minecraft:overworld");
      var rec = begun.existing();
      if (i < 10) rec.addProperty("status", "completed");
      if (i == 10) rec.addProperty("status", "paused");
    }
    int removed = ProductionCheckpoint.pruneHistorical(tasks, 32);
    assertEquals(0, removed);
    var next =
        ProductionCheckpoint.begin(
            tasks, "prune-next", spec("minecraft:torch", 4), "p", "h", "world|mine", "minecraft:overworld");
    assertEquals("CREATED", next.code());
    assertEquals(32, tasks.size());
    assertTrue(tasks.values().stream().anyMatch(r -> "paused".equals(r.get("status").getAsString())));
    assertEquals(23, ProductionCheckpoint.countActive(tasks));
  }

  @Test
  void staleGenerationAndLateCallbacksCannotAdvanceTheLedger() {
    var tasks = new LinkedHashMap<String, JsonObject>();
    var begun =
        ProductionCheckpoint.begin(
            tasks, "ledger-1", spec("minecraft:torch", 4), "p", "h", "world|mine", "minecraft:overworld");
    var task = begun.existing();
    long generation = ProductionCheckpoint.generation(task);
    var op =
        OperationLedger.reserve(
            task,
            generation,
            1,
            "deposit",
            "minecraft:torch",
            4,
            "minecraft:overworld|1,2,3",
            "world|mine",
            "minecraft:overworld");
    assertNotNull(op);
    String opId = op.get("op_id").getAsString();
    assertTrue(OperationLedger.markDispatched(task, opId));
    assertFalse(OperationLedger.markDispatched(task, opId), "a dispatched operation must not dispatch twice");
    var beforeSettle = OperationLedger.snapshot(task, opId);
    assertNotNull(beforeSettle);
    assertTrue(
        OperationLedger.settle(
            task, begun.taskId(), generation, "world|mine", "minecraft:overworld", opId, "verified", 4, 4, "receipt-1"));
    // Simulated failed world save after a late settle: restore write-ahead state instead of
    // leaving an unpersisted verified receipt in memory.
    assertTrue(OperationLedger.restore(task, opId, beforeSettle));
    assertEquals("sent", OperationLedger.find(task, opId).get("state").getAsString());
    assertEquals(0, OperationLedger.find(task, opId).get("verified").getAsInt());
    assertTrue(
        OperationLedger.settle(
            task, begun.taskId(), generation, "world|mine", "minecraft:overworld", opId, "verified", 4, 4, "receipt-2"));
    assertFalse(
        OperationLedger.settle(
            task, begun.taskId(), generation, "world|mine", "minecraft:overworld", opId, "verified", 4, 8, "late"),
        "late duplicate callback must not add a second receipt");
    assertEquals(1, OperationLedger.dispatchCount(task, opId));

    assertTrue(ProductionCheckpoint.prepareResume(task, "world|mine", "minecraft:overworld"));
    long next = ProductionCheckpoint.generation(task);
    assertFalse(
        OperationLedger.matches(op, task, begun.taskId(), generation, "world|mine", "minecraft:overworld"),
        "old generation callback is stale after resume");
    assertFalse(
        OperationLedger.matches(op, task, begun.taskId(), next, "world|other", "minecraft:overworld"));
  }

  @Test
  void unresolvedWriteBlocksFurtherReservationsUntilReconciled() {
    var tasks = new LinkedHashMap<String, JsonObject>();
    var begun =
        ProductionCheckpoint.begin(
            tasks, "ledger-2", spec("minecraft:torch", 4), "p", "h", "world|mine", "minecraft:overworld");
    var task = begun.existing();
    long generation = ProductionCheckpoint.generation(task);
    var first =
        OperationLedger.reserve(
            task, generation, 1, "fetch", "minecraft:coal", 1, "box", "world|mine", "minecraft:overworld");
    assertNotNull(first);
    assertTrue(OperationLedger.markDispatched(task, first.get("op_id").getAsString()));
    assertTrue(
        OperationLedger.settle(
            task,
            begun.taskId(),
            generation,
            "world|mine",
            "minecraft:overworld",
            first.get("op_id").getAsString(),
            "unresolved",
            0,
            0,
            "result lost"));
    assertTrue(OperationLedger.hasUnresolved(task));
    assertNull(
        OperationLedger.reserve(
            task, generation, 2, "fetch", "minecraft:coal", 1, "box", "world|mine", "minecraft:overworld"));
    assertEquals(1, OperationLedger.dispatchCount(task, first.get("op_id").getAsString()));
  }

  @Test
  void protectRecordMapFromNullAndLegacyEntries() {
    var tasks = new LinkedHashMap<String, JsonObject>();
    tasks.put("bad", null);
    assertNull(ProductionCheckpoint.findByKey(tasks, "anything"));
    var begun =
        ProductionCheckpoint.begin(
            tasks, "legacy", spec("minecraft:torch", 1), "p", "h", "world|mine", "minecraft:overworld");
    assertEquals("CREATED", begun.code());
    assertEquals(ProductionCheckpoint.SCHEMA_VERSION, begun.existing().get("schema_version").getAsInt());
  }
}
