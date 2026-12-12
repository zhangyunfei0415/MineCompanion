package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * DeepSeek decision-surface regressions: intent routing that does not contradict the tool profile,
 * loop-guard precision for legitimate multi-coordinate work, vision gating for text-only models, and
 * the tightened parameter contracts the model sees.
 */
class DeepSeekPolicyTest {

  @Test
  void miningCommissionRoutesToPlanningNotToDelivery() {
    Set<String> announced = Set.of("plan_mining", "run_order", "observe_compact", "finish");
    IntentRouter.Route route = IntentRouter.route("采矿委托：挖 64 个铁矿并按委托交付", announced);
    assertEquals("mining_order", route.intentId(), "采矿委托不能被当成搬运委托：" + route);
    assertEquals("plan_mining", route.tool());
    assertTrue(IntentRouter.hint(route).contains("plan_mining"));
  }

  @Test
  void deliveryStillRoutesToRunOrder() {
    Set<String> announced = Set.of("plan_mining", "run_order");
    IntentRouter.Route route = IntentRouter.route("把这箱铁运过去给主人", announced);
    assertEquals("deliver", route.intentId(), route.toString());
    assertEquals("run_order", route.tool());
  }

  @Test
  void fishingAndBlueprintHaveTheirOwnRoutes() {
    assertEquals(
        "fish",
        IntentRouter.route("帮我在这里钓鱼 20 条", Set.of("fish", "collect_items")).intentId());
    assertEquals(
        "fish", IntentRouter.route("继续 fishing", Set.of("fish", "collect_items")).intentId());
    assertEquals(
        "blueprint",
        IntentRouter.route("照蓝图建这座房子", Set.of("blueprint_build", "place_block")).intentId());
    assertEquals(
        "ae_craft",
        IntentRouter.route("让 AE 自动合成 64 个铁锭", Set.of("ae_craft_plan", "craft_item"))
            .intentId());
  }

  @Test
  void routerNeverProposesAToolOutsideTheAnnouncedMenu() {
    IntentRouter.Route route = IntentRouter.route("帮我钓鱼", Set.of("observe_compact", "finish"));
    assertFalse(route.matched());
    assertEquals("", IntentRouter.hint(route));
  }

  @Test
  void containerMenuKeepsProfilesThatAlreadyCarryContainerTools() {
    assertEquals("farming", ToolMenu.resolveProfile("", "收甘蔗", "container:minecraft:chest"));
    assertEquals("logistics", ToolMenu.resolveProfile("", "把箱子里的铁搬进仓库", "container:minecraft:chest"));
    assertEquals("production", ToolMenu.resolveProfile("", "合成铁锭", "container:minecraft:chest"));
    assertEquals("gui", ToolMenu.resolveProfile("", "挖铁矿", "container:minecraft:chest"));
    assertEquals("production", ToolMenu.resolveProfile("", "任意任务", "CraftConfirmMenu"));
    assertEquals("gui", ToolMenu.resolveProfile("", "任意任务", "ftbquests:QuestScreen"));
  }

  @Test
  void loopGuardBlocksOnlyTheSameActionOnTheSameScene() {
    LoopGuard guard = new LoopGuard();
    guard.reset();
    JsonObject iron = new JsonObject();
    iron.addProperty("block", "minecraft:iron_ore");
    iron.addProperty("x", 1);
    JsonObject gold = new JsonObject();
    gold.addProperty("block", "minecraft:gold_ore");
    gold.addProperty("x", 2);

    assertEquals("FIRST_FAILURE_WITH_GUIDANCE",
        guard.recordActionFailure("s", "mine_resource", iron, "OUT_OF_REACH", "fp-a", null).code());
    assertFalse(
        guard.isBlockedByRepeat("s", "mine_resource", iron, "fp-a"), "第一次失败不得阻断");

    LoopGuard.GuardDecision second =
        guard.recordActionFailure("s", "mine_resource", iron, "OUT_OF_REACH", "fp-a", null);
    assertEquals(LoopGuard.Action.STOP_REPEAT, second.action());
    assertTrue(guard.isBlockedByRepeat("s", "mine_resource", iron, "fp-a"));

    assertFalse(
        guard.isBlockedByRepeat("s", "mine_resource", gold, "fp-a"),
        "不同坐标是不同动作，合法的连续多坐标作业不得被误杀");
    assertFalse(
        guard.isBlockedByRepeat("s", "mine_resource", iron, "fp-b"),
        "现场变化后允许重试");
    assertFalse(
        guard.isBlockedByRepeat("s", "inspect_block", iron, "fp-a"),
        "不同工具不得被同一指纹误杀");

    guard.recordActionSuccess("s", "mine_resource", iron, "fp-a");
    assertFalse(
        guard.isBlockedByRepeat("s", "mine_resource", iron, "fp-a"),
        "成功一次必须清空该动作的失败计数");
  }

