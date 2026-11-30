package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import org.junit.jupiter.api.Test;

class ApiWireTest {
  private JsonObject response(String message) {
    return JsonParser.parseString("{'choices':[{'message':" + message + "}],'usage':null}")
        .getAsJsonObject();
  }

  @Test
  void baseV1AndFullEndpointsAreNotDuplicated() {
    assertEquals(
        "https://api.deepseek.com/chat/completions",
        ApiWire.endpoint("https://api.deepseek.com/").toString());
    assertEquals(
        "https://host.example/v1/chat/completions",
        ApiWire.endpoint("https://host.example/v1/").toString());
    assertEquals(
        "https://host.example/v1/chat/completions",
        ApiWire.endpoint("https://host.example/v1/chat/completions/").toString());
  }

  @Test
  void localCompatibilityAndQueryArePreserved() {
    assertEquals(
        "http://127.0.0.1:1234/v1/chat/completions?version=1",
        ApiWire.endpoint("http://127.0.0.1:1234/v1?version=1").toString());
  }

  @Test
  void nativeProtocolsAndUnsafeSchemesHaveExplicitBoundaries() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ApiWire.endpoint("https://host.example/v1/responses"));
    assertThrows(
        IllegalArgumentException.class, () -> ApiWire.endpoint("https://host.example/v1/messages"));
    assertThrows(IllegalArgumentException.class, () -> ApiWire.endpoint("http://host.example/v1"));
    assertThrows(IllegalArgumentException.class, () -> ApiWire.endpoint("ftp://localhost/v1"));
    assertThrows(
        IllegalArgumentException.class,
        () -> ApiWire.endpoint("https://user:secret@host.example/v1"));
  }

  @Test
  void textBlocksAndNullUsageDoNotBreakReplies() {
    var r = response("{'role':'assistant','content':[{'type':'text','text':'完成说明'}]}");
    assertEquals("完成说明\n", ApiWire.message(r).get("content").getAsString());
  }

  @Test
  void objectArgumentsAreNormalizedBeforeAnyAction() {
    var r =
        response(
            "{'role':'assistant','content':null,'tool_calls':[{'id':'a','type':'function','function':{'name':'observe','arguments':{}}}]}");
    assertEquals(
        "{}",
        ApiWire.message(r)
            .getAsJsonArray("tool_calls")
            .get(0)
            .getAsJsonObject()
            .getAsJsonObject("function")
            .get("arguments")
            .getAsString());
    assertTrue(
        r.getAsJsonArray("choices")
            .get(0)
            .getAsJsonObject()
            .getAsJsonObject("message")
            .getAsJsonArray("tool_calls")
            .get(0)
            .getAsJsonObject()
            .getAsJsonObject("function")
            .get("arguments")
            .isJsonObject());
  }

  @Test
  void duplicateIdsAndMalformedArgumentsRejectEntireBatch() {
    var r =
        response(
            "{'tool_calls':[{'id':'a','type':'function','function':{'name':'observe','arguments':{}}},{'id':'a','type':'function','function':{'name':'observe','arguments':{}}}]}");
    assertThrows(IllegalArgumentException.class, () -> ApiWire.message(r));
    var bad =
        response(
            "{'tool_calls':[{'id':'a','type':'function','function':{'name':'observe','arguments':[1]}}]}");
    assertThrows(IllegalArgumentException.class, () -> ApiWire.message(bad));
  }

  @Test
  void missingResultsAndReasoningAloneCannotClaimCompletion() {
    assertThrows(IllegalArgumentException.class, () -> ApiWire.message(new JsonObject()));
    assertThrows(
        IllegalArgumentException.class,
        () -> ApiWire.message(response("{'content':null,'reasoning_content':'still thinking'}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ApiWire.message(
                JsonParser.parseString("{'error':{'code':'unsupported'}}").getAsJsonObject()));
  }

  @Test
  void ordinaryToolStringsAndProviderReasoningSurvive() {
    var r =
        response(
            "{'role':'assistant','reasoning_content':'provider-required','tool_calls':[{'id':'a','type':'function','function':{'name':'observe','arguments':'{}'}}]}");
    assertEquals("provider-required", ApiWire.message(r).get("reasoning_content").getAsString());
  }

  @Test
  void strictFinishValidationRejectsLengthFilterInconsistentAndMissingFinish() {
    var lengthWithValidTools =
        JsonParser.parseString(
                "{'choices':[{'finish_reason':'length','message':{'role':'assistant','content':'','tool_calls':[{'id':'a','type':'function','function':{'name':'observe','arguments':'{}'}}]}}]}")
            .getAsJsonObject();
    var exLen =
        assertThrows(
            IllegalArgumentException.class, () -> ApiWire.parseChat(lengthWithValidTools, true));
    assertTrue(exLen.getMessage().contains("OUTPUT_LIMIT"));
    assertThrows(IllegalArgumentException.class, () -> ApiWire.message(lengthWithValidTools));

    var pureReasoning160 =
        JsonParser.parseString(
                "{'choices':[{'finish_reason':'length','message':{'role':'assistant','content':'','reasoning_content':'thinking...'}}]}")
            .getAsJsonObject();
    var exGuest =
        assertThrows(
            IllegalArgumentException.class, () -> ApiWire.parseChat(pureReasoning160, true));
    assertTrue(exGuest.getMessage().contains("OUTPUT_LIMIT"));

    var filtered =
        JsonParser.parseString(
                "{'choices':[{'finish_reason':'content_filter','message':{'role':'assistant','content':'blocked'}}]}")
            .getAsJsonObject();
    assertTrue(
        assertThrows(IllegalArgumentException.class, () -> ApiWire.parseChat(filtered, true))
            .getMessage()
            .contains("CONTENT_FILTER"));

    var stopWithTools =
        JsonParser.parseString(
                "{'choices':[{'finish_reason':'stop','message':{'role':'assistant','content':'ok','tool_calls':[{'id':'a','type':'function','function':{'name':'observe','arguments':'{}'}}]}}]}")
            .getAsJsonObject();
    assertTrue(
        assertThrows(IllegalArgumentException.class, () -> ApiWire.parseChat(stopWithTools, true))
            .getMessage()
            .contains("INCONSISTENT_FINISH"));

    var missingFinish =
        response("{'role':'assistant','content':'compatible gateway reply'}");
    assertEquals("compatible gateway reply", ApiWire.parseChat(missingFinish, false).publicMessage().get("content").getAsString());
    assertTrue(
        assertThrows(
                IllegalArgumentException.class, () -> ApiWire.parseChat(missingFinish, true))
            .getMessage()
            .contains("MISSING_FINISH"));

    // B4: generic compatible CHAT allows stop + valid tool_calls; strict DeepSeek CHAT rejects it
    var stopCompatTools =
        JsonParser.parseString(
                "{'choices':[{'finish_reason':'stop','message':{'role':'assistant','content':'','tool_calls':[{'id':'a','type':'function','function':{'name':'observe','arguments':'{}'}}]}}]}")
            .getAsJsonObject();
    assertEquals(
        1,
        ApiWire.parseChat(stopCompatTools, false).publicMessage().getAsJsonArray("tool_calls").size());
    assertEquals(
        1, ApiWire.message(stopCompatTools).getAsJsonArray("tool_calls").size());
  }

  @Test
  void parseChatSeparatesPublicMessageAndPreservesRawReplayDetails() {
    var raw =
        JsonParser.parseString(
                "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":\"准备查看\",\"reasoning_content\":\"\\n私密推理\\n\",\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"observe\",\"arguments\":\"{\\n  \\\"detail\\\" : true}\"}}]}}]}")
            .getAsJsonObject();
    var parsed = ApiWire.parseChat(raw, true);
    assertFalse(parsed.publicMessage().has("reasoning_content"));
    assertEquals("准备查看", parsed.publicMessage().get("content").getAsString());
    assertEquals("\n私密推理\n", parsed.replay().reasoningContent());
    assertTrue(parsed.replay().reasoningPresent());
    assertEquals("{\n  \"detail\" : true}", parsed.replay().calls().get(0).rawArguments());
    assertEquals("{\"detail\":true}", parsed.replay().calls().get(0).normalizedArguments());
  }
}
