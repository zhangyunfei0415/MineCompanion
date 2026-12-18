package dev.mibao.companion;

import com.google.gson.*;
import java.util.HashSet;
import java.util.UUID;

/** Common argument validation for blueprint material sources and recovery. */
final class BlueprintPrepareArgs {
  private record Position(int x, int y, int z) {}

  static String validate(JsonObject args) {
    try {
      if (args == null) throw new IllegalArgumentException("备料参数必须为对象");
      Position table = args.has("table") ? position(args.get("table")) : null;
      int furnaceArguments = (args.has("furnace") ? 1 : 0) + (args.has("fuel") ? 1 : 0)
          + (args.has("max_fuel") ? 1 : 0);
      Position furnace = null;
      if (furnaceArguments != 0) {
        if (furnaceArguments != 3)
          throw new IllegalArgumentException("使用熔炉须同时指定 furnace、fuel、max_fuel");
        furnace = position(args.get("furnace"));
        if (furnace.equals(table))
          throw new IllegalArgumentException("熔炉与工作台不能使用相同坐标");
        var fuel = args.get("fuel");
        if (!fuel.isJsonPrimitive() || !fuel.getAsJsonPrimitive().isString()
            || !fuel.getAsString().matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
          throw new IllegalArgumentException("fuel 必须是具体燃料的注册 ID");
        int count = coordinate(args, "max_fuel");
        if (count < 1 || count > 64)
          throw new IllegalArgumentException("max_fuel 必须为 1..64");
      }
      if (args.has("sources")) {
        if (!args.get("sources").isJsonArray())
          throw new IllegalArgumentException("sources 必须是坐标数组");
        var positions = new HashSet<Position>();
        var entries = args.getAsJsonArray("sources");
        if (entries.size() > 16) throw new IllegalArgumentException("sources 最多 16 处");
        int terminals = 0;
        for (var entry : entries) {
          var location = position(entry);
          if (location.equals(table) || location.equals(furnace))
            throw new IllegalArgumentException("工作站与储物来源不能使用相同坐标");
          if (!positions.add(location))
            throw new IllegalArgumentException("sources 不能包含重复坐标");
          if (!kind(entry.getAsJsonObject()).equals("chest") && ++terminals > 1)
            throw new IllegalArgumentException("每次备料只允许一个网络终端");
        }
      }
      if (args.has("reconcile")) {
        var id = args.get("reconcile");
        if (!id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()
            || !UUID.fromString(id.getAsString()).toString().equals(id.getAsString()))
          throw new IllegalArgumentException("reconcile 需使用原操作的 UUID");
      }
      return "";
    } catch (IllegalArgumentException invalid) {
      return "[INVALID_ARGUMENT] " + invalid.getMessage();
    }
  }

  private static Position position(JsonElement element) {
    if (!element.isJsonObject()) throw new IllegalArgumentException("来源和工作台须填写 x/y/z");
    var entry = element.getAsJsonObject();
    return new Position(coordinate(entry, "x"), coordinate(entry, "y"), coordinate(entry, "z"));
  }

  static String kind(JsonObject entry) {
    if (!entry.has("kind")) return "chest";
    var kind = entry.get("kind");
    if (kind.isJsonPrimitive() && kind.getAsJsonPrimitive().isString()) {
      String value = kind.getAsString();
      if (value.equals("chest") || value.equals("ae2") || value.equals("rs")) return value;
    }
    throw new IllegalArgumentException("sources.kind 必须为 chest、ae2 或 rs");
  }

  private static int coordinate(JsonObject entry, String axis) {
    var value = entry.get(axis);
    if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
      throw new IllegalArgumentException(axis + " 必须是坐标整数");
    try {
      int coordinate = value.getAsBigDecimal().intValueExact();
      if (Math.abs((long) coordinate) <= 30_000_000) return coordinate;
    } catch (ArithmeticException invalid) {
      throw new IllegalArgumentException(axis + " 必须是坐标整数");
    }
    throw new IllegalArgumentException(axis + " 超出世界坐标范围");
  }
}
