package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;

/**
 * Stable descriptions shared by local skills, model tools and Harness. No game runtime required.
 */
public final class CapabilityCatalog {
  public static String family(String tool) {
    if (tool.startsWith("explore_")) return "exploration";
    if (tool.startsWith("blueprint_") || tool.startsWith("terraform_") || tool.equals("rollback_journal"))
      return "construction";
    if (tool.equals("policy_whitelist")) return "logistics";
    if (tool.equals("fish")) return "gathering";
    if (tool.equals("illuminate_area")) return "construction";
    if (tool.equals("vehicle_control")) return "movement";
    if (Set.of("run_order", "prepare_bag", "logistics_status", "material_prep").contains(tool))
      return "logistics";
    if (tool.startsWith("ae_") || tool.startsWith("rs_")) return "virtual_storage";
    if (Set.of("game_command", "creative_take", "creative_clear_slot").contains(tool))
      return "test_preparation";
    if (tool.equals("write_sign") || tool.equals("vanilla_menu_select") || tool.equals("inspect_tooltip"))
      return "interface";
    if (tool.startsWith("gui_")
        || Set.of("click_slot", "open_inventory", "close_screen", "wait_menu", "stow_cursor")
            .contains(tool)) return "interface";
    if (tool.equals("ui_profile_draft") || tool.startsWith("bundle_")) return "skills";
    if (tool.equals("demo_summarize")) return "observation";
    if (tool.contains("inventory")
        || Set.of("fetch", "deposit", "transport", "restock", "open_container").contains(tool))
      return "inventory";
    if (Set.of("go_to", "look_at", "press_control").contains(tool)) return "movement";
    if (Set.of(
            "press_key",
            "use_hand",
            "use_crosshair",
            "interact_block",
            "use_block",
            "use_item_on_block",
            "configure_pipe",
            "select_slot",
            "use_entity")
        .contains(tool)) return "interaction";
    if (tool.contains("craft") || tool.contains("smelt") || tool.equals("brew_batch")
        || tool.equals("enchant_item") || tool.equals("anvil_item")
        || tool.equals("prepare_workshop"))
      return "production";
    if (tool.contains("crop") || tool.contains("farm") || tool.contains("harvest"))
      return "farming";
    if (Set.of("break_block", "attack_block", "plan_mining", "preview_mining_route",
        "excavate_mine_route", "mining_status").contains(tool)) return "gathering";
    if (Set.of("swim_out", "unstick").contains(tool)) return "movement";
    if (tool.startsWith("mine") || tool.equals("chop_wood") || tool.startsWith("collect"))
      return "gathering";
    if (tool.equals("hunt_mobs")) return "combat";
    if (tool.contains("recipe") || tool.equals("search_items")) return "recipes";
    if (tool.contains("library") || tool.contains("skill")) return "skills";
    return "observation";
  }

  static boolean mutates(String tool, JsonObject args) {
    if ("material_prep".equals(tool)) return !MaterialPrepArgs.isReadOnly(args);
    if (tool != null && tool.startsWith("blueprint_")) return BlueprintOperations.recordsChange(tool, args);
    return mutates(tool);
  }

  public static boolean mutates(String tool) {
    return Set.of(
            "run_order",
            "prepare_bag",
            "resume_order",
            "blueprint_build",
            "terraform_run",
            "terraform_control",
            "rollback_journal",
            "policy_whitelist")
        .contains(tool)
        || Rules.WRITE.contains(tool)
        || Set.of(
                "select_slot",
                "open_inventory",
                "close_screen",
                "use_entity",
                "drop_inventory",
                "run_library_skill",
                "run_skill",
                "run_preset",
                "work_session",
                "farm_cycle",
                "craft_item",
                "smelt_item",
                "prepare_workshop",
                "transport",
                "restock")
            .contains(tool);
  }

  public static String dependency(String tool) {
    if (tool.startsWith("ae_")) return "ae2";
    if (tool.startsWith("rs_")) return "refinedstorage";
    if (Set.of(
            "search_items",
            "lookup_recipes",
            "recipe_details",
            "show_recipe",
            "jei_transfer_recipe")
        .contains(tool)) return "jei";
    return "";
  }

