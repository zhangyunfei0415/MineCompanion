package dev.mibao.companion;

import java.util.Map;
import java.util.Set;

/** Only explicitly supported parts may pass through a temporary orientation. */
final class BlueprintFinishPolicy {
  static final int MAX_WRENCH_USES = 4;
  static final int MAX_WATER_DEPTH = 16;
  static final String WATER = "minecraft:water";
  private static final Set<String> HORIZONTAL = Set.of("north", "south", "west", "east");
  private BlueprintFinishPolicy() {}

  static String property(String id, Map<String, String> goal) {
    return switch (id) {
      case "create:encased_fan", "create:water_wheel" ->
          HORIZONTAL.contains(goal.getOrDefault("facing", "")) ? "facing" : "";
      case "create:encased_chain_drive" ->
          Set.of("x", "z").contains(goal.getOrDefault("axis", "")) ? "axis" : "";
      default -> "";
    };
  }

  static boolean canTurn(String id, String key, Map<String, String> current,
      Map<String, String> goal, Set<String> previous, int attempts) {
    if (key.isBlank() || !key.equals(property(id, goal)) || attempts >= MAX_WRENCH_USES)
      return false;
    String value = current.getOrDefault(key, "");
    return !goal.get(key).equals(value) && !previous.contains(value)
        && (key.equals("axis") ? value.equals("x") || value.equals("z") : HORIZONTAL.contains(value));
  }

  /** A new observation may settle one interrupted turn, never authorize a blind replay. */
  static boolean confirmedIntermediate(String expectedId, String observedId,
      Map<String, String> goal, Map<String, String> current, java.util.List<String> tried,
      boolean authoritative) {
    if (!authoritative || !expectedId.equals(observedId) || tried == null || tried.isEmpty()
        || tried.size() > MAX_WRENCH_USES) return false;
    String key = property(expectedId, goal);
    if (key.isEmpty() || !key.equals(property(expectedId, current))) return false;
    String now = current.get(key);
    if (tried.contains(now)) return false;
    String last = tried.get(tried.size() - 1);
    return key.equals("axis") ? Set.of("x", "z").contains(last)
        : HORIZONTAL.contains(last)
            && Set.of("north", "south").contains(now) != Set.of("north", "south").contains(last);
  }

  static boolean waterSource(Map<String, String> goal) {
    return "0".equals(goal.get("level"));
  }

  static boolean falling(Map<String, String> goal) {
    return "8".equals(goal.get("level"));
  }

  static boolean shellReady(int depth, int topClosed, int bottomClosed, int solidSides,
      boolean outerBasin, boolean solidFloor, boolean clickableWall, boolean evaporates) {
    return depth >= 1 && depth <= MAX_WATER_DEPTH && topClosed == 4 && bottomClosed == 4
        && (solidSides == depth * 4 || outerBasin) && solidFloor && clickableWall && !evaporates;
  }
}
