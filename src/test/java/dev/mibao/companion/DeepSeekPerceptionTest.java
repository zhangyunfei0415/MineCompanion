package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * DeepSeek perception budget regressions. Every receipt shape here mirrors the real producer:
 * {@code Actions.item()} empty slots, JEI lookup rows, JEI recipe slot views, blueprint bills of
 * materials, {@code query_world} objects and {@code inspect_block} loaded flags.
 */
class DeepSeekPerceptionTest {

  /** Actions.describeSlot / Actions.item shape, including the real empty-slot encoding. */
  private static JsonObject gameplaySlot(int index, String role, String id, int count) {
    JsonObject s = new JsonObject();
    s.addProperty("id", id);
    s.addProperty("count", count);
    if (count > 0) {
      s.addProperty("name", id);
      s.addProperty("fingerprint", "fp_" + id + "_" + count);
    }
    s.addProperty("menu_slot", index);
    s.addProperty("role", role);
    s.addProperty("player_inventory", role.startsWith("player_"));
    s.addProperty("container_slot", index);
    s.addProperty("slot_class", "net.minecraft.world.inventory.Slot");
    s.addProperty("can_pickup", true);
    s.addProperty("max_stack", 64);
    return s;
  }

  private static JsonObject emptySlot(int index, String role) {
    return gameplaySlot(index, role, "minecraft:air", 0);
  }

  @Test
  void airSlotsNeverDisplaceRealItems() {
    JsonObject receipt = new JsonObject();
    receipt.addProperty("gui_view", 11);
    receipt.addProperty("menu_kind", "chest");
    receipt.addProperty("total_slots", 27);
    JsonArray slots = new JsonArray();
    // 真实空箱子：前 10 格是 minecraft:air + count 0 + role=unclassified，真实物品在第 11-13 格
    for (int i = 0; i < 10; i++) {
      slots.add(emptySlot(i, i < 9 ? "unclassified" : "player_inventory"));
    }
    slots.add(gameplaySlot(10, "unclassified", "minecraft:raw_iron", 12));
    slots.add(gameplaySlot(11, "unclassified", "minecraft:coal", 3));
    slots.add(gameplaySlot(12, "player_inventory", "minecraft:iron_ingot", 5));
    receipt.add("slots", slots);

    String compact =
        ToolResultSummary.compact("inspect_gui", "call-air", receipt.toString(), "rcpt_air");
    JsonObject out = JsonParser.parseString(compact).getAsJsonObject();
    String detail = out.get("detail").getAsString();
    assertTrue(detail.contains("10:unclassified=raw_ironx12"), detail);
    assertTrue(detail.contains("11:unclassified=coalx3"), detail);
    assertTrue(detail.contains("12:player_inventory=iron_ingotx5"), detail);
    assertFalse(detail.contains("air"), "空槽绝不能占用预算：" + detail);
    assertFalse(detail.contains("=empty"), "空箱子的 unclassified/玩家槽不应留空标记：" + detail);
  }

  @Test
  void emptyMachineKeepsFunctionalSlotIndicesButNotPlayerSlots() {
    JsonObject receipt = new JsonObject();
    receipt.addProperty("gui_view", 4);
    JsonArray slots = new JsonArray();
    slots.add(emptySlot(0, "smelting_input"));
    slots.add(emptySlot(1, "fuel"));
    slots.add(emptySlot(2, "output"));
    for (int i = 3; i < 39; i++) slots.add(emptySlot(i, "player_inventory"));
    receipt.add("slots", slots);

    String compact =
        ToolResultSummary.compact("inspect_gui", "call-empty", receipt.toString(), "rcpt_empty");
    String detail =
        JsonParser.parseString(compact).getAsJsonObject().get("detail").getAsString();
    assertTrue(
        detail.contains("0:smelting_input=empty"), "空机器必须给出功能槽号，避免模型盲猜：" + detail);
    assertTrue(detail.contains("1:fuel=empty"), detail);
    assertTrue(detail.contains("2:output=empty"), detail);
    assertFalse(detail.contains("player_inventory=empty"), "玩家背包空槽是纯噪音：" + detail);
  }

