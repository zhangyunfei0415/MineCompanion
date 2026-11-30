package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class ProviderStreamTest {
  private static void event(ProviderStream s, String json) {
    s.accept(new SseReader.Event("message", json));
  }

  private static ProviderStream stream(String protocol) {
    return new ProviderStream(protocol, p -> {});
  }

  private static JsonObject json(String s) {
    return JsonParser.parseString(s).getAsJsonObject();
  }

  @Test
  void utf8CrLfCommentsBomAndMultilineSurviveSingleByteReads() throws Exception {
    byte[] bytes =
        ("\ufeff:keepalive\r\nevent: text\r\ndata: 第一行\r\ndata: 第二行\r\n\r\ndata: 未完整帧")
            .getBytes(StandardCharsets.UTF_8);
    var input =
        new FilterInputStream(new ByteArrayInputStream(bytes)) {
          public int read(byte[] b, int o, int l) throws IOException {
            return super.read(b, o, Math.min(l, 1));
          }
        };
    var events = new ArrayList<SseReader.Event>();
    SseReader.read(input, events::add);
    assertEquals(List.of(new SseReader.Event("text", "第一行\n第二行")), events);
  }

  @Test
  void chatJoinsToolFragmentsAndCountsUsageOnce() {
    var previews = new ArrayList<ProviderStream.Preview>();
    var s = new ProviderStream("CHAT", previews::add);
    event(
        s,
        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"先检查箱子\",\"reasoning_content\":\"PRIVATE\",\"tool_calls\":[{\"index\":0,\"id\":\"call_a\",\"function\":{\"name\":\"fetch\",\"arguments\":\"{\\\"count\\\":\"}}]}}]}");
    event(
        s,
        "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"32}\"}}]},\"finish_reason\":\"tool_calls\"}]}");
    event(s, "{\"choices\":[],\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":12}}");
    event(s, "[DONE]");
    var envelope = s.finish();
    var msg = ProviderWire.response("CHAT", envelope);
    assertEquals(
        "{\"count\":32}",
        msg.getAsJsonArray("tool_calls")
            .get(0)
            .getAsJsonObject()
            .getAsJsonObject("function")
            .get("arguments")
            .getAsString());
    assertEquals(50L, UsageStats.parse("CHAT", envelope).input());
    assertTrue(previews.stream().noneMatch(p -> p.text().contains("PRIVATE")));
    assertTrue(previews.stream().anyMatch(p -> p.stage().contains("尚未执行")));
  }

  @Test
  void chatTruncatedOrLengthLimitedStreamNeverSubmitsTools() {
    for (String reason : List.of("tool_calls", "length")) {
      var s = stream("CHAT");
      event(
          s,
          "{\"choices\":[{\"delta\":{\"content\":\"半段\"},\"finish_reason\":\"" + reason + "\"}]}");
      if (reason.equals("length")) event(s, "[DONE]");
      assertThrows(IllegalArgumentException.class, s::finish);
    }
  }

  @Test
  void malformedArgumentsInvalidateWholeBatch() {
    var s = stream("CHAT");
    event(
        s,
        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"x\",\"function\":{\"name\":\"fetch\",\"arguments\":\"{\"}}]},\"finish_reason\":\"tool_calls\"}]}");
    event(s, "[DONE]");
    assertThrows(IllegalArgumentException.class, s::finish);
  }

  @Test
  void responsesNeedsCompletedObjectAndPreservesNativeReasoningWithoutShowingIt() {
    var visible = new ArrayList<ProviderStream.Preview>();
    var s = new ProviderStream("RESPONSES", visible::add);
    event(s, "{\"type\":\"response.output_text.delta\",\"delta\":\"检查材料\"}");
    event(s, "{\"type\":\"response.reasoning_text.delta\",\"delta\":\"PRIVATE\"}");
    assertThrows(IllegalArgumentException.class, s::finish);
    event(
        s,
        "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[{\"type\":\"reasoning\",\"encrypted_content\":\"opaque\"},{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"检查材料\"}]}],\"usage\":{\"input_tokens\":8,\"output_tokens\":4}}}");
    var msg = ProviderWire.response("RESPONSES", s.finish());
    assertTrue(msg.has("_native_output"));
    assertFalse(visible.toString().contains("PRIVATE"));
    assertEquals("检查材料", msg.get("content").getAsString());
  }

  @Test
  void anthropicToolJsonSignaturesAndUsageMerge() {
    var s = stream("ANTHROPIC");
    event(
        s,
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}");
    event(
        s,
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}");
    event(
        s,
        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"private\"}}");
    event(
        s,
        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig\"}}");
    event(
        s,
        "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tool_a\",\"name\":\"fetch\",\"input\":{}}}");
    event(
        s,
        "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"count\\\":32}\"}}");
    event(
        s,
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":9}}");
    event(s, "{\"type\":\"message_stop\"}");
    var response = s.finish();
    assertEquals(
        new UsageStats.Counts(10L, 9L, null, null, null), UsageStats.parse("ANTHROPIC", response));
    var msg = ProviderWire.response("ANTHROPIC", response);
    assertEquals(
        "sig",
        msg.getAsJsonArray("_native_blocks")
            .get(0)
            .getAsJsonObject()
            .get("signature")
            .getAsString());
    assertEquals(1, msg.getAsJsonArray("tool_calls").size());
  }

  @Test
  void geminiManyChunksMergeAndSignatureSurvives() {
    var s = stream("GEMINI");
    for (int i = 0; i < 150; i++)
      event(s, "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"米\"}]}}]}");
    event(
        s,
        "{\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"fetch\",\"args\":{\"count\":32}},\"thoughtSignature\":\"sig\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":20,\"candidatesTokenCount\":8}}");
    var msg = ProviderWire.response("GEMINI", s.finish());
    assertEquals(150, msg.get("content").getAsString().length());
    assertEquals(2, msg.getAsJsonObject("_native_content").getAsJsonArray("parts").size());
    assertTrue(msg.toString().contains("thoughtSignature"));
  }

  @Test
  void errorsAndBlockedFinishNeverLookCompleted() {
    for (String protocol : ProviderWire.PROTOCOLS) {
      var s = stream(protocol);
      assertThrows(
          IllegalArgumentException.class,
          () -> event(s, "{\"error\":{\"message\":\"overloaded\"}}"));
      assertThrows(IllegalArgumentException.class, s::finish);
    }
  }

  @Test
  void nativeStreamingUsesCorrectRouteAndBody() {
    for (String protocol : ProviderWire.PROTOCOLS) {
      var body = ProviderStream.request(protocol, json("{\"model\":\"fixture\"}"));
      assertEquals(!protocol.equals("GEMINI"), body.has("stream"));
    }
    var uri =
        ProviderStream.endpoint(
            "GEMINI", URI.create("https://example.com/v1beta/models/demo:generateContent?x=1"));
    assertEquals("/v1beta/models/demo:streamGenerateContent", uri.getPath());
    assertEquals("x=1&alt=sse", uri.getQuery());
  }

  @Test
  void configuredKeyIsRedactedWithoutLoadingMinecraft() {
    assertEquals("密钥=[隐藏密钥]", TaskTimeline.clean("密钥=fixture-secret", "fixture-secret"));
  }

  @Test
  void mailboxCoalescesWithoutTokenQueue() {
    var mailbox = new StreamMailbox();
    for (int i = 0; i < 10000; i++) mailbox.publish(new ProviderStream.Preview("" + i, "text"));
    assertEquals("9999", mailbox.drain().text());
    assertNull(mailbox.drain());
  }

  @Test
  void chatStreamAssemblesReasoningAndInterleavedToolsVerbatimAndIsolatesPreview() {
    var previews = new ArrayList<ProviderStream.Preview>();
    var s = new ProviderStream("CHAT", previews::add);
    event(
        s,
        "{\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"\",\"tool_calls\":[{\"index\":0,\"id\":\"call_0\",\"type\":\"function\",\"function\":{\"name\":\"observe\",\"arguments\":\"{\"}}]}}]}");
    event(
        s,
        "{\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"STEP1\\n私有深度思考 🚀\",\"tool_calls\":[{\"index\":1,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"fetch\",\"arguments\":\"{\\\"count\\\":\"}}]}}]}");
    event(
        s,
        "{\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"\\nSTEP2\",\"content\":\"正在拿取铁锭\",\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"}\"}},{\"index\":1,\"function\":{\"arguments\":\"8}\"}}]}}]}");
    event(
        s,
        "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":60,\"completion_tokens\":25,\"prompt_cache_hit_tokens\":40,\"prompt_cache_miss_tokens\":20}}");
    event(s, "[DONE]");

    var envelope = s.finish();
    assertEquals(
        "tool_calls",
        envelope.getAsJsonArray("choices").get(0).getAsJsonObject().get("finish_reason").getAsString());
    var profile =
        ProviderCapabilities.resolve("CHAT", "https://api.deepseek.com", "deepseek-flash", "AUTO");
    var parsed = ProviderWire.parseResponse(profile, envelope);
    assertFalse(parsed.publicMessage().has("reasoning_content"));
    assertEquals("STEP1\n私有深度思考 🚀\nSTEP2", parsed.replay().reasoningContent());
    assertEquals("call_0", parsed.replay().calls().get(0).id());
    assertEquals("call_1", parsed.replay().calls().get(1).id());
    assertTrue(previews.stream().noneMatch(p -> p.text().contains("私有") || p.text().contains("STEP")));
  }

  @Test
  void reasoningOnlyDeltasShowAThinkingStageUntilRealTextArrives() {
    var previews = new ArrayList<ProviderStream.Preview>();
    var s = new ProviderStream("CHAT", previews::add);
    event(
        s,
        "{\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"私有推理第一段\"}}]}");
    assertTrue(
        previews.stream().anyMatch(p -> ProviderStream.THINKING_STAGE.equals(p.stage())),
        "a reasoning-only delta reports 正在思考");
    assertTrue(
        previews.stream().noneMatch(p -> p.text().contains("私有推理")),
        "private reasoning never becomes visible text");

    int before = previews.size();
    event(s, "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"正在拿取铁锭\"}}]}");
    assertTrue(previews.size() > before, "answer text still publishes");
    assertEquals(
        "正在拿取铁锭",
        previews.get(previews.size() - 1).text(),
        "the newest preview carries the answer, not the private text");
  }

  @Test
  void chatStreamRejectsLengthWithCompleteToolsContentFilterAndInconsistentFinish() {
    var lenWithTools = stream("CHAT");
    event(
        lenWithTools,
        "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"observe\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"length\"}]}");
    event(lenWithTools, "[DONE]");
    assertTrue(
        assertThrows(IllegalArgumentException.class, lenWithTools::finish)
            .getMessage()
            .contains("OUTPUT_LIMIT"));

    var filtered = stream("CHAT");
    event(
        filtered,
        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"abc\"},\"finish_reason\":\"content_filter\"}]}");
    event(filtered, "[DONE]");
    assertTrue(
        assertThrows(IllegalArgumentException.class, filtered::finish)
            .getMessage()
            .contains("CONTENT_FILTER"));

    var inconsistent = new ProviderStream("CHAT", p -> {}, true);
    event(
        inconsistent,
        "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"observe\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"stop\"}]}");
    event(inconsistent, "[DONE]");
    assertTrue(
        assertThrows(IllegalArgumentException.class, inconsistent::finish)
            .getMessage()
            .contains("INCONSISTENT_FINISH"));
  }

  @Test
  void chatStreamRejectsOverLimitReasoningWithoutLeakingContent() {
    var s = stream("CHAT");
    String huge = "S".repeat(ReasoningVault.MAX_REASONING_CHARS + 1);
    var ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                event(
                    s,
                    "{\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\""
                        + huge
                        + "\"}}]}"));
    assertTrue(ex.getMessage().contains("REASONING_OVER_LIMIT"));
    assertFalse(ex.getMessage().contains("SSSS"));
  }

  @Test
  void chatStreamLocksFirstFinishRejectsPostFinishDeltasAndPreservesGenericCompat() {
    // Generic compatible stream (default non-strict) allows stop + valid tool_calls
    var compat = stream("CHAT");
    event(
        compat,
        "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_ok\",\"type\":\"function\",\"function\":{\"name\":\"observe\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"stop\"}]}");
    event(compat, "[DONE]");
    assertEquals(
        1,
        ProviderWire.response("CHAT", compat.finish()).getAsJsonArray("tool_calls").size());

    // Strict DeepSeek stream rejects stop + tool_calls
    var strictStopTools = new ProviderStream("CHAT", p -> {}, true);
    event(
        strictStopTools,
        "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_bad\",\"type\":\"function\",\"function\":{\"name\":\"observe\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"stop\"}]}");
    event(strictStopTools, "[DONE]");
    assertTrue(
        assertThrows(IllegalArgumentException.class, strictStopTools::finish)
            .getMessage()
            .contains("INCONSISTENT_FINISH"));

    // Bad stream #1: length followed by tool_calls -> CONFLICTING_FINISH, 0 tools
    var conflicting = new ProviderStream("CHAT", p -> {}, true);
    event(
        conflicting,
        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"half\"},\"finish_reason\":\"length\"}]}");
    var exConflict =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                event(
                    conflicting,
                    "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}"));
    assertTrue(exConflict.getMessage().contains("CONFLICTING_FINISH"));

    // Bad stream #2: delta after finish_reason -> POST_FINISH_DELTA
    var postFinish = new ProviderStream("CHAT", p -> {}, true);
    event(
        postFinish,
        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
    assertTrue(
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    event(
                        postFinish,
                        "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"x\",\"function\":{\"name\":\"observe\",\"arguments\":\"{}\"}}]}}]}"))
            .getMessage()
            .contains("POST_FINISH_DELTA"));

    // Bad stream #3: frame after [DONE] carrying choices alongside usage -> POST_TERMINAL_DATA
    var postDoneChoices = new ProviderStream("CHAT", p -> {}, true);
    event(
        postDoneChoices,
        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
    event(postDoneChoices, "[DONE]");
    assertTrue(
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    event(
                        postDoneChoices,
                        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"inject\"}}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}"))
            .getMessage()
            .contains("POST_TERMINAL_DATA"));

    // Legal pure usage tail after [DONE] succeeds and records usage once
    var legalDoneTail = new ProviderStream("CHAT", p -> {}, true);
    event(
        legalDoneTail,
        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
    event(legalDoneTail, "[DONE]");
    event(
        legalDoneTail,
        "{\"choices\":[],\"usage\":{\"prompt_tokens\":40,\"completion_tokens\":8,\"prompt_cache_hit_tokens\":30,\"prompt_cache_miss_tokens\":10}}");
    var env = legalDoneTail.finish();
    assertEquals(30L, UsageStats.parse("CHAT", env).cached());
    assertEquals(10L, UsageStats.parse("CHAT", env).cacheMiss());

    // B4 mixed post-[DONE] frame with empty choices + usage + extra top-level delta -> rejected
    var mixedPostDone = new ProviderStream("CHAT", p -> {}, true);
    event(
        mixedPostDone,
        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
    event(mixedPostDone, "[DONE]");
    assertTrue(
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    event(
                        mixedPostDone,
                        "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2},\"delta\":{\"content\":\"sneaky\"}}"))
            .getMessage()
            .contains("POST_TERMINAL_DATA"));
  }
}
