package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;

/** Pure, schema-independent validation for GUI distribution gestures. */
final class GuiDistributeArgs {
  private static final String EXAMPLE = "请用 {\"gui_view\":1,\"source\":10,\"slots\":[1,2]}";
  private static final Set<String> MODES = Set.of("one_each", "even", "exact");

  record Request(long view, int source, List<Integer> targets, String mode, List<Integer> perSlot) {
    Request(long view, int source, List<Integer> targets) {
      this(view, source, targets, "one_each", List.of());
    }
  }

  static Request parse(JsonObject args) {
    if (args == null || !args.has("gui_view") || !args.has("source") || !args.has("slots"))
      throw new IllegalArgumentException("[ARGUMENT_REQUIRED] 需要 gui_view、source 和 slots；" + EXAMPLE);
    if (args.has("source_slot") || args.has("target_slots"))
      throw invalid("source_slot / target_slots 无效");
    for (String field : args.keySet())
      if (!Set.of("gui_view", "source", "slots", "mode", "per_slot").contains(field))
        throw invalid("未知字段 " + field);
    long view = integer(args.get("gui_view"), "gui_view", 1, Long.MAX_VALUE);
    int source = (int) integer(args.get("source"), "source", 0, 511);
    var raw = args.get("slots");
    if (!raw.isJsonArray() || raw.getAsJsonArray().isEmpty()
        || raw.getAsJsonArray().size() > GesturePlan.MAX_TARGETS)
      throw invalid("slots 需为含 1..64 个目标槽的数组");
    var targets = new LinkedHashSet<Integer>();
    for (var entry : raw.getAsJsonArray()) {
      int slot = (int) integer(entry, "slots 元素", 0, 511);
      if (slot == source || !targets.add(slot)) throw invalid("目标槽不得重复或包含源槽");
    }
    String mode = "one_each";
    if (args.has("mode") && !args.get("mode").isJsonNull()) {
      var modeEl = args.get("mode");
      if (!modeEl.isJsonPrimitive() || !modeEl.getAsJsonPrimitive().isString()) {
        throw invalid("mode 需为 one_each、even 或 exact");
      }
      mode = modeEl.getAsString().strip().toLowerCase(Locale.ROOT);
      if (!MODES.contains(mode)) throw invalid("mode 需为 one_each、even 或 exact");
    }
    List<Integer> perSlot = List.of();
    if ("exact".equals(mode)) {
      if (!args.has("per_slot") || args.get("per_slot").isJsonNull()) {
        throw new IllegalArgumentException("[ARGUMENT_REQUIRED] mode=exact 时必须提供 per_slot；" + EXAMPLE);
      }
      var ps = args.get("per_slot");
      if (ps.isJsonArray()) {
        var arr = ps.getAsJsonArray();
        if (arr.size() != targets.size()) {
          throw invalid("per_slot 数组长度必须与 slots 数量相同");
        }
        var list = new ArrayList<Integer>(arr.size());
        for (var el : arr) {
          list.add((int) integer(el, "per_slot 元素", 1, 64));
        }
        perSlot = List.copyOf(list);
      } else {
        int val = (int) integer(ps, "per_slot", 1, 64);
        perSlot = Collections.nCopies(targets.size(), val);
      }
    } else if (args.has("per_slot") && !args.get("per_slot").isJsonNull()) {
      throw invalid("per_slot 仅用于 mode=exact");
    }
    if ("even".equals(mode) && targets.size() < 2) {
      throw invalid("mode=even 至少需要 2 个目标槽");
    }
    return new Request(view, source, List.copyOf(targets), mode, perSlot);
  }

  private static long integer(JsonElement entry, String name, long min, long max) {
    if (entry != null && entry.isJsonPrimitive() && entry.getAsJsonPrimitive().isNumber()) {
      try {
        long number = entry.getAsBigDecimal().longValueExact();
        if (number >= min && number <= max) return number;
      } catch (ArithmeticException | NumberFormatException ignored) {}
    }
    throw invalid(name + " 需为 " + min + ".." + max + " 的整数");
  }

  static IllegalArgumentException invalid(String reason) {
    return new IllegalArgumentException("[INVALID_ARGUMENT] " + reason + "；" + EXAMPLE);
  }

  private GuiDistributeArgs() {}
}
