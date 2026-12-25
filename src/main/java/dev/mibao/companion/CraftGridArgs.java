package dev.mibao.companion;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Pure parser and 2x2-layout helper for atomic {@code craft_grid} calls (zero {@code
 * net.minecraft.*} dependencies).
 */
public final class CraftGridArgs {
  private static final Set<Integer> SLOTS_2X2 = Set.of(1, 2, 4, 5);

  public record Request(
      Map<Integer, String> slots,
      int times,
      boolean hasTablePos,
      int tx,
      int ty,
      int tz,
      String outputItem,
      boolean closeAfter,
      boolean explicitCloseAfter) {}

  private CraftGridArgs() {}

  public static Request parse(JsonObject args) {
    if (args == null || !args.has("slots") || !args.get("slots").isJsonObject()) {
      throw new IllegalArgumentException("[ARGUMENT_REQUIRED] craft_grid 需要 slots 对象（键 \"1\"..\"9\" 映射到物品 ID）");
    }
    JsonObject rawSlots = args.getAsJsonObject("slots");
    if (rawSlots.size() == 0) {
      throw new IllegalArgumentException("[INVALID_ARGUMENT] slots 不能为空，至少填入 1 个合成格");
    }
    Map<Integer, String> slots = new LinkedHashMap<>();
    for (Map.Entry<String, JsonElement> e : rawSlots.entrySet()) {
      int idx;
      try {
        idx = Integer.parseInt(e.getKey().trim());
      } catch (NumberFormatException nfe) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] slots 键必须是 \"1\"..\"9\"，收到: " + e.getKey());
      }
      if (idx < 1 || idx > 9) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] slots 键超出 1..9: " + idx);
      }
      if (!e.getValue().isJsonPrimitive() || !e.getValue().getAsJsonPrimitive().isString()) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] slots[" + idx + "] 必须是物品 ID 字符串");
      }
      String item = e.getValue().getAsString().trim();
      if (item.isEmpty()) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] slots[" + idx + "] 不能为空字符串");
      }
      slots.put(idx, item);
    }

    int times = 1;
    if (args.has("times") && !args.get("times").isJsonNull()) {
      if (!args.get("times").isJsonPrimitive() || !args.get("times").getAsJsonPrimitive().isNumber()) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] times 必须是整数 1..64");
      }
      double rawTimes = args.get("times").getAsDouble();
      if (!Double.isFinite(rawTimes) || rawTimes != Math.rint(rawTimes) || rawTimes < 1 || rawTimes > 64) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] times 须为 1..64 的整数");
      }
      times = (int) rawTimes;
    }

    boolean hasTablePos = false;
    int tx = 0, ty = 0, tz = 0;
    if (args.has("table_pos") && !args.get("table_pos").isJsonNull()) {
      if (!args.get("table_pos").isJsonObject()) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] table_pos 必须为 {x,y,z} 对象");
      }
      JsonObject tp = args.getAsJsonObject("table_pos");
      tx = Rules.requiredInt(tp, "x");
      ty = Rules.requiredInt(tp, "y");
      tz = Rules.requiredInt(tp, "z");
      hasTablePos = true;
    } else if (args.has("x") && args.has("y") && args.has("z")) {
      tx = Rules.requiredInt(args, "x");
      ty = Rules.requiredInt(args, "y");
      tz = Rules.requiredInt(args, "z");
      hasTablePos = true;
    }

    String outputItem = "";
    if (args.has("output_item") && !args.get("output_item").isJsonNull()) {
      if (!args.get("output_item").isJsonPrimitive() || !args.get("output_item").getAsJsonPrimitive().isString()) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] output_item 必须是字符串");
      }
      outputItem = args.get("output_item").getAsString().trim();
    }

    boolean explicitClose = args.has("close_after") && !args.get("close_after").isJsonNull();
    boolean closeAfter = false;
    if (explicitClose) {
      if (!args.get("close_after").isJsonPrimitive() || !args.get("close_after").getAsJsonPrimitive().isBoolean()) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] close_after 必须是布尔值");
      }
      closeAfter = args.get("close_after").getAsBoolean();
    }

    return new Request(
        Map.copyOf(slots), times, hasTablePos, tx, ty, tz, outputItem, closeAfter, explicitClose);
  }

  public static boolean fits2x2(Map<Integer, String> slots) {
    if (slots == null || slots.isEmpty()) return false;
    for (int key : slots.keySet()) {
      if (!SLOTS_2X2.contains(key)) return false;
    }
    return true;
  }

  public static Map<Integer, String> mapTo2x2Slots(Map<Integer, String> slots) {
    Map<Integer, String> out = new LinkedHashMap<>();
    for (Map.Entry<Integer, String> e : slots.entrySet()) {
      int mapped =
          switch (e.getKey()) {
            case 1 -> 1;
            case 2 -> 2;
            case 4 -> 3;
            case 5 -> 4;
            default -> throw new IllegalArgumentException("[INVALID_ARGUMENT] 槽位 " + e.getKey() + " 超出 2×2 合成格范围");
          };
      out.put(mapped, e.getValue());
    }
    return out;
  }
}
