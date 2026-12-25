package dev.mibao.companion;

import com.google.gson.*;
import java.math.BigDecimal;
import java.util.*;

/**
 * Pure all-or-nothing batch validator against the current turn's announced tool menu and DeepSeek
 * parameter contracts. Any invalid or out-of-menu tool call rejects the entire batch before game
 * execution.
 */
public final class ToolContractValidator {
  public record ValidationResult(
      boolean ok,
      String errorCode,
      String failedCallId,
      String failedTool,
      String message,
      String hint,
      JsonObject minimalExample) {
    public ValidationResult(
        boolean ok,
        String errorCode,
        String failedTool,
        String message,
        String hint,
        JsonObject minimalExample) {
      this(ok, errorCode, "", failedTool, message, hint, minimalExample);
    }

    public ValidationResult withFailedCallId(String callId) {
      return new ValidationResult(
          ok,
          errorCode,
          callId == null ? "" : callId,
          failedTool,
          message,
          hint,
          minimalExample);
    }

    public static ValidationResult pass() {
      return new ValidationResult(true, "", "", "", "", "", null);
    }

    public JsonObject toRejectedReceipt(String callId) {
      return toRejectedReceipt(callId, failedTool);
    }

    public JsonObject toRejectedReceipt(String thisCallId, String thisToolName) {
      JsonObject o = new JsonObject();
      o.addProperty("source", "tool_contract_validator");
      o.addProperty("status", "rejected");
      o.addProperty("batch_aborted", true);
      o.addProperty("executed", false);
      o.addProperty("replay_safe", false);
      if (thisCallId != null && !thisCallId.isBlank()) o.addProperty("call_id", thisCallId);
      if (thisToolName != null && !thisToolName.isBlank()) o.addProperty("tool", thisToolName);
      if (failedCallId != null && !failedCallId.isBlank()) {
        o.addProperty("failed_call_id", failedCallId);
      }
      if (failedTool != null && !failedTool.isBlank()) {
        o.addProperty("failed_tool", failedTool);
      }
      o.addProperty("error_code", errorCode);
      o.addProperty("message", message);
      if (hint != null && !hint.isBlank()) o.addProperty("hint", hint);
      if (minimalExample != null && minimalExample.size() > 0) {
        o.add("minimal_example", minimalExample.deepCopy());
      }
      return o;
    }
  }

  public static Map<String, JsonObject> indexAnnouncedSchemas(JsonArray announcedTools) {
    if (announcedTools == null || announcedTools.isEmpty()) return Map.of();
    Map<String, JsonObject> out = new LinkedHashMap<>();
    for (JsonElement el : announcedTools) {
      if (!el.isJsonObject()) continue;
      JsonObject fn = el.getAsJsonObject().getAsJsonObject("function");
      if (fn == null || !fn.has("name") || !fn.get("name").isJsonPrimitive()) continue;
      String name = fn.get("name").getAsString();
      if (!name.isBlank()) {
        out.put(name, el.getAsJsonObject().deepCopy());
      }
    }
    return Collections.unmodifiableMap(out);
  }

  public static ValidationResult validateBatch(
      JsonArray toolCalls,
      Map<String, JsonObject> announcedSchemas,
      Set<String> installedMods,
      boolean strictContracts) {
    return validateBatch(toolCalls, announcedSchemas, installedMods, strictContracts, BATCH_LIMIT);
  }

  /** How many calls one response may carry; a longer batch is rejected before anything runs. */
  public static final int BATCH_LIMIT = 4;

