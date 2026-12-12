package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * DeepSeek wire-protocol regressions: the assistant(tool_calls) ↔ tool(tool_call_id) pairing that
 * the Chat Completions API enforces with HTTP 400, the finish_reason contract, and reasoning
 * replay on tool turns.
 */
class DeepSeekProtocolTest {

  private static JsonObject call(String id, String name, String arguments) {
    JsonObject c = new JsonObject();
    c.addProperty("id", id);
    c.addProperty("type", "function");
    JsonObject fn = new JsonObject();
    fn.addProperty("name", name);
    fn.addProperty("arguments", arguments == null ? "{}" : arguments);
    c.add("function", fn);
    return c;
  }

  private static JsonArray arrayOf(JsonObject... items) {
    JsonArray arr = new JsonArray();
    for (JsonObject item : items) arr.add(item);
    return arr;
  }

  private static JsonObject assistant(JsonArray calls) {
    JsonObject m = new JsonObject();
    m.addProperty("role", "assistant");
    m.addProperty("content", "");
    m.add("tool_calls", calls.deepCopy());
    return m;
  }

  private static JsonObject tool(String callId, String content) {
    JsonObject m = new JsonObject();
    m.addProperty("role", "tool");
    m.addProperty("tool_call_id", callId);
    m.addProperty("content", content);
    return m;
  }

  private static long toolMessages(List<JsonObject> messages) {
    return messages.stream().filter(m -> "tool".equals(m.get("role").getAsString())).count();
  }

  private static String idOf(JsonObject m) {
    return m.get("tool_call_id").getAsString();
  }

  // ---------------------------------------------------------------- batch refusal pairing

  @Test
  void refusedBatchAnswersEverySiblingCallExactlyOnce() {
    JsonArray calls =
        arrayOf(
            call("c1", "break_block", "{\"x\":1,\"y\":64,\"z\":1}"),
            call("c2", "place_block", "{\"x\":2,\"y\":64,\"z\":1}"),
            call("c3", "use_hand", "{}"));

    List<JsonObject> history = new ArrayList<>();
    history.add(assistant(calls));

    Map<String, String> receipts = new LinkedHashMap<>();
    receipts.put(
        "c1", "{\"source\":\"pre_dispatch_gate\",\"status\":\"rejected\",\"replay_safe\":false}");

    int written =
        ToolCallPairing.answerBatch(
            calls, receipts, history, ToolCallPairing.NOT_EXECUTED + "[BATCH_STOPPED] 整批未执行");

    assertEquals(3, written, "每条 tool_call 都必须有且只有一条回执");
    assertTrue(ToolCallPairing.paired(history), ToolCallPairing.violations(history).toString());
    assertEquals(3, toolMessages(history));
    assertEquals("c1", idOf(history.get(1)));
    assertEquals("c2", idOf(history.get(2)));
    assertEquals("c3", idOf(history.get(3)));
    String sibling = history.get(2).get("content").getAsString();
    assertTrue(sibling.startsWith(ToolCallPairing.NOT_EXECUTED), sibling);
    assertTrue(sibling.contains("BATCH_STOPPED"), sibling);
    assertFalse(sibling.contains("成功"), "未执行的兄弟调用绝不能写成成功：" + sibling);
  }

