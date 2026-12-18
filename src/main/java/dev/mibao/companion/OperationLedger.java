package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.time.Instant;

/**
 * Pure write-ahead operation ledger stored inside a production task. A callback may settle an
 * operation only once and only for the active generation, world and dimension.
 */
final class OperationLedger {
  static final int MAX_OPERATIONS = 512;
  static final java.util.Set<String> TERMINAL_STATES =
      java.util.Set.of("verified", "unresolved", "cancelled");

  private OperationLedger() {}

  static JsonArray operations(JsonObject task, boolean create) {
    if (task == null) return new JsonArray();
    JsonElement raw = task.get("operations");
    if (raw != null && raw.isJsonArray()) return raw.getAsJsonArray();
    if (!create) return new JsonArray();
    JsonArray created = new JsonArray();
    task.add("operations", created);
    return created;
  }

  static JsonObject find(JsonObject task, String opId) {
    if (task == null || opId == null) return null;
    for (var el : operations(task, false)) {
      if (!el.isJsonObject()) continue;
      JsonObject op = el.getAsJsonObject();
      if (op.has("op_id") && opId.equals(op.get("op_id").getAsString())) return op;
    }
    return null;
  }

  static int count(JsonObject task, String state) {
    int n = 0;
    for (var el : operations(task, false)) {
      if (el.isJsonObject()
          && el.getAsJsonObject().has("state")
          && state.equals(el.getAsJsonObject().get("state").getAsString())) n++;
    }
    return n;
  }

  static boolean hasUnresolved(JsonObject task) {
    return count(task, "unresolved") > 0;
  }

  static boolean hasOpen(JsonObject task) {
    for (var el : operations(task, false)) {
      if (!el.isJsonObject()) continue;
      String state = el.getAsJsonObject().has("state") ? el.getAsJsonObject().get("state").getAsString() : "";
      if (!TERMINAL_STATES.contains(state) && !"observed".equals(state)) return true;
    }
    return false;
  }

  /**
   * Reserves one write intent. Returns null when the ledger is full, an unresolved write remains,
   * or the same reservation key already has a non-terminal entry.
   */
  static JsonObject reserve(
      JsonObject task,
      long generation,
      int seq,
      String kind,
      String item,
      int count,
      String target,
      String world,
      String dimension) {
    if (task == null) return null;
    JsonArray ops = operations(task, true);
    if (ops.size() >= MAX_OPERATIONS) return null;
    String reservation = generation + "|" + kind + "|" + item + "|" + count + "|" + target + "|" + seq;
    for (var el : ops) {
      if (!el.isJsonObject()) continue;
      JsonObject op = el.getAsJsonObject();
      if (op.has("reservation") && reservation.equals(op.get("reservation").getAsString())) {
        if (!TERMINAL_STATES.contains(op.has("state") ? op.get("state").getAsString() : "")) return null;
      }
    }
    if (hasUnresolved(task)) return null;
    JsonObject op = new JsonObject();
    op.addProperty("schema_version", ProductionCheckpoint.SCHEMA_VERSION);
    op.addProperty("op_id", "op_" + generation + "_" + seq);
    op.addProperty("task_id", task.has("task_id") ? task.get("task_id").getAsString() : "");
    op.addProperty("generation", generation);
    op.addProperty("reservation", reservation);
    op.addProperty("kind", kind == null ? "" : kind);
    op.addProperty("item", item == null ? "" : item);
    op.addProperty("count", Math.max(0, count));
    op.addProperty("target", target == null ? "" : target);
    op.addProperty("world", world == null ? "" : world);
    op.addProperty("dimension", dimension == null ? "" : dimension);
    op.addProperty("state", "intent");
    op.addProperty("dispatch_count", 0);
    op.addProperty("verified", 0);
    op.addProperty("unresolved", 0);
    op.addProperty("created_at", Instant.now().toString());
    op.addProperty("updated_at", Instant.now().toString());
    ops.add(op);
    return op;
  }

