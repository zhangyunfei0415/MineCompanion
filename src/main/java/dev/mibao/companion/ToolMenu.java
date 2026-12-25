package dev.mibao.companion;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Task-sized API menus. Changing a menu never changes permissions or Harness capabilities. */
public final class ToolMenu {
  public record MenuMetrics(String profile, int toolCount, int serializedBytes, String signature) {}
  private static final Set<String> COMMON =
      Set.of(
          "decision_select",
          "observe_compact",
          "permission_status",
          "integration_status",
          "column_probe",
          "vehicle_state",
          "capability_catalog",
          "select_tool_profile",
          "task_submit",
          "task_status",
          "task_result",
          "task_cancel",
          "report_plan",
          "report_progress",
          "run_order",
          "finish",
          "say",
          "go_to",
          "query_world",
          "inspect_block",
          "list_library",
          "run_library_skill",
          "close_screen",
          "stow_cursor",
          "eat_food",
          "recovery_status");
  private static final Map<String, Set<String>> PROFILES =
      Map.of(
          "follow",
              Set.of("follow_targets", "follow_start", "follow_status", "follow_stop",
                  "follow_enter_portal", "duty_status", "duty_set", "observe_owner_focus",
                  "handoff_to_owner", "explore_query", "explore_roam", "explore_return",
                  "inspect_client", "inspect_crosshair", "use_crosshair"),
          "logistics",
              Set.of(
                  "explore_mark",
                  "explore_query",
                  "explore_branch",
                  "explore_roam",
                  "explore_return",
                  "duty_status",
                  "duty_set",
                  "resync_inventory",
                  "inventory_memory",
                  "organize_inventory",
                  "restock",
                  "run_order",
                  "material_prep",
                  "logistics_status",
                  "resume_order",
                  "transport",
                  "fetch",
                  "deposit",
                  "open_container",
                  "lookup_client_recipes",
                  "ae_inventory",
                  "ae_fetch",
                  "ae_deposit",
                  "rs_inventory",
                  "rs_fetch",
                  "rs_deposit",
                  "inspect_menu",
                  "list_places",
                  "remember_place",
                  "scan_world",
                  "rollback_journal",
                  "policy_whitelist"),
          "farming",
              Set.of(
                  "farm_cycle",
                  "plant_crops",
                  "fertilize_crops",
                  "harvest_replant",
                  "collect_items",
                  "inventory_memory",
                  "open_container",
                  "fetch",
                  "deposit",
                  "inspect_scene"),
          "production",
              Set.of(
                  "recipe_status",
                  "lookup_client_recipes",
                  "search_items",
                  "lookup_recipes",
                  "recipe_details",
                  "plan_recipe",
                  "craft_item",
                  "craft_batch",
                  "craft_grid",
                  "blueprint_prepare",
                  "material_prep",
                  "smelt_item",
                  "brew_batch",
                  "enchant_item",
                  "anvil_item",
                  "prepare_workshop",
                  "open_container",
                  "fetch",
                  "deposit",
                  "inspect_gui",
                  "gui_select",
                  "gui_put_role",
                  "gui_take_role",
                  "gui_trigger_control",
                  "gui_wait_output",
                  "gui_relative_point",
                  "inspect_tooltip",
                  "bundle_list",
                  "bundle_inspect",
                  "bundle_adapt",
                  "bundle_pack",
                  "ui_profile_draft",
                  "vanilla_menu_select",
                  "jei_transfer_recipe",
                  "ae_inventory",
                  "ae_fetch",
                  "ae_deposit",
                  "ae_request_craft",
                  "ae_workflow_state",
                  "ae_pattern_action",
                  "ae_craft_plan",
                  "ae_craft_confirm",
                  "rs_inventory",
                  "rs_fetch",
                  "rs_deposit",
                  "machine_adapters",
                  "auto_action",
                  "run_order",
                  "logistics_status",
                  "resume_order",
                  "policy_whitelist",
                  "inspect_crosshair",
                  "use_crosshair",
                  "resync_inventory"),
          "construction",
              Set.of(
                  "light_survey",
                  "illuminate_area",
                  "find_blocks",
                  "preview_platform",
                  "build_platform",
                  "build_bridge",
                  "build_status",
                  "place_block",
                  "configure_pipe",
                  "interact_block",
                  "use_item_on_block",
                  "look_at",
                  "move_inventory",
                  "select_slot",
                  "inspect_scene",
                  "resync_inventory",
                  "unstick",
                  "blueprint_list",
                  "blueprint_inspect",
                  "blueprint_prepare",
                  "material_prep",
                  "blueprint_capture",
                  "blueprint_build",
                  "blueprint_status",
                  "scaffold_build",
                  "terraform_preview",
                  "terraform_run",
                  "terraform_control",
                  "rollback_journal",
                  "inspect_crosshair",
                  "use_crosshair",
                  "policy_whitelist"),
          "gathering",
              Set.of(
                  "explore_mark",
                  "explore_query",
                  "explore_branch",
                  "explore_roam",
                  "explore_return",
                  "fish",
                  "find_blocks",
                  "light_survey",
                  "plan_mining",
                  "mine_resource",
                  "mine_expedition",
                  "preview_mining_route",
                  "excavate_mine_route",
                  "mining_status",
                  "mine_batch",
                  "collect_mined",
                  "chop_wood",
                  "collect_items",
                  "break_block",
                  "use_hand",
                  "auto_action",
                  "inspect_scene",
                  "inventory_memory",
                  "move_inventory",
                  "resync_inventory",
                  "restock",
                  "rollback_journal",
                  "policy_whitelist"),
          "combat",
              Set.of(
                  "vehicle_control",
                  "hunt_mobs",
                  "inspect_scene",
                  "look_at",
                  "move_inventory",
                  "select_slot",
                  "use_hand",
                  "press_control",
                  "press_key",
                  "list_controls",
                  "unstick"),
          "gui",
              Set.of(
                  "gui_action",
                  "vanilla_menu_select",
                  "inspect_screen",
                  "inspect_gui",
                  "inspect_menu",
                  "inspect_tooltip",
                  "gui_select",
                  "gui_relative_point",
                  "gui_put_role",
                  "gui_take_role",
                  "gui_trigger_control",
                  "gui_wait_output",
                  "ui_profile_draft",
                  "bundle_list",
                  "bundle_inspect",
                  "bundle_adapt",
                  "bundle_pack",
                  "machine_adapters",
                  "demo_summarize",
                  "gui_slot_target",
                  "click_slot",
                  "gui_text",
                  "gui_scroll",
                  "gui_back",
                  "game_input",
                  "request_visual",
                  "quest_book_state",
                  "quest_book_open",
                  "quest_book_act",
                  "quest_scroll",
                  "move_inventory",
                  "resync_inventory",
                  "inspect_crosshair",
                  "use_crosshair",
                  "open_inventory"),
          "commands",
              Set.of(
                  "command_status",
                  "game_command",
                  "command_skill_save",
                  "command_skill_bind",
                  "command_skill_run",
                  "chat_input",
                  "creative_take",
                  "creative_clear_slot",
                  "resync_inventory",
                  "inventory_memory",
                  "inspect_crosshair",
                  "use_crosshair",
                  "inspect_client"));
  private static String override = "", overrideTask = "";
  /**
   * Monotonic counter of explicit {@link #use} requests (including {@code auto}). The stage snapshot
   * reads it to tell "the model asked for a different profile" apart from "a menu opened and the
   * router picked a profile", which is the only case allowed to shrink an over-budget tool union.
   */
  private static final java.util.concurrent.atomic.AtomicLong USE_SEQUENCE =
      new java.util.concurrent.atomic.AtomicLong();
  private static final int MAX_INSTANCE_OVERRIDES = 64;
  /**
   * Access-ordered LRU of per-task-instance profile overrides. Ordering matters: the eviction victim
   * must be the least recently used task, which an unordered map cannot express.
   */
  private static final Map<String, String> INSTANCE_OVERRIDES =
      Collections.synchronizedMap(
          new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
              return size() > MAX_INSTANCE_OVERRIDES;
            }
          });

  public static String profile(String task) {
    return profile("", task);
  }

  public static String profile(String taskInstanceId, String task) {
    return resolveProfile(taskInstanceId, task, "");
  }

  public static String resolveProfile(String taskInstanceId, String task, String activeMenuKind) {
    String text = (task == null ? "" : task).toLowerCase(Locale.ROOT);
    if (taskInstanceId != null && !taskInstanceId.isBlank()) {
      String inst = INSTANCE_OVERRIDES.get(taskInstanceId);
      if (inst != null && !inst.isBlank()) return inst;
    }
    if (!override.isBlank() && overrideTask.equals(text)) {
      return override;
    }
    String base = baseProfileForText(text);
    if (activeMenuKind != null && !activeMenuKind.isBlank()) {
      String low = activeMenuKind.toLowerCase(Locale.ROOT);
      if (low.startsWith("ae2:")
          || low.equals("patternencodingtermmenu")
          || low.equals("craftamountmenu")
          || low.equals("craftconfirmmenu")) {
        return "production";
      }
      if (low.contains("quest") || low.contains("ftbquests")) {
        return "gui";
      }
      if (low.startsWith("container:")) {
        // Profiles that already carry open_container/fetch/deposit/manual-slot tools keep their
        // menu: switching them to "gui" on every chest open/close rewrote the tool array (and the
        // provider prefix cache behind it) several times per task. Only bases without container
        // capability gain anything from the gui menu.
        if ("production".equals(base)
            || "logistics".equals(base)
            || "farming".equals(base)
            || "gui".equals(base)) {
          return base;
        }
        return "gui";
      }
    }
    return base;
  }

  private static String baseProfileForText(String text) {
    if (text.matches("(?s).*(跟随|陪伴|跟着|守护|值守|驻守|护卫|陪同|带我回|领路回|带路回|带玩家回|一起去下界|一起去末地).*")) return "follow";
    if (text.matches("(?s).*(探路|开图|漫游|回程|岔口|迷宫|后室|工作面|探索地图|记住.{0,8}入口|explor).*"))
      return "gathering";
    if (text.startsWith("采矿委托：")
        || text.matches("(?s).*(?<![a-z0-9_])(?:plan_mining|mining|mine (?:iron|coal|copper|diamonds?|ores?))(?![a-z0-9_]).*")
        || text.matches("(?s).*(采矿|矿道|矿井|矿脉|开矿|挖矿|挖.{0,12}(钻石|铁矿|煤矿|铜矿|红石)|下挖).*"))
      return "gathering";
    if (text.matches("(?s).*(指令|创造|/give|/home|传送).*")) return "commands";
    if (text.matches("(?s).*(蓝图|blueprint|litematic|schematic).*")) return "construction";
    if (text.matches("(?s).*(任务书|ftbquests|quest).*")) return "gui";
    if (text.matches("(?s).*(?<![a-z0-9_])(?:ae2?|rs)(?![a-z0-9_]).*")
        || text.matches("(?s).*(applied energistics|refined storage|应用能源|精致存储|recipe|样板|配方|合成|制作|做饭|烹饪|生产|熔炼|酿造|抗火药水|治疗药水|机器|附魔|铁砧|改名|修理|记忆包|本地化|适配).*"))
      return "production";
    if (text.matches("(?s).*(gui|界面|按钮|tooltip).*")) return "gui";
    if (text.matches("(?s).*(管道|pipez|扳手|configure_pipe).*")) return "construction";
    if (text.matches("(?s).*(整平|平地|填平|区域填充|水田开荒|terraform).*")) return "construction";
    if (text.matches("(?s).*(平台|搭建|建造|回滚|撤销|恢复方块|桥|照明|火把).*")) return "construction";
    if (text.matches("(?s).*(农|种|收割|骨粉|田|作物|甘蔗|竹子|仙人掌|南瓜|西瓜).*")) return "farming";
    if (text.matches("(?s).*(战斗|攻击|防身|怪).*")) return "combat";
    if (text.matches("(?s).*(采|挖|矿|砍|木|拾取|收集|钓鱼|fishing).*")) return "gathering";
    return "logistics";
  }

  public static String currentMenuKind() {
    try {
      var mc = net.minecraft.client.Minecraft.getInstance();
      if (mc == null || mc.player == null) return "";
      if (mc.gui.screen() != null) {
        String screenCls = mc.gui.screen().getClass().getName().toLowerCase(Locale.ROOT);
        if (screenCls.contains("ftbquests") || screenCls.contains("questscreen")) {
          return "ftbquests:" + mc.gui.screen().getClass().getSimpleName();
        }
      }
      var menu = mc.player.containerMenu;
      if (menu == null || menu == mc.player.inventoryMenu) return "";
      String aeKind = AeWorkflowBridge.kind(menu);
      if (!"unsupported".equals(aeKind)) return aeKind;
      if (mc.gui.screen()
          instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?>) {
        var key = net.minecraft.core.registries.BuiltInRegistries.MENU.getKey(menu.getType());
        if (key != null) {
          String id = key.toString();
          return id.startsWith("ae2:") ? id : "container:" + id;
        }
        return "container:" + menu.getClass().getSimpleName();
      }
      return "";
    } catch (RuntimeException | LinkageError e) {
      return "";
    }
  }

  public static String suggestedProfileForTool(String toolName) {
    if (toolName == null || toolName.isBlank()) return "auto";
    if (COMMON.contains(toolName)) return "common";
    for (String candidate :
        List.of(
            "production",
            "logistics",
            "gui",
            "gathering",
            "construction",
            "farming",
            "follow",
            "combat",
            "commands")) {
      if (PROFILES.getOrDefault(candidate, Set.of()).contains(toolName)) {
        return candidate;
      }
    }
    return "all";
  }

  public static JsonObject use(String requested, String task) {
    return use(requested, "", task);
  }

  public static JsonObject use(String requested, String taskInstanceId, String task) {
    if (!requested.equals("all") && !requested.equals("auto") && !PROFILES.containsKey(requested))
      throw new IllegalArgumentException(
          "[INVALID_ARGUMENT]"
              + " profile=auto/follow/logistics/farming/production/construction/gathering/combat/gui/commands/all");
    USE_SEQUENCE.incrementAndGet();
    String previous = profile(taskInstanceId, task);
    if (taskInstanceId != null && !taskInstanceId.isBlank()) {
      if (requested.equals("auto")) {
        INSTANCE_OVERRIDES.remove(taskInstanceId);
      } else {
        INSTANCE_OVERRIDES.put(taskInstanceId, requested);
      }
    } else {
      override = requested.equals("auto") ? "" : requested;
      overrideTask = (task == null ? "" : task).toLowerCase(Locale.ROOT);
    }
    var out = new JsonObject();
    String resolved = profile(taskInstanceId, task);
    out.addProperty("profile", resolved);
    out.addProperty("previous_profile", previous);
    out.addProperty("changed", !previous.equals(resolved));
    if (taskInstanceId != null && !taskInstanceId.isBlank()) {
      out.addProperty("task_instance_id", taskInstanceId);
    }
    out.addProperty("rule", "下一次模型请求切换工具说明；完整Harness不变，权限不变；不同任务实例隔离");
    return out;
  }

  public static void clearTaskOverride(String taskInstanceId) {
    if (taskInstanceId != null && !taskInstanceId.isBlank()) {
      INSTANCE_OVERRIDES.remove(taskInstanceId);
    }
  }

  /**
   * Number of explicit profile requests the process has seen, including {@code auto}.
   *
   * @return a monotonic counter that changes only when {@link #use} is called
   */
  public static long useSequence() {
    return USE_SEQUENCE.get();
  }

  public static JsonArray select(JsonArray all, String task, Set<String> installed) {
    return select(all, "", task, installed, false);
  }

  public static JsonArray select(
      JsonArray all,
      String taskInstanceId,
      String task,
      Set<String> installed,
      boolean deepSeekContractView) {
    return select(all, taskInstanceId, task, "", installed, deepSeekContractView);
  }

  public static JsonArray select(
      JsonArray all,
      String taskInstanceId,
      String task,
      String activeMenuKind,
      Set<String> installed,
      boolean deepSeekContractView) {
    String profile = resolveProfile(taskInstanceId, task, activeMenuKind);
    var allowed = PROFILES.getOrDefault(profile, Set.of());
    boolean columnCrops = profile.equals("farming") && task != null
        && task.matches("(?is).*(甘蔗|竹子|仙人掌|南瓜|西瓜|非耕地|sugar_cane|bamboo|cactus|pumpkin|melon).*");
    Set<String> safeInstalled = installed == null ? Set.of() : installed;
    var out = new JsonArray();
    for (var el : all) {
      String tool = el.getAsJsonObject().getAsJsonObject("function").get("name").getAsString();
      if (!profile.equals("all") && !COMMON.contains(tool) && !allowed.contains(tool)
          && !(columnCrops && tool.equals("harvest_plants"))) continue;
      String dep = CapabilityCatalog.dependency(tool);
      if (!dep.isBlank() && !safeInstalled.contains(dep)) continue;
      out.add(el.deepCopy());
    }
    return deepSeekContractView ? ToolSchemas.deepSeekContractView(out) : out;
  }

  public static String signature(JsonArray tools) {
    if (tools == null) return "";
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(tools.toString().getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (Exception e) {
      return Integer.toHexString(tools.toString().hashCode());
    }
  }

  public static MenuMetrics measure(String profile, JsonArray tools) {
    int count = tools == null ? 0 : tools.size();
    int bytes = tools == null ? 0 : tools.toString().getBytes(StandardCharsets.UTF_8).length;
    return new MenuMetrics(profile == null ? "" : profile, count, bytes, signature(tools));
  }

  public static String entryHintForTool(String toolName, Set<String> installedMods) {
    if (toolName == null || !Rules.TOOLS.contains(toolName)) {
      return "未知工具，请先调用 capability_catalog 查询可用能力";
    }
    String dep = CapabilityCatalog.dependency(toolName);
    if (!dep.isBlank() && (installedMods == null || !installedMods.contains(dep))) {
      return "缺少前置模组依赖 " + dep + "，当前环境无法启用 " + toolName;
    }
    List<String> matchingProfiles = new ArrayList<>();
    for (Map.Entry<String, Set<String>> e : PROFILES.entrySet()) {
      if (e.getValue().contains(toolName)) {
        matchingProfiles.add(e.getKey());
      }
    }
    Collections.sort(matchingProfiles);
    String target = matchingProfiles.isEmpty() ? "all" : matchingProfiles.get(0);
    return "可通过 select_tool_profile(profile=\"" + target + "\") 切换工具组后调用 " + toolName;
  }

  private ToolMenu() {}
}