  @Test
  void pairingRepairAnswersMissingAndDropsOrphans() {
    JsonArray calls =
        arrayOf(call("a", "observe_compact", "{}"), call("b", "inspect_gui", "{}"));

    List<JsonObject> broken = new ArrayList<>();
    broken.add(assistant(calls));
    broken.add(tool("a", "{\"status\":\"ok\"}"));
    broken.add(tool("zzz", "{\"status\":\"stale\"}")); // 不属于本轮
    broken.add(tool("a", "{\"status\":\"duplicate\"}")); // 重复
    broken.add(tool("", "{\"status\":\"blank\"}")); // 空 id
    JsonObject user = new JsonObject();
    user.addProperty("role", "user");
    user.addProperty("content", "继续");
    broken.add(user);
    broken.add(tool("orphan", "{}")); // 没有所属 assistant 的孤立回执

    assertFalse(ToolCallPairing.paired(broken));

    ToolCallPairing.RepairResult repaired = ToolCallPairing.repair(broken);
    assertTrue(repaired.changed());
    assertEquals(1, repaired.answeredMissing(), "只缺 b 的回执");
    assertEquals(4, repaired.droppedOrphan(), "zzz/重复/空白/孤立 都应被移除");
    assertTrue(
        ToolCallPairing.paired(repaired.messages()),
        ToolCallPairing.violations(repaired.messages()).toString());
    assertEquals(4, repaired.messages().size(), "assistant + a + 补写的 b + user");

    JsonObject repairedMessage = repaired.messages().get(2);
    assertEquals("b", idOf(repairedMessage));
    String repairedContent = repairedMessage.get("content").getAsString();
    assertTrue(repairedContent.startsWith(ToolCallPairing.UNKNOWN_STATE), repairedContent);
    assertTrue(repairedContent.contains("[PAIRING_REPAIRED_UNKNOWN]"), repairedContent);
    assertFalse(
        repairedContent.contains("未执行"),
        "缺失回执是 UNKNOWN，不能断言未执行：" + repairedContent);
    assertFalse(
        repairedContent.contains("未消耗世界副作用"),
        "缺失回执不能断言世界未变：" + repairedContent);
    assertTrue(repairedContent.contains("状态未知"), repairedContent);
    assertEquals("user", repaired.messages().get(3).get("role").getAsString());

    ToolCallPairing.RepairResult again = ToolCallPairing.repair(repaired.messages());
    assertFalse(again.changed(), "修复必须是幂等的");
  }

  @Test
  void pairedHistoryIsLeftByteIdentical() {
    JsonArray calls = arrayOf(call("x", "observe_compact", "{}"));
    List<JsonObject> history = new ArrayList<>();
    history.add(assistant(calls));
    history.add(tool("x", "{\"status\":\"ok\"}"));
    JsonArray snapshot = new JsonArray();
    history.forEach(snapshot::add);
    String before = snapshot.toString();

    ToolCallPairing.RepairResult result = ToolCallPairing.repair(history);
    assertFalse(result.changed());
    JsonArray after = new JsonArray();
    result.messages().forEach(after::add);
    assertEquals(before, after.toString(), "已配对的历史不得因修复而改写字节");
  }

  @Test
  void stopBatchStyleGapIsRepaired() {
    JsonArray calls =
        arrayOf(
            call("k1", "mine_resource", "{\"block\":\"minecraft:iron_ore\"}"),
            call("k2", "mine_resource", "{\"block\":\"minecraft:gold_ore\"}"));
    List<JsonObject> history = new ArrayList<>();
    history.add(assistant(calls));
    // 只有 k1 结算；k2 被 stopBatch 丢掉（模拟旧缺陷）
    history.add(tool("k1", "{\"status\":\"unverified\"}"));
    assertFalse(ToolCallPairing.paired(history));
    ToolCallPairing.RepairResult repaired = ToolCallPairing.repair(history);
    assertTrue(ToolCallPairing.paired(repaired.messages()));
    assertEquals(1, repaired.answeredMissing());
  }

  // ---------------------------------------------------------------- finish_reason contract

  @Test
  void finishReasonContractRejectsTruncationAndInconsistency() {
    // length：整批未执行，且错误码可被上层识别为「输出预算」而不是普通失败
    IllegalArgumentException length =
        assertThrows(
            IllegalArgumentException.class,
            () -> ApiWire.validateFinish("length", true, false, true, true));
    assertTrue(length.getMessage().contains("[OUTPUT_LIMIT]"));

    IllegalArgumentException filtered =
        assertThrows(
            IllegalArgumentException.class,
            () -> ApiWire.validateFinish("content_filter", false, true, false, true));
    assertTrue(filtered.getMessage().contains("[CONTENT_FILTER]"));

    assertThrows(
        IllegalArgumentException.class,
        () -> ApiWire.validateFinish("tool_calls", false, true, false, true));
    assertThrows(
        IllegalArgumentException.class,
        () -> ApiWire.validateFinish("stop", true, true, false, true));
    assertThrows(
        IllegalArgumentException.class,
        () -> ApiWire.validateFinish("weird_finish", false, true, false, true));

    // 非严格模式允许缺少 finish_reason；严格模式必须报错
    assertDoesNotThrow(() -> ApiWire.validateFinish("", false, true, false, false));
    assertThrows(
        IllegalArgumentException.class, () -> ApiWire.validateFinish("", false, true, false, true));

    // 正常终态放行
    assertDoesNotThrow(() -> ApiWire.validateFinish("stop", false, true, false, true));
    assertDoesNotThrow(() -> ApiWire.validateFinish("tool_calls", true, false, false, true));
  }