  /**
   * Validates a whole batch before any call runs.
   *
   * @param toolCalls the calls from one assistant message
   * @param announcedSchemas the tools this turn announced, keyed by name
   * @param installedMods mod ids present in the client, for dependency hints
   * @param strictContracts whether to enforce the announced JSON schema
   * @param batchLimit the most calls allowed in one batch
   * @return the first failure, or a pass when every call is runnable
   */
  public static ValidationResult validateBatch(
      JsonArray toolCalls,
      Map<String, JsonObject> announcedSchemas,
      Set<String> installedMods,
      boolean strictContracts,
      int batchLimit) {
    if (toolCalls == null || toolCalls.isEmpty()) return ValidationResult.pass();
    if (toolCalls.size() > batchLimit) {
      return new ValidationResult(
          false,
          "BATCH_TOO_LONG",
          "",
          "",
          "一条响应最多 " + batchLimit + " 条工具调用，本次 " + toolCalls.size() + " 条，整批未执行",
          "请把动作拆成多次响应，每次不超过 " + batchLimit + " 条",
          null);
    }
    for (JsonElement el : toolCalls) {
      if (!el.isJsonObject()) {
        return new ValidationResult(
            false,
            "INVALID_CALL_SHAPE",
            "",
            "",
            "工具调用必须为 JSON 对象，整批未执行",
            "",
            null);
      }
      JsonObject call = el.getAsJsonObject();
      String callId =
          call.has("id") && call.get("id").isJsonPrimitive() ? call.get("id").getAsString() : "";
      JsonObject fn = call.has("function") && call.get("function").isJsonObject()
          ? call.getAsJsonObject("function")
          : null;
      String toolName = fn != null && fn.has("name") && fn.get("name").isJsonPrimitive()
          ? fn.get("name").getAsString()
          : "";
      if (!Rules.TOOLS.contains(toolName)) {
        return new ValidationResult(
            false,
            "UNKNOWN_TOOL",
            callId,
            toolName,
            "未知游戏工具：" + toolName + "，整批未执行",
            "请先调用 capability_catalog 查询合法工具名",
            null);
      }
      if (announcedSchemas != null
          && !announcedSchemas.isEmpty()
          && !announcedSchemas.containsKey(toolName)) {
        return new ValidationResult(
            false,
            "TOOL_NOT_IN_MENU",
            callId,
            toolName,
            "工具 " + toolName + " 未在本轮公布的工具菜单中，整批未执行",
            ToolMenu.entryHintForTool(toolName, installedMods),
            null);
      }
      boolean schemaCheck =
          strictContracts && announcedSchemas != null && announcedSchemas.containsKey(toolName);
      if (schemaCheck
          || toolName.equals("gui_distribute")
          || toolName.equals("craft_grid")
          || toolName.equals("configure_pipe")
          || toolName.equals("material_prep")
          || toolName.startsWith("blueprint_")) {
        JsonObject args;
        try {
          JsonElement rawArgs = fn.has("arguments") ? fn.get("arguments") : new JsonObject();
          if (rawArgs.isJsonNull()) {
            args = new JsonObject();
          } else if (rawArgs.isJsonPrimitive() && rawArgs.getAsJsonPrimitive().isString()) {
            String s = rawArgs.getAsString().trim();
            args = s.isEmpty() ? new JsonObject() : JsonParser.parseString(s).getAsJsonObject();
          } else if (rawArgs.isJsonObject()) {
            args = rawArgs.getAsJsonObject();
          } else {
            return new ValidationResult(
                false,
                "INVALID_ARGUMENTS",
                callId,
                toolName,
                "工具 " + toolName + " 参数必须为 JSON 对象，整批未执行",
                "请按当前轮次 schema 提交 JSON 对象",
                minimalExample(toolName));
          }
        } catch (Exception e) {
          return new ValidationResult(
              false,
              "INVALID_ARGUMENTS",
              callId,
              toolName,
              "工具 " + toolName + " 参数 JSON 解析失败，整批未执行",
              "请提供合法 JSON 对象",
              minimalExample(toolName));
        }
        ValidationResult res = validateActionContract(toolName, args);
        if (!res.ok()) return res.withFailedCallId(callId);
        if (schemaCheck) {
          res = validateAgainstSchema(toolName, announcedSchemas.get(toolName), args);
          if (!res.ok()) return res.withFailedCallId(callId);
        }
      }
    }
    return ValidationResult.pass();
  }

