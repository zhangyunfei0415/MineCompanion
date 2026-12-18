package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.Locale;
import java.util.Set;

/** Pure, shared contract for API batches, Harness, desk actions and receipt classification. */
final class BlueprintOperations {
  private BlueprintOperations() {}

  enum Kind {
    OTHER, READ, PREVIEW, CAPTURE, SAVE, PREPARE, RECONCILE, BUILD, RESUME, CLEANUP, STOP;

    boolean writes() {
      return this == SAVE || writesWorld();
    }

    boolean writesWorld() {
      return this == PREPARE || this == RECONCILE || this == BUILD || this == RESUME || this == CLEANUP;
    }

    boolean whileBusy() {
      return this == READ || this == PREVIEW || this == STOP;
    }
  }

  private static final Set<String> TRANSFORM = Set.of("name", "rotation", "mirror");
  private static final Set<String> ANCHOR = Set.of("x", "y", "z", "y_min", "y_max");
  private static final Set<String> BUILD = Set.of(
      "max_blocks", "keep_scaffold", "dry_run", "resume", "scaffold_mode",
      "scaffold_block", "align_create", "fill_water", "expected_sha256");
  private static final Set<String> PREPARE = Set.of(
      "sources", "table", "reconcile", "furnace", "fuel", "max_fuel", "expected_sha256");
  private static final Set<String> RESUME = Set.of("action", "max_blocks", "keep_scaffold");

  static Kind classify(String tool, JsonObject a) {
    if (tool == null || !tool.startsWith("blueprint_")) return Kind.OTHER;
    if (a == null) a = new JsonObject();
    return switch (tool) {
      case "blueprint_list", "blueprint_inspect" -> Kind.READ;
      case "blueprint_capture" -> BlueprintCaptureArgs.saveAction(a) ? Kind.SAVE : Kind.CAPTURE;
      case "blueprint_prepare" -> a.has("reconcile") ? Kind.RECONCILE : Kind.PREPARE;
      case "blueprint_build" -> {
        boolean resume = flag(a, "resume"), preview = flag(a, "dry_run");
        if (resume && preview) throw bad("dry_run 与 resume 不能同时开启");
        yield resume ? Kind.RESUME : preview ? Kind.PREVIEW : Kind.BUILD;
      }
      case "blueprint_status" -> switch (text(a, "action", "status").strip().toLowerCase(Locale.ROOT)) {
        case "status" -> Kind.READ;
        case "pause", "abort" -> Kind.STOP;
        case "resume" -> Kind.RESUME;
        case "cleanup_scaffold" -> Kind.CLEANUP;
        default -> throw bad("action 需为 status、pause、abort、resume 或 cleanup_scaffold");
      };
      default -> throw bad("未知蓝图操作");
    };
  }