  @Test
  void truncatedToolArgumentsSurfaceAsOutputLimitNotJsonError() {
    JsonObject response = new JsonObject();
    JsonObject choice = new JsonObject();
    JsonObject msg = new JsonObject();
    msg.addProperty("role", "assistant");
    msg.addProperty("content", "");
    msg.add("tool_calls", arrayOf(call("t1", "place_block", "{\"item\":\"minecraft:iron")));
    choice.add("message", msg);
    choice.addProperty("finish_reason", "length");
    JsonArray choices = new JsonArray();
    choices.add(choice);
    response.add("choices", choices);

    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> ApiWire.parseChat(response, true, false));
    assertTrue(
        e.getMessage().contains("[OUTPUT_LIMIT]"),
        "半截工具参数必须归类为输出截断而不是 JSON 解析错：" + e.getMessage());
    assertFalse(e.getMessage().contains("不是有效JSON"), e.getMessage());
  }

  @Test
  void streamedTruncationAlsoSurfacesAsOutputLimit() {
    ProviderStream stream =
        new ProviderStream("CHAT", preview -> {}, true);
    stream.accept(
        new SseReader.Event(
            "message",
            "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"t1\","
                + "\"function\":{\"name\":\"place_block\",\"arguments\":\"{\\\"item\\\":\\\"minecraft:iron\"}}]}}]}"));
    stream.accept(
        new SseReader.Event(
            "message", "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"length\"}]}"));
    stream.accept(new SseReader.Event("message", "[DONE]"));

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, stream::finish);
    assertTrue(e.getMessage().contains("[OUTPUT_LIMIT]"), e.getMessage());
  }

  @Test
  void unclosedMissingReplayIsRefusedBeforePairingRepair() {
    ProviderCapabilities.Profile profile =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.deepseek.com", "deepseek-chat", "AUTO");
    ReasoningVault vault = new ReasoningVault();
    // 机器人调用既没有 _turn_ref（无推理回放），也没有任何回执：未闭合。
    List<JsonObject> conversation = new ArrayList<>();
    conversation.add(assistant(arrayOf(call("lost", "place_block", "{\"x\":1}"))));

    JsonObject scene = new JsonObject();
    scene.addProperty("role", "user");
    scene.addProperty("content", "当前真实游戏状态：{}");
    ModelContext.PreparedWire prepared =
        ModelContext.prepareFinalWire(
            new ModelContext.StableRequest(
                StablePromptLayout.fixedSystemMessage(true),
                null,
                conversation,
                scene,
                arrayOf(call("observe_compact", "observe_compact", "{}")),
                2400,
                80_000,
                104_000,
                vault,
                profile,
                "session-lost",
                "目标"),
            "deepseek-chat",
            "DEFAULT",
            "",
            "",
            false,
            false);

    assertFalse(prepared.ok(), "未闭合且缺推理回放必须拒发，不能被配对修复洗白");
    assertEquals("REASONING_HISTORY_INCOMPLETE_UNCLOSED", prepared.errorCode());
    assertTrue(prepared.pendingReceiptRefs().contains("lost"));
    assertNull(prepared.wireBody());
    assertTrue(vault.size() == 0);
  }

  @Test
  void thinkingToolReplyWithoutReasoningIsRejected() {
    JsonObject response = new JsonObject();
    JsonObject choice = new JsonObject();
    JsonObject msg = new JsonObject();
    msg.addProperty("role", "assistant");
    msg.addProperty("content", "");
    msg.add("tool_calls", arrayOf(call("t1", "observe_compact", "{}")));
    choice.add("message", msg);
    choice.addProperty("finish_reason", "tool_calls");
    JsonArray choices = new JsonArray();
    choices.add(choice);
    response.add("choices", choices);

    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> ApiWire.parseChat(response, true, true));
    assertTrue(e.getMessage().contains("[MISSING_REASONING_CONTENT]"));

    assertEquals("observe_compact", ApiWire.parseChat(response, true, false).publicMessage()
        .getAsJsonArray("tool_calls").get(0).getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
  }

  // ---------------------------------------------------------------- reasoning replay

  @Test
  void reasoningReplayIsAppliedOnlyForTheBoundSession() {
    ProviderCapabilities.Profile profile =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.deepseek.com", "deepseek-chat", "AUTO");
    assertTrue(profile.deepSeekChat());
    assertTrue(profile.replayReasoningInTools());

    ReasoningVault vault = new ReasoningVault();
    String session = "session-1";
    List<ReasoningVault.ReplayCall> replayCalls =
        List.of(new ReasoningVault.ReplayCall("r1", "observe_compact", "{ \"compact\": true }", "{}"));
    String ref =
        vault.store(
            session,
            profile,
            1L,
            new ReasoningVault.ReplayPayload(true, "原始思考内容", replayCalls),
            true);

    JsonObject canonical = new JsonObject();
    canonical.addProperty("model", "deepseek-chat");
    JsonArray messages = new JsonArray();
    JsonObject assistantMsg = assistant(arrayOf(call("r1", "observe_compact", "{}")));
    assistantMsg.addProperty(ReasoningVault.TURN_REF_KEY, ref);
    messages.add(assistantMsg);
    messages.add(tool("r1", "{\"status\":\"ok\"}"));
    canonical.add("messages", messages);
    canonical.add("tools", arrayOf(call("observe_compact", "observe_compact", "{}")));

    JsonObject wire = ProviderWire.request(profile, canonical, vault, session);
    JsonObject wireAssistant = wire.getAsJsonArray("messages").get(0).getAsJsonObject();
    assertEquals("原始思考内容", wireAssistant.get("reasoning_content").getAsString());
    String replayedArgs =
        wireAssistant
            .getAsJsonArray("tool_calls")
            .get(0)
            .getAsJsonObject()
            .getAsJsonObject("function")
            .get("arguments")
            .getAsString();
    assertEquals("{ \"compact\": true }", replayedArgs, "重放必须还原原始参数文本");
    assertFalse(wireAssistant.has(ReasoningVault.TURN_REF_KEY), "内部引用键绝不外发");

    // 没有对应的思考缓存时，历史字节必须保持干净（不注入空 reasoning_content）
    JsonObject clean = ProviderWire.request(profile, canonical, null, session);
    assertFalse(
        clean.getAsJsonArray("messages").get(0).getAsJsonObject().has("reasoning_content"));
  }

  @Test
  void incompleteReasoningHistoryRefusesToSerialize() {
    ProviderCapabilities.Profile profile =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.deepseek.com", "deepseek-chat", "AUTO");
    ReasoningVault vault = new ReasoningVault();
    JsonObject canonical = new JsonObject();
    canonical.addProperty("model", "deepseek-chat");
    JsonArray messages = new JsonArray();
    messages.add(assistant(arrayOf(call("q1", "observe_compact", "{}")))); // 无可用 _turn_ref
    messages.add(tool("q1", "{\"status\":\"ok\"}"));
    canonical.add("messages", messages);
    canonical.add("tools", arrayOf(call("observe_compact", "observe_compact", "{}")));

    assertThrows(
        IllegalStateException.class,
        () -> ProviderWire.request(profile, canonical, vault, "session-x"));
  }

  @Test
  void officialFlashKeepsVisionAndProStaysTextOnly() {
    // docs/ASTRA-OPT-DEEPSEEK.md:110 —— 官方现行 Flash 支持视觉，V4-Pro 为纯文本。
    for (String model : List.of("deepseek-flash", "deepseek-v4.1-flash", "deepseek-vl2")) {
      ProviderCapabilities.Profile p =
          ProviderCapabilities.resolve("CHAT", "https://api.deepseek.com", model, "AUTO");
      assertEquals(
          ProviderCapabilities.VisionSupport.SUPPORTED,
          p.visionSupport(),
          model + " 是官方多模态模型，必须保留识图能力");
    }
    for (String model : List.of("deepseek-chat", "deepseek-reasoner", "deepseek-v4-pro")) {
      ProviderCapabilities.Profile p =
          ProviderCapabilities.resolve("CHAT", "https://api.deepseek.com", model, "AUTO");
      assertEquals(
          ProviderCapabilities.VisionSupport.TEXT_ONLY,
          p.visionSupport(),
          model + " 是纯文本模型，不能因为未知就附截图");
    }

    // 兼容网关（含官方主机上手动选 DEEPSEEK_COMPAT）保持 UNKNOWN，运行时遇拒图再降级。
    for (String endpoint : List.of("https://gateway.example.com", "https://api.deepseek.com")) {
      ProviderCapabilities.Profile compat =
          ProviderCapabilities.resolve("CHAT", endpoint, "deepseek-chat", "DEEPSEEK_COMPAT");
      assertEquals(
          ProviderCapabilities.VisionSupport.UNKNOWN,
          compat.visionSupport(),
          endpoint + " 的兼容档位不应替网关猜能力");
    }
  }
}
