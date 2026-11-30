package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ToolSchemasTest {
  @Test
  void everyDispatchToolIsDiscoverableAndThereAreNoDuplicates() {
    Set<String> names = new HashSet<>();
    for (var e : ToolSchemas.all()) {
      var fn = e.getAsJsonObject().getAsJsonObject("function");
      assertTrue(names.add(fn.get("name").getAsString()));
    }
    assertEquals(Rules.TOOLS, names);
  }

  @Test
  void collectionAndFarmDescribeDifferentCompletionContracts() {
    Map<String, JsonObject> tools = new HashMap<>();
    for (var e : ToolSchemas.all()) {
      var f = e.getAsJsonObject().getAsJsonObject("function");
      tools.put(f.get("name").getAsString(), f);
    }
    assertTrue(tools.containsKey("transport"));
    assertTrue(tools.containsKey("harvest_replant"));
    assertEquals(
        2,
        tools
            .get("collect_items")
            .getAsJsonObject("parameters")
            .getAsJsonObject("properties")
            .getAsJsonObject("mode")
            .getAsJsonArray("enum")
            .size());
    assertTrue(
        tools
            .get("work_session")
            .getAsJsonObject("parameters")
            .getAsJsonArray("required")
            .asList()
            .stream()
            .anyMatch(x -> x.getAsString().equals("steps")));
  }

  @Test
  void miningAdvertisesItsActualGoalAndExecutionChoices() {
    JsonObject mining = null;
    for (var tool : ToolSchemas.all()) {
      var function = tool.getAsJsonObject().getAsJsonObject("function");
      if (function.get("name").getAsString().equals("mine_expedition")) mining = function;
    }
    assertNotNull(mining);
    var properties = mining.getAsJsonObject("parameters").getAsJsonObject("properties");
    assertEquals(3, properties.getAsJsonObject("goal").getAsJsonArray("enum").size());
    assertEquals(3, properties.getAsJsonObject("mode").getAsJsonArray("enum").size());
    assertEquals(2, properties.getAsJsonObject("terrain").getAsJsonArray("enum").size());
    assertFalse(Rules.WRITE.contains("mining_status"));
    assertTrue(SessionPlan.TOOLS.contains("mine_expedition"));
  }

  @Test
  void fullInventoryAndIncompleteSamplingNeverProveSweepClear() {
    assertTrue(PickupCapacity.sweepClear(0, false, false));
    assertFalse(PickupCapacity.sweepClear(0, false, true));
    assertFalse(PickupCapacity.sweepClear(1, false, false));
    assertFalse(PickupCapacity.sweepClear(0, true, false));
  }

  @Test
  void terraformToolsAreRegisteredWithExpectedWriteFlags() {
    assertTrue(Rules.TOOLS.contains("terraform_preview"));
    assertTrue(Rules.TOOLS.contains("terraform_run"));
    assertTrue(Rules.TOOLS.contains("terraform_control"));
    assertFalse(Rules.WRITE.contains("terraform_preview"));
    assertTrue(Rules.WRITE.contains("terraform_run"));
    assertTrue(Rules.WRITE.contains("terraform_control"));
    assertTrue(SessionPlan.TOOLS.contains("terraform_run"));
  }

  @Test
  void p1DeepSeekContractsTightenTenToolsWithoutMutatingGlobalSchemas() {
    JsonArray baseBefore = ToolSchemas.all();
    JsonArray strictAll = ToolSchemas.deepSeekContractView(baseBefore);
    assertEquals(220, strictAll.size());

    Map<String, JsonObject> baseMap = byName(baseBefore);
    Map<String, JsonObject> strictMap = byName(strictAll);

    // Base generic schema remains unchanged (e.g. fetch count has no maximum property)
    assertFalse(baseMap.get("fetch").getAsJsonObject("parameters").has("additionalProperties"));
    assertFalse(
        baseMap
            .get("fetch")
            .getAsJsonObject("parameters")
            .getAsJsonObject("properties")
            .getAsJsonObject("count")
            .has("maximum"));

    // DeepSeek contract view tightens the 10 high-frequency tools
    for (String tool :
        List.of(
            "observe_compact",
            "fetch",
            "deposit",
            "run_order",
            "task_result",
            "mine_expedition",
            "go_to",
            "click_slot",
            "gui_put_role",
            "gui_take_role",
            "select_tool_profile")) {
      JsonObject params = strictMap.get(tool).getAsJsonObject("parameters");
      assertFalse(params.get("additionalProperties").getAsBoolean(), "additionalProperties=false for " + tool);
    }
    assertEquals(
        2304,
        strictMap
            .get("fetch")
            .getAsJsonObject("parameters")
            .getAsJsonObject("properties")
            .getAsJsonObject("count")
            .get("maximum")
            .getAsInt());
    assertTrue(
        strictMap
            .get("run_order")
            .getAsJsonObject("parameters")
            .getAsJsonObject("properties")
            .getAsJsonObject("kind")
            .has("enum"));
  }

  @Test
  void p1BatchValidatorRejectsEnumBoundaryUnknownFieldAndOutOfMenuWithZeroPartialExec() {
    JsonArray menu =
        ToolMenu.select(ToolSchemas.all(), "sess_val", "制作并交付八块铁锭", Set.of(), true);
    Map<String, JsonObject> announced = ToolContractValidator.indexAnnouncedSchemas(menu);

    // 1. Valid call + out-of-menu call in the SAME batch -> entire batch rejected!
    JsonArray mixedMenuBatch =
        JsonParser.parseString(
                "["
                    + "{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"fetch\",\"arguments\":\"{\\\"object\\\":\\\"chest_1\\\",\\\"item\\\":\\\"minecraft:iron_ingot\\\",\\\"count\\\":8}\"}},"
                    + "{\"id\":\"c2\",\"type\":\"function\",\"function\":{\"name\":\"farm_cycle\",\"arguments\":\"{}\"}}"
                    + "]")
            .getAsJsonArray();
    var outOfMenu = ToolContractValidator.validateBatch(mixedMenuBatch, announced, Set.of(), true);
    assertFalse(outOfMenu.ok());
    assertEquals("TOOL_NOT_IN_MENU", outOfMenu.errorCode());
    assertTrue(outOfMenu.hint().contains("select_tool_profile"));

    // 2. Enum boundary violation on run_order.kind
    JsonArray badEnum =
        JsonParser.parseString(
                "[{\"id\":\"c3\",\"type\":\"function\",\"function\":{\"name\":\"run_order\",\"arguments\":\"{\\\"kind\\\":\\\"teleport\\\",\\\"item\\\":\\\"minecraft:iron_ingot\\\",\\\"count\\\":8}\"}}]")
            .getAsJsonArray();
    var enumRes = ToolContractValidator.validateBatch(badEnum, announced, Set.of(), true);
    assertFalse(enumRes.ok());
    assertEquals("ENUM_OUT_OF_RANGE", enumRes.errorCode());

    // 3. Unknown extra field rejected when additionalProperties=false
    JsonArray extraField =
        JsonParser.parseString(
                "[{\"id\":\"c4\",\"type\":\"function\",\"function\":{\"name\":\"fetch\",\"arguments\":\"{\\\"place\\\":\\\"箱子\\\",\\\"item\\\":\\\"minecraft:iron_ingot\\\",\\\"count\\\":8,\\\"magic\\\":true}\"}}]")
            .getAsJsonArray();
    var extraRes = ToolContractValidator.validateBatch(extraField, announced, Set.of(), true);
    assertFalse(extraRes.ok());
    assertEquals("UNKNOWN_FIELD", extraRes.errorCode());
    assertNotNull(extraRes.minimalExample());

    // 4. smelt without input fails cross-field check; valid smelt passes!
    JsonArray smeltNoInput =
        JsonParser.parseString(
                "[{\"id\":\"c5\",\"type\":\"function\",\"function\":{\"name\":\"run_order\",\"arguments\":\"{\\\"kind\\\":\\\"smelt\\\",\\\"item\\\":\\\"minecraft:iron_ingot\\\",\\\"count\\\":8,\\\"destination\\\":\\\"交付箱\\\"}\"}}]")
            .getAsJsonArray();
    assertEquals(
        "INVALID_CONTRACT",
        ToolContractValidator.validateBatch(smeltNoInput, announced, Set.of(), true).errorCode());

    JsonArray validSmelt =
        JsonParser.parseString(
                "[{\"id\":\"c6\",\"type\":\"function\",\"function\":{\"name\":\"run_order\",\"arguments\":\"{\\\"kind\\\":\\\"smelt\\\",\\\"input\\\":\\\"minecraft:raw_iron\\\",\\\"item\\\":\\\"minecraft:iron_ingot\\\",\\\"count\\\":8,\\\"destination\\\":\\\"交付箱\\\"}\"}}]")
            .getAsJsonArray();
    assertTrue(ToolContractValidator.validateBatch(validSmelt, announced, Set.of(), true).ok());
  }

  @Test
  void p1MixedBatchValidWritePlusMissingSourceOrderExecutesZeroAndPreservesItemMetadata() {
    var prodMenu =
        ToolMenu.select(ToolSchemas.all(), "sess_b4", "制作并交付八块铁锭", Set.of(), true);
    Map<String, JsonObject> prodSchemas = ToolContractValidator.indexAnnouncedSchemas(prodMenu);

    // 1. Valid fetch + run_order(kind=supply) MISSING source -> entire batch rejected, zero exec!
    JsonArray mixedBad =
        JsonParser.parseString(
                "["
                    + "{\"id\":\"call_ok_fetch\",\"type\":\"function\",\"function\":{\"name\":\"fetch\",\"arguments\":\"{\\\"place\\\":\\\"仓库\\\",\\\"item\\\":\\\"minecraft:iron_ingot\\\",\\\"count\\\":8}\"}},"
                    + "{\"id\":\"call_bad_order\",\"type\":\"function\",\"function\":{\"name\":\"run_order\",\"arguments\":\"{\\\"kind\\\":\\\"supply\\\",\\\"item\\\":\\\"minecraft:iron_ingot\\\",\\\"count\\\":8,\\\"destination\\\":\\\"交付箱\\\"}\"}}"
                    + "]")
            .getAsJsonArray();
    var res = ToolContractValidator.validateBatch(mixedBad, prodSchemas, Set.of(), true);
    assertFalse(res.ok());
    assertEquals("INVALID_CONTRACT", res.errorCode());
    assertEquals("run_order", res.failedTool());
    assertEquals("call_bad_order", res.failedCallId());

    // First item keeps its own tool=fetch & call_id=call_ok_fetch AND records which call aborted the batch!
    JsonObject item1Receipt = res.toRejectedReceipt("call_ok_fetch", "fetch");
    assertEquals("fetch", item1Receipt.get("tool").getAsString());
    assertEquals("call_ok_fetch", item1Receipt.get("call_id").getAsString());
    assertEquals("run_order", item1Receipt.get("failed_tool").getAsString());
    assertEquals("call_bad_order", item1Receipt.get("failed_call_id").getAsString());
    assertTrue(item1Receipt.get("batch_aborted").getAsBoolean());
    assertFalse(item1Receipt.get("executed").getAsBoolean());

    // 2. low > count rejected before dispatch
    JsonArray badLow =
        JsonParser.parseString(
                "[{\"id\":\"c_low\",\"type\":\"function\",\"function\":{\"name\":\"run_order\",\"arguments\":\"{\\\"kind\\\":\\\"stock\\\",\\\"item\\\":\\\"minecraft:iron_ingot\\\",\\\"count\\\":8,\\\"low\\\":16,\\\"source\\\":\\\"仓库\\\",\\\"destination\\\":\\\"备料箱\\\"}\"}}]")
            .getAsJsonArray();
    assertFalse(ToolContractValidator.validateBatch(badLow, prodSchemas, Set.of(), true).ok());

    // 3. click_slot with ONLY gui_view (without view_id) MUST PASS in DeepSeek contract view!
    var guiMenu = ToolMenu.select(ToolSchemas.all(), "sess_gui", "打开GUI界面点击按钮", Set.of(), true);
    Map<String, JsonObject> guiSchemas = ToolContractValidator.indexAnnouncedSchemas(guiMenu);
    JsonArray clickWithGuiView =
        JsonParser.parseString(
                "[{\"id\":\"c_gui\",\"type\":\"function\",\"function\":{\"name\":\"click_slot\",\"arguments\":\"{\\\"slot\\\":2,\\\"menu_id\\\":1,\\\"menu_state_id\\\":1,\\\"gui_view\\\":7,\\\"type\\\":\\\"PICKUP\\\"}\"}}]")
            .getAsJsonArray();
    assertTrue(ToolContractValidator.validateBatch(clickWithGuiView, guiSchemas, Set.of(), true).ok());

    // click_slot with neither view_id nor gui_view fails cleanly
    JsonArray clickNoView =
        JsonParser.parseString(
                "[{\"id\":\"c_gui_no\",\"type\":\"function\",\"function\":{\"name\":\"click_slot\",\"arguments\":\"{\\\"slot\\\":2,\\\"menu_id\\\":1,\\\"menu_state_id\\\":1}\"}}]")
            .getAsJsonArray();
    assertEquals(
        "MISSING_VIEW_ID",
        ToolContractValidator.validateBatch(clickNoView, guiSchemas, Set.of(), true).errorCode());
  }

  private static Map<String, JsonObject> byName(JsonArray tools) {
    Map<String, JsonObject> m = new HashMap<>();
    for (var e : tools) {
      var f = e.getAsJsonObject().getAsJsonObject("function");
      m.put(f.get("name").getAsString(), f);
    }
    return m;
  }
}