  static String validate(String tool, JsonObject args) {
    if ("material_prep".equals(tool)) return MaterialPrepArgs.validate(args);
    if (tool == null || !tool.startsWith("blueprint_")) return "";
    JsonObject a = args == null ? new JsonObject() : args;
    try {
      Kind kind = classify(tool, a);
      if (kind == Kind.CAPTURE || kind == Kind.SAVE) return BlueprintCaptureArgs.validate(a);
      if (tool.equals("blueprint_list")) return "";
      if (tool.equals("blueprint_status")) {
        for (String key : a.keySet()) {
          if (key.equals("action")) continue;
          if (kind == Kind.READ && (key.equals("offset") || key.equals("limit"))) continue;
          if (kind == Kind.RESUME && RESUME.contains(key)) continue;
          throw bad("当前 action 不接受 " + key);
        }
        integer(a, "offset", 0, 0, Integer.MAX_VALUE);
        integer(a, "limit", 20, 1, 64);
        validateSegment(a);
        return "";
      }
      boolean inspect = tool.equals("blueprint_inspect");
      boolean prepare = tool.equals("blueprint_prepare");
      for (String key : a.keySet()) {
        if (TRANSFORM.contains(key) || !inspect && ANCHOR.contains(key)) continue;
        if (!inspect && (prepare ? PREPARE : BUILD).contains(key)) continue;
        throw bad("该操作不接受 " + key);
      }
      validateSegment(a);
      if (kind == Kind.RESUME) {
        for (String key : a.keySet())
          if (!Set.of("resume", "dry_run", "max_blocks", "keep_scaffold").contains(key))
            throw bad("续建由原断点决定图纸和工地，不能指定 " + key);
        return "";
      }
      if (!a.has("name")) return "[ARGUMENT_REQUIRED] 缺少 name";
      if (text(a, "name", "").isBlank()) throw bad("name 不能为空");
      BlueprintFormat.normalizeRotation(integer(a, "rotation", 0, -3600, 3600));
      BlueprintFormat.normalizeMirror(text(a, "mirror", "none"));
      if (inspect) return "";
      if (a.has("expected_sha256")) {
        if (kind == Kind.PREVIEW) throw bad("先预检取得哈希，仅备料和新建接受 expected_sha256");
        if (!text(a, "expected_sha256", "").matches("(?i)[a-f0-9]{64}"))
          throw bad("expected_sha256 需要预检返回的 64 位十六进制哈希");
      }
      int ax = 0, ay = 0, az = 0;
      for (String key : ANCHOR) {
        if (key.startsWith("y_")) continue;
        if (!a.has(key)) return "[ARGUMENT_REQUIRED] 缺少锚点 " + key;
        int v = integer(a, key, 0, -30_000_000, 30_000_000);
        if (key.equals("x")) ax = v;
        else if (key.equals("y")) ay = v;
        else az = v;
      }
      if (CrosshairContext.isSubspaceCoordinate(ax, ay, az)) {
        return CrosshairContext.guardMessage("蓝图施工/备料", ax, ay, az);
      }
      int min = integer(a, "y_min", 0, 0, Integer.MAX_VALUE);
      int max = integer(a, "y_max", -1, -1, Integer.MAX_VALUE);
      if (max != -1 && max < min) throw bad("y_max 不能小于 y_min");
      if (prepare) return BlueprintPrepareArgs.validate(a);
      BlueprintScaffoldPlanner.parseMode(text(a, "scaffold_mode", "auto"));
      text(a, "scaffold_block", "");
      flag(a, "align_create");
      flag(a, "fill_water");
      return "";
    } catch (IllegalArgumentException ex) {
      return ex.getMessage();
    }
  }

  private static void validateSegment(JsonObject a) {
    integer(a, "max_blocks", 0, 0, Integer.MAX_VALUE);
    flag(a, "keep_scaffold");
  }

  static boolean writes(String tool, JsonObject args) {
    if (tool == null) return false;
    if ("material_prep".equals(tool)) return !MaterialPrepArgs.isReadOnly(args);
    if (!tool.startsWith("blueprint_")) return Rules.WRITE.contains(tool);
    try {
      return classify(tool, args).writes();
    } catch (IllegalArgumentException invalid) {
      return true; // Validation will refuse this request. Never grant a malformed read exemption.
    }
  }

  // Stopping a job must remain available while busy, but changes its durable checkpoint.
  static boolean recordsChange(String tool, JsonObject args) {
    if ("material_prep".equals(tool)) return !MaterialPrepArgs.isReadOnly(args);
    return writes(tool, args) || "blueprint_status".equals(tool) && classify(tool, args) == Kind.STOP;
  }

  static void checkHash(String expected, String actual) {
    if (expected != null && !expected.isEmpty() && !expected.equalsIgnoreCase(actual))
      throw new IllegalArgumentException("[BLUEPRINT_HASH_MISMATCH] 图纸已变化，请重新预检");
  }

  static boolean needsRemoval(JsonObject a) {
    return !flag(a, "keep_scaffold")
        && BlueprintScaffoldPlanner.parseMode(text(a, "scaffold_mode", "auto"))
            != BlueprintScaffoldPlanner.Mode.NONE;
  }

  static boolean flag(JsonObject a, String key) {
    if (!a.has(key)) return false;
    var e = a.get(key);
    if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean()) throw bad(key + " 需要布尔值");
    return e.getAsBoolean();
  }

  private static String text(JsonObject a, String key, String fallback) {
    if (!a.has(key)) return fallback;
    var e = a.get(key);
    if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) throw bad(key + " 需要字符串");
    return e.getAsString();
  }

  private static int integer(JsonObject a, String key, int fallback, int lo, int hi) {
    if (!a.has(key)) return fallback;
    var e = a.get(key);
    if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) {
      try {
        int n = e.getAsBigDecimal().intValueExact();
        if (n >= lo && n <= hi) return n;
      } catch (ArithmeticException | NumberFormatException ignored) {
        // Reject fractional and overflowing numbers without Gson's truncating getAsInt.
      }
    }
    throw bad(key + " 需要范围内整数");
  }

  private static IllegalArgumentException bad(String detail) {
    return new IllegalArgumentException("[INVALID_ARGUMENT] " + detail);
  }
}
