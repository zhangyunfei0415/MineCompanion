package dev.mibao.companion;

import com.google.gson.*;
import net.minecraft.client.Minecraft;

/** Stops work, preserves the control session, and tries one verified ordinary meal. */
public final class HealthRecovery {
  private static final RecoveryWindow window = new RecoveryWindow();
  private static boolean notified;
  private static String detail = "无需恢复";

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public static boolean active() {
    return window.active();
  }

  public static void reset() {
    window.reset();
    notified = false;
    detail = "无需恢复";
  }

  public static boolean restricted() {
    return !Store.config.testIgnoreLowHealth
        && (active()
            || mc().player != null
                && mc().player.getHealth() < SurvivalPolicy.critical(mc().player.getMaxHealth()));
  }

  public static boolean preservesActiveJob(Actions.Job job) {
    return job != null && (job instanceof EatJob || job.allowedDuringRecovery());
  }

  public static String recommendNextAction(
      boolean standingInHazard,
      boolean canEatNow,
      boolean foodAvailable,
      int foodLevel,
      boolean screenBlocking) {
    if (standingInHazard) return "unstick_from_hazard";
    if (screenBlocking) return "stow_cursor_and_close_screen";
    if (canEatNow) return "eat_food";
    if (foodLevel >= 18) return "wait_for_natural_regen";
    if (!foodAvailable) return "need_food_or_healing";
    return "eat_food";
  }

  private static final java.util.Set<String> HAZARD_BLOCKS =
      java.util.Set.of(
          "minecraft:sweet_berry_bush",
          "minecraft:fire",
          "minecraft:soul_fire",
          "minecraft:cactus",
          "minecraft:lava",
          "minecraft:magma_block",
          "minecraft:wither_rose");

  public static String detectStandingHazard(Minecraft mc) {
    if (mc == null || mc.player == null || mc.level == null) return "";
    var feet = mc.player.blockPosition();
    for (var check : new net.minecraft.core.BlockPos[] {feet, feet.above(), feet.below()}) {
      if (!mc.level.hasChunkAt(check)) continue;
      String id =
          net.minecraft.core.registries.BuiltInRegistries.BLOCK
              .getKey(mc.level.getBlockState(check).getBlock())
              .toString();
      if (HAZARD_BLOCKS.contains(id) && (!check.equals(feet.below()) || "minecraft:magma_block".equals(id))) {
        return id;
      }
    }
    return "";
  }

  public static boolean allowed(String tool) {
    return java.util.Set.of(
            "observe_compact",
            "explore_query",
            "decision_select",
            "decision_status",
            "permission_status",
            "task_status",
            "task_result",
            "task_cancel",
            "follow_status",
            "follow_targets",
            "follow_stop",
            "inspect_screen",
            "resume_control",
            "pause_control",
            "recipe_status",
            "search_items",
            "lookup_recipes",
            "lookup_client_recipes",
            "recipe_details",
            "plan_recipe",
            "companion_context",
            "knowledge_notes",
            "inventory_memory",
            "work_session_status",
            "observe",
            "check_task",
            "recovery_status",
            "input_capabilities",
            "list_controls",
            "list_places",
            "list_skills",
            "list_presets",
            "query_world",
            "inspect_block",
            "inspect_menu",
            "inspect_gui",
            "eat_food",
            "select_slot",
            "look_at",
            "move_inventory",
            "unstick",
            "swim_out",
            "open_inventory",
            "close_screen",
            "stow_cursor",
            "say",
            "finish")
        .contains(tool);
  }

