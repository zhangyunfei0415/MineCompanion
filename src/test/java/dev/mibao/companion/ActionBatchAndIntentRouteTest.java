package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Phase C2/C3: batches fail closed and requests route to the one skill that already covers them. */
class ActionBatchAndIntentRouteTest {
  private static JsonObject call(String id, String tool) {
    JsonObject fn = new JsonObject();
    fn.addProperty("name", tool);
    fn.add("arguments", new JsonObject());
    JsonObject c = new JsonObject();
    c.addProperty("id", id);
    c.add("function", fn);
    return c;
  }

  private static JsonArray batch(String... tools) {
    JsonArray arr = new JsonArray();
    for (int i = 0; i < tools.length; i++) arr.add(call("call-" + i, tools[i]));
    return arr;
  }

  private static Set<String> allTools() {
    var tools = new java.util.LinkedHashSet<String>();
    for (JsonElementProbe e : JsonElementProbe.of(ToolSchemas.all())) tools.add(e.name());
    return tools;
  }

  @Test
  void fourCallsAreAcceptedAndAFifthRejectsTheWholeBatchBeforeAnythingRuns() {
    var ok =
        ToolContractValidator.validateBatch(
            batch("observe_compact", "observe_compact", "observe_compact", "observe_compact"),
            null,
            Set.of(),
            false);
    assertTrue(ok.ok(), "four calls fit in one batch");

    var tooMany =
        ToolContractValidator.validateBatch(
            batch(
                "observe_compact",
                "observe_compact",
                "observe_compact",
                "observe_compact",
                "observe_compact"),
            null,
            Set.of(),
            false);
    assertFalse(tooMany.ok(), "a fifth call rejects the batch");
    assertEquals("BATCH_TOO_LONG", tooMany.errorCode());
    assertTrue(tooMany.message().contains("最多 4 条"), tooMany.message());
    assertTrue(tooMany.message().contains("整批未执行"), tooMany.message());
  }

  @Test
  void anIllegalThirdCallStopsTheFirstTwoFromBeingSent() {
    JsonArray mixed = batch("observe_compact", "observe_compact", "not_a_tool");
    var result =
        ToolContractValidator.validateBatch(mixed, null, Set.of(), false);
    assertFalse(result.ok(), "one illegal call rejects the batch");
    assertEquals("UNKNOWN_TOOL", result.errorCode());
    assertEquals("not_a_tool", result.failedTool());
    assertTrue(result.message().contains("整批未执行"), result.message());
  }

  @Test
  void aToolOutsideTheAnnouncedMenuNamesItsEntryPoint() {
    JsonArray arr = batch("run_order");
    var announced = new java.util.LinkedHashMap<String, JsonObject>();
    announced.put("observe_compact", new JsonObject());
    var result = ToolContractValidator.validateBatch(arr, announced, Set.of(), false);
    assertFalse(result.ok());
    assertEquals("TOOL_NOT_IN_MENU", result.errorCode());
    assertTrue(result.hint().contains("select_tool_profile"), result.hint());
  }

  @Test
  void deliveryAndHaulRequestsRouteToRunOrder() {
    for (String request :
        List.of("把两箱铁锭交付到主基地", "帮我搬运 64 个圆石过去", "deliver 32 iron ingots")) {
      var route = IntentRouter.route(request, allTools());
      assertEquals("deliver", route.intentId(), request);
      assertEquals("run_order", route.tool(), request);
      assertTrue(route.matched());
    }
  }

  @Test
  void theMostSpecificIntentWinsWhenSeveralKeywordsMatch() {
    var route = IntentRouter.route("先砍树，然后把木头合成箱子", allTools());
    assertTrue(route.matched());
    assertEquals("craft", route.intentId(), "craft outranks chop on this sentence");
    assertEquals("craft_item", route.tool());
  }

  @Test
  void engineeringAndRecipeRequestsUseAnnouncedNativeTools() {
    var tools = Set.of("blueprint_prepare", "blueprint_capture", "blueprint_build",
        "restock", "lookup_client_recipes", "craft_item", "ae_craft_plan");
    assertEquals("blueprint_prepare",
        IntentRouter.route("请为蓝图准备材料并补满缺料", tools).tool());
    assertEquals("blueprint_capture",
        IntentRouter.route("capture blueprint as a schematic", tools).tool());
    assertEquals("lookup_client_recipes", IntentRouter.route("查询配方", tools).tool());
    assertFalse(IntentRouter.route("蓝图备料", Set.of()).matched());
    assertFalse(IntentRouter.route("自动合成", tools).tool().equals("ae_craft_plan"));
  }

  @Test
  void aRouterNeverNamesAToolTheMenuDoesNotAnnounce() {
    var onlyStatus = Set.of("observe_compact", "task_status", "finish");
    var route = IntentRouter.route("把两箱铁锭交付到主基地", onlyStatus);
    assertFalse(route.matched(), "run_order is not announced, so nothing routes");
    assertEquals("", IntentRouter.hint(route));

    var statusRoute = IntentRouter.route("现在进度怎么样了", onlyStatus);
    assertEquals("task_status", statusRoute.tool());
    assertTrue(IntentRouter.hint(statusRoute).contains("task_status"));
  }

  @Test
  void unknownRequestsProduceNoSuggestion() {
    var route = IntentRouter.route("今天天气不错", allTools());
    assertFalse(route.matched());
    assertEquals(IntentRouter.NONE, route.intentId());
    assertEquals("", IntentRouter.hint(route));
  }

  @Test
  void tiesAreReportedSoTheModelCanPickTheOtherSkill() {
    var route = IntentRouter.route("把东西送到并且交付", allTools());
    assertEquals("run_order", route.tool());
    assertTrue(route.score() >= 2, "both delivery keywords matched: " + route.score());
  }

  /** Small helper so the test reads as tool names rather than Gson plumbing. */
  private record JsonElementProbe(String name) {
    static List<JsonElementProbe> of(JsonArray tools) {
      var names = new java.util.ArrayList<JsonElementProbe>();
      for (var el : tools)
        if (el.isJsonObject()) {
          var fn = el.getAsJsonObject().getAsJsonObject("function");
          if (fn != null && fn.has("name")) names.add(new JsonElementProbe(fn.get("name").getAsString()));
        }
      return names;
    }
  }
}