  // The summary in early rc4 saves may lag a settled operation until the parent exits.
  // Never add the summary to its own backing rows. Historical imports can predate the ledger.
  static JsonObject confirmedDeliveries(JsonObject task) {
    JsonObject result = task.has("delivered") && task.get("delivered").isJsonObject()
        ? task.getAsJsonObject("delivered").deepCopy() : new JsonObject();
    var totals = new java.util.HashMap<String, Integer>();
    var seen = new java.util.HashSet<String>();
    for (var row : operations(task, false)) {
      if (!row.isJsonObject()) continue;
      var op = row.getAsJsonObject();
      String state = text(op, "state");
      if (!text(op, "kind").equals("deposit")
          || (!"verified".equals(state) && !"observed".equals(state))) continue;
      if (text(op, "item").isEmpty() || text(op, "op_id").isEmpty()
          || !text(op, "task_id").equals(text(task, "task_id"))
          || !text(op, "world").equals(text(task, "world"))
          || !text(op, "dimension").equals(text(task, "dimension"))
          || !seen.add(text(op, "op_id"))) continue;
      int n = intField(op, "verified", 0);
      int count = intField(op, "count", -1);
      int obs = intField(op, "observed", -1);
      if (n > 0 && n <= count && n <= obs)
        totals.merge(text(op, "item"), n, Math::addExact);
    }
    totals.forEach((id, n) -> {
      if (!result.has(id) || n > result.get(id).getAsInt()) result.addProperty(id, n);
    });
    return result;
  }

  // A late, exact transfer receipt can close its own reservation only. A short step may
  // be one of several variants, so never infer a parent's total from that step.
  static boolean reconcileLinked(JsonObject task, JsonObject proof, String scope, String dim) {
    String id = text(proof, "prep_task"), opId = text(proof, "prep_op");
    String phase = text(proof, "phase");
    String attribution = text(proof, "source_attribution");
    boolean exact =
        "auto_reconciled".equals(phase)
            && "VERIFIED_EXACT".equals(attribution)
            && "false".equals(text(proof, "uncertain"))
            && "transfer_started".equals(text(proof, "auto_resolved_from_phase"));
    boolean partial =
        "transfer_partial".equals(phase) && "VERIFIED_PARTIAL".equals(attribution);
    if (id.isBlank() || opId.isBlank() || !scope.equals(text(task,"world"))
        || !dim.equals(text(task,"dimension")) || !dim.equals(text(proof,"dimension"))
        || !"CONTAINER".equals(text(proof,"adapter")) || (!exact && !partial)) return false;
    JsonObject op = find(task, opId);
    int opCount = intField(op, "count", 0);
    int stepCount = intField(proof, "step_count", 0);
    int verifiedStep = intField(proof, "verified_step", 0);
    int priorConfirmed = intField(proof, "confirmed_count", -1);
    if (!matches(op, task, id, ProductionCheckpoint.generation(task), scope, dim)
        || !java.util.Set.of("intent","sent","observed","unresolved").contains(text(op,"state"))
        || !text(op,"generation").equals(text(proof,"prep_generation"))
        || !text(op,"target").equals(text(proof,"prep_target"))
        || !text(op,"transfer_id").equals(text(proof,"operation"))
        || text(op,"transfer_id").isBlank()
        || !text(op,"transfer_fp").equals(text(proof,"fingerprint"))
        || opCount <= 0
        || stepCount != opCount
        || priorConfirmed != 0
        || verifiedStep <= 0
        || verifiedStep > opCount) return false;
    boolean deposit = java.util.Set.of("stage","deposit").contains(text(op,"kind"));
    if ((!deposit && !"fetch".equals(text(op,"kind")))
        || !Boolean.toString(deposit).equals(text(proof,"deposit"))) return false;
    if (exact && verifiedStep == opCount) {
      op.addProperty("state", "verified");
      op.addProperty("observed", opCount);
      op.addProperty("verified", opCount);
      op.addProperty("unresolved", 0);
      op.addProperty("evidence", "late_exact_transfer");
    } else if (verifiedStep < opCount) {
      if (intField(op, "verified", 0) >= verifiedStep) return false;
      op.addProperty("state", "observed");
      op.addProperty("observed", verifiedStep);
      op.addProperty("verified", verifiedStep);
      op.addProperty("unresolved", 1);
      op.addProperty("evidence", "late_partial_transfer");
    } else {
      return false;
    }
    op.addProperty("updated_at", Instant.now().toString());
    task.add("delivered", confirmedDeliveries(task));
    return true;
  }

  private static int intField(JsonObject rec, String key, int fallback) {
    return rec != null && rec.has(key) && rec.get(key).isJsonPrimitive() && rec.get(key).getAsJsonPrimitive().isNumber()
        ? rec.get(key).getAsInt()
        : fallback;
  }