  public static JsonObject describe(String query, Set<String> installed) {
    Set<String> safeInstalled = installed == null ? Set.of() : installed;
    String cleanQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    var o = new JsonObject();
    o.addProperty("schema_version", 1);
    if (cleanQuery.isEmpty()) {
      Map<String, List<String>> byFamily = new TreeMap<>();
      for (String name : new TreeSet<>(Rules.TOOLS)) {
        String dep = dependency(name);
        if (!dep.isEmpty() && !safeInstalled.contains(dep)) continue;
        byFamily.computeIfAbsent(family(name), ignored -> new ArrayList<>()).add(name);
      }
      var families = new JsonArray();
      int totalAvailable = 0;
      for (var entry : byFamily.entrySet()) {
        var row = new JsonObject();
        row.addProperty("family", entry.getKey());
        row.addProperty("count", entry.getValue().size());
        row.addProperty("suggested_profile", profileForFamily(entry.getKey()));
        var samples = new JsonArray();
        for (int i = 0; i < Math.min(4, entry.getValue().size()); i++) {
          samples.add(entry.getValue().get(i));
        }
        row.add("samples", samples);
        families.add(row);
        totalAvailable += entry.getValue().size();
      }
      o.addProperty("mode", "family_overview");
      o.addProperty("total_tools", totalAvailable);
      o.add("families", families);
      o.add("capabilities", new JsonArray());
      o.addProperty("hint", "传中文/英文关键词或 mod_id(如 ae2/ftbquests/机械动力)检索工具；传 \"*\" 查看全表。");
      o.addProperty("legacy_tool_names_preserved", true);
      o.addProperty("open_skill_bundle_schema", 2);
      o.addProperty("universal_custom_machine_support", false);
      return o;
    }

    boolean dumpAll = "*".equals(cleanQuery);
    record ScoredTool(int score, String name, String family, String dep) {}
    List<ScoredTool> matched = new ArrayList<>();
    for (String name : new TreeSet<>(Rules.TOOLS)) {
      String f = family(name), dep = dependency(name);
      if (dumpAll) {
        matched.add(new ScoredTool(1, name, f, dep));
        continue;
      }
      int score = matchScore(cleanQuery, name, f, dep);
      if (score > 0) {
        matched.add(new ScoredTool(score, name, f, dep));
      }
    }
    if (!dumpAll) {
      matched.sort((a, b) -> a.score != b.score ? Integer.compare(b.score, a.score) : a.name.compareTo(b.name));
    }
    int limit = dumpAll ? matched.size() : 12;
    var entries = new JsonArray();
    for (int i = 0; i < Math.min(limit, matched.size()); i++) {
      var m = matched.get(i);
      var r = new JsonObject();
      r.addProperty("tool", m.name);
      r.addProperty("family", m.family);
      r.addProperty("suggested_profile", ToolMenu.suggestedProfileForTool(m.name));
      r.addProperty("write", mutates(m.name));
      r.addProperty("dependency", m.dep);
      r.addProperty("component_present", m.dep.isEmpty() || safeInstalled.contains(m.dep));
      r.addProperty(
          "availability",
          !m.dep.isEmpty() && !safeInstalled.contains(m.dep)
              ? "missing_component"
              : "runtime_preconditions_apply");
      r.addProperty(
          "preconditions",
          "takeover for actions; current world/mode/menu/permissions checked at execution");
      r.addProperty(
          "evidence", "tool-specific actual state/receipts; returned is not business success");
      entries.add(r);
    }
    o.addProperty("mode", dumpAll ? "all" : "filtered");
    o.addProperty("total_matches", matched.size());
    o.addProperty("truncated", matched.size() > limit);
    o.add("capabilities", entries);
    o.addProperty("legacy_tool_names_preserved", true);
    o.addProperty("open_skill_bundle_schema", 2);
    o.addProperty("universal_custom_machine_support", false);
    return o;
  }

  private static String profileForFamily(String family) {
    return switch (family) {
      case "production", "recipes", "virtual_storage" -> "production";
      case "interface" -> "gui";
      case "gathering", "exploration" -> "gathering";
      case "construction" -> "construction";
      case "logistics", "inventory" -> "logistics";
      case "farming" -> "farming";
      case "combat" -> "combat";
      case "movement" -> "follow";
      case "test_preparation" -> "commands";
      default -> "all";
    };
  }

