package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;

/** Pure arguments for blueprint capture preview and export. */
public final class BlueprintCaptureArgs {
  private static final int MAX_VOLUME = 32_768;
  private static final int MAX_SIDE = 64;

  record Region(int minX, int minY, int minZ, int x, int y, int z, Set<String> exclude, boolean bottom) {}
  record Save(String id, String name) {}

  private BlueprintCaptureArgs() {}

  public static String validate(JsonObject args) {
    try {
      if (saveAction(args)) saveArgs(args);
      else if (args.has("preview_id")) continuation(args);
      else region(args);
      return "";
    } catch (IllegalArgumentException e) {
      return e.getMessage();
    }
  }

  static boolean saveAction(JsonObject args) {
    if (args == null) throw new IllegalArgumentException("[ARGUMENT_REQUIRED] 缺少采集参数");
    if (!args.has("action")) return false;
    return switch (string(args, "action")) {
      case "preview" -> false;
      case "save" -> true;
      default -> throw invalid("action 需为 preview 或 save");
    };
  }

  static Save saveArgs(JsonObject args) {
    rejectExtra(args, Set.of("action", "preview_id", "name"));
    return new Save(previewId(args), fileName(string(args, "name")));
  }

  static String continuation(JsonObject args) {
    rejectExtra(args, Set.of("action", "preview_id"));
    return previewId(args);
  }

  private static String previewId(JsonObject args) {
    String id = string(args, "preview_id");
    if (!id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
      throw invalid("需要当前预览返回的 preview_id");
    return id;
  }

  static Region region(JsonObject args) {
    rejectExtra(args, Set.of("action", "x1", "y1", "z1", "x2", "y2", "z2", "exclude", "exclude_bottom"));
    int x1 = coordinate(args, "x1", 29_999_984), x2 = coordinate(args, "x2", 29_999_984);
    int y1 = coordinate(args, "y1", 32_768), y2 = coordinate(args, "y2", 32_768);
    int z1 = coordinate(args, "z1", 29_999_984), z2 = coordinate(args, "z2", 29_999_984);
    if (CrosshairContext.isSubspaceBox(x1, y1, z1, x2, y2, z2)) {
      throw new IllegalArgumentException(CrosshairContext.guardMessage("蓝图采集", x1, y1, z1));
    }
    int x = Math.abs(x2 - x1) + 1, y = Math.abs(y2 - y1) + 1, z = Math.abs(z2 - z1) + 1;
    if (x > MAX_SIDE || y > MAX_SIDE || z > MAX_SIDE || (long) x * y * z > MAX_VOLUME)
      throw invalid("选区每边最多 " + MAX_SIDE + " 格，总计最多 " + MAX_VOLUME + " 格");
    var exclude = new TreeSet<String>();
    if (args.has("exclude")) {
      var raw = args.get("exclude");
      if (!raw.isJsonArray() || raw.getAsJsonArray().size() > 64)
        throw invalid("exclude 需为最多 64 个注册 ID 的数组");
      for (var entry : raw.getAsJsonArray()) {
        if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()
            || !entry.getAsString().matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
          throw invalid("exclude 元素需为完整注册 ID");
        exclude.add(entry.getAsString());
      }
    }
    boolean bottom = false;
    if (args.has("exclude_bottom")) {
      var raw = args.get("exclude_bottom");
      if (!raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isBoolean())
        throw invalid("exclude_bottom 需为布尔值");
      bottom = raw.getAsBoolean();
    }
    return new Region(Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2),
        x, y, z, Set.copyOf(exclude), bottom);
  }

  private static void rejectExtra(JsonObject args, Set<String> allowed) {
    for (String key : args.keySet())
      if (!allowed.contains(key)) throw invalid("当前采集动作不接收参数 " + key);
  }

  private static int coordinate(JsonObject args, String key, int limit) {
    var v = args.get(key);
    if (v == null) throw new IllegalArgumentException("[ARGUMENT_REQUIRED] 缺少整数坐标 " + key);
    if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
      try {
        int n = v.getAsBigDecimal().intValueExact();
        if (n >= -limit && n <= limit) return n;
      } catch (ArithmeticException | NumberFormatException ignored) {}
    }
    throw invalid(key + " 需为有效范围内的整数坐标");
  }

  private static String string(JsonObject args, String key) {
    var v = args.get(key);
    if (v == null) throw new IllegalArgumentException("[ARGUMENT_REQUIRED] 缺少 " + key);
    if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString())
      throw invalid(key + " 需为字符串");
    return v.getAsString();
  }

  static IllegalArgumentException invalid(String message) {
    return new IllegalArgumentException("[INVALID_ARGUMENT] " + message);
  }

  static String fileName(String input) {
    if (!input.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}(\\.[nN][bB][tT])?"))
      throw invalid("name 需为 1..64 个 ASCII 字母、数字、下划线或连字符，可附 .nbt");
    String lower = input.toLowerCase(Locale.ROOT);
    String stem = lower.endsWith(".nbt") ? lower.substring(0, lower.length() - 4) : lower;
    if (stem.matches("con|prn|aux|nul|com[0-9]|lpt[0-9]"))
      throw invalid("name 不能为保留的设备名称");
    return stem + ".nbt";
  }

}
