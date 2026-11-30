package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class DeepSeekMultiTurnReplayTest {
  private static final String SECRET_MARKER = "SYNTH_PRIVATE_MARKER_P0_不可外泄\n第二行";

  private static JsonObject msg(String role, String content) {
    var o = new JsonObject();
    o.addProperty("role", role);
    o.addProperty("content", content);
    return o;
  }

  private static JsonObject canonical(List<JsonObject> messages, boolean withTools) {
    var body = new JsonObject();
    body.addProperty("model", "deepseek-flash");
    body.addProperty("max_tokens", 2400);
    body.addProperty("stream", false);
    var arr = new JsonArray();
    messages.forEach(arr::add);
    body.add("messages", arr);
    if (withTools) {
      var tools = new JsonArray();
      tools.add(ToolSchemas.all().get(0));
      body.add("tools", tools);
      body.addProperty("tool_choice", "auto");
    } else {
      body.add("tools", new JsonArray());
    }
    return body;
  }

  @Test
  void streamingAndBufferedMultiTurnToolRoundtripsPreserveReasoningAndIsolatePublicChannels()
      throws Exception {
    for (boolean streaming : new boolean[] {false, true}) {
      runRoundtripSequence(streaming);
    }
  }

  private void runRoundtripSequence(boolean streaming) throws Exception {
    var capturedRequests = new ArrayList<JsonObject>();
    var previews = new ArrayList<ProviderStream.Preview>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/chat/completions",
        exchange -> {
          String reqBody =
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          capturedRequests.add(JsonParser.parseString(reqBody).getAsJsonObject());
          int step = capturedRequests.size();
          if (streaming) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
              for (String frame : sseFramesForStep(step)) {
                out.write(frame.getBytes(StandardCharsets.UTF_8));
              }
            }
          } else {
            byte[] payload = bufferedJsonForStep(step).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
          }
          exchange.close();
        });
    server.start();
    try {
      URI uri =
          URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions");
      var profile =
          ProviderCapabilities.resolve(
              "CHAT", uri.toString(), "deepseek-flash", "DEEPSEEK_COMPAT");
      var vault = new ReasoningVault();
      String sessionId = "sess_" + streaming;
      var client = HttpClient.newHttpClient();
      var history = new ArrayList<JsonObject>();
      history.add(msg("system", "fixed rules"));
      history.add(msg("user", "用户A：核对铁锭"));

      // Turn 1: User A -> Assistant with interleaved 2 tool calls + verbatim reasoning
      var wire1 = ProviderWire.request(profile, canonical(history, true), vault, sessionId);
      PlanningPolicy.applyThinking(wire1, profile, "ENABLED", "high", "HIGH", false, false);
      var ex1 =
          ModelRequest.exchange(
              client, uri, "key", wire1, false, () -> {}, "CHAT", streaming, previews::add);
      var parsed1 =
          ProviderWire.parseResponse(
              profile, JsonParser.parseString(ex1.response().body()).getAsJsonObject());
      String ref1 = vault.store(sessionId, profile, 1L, parsed1.replay());
      var stored1 = parsed1.publicMessage().deepCopy();
      stored1.addProperty(ReasoningVault.TURN_REF_KEY, ref1);
      history.add(stored1);

      var toolRes1 = msg("tool", "观察完毕");
      toolRes1.addProperty("tool_call_id", "call_a");
      var toolRes2 = msg("tool", "库存8");
      toolRes2.addProperty("tool_call_id", "call_b");
      history.add(toolRes1);
      history.add(toolRes2);

      // Turn 2: Tool results -> Assistant public conclusion (0 tool calls, empty/present reasoning)
      var wire2 = ProviderWire.request(profile, canonical(history, true), vault, sessionId);
      PlanningPolicy.applyThinking(wire2, profile, "ENABLED", "high", "HIGH", false, false);
      var ex2 =
          ModelRequest.exchange(
              client, uri, "key", wire2, false, () -> {}, "CHAT", streaming, previews::add);
      var parsed2 =
          ProviderWire.parseResponse(
              profile, JsonParser.parseString(ex2.response().body()).getAsJsonObject());
      String ref2 = vault.store(sessionId, profile, 1L, parsed2.replay());
      var stored2 = parsed2.publicMessage().deepCopy();
      stored2.addProperty(ReasoningVault.TURN_REF_KEY, ref2);
      history.add(stored2);

      // Turn 3: User B continues in same tool session -> ALL previous assistant turns keep reasoning
      history.add(msg("user", "用户B：再检查一次"));
      var wire3 = ProviderWire.request(profile, canonical(history, true), vault, sessionId);
      PlanningPolicy.applyThinking(wire3, profile, "ENABLED", "high", "HIGH", false, false);
      ModelRequest.exchange(
          client, uri, "key", wire3, false, () -> {}, "CHAT", streaming, previews::add);

      assertEquals(3, capturedRequests.size());

      // Verify Request #2 has Turn 1 reasoning, raw args, IDs, order, and NO _turn_ref
      var req2Msgs = capturedRequests.get(1).getAsJsonArray("messages");
      var req2Assistant1 = req2Msgs.get(2).getAsJsonObject();
      assertEquals(SECRET_MARKER, req2Assistant1.get("reasoning_content").getAsString());
      assertFalse(req2Assistant1.has(ReasoningVault.TURN_REF_KEY));
      var calls2 = req2Assistant1.getAsJsonArray("tool_calls");
      assertEquals("call_a", calls2.get(0).getAsJsonObject().get("id").getAsString());
      assertEquals("call_b", calls2.get(1).getAsJsonObject().get("id").getAsString());
      assertEquals(
          "{ \"scope\": \"a\" }",
          calls2.get(0).getAsJsonObject().getAsJsonObject("function").get("arguments").getAsString());

      // Verify Request #3 keeps BOTH Turn 1 and Turn 2 reasoning_content across User B
      var req3Msgs = capturedRequests.get(2).getAsJsonArray("messages");
      var req3Assistant1 = req3Msgs.get(2).getAsJsonObject();
      var req3Assistant2 = req3Msgs.get(5).getAsJsonObject();
      assertEquals(SECRET_MARKER, req3Assistant1.get("reasoning_content").getAsString());
      assertEquals("", req3Assistant2.get("reasoning_content").getAsString());
      assertFalse(capturedRequests.get(2).toString().contains(ReasoningVault.TURN_REF_KEY));

      // Privacy isolation across public channels and persistent Data serialization
      assertTrue(previews.stream().noneMatch(p -> p.text().contains("SYNTH_PRIVATE_MARKER_P0")));
      assertFalse(parsed1.publicMessage().toString().contains("SYNTH_PRIVATE_MARKER_P0"));
      var timeline = new TaskTimeline.Entry();
      timeline.title = parsed1.publicMessage().get("content").getAsString();
      assertFalse(timeline.title.contains("SYNTH_PRIVATE_MARKER_P0"));
      var exported = new JsonObject();
      exported.addProperty("title", timeline.title);
      exported.add("public_msg", parsed1.publicMessage());
      assertFalse(new GsonBuilder().create().toJson(exported).contains("SYNTH_PRIVATE_MARKER_P0"));
    } finally {
      server.stop(0);
    }
  }

  private static List<String> sseFramesForStep(int step) {
    if (step == 1) {
      return List.of(
          "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"SYNTH_PRIVATE_MARKER_P0_不可外泄\\n\",\"tool_calls\":[{\"index\":0,\"id\":\"call_a\",\"type\":\"function\",\"function\":{\"name\":\"observe\",\"arguments\":\"{ \\\"scope\\\"\"}}]}}]}\n\n",
          "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"第二行\",\"content\":\"先查看现场\",\"tool_calls\":[{\"index\":1,\"id\":\"call_b\",\"type\":\"function\",\"function\":{\"name\":\"inventory_memory\",\"arguments\":\"{}\"}},{\"index\":0,\"function\":{\"arguments\":\": \\\"a\\\" }\"}}]}}]}\n\n",
          "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n",
          "data: [DONE]\n\n");
    }
    if (step == 2) {
      return List.of(
          "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"\",\"content\":\"已完成核对，共有8个铁锭\"}}]}\n\n",
          "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n",
          "data: [DONE]\n\n");
    }
    return List.of(
        "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"再次确认仍为8个\"}}]}\n\n",
        "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n",
        "data: [DONE]\n\n");
  }

  private static String bufferedJsonForStep(int step) {
    if (step == 1) {
      return "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":\"先查看现场\",\"reasoning_content\":\"SYNTH_PRIVATE_MARKER_P0_不可外泄\\n第二行\",\"tool_calls\":[{\"id\":\"call_a\",\"type\":\"function\",\"function\":{\"name\":\"observe\",\"arguments\":\"{ \\\"scope\\\": \\\"a\\\" }\"}},{\"id\":\"call_b\",\"type\":\"function\",\"function\":{\"name\":\"inventory_memory\",\"arguments\":\"{}\"}}]}}]}";
    }
    if (step == 2) {
      return "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"已完成核对，共有8个铁锭\",\"reasoning_content\":\"\"}}]}";
    }
    return "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"再次确认仍为8个\"}}]}";
  }

  @Test
  void noToolsAllowsOmittingHistoricalReasoningAndLifecycleClearsVaultProperly() {
    var profile =
        ProviderCapabilities.resolve("CHAT", "https://api.deepseek.com", "deepseek-flash", "AUTO");
    var vault = new ReasoningVault();
    String ref =
        vault.store(
            "s1",
            profile,
            1L,
            new ReasoningVault.ReplayPayload(true, "PRIVATE_NO_TOOLS", List.of()));
    var assistant = msg("assistant", "纯文本结论");
    assistant.addProperty(ReasoningVault.TURN_REF_KEY, ref);
    var history = List.of(msg("user", "问候"), assistant, msg("user", "继续"));

    var noToolsReq = ProviderWire.request(profile, canonical(history, false), vault, "s1");
    assertFalse(noToolsReq.toString().contains("PRIVATE_NO_TOOLS"));

    // Observation-only user turn inside tool session still retains replay
    var obsHistory = List.of(msg("user", "任务"), assistant, msg("user", "当前真实游戏状态：ok"));
    var withToolsReq = ProviderWire.request(profile, canonical(obsHistory, true), vault, "s1");
    assertTrue(withToolsReq.toString().contains("PRIVATE_NO_TOOLS"));

    // Clear session releases vault (new task / stop / model switch / world switch)
    vault.clearSession("s1");
    assertEquals(0, vault.size());
  }

  @Test
  void b1ThinkingModeRequiresReasoningOnToolCallsWithZeroExecutorCallsWhenMissing() {
    var official =
        ProviderCapabilities.resolve("CHAT", "https://api.deepseek.com", "deepseek-flash", "AUTO");
    var bodyWithTools = canonical(List.of(msg("user", "取铁锭")), true);
    var toolCallReplyMissingReasoning =
        JsonParser.parseString(
                "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"observe\",\"arguments\":\"{}\"}}]}}]}")
            .getAsJsonObject();
    var toolCallReplyEmptyReasoning =
        JsonParser.parseString(
                "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":\"\",\"reasoning_content\":\"\",\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"observe\",\"arguments\":\"{}\"}}]}}]}")
            .getAsJsonObject();

    // Case 1: Explicit ENABLED + missing reasoning_content -> rejected BEFORE executor runs (0 calls!)
    var enabledBody = bodyWithTools.deepCopy();
    var enabledContract =
        PlanningPolicy.applyThinking(enabledBody, official, "ENABLED", "high", "HIGH", false, false);
    assertTrue(enabledContract.requireReasoningOnToolReply());
    var executorCalls = new java.util.concurrent.atomic.AtomicInteger();
    assertThrows(
        IllegalArgumentException.class,
        () -> {
          var parsed = ProviderWire.parseResponse(official, toolCallReplyMissingReasoning, enabledContract);
          executorCalls.incrementAndGet();
        });
    assertEquals(0, executorCalls.get(), "Game executor must be called 0 times when reasoning_content is missing");

    // Case 2: Explicit ENABLED + legal empty string "" -> accepted, executor runs once, replayed as ""
    var vault = new ReasoningVault();
    var parsedEmpty = ProviderWire.parseResponse(official, toolCallReplyEmptyReasoning, enabledContract);
    String ref = vault.store("s1", official, 1L, parsedEmpty.replay(), enabledContract.requireReasoningOnToolReply());
    executorCalls.incrementAndGet();
    assertEquals(1, executorCalls.get());
    var stored = parsedEmpty.publicMessage().deepCopy();
    stored.addProperty(ReasoningVault.TURN_REF_KEY, ref);
    var res = msg("tool", "ok");
    res.addProperty("tool_call_id", "c1");
    var nextReq =
        ProviderWire.request(
            official,
            canonical(List.of(msg("user", "取铁锭"), stored, res), true),
            vault,
            "s1");
    assertEquals(
        "",
        nextReq.getAsJsonArray("messages").get(1).getAsJsonObject().get("reasoning_content").getAsString());

    // Case 3: Explicit DISABLED -> omits reasoning requirement
    var disabledBody = bodyWithTools.deepCopy();
    var disabledContract =
        PlanningPolicy.applyThinking(disabledBody, official, "DISABLED", "", "MEDIUM", false, false);
    assertFalse(disabledContract.requireReasoningOnToolReply());
    var parsedDisabled = ProviderWire.parseResponse(official, toolCallReplyMissingReasoning, disabledContract);
    String refDisabled = vault.store("s2", official, 1L, parsedDisabled.replay(), disabledContract.requireReasoningOnToolReply());
    var storedDisabled = parsedDisabled.publicMessage().deepCopy();
    storedDisabled.addProperty(ReasoningVault.TURN_REF_KEY, refDisabled);
    var nextHistory = new JsonArray();
    nextHistory.add(storedDisabled);
    nextHistory.add(res);
    assertEquals(
        ReasoningVault.IntegrityStatus.OK,
        vault.verifyHistory("s2", official, nextHistory, true).status());

    // Case 4: Provider default (DEFAULT, legacyNative=false) -> allows omitted reasoning_content
    var defaultBody = bodyWithTools.deepCopy();
    var defaultContract =
        PlanningPolicy.applyThinking(defaultBody, official, "DEFAULT", "", "MEDIUM", false, false);
    assertFalse(defaultContract.requireReasoningOnToolReply());
    assertDoesNotThrow(
        () -> ProviderWire.parseResponse(official, toolCallReplyMissingReasoning, defaultContract));

    // Vault defense-in-depth: an entry marked reasoningRequired without reasoningPresent is rejected
    var tamperedVault = new ReasoningVault();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            tamperedVault.store(
                "s3",
                official,
                1L,
                new ReasoningVault.ReplayPayload(false, null, List.of()),
                true));
  }

  @Test
  void b3FinalWireHardBudgetBlocksHugeRawWhitespaceAndRebuildOverflowWithZeroHttpRequests()
      throws Exception {
    var httpHits = new java.util.concurrent.atomic.AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/chat/completions",
        exchange -> {
          httpHits.incrementAndGet();
          byte[] out = "{}".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, out.length);
          exchange.getResponseBody().write(out);
          exchange.close();
        });
    server.start();
    try {
      var profile =
          ProviderCapabilities.resolve(
              "CHAT",
              "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions",
              "deepseek-flash",
              "DEEPSEEK_COMPAT");
      var vault = new ReasoningVault();
      // Response has tiny normalized arguments "{}" (2 chars) but 12,000 whitespace raw arguments
      String hugeWhitespaceArgs = " ".repeat(12000) + "{}";
      var rawReply =
          JsonParser.parseString(
                  "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":\"\",\"reasoning_content\":\"ok\",\"tool_calls\":[{\"id\":\"call_ws\",\"type\":\"function\",\"function\":{\"name\":\"observe\",\"arguments\":\""
                      + hugeWhitespaceArgs
                      + "\"}}]}}]}")
              .getAsJsonObject();
      var parsed = ProviderWire.parseResponse(profile, rawReply);
      String ref = vault.store("s_ws", profile, 1L, parsed.replay(), true);
      var assistantTurn = parsed.publicMessage().deepCopy();
      assistantTurn.addProperty(ReasoningVault.TURN_REF_KEY, ref);

      // Next turn: final wire after restoring raw whitespace exceeds hardBudgetChars=6000 -> 0 HTTP!
      var req =
          new ModelContext.StableRequest(
              msg("system", "fixed"),
              msg("user", "facts"),
              List.of(assistantTurn),
              msg("user", "scene"),
              new JsonArray(),
              100,
              4000,
              6000,
              vault,
              profile,
              "s_ws",
              "交付8铁锭");
      var prepared =
          ModelContext.prepareFinalDeepSeekWire(
              req, "deepseek-flash", "ENABLED", "high", "HIGH", false);
      assertFalse(prepared.ok());
      assertEquals("CONTEXT_OVER_BUDGET", prepared.errorCode());
      assertTrue(prepared.finalEstimate().total() > 6000);
      assertEquals(0, httpHits.get(), "Over-budget final wire must issue 0 HTTP requests");

      // Rebuild path when rebuilt checkpoint + latestScene + tools still exceeds hardBudgetChars -> 0 HTTP!
      var missingVault = new ReasoningVault();
      var closedAssistant = msg("assistant", "step");
      closedAssistant.addProperty(ReasoningVault.TURN_REF_KEY, "missing_ref");
      var rebuildReq =
          new ModelContext.StableRequest(
              msg("system", "fixed"),
              msg("user", "facts"),
              List.of(closedAssistant),
              msg("user", "scene_" + "z".repeat(4000)),
              ToolSchemas.all().get(0).isJsonObject()
                  ? jsonArrayOf(ToolSchemas.all().get(0))
                  : new JsonArray(),
              200,
              1000,
              1500,
              missingVault,
              profile,
              "s_rebuild",
              "交付8铁锭");
      var rebuiltOver =
          ModelContext.prepareFinalDeepSeekWire(
              rebuildReq, "deepseek-flash", "ENABLED", "high", "HIGH", false);
      assertFalse(rebuiltOver.ok());
      assertEquals("CONTEXT_OVER_BUDGET", rebuiltOver.errorCode());
      assertEquals(0, httpHits.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void r2BindingKeySeparatesPortAndPathAndLegacyRequestStripsStaleReasoning() {
    var p1 =
        ProviderCapabilities.resolve(
            "CHAT", "https://proxy.example.com:8443/v1", "deepseek-flash", "DEEPSEEK_COMPAT");
    var p2 =
        ProviderCapabilities.resolve(
            "CHAT", "https://proxy.example.com:9443/v2", "deepseek-flash", "DEEPSEEK_COMPAT");
    assertNotEquals(p1.bindingKey(), p2.bindingKey());

    var c = canonical(List.of(msg("user", "hi")), true);
    var staleAssistant = msg("assistant", "step");
    staleAssistant.addProperty("reasoning_content", "STALE_LEAK");
    c.getAsJsonArray("messages").add(staleAssistant);
    var legacyReq = ProviderWire.request("CHAT", c);
    assertFalse(legacyReq.toString().contains("STALE_LEAK"));
  }

  @Test
  void b1ReverseEdgeFinalTextReplyWithoutToolCallsIsAllowedUnderExplicitThinking() {
    var official =
        ProviderCapabilities.resolve("CHAT", "https://api.deepseek.com", "deepseek-flash", "AUTO");
    var bodyWithTools = canonical(List.of(msg("user", "汇报进度")), true);
    var contract =
        PlanningPolicy.applyThinking(bodyWithTools, official, "ENABLED", "high", "HIGH", false, false);
    assertTrue(contract.requireReasoningOnToolReply());

    var finalTextOnlyReply =
        JsonParser.parseString(
                "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"已完成全部核对\"}}]}")
            .getAsJsonObject();
    var parsed = ProviderWire.parseResponse(official, finalTextOnlyReply, contract);
    assertEquals("已完成全部核对", parsed.publicMessage().get("content").getAsString());

    boolean hasTools =
        parsed.publicMessage().has("tool_calls")
            && parsed.publicMessage().get("tool_calls").isJsonArray()
            && !parsed.publicMessage().getAsJsonArray("tool_calls").isEmpty();
    assertFalse(hasTools);
    var vault = new ReasoningVault();
    String ref =
        vault.store(
            "s_text",
            official,
            1L,
            parsed.replay(),
            hasTools && contract.requireReasoningOnToolReply());
    assertNotNull(ref);
  }

  @Test
  void b3DispatchGateSendsInBudgetNormalAndRebuildOnceAndBlocksEscapedAndRebuildOverflowWithZeroHttp()
      throws Exception {
    var httpHits = new java.util.concurrent.atomic.AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/chat/completions",
        exchange -> {
          httpHits.incrementAndGet();
          byte[] out =
              "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, out.length);
          exchange.getResponseBody().write(out);
          exchange.close();
        });
    server.start();
    try {
      URI uri =
          URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions");
      var profile =
          ProviderCapabilities.resolve(
              "CHAT", uri.toString(), "deepseek-flash", "DEEPSEEK_COMPAT");
      var client = HttpClient.newHttpClient();
      ModelContext.WireSender realSender =
          (wire, strict) ->
              ModelRequest.exchange(
                  client, uri, "fixture-key", wire, false, () -> {}, "CHAT", false, p -> {}, a -> {}, strict);

      // Control 1: normal in-budget request sends 1 real HTTP request
      var normalControl =
          new ModelContext.StableRequest(
              msg("system", "fixed"),
              msg("user", "facts"),
              List.of(msg("user", "hi")),
              msg("user", "scene"),
              new JsonArray(),
              100,
              5000,
              8000,
              new ReasoningVault(),
              profile,
              "s_ok",
              "目标");
      var okDispatch =
          ModelContext.dispatchPreparedDeepSeek(
              normalControl, "deepseek-flash", "DISABLED", "", "MEDIUM", false, realSender);
      assertTrue(okDispatch.prepared().ok());
      assertEquals(1, httpHits.get());

      // Case 2: JSON-escaped newlines/backslashes in reasoning_content: raw chars < hardBudget, escaped JSON > hardBudget -> HTTP 0!
      String rawEscaped = "\\\n\"".repeat(900); // 2,700 raw chars -> ~5,400 escaped JSON chars
      var escapeVault = new ReasoningVault();
      String escRef =
          escapeVault.store(
              "s_esc",
              profile,
              1L,
              new ReasoningVault.ReplayPayload(true, rawEscaped, List.of()),
              true);
      var escAssistant = msg("assistant", "ok");
      escAssistant.addProperty(ReasoningVault.TURN_REF_KEY, escRef);
      int rawBoundEstimate = 4000; // Greater than 2,700 raw chars, smaller than actual escaped final JSON (> 5,600)!
      var escapedOverReq =
          new ModelContext.StableRequest(
              msg("system", "fixed"),
              msg("user", "facts"),
              List.of(escAssistant),
              msg("user", "scene"),
              new JsonArray(),
              50,
              3000,
              rawBoundEstimate,
              escapeVault,
              profile,
              "s_esc",
              "目标");
      var escDispatch =
          ModelContext.dispatchPreparedDeepSeek(
              escapedOverReq, "deepseek-flash", "ENABLED", "high", "HIGH", false, realSender);
      assertFalse(escDispatch.prepared().ok());
      assertEquals("CONTEXT_OVER_BUDGET", escDispatch.prepared().errorCode());
      assertEquals(1, httpHits.get(), "Escaped-char overflow must not send HTTP request");

      // Case 3: Genuine post-build rebuild overflow: initial buildStable PASSES, then verifyHistory triggers rebuild, checkpoint pushes rebuilt OVER hardBudget -> HTTP 0!
      var ledger = new ToolResultLedger();
      String rcp =
          ledger.record(
              "world_x",
              "s_reb_over",
              "run_order",
              "c1",
              "{\"status\":\"partial\",\"actual\":5,\"missing\":3}");
      var closedA = msg("assistant", "");
      var tc = new JsonObject();
      tc.addProperty("id", "c1");
      tc.addProperty("type", "function");
      var calls = new JsonArray();
      calls.add(tc);
      closedA.add("tool_calls", calls);
      closedA.addProperty(ReasoningVault.TURN_REF_KEY, "missing_turn_ref");
      var closedR = msg("tool", "{\"receipt_ref\":\"" + rcp + "\"}");
      closedR.addProperty("tool_call_id", "c1");

      var tools = jsonArrayOf(ToolSchemas.all().get(0));
      var baseWithoutCheckpoint =
          ModelContext.buildStable(
              new ModelContext.StableRequest(
                  msg("system", "fixed"),
                  msg("user", "facts"),
                  List.of(closedA, closedR),
                  msg("user", "scene"),
                  tools,
                  50,
                  5000,
                  5000,
                  new ReasoningVault(),
                  profile,
                  "s_reb_over",
                  "交付8铁锭",
                  ledger,
                  "world_x",
                  "plan_advisory"));
      assertTrue(baseWithoutCheckpoint.ok());
      int preRebuildTotal = baseWithoutCheckpoint.estimate().total();
      // Set hardBudget just 30 chars above initial estimate: initial buildStable passes, rebuilt checkpoint pushes it over!
      var genuineRebuildOver =
          new ModelContext.StableRequest(
              msg("system", "fixed"),
              msg("user", "facts"),
              List.of(closedA, closedR),
              msg("user", "scene"),
              tools,
              50,
              preRebuildTotal + 30,
              preRebuildTotal + 30,
              new ReasoningVault(),
              profile,
              "s_reb_over",
              "交付8铁锭",
              ledger,
              "world_x",
              "plan_advisory");
      var rebuildOverDispatch =
          ModelContext.dispatchPreparedDeepSeek(
              genuineRebuildOver, "deepseek-flash", "ENABLED", "high", "HIGH", false, realSender);
      assertFalse(rebuildOverDispatch.prepared().ok());
      assertTrue(rebuildOverDispatch.prepared().rebuiltCheckpoint());
      assertEquals("CONTEXT_OVER_BUDGET", rebuildOverDispatch.prepared().errorCode());
      assertEquals(1, httpHits.get(), "Post-rebuild overflow must send 0 HTTP requests");

      // Control 2: Rebuild within hardBudget succeeds and sends 1 real HTTP request
      var rebuildInBudget =
          new ModelContext.StableRequest(
              msg("system", "fixed"),
              msg("user", "facts"),
              List.of(closedA, closedR),
              msg("user", "scene"),
              tools,
              50,
              10000,
              12000,
              new ReasoningVault(),
              profile,
              "s_reb_over",
              "交付8铁锭",
              ledger,
              "world_x",
              "plan_advisory");
      var rebuildOkDispatch =
          ModelContext.dispatchPreparedDeepSeek(
              rebuildInBudget, "deepseek-flash", "ENABLED", "high", "HIGH", false, realSender);
      assertTrue(rebuildOkDispatch.prepared().ok());
      assertTrue(rebuildOkDispatch.prepared().rebuiltCheckpoint());
      assertEquals(2, httpHits.get(), "In-budget rebuild control must send 1 real HTTP request");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void b3StreamingAndNonEmptyToolReplayHardBudgetBlocksActualHttpPostWhenStreamOrEscapesCrossLimit()
      throws Exception {
    var httpHits = new java.util.concurrent.atomic.AtomicInteger();
    var capturedPosts = new ArrayList<String>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/chat/completions",
        exchange -> {
          httpHits.incrementAndGet();
          String reqBody =
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          capturedPosts.add(reqBody);
          JsonObject parsed = JsonParser.parseString(reqBody).getAsJsonObject();
          boolean isStream = parsed.has("stream") && parsed.get("stream").getAsBoolean();
          if (isStream) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
              out.write(
                  ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"}}]}\n\n"
                          + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                          + "data: [DONE]\n\n")
                      .getBytes(StandardCharsets.UTF_8));
            }
          } else {
            byte[] out =
                "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
          }
          exchange.close();
        });
    server.start();
    try {
      URI uri =
          URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions");
      var profile =
          ProviderCapabilities.resolve(
              "CHAT", uri.toString(), "deepseek-flash", "DEEPSEEK_COMPAT");
      var client = HttpClient.newHttpClient();
      var tools = jsonArrayOf(ToolSchemas.all().get(0));

      // Non-empty tools + closed tool-call turn with escaped reasoning_content actually replayed
      String escapedReasoning = "\\\n\"".repeat(700); // 2,100 raw chars -> ~4,200 escaped JSON chars
      var vault = new ReasoningVault();
      String ref =
          vault.store(
              "s_stream_b3",
              profile,
              1L,
              new ReasoningVault.ReplayPayload(true, escapedReasoning, List.of()),
              true);
      var a = msg("assistant", "");
      var tc = new JsonObject();
      tc.addProperty("id", "c_tool_1");
      tc.addProperty("type", "function");
      var fn = new JsonObject();
      fn.addProperty("name", "observe");
      fn.addProperty("arguments", "{}");
      tc.add("function", fn);
      var calls = new JsonArray();
      calls.add(tc);
      a.add("tool_calls", calls);
      a.addProperty(ReasoningVault.TURN_REF_KEY, ref);
      var r = msg("tool", "ok");
      r.addProperty("tool_call_id", "c_tool_1");

      var probeNonStream =
          ModelContext.prepareFinalDeepSeekWire(
              new ModelContext.StableRequest(
                  msg("system", "fixed"),
                  msg("user", "facts"),
                  List.of(a, r),
                  msg("user", "scene"),
                  tools,
                  50,
                  50000,
                  50000,
                  vault,
                  profile,
                  "s_stream_b3",
                  "目标"),
              "deepseek-flash",
              "ENABLED",
              "high",
              "HIGH",
              false,
              false);
      var probeStream =
          ModelContext.prepareFinalDeepSeekWire(
              new ModelContext.StableRequest(
                  msg("system", "fixed"),
                  msg("user", "facts"),
                  List.of(a, r),
                  msg("user", "scene"),
                  tools,
                  50,
                  50000,
                  50000,
                  vault,
                  profile,
                  "s_stream_b3",
                  "目标"),
              "deepseek-flash",
              "ENABLED",
              "high",
              "HIGH",
              false,
              true);
      assertTrue(probeNonStream.ok() && probeStream.ok());
      int nonStreamTotal = probeNonStream.finalEstimate().total();
      int streamTotal = probeStream.finalEstimate().total();
      assertTrue(streamTotal > nonStreamTotal, "Streaming body must carry extra stream/stream_options bytes");
      assertTrue(probeStream.wireBody().getAsJsonArray("messages").get(2).getAsJsonObject().has("reasoning_content"));

      ModelContext.WireSender streamSender =
          (wire, strict) ->
              ModelRequest.exchange(
                  client, uri, "fixture-key", wire, false, () -> {}, "CHAT", true, p -> {}, a2 -> {}, strict);
      ModelContext.WireSender nonStreamSender =
          (wire, strict) ->
              ModelRequest.exchange(
                  client, uri, "fixture-key", wire, false, () -> {}, "CHAT", false, p -> {}, a2 -> {}, strict);

      // Case 1: hardBudget == nonStreamTotal -> streaming is blocked (0 HTTP), non-streaming sends 1 HTTP
      var edgeReq =
          new ModelContext.StableRequest(
              msg("system", "fixed"),
              msg("user", "facts"),
              List.of(a, r),
              msg("user", "scene"),
              tools,
              50,
              nonStreamTotal,
              nonStreamTotal,
              vault,
              profile,
              "s_stream_b3",
              "目标");
      var blockedStream =
          ModelContext.dispatchPreparedDeepSeek(
              edgeReq, "deepseek-flash", "ENABLED", "high", "HIGH", false, true, streamSender);
      assertFalse(blockedStream.prepared().ok());
      assertEquals("CONTEXT_OVER_BUDGET", blockedStream.prepared().errorCode());
      assertEquals(0, httpHits.get(), "Streaming edge overflow must send 0 HTTP requests");

      var allowedNonStream =
          ModelContext.dispatchPreparedDeepSeek(
              edgeReq, "deepseek-flash", "ENABLED", "high", "HIGH", false, false, nonStreamSender);
      assertTrue(allowedNonStream.prepared().ok());
      assertEquals(1, httpHits.get());

      // Case 2: hardBudget == streamTotal -> streaming succeeds (1 HTTP) and actual HTTP POST body has stream_options + reasoning_content
      var streamOkReq =
          new ModelContext.StableRequest(
              msg("system", "fixed"),
              msg("user", "facts"),
              List.of(a, r),
              msg("user", "scene"),
              tools,
              50,
              streamTotal,
              streamTotal,
              vault,
              profile,
              "s_stream_b3",
              "目标");
      var allowedStream =
          ModelContext.dispatchPreparedDeepSeek(
              streamOkReq, "deepseek-flash", "ENABLED", "high", "HIGH", false, true, streamSender);
      assertTrue(allowedStream.prepared().ok());
      assertEquals(2, httpHits.get());
      assertTrue(capturedPosts.get(1).contains("include_usage"));
      assertTrue(capturedPosts.get(1).contains("reasoning_content"));
      assertEquals(
          capturedPosts.get(1).length() + 50 * ModelContext.CHARS_PER_OUTPUT_TOKEN,
          streamTotal,
          "Estimated streaming final total must exactly match actual POST body length + output reserve");

      // Case 3: hardBudget between raw char count and actual escaped non-stream total -> 0 HTTP!
      int betweenRawAndEscaped = nonStreamTotal - 500;
      var escapedOverflowReq =
          new ModelContext.StableRequest(
              msg("system", "fixed"),
              msg("user", "facts"),
              List.of(a, r),
              msg("user", "scene"),
              tools,
              50,
              betweenRawAndEscaped,
              betweenRawAndEscaped,
              vault,
              profile,
              "s_stream_b3",
              "目标");
      var blockedEscaped =
          ModelContext.dispatchPreparedDeepSeek(
              escapedOverflowReq, "deepseek-flash", "ENABLED", "high", "HIGH", false, true, streamSender);
      assertFalse(blockedEscaped.prepared().ok());
      assertEquals("CONTEXT_OVER_BUDGET", blockedEscaped.prepared().errorCode());
      assertEquals(2, httpHits.get(), "Actual replayed escaped overflow must send 0 HTTP requests");
    } finally {
      server.stop(0);
    }
  }

  private static JsonArray jsonArrayOf(JsonElement el) {
    var a = new JsonArray();
    a.add(el);
    return a;
  }
}
