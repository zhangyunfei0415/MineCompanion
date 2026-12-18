package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

/** W7 rc4 bounded material_prep status projection and paging, with no secret/spec leakage. */
class Rc4StatusSummaryTest {
  private static JsonObject fixture() {
    var task = new JsonObject();
    task.addProperty("schema_version", 1);
    task.addProperty("task_id", "prep_abcdef0123456789");
    task.addProperty("plan_id", "plan_long_identifier_that_is_not_a_secret");
    task.addProperty("plan_hash", "0123456789abcdef0123456789abcdef");
    task.addProperty("status", "running");
    task.addProperty("generation", 3);
    task.addProperty("updated_at", "2026-12-17T01:00:00Z");
    task.addProperty("summary", "running summary");
    task.addProperty("idempotency_key", "do-not-print-this-key");
    var spec = new JsonObject();
    spec.addProperty("action", "start");
    spec.addProperty("destination", "some/huge/spec/should/not/leak/in/status");
    task.add("spec", spec);
    var delivered = new JsonObject();
    for (int i = 0; i < 20; i++) delivered.addProperty("minecraft:item_" + i + "_long_identifier", 4);
    task.add("delivered", delivered);

    var operations = new JsonArray();
    for (int i = 0; i < 520; i++) {
      var op = new JsonObject();
      op.addProperty("op_id", "op_3_" + i);
      op.addProperty("kind", i % 2 == 0 ? "fetch" : "craft");
      op.addProperty("item", "minecraft:some_very_long_registry_identifier_" + i);
      op.addProperty("count", 4);
      op.addProperty("state", i < 510 ? "verified" : i < 515 ? "sent" : "unresolved");
      op.addProperty("dispatch_count", i < 510 ? 1 : 0);
      op.addProperty("evidence", "full-evidence-not-for-summary");
      operations.add(op);
    }
    task.add("operations", operations);

    var report = new JsonObject();
    var lines = new JsonArray();
    for (int i = 0; i < 32; i++) {
      var line = new JsonObject();
      line.addProperty("item", "minecraft:item_" + i);
      line.addProperty("status", i < 20 ? "complete" : i < 22 ? "excluded" : "partial");
      line.addProperty("missing", i >= 22 ? 3 : 0);
      lines.add(line);
    }
    report.add("lines", lines);
    var missing = new JsonObject();
    for (int i = 0; i < 20; i++) missing.addProperty("minecraft:missing_" + i, 8);
    report.add("missing", missing);
    report.add("blocked", missing.deepCopy());
    task.add("report", report);
    return task;
  }

  @Test
  void defaultSummaryStaysBoundedAndDisclosesUnknownWork() {
    var text = PrepTaskSummary.summarize(fixture(), true).toString();
    assertTrue(text.length() <= PrepTaskSummary.MAX_SUMMARY_CHARS, "status length=" + text.length());
    var out = PrepTaskSummary.summarize(fixture(), true);
    assertEquals("prep_abcdef0123456789", out.get("task_id").getAsString());
    assertEquals(520, out.getAsJsonObject("operations").get("total").getAsInt());
    assertEquals(5, out.getAsJsonObject("operations").get("sent").getAsInt());
    assertEquals(5, out.getAsJsonObject("operations").get("unresolved").getAsInt());
    assertEquals(5, out.get("in_flight").getAsInt());
    assertEquals(5, out.get("unresolved").getAsInt());
    assertTrue(out.get("needs_player_review").getAsBoolean());
    assertFalse(out.get("dispatchable").getAsBoolean());
    assertEquals("observe_and_reconcile", out.get("next_action").getAsString());
    assertFalse(text.contains("do-not-print-this-key"));
    assertFalse(text.contains("some/huge/spec"));
    assertFalse(text.contains("full-evidence-not-for-summary"));
  }

  @Test
  void operationPagingIsStrictlyBoundedAndNextOffsetIsExplicit() {
    var task = fixture();
    var first = PrepTaskSummary.operationPage(task, 0, 32);
    assertEquals(520, first.get("total").getAsInt());
    assertEquals(32, first.getAsJsonArray("operations").size());
    assertEquals(32, first.get("next_offset").getAsInt());
    var last = PrepTaskSummary.operationPage(task, 508, 32);
    assertEquals(12, last.getAsJsonArray("operations").size());
    assertEquals(JsonNull.INSTANCE, last.get("next_offset"));
    var bounded = PrepTaskSummary.operationPage(task, 0, 999);
    assertEquals(32, bounded.getAsJsonArray("operations").size());
    assertEquals(32, bounded.get("limit").getAsInt());
  }
}
