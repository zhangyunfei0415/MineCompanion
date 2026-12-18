package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * DeepSeek prefix-cache regressions: the tool array must grow monotonically (append only) across
 * menu switches, repeated identical stages must serialize to identical bytes, and the stable prompt
 * prefix must not drift as the conversation grows.
 */
class DeepSeekCacheTest {

  private static final ProviderCapabilities.Profile PROFILE =
      ProviderCapabilities.resolve("CHAT", "https://api.deepseek.com", "deepseek-chat", "AUTO");

  private static JsonObject msg(String role, String content) {
    JsonObject m = new JsonObject();
    m.addProperty("role", role);
    m.addProperty("content", content);
    return m;
  }

  private static JsonObject call(String id, String name) {
    JsonObject c = new JsonObject();
    c.addProperty("id", id);
    c.addProperty("type", "function");
    JsonObject fn = new JsonObject();
    fn.addProperty("name", name);
    fn.addProperty("arguments", "{}");
    c.add("function", fn);
    return c;
  }

  private static JsonArray arrayOf(JsonObject... items) {
    JsonArray arr = new JsonArray();
    for (JsonObject item : items) arr.add(item);
    return arr;
  }

  private static JsonObject assistantMessage(String id, String name) {
    JsonObject m = new JsonObject();
    m.addProperty("role", "assistant");
    m.addProperty("content", "");
    m.add("tool_calls", arrayOf(call(id, name)));
    return m;
  }

  private static JsonObject toolResult(String id, String content) {
    JsonObject m = new JsonObject();
    m.addProperty("role", "tool");
    m.addProperty("tool_call_id", id);
    m.addProperty("content", content);
    return m;
  }

  /** Every mod id some tool depends on, so the measured menus are not filtered by availability. */
  private static Set<String> allDependencies(JsonArray all) {
    Set<String> mods = new LinkedHashSet<>();
    for (JsonElement el : all) {
      String name =
          el.getAsJsonObject().getAsJsonObject("function").get("name").getAsString();
      String dep = CapabilityCatalog.dependency(name);
      if (!dep.isBlank()) mods.add(dep);
    }
    return mods;
  }

  private static int bytes(JsonArray array) {
    return array.toString().getBytes(StandardCharsets.UTF_8).length;
  }

  private static String serializedPrefix(JsonArray a, int entries) {
    JsonArray head = new JsonArray();
    for (int i = 0; i < entries; i++) head.add(a.get(i).deepCopy());
    return head.toString();
  }

  // ---------------------------------------------------------------- tool array stability

  @Test
  void menuSwitchOnlyAppendsAndKeepsThePreviousPrefix() {    ModelContext.StageToolSnapshot snapshot = new ModelContext.StageToolSnapshot();
    JsonArray all = ToolSchemas.all();
    Set<String> mods = allDependencies(all);
    String task = "把箱子里的铁搬进仓库";

    JsonArray logistics =
        snapshot.resolve(
            "session-cache", true, task, "container:minecraft:chest", () -> mods, () -> all, true);
    assertTrue(logistics.size() > 0);
    String logisticsHead = serializedPrefix(logistics, logistics.size());

    JsonArray production =
        snapshot.resolve(
            "session-cache", true, task, "CraftConfirmMenu", () -> mods, () -> all, true);
    assertTrue(
        production.size() > logistics.size(),
        "生产组应把缺失的工具追加到已冻结集合之后，而不是整体替换");
    assertEquals(
        logisticsHead,
        serializedPrefix(production, logistics.size()),
        "已公布的工具前缀必须逐字节不变，否则 DeepSeek 前缀缓存从第一个工具起失效");

    // 关闭 AE 界面回到物流组：工具集不得收缩，字节必须完全一致
    JsonArray back =
        snapshot.resolve(
            "session-cache", true, task, "container:minecraft:chest", () -> mods, () -> all, true);
    assertEquals(
        production.toString(), back.toString(), "回到旧工具组时不得重写 tools[]");

    // 同一阶段重复解析必须是同一份字节
    JsonArray again =
        snapshot.resolve(
            "session-cache", true, task, "container:minecraft:chest", () -> mods, () -> all, true);
    assertEquals(back.toString(), again.toString());
  }