  @Test
  void unchangedObservationIsFlaggedWithoutClaimingAFreeTurn() {
    LoopGuard guard = new LoopGuard();
    guard.reset();
    assertEquals(LoopGuard.Action.ALLOW, guard.recordObserve("fp-1").action());
    LoopGuard.GuardDecision repeat = guard.recordObserve("fp-1");
    assertEquals(LoopGuard.Action.REUSE_OR_WAIT, repeat.action());
    assertEquals("UNCHANGED_OBSERVE_LIMIT", repeat.code());
    assertFalse(
        repeat.advice().contains("不计入推理轮"),
        "回执不得声称观察没有消耗轮次，实际轮次已在请求前自增：" + repeat.advice());
    assertTrue(repeat.advice().contains("没有带来新证据"));
    assertEquals(LoopGuard.Action.ALLOW, guard.recordObserve("fp-2").action());
  }

  @Test
  void textOnlyProvidersNeverGetAScreenshot() {
    long now = 1_000_000L;
    assertFalse(
        VisionPolicy.shouldCapture(
            "AUTO",
            "execution_failed",
            false,
            0,
            now,
            0,
            ProviderCapabilities.VisionSupport.TEXT_ONLY,
            false,
            false),
        "纯文本 DeepSeek 不得附截图");
    assertTrue(
        VisionPolicy.shouldCapture(
            "AUTO",
            "execution_failed",
            false,
            0,
            now,
            0,
            ProviderCapabilities.VisionSupport.UNKNOWN,
            false,
            false),
        "未知能力保持原有的一次试探机会");
    assertFalse(
        VisionPolicy.shouldCapture(
            "OFF",
            "execution_failed",
            false,
            0,
            now,
            0,
            ProviderCapabilities.VisionSupport.UNKNOWN,
            false,
            false));
    assertFalse(
        VisionPolicy.shouldCapture(
            "AUTO",
            "execution_failed",
            false,
            2,
            now,
            0,
            ProviderCapabilities.VisionSupport.UNKNOWN,
            false,
            false),
        "同一任务最多两次");
    assertFalse(
        VisionPolicy.shouldCapture(
            "AUTO",
            "unknown_menu",
            true,
            0,
            now,
            0,
            ProviderCapabilities.VisionSupport.UNKNOWN,
            false,
            false),
        "已知布局不得因为 unknown_menu 再截图");
  }

  @Test
  void unsupportedImageErrorClassification() {
    assertTrue(VisionPolicy.unsupported(400, "The model does not support image input"));
    assertTrue(VisionPolicy.unsupported(422, "vision not allowed for this endpoint"));
    assertFalse(VisionPolicy.unsupported(400, "invalid base64 payload"));
    assertFalse(VisionPolicy.unsupported(429, "no vision"));
    assertFalse(VisionPolicy.unsupported(400, "unknown field model"));
    JsonObject body = new JsonObject();
    JsonArray content = new JsonArray();
    JsonObject text = new JsonObject();
    text.addProperty("type", "text");
    text.addProperty("text", "看这里");
    content.add(text);
    JsonObject image = new JsonObject();
    image.addProperty("type", "image_url");
    content.add(image);
    JsonObject message = new JsonObject();
    message.add("content", content);
    body.add("messages", new JsonArray());
    body.getAsJsonArray("messages").add(message);
    JsonObject stripped = VisionPolicy.textOnly(body);
    String flattened =
        stripped.getAsJsonArray("messages").get(0).getAsJsonObject().get("content").getAsString();
    assertTrue(flattened.contains("看这里"), flattened);
    assertFalse(flattened.contains("image"), "图像块必须被剥掉：" + flattened);
  }