  private static ValidationResult validateActionContract(String tool, JsonObject args) {
    String error = "";
    if (tool.equals("gui_distribute")) {
      try {
        GuiDistributeArgs.parse(args);
      } catch (IllegalArgumentException exception) {
        error = exception.getMessage();
      }
    } else if (tool.equals("craft_grid")) {
      try {
        CraftGridArgs.parse(args);
      } catch (IllegalArgumentException exception) {
        error = exception.getMessage();
      }
    } else if (tool.equals("configure_pipe")) {
      try {
        PipezCompat.parseDirection(Agent.str(args, "side", ""));
        PipezCompat.TargetMode.parse(Agent.str(args, "mode", ""));
      } catch (IllegalArgumentException exception) {
        error = exception.getMessage();
      }
    } else if (tool.equals("material_prep") || tool.startsWith("blueprint_")) {
      error = BlueprintOperations.validate(tool, args);
    }
    if (error.isBlank()) return ValidationResult.pass();
    String code = error.startsWith("[ARGUMENT_REQUIRED]") ? "ARGUMENT_REQUIRED" : "INVALID_ARGUMENT";
    return new ValidationResult(false, code, tool, error + "，整批未执行", "", minimalExample(tool));
  }

  private static ValidationResult validateAgainstSchema(
      String toolName, JsonObject schemaEntry, JsonObject args) {
    JsonObject fn = schemaEntry.getAsJsonObject("function");
    JsonObject params =
        fn != null && fn.has("parameters") && fn.get("parameters").isJsonObject()
            ? fn.getAsJsonObject("parameters")
            : new JsonObject();
    JsonObject props =
        params.has("properties") && params.get("properties").isJsonObject()
            ? params.getAsJsonObject("properties")
            : new JsonObject();

    if (params.has("required") && params.get("required").isJsonArray()) {
      for (JsonElement reqEl : params.getAsJsonArray("required")) {
        String req = reqEl.getAsString();
        if (!args.has(req) || args.get(req).isJsonNull()) {
          return new ValidationResult(
              false,
              "MISSING_REQUIRED_FIELD",
              toolName,
              toolName + " 缺少必填字段 " + req + "，整批未执行",
              "请补齐必填字段 " + req,
              minimalExample(toolName));
        }
      }
    }

    boolean strictAdditional =
        params.has("additionalProperties")
            && params.get("additionalProperties").isJsonPrimitive()
            && !params.get("additionalProperties").getAsBoolean();
    if (strictAdditional) {
      for (String key : args.keySet()) {
        if (!props.has(key)) {
          return new ValidationResult(
              false,
              "UNKNOWN_FIELD",
              toolName,
              toolName + " 包含未声明字段 `" + key + "`，整批未执行",
              "允许字段仅限：" + props.keySet(),
              minimalExample(toolName));
        }
      }
    }

    for (Map.Entry<String, JsonElement> entry : args.entrySet()) {
      String key = entry.getKey();
      JsonElement val = entry.getValue();
      if (!props.has(key) || val == null || val.isJsonNull()) continue;
      JsonObject propSchema = props.getAsJsonObject(key);
      ValidationResult fieldCheck = validateField(toolName, key, propSchema, val);
      if (!fieldCheck.ok()) return fieldCheck;
    }

    return validateCrossFieldContract(toolName, args);
  }