  @Test
  void repeatedHighFrequencyContainerTogglingNeverRewritesTools() {
    ModelContext.StageToolSnapshot snapshot = new ModelContext.StageToolSnapshot();
    JsonArray all = ToolSchemas.all();
    Set<String> mods = allDependencies(all);
    String task = "把箱子里的铁搬进仓库";
    JsonArray first =
        snapshot.resolve("toggle", true, task, "container:minecraft:chest", () -> mods, () -> all, true);
    // 第一次进入 AE 会扩容一次（合理的增量扩容）
    JsonArray afterAe =
        snapshot.resolve("toggle", true, task, "CraftConfirmMenu", () -> mods, () -> all, true);
    int switchesAfterFirstGrowth = snapshot.switchCount();
    assertEquals(1, switchesAfterFirstGrowth, "只有真实的工具集扩容才记一次切换");

    for (int i = 0; i < 6; i++) {
      String kind = i % 2 == 0 ? "container:minecraft:chest" : "CraftConfirmMenu";
      JsonArray next =
          snapshot.resolve("toggle", true, task, kind, () -> mods, () -> all, true);
      assertEquals(afterAe.toString(), next.toString(), "第 " + (i + 2) + " 次切换不得改变 tools[]");
    }
    assertEquals(
        switchesAfterFirstGrowth,
        snapshot.switchCount(),
        "工具集没有变化时不得再记录菜单切换（模型可见提示只应在真实变化时出现）");
    assertFalse(first.isEmpty());
  }

  @Test
  void menuSwitchNoteDoesNotClaimOldToolsBecameInvalidWhenOnlyGrowing() {
    ModelContext.StageToolSnapshot snapshot = new ModelContext.StageToolSnapshot();
    JsonArray all = ToolSchemas.all();
    Set<String> mods = allDependencies(all);
    String task = "把箱子里的铁搬进仓库";
    snapshot.resolve("note", true, task, "container:minecraft:chest", () -> mods, () -> all, true);
    assertEquals("", snapshot.switchNote(), "初始冻结不算切换，不应产生模型可见提示");

    snapshot.resolve("note", true, task, "CraftConfirmMenu", () -> mods, () -> all, true);
    String note = snapshot.switchNote();
    assertTrue(note.contains("menu_context_switch"), note);
    assertTrue(note.contains("仍然可用"), note);
    assertFalse(note.contains("失效"), "只增不减的扩容不能让模型以为旧工具不能用：" + note);
  }

  @Test
  void explicitProfileRequestCanShrinkAnOverBudgetUnion() {
    ModelContext.StageToolSnapshot snapshot = new ModelContext.StageToolSnapshot();
    JsonArray all = ToolSchemas.all();
    Set<String> mods = allDependencies(all);
    String session = "shrink-session";
    String task = "把箱子里的铁搬进仓库";

    ToolMenu.use("all", session, task);
    JsonArray everything =
        snapshot.resolve(session, true, task, "", () -> mods, () -> all, true);
    assertTrue(everything.size() > 200, "显式 all 应展开全部工具");

    // 显式切回窄组：并集已超过 MAX_UNION_CHARS，必须真正缩回而不是永远返回 all
    ToolMenu.use("logistics", session, task);
    JsonArray shrunken = snapshot.resolve(session, true, task, "", () -> mods, () -> all, true);
    assertTrue(
        shrunken.size() < 80,
        "显式切回物流组必须恢复瘦身能力，实际 " + shrunken.size() + " 个工具");
    ModelContext.MenuSwitch lastSwitch =
        snapshot.switchHistory().get(snapshot.switchHistory().size() - 1);
    assertEquals("explicit_shrink", lastSwitch.reason());
    // 显式 auto 同样能收回
    ToolMenu.use("all", session, task);
    snapshot.resolve(session, true, task, "", () -> mods, () -> all, true);
    ToolMenu.use("auto", session, task);
    JsonArray autoShrunk = snapshot.resolve(session, true, task, "", () -> mods, () -> all, true);
    assertTrue(autoShrunk.size() < 80, "auto 也应恢复自动路由的窄菜单");
    ToolMenu.clearTaskOverride(session);
  }

