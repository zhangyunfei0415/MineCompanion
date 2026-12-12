package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class Release092RegressionTest {
  private static JsonObject message(String role, String content) {
    JsonObject message = new JsonObject();
    message.addProperty("role", role);
    message.addProperty("content", content);
    return message;
  }

  private static JsonObject call(String id) {
    JsonObject call = new JsonObject();
    call.addProperty("id", id);
    call.addProperty("type", "function");
    JsonObject function = new JsonObject();
    function.addProperty("name", "observe_compact");
    function.addProperty("arguments", "{}");
    call.add("function", function);
    return call;
  }

  private static JsonObject assistant(String ... ids) {
    JsonObject message = message("assistant", "");
    JsonArray calls = new JsonArray();
    for (String id : ids) calls.add(call(id));
    message.add("tool_calls", calls);
    return message;
  }

  private static JsonObject receipt(String id) {
    JsonObject receipt = message("tool", "已核对");
    receipt.addProperty("tool_call_id", id);
    return receipt;
  }

  private static ModelContext.PreparedWire prepare(List<JsonObject> history) {
    JsonArray schemas = new JsonArray();
    schemas.add(call("declared"));
    return ModelContext.prepareFinalWire(
        new ModelContext.StableRequest(StablePromptLayout.fixedSystemMessage(true), null, history,
            message("user", "观察"), schemas, 256, 20_000, 44_000, new ReasoningVault(),
            ProviderCapabilities.resolve("CHAT", "https://api.deepseek.com", "deepseek-flash", "AUTO"),
            "task", "核对"),
        "deepseek-flash", "DEFAULT", "", "", false, false);
  }

  @Test
  void noncontiguousCannotCloseMissingReplayAndInputIsPreserved() {
    for (String role : List.of("user", "system")) {
      List<JsonObject> history = List.of(assistant("a", "b"), receipt("a"),
          message(role, "换话题"), receipt("b"));
      String original = history.toString();
      var wire = prepare(history);
      assertFalse(wire.ok());
      assertNull(wire.wireBody());
      assertEquals("REASONING_HISTORY_INCOMPLETE_UNCLOSED", wire.errorCode());
      assertEquals(List.of("b"), wire.pendingReceiptRefs());
      assertEquals(original, history.toString());
    }
  }

  @Test
  void corruptDeclarationsAreRejectedAndMissingRepliesFollowCallOrder() {
    List<JsonObject> duplicate = List.of(assistant("a", "a"), receipt("a"));
    assertFalse(ToolCallPairing.paired(duplicate));
    assertEquals("INVALID_TOOL_CALL_HISTORY", prepare(duplicate).errorCode());
    JsonObject malformed = assistant("a");
    malformed.getAsJsonArray("tool_calls").get(0).getAsJsonObject().addProperty("id", 123);
    assertEquals("INVALID_TOOL_CALL_HISTORY", prepare(List.of(malformed)).errorCode());
    var repaired = ToolCallPairing.repair(List.of(assistant("a", "b"), receipt("b")));
    assertEquals("a", repaired.messages().get(1).get("tool_call_id").getAsString());
    assertEquals("b", repaired.messages().get(2).get("tool_call_id").getAsString());
    assertTrue(repaired.messages().get(1).get("content").getAsString()
        .startsWith(ToolCallPairing.UNKNOWN_STATE));
  }

  @Test
  void snapshotReplacesDefinitionsAcrossSessionsAndContracts() {
    var snapshot = new ModelContext.StageToolSnapshot();
    var generic = snapshot.resolve("one", false, "空闲", Set::of, ToolSchemas::all, false);
    var deepSeek = snapshot.resolve("one", false, "空闲", Set::of, ToolSchemas::all, true);
    var genericAgain = snapshot.resolve("two", false, "空闲", Set::of, ToolSchemas::all, false);
    assertNotEquals(generic, deepSeek);
    assertEquals(generic, genericAgain);
  }

  @Test
  void onlyLatestVerifiedPartialReceiptUnlocksRemainingCount() {
    var pipeline = new ToolDispatchPipeline();
    var ledger = new ToolResultLedger();
    String dimension = "minecraft:overworld";
    String scope = "test-world";
    String item = "minecraft:iron_ingot";
    pipeline.reset("task", "binding", 1L);
    JsonObject order = JsonParser.parseString(
        "{\"place\":\"交付箱\",\"item\":\"minecraft:iron_ingot\",\"count\":10}").getAsJsonObject();
    assertTrue(pipeline.beforeDispatch("a", "deposit", order, 1L, dimension, "one", List.of()).shouldExecute());
    String first = ToolResultLedger.containerReceiptJson(
        true, true, false, false, 4, 10, item, "交付箱", "");
    String firstRef = ledger.record(scope, "task", "deposit", "a", first);
    assertTrue(pipeline.onSettled("a", 1L, "deposit", order, dimension, "one", first, firstRef));
    assertFalse(pipeline.onReceiptQueried(firstRef, null));
    assertTrue(pipeline.onReceiptQueried(firstRef, ledger.lookup(scope, firstRef)));
    JsonObject next = order.deepCopy();
    next.addProperty("count", 6);
    assertTrue(pipeline.beforeDispatch("b", "deposit", next, 1L, dimension, "two", List.of()).shouldExecute());
    String second = ToolResultLedger.containerReceiptJson(
        true, true, false, false, 2, 6, item, "交付箱", "");
    String secondRef = ledger.record(scope, "task", "deposit", "b", second);
    assertTrue(pipeline.onSettled("b", 1L, "deposit", next, dimension, "two", second, secondRef));
    assertFalse(pipeline.onReceiptQueried(firstRef, ledger.lookup(scope, firstRef)));
    assertFalse(pipeline.beforeDispatch("c", "deposit", next, 1L, dimension, "three", List.of()).shouldExecute());
    assertTrue(pipeline.onReceiptQueried(secondRef, ledger.lookup(scope, secondRef)));
    next.addProperty("count", 4);
    assertTrue(pipeline.beforeDispatch("d", "deposit", next, 1L, dimension, "four", List.of()).shouldExecute());
  }

  @Test
  void compactReceiptMeasuresEscapedJsonAndRetainsLedgerReference() {
    JsonObject raw = new JsonObject();
    raw.addProperty("status", "partial");
    raw.addProperty("actual", 5);
    raw.addProperty("missing", 3);
    raw.addProperty("fingerprint", "\u2028".repeat(600));
    raw.addProperty("item", "\\\"".repeat(600));
    String compact = ToolResultSummary.compact("deposit", "a", raw.toString(), "receipt-5");
    assertTrue(compact.length() <= ToolResultSummary.MAX_COMPACT_CHARS);
    var decoded = JsonParser.parseString(compact).getAsJsonObject();
    assertEquals("receipt-5", decoded.get("receipt_ref").getAsString());
    assertEquals(5, decoded.get("actual").getAsInt());
  }

  @Test
  void outputLimitRecoverySharesTheThreeAttemptBudget() throws Exception {
    var requests = new AtomicInteger();
    var boosted = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", request -> {
      int index = requests.incrementAndGet();
      var json = JsonParser.parseString(new String(request.getRequestBody().readAllBytes(),
          StandardCharsets.UTF_8)).getAsJsonObject();
      if (json.get("max_tokens").getAsInt() == 512) boosted.incrementAndGet();
      String body = index == 1 ? "{}"
          : "{\"choices\":[{\"message\":{\"content\":\"片段\"},\"finish_reason\":\"length\"}]}";
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      request.sendResponseHeaders(index == 1 ? 429 : 200, bytes.length);
      try (var out = request.getResponseBody()) {
        out.write(bytes);
      }
    });
    server.start();
    try {
      JsonObject body = new JsonObject();
      body.addProperty("max_tokens", 256);
      var replies = ModelRequest.exchange(HttpClient.newHttpClient(),
          URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
          "", body, false, null, "CHAT", false, null, null, false,
          new ModelRequest.RequestBudget(3, 5_000, System::nanoTime,
              System::currentTimeMillis, ignored -> {}, () -> 0, () -> false), 512);
      assertEquals(3, requests.get());
      assertEquals(3, replies.attempts().size());
      assertEquals(1, boosted.get());
      assertThrows(ApiWire.OutputLimitException.class,
          () -> ApiWire.parseChat(JsonParser.parseString(replies.response().body()).getAsJsonObject(), false));
    } finally {
      server.stop(0);
    }
  }
}
