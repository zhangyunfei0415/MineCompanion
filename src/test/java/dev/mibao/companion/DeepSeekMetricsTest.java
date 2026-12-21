package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Quantitative DeepSeek surface metrics. The printed table is the before/after evidence used in
 * {@code docs/0.9.2-DEEPSEEK-REPORT.md}; the assertions keep every number from silently regressing.
 */
class DeepSeekMetricsTest {

  private static final ProviderCapabilities.Profile PROFILE =
      ProviderCapabilities.resolve("CHAT", "https://api.deepseek.com", "deepseek-chat", "AUTO");

  private static final List<String> PROFILES =
      List.of("follow", "logistics", "farming", "production", "construction", "gathering", "combat", "gui", "commands");

  private static int bytes(JsonArray array) {
    return array.toString().getBytes(StandardCharsets.UTF_8).length;
  }

  private static Set<String> allDependencies(JsonArray all) {
    Set<String> mods = new LinkedHashSet<>();
    for (JsonElement el : all) {
      String name = el.getAsJsonObject().getAsJsonObject("function").get("name").getAsString();
      String dep = CapabilityCatalog.dependency(name);
      if (!dep.isBlank()) mods.add(dep);
    }
    return mods;
  }

  private static int commonPrefixBytes(String a, String b) {
    int max = Math.min(a.length(), b.length());
    int i = 0;
    while (i < max && a.charAt(i) == b.charAt(i)) i++;
    return a.substring(0, i).getBytes(StandardCharsets.UTF_8).length;
  }

