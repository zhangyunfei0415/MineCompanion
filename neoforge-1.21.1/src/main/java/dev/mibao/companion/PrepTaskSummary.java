package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Bounded, secret-free material_prep status projection. Full task/spec records remain on disk;
 * the default API view stays below 2,048 characters and pages pending operations on request.
 */
final class PrepTaskSummary {
  static final int MAX_SUMMARY_CHARS = 2048;
  private static final int MAX_NAMED_ITEMS = 12;
  private static final int MAX_PENDING = 6;

  private PrepTaskSummary() {}

  static JsonObject summarize(JsonObject task, boolean active) {
    var out = new JsonObject();
    if (task == null) {
      out.addProperty("status", "not_found");
      return out;
    }
    out.addProperty("task_id", shortText(string(task, "task_id"), 96));
    out.addProperty("plan_id", shortText(string(task, "plan_id"), 96));
    out.addProperty("plan_hash", shortText(string(task, "plan_hash"), 96));
    out.addProperty("status", shortText(string(task, "status"), 32));
    out.addProperty("generation", ProductionCheckpoint.generation(task));
    out.addProperty("active", active);
    out.addProperty("schema_version", task.has("schema_version") ? task.get("schema_version").getAsInt() : 0);
    out.addProperty("updated_at", shortText(string(task, "updated_at"), 40));

    JsonArray ops = array(task.get("operations"));
    int intent = 0;
    int sent = 0;
    int observed = 0;
    int verified = 0;
    int unresolved = 0;
    int cancelled = 0;
    var pending = new JsonArray();
    for (var el : ops) {
      if (!el.isJsonObject()) continue;
      var op = el.getAsJsonObject();
      String state = string(op, "state");
      switch (state) {
        case "intent" -> intent++;
        case "sent" -> sent++;
        case "observed" -> observed++;
        case "verified" -> verified++;
        case "unresolved" -> unresolved++;
        case "cancelled" -> cancelled++;
        default -> {}
      }
      if (!"verified".equals(state)
          && !"unresolved".equals(state)
          && !"cancelled".equals(state)
          && pending.size() < MAX_PENDING) {
        var p = new JsonObject();
        p.addProperty("op_id", shortText(string(op, "op_id"), 80));
        p.addProperty("kind", shortText(string(op, "kind"), 32));
        p.addProperty("item", shortText(string(op, "item"), 96));
        p.addProperty("count", intValue(op, "count"));
        p.addProperty("state", shortText(state, 32));
        p.addProperty("dispatch_count", intValue(op, "dispatch_count"));
        pending.add(p);
      }
    }
    var operations = new JsonObject();
    operations.addProperty("total", ops.size());
    operations.addProperty("intent", intent);
    operations.addProperty("sent", sent);
    operations.addProperty("observed", observed);
    operations.addProperty("verified", verified);
    operations.addProperty("unresolved", unresolved);
    operations.addProperty("cancelled", cancelled);
    out.add("operations", operations);
    out.addProperty("in_flight", intent + sent);
    out.addProperty("unresolved", unresolved);
    out.add("pending", pending);
    int nonTerminal = intent + sent + observed;
    out.addProperty("pending_truncated", Math.max(0, nonTerminal - pending.size()));

    var delivered = new JsonObject();
    JsonElement rawDelivered = task.get("delivered");
    if (rawDelivered != null && rawDelivered.isJsonObject()) {
      int added = 0;
      for (var e : rawDelivered.getAsJsonObject().entrySet()) {
        if (!e.getValue().isJsonPrimitive() || !e.getValue().getAsJsonPrimitive().isNumber()) continue;
        if (added++ >= MAX_NAMED_ITEMS) break;
        delivered.addProperty(shortText(e.getKey(), 96), e.getValue().getAsInt());
      }
      out.add("delivered", delivered);
      out.addProperty("delivered_truncated", rawDelivered.getAsJsonObject().size() > MAX_NAMED_ITEMS);
    }

    JsonElement reportEl = task.get("report");
    if (reportEl != null && reportEl.isJsonObject()) {
      var report = reportEl.getAsJsonObject();
      var lines = array(report.get("lines"));
      int complete = 0;
      int excluded = 0;
      int remaining = 0;
      for (var el : lines) {
        if (!el.isJsonObject()) continue;
        String status = string(el.getAsJsonObject(), "status");
        if ("complete".equals(status)) complete++;
        else if ("excluded".equals(status)) excluded++;
        else remaining++;
      }
      var reportSummary = new JsonObject();
      reportSummary.addProperty("line_count", lines.size());
      reportSummary.addProperty("complete", complete);
      reportSummary.addProperty("excluded", excluded);
      reportSummary.addProperty("remaining", remaining);
      reportSummary.add("missing", cappedObject(report.get("missing"), MAX_NAMED_ITEMS));
      reportSummary.add("blocked", cappedObject(report.get("blocked"), MAX_NAMED_ITEMS));
      out.add("report", reportSummary);
    }

    out.addProperty("summary", shortText(string(task, "summary"), 240));
    out.addProperty("needs_player_review", unresolved > 0);
    String status = string(task, "status");
    boolean terminal =
        "completed".equals(status) || "failed".equals(status) || "cancelled".equals(status);
    out.addProperty("dispatchable", !active && unresolved == 0 && !terminal);
    out.addProperty(
        "next_action",
        terminal
            ? "none"
            : unresolved > 0
                ? "observe_and_reconcile"
                : "paused".equals(status) || "stopped".equals(status)
                    ? "resume_after_confirmation"
                    : active ? "wait_or_status" : "inspect_and_resume");
    if (out.toString().length() > MAX_SUMMARY_CHARS) {
      // Preserve the stable identity/totals and drop only optional descriptive detail.
      out.remove("pending");
      out.add("pending", new JsonArray());
      out.addProperty("pending_truncated", nonTerminal);
      out.addProperty("detail_trimmed", true);
    }
    if (out.toString().length() > MAX_SUMMARY_CHARS
        && out.has("report")
        && out.get("report").isJsonObject()) {
      var report = out.getAsJsonObject("report");
      report.remove("missing");
      report.remove("blocked");
    }
    if (out.toString().length() > MAX_SUMMARY_CHARS) {
      out.remove("delivered");
      out.add("delivered", new JsonObject());
      out.addProperty("delivered_truncated", true);
    }
    return out;
  }

