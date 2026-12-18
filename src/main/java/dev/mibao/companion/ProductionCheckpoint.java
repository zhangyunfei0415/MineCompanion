package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Pure identity, capacity and idempotency rules for persisted production tasks. It never dispatches
 * an action; callers persist the returned record before the first write.
 */
final class ProductionCheckpoint {
  static final int SCHEMA_VERSION = 1;
  static final int MAX_TASKS = 32;

  record Begin(String code, String taskId, JsonObject existing, String message, String requestFingerprint) {}

  private ProductionCheckpoint() {}

  static String requestFingerprint(JsonObject spec) {
    JsonObject copy = spec == null ? new JsonObject() : spec.deepCopy();
    for (String key :
        new String[] {
          "action",
          "plan_id",
          "plan_hash",
          "task_id",
          "idempotency_key",
          "offset",
          "limit"
        }) {
      copy.remove(key);
    }
    return CanonicalJson.sha256Hex(CanonicalJson.serialize(copy));
  }

  static String taskIdFor(String idempotencyKey) {
    return "prep_" + CanonicalJson.sha256Hex("v1|" + idempotencyKey).substring(0, 16);
  }

  static JsonObject findByKey(Map<String, JsonObject> tasks, String idempotencyKey) {
    if (tasks == null || idempotencyKey == null || idempotencyKey.isBlank()) return null;
    for (var rec : tasks.values()) {
      if (rec != null
          && rec.has("idempotency_key")
          && idempotencyKey.equals(rec.get("idempotency_key").getAsString())) return rec;
    }
    return null;
  }

  static boolean isTerminal(JsonObject rec) {
    if (rec == null) return true;
    String status = rec.has("status") ? rec.get("status").getAsString() : "";
    return ("completed".equals(status) || "failed".equals(status)
        || "cancelled".equals(status) || "stopped".equals(status))
        && !OperationLedger.hasOpen(rec) && !OperationLedger.hasUnresolved(rec);
  }

  static int countActive(Map<String, JsonObject> tasks) {
    int active = 0;
    for (var rec : tasks.values()) if (!isTerminal(rec)) active++;
    return active;
  }

  /**
   * Removes only oldest terminal history, never paused, in-flight, blocked or unresolved records.
   *
   * @return the number of historical entries removed.
   */
  static int pruneHistorical(Map<String, JsonObject> tasks, int maxTasks) {
    int removed = 0;
    while (tasks.size() > maxTasks) {
      String oldest = null;
      for (var e : tasks.entrySet()) {
        if (isTerminal(e.getValue())) {
          oldest = e.getKey();
          break;
        }
      }
      if (oldest == null) break;
      tasks.remove(oldest);
      removed++;
    }
    return removed;
  }

  static Begin begin(
      Map<String, JsonObject> tasks,
      String idempotencyKey,
      JsonObject spec,
      String planId,
      String planHash,
      String worldScope,
      String dimension) {
    String key = idempotencyKey == null ? "" : idempotencyKey.strip();
    if (key.isEmpty()) return new Begin("INVALID_KEY", null, null, "idempotency_key 不能为空", "");
    String fp = requestFingerprint(spec);
    JsonObject existing = findByKey(tasks, key);
    if (existing != null) {
      String existingFp = existing.has("request_fingerprint") ? existing.get("request_fingerprint").getAsString() : "";
      String existingWorld = existing.has("world") ? existing.get("world").getAsString() : "";
      String existingDim = existing.has("dimension") ? existing.get("dimension").getAsString() : "";
      boolean same =
          existingFp.equals(fp)
              && (existingWorld.isEmpty() || existingWorld.equals(worldScope))
              && (existingDim.isEmpty() || existingDim.equals(dimension));
      if (!same) {
        return new Begin(
            "IDEMPOTENCY_CONFLICT",
            existing.has("task_id") ? existing.get("task_id").getAsString() : null,
            existing,
            "同一 idempotency_key 对应不同参数、维度或世界；拒绝覆盖原任务",
            fp);
      }
      return new Begin(
          "EXISTING",
          existing.has("task_id") ? existing.get("task_id").getAsString() : null,
          existing,
          "同一幂等键与参数返回原任务实例",
          fp);
    }

    pruneHistorical(tasks, MAX_TASKS - 1);
    if (tasks.size() >= MAX_TASKS) {
      return new Begin(
          "TASK_LIMIT",
          null,
          null,
          "已达 " + MAX_TASKS + " 个持久化任务且全部未终结；拒绝新任务，保留所有未决记录",
          fp);
    }

    String taskId = taskIdFor(key);
    if (tasks.containsKey(taskId)) taskId += "_" + Integer.toHexString(UUID.randomUUID().hashCode());
    JsonObject rec = new JsonObject();
    rec.addProperty("schema_version", SCHEMA_VERSION);
    rec.addProperty("task_id", taskId);
    rec.addProperty("plan_id", planId == null ? "" : planId);
    rec.addProperty("plan_hash", planHash == null ? "" : planHash);
    rec.addProperty("idempotency_key", key);
    rec.addProperty("request_fingerprint", fp);
    rec.addProperty("status", "running");
    rec.addProperty("generation", 1);
    rec.addProperty("world", worldScope == null ? "" : worldScope);
    rec.addProperty("dimension", dimension == null ? "" : dimension);
    rec.addProperty("owner", "local");
    rec.addProperty("created_at", Instant.now().toString());
    rec.addProperty("updated_at", Instant.now().toString());
    rec.add("spec", spec == null ? new JsonObject() : spec.deepCopy());
    rec.add("delivered", new JsonObject());
    rec.add("operations", new com.google.gson.JsonArray());
    tasks.put(taskId, rec);
    return new Begin("CREATED", taskId, rec, "已登记新任务", fp);
  }

  static long generation(JsonObject rec) {
    if (rec == null || !rec.has("generation")) return 0;
    try {
      return Math.max(0, rec.get("generation").getAsLong());
    } catch (RuntimeException badRecord) {
      return 0;
    }
  }

  static boolean prepareResume(JsonObject rec, String worldScope, String dimension) {
    if (rec == null) return false;
    String storedWorld = rec.has("world") ? rec.get("world").getAsString() : "";
    String storedDim = rec.has("dimension") ? rec.get("dimension").getAsString() : "";
    if (!storedWorld.isEmpty() && !storedWorld.equals(worldScope)) return false;
    if (!storedDim.isEmpty() && !storedDim.equals(dimension)) return false;
    rec.add("delivered", OperationLedger.confirmedDeliveries(rec));
    long next = generation(rec) + 1;
    rec.addProperty("generation", next);
    rec.addProperty("status", "running");
    rec.addProperty("updated_at", Instant.now().toString());
    rec.addProperty("resume_world", worldScope == null ? "" : worldScope);
    rec.addProperty("resume_dimension", dimension == null ? "" : dimension);
    return true;
  }

  static JsonObject copyMap(Map<String, Integer> values) {
    JsonObject out = new JsonObject();
    if (values != null) {
      for (var e : values.entrySet()) {
        out.addProperty(e.getKey(), e.getValue());
      }
    }
    return out;
  }

  static void touch(JsonObject rec, String status, String summary) {
    if (rec == null) return;
    if (status != null && !status.isBlank()) rec.addProperty("status", status);
    if (summary != null) rec.addProperty("summary", summary);
    rec.addProperty("updated_at", Instant.now().toString());
  }

  static Map<String, JsonObject> snapshot() {
    return new LinkedHashMap<>();
  }
}
