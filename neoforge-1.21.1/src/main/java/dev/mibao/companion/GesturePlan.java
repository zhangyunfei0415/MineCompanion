package dev.mibao.companion;

import java.util.*;

/** Vanilla right-drag distribution, independent of screen pixels and Mouse Tweaks internals. */
public final class GesturePlan {
  public record Click(int slot, int button, String type) {}

  static final int MAX_TARGETS = 64;

  public static List<Click> oneEach(
      int source, List<Integer> targets, int available, boolean drag) {
    if (source < 0
        || targets == null
        || targets.isEmpty()
        || targets.size() > MAX_TARGETS
        || available < targets.size()
        || new HashSet<>(targets).size() != targets.size()
        || targets.stream().anyMatch(i -> i == null || i < 0 || i == source))
      throw new IllegalArgumentException("[GESTURE_TARGETS] 需1..64个不同目标槽、足够物品，不能含源槽");
    var clicks = new ArrayList<Click>();
    clicks.add(new Click(source, 0, "PICKUP"));
    if (drag && targets.size() > 1) {
      clicks.add(new Click(-999, 4, "QUICK_CRAFT"));
      for (int slot : targets) clicks.add(new Click(slot, 5, "QUICK_CRAFT"));
      clicks.add(new Click(-999, 6, "QUICK_CRAFT"));
    } else for (int slot : targets) clicks.add(new Click(slot, 1, "PICKUP"));
    clicks.add(new Click(source, 0, "PICKUP"));
    return List.copyOf(clicks);
  }

  public static List<Click> leftDragEven(
      int source, List<Integer> targets, int available, boolean returnRemainder) {
    if (source < 0
        || targets == null
        || targets.size() < 2
        || targets.size() > MAX_TARGETS
        || available < targets.size()
        || new HashSet<>(targets).size() != targets.size()
        || targets.stream().anyMatch(i -> i == null || i < 0 || i == source))
      throw new IllegalArgumentException("[GESTURE_TARGETS] 左键均分需2..64个不同目标槽、足够物品，不能含源槽");
    var clicks = new ArrayList<Click>();
    clicks.add(new Click(source, 0, "PICKUP"));
    clicks.add(new Click(-999, 0, "QUICK_CRAFT"));
    for (int slot : targets) clicks.add(new Click(slot, 1, "QUICK_CRAFT"));
    clicks.add(new Click(-999, 2, "QUICK_CRAFT"));
    if (returnRemainder && available % targets.size() != 0) {
      clicks.add(new Click(source, 0, "PICKUP"));
    }
    return List.copyOf(clicks);
  }

  public static List<Click> halfStackMove(int source, int target) {
    if (source < 0 || target < 0 || source == target)
      throw new IllegalArgumentException("[GESTURE_TARGETS] 半堆转移需有效且不同的源与目标槽");
    return List.of(new Click(source, 1, "PICKUP"), new Click(target, 0, "PICKUP"));
  }

  private GesturePlan() {}
}