  static JsonObject operationPage(JsonObject task, int offset, int limit) {
    var out = new JsonObject();
    if (task == null) {
      out.addProperty("status", "not_found");
      return out;
    }
    JsonArray ops = array(task.get("operations"));
    int start = Math.max(0, Math.min(ops.size(), offset));
    int cap = Math.max(1, Math.min(32, limit));
    var page = new JsonArray();
    for (int i = start; i < ops.size() && page.size() < cap; i++) {
      var el = ops.get(i);
      if (el != null && el.isJsonObject()) page.add(el.getAsJsonObject().deepCopy());
    }
    out.addProperty("schema_version", 1);
    out.addProperty("task_id", string(task, "task_id"));
    out.addProperty("status", string(task, "status"));
    out.addProperty("total", ops.size());
    out.addProperty("offset", start);
    out.addProperty("limit", cap);
    out.add("operations", page);
    if (start + page.size() < ops.size()) out.addProperty("next_offset", start + page.size());
    else out.add("next_offset", com.google.gson.JsonNull.INSTANCE);
    return out;
  }

  private static JsonObject cappedObject(JsonElement el, int cap) {
    var out = new JsonObject();
    if (el == null || !el.isJsonObject()) return out;
    int added = 0;
    for (var e : el.getAsJsonObject().entrySet()) {
      if (added++ >= cap) break;
      if (e.getValue().isJsonPrimitive()) {
        out.addProperty(shortText(e.getKey(), 96), shortText(e.getValue().getAsString(), 96));
      }
    }
    return out;
  }

  private static JsonArray array(JsonElement el) {
    return el != null && el.isJsonArray() ? el.getAsJsonArray() : new JsonArray();
  }

  private static String string(JsonObject o, String key) {
    return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
  }

  private static int intValue(JsonObject o, String key) {
    return o != null
            && o.has(key)
            && o.get(key).isJsonPrimitive()
            && o.get(key).getAsJsonPrimitive().isNumber()
        ? o.get(key).getAsInt()
        : 0;
  }

  private static String shortText(String value, int max) {
    if (value == null) return "";
    String clean = value.replace('\n', ' ').replace('\r', ' ').trim();
    return clean.length() <= max ? clean : clean.substring(0, Math.max(0, max - 1)) + "…";
  }
}