  private static int matchScore(String q, String tool, String family, String dep) {
    String lowTool = tool.toLowerCase(Locale.ROOT);
    int baseScore = 0;
    if (lowTool.equals(q)) baseScore = 100;
    else if (!dep.isEmpty() && dep.toLowerCase(Locale.ROOT).equals(q)) baseScore = 90;
    else if (lowTool.contains(q)) baseScore = 80;
    else if (family.toLowerCase(Locale.ROOT).contains(q)) baseScore = 60;
    else if (!dep.isEmpty() && dep.toLowerCase(Locale.ROOT).contains(q)) baseScore = 55;
    else {
      String aliases = aliasesFor(lowTool, family, dep);
      if (aliases.contains(q)) {
        baseScore = 50;
      } else {
        for (String tok : q.split("[\\s,，/]+")) {
          if (tok.isBlank()) continue;
          if (lowTool.contains(tok)
              || family.contains(tok)
              || (!dep.isEmpty() && dep.contains(tok))
              || aliases.contains(tok)) {
            baseScore = 35;
            break;
          }
        }
      }
    }
    return baseScore == 0 ? 0 : baseScore + entryPriority(lowTool);
  }

  private static int entryPriority(String tool) {
    return switch (tool) {
      case "machine_adapters",
          "inspect_gui",
          "inspect_tooltip",
          "ae_workflow_state",
          "ae_craft_plan",
          "ae_craft_confirm",
          "quest_book_state",
          "quest_book_open",
          "quest_book_act",
          "run_order",
          "restock",
          "plan_mining",
          "farm_cycle",
          "terraform_preview",
          "blueprint_build",
          "follow_start" -> 8;
      case "gui_put_role",
          "gui_take_role",
          "gui_trigger_control",
          "gui_wait_output",
          "lookup_recipes",
          "search_items",
          "policy_whitelist",
          "mine_expedition",
          "harvest_plants" -> 5;
      default -> 0;
    };
  }

  private static String aliasesFor(String tool, String family, String dep) {
    StringBuilder b = new StringBuilder();
    if ("ae2".equals(dep) || tool.startsWith("ae_")) {
      b.append("ae2 ae appeng 应用能源 样板 合成网络 终端 请求合成 me网络 ");
    }
    if ("refinedstorage".equals(dep) || tool.startsWith("rs_")) {
      b.append("rs refinedstorage 精致存储 终端 ");
    }
    if (tool.startsWith("quest_")) {
      b.append("ftbquests ftb 任务书 任务 领奖 章节 quest ");
    }
    if ("jei".equals(dep) || "recipes".equals(family)) {
      b.append("jei 配方 合成表 物品查询 查配方 recipe ");
    }
    if ("interface".equals(family)
        || "machine_adapters".equals(tool)
        || tool.startsWith("bundle_")
        || "ui_profile_draft".equals(tool)) {
      b.append("mekanism 通用机械 create 机械动力 botania 植物魔法 ars 机器 界面 按钮 槽位 自绘 适配器 gui ");
    }
    if ("policy_whitelist".equals(tool)
        || "interact_block".equals(tool)
        || "use_item_on_block".equals(tool)) {
      b.append("抽屉 drawer 白名单 干扰 造石机 ");
    }
    if ("gathering".equals(family)) {
      b.append("挖矿 采矿 矿道 砍树 伐木 连锁 钓鱼 mine ");
    }
    if ("fish".equals(tool) || "use_hand".equals(tool)) {
      b.append("钓鱼 虚空钓鱼 虚空鱼竿 void_fishing_rod ");
    }
    if ("inspect_crosshair".equals(tool) || "use_crosshair".equals(tool)) {
      b.append("准星 crosshair 载具 座椅 子空间 seat ");
    }
    if ("construction".equals(family)) {
      b.append("蓝图 litematic 建筑 搭桥 平地 整地 填充 水田 撤销 回滚 ");
    }
    if ("exploration".equals(family)) {
      b.append("探路 探索 开图 回家 坐标 入口 ");
    }
    if ("farming".equals(family)) {
      b.append("种田 农业 农作物 收获 催熟 骨粉 ");
    }
    if (tool.startsWith("follow_") || tool.startsWith("duty_") || tool.contains("owner")) {
      b.append("跟随 陪伴 护卫 模式 递物 主人 ");
    }
    if ("inventory".equals(family) || "logistics".equals(family)) {
      b.append("箱子 容器 存箱 取物 物流 补给 补货 背包 整理 ");
    }
    return b.toString();
  }
}