  @Test
  void jeiLookupKeepsTokenSoRecipeDetailsNeedsNoSecondLookup() {
    // JeiCompanionPlugin.java:185-191 的真实行
    JsonObject receipt = new JsonObject();
    JsonArray recipes = new JsonArray();
    for (int i = 0; i < 3; i++) {
      JsonObject row = new JsonObject();
      row.addProperty("token", "jei:7:1a2b3c4d-0000-4000-8000-00000000000" + i);
      row.addProperty("category", "minecraft:crafting");
      row.addProperty("title", "Iron Ingot " + i);
      row.addProperty("recipe_id", "minecraft:iron_ingot_from_nuggets_" + i);
      row.addProperty("source", "JEI definition; use recipe_details for slots and conditions");
      recipes.add(row);
    }
    receipt.add("recipes", recipes);
    receipt.add("errors", new JsonArray());

    String compact =
        ToolResultSummary.compact("lookup_recipes", "call-jei", receipt.toString(), "rcpt_jei");
    String detail =
        JsonParser.parseString(compact).getAsJsonObject().get("detail").getAsString();
    assertTrue(detail.contains("Iron Ingot 0"), detail);
    assertTrue(detail.contains("#jei:7:"), "recipe_details 需要 token，不能丢：" + detail);
  }

  @Test
  void jeiRecipeDetailsReadsRoleAndFirstAlternative() {
    // JeiCompanionPlugin.java:270-278 的真实槽位视图
    JsonObject receipt = new JsonObject();
    JsonArray slots = new JsonArray();
    JsonObject input = new JsonObject();
    input.addProperty("role", "INPUT");
    input.addProperty("name", "");
    JsonArray alternatives = new JsonArray();
    JsonObject first = new JsonObject();
    first.addProperty("id", "minecraft:raw_iron");
    first.addProperty("count", 1);
    alternatives.add(first);
    input.add("alternatives", alternatives);
    slots.add(input);
    JsonObject output = new JsonObject();
    output.addProperty("role", "OUTPUT");
    output.addProperty("name", "Iron Ingot");
    output.add("alternatives", new JsonArray());
    slots.add(output);
    receipt.add("slots", slots);
    receipt.addProperty("slot_indices", "JEI recipe display slots; NOT machine menu slot IDs");

    String compact =
        ToolResultSummary.compact("recipe_details", "call-slots", receipt.toString(), "rcpt_slots");
    String detail =
        JsonParser.parseString(compact).getAsJsonObject().get("detail").getAsString();
    assertTrue(detail.contains("INPUT=raw_iron"), detail);
    assertTrue(detail.contains("OUTPUT=Iron Ingot"), detail);
  }

  @Test
  void blueprintMaterialsPrioritiseTheMissingLines() {
    // BlueprintPlanner.BomRow.toJson()
    JsonObject receipt = new JsonObject();
    JsonArray materials = new JsonArray();
    materials.add(material("minecraft:stone", 64, 64, 0, 0));
    materials.add(material("minecraft:iron_ingot", 32, 4, 0, 28));
    materials.add(material("minecraft:oak_planks", 16, 16, 0, 0));
    receipt.add("materials", materials);
    receipt.addProperty("total_missing_items", 28);

    String compact =
        ToolResultSummary.compact("blueprint_inspect", "call-bp", receipt.toString(), "rcpt_bp");
    String detail =
        JsonParser.parseString(compact).getAsJsonObject().get("detail").getAsString();
    assertTrue(detail.contains("iron_ingotx32 missing=28"), detail);
    assertTrue(
        detail.indexOf("iron_ingot") < detail.indexOf("stone"),
        "缺料必须排在最前：" + detail);
  }