  @Test
  void deepSeekContractViewTightensHighFrequencyParameters() {
    JsonArray tightened = ToolSchemas.deepSeekContractView(ToolSchemas.all());
    JsonObject useHand = tool(tightened, "use_hand");
    JsonObject params = useHand.getAsJsonObject("parameters");
    assertFalse(params.get("additionalProperties").getAsBoolean());
    JsonObject mode = params.getAsJsonObject("properties").getAsJsonObject("mode");
    assertTrue(mode.has("enum"), "mode 必须有枚举，避免模型自造 tap/hold 之外的值");
    assertTrue(enumValues(mode).contains("hold"));
    assertTrue(enumValues(mode).contains("tap"));
    assertTrue(mode.get("description").getAsString().contains("hold"), "默认值是 hold，描述必须一致");
    JsonObject ticks = params.getAsJsonObject("properties").getAsJsonObject("ticks");
    assertEquals(1, ticks.get("minimum").getAsInt());
    assertEquals(200, ticks.get("maximum").getAsInt());
    assertTrue(
        params.getAsJsonObject("properties").getAsJsonObject("item").get("description")
            .getAsString()
            .contains("自动"),
        "UseHandJob 会在手上不符时自动从背包调换，描述不能写成直接拒绝");

    JsonObject fishParams = tool(tightened, "fish").getAsJsonObject("parameters");
    assertFalse(fishParams.get("additionalProperties").getAsBoolean());
    JsonObject fishCount = fishParams.getAsJsonObject("properties").getAsJsonObject("count");
    assertEquals(1, fishCount.get("minimum").getAsInt());
    assertEquals(64, fishCount.get("maximum").getAsInt());
    assertTrue(fishCount.get("description").getAsString().contains("默认 3"));
    JsonObject fishSeconds = fishParams.getAsJsonObject("properties").getAsJsonObject("seconds");
    assertEquals(10, fishSeconds.get("minimum").getAsInt());
    assertEquals(3600, fishSeconds.get("maximum").getAsInt());
    assertTrue(fishSeconds.get("description").getAsString().contains("默认 180"));
    assertTrue(
        fishParams.getAsJsonObject("properties").has("auto_prepare"),
        "auto_prepare 必须继续对外公布");

    JsonObject queryWorld = tool(tightened, "query_world").getAsJsonObject("parameters");
    JsonObject category = queryWorld.getAsJsonObject("properties").getAsJsonObject("category");
    assertTrue(category.has("enum"));
    assertTrue(enumValues(category).contains(""), "category=\"\" 是执行器默认值，必须合法");
    assertTrue(enumValues(category).contains("all"), "WorldMemory 把 all 视为全部");
    assertTrue(enumValues(category).contains("soil"));
    assertTrue(enumValues(category).contains("resource"));
    JsonObject radius = queryWorld.getAsJsonObject("properties").getAsJsonObject("radius");
    assertEquals(0, radius.get("minimum").getAsInt(), "0 代表不限半径，必须是合法取值");
    assertEquals(4096, radius.get("maximum").getAsInt());
    JsonObject offset = queryWorld.getAsJsonObject("properties").getAsJsonObject("offset");
    assertEquals(2048, offset.get("maximum").getAsInt());

    JsonObject inspectBlock = tool(tightened, "inspect_block").getAsJsonObject("parameters");
    JsonObject settle = inspectBlock.getAsJsonObject("properties").getAsJsonObject("settleTicks");
    assertEquals(0, settle.get("minimum").getAsInt());
    assertEquals(20, settle.get("maximum").getAsInt());

    // 基础视图保持宽松（其他模型/其它客户端仍然兼容）
    JsonObject baseUseHand = tool(ToolSchemas.all(), "use_hand").getAsJsonObject("parameters");
    assertFalse(
        baseUseHand.getAsJsonObject("properties").getAsJsonObject("mode").has("enum"),
        "收紧只作用于 DeepSeek 契约视图，不得改变对外基础 schema");
  }