  @Test
  void destructiveSwitchIsMarkedForTheModelAndAppendIsSilent() {
    ModelContext.StageToolSnapshot snapshot = new ModelContext.StageToolSnapshot();
    JsonArray all = ToolSchemas.all();
    Set<String> mods = allDependencies(all);
    String session = "destructive-session";
    String task = "把箱子里的铁搬进仓库";

    snapshot.resolve(session, true, task, "", () -> mods, () -> all, true);
    snapshot.resolve(session, true, task, "CraftConfirmMenu", () -> mods, () -> all, true);
    assertTrue(snapshot.switchNote().contains("仍然可用"), snapshot.switchNote());
    assertFalse(
        snapshot.lastSwitchDestructive(),
        "只增不减的扩容不能让模型以为旧工具失效，runtime note 必须保持安静");

    ToolMenu.use("all", session, task);
    snapshot.resolve(session, true, task, "", () -> mods, () -> all, true);
    ToolMenu.use("logistics", session, task);
    snapshot.resolve(session, true, task, "", () -> mods, () -> all, true);
    assertTrue(snapshot.lastSwitchDestructive(), "显式收缩是破坏性替换，必须通知模型");
    assertTrue(snapshot.switchNote().contains("可能已失效"), snapshot.switchNote());
    ToolMenu.clearTaskOverride(session);
  }

  @Test
  void unionOverflowIsDestructiveAndReachesTheModelVisibleNote() {
    ModelContext.StageToolSnapshot snapshot = new ModelContext.StageToolSnapshot();
    JsonArray all = ToolSchemas.all();
    Set<String> mods = allDependencies(all);
    String session = "overflow-session";
    String task = "把箱子里的铁搬进仓库";
    List<String> chain =
        List.of(
            "logistics",
            "production",
            "gui",
            "construction",
            "gathering",
            "farming",
            "follow",
            "combat",
            "commands",
            "production",
            "gui",
            "construction");

    boolean overflow = false;
    boolean destructiveAtOverflow = false;
    for (String profile : chain) {
      ToolMenu.use(profile, session, task);
      snapshot.resolve(session, true, task, "", () -> mods, () -> all, true);
      ModelContext.MenuSwitch last =
          snapshot.switchHistory().get(snapshot.switchHistory().size() - 1);
      if ("menu_union_overflow".equals(last.reason())) {
        overflow = true;
        destructiveAtOverflow = snapshot.lastSwitchDestructive();
        break;
      }
    }
    ToolMenu.clearTaskOverride(session);
    assertTrue(overflow, "串联切换多个工具组最终必须触发并集上限保护，而不是无限膨胀");
    assertTrue(destructiveAtOverflow, "并集溢出会移除已公布工具，必须标记为破坏性切换");

    // 模型可见：Agent 只在破坏性切换时把 switchNote 注入 latest scene
    String note = snapshot.switchNote();
    assertFalse(note.isBlank());
    JsonObject scene =
        StablePromptLayout.latestSceneMessage(
            com.google.gson.JsonParser.parseString("{\"role\":\"user\",\"content\":\"现场\"}")
                .getAsJsonObject(),
            note,
            "");
    assertTrue(
        scene.get("content").getAsString().contains("可能已失效"),
        "破坏性切换必须让模型知道旧工具已更新：" + scene);
  }

  @Test
  void miningPlannerRemainsDiscoverableOutsideTheCommonPrefix() {
    JsonArray all = ToolSchemas.all();
    Set<String> mods = allDependencies(all);
    assertEquals("gathering", ToolMenu.suggestedProfileForTool("plan_mining"));
    for (String task : List.of("挖 64 个铁矿", "plan_mining", "Mine iron ore", "把箱子里的铁搬进仓库")) {
      JsonArray menu = ToolMenu.select(all, "", task, "", mods, true);
      boolean found = false;
      for (JsonElement el : menu) {
        String name = el.getAsJsonObject().getAsJsonObject("function").get("name").getAsString();
        if (name.equals("plan_mining")) found = true;
      }
      assertEquals(!task.contains("仓库"), found, task);
    }
  }

  @Test
  void toolOrderIsDeterministicAcrossRepeatedSelection() {
    JsonArray all = ToolSchemas.all();
    Set<String> mods = allDependencies(all);
    JsonArray a = ToolMenu.select(all, "", "把箱子里的铁搬进仓库", "container:minecraft:chest", mods, true);
    JsonArray b = ToolMenu.select(all, "", "把箱子里的铁搬进仓库", "container:minecraft:chest", mods, true);
    assertEquals(a.toString(), b.toString(), "同样的输入必须产生同样的工具序列");
    assertEquals(ToolMenu.signature(a), ToolMenu.signature(b));
  }

  // ---------------------------------------------------------------- stable prefix