  private static JsonObject material(String item, int need, int inBag, int inChests, int missing) {
    JsonObject o = new JsonObject();
    o.addProperty("item", item);
    o.addProperty("need", need);
    o.addProperty("in_bag", inBag);
    o.addProperty("in_base_chests", inChests);
    o.addProperty("missing", missing);
    return o;
  }

  @Test
  void queryWorldObjectsKeepCoordinatesAndUnloadedMarker() {
    JsonObject receipt = new JsonObject();
    receipt.addProperty("total_matching", 2);
    receipt.addProperty("truncated", false);
    JsonArray objects = new JsonArray();
    objects.add(worldObject("minecraft:chest", "箱子", 12, 64, -3, true));
    objects.add(worldObject("minecraft:furnace", "熔炉", -40, 70, 9, false));
    receipt.add("objects", objects);

    String compact =
        ToolResultSummary.compact("query_world", "call-world", receipt.toString(), "rcpt_world");
    String detail =
        JsonParser.parseString(compact).getAsJsonObject().get("detail").getAsString();
    assertTrue(detail.contains("chest@12,64,-3"), detail);
    assertTrue(detail.contains("furnace@-40,70,9!unloaded"), "未加载必须显式标记：" + detail);
    assertTrue(detail.contains("total_matching=2"), detail);
  }

  private static JsonObject worldObject(
      String block, String name, int x, int y, int z, boolean loaded) {
    JsonObject o = new JsonObject();
    o.addProperty("key", "overworld|" + x + "|" + y + "|" + z);
    o.addProperty("block", block);
    o.addProperty("name", name);
    o.addProperty("x", x);
    o.addProperty("y", y);
    o.addProperty("z", z);
    o.addProperty("present", true);
    o.addProperty("loaded_now", loaded);
    o.addProperty("age_ms", 1234);
    return o;
  }

  @Test
  void inspectBlockKeepsLoadedFalseWarning() {
    JsonObject receipt = new JsonObject();
    receipt.addProperty("object", "overworld|100|64|100");
    receipt.addProperty("loaded", false);
    receipt.addProperty("status", "unknown_unloaded; no current block or inventory is known");
    receipt.addProperty("settle_ticks", 2);

    String compact =
        ToolResultSummary.compact("inspect_block", "call-blk", receipt.toString(), "rcpt_blk");
    String detail =
        JsonParser.parseString(compact).getAsJsonObject().get("detail").getAsString();
    assertTrue(detail.contains("loaded=false"), "未加载告警不能被 false 过滤掉：" + detail);
    assertTrue(detail.contains("unknown_unloaded"), detail);
  }

  @Test
  void detailAndWholeReceiptStayInsideTheDocumentedBudget() {
    JsonObject receipt = new JsonObject();
    receipt.addProperty("gui_view", 99);
    JsonArray slots = new JsonArray();
    for (int i = 0; i < 120; i++) {
      slots.add(gameplaySlot(i, "container", "minecraft:deepslate_" + i, i));
    }
    receipt.add("slots", slots);
    receipt.addProperty("status", "ok");

    String compact =
        ToolResultSummary.compact("inspect_gui", "call-big", receipt.toString(), "rcpt_big");
    JsonObject out = JsonParser.parseString(compact).getAsJsonObject();
    assertTrue(
        out.get("detail").getAsString().length() <= ToolResultSummary.MAX_DETAIL_CHARS,
        "detail 必须受 MAX_DETAIL_CHARS 约束");
    assertTrue(
        compact.length() <= ToolResultSummary.MAX_COMPACT_CHARS + 40,
        "整条压缩回执必须接近 900 字上限，实际 " + compact.length());
  }