  private static java.util.Set<String> enumValues(JsonObject prop) {
    java.util.Set<String> out = new java.util.HashSet<>();
    for (JsonElement e : prop.getAsJsonArray("enum")) out.add(e.getAsString());
    return out;
  }

  @Test
  void tightenedSchemaAcceptsTheExecutorsRealArgumentSpace() {
    JsonArray tightened = ToolSchemas.deepSeekContractView(ToolSchemas.all());
    Map<String, JsonObject> schemas = ToolContractValidator.indexAnnouncedSchemas(tightened);

    // 每一条都是执行器真实接受的组合（Agent.java:3531-3537 / 3092-3099 / FishingJob.java:46-48）
    assertPasses(schemas, "query_world", "{\"category\":\"\"}");
    assertPasses(schemas, "query_world", "{\"category\":\"all\",\"radius\":0}");
    assertPasses(schemas, "query_world", "{\"category\":\"soil\",\"radius\":2048}");
    assertPasses(schemas, "query_world", "{\"category\":\"resource\",\"offset\":2048,\"limit\":256}");
    assertPasses(
        schemas, "fish", "{\"auto_prepare\":false,\"count\":3,\"seconds\":180,\"hand\":\"off\"}");
    assertPasses(schemas, "use_hand", "{\"mode\":\"hold\",\"ticks\":40,\"item\":\"*\"}");
    assertPasses(schemas, "use_hand", "{\"mode\":\"tap\",\"hand\":\"off\",\"ticks\":1}");

    // 反向：越界值必须仍被挡住，说明枚举/范围不是摆设
    assertRejected(schemas, "query_world", "{\"category\":\"not-a-category\"}", "ENUM_OUT_OF_RANGE");
    assertRejected(schemas, "query_world", "{\"radius\":4097}", "VALUE_OUT_OF_RANGE");
    assertRejected(schemas, "query_world", "{\"offset\":2049}", "VALUE_OUT_OF_RANGE");
    assertRejected(schemas, "fish", "{\"seconds\":5}", "VALUE_OUT_OF_RANGE");
    assertRejected(schemas, "use_hand", "{\"mode\":\"press\"}", "ENUM_OUT_OF_RANGE");
  }

  private static void assertPasses(
      Map<String, JsonObject> schemas, String tool, String args) {
    JsonArray batch = callBatch(tool, args);
    ToolContractValidator.ValidationResult result =
        ToolContractValidator.validateBatch(batch, schemas, Set.of("ae2", "jei"), true);
    assertTrue(result.ok(), tool + " " + args + " 应通过：" + result.message());
  }

  private static void assertRejected(
      Map<String, JsonObject> schemas, String tool, String args, String code) {
    JsonArray batch = callBatch(tool, args);
    ToolContractValidator.ValidationResult result =
        ToolContractValidator.validateBatch(batch, schemas, Set.of("ae2", "jei"), true);
    assertFalse(result.ok(), tool + " " + args + " 应被拒绝");
    assertEquals(code, result.errorCode(), result.message());
  }

  private static JsonArray callBatch(String tool, String args) {
    JsonObject call = new JsonObject();
    call.addProperty("id", "call_" + tool);
    call.addProperty("type", "function");
    JsonObject fn = new JsonObject();
    fn.addProperty("name", tool);
    fn.addProperty("arguments", args);
    call.add("function", fn);
    JsonArray batch = new JsonArray();
    batch.add(call);
    return batch;
  }

  private static JsonObject tool(JsonArray tools, String name) {
    for (JsonElement el : tools) {
      JsonObject fn = el.getAsJsonObject().getAsJsonObject("function");
      if (name.equals(fn.get("name").getAsString())) return fn;
    }
    fail("缺少工具 " + name);
    return null;
  }
}