  private static ValidationResult validateField(
      String toolName, String key, JsonObject propSchema, JsonElement val) {
    String expectedType =
        propSchema.has("type") && propSchema.get("type").isJsonPrimitive()
            ? propSchema.get("type").getAsString()
            : "";
    switch (expectedType) {
      case "string" -> {
        if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isString()) {
          return typeError(toolName, key, "string");
        }
        String strVal = val.getAsString();
        if (propSchema.has("enum") && propSchema.get("enum").isJsonArray()) {
          boolean match = false;
          for (JsonElement e : propSchema.getAsJsonArray("enum")) {
            if (e.getAsString().equals(strVal)) {
              match = true;
              break;
            }
          }
          if (!match) {
            return new ValidationResult(
                false,
                "ENUM_OUT_OF_RANGE",
                toolName,
                toolName + "." + key + " 取值 `" + strVal + "` 不在允许枚举内，整批未执行",
                "允许值：" + propSchema.getAsJsonArray("enum"),
                minimalExample(toolName));
          }
        }
      }
      case "integer" -> {
        if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isNumber()) {
          return typeError(toolName, key, "integer");
        }
        long num;
        try {
          BigDecimal bd = val.getAsBigDecimal();
          num = bd.longValueExact();
        } catch (Exception e) {
          return typeError(toolName, key, "integer");
        }
        if (propSchema.has("minimum") && num < propSchema.get("minimum").getAsLong()) {
          return new ValidationResult(
              false,
              "VALUE_OUT_OF_RANGE",
              toolName,
              toolName + "." + key + "=" + num + " 小于下限 " + propSchema.get("minimum").getAsLong() + "，整批未执行",
              "请调整到 [" + propSchema.get("minimum").getAsLong() + ", "
                  + (propSchema.has("maximum") ? propSchema.get("maximum").getAsLong() : "∞") + "]",
              minimalExample(toolName));
        }
        if (propSchema.has("maximum") && num > propSchema.get("maximum").getAsLong()) {
          return new ValidationResult(
              false,
              "VALUE_OUT_OF_RANGE",
              toolName,
              toolName + "." + key + "=" + num + " 超过上限 " + propSchema.get("maximum").getAsLong() + "，整批未执行",
              "请调整到 [" + (propSchema.has("minimum") ? propSchema.get("minimum").getAsLong() : "-∞")
                  + ", " + propSchema.get("maximum").getAsLong() + "]",
              minimalExample(toolName));
        }
      }
      case "number" -> {
        if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isNumber()) {
          return typeError(toolName, key, "number");
        }
      }
      case "boolean" -> {
        if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isBoolean()) {
          return typeError(toolName, key, "boolean");
        }
      }
      case "array" -> {
        if (!val.isJsonArray()) return typeError(toolName, key, "array");
      }
      case "object" -> {
        if (!val.isJsonObject()) return typeError(toolName, key, "object");
      }
      default -> {}
    }
    return ValidationResult.pass();
  }

  private static ValidationResult validateCrossFieldContract(String toolName, JsonObject args) {
    return switch (toolName) {
      case "fetch", "deposit" -> {
        boolean hasPlace = hasNonBlankString(args, "place");
        boolean hasObject = hasNonBlankString(args, "object");
        if (!hasPlace && !hasObject) {
          yield new ValidationResult(
              false,
              "MISSING_TARGET",
              toolName,
              toolName + " 必须提供 place 或 object，整批未执行",
              "请提供已记住地点 place 或 query_world/scan_world 返回的 object",
              minimalExample(toolName));
        }
        yield ValidationResult.pass();
      }
      case "go_to" -> {
        boolean hasPlace = hasNonBlankString(args, "place");
        boolean hasObject = hasNonBlankString(args, "object");
        boolean hasCoords = args.has("x") && args.has("z");
        if (!hasPlace && !hasObject && !hasCoords) {
          yield new ValidationResult(
              false,
              "MISSING_TARGET",
              toolName,
              "go_to 须至少指定 place、object 或成对坐标 x+z，整批未执行",
              "建议优先使用 place 或 query_world 返回的 object",
              minimalExample(toolName));
        }
        yield ValidationResult.pass();
      }
      case "run_order" -> {
        String kind = hasNonBlankString(args, "kind") ? args.get("kind").getAsString() : "supply";
        String item = hasNonBlankString(args, "item") ? args.get("item").getAsString().trim() : "";
        if (!item.matches("[a-z0-9_.-]+:[a-z0-9_./-]+(#sha256:[a-f0-9]{64})?")) {
          yield new ValidationResult(
              false,
              "INVALID_CONTRACT",
              toolName,
              "run_order 的 item 须为注册ID或完整NBT指纹，整批未执行",
              "例如 minecraft:iron_ingot",
              minimalExample(toolName));
        }
        if (Set.of("craft", "smelt").contains(kind) && item.contains("#")) {
          yield new ValidationResult(
              false,
              "INVALID_CONTRACT",
              toolName,
              "run_order(kind=" + kind + ") 首版仅支持普通无NBT产物，整批未执行",
              "请传入不带 #sha256 的注册ID",
              minimalExample(toolName));
        }
        String input = hasNonBlankString(args, "input") ? args.get("input").getAsString().trim() : "";
        if ("smelt".equals(kind) && !input.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
          yield new ValidationResult(
              false,
              "INVALID_CONTRACT",
              toolName,
              "run_order(kind=smelt) 必须提供合法原料注册ID input，整批未执行",
              "例如 input=\"minecraft:raw_iron\", item=\"minecraft:iron_ingot\"",
              minimalExample(toolName));
        }
        long count =
            args.has("count") && args.get("count").isJsonPrimitive()
                ? args.get("count").getAsBigDecimal().longValue()
                : 32L;
        long maxCount = "stock".equals(kind) ? 256L : 64L;
        if (count < 1L || count > maxCount) {
          yield new ValidationResult(
              false,
              "VALUE_OUT_OF_RANGE",
              toolName,
              "run_order(kind=" + kind + ") count 必须为 1.." + maxCount + "，整批未执行",
              "请将 count 调整为 1.." + maxCount,
              minimalExample(toolName));
        }
        long low =
            args.has("low") && args.get("low").isJsonPrimitive()
                ? args.get("low").getAsBigDecimal().longValue()
                : ("stock".equals(kind) ? count : 0L);
        if (low < 0L || low > count) {
          yield new ValidationResult(
              false,
              "INVALID_CONTRACT",
              toolName,
              "run_order 的 low(" + low + ") 必须满足 0 <= low <= count(" + count + ")，整批未执行",
              "请调整 low 不超过 count",
              minimalExample(toolName));
        }
        String src = hasNonBlankString(args, "source") ? args.get("source").getAsString().trim() : "";
        String dst = hasNonBlankString(args, "destination") ? args.get("destination").getAsString().trim() : "";
        if (Set.of("supply", "stock").contains(kind) && src.isBlank()) {
          yield new ValidationResult(
              false,
              "INVALID_CONTRACT",
              toolName,
              "run_order(kind=" + kind + ") 必须指定来源箱 source，整批未执行",
              "请填写当前世界已记住的来源箱名称 source",
              minimalExample(toolName));
        }
        if (src.length() > 128 || dst.length() > 128) {
          yield new ValidationResult(
              false,
              "VALUE_OUT_OF_RANGE",
              toolName,
              "run_order 的 source/destination 名称长度不能超过 128 字符，整批未执行",
              "请使用短地点名称",
              minimalExample(toolName));
        }
        if (!src.isBlank() && src.equals(dst)) {
          yield new ValidationResult(
              false,
              "INVALID_CONTRACT",
              toolName,
              "run_order 的 source 与 destination 不能相同，整批未执行",
              "请指定不同的来源箱和交付箱",
              minimalExample(toolName));
        }
        yield ValidationResult.pass();
      }
      case "click_slot" -> {
        if (!args.has("view_id") && !args.has("gui_view")) {
          yield new ValidationResult(
              false,
              "MISSING_VIEW_ID",
              toolName,
              "click_slot 缺少 view_id（或 gui_view），整批未执行",
              "请先调用 inspect_menu/inspect_gui 获取最新视图编号",
              minimalExample(toolName));
        }
        yield ValidationResult.pass();
      }
      default -> ValidationResult.pass();
    };
  }

  public static JsonObject minimalExample(String toolName) {
    JsonObject ex = new JsonObject();
    if (toolName == null) return ex;
    switch (toolName) {
      case "fetch" -> {
        ex.addProperty("object", "chest_1");
        ex.addProperty("item", "minecraft:iron_ingot");
        ex.addProperty("count", 8);
      }
      case "deposit" -> {
        ex.addProperty("place", "交付箱");
        ex.addProperty("item", "minecraft:iron_ingot");
        ex.addProperty("count", 8);
      }
      case "run_order" -> {
        ex.addProperty("kind", "smelt");
        ex.addProperty("item", "minecraft:iron_ingot");
        ex.addProperty("input", "minecraft:raw_iron");
        ex.addProperty("count", 8);
        ex.addProperty("destination", "交付箱");
      }
      case "task_result", "task_status" -> {
        ex.addProperty("task_id", "rcpt_1");
        ex.addProperty("offset", 0);
        ex.addProperty("limit", 800);
      }
      case "mine_expedition" -> {
        ex.addProperty("block", "minecraft:iron_ore");
        ex.addProperty("goal", "items");
        ex.addProperty("count", 8);
        ex.addProperty("mode", "vein");
      }
      case "go_to" -> ex.addProperty("place", "仓库");
      case "click_slot" -> {
        ex.addProperty("slot", 0);
        ex.addProperty("menu_id", 1);
        ex.addProperty("menu_state_id", 1);
        ex.addProperty("view_id", 1);
        ex.addProperty("type", "PICKUP");
      }
      case "gui_distribute" -> {
        ex.addProperty("gui_view", 1);
        ex.addProperty("source", 10);
        var slots = new JsonArray();
        slots.add(1);
        slots.add(2);
        ex.add("slots", slots);
      }
      case "craft_grid" -> {
        var grid = new JsonObject();
        grid.addProperty("1", "minecraft:oak_planks");
        grid.addProperty("4", "minecraft:oak_planks");
        ex.add("slots", grid);
        ex.addProperty("times", 1);
      }
      case "configure_pipe" -> {
        ex.addProperty("x", 0);
        ex.addProperty("y", 64);
        ex.addProperty("z", 0);
        ex.addProperty("side", "north");
        ex.addProperty("mode", "extract");
      }
      case "gui_put_role" -> {
        ex.addProperty("role", "input");
        ex.addProperty("item", "minecraft:raw_iron");
        ex.addProperty("count", 8);
      }
      case "gui_take_role" -> {
        ex.addProperty("role", "output");
        ex.addProperty("min_count", 1);
      }
      case "select_tool_profile" -> ex.addProperty("profile", "production");
      case "use_crosshair" -> {
        ex.addProperty("hand", "main");
        ex.addProperty("mode", "tap");
        ex.addProperty("expected_type", "block");
      }
      case "material_prep" -> {
        ex.addProperty("action", "plan");
        var arr = new JsonArray();
        var item = new JsonObject();
        item.addProperty("item", "minecraft:spruce_planks");
        item.addProperty("target", 64);
        arr.add(item);
        ex.add("items", arr);
        var dest = new JsonObject();
        dest.addProperty("ref", "建筑箱");
        ex.add("destination", dest);
      }
      default -> {}
    }
    return ex;
  }

  private static ValidationResult typeError(String toolName, String key, String expected) {
    return new ValidationResult(
        false,
        "INVALID_FIELD_TYPE",
        toolName,
        toolName + "." + key + " 类型必须为 " + expected + "，整批未执行",
        "请按 schema 字段类型修正后重试",
        minimalExample(toolName));
  }

  private static boolean hasNonBlankString(JsonObject o, String k) {
    return o.has(k)
        && o.get(k).isJsonPrimitive()
        && o.getAsJsonPrimitive(k).isString()
        && !o.get(k).getAsString().isBlank();
  }

  private ToolContractValidator() {}
}