  @Test
  void receiptQueryResponsesPassThroughUnchanged() {
    JsonObject page = new JsonObject();
    page.addProperty("source", "tool_result_ledger");
    page.addProperty("receipt_ref", "rcpt_x");
    page.addProperty("status", "verified");
    page.addProperty("raw_result", "完整回执正文");
    String raw = page.toString();
    String formatted =
        ToolResultSummary.formatToolResultForHistory(
            "task_result", "call-q", raw, null, "", "session", true);
    assertEquals(raw, formatted, "账本查询回执必须原样下发，不能再被二次包装");
  }

  @Test
  void legalNextActionsFollowTheSceneInsteadOfAFixedList() {
    Set<String> announced =
        new LinkedHashSet<>(
            List.of(
                "inspect_gui",
                "gui_put_role",
                "close_screen",
                "lookup_recipes",
                "run_order",
                "fetch",
                "observe_compact",
                "finish",
                "plan_mining"));
    List<String> screen =
        ObservationCompactor.legalNextActions(announced, "production", "container:minecraft:furnace");
    assertEquals("inspect_gui", screen.get(0), "界面打开时首要动作是读界面：" + screen);
    assertTrue(screen.size() <= 3);

    List<String> mining = ObservationCompactor.legalNextActions(announced, "gathering", "");
    assertEquals("plan_mining", mining.get(0), "采集组应先规划：" + mining);

    List<String> logistics = ObservationCompactor.legalNextActions(announced, "logistics", "");
    assertEquals("run_order", logistics.get(0), "物流组应优先整段下单：" + logistics);

    List<String> empty = ObservationCompactor.legalNextActions(Set.of(), "logistics", "");
    assertEquals(List.of("observe_compact", "finish"), empty);
  }

  @Test
  void domainFingerprintIgnoresClockAndSingleStepMovement() {
    JsonObject obs = new JsonObject();
    obs.addProperty("dimension", "minecraft:overworld");
    obs.addProperty("x", 10);
    obs.addProperty("y", 64);
    obs.addProperty("z", 10);
    obs.addProperty("health", 20.0f);
    obs.addProperty("observed_at_ms", 1000L);
    JsonArray inv = new JsonArray();
    JsonObject item = new JsonObject();
    item.addProperty("item", "minecraft:iron_ingot");
    item.addProperty("count", 5);
    inv.add(item);
    obs.add("inventory", inv);

    String base = ObservationCompactor.computeDomainFingerprint(obs);

    JsonObject stepped = obs.deepCopy();
    stepped.addProperty("x", 11);
    stepped.addProperty("observed_at_ms", 9000L);
    assertEquals(
        base, ObservationCompactor.computeDomainFingerprint(stepped), "走一步/时间流逝不得触发状态变化");

    JsonObject moved = obs.deepCopy();
    moved.addProperty("x", 25);
    assertNotEquals(base, ObservationCompactor.computeDomainFingerprint(moved), "跨量化格必须算变化");

    JsonObject looted = obs.deepCopy();
    looted.getAsJsonArray("inventory").get(0).getAsJsonObject().addProperty("count", 4);
    assertNotEquals(
        base, ObservationCompactor.computeDomainFingerprint(looted), "背包数量变化必须算变化");

    JsonObject damaged = obs.deepCopy();
    damaged.addProperty("health", 12.0f);
    assertNotEquals(
        base, ObservationCompactor.computeDomainFingerprint(damaged), "血量变化必须算变化");
  }

  @Test
  void compactObservationMarksChangedRevisions() {
    JsonObject obs = new JsonObject();
    obs.addProperty("x", 0);
    obs.addProperty("observed_at_ms", 1L);
    var first =
        ObservationCompactor.compact(
            obs, "目标", "步骤", Set.of(), "", List.of("observe_compact"), "", 0L);
    assertTrue(first.stateChanged());
    assertEquals(1L, first.revision());

    var again =
        ObservationCompactor.compact(
            obs, "目标", "步骤", Set.of(), "", List.of("observe_compact"), first.domainFingerprint(), first.revision());
    assertFalse(again.stateChanged(), "指纹一致时必须显式标记未变化");
    assertEquals(first.revision(), again.revision());
  }
}