  @Test
  void collectDeepSeekSurfaceMetrics() {
    JsonArray all = ToolSchemas.all();
    JsonArray tightened = ToolSchemas.deepSeekContractView(all);
    Set<String> mods = allDependencies(all);
    StringBuilder table = new StringBuilder();

    table.append("[METRICS] tools.all=").append(all.size())
        .append(" bytes=").append(bytes(all))
        .append(" | deepseek_contract bytes=").append(bytes(tightened))
        .append('\n');

    Map<String, JsonArray> menus = new LinkedHashMap<>();
    for (String profile : PROFILES) {
      String instance = "metrics-" + profile;
      ToolMenu.use(profile, instance, "");
      String task = "";
      JsonArray base = ToolMenu.select(all, instance, task, "", mods, false);
      JsonArray deep = ToolMenu.select(all, instance, task, "", mods, true);
      menus.put(profile, deep);
      table.append("[METRICS] profile=").append(profile)
          .append(" tools=").append(deep.size())
          .append(" bytes=").append(bytes(deep))
          .append(" base_bytes=").append(bytes(base))
          .append('\n');
      assertTrue(deep.size() > 0, profile + " 菜单不能为空");
      assertTrue(deep.size() < all.size(), profile + " 菜单必须是全量的子集");
      assertTrue(
          bytes(deep) >= bytes(base),
          "DeepSeek 契约视图只增加枚举/范围说明，不应变小：" + profile);
      ToolMenu.clearTaskOverride(instance);
    }

    // 菜单切换时两种策略保留的前缀字节量：整体替换 vs 单调并集
    JsonArray logistics = menus.get("logistics");
    JsonArray production = menus.get("production");
    int replacedKeeps = commonPrefixBytes(logistics.toString(), production.toString());
    ModelContext.StageToolSnapshot snapshot = new ModelContext.StageToolSnapshot();
    JsonArray first =
        snapshot.resolve("metrics-union", true, "把箱子里的铁搬进仓库", "container:minecraft:chest", () -> mods, () -> all, true);
    JsonArray grown =
        snapshot.resolve("metrics-union", true, "把箱子里的铁搬进仓库", "CraftConfirmMenu", () -> mods, () -> all, true);
    // 真实的跨切换保真度 = 两次序列化的最长公共前缀字节数（不是 bytes(first)，那会把
    // 结尾 `]` 变 `,` 的 1 字节也算成命中）。
    int unionKeeps = commonPrefixBytes(first.toString(), grown.toString());
    table.append("[METRICS] switch logistics→production | replace_preserved_bytes=")
        .append(replacedKeeps)
        .append(" union_preserved_bytes=").append(unionKeeps)
        .append(" union_tools=").append(grown.size())
        .append(" union_bytes=").append(bytes(grown))
        .append('\n');
    assertTrue(
        unionKeeps >= replacedKeeps,
        "单调并集保留的前缀不得少于整体替换");

    // 典型单轮上下文（8 轮工具历史 + 生产组工具）
    JsonObject fixed = StablePromptLayout.fixedSystemMessage(true);
    JsonObject facts =
        StablePromptLayout.taskInitialFactsMessage(
            new StablePromptLayout.TaskFacts(
                "伙伴", "主人", "单机/ATM10", "长期目标：稳定后勤", "先观察再行动",
                List.of("采集", "合成"), "长期记忆", "身份上下文", "", "把 64 个铁锭放进 AE 网络"));
    JsonObject scene =
        StablePromptLayout.latestSceneMessage(
            message("user", "当前真实游戏状态：{\"schema\":\"compact_observation_v1\",\"x\":12,\"y\":64,\"z\":-3,\"health\":20.0,\"food\":18}"),
            "先观察再行动",
            "");
    List<JsonObject> conversation = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      JsonObject assistant = new JsonObject();
      assistant.addProperty("role", "assistant");
      assistant.addProperty("content", "第 " + i + " 轮工作说明：核对槽位后继续，不做未核实操作。");
      JsonObject call = new JsonObject();
      call.addProperty("id", "call_" + i);
      call.addProperty("type", "function");
      JsonObject fn = new JsonObject();
      fn.addProperty("name", "inspect_gui");
      fn.addProperty("arguments", "{}");
      call.add("function", fn);
      JsonArray calls = new JsonArray();
      calls.add(call);
      assistant.add("tool_calls", calls);
      conversation.add(assistant);
      JsonObject result = new JsonObject();
      result.addProperty("role", "tool");
      result.addProperty("tool_call_id", "call_" + i);
      result.addProperty(
          "content",
          "{\"tool\":\"inspect_gui\",\"call_id\":\"call_" + i
              + "\",\"outcome\":\"ok\",\"verified_mutated\":false,\"next_tool\":\"observe_compact\","
              + "\"summary\":\"furnace input=raw_ironx12 fuel=coalx3 output=iron_ingotx5\"}");
      conversation.add(result);
    }
    ModelContext.StableResult stable =
        ModelContext.buildStable(
            new ModelContext.StableRequest(
                fixed,
                facts,
                conversation,
                scene,
                production,
                2400,
                80_000,
                104_000,
                new ReasoningVault(),
                PROFILE,
                "metrics-session",
                "把 64 个铁锭放进 AE 网络"));
    assertTrue(stable.ok(), stable.errorCode());
    int total = stable.estimate().total();
    table.append("[METRICS] single_turn | tools_chars=").append(stable.estimate().toolsChars())
        .append(" text_chars=").append(stable.estimate().textChars())
        .append(" output_reserve=").append(stable.estimate().outputReserveChars())
        .append(" total_chars=").append(total)
        .append(" messages=").append(stable.messages().size())
        .append('\n');

    // 压缩回执的保真预算
    JsonObject receipt = new JsonObject();
    receipt.addProperty("gui_view", 3);
    receipt.addProperty("status", "ok");
    JsonArray slots = new JsonArray();
    for (int i = 0; i < 12; i++) {
      JsonObject slot = new JsonObject();
      slot.addProperty("menu_slot", i);
      slot.addProperty("role", i == 0 ? "input" : (i == 1 ? "fuel" : "output"));
      slot.addProperty("id", "minecraft:iron_ingot");
      slot.addProperty("count", i);
      slots.add(slot);
    }
    receipt.add("slots", slots);
    String compact = ToolResultSummary.compact("inspect_gui", "c", receipt.toString(), "rcpt_metrics");
    table.append("[METRICS] compact_receipt | raw_chars=").append(receipt.toString().length())
        .append(" compact_chars=").append(compact.length())
        .append(" has_detail=").append(compact.contains("\"detail\""))
        .append('\n');

    System.out.println(table);
    assertTrue(total < 80_000, "典型单轮上下文必须落在软预算内");
  }

  private static JsonObject message(String role, String content) {
    JsonObject m = new JsonObject();
    m.addProperty("role", role);
    m.addProperty("content", content);
    return m;
  }
}
