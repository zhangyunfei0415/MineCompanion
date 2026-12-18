package dev.mibao.companion;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.*;

/** Pure schema-independent contract validator for {@code material_prep}. */
final class MaterialPrepArgs {
  private static final Set<String> ACTIONS =
      Set.of(
          "plan",
          "start",
          "status",
          "pause",
          "resume",
          "stop",
          "reconcile",
          "save_machine_skill",
          "list_machine_skills");
  private static final Set<String> ALLOWED_KEYS =
      Set.of(
          "action",
          "items",
          "blueprint",
          "quantity_mode",
          "sources",
          "staging",
          "stations",
          "destination",
          "allow_craft",
          "allow_world_changes",
          "machine_process",
          "machine_skill",
          "plan_id",
          "plan_hash",
          "task_id",
          "idempotency_key",
          "exclude_items",
          "scope_revision",
          "offset",
          "limit");

  private MaterialPrepArgs() {}

  static String action(JsonObject args) {
    if (args == null || !args.has("action") || args.get("action").isJsonNull()) return "plan";
    var el = args.get("action");
    if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) return "";
    return el.getAsString().strip().toLowerCase(Locale.ROOT);
  }

  static boolean isReadOnly(JsonObject args) {
    String a = action(args);
    return "plan".equals(a) || "status".equals(a) || "list_machine_skills".equals(a);
  }

  static boolean isStop(JsonObject args) {
    String a = action(args);
    return "pause".equals(a) || "stop".equals(a);
  }

  static String validate(JsonObject args) {
    JsonObject a = args == null ? new JsonObject() : args;
    for (String k : a.keySet()) {
      if (!ALLOWED_KEYS.contains(k)) return "[INVALID_ARGUMENT] material_prep 不支持参数 " + k;
    }
    String act = action(a);
    if (a.has("stations")) {
      if (!a.get("stations").isJsonArray() || a.getAsJsonArray("stations").size() > 5)
        return "[INVALID_ARGUMENT] stations 需要工位数组";
      Set<String> kinds = new HashSet<>();
      for (var el : a.getAsJsonArray("stations")) {
        if (!el.isJsonObject()) return "[INVALID_ARGUMENT] 工位需含 kind 与位置";
        var station = el.getAsJsonObject();
        if (!hasNonBlank(station, "kind")
            || !Set.of(
                    "brewing_stand",
                    "water_source",
                    "water_cauldron",
                    "qed",
                    "crafting_table",
                    "machine")
                .contains(station.get("kind").getAsString())
            || !kinds.add(station.get("kind").getAsString()))
          return "[INVALID_ARGUMENT] 未知或重复工位";
        if (!Set.of("kind", "ref", "dimension", "x", "y", "z", "machine_id", "skill_id")
            .containsAll(station.keySet()))
          return "[INVALID_ARGUMENT] 未知工位参数";
        if (station.has("x") || station.has("y") || station.has("z")) {
          for (String axis : List.of("x", "y", "z")) {
            try {
              if (!station.getAsJsonPrimitive(axis).isNumber()
                  || Math.abs((long) station.get(axis).getAsBigDecimal().intValueExact()) > 30000000)
                return "[INVALID_ARGUMENT] 工位坐标超限";
            } catch (RuntimeException ex) {
              return "[INVALID_ARGUMENT] 工位需要三个整数坐标";
            }
          }
        } else if (!hasNonBlank(station, "ref")) return "[INVALID_ARGUMENT] 工位缺少地标或坐标";
      }
      if (kinds.contains("water_source") && kinds.contains("water_cauldron"))
        return "[INVALID_ARGUMENT] 只指定一个装瓶点";
    }
    if (!ACTIONS.contains(act)) {
      return "[INVALID_ARGUMENT] action 需为 plan/start/status/pause/resume/stop/reconcile/save_machine_skill/list_machine_skills";
    }
    if (a.has("machine_process") && !a.get("machine_process").isJsonNull()) {
      if (!a.get("machine_process").isJsonObject()) {
        return "[INVALID_ARGUMENT] machine_process 需为对象";
      }
      try {
        var mp = a.getAsJsonObject("machine_process");
        if (mp.has("profile") && mp.get("profile").isJsonObject()) {
          GenericMachineSpec.parseProfile(mp.getAsJsonObject("profile"));
        }
        var recipeObj =
            mp.has("recipe") && mp.get("recipe").isJsonObject()
                ? mp.getAsJsonObject("recipe")
                : mp;
        if (!"save_machine_skill".equals(act) || mp.has("recipe") || mp.has("outputs")) {
          GenericMachineSpec.parseRecipe(recipeObj);
        }
      } catch (IllegalArgumentException invalidSpec) {
        return invalidSpec.getMessage();
      }
    }
    if (a.has("quantity_mode") && !a.get("quantity_mode").isJsonNull()) {
      try {
        MaterialPrepPlan.QuantityMode.parse(a.get("quantity_mode").getAsString());
      } catch (Exception e) {
        return e.getMessage();
      }
    }
    if ("save_machine_skill".equals(act)) {
      if (!a.has("machine_process") || !a.get("machine_process").isJsonObject()) {
        return "[ARGUMENT_REQUIRED] save_machine_skill 需要 machine_process (含 profile 与 recipe)";
      }
      var mp = a.getAsJsonObject("machine_process");
      boolean portable =
          mp.has("portable")
              && mp.get("portable").isJsonPrimitive()
              && mp.get("portable").getAsBoolean();
      if (!portable
          && (!mp.has("profile")
              || !mp.get("profile").isJsonObject()
              || !mp.has("recipe")
              || !mp.get("recipe").isJsonObject())) {
        return "[ARGUMENT_REQUIRED] machine_process 必须包含 profile 与 recipe 对象";
      }
      return "";
    }
    if ("list_machine_skills".equals(act)) {
      return "";
    }
    if ("plan".equals(act)) {
      if (!a.has("items") && !a.has("blueprint")) {
        return "[ARGUMENT_REQUIRED] plan 需要 items 清单或 blueprint 参数";
      }
      if (a.has("items") && a.has("blueprint")) {
        return "[INVALID_ARGUMENT] items 与 blueprint 只能二选一";
      }
      if (a.has("items")) {
        String err = validateItems(a.get("items"));
        if (!err.isEmpty()) return err;
      }
      if (!a.has("destination") || a.get("destination").isJsonNull()) {
        return "[ARGUMENT_REQUIRED] 需要 destination 交付目标箱";
      }
    } else if ("start".equals(act)) {
      if (a.has("items")) {
        String err = validateItems(a.get("items"));
        if (!err.isEmpty()) return err;
      }
      boolean hasPlanId = hasNonBlank(a, "plan_id");
      boolean hasSpecAndDest =
          (a.has("items") || a.has("blueprint"))
              && a.has("destination")
              && !a.get("destination").isJsonNull();
      if (!hasPlanId && !hasSpecAndDest) {
        return "[ARGUMENT_REQUIRED] start 需要已规划的 plan_id，或 items/blueprint + destination";
      }
    } else if ("resume".equals(act) || "reconcile".equals(act) || "pause".equals(act) || "stop".equals(act)) {
      if (!hasNonBlank(a, "task_id") && !hasNonBlank(a, "plan_id")) {
        return "[ARGUMENT_REQUIRED] 需要 task_id 或 plan_id";
      }
    }
    return "";
  }

  private static String validateItems(JsonElement raw) {
    if (raw == null || !raw.isJsonArray() || raw.getAsJsonArray().isEmpty()) {
      return "[INVALID_ARGUMENT] items 需为非空数组";
    }
    if (raw.getAsJsonArray().size() > 128) {
      return "[INVALID_ARGUMENT] 单次清单最多 128 项";
    }
    for (var el : raw.getAsJsonArray()) {
      if (!el.isJsonObject()) return "[INVALID_ARGUMENT] items 元素须为对象";
      var obj = el.getAsJsonObject();
      if (!hasNonBlank(obj, "item")) return "[ARGUMENT_REQUIRED] item 不能为空";
      if ("minecraft:potion".equals(obj.get("item").getAsString().trim()) && !obj.has("potion"))
        return "[ARGUMENT_REQUIRED] 普通瓶药水必须指定 potion";
      if (obj.has("potion") && (!"minecraft:potion".equals(obj.get("item").getAsString())
          || !hasNonBlank(obj,"potion")
          || !Set.of("strong_regeneration","strong_healing","regeneration","healing","fire_resistance")
             .contains(obj.get("potion").getAsString()))) return "[INVALID_ARGUMENT] 不支持该药水类型";
      if (!obj.has("target") || !obj.get("target").isJsonPrimitive() || !obj.get("target").getAsJsonPrimitive().isNumber()) {
        return "[INVALID_ARGUMENT] target 需为 1..16384 的整数";
      }
      try {
        int t = obj.get("target").getAsBigDecimal().intValueExact();
        if (t < 1 || t > 16384) return "[INVALID_ARGUMENT] target 需在 1..16384 之间";
      } catch (ArithmeticException ex) {
        return "[INVALID_ARGUMENT] target 需为整数";
      }
    }
    return "";
  }

  private static boolean hasNonBlank(JsonObject o, String key) {
    return o.has(key)
        && o.get(key).isJsonPrimitive()
        && !o.get(key).getAsString().isBlank();
  }
}
