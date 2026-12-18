package dev.mibao.companion;

import java.util.*;

/**
 * Evidence analyzer for block-entity workstations whose block ID stays unchanged (such as Farmer's
 * Delight Cutting Boards). Never treats swing, animation, sound, or timer expiration alone as proof.
 * Zero {@code net.minecraft.*} dependencies.
 */
public final class WorkstationEvidence {
  public static final int PICKUP_GRACE_TICKS = 18;

  public enum Status {
    INPUT_PLACED,
    PROCESSED_AND_COLLECTED,
    PROCESSED_DROP_UNCOLLECTED,
    UNCONFIRMED
  }

  public record DropLocation(String itemId, int count, double x, double y, double z, String uuid) {}

  public record WorkstationSnapshot(
      String storedFingerprint,
      int storedCount,
      String heldFingerprint,
      int heldCount,
      int heldDamage,
      Map<String, Integer> bagCounts,
      List<DropLocation> nearbyDrops) {}

  public record Verdict(
      Status status,
      boolean earlyConfirmAllowed,
      List<DropLocation> uncollectedDrops,
      String detail) {}

  private WorkstationEvidence() {}

  public static boolean shouldFailUncollectedDrop(Verdict verdict, int elapsedTicks) {
    return verdict != null
        && verdict.status() == Status.PROCESSED_DROP_UNCOLLECTED
        && elapsedTicks >= PICKUP_GRACE_TICKS;
  }

  public static Verdict evaluate(
      WorkstationSnapshot before, WorkstationSnapshot after, boolean hasFreshReceipt) {
    if (!hasFreshReceipt || before == null || after == null) {
      return new Verdict(Status.UNCONFIRMED, false, List.of(), "尚无本次动作之后的新鲜工位与背包证据");
    }

    // 1. Input placement onto an empty board with real held stack consumption.
    boolean boardLoaded =
        before.storedCount() == 0
            && after.storedCount() > 0
            && after.heldCount() < before.heldCount();
    if (boardLoaded) {
      return new Verdict(
          Status.INPUT_PLACED,
          true,
          List.of(),
          "工位已同步确认放入材料（" + after.storedFingerprint() + "×" + after.storedCount() + "）");
    }

    // 2. Processing when stored item cleared or decremented from the board.
    boolean boardProcessed =
        before.storedCount() > 0
            && (after.storedCount() < before.storedCount()
                || !Objects.equals(before.storedFingerprint(), after.storedFingerprint()));
    if (boardProcessed) {
      List<DropLocation> newDrops = findNewDrops(before.nearbyDrops(), after.nearbyDrops());
      if (!newDrops.isEmpty()) {
        DropLocation first = newDrops.get(0);
        return new Verdict(
            Status.PROCESSED_DROP_UNCOLLECTED,
            true,
            newDrops,
            "[DROP_UNCOLLECTED] 工位已切出产出物但仍在地面 ("
                + String.format(Locale.ROOT, "%.1f, %.1f, %.1f", first.x(), first.y(), first.z())
                + ")，优先拾取且禁止重切");
      }
      int bagGain = totalNonInputGain(before.bagCounts(), after.bagCounts(), before.heldFingerprint());
      if (bagGain > 0) {
        // Note: heldDamage == before.heldDamage (no durability loss) does NOT falsify verified bag gain!
        return new Verdict(
            Status.PROCESSED_AND_COLLECTED,
            true,
            List.of(),
            "工位已核实加工并入包 +" + bagGain + " 件");
      }
      return new Verdict(
          Status.UNCONFIRMED,
          false,
          List.of(),
          "[WORKSTATION_OUTPUT_UNLOCATED] 工位材料已消耗但未见新掉落也未进背包（可能被漏斗或他人拦截），禁止重切");
    }

    return new Verdict(
        Status.UNCONFIRMED,
        false,
        List.of(),
        "仅观察到动作发出/音效动画时间流逝，工位与产物尚无真实变化");
  }

  private static List<DropLocation> findNewDrops(
      List<DropLocation> before, List<DropLocation> after) {
    if (after == null || after.isEmpty()) return List.of();
    Set<String> seen = new HashSet<>();
    if (before != null) {
      for (DropLocation d : before) {
        if (d != null && d.uuid() != null && !d.uuid().isBlank()) seen.add(d.uuid());
      }
    }
    List<DropLocation> out = new ArrayList<>();
    for (DropLocation d : after) {
      if (d != null && (d.uuid() == null || d.uuid().isBlank() || !seen.contains(d.uuid()))) {
        out.add(d);
      }
    }
    return List.copyOf(out);
  }

  private static int totalNonInputGain(
      Map<String, Integer> before, Map<String, Integer> after, String toolFp) {
    if (before == null || after == null) return 0;
    int gain = 0;
    for (var e : after.entrySet()) {
      String k = e.getKey();
      if (k.equals(toolFp)) continue;
      int diff = e.getValue() - before.getOrDefault(k, 0);
      if (diff > 0) gain += diff;
    }
    return gain;
  }
}