  private static String text(JsonObject rec, String key) {
    return rec.has(key) && rec.get(key).isJsonPrimitive() ? rec.get(key).getAsString() : "";
  }

  static boolean conflicts(JsonObject other, String scope, String dimension, String item, String target) {
    if (!scope.equals(text(other,"world")) || !dimension.equals(text(other,"dimension"))) return false;
    for (var row : operations(other, false)) {
      if (!row.isJsonObject()) continue;
      var op = row.getAsJsonObject();
      if (target.equals(text(op,"target")) && item.equals(text(op,"item"))
          && java.util.Set.of("intent", "sent", "unresolved").contains(text(op,"state"))) return true;
    }
    return false;
  }

  static boolean remove(JsonObject task, String opId) {
    if (task == null || opId == null) return false;
    JsonArray ops = operations(task, false);
    for (int i = 0; i < ops.size(); i++) {
      var el = ops.get(i);
      if (el.isJsonObject()
          && el.getAsJsonObject().has("op_id")
          && opId.equals(el.getAsJsonObject().get("op_id").getAsString())) {
        ops.remove(i);
        return true;
      }
    }
    return false;
  }

  static boolean markDispatched(JsonObject task, String opId) {
    JsonObject op = find(task, opId);
    if (op == null) return false;
    String state = op.has("state") ? op.get("state").getAsString() : "";
    int dispatched = op.has("dispatch_count") ? op.get("dispatch_count").getAsInt() : 0;
    if (!"intent".equals(state) || dispatched != 0) return false;
    op.addProperty("dispatch_count", 1);
    op.addProperty("state", "sent");
    op.addProperty("updated_at", Instant.now().toString());
    return true;
  }

  static boolean settle(
      JsonObject task,
      String taskId,
      long generation,
      String world,
      String dimension,
      String opId,
      String state,
      int observed,
      int verified,
      String evidence) {
    JsonObject op = find(task, opId);
    if (op == null) return false;
    if (!matches(op, task, taskId, generation, world, dimension)) return false;
    String current = op.has("state") ? op.get("state").getAsString() : "";
    if (TERMINAL_STATES.contains(current)) return false;
    if (!java.util.Set.of("sent", "observed", "verified", "unresolved", "cancelled").contains(state)) return false;
    if (verified > Math.max(0, observed)) return false;
    op.addProperty("state", state);
    op.addProperty("observed", Math.max(0, observed));
    op.addProperty("verified", Math.max(0, verified));
    op.addProperty("unresolved", "unresolved".equals(state) ? 1 : 0);
    op.addProperty("evidence", evidence == null ? "" : evidence);
    op.addProperty("updated_at", Instant.now().toString());
    return true;
  }

  static boolean matches(
      JsonObject op,
      JsonObject task,
      String taskId,
      long generation,
      String world,
      String dimension) {
    if (op == null || task == null) return false;
    String taskInRecord = task.has("task_id") ? task.get("task_id").getAsString() : "";
    String taskInOp = op.has("task_id") ? op.get("task_id").getAsString() : "";
    String opWorld = op.has("world") ? op.get("world").getAsString() : "";
    String opDim = op.has("dimension") ? op.get("dimension").getAsString() : "";
    return taskId != null
        && taskId.equals(taskInRecord)
        && taskId.equals(taskInOp)
        && generation == ProductionCheckpoint.generation(task)
        && generation == (op.has("generation") ? op.get("generation").getAsLong() : -1)
        && (opWorld.isEmpty() || opWorld.equals(world))
        && (opDim.isEmpty() || opDim.equals(dimension));
  }

  static JsonObject snapshot(JsonObject task, String opId) {
    JsonObject op = find(task, opId);
    return op == null ? null : op.deepCopy();
  }

  static boolean restore(JsonObject task, String opId, JsonObject saved) {
    JsonArray ops = operations(task, false);
    for (int i = 0; i < ops.size(); i++) {
      var el = ops.get(i);
      if (!el.isJsonObject() || !el.getAsJsonObject().has("op_id")) continue;
      if (!opId.equals(el.getAsJsonObject().get("op_id").getAsString())) continue;
      if (saved == null) ops.remove(i);
      else ops.set(i, saved.deepCopy());
      return true;
    }
    return false;
  }

  static int dispatchCount(JsonObject task, String opId) {
    JsonObject op = find(task, opId);
    return op != null && op.has("dispatch_count") ? op.get("dispatch_count").getAsInt() : 0;
  }
}