  @Test
  void fixedSystemAndTaskFactsStayByteIdenticalAsHistoryGrows() {
    JsonObject fixedSystem = StablePromptLayout.fixedSystemMessage(true);
    JsonObject facts =
        StablePromptLayout.taskInitialFactsMessage(
            new StablePromptLayout.TaskFacts(
                "小助手", "主人", "单机/世界一", "长期目标", "策略", List.of("采集"), "", "", "", "挖 64 个铁矿"));
    JsonObject scene =
        StablePromptLayout.latestSceneMessage(msg("user", "当前真实游戏状态：{...}"), "策略说明", "");

    List<JsonObject> conversation = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      conversation.add(assistantMessage("c" + i, "observe_compact"));
      conversation.add(toolResult("c" + i, "{\"status\":\"ok\",\"state_revision\":" + (i + 1) + "}"));
    }
    ModelContext.StableResult first = ModelContext.buildStable(request(fixedSystem, facts, conversation, scene));
    assertTrue(first.ok());
    JsonArray firstMessages = first.messages();

    conversation.add(assistantMessage("c3", "observe_compact"));
    conversation.add(toolResult("c3", "{\"status\":\"ok\",\"state_revision\":4}"));
    ModelContext.StableResult second = ModelContext.buildStable(request(fixedSystem, facts, conversation, scene));
    assertTrue(second.ok());
    JsonArray secondMessages = second.messages();

    assertTrue(secondMessages.size() > firstMessages.size());
    for (int i = 0; i < firstMessages.size() - 1; i++) {
      assertEquals(
          firstMessages.get(i).toString(),
          secondMessages.get(i).toString(),
          "历史的增长不得改写更早的消息（第 " + i + " 条），否则前缀缓存失效");
    }
    assertEquals(
        fixedSystem.toString(), secondMessages.get(0).toString(), "固定系统规则必须逐字节稳定");
    assertEquals(facts.toString(), secondMessages.get(1).toString(), "任务初始事实必须逐字节稳定");
  }

  @Test
  void longHistoryCompactsOnlyAtClosedBoundaries() {
    JsonObject fixedSystem = StablePromptLayout.fixedSystemMessage(true);
    JsonObject facts =
        StablePromptLayout.taskInitialFactsMessage(
            new StablePromptLayout.TaskFacts("A", "B", "W", "G", "S", List.of(), "", "", "", "目标"));
    JsonObject scene = StablePromptLayout.latestSceneMessage(msg("user", "当前真实游戏状态：{...}"), "", "");
    List<JsonObject> conversation = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      conversation.add(assistantMessage("h" + i, "observe_compact"));
      conversation.add(
          toolResult("h" + i, "{\"status\":\"ok\",\"payload\":\"" + "x".repeat(4000) + "\"}"));
    }
    ModelContext.StableResult result =
        ModelContext.buildStable(
            new ModelContext.StableRequest(
                fixedSystem,
                facts,
                conversation,
                scene,
                arrayOf(call("t", "observe_compact")),
                2400,
                30_000,
                45_000,
                new ReasoningVault(),
                PROFILE,
                "compact-session",
                "目标"));
    assertTrue(result.ok(), result.errorCode());
    assertTrue(result.checkpointed(), "超预算时必须折叠到闭合边界而不是随机截断");
    JsonArray messages = result.messages();
    assertEquals(fixedSystem.toString(), messages.get(0).toString());
    assertEquals(facts.toString(), messages.get(1).toString());
    assertEquals("user", messages.get(2).getAsJsonObject().get("role").getAsString());
    assertTrue(
        messages.get(2).getAsJsonObject().get("content").getAsString().contains("[CHECKPOINT]"));
    // 未闭合的最后一组必须整组保留
    JsonObject last = messages.get(messages.size() - 2).getAsJsonObject();
    assertEquals("tool", last.get("role").getAsString(), "最后一条工具结果不得被裁掉");
  }

  private static ModelContext.StableRequest request(
      JsonObject fixedSystem,
      JsonObject facts,
      List<JsonObject> conversation,
      JsonObject scene) {
    return new ModelContext.StableRequest(
        fixedSystem,
        facts,
        conversation,
        scene,
        ToolSchemas.all(),
        2400,
        1_000_000,
        1_200_000,
        new ReasoningVault(),
        PROFILE,
        "stable-session",
        "目标");
  }
}
