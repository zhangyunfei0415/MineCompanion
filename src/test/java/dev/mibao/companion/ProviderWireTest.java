package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ProviderWireTest {
  private JsonObject json(String text) {
    return JsonParser.parseString(text).getAsJsonObject();
  }

  private JsonObject message(String role, String text) {
    var m = new JsonObject();
    m.addProperty("role", role);
    m.addProperty("content", text);
    return m;
  }

  private JsonObject body() {
    var c = new JsonObject();
    c.addProperty("model", "test-model");
    c.addProperty("max_tokens", 1000);
    c.add("tools", ToolSchemas.all());
    var messages = new JsonArray();
    messages.add(message("system", "rules"));
    messages.add(message("user", "查铁锭"));
    c.add("messages", messages);
    return c;
  }

  private JsonObject result(String id) {
    var m = message("tool", "库存32");
    m.addProperty("tool_call_id", id);
    return m;
  }

  @Test
  void responsesKeepsEncryptedReasoningAndOriginalCallsThroughToolRoundtrip() {
    var raw =
        json(
            "{\"status\":\"completed\",\"output\":[{\"type\":\"reasoning\",\"id\":\"rs1\",\"encrypted_content\":\"opaque\",\"summary\":[]},{\"type\":\"function_call\",\"id\":\"fc1\",\"call_id\":\"call1\",\"name\":\"observe\",\"arguments\":\"{}\"}]}");
    var msg = ProviderWire.response("RESPONSES", raw);
    assertEquals(
        "call1", msg.getAsJsonArray("tool_calls").get(0).getAsJsonObject().get("id").getAsString());
    var c = body();
    c.getAsJsonArray("messages").add(msg);
    c.getAsJsonArray("messages").add(result("call1"));
    var request = ProviderWire.request("RESPONSES", c);
    assertFalse(request.get("store").getAsBoolean());
    assertFalse(request.has("messages"));
    assertTrue(request.get("input").toString().contains("encrypted_content"));
    assertTrue(request.get("input").toString().contains("function_call_output"));
    assertFalse(
        request.getAsJsonArray("tools").get(0).getAsJsonObject().get("strict").getAsBoolean());
    assertEquals(raw.getAsJsonArray("output").get(0), request.getAsJsonArray("input").get(2));
  }

  @Test
  void anthropicGroupsParallelToolResultsImmediatelyAfterSignedAssistant() {
    var raw =
        json(
            "{\"stop_reason\":\"tool_use\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"opaque\",\"signature\":\"signed\"},{\"type\":\"tool_use\",\"id\":\"a\",\"name\":\"observe\",\"input\":{}},{\"type\":\"tool_use\",\"id\":\"b\",\"name\":\"recipe_status\",\"input\":{}}]}");
    var c = body();
    c.getAsJsonArray("messages").add(ProviderWire.response("ANTHROPIC", raw));
    c.getAsJsonArray("messages").add(result("a"));
    c.getAsJsonArray("messages").add(result("b"));
    c.getAsJsonArray("messages").add(message("user", "fresh observation"));
    var r = ProviderWire.request("ANTHROPIC", c);
    var ms = r.getAsJsonArray("messages");
    assertEquals(3, ms.size());
    assertEquals(raw.get("content"), ms.get(1).getAsJsonObject().get("content"));
    var blocks = ms.get(2).getAsJsonObject().getAsJsonArray("content");
    assertEquals("a", blocks.get(0).getAsJsonObject().get("tool_use_id").getAsString());
    assertEquals("b", blocks.get(1).getAsJsonObject().get("tool_use_id").getAsString());
    assertEquals("text", blocks.get(2).getAsJsonObject().get("type").getAsString());
    assertTrue(r.toString().contains("input_schema"));
  }

  @Test
  void geminiPreservesThoughtSignatureAndMatchesFunctionsWithoutInventingNativeIds() {
    var raw =
        json(
            "{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"role\":\"model\",\"parts\":[{\"thought\":true,\"text\":\"not"
                + " public\"},{\"functionCall\":{\"name\":\"observe\",\"args\":{}},\"thoughtSignature\":\"signed-by-provider\"}]}}]}");
    var msg = ProviderWire.response("GEMINI", raw);
    assertEquals("", msg.get("content").getAsString());
    String id = msg.getAsJsonArray("tool_calls").get(0).getAsJsonObject().get("id").getAsString();
    var c = body();
    c.getAsJsonArray("messages").add(msg);
    c.getAsJsonArray("messages").add(result(id));
    var r = ProviderWire.request("GEMINI", c);
    var contents = r.getAsJsonArray("contents");
    assertEquals(
        raw.getAsJsonArray("candidates").get(0).getAsJsonObject().get("content"), contents.get(1));
    var response =
        contents
            .get(2)
            .getAsJsonObject()
            .getAsJsonArray("parts")
            .get(0)
            .getAsJsonObject()
            .getAsJsonObject("functionResponse");
    assertEquals("observe", response.get("name").getAsString());
    assertFalse(response.has("id"));
  }

  @Test
  void nativeGeminiCallIdsRoundtripAndPublicTextExcludesThoughts() {
    var raw =
        json(
            "{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"id\":\"native1\",\"name\":\"observe\",\"args\":{}}}]}}]}");
    var c = body();
    c.getAsJsonArray("messages").add(ProviderWire.response("GEMINI", raw));
    c.getAsJsonArray("messages").add(result("native1"));
    assertTrue(ProviderWire.request("GEMINI", c).toString().contains("\"id\":\"native1\""));
  }

  @Test
  void truncatedAndUnknownOrDuplicateCallsNeverBecomeExecutable() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ProviderWire.response("RESPONSES", json("{\"status\":\"incomplete\",\"output\":[]}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ProviderWire.response(
                "ANTHROPIC", json("{\"stop_reason\":\"max_tokens\",\"content\":[]}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ProviderWire.response(
                "GEMINI", json("{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\"}]}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ProviderWire.response(
                "RESPONSES",
                json(
                    "{\"status\":\"completed\",\"output\":[{\"type\":\"function_call\",\"call_id\":\"x\",\"name\":\"exec_shell\",\"arguments\":\"{}\"}]}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ProviderWire.response(
                "ANTHROPIC",
                json(
                    "{\"stop_reason\":\"tool_use\",\"content\":[{\"type\":\"tool_use\",\"id\":\"x\",\"name\":\"observe\",\"input\":{}},{\"type\":\"tool_use\",\"id\":\"x\",\"name\":\"observe\",\"input\":{}}]}")));
  }

  @Test
  void nativeImagesConvertAndOneTextFallbackKeepsToolsAndObservation() {
    for (String p : ProviderWire.PROTOCOLS) {
      var c = body();
      var image =
          json(
              "{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"inventory32\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,aGVsbG8=\"}}]}");
      c.getAsJsonArray("messages").add(image);
      var r = ProviderWire.request(p, c);
      assertTrue(r.toString().contains("aGVsbG8="));
      var noImage = ProviderWire.textOnly(r);
      assertFalse(noImage.toString().contains("aGVsbG8="));
      assertTrue(noImage.toString().contains("inventory32"));
      assertEquals(r.get("tools"), noImage.get("tools"));
    }
  }

  @Test
  void endpointsAndAuthAreDistinctAndKeepSecretsOutOfUrls() {
    assertEquals(
        "https://api.openai.com/v1/responses",
        ProviderWire.endpoint("https://api.openai.com/v1", "m", "RESPONSES").toString());
    assertEquals(
        "https://api.anthropic.com/v1/messages",
        ProviderWire.endpoint("https://api.anthropic.com", "m", "ANTHROPIC").toString());
    assertEquals(
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-test:generateContent",
        ProviderWire.endpoint("https://generativelanguage.googleapis.com", "gemini-test", "GEMINI")
            .toString());
    assertEquals("secret", ProviderWire.headers("GEMINI", "secret").get("x-goog-api-key"));
    assertFalse(ProviderWire.headers("ANTHROPIC", "secret").containsKey("Authorization"));
    assertThrows(
        IllegalArgumentException.class,
        () -> ProviderWire.endpoint("http://remote.example", "m", "RESPONSES"));
    assertThrows(
        IllegalArgumentException.class,
        () -> ProviderWire.endpoint("https://host/v1/messages", "m", "RESPONSES"));
  }

  @Test
  void deepSeekCapabilitiesRequireExactHttpsHostOrExplicitProfileAndNeverTrustModelName() {
    var official =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.deepseek.com/v1", "deepseek-flash", "AUTO");
    assertEquals(ProviderCapabilities.Kind.DEEPSEEK_OFFICIAL, official.kind());
    assertTrue(official.deepSeekChat());
    assertTrue(official.supportsExplicitThinking());
    assertTrue(official.replayReasoningInTools());

    var relaySameName =
        ProviderCapabilities.resolve(
            "CHAT", "https://relay.example.com/v1", "deepseek-flash", "AUTO");
    assertEquals(ProviderCapabilities.Kind.GENERIC_CHAT, relaySameName.kind());
    assertFalse(relaySameName.deepSeekChat());

    var spoofedHost =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.deepseek.com.evil.example/v1", "deepseek-flash", "AUTO");
    assertEquals(ProviderCapabilities.Kind.GENERIC_CHAT, spoofedHost.kind());

    var insecureScheme =
        ProviderCapabilities.resolve("CHAT", "http://api.deepseek.com/v1", "deepseek-flash", "AUTO");
    assertEquals(ProviderCapabilities.Kind.GENERIC_CHAT, insecureScheme.kind());

    var nativeOnDeepSeekHost =
        ProviderCapabilities.resolve(
            "RESPONSES", "https://api.deepseek.com/v1", "deepseek-flash", "AUTO");
    assertEquals(ProviderCapabilities.Kind.RESPONSES, nativeOnDeepSeekHost.kind());
    assertFalse(nativeOnDeepSeekHost.deepSeekChat());

    var compat =
        ProviderCapabilities.resolve(
            "CHAT", "https://relay.example.com/v1", "deepseek-flash", "DEEPSEEK_COMPAT");
    assertEquals(ProviderCapabilities.Kind.DEEPSEEK_COMPAT, compat.kind());
    assertTrue(compat.supportsExplicitThinking());

    var legacyReasoner =
        ProviderCapabilities.resolve(
            "CHAT", "https://relay.example.com/v1", "deepseek-reasoner", "DEEPSEEK_LEGACY_REASONER");
    assertTrue(legacyReasoner.replayReasoningInTools());
    assertFalse(legacyReasoner.supportsExplicitThinking());
  }

  @Test
  void crossProtocolAndCrossModelSerializationNeverLeaksForeignPrivateFields() {
    var deepSeek =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.deepseek.com", "deepseek-flash", "AUTO");
    var vault = new ReasoningVault();
    String ref =
        vault.store(
            "s1",
            deepSeek,
            1L,
            new ReasoningVault.ReplayPayload(true, "PRIVATE_DEEPSEEK_THOUGHT", List.of()));

    var c = body();
    var foreign = message("assistant", "step");
    foreign.addProperty(ReasoningVault.TURN_REF_KEY, ref);
    foreign.addProperty("reasoning_content", "STALE_REASONING");
    foreign.add("_native_blocks", new JsonArray());
    c.getAsJsonArray("messages").add(foreign);

    var generic =
        ProviderCapabilities.resolve(
            "CHAT", "https://relay.example.com/v1", "gpt-4o-mini", "GENERIC");
    var genericReq = ProviderWire.request(generic, c, vault, "s1");
    assertFalse(genericReq.toString().contains("PRIVATE_DEEPSEEK_THOUGHT"));
    assertFalse(genericReq.toString().contains("STALE_REASONING"));
    assertFalse(genericReq.toString().contains(ReasoningVault.TURN_REF_KEY));
    assertFalse(genericReq.toString().contains("_native_blocks"));

    var anthropic =
        ProviderCapabilities.resolve(
            "ANTHROPIC", "https://api.anthropic.com", "claude", "AUTO");
    var anthropicReq = ProviderWire.request(anthropic, c, vault, "s1");
    assertFalse(anthropicReq.toString().contains("PRIVATE_DEEPSEEK_THOUGHT"));
    assertFalse(anthropicReq.toString().contains(ReasoningVault.TURN_REF_KEY));
  }

  @Test
  void missingReasoningReplayRefusesBrokenHistoryAndBuildsSemanticCheckpoint() {
    var deepSeek =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.deepseek.com", "deepseek-flash", "AUTO");
    var vault = new ReasoningVault();
    var msgs = new JsonArray();
    var assistant = new JsonObject();
    assistant.addProperty("role", "assistant");
    assistant.addProperty("content", "");
    var tc = new JsonObject();
    tc.addProperty("id", "call_open");
    tc.addProperty("type", "function");
    var calls = new JsonArray();
    calls.add(tc);
    assistant.add("tool_calls", calls);
    msgs.add(assistant);

    var unclosed = vault.verifyHistory("s1", deepSeek, msgs, true);
    assertEquals(ReasoningVault.IntegrityStatus.UNCLOSED_MISSING_REPLAY, unclosed.status());

    var c = body();
    c.add("messages", msgs);
    assertThrows(
        IllegalStateException.class, () -> ProviderWire.request(deepSeek, c, vault, "s1"));

    var res = new JsonObject();
    res.addProperty("role", "tool");
    res.addProperty("tool_call_id", "call_open");
    res.addProperty("content", "done");
    msgs.add(res);
    var closed = vault.verifyHistory("s1", deepSeek, msgs, true);
    assertEquals(ReasoningVault.IntegrityStatus.REBUILD_CHECKPOINT_REQUIRED, closed.status());

    var checkpoint =
        ReasoningVault.semanticCheckpointMessage("交付8铁锭", "已熔炼5/8", List.of("job_1"), "继续熔炼");
    assertEquals("user", checkpoint.get("role").getAsString());
    assertTrue(checkpoint.get("content").getAsString().contains("job_1"));
  }
}