  public static boolean tick() {
    if (Store.config.testIgnoreLowHealth) {
      if (active()) reset();
      return false;
    }
    var p = mc().player;
    if (p == null || p.isDeadOrDying()) return false;
    boolean was = active();
    boolean ordinary = false;
    for (int i = 0; i < 36; i++) {
      var s = p.getInventory().getItem(i);
      if (!s.isEmpty()
          && !NeoItemCompat.hasTag(s)
          && EatJob.isSafeAutoFood(s, p)) {
        ordinary = true;
        break;
      }
    }
    boolean safe =
        mc().gui.screen() == null && p.containerMenu == p.inventoryMenu && InventorySession.canClose();
    var next =
        window.step(
            System.currentTimeMillis(),
            p.getHealth(),
            p.getMaxHealth(),
            p.getFoodData().getFoodLevel(),
            ordinary,
            safe);
    if (next == RecoveryWindow.Step.NONE) return false;
    if (!was && active()) {
      Agent.interruptWorkForRecovery();
      notified = false;
      Companion.notifyUser("生命偏低，已中止旧作业；先尝试自行恢复，观察和进食仍可使用。");
    }
    if (next == RecoveryWindow.Step.RECOVERED) {
      detail = "生命已恢复到作业阈值；旧作业未重放";
      Agent.state = detail;
      Companion.notifyUser(detail);
      return false;
    }
    if (Actions.job != null) {
      Actions.tick();
      return true;
    }
    Navigator.release();
    if (!Agent.pendingTool.isBlank()) return true;
    if (next == RecoveryWindow.Step.EAT) {
      detail = "自行恢复：尝试吃一件普通食物并核对消耗";
      Agent.state = detail;
      Agent.execute(
          "eat_food",
          new JsonObject(),
          result -> {
            detail = ActionSummary.describe(result);
            Companion.log("自行恢复：" + detail);
          });
    } else if (next == RecoveryWindow.Step.HELP) {
      detail =
          safe
              ? ordinary ? "自行恢复窗口已结束；需要其他恢复方式，或确认现场安全" : "没有可用的普通食物；需要食物或其他恢复方式"
              : "当前界面不能安全进食；先收好鼠标及合成栏物品并关闭界面";
      Agent.state = "恢复待处理：" + detail;
      if (!notified) {
        Companion.notifyUser(Agent.state + "。控制会话保留，危险作业保持停止。");
        notified = true;
      }
    } else {
      detail = "停止作业，等待生命恢复；不重复进食或重放旧动作";
      Agent.state = detail;
    }
    return true;
  }

  public static JsonObject observe() {
    var o = new JsonObject();
    long now = System.currentTimeMillis();
    o.addProperty("active", active());
    o.addProperty("help_notifications", Store.config.helpNotifications);
    o.addProperty("test_ignore_low_health", Store.config.testIgnoreLowHealth);
    o.addProperty("detail", detail);
    o.addProperty("auto_resume_old_task", false);
    o.addProperty("meal_attempt_limit", 1);
    o.addProperty("window_seconds", 45);
    o.addProperty("elapsed_seconds", window.elapsedSeconds(now));
    o.addProperty("window_expired", window.expired(now));
    var mc = mc();
    var p = mc == null ? null : mc.player;
    JsonArray foodItems = new JsonArray();
    boolean foodAvailable = false;
    int foodLevel = 20;
    boolean screenBlocking = false;
    String hazardBlock = "";
    if (p != null) {
      foodLevel = p.getFoodData().getFoodLevel();
      for (int i = 0; i < 36; i++) {
        var s = p.getInventory().getItem(i);
        if (!s.isEmpty() && !NeoItemCompat.hasTag(s) && EatJob.isSafeAutoFood(s, p)) {
          foodAvailable = true;
          if (foodItems.size() < 4) {
            foodItems.add(
                net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(s.getItem())
                    .toString());
          }
        }
      }
      screenBlocking =
          mc.gui.screen() != null
              && (p.containerMenu != p.inventoryMenu || !p.containerMenu.getCarried().isEmpty());
      hazardBlock = detectStandingHazard(mc);
    }
    boolean canEatNow = foodAvailable && foodLevel < 20 && !screenBlocking;
    o.addProperty("food_available", foodAvailable);
    o.addProperty("can_eat_now", canEatNow);
    o.add("food_items", foodItems);
    o.addProperty("standing_in_hazard", !hazardBlock.isEmpty());
    o.addProperty("hazard_block", hazardBlock);
    o.addProperty(
        "next_action",
        recommendNextAction(!hazardBlock.isEmpty(), canEatNow, foodAvailable, foodLevel, screenBlocking));
    JsonArray allowedTools = new JsonArray();
    for (String t : new String[] {"eat_food", "select_slot", "look_at", "move_inventory", "unstick", "swim_out", "stow_cursor", "close_screen"}) {
      allowedTools.add(t);
    }
    o.add("allowed_recovery_tools", allowedTools);
    return o;
  }
}
