package dev.mibao.companion;

import java.util.LinkedHashMap;
import java.util.Map;

/** Pure completion rules shared with regression tests. */
final class FieldProof {
  static boolean covered(boolean scanComplete, int dark, int unknown) {
    return scanComplete && dark == 0 && unknown == 0;
  }

  static int fuelTicks(int normalTicks, boolean accelerated) {
    return Math.max(0, normalTicks) / (accelerated ? 2 : 1);
  }

  static boolean consumed(
      boolean damageable, int exactBefore, int exactAfter, int typeBefore, int typeAfter) {
    return !damageable && exactAfter < exactBefore && typeAfter < typeBefore;
  }

  static Map<String, Integer> caught(
      Map<String, Integer> before, Map<String, Integer> after, Map<String, Integer> pickedUp) {
    Map<String, Integer> confirmed = new LinkedHashMap<>();
    pickedUp.forEach(
        (key, amount) -> {
          int delta = Math.max(0, after.getOrDefault(key, 0) - before.getOrDefault(key, 0));
          int proven = Math.min(Math.max(0, amount), delta);
          if (proven > 0) confirmed.put(key, proven);
        });
    return confirmed;
  }

  static Map<String, Integer> caughtDirect(
      Map<String, Integer> before,
      Map<String, Integer> after,
      Map<String, Integer> pickedUp,
      boolean allowDirectInventory,
      String excludedRodItemId) {
    Map<String, Integer> confirmed = new LinkedHashMap<>(caught(before, after, pickedUp));
    if (!allowDirectInventory || after == null) return confirmed;
    after.forEach(
        (key, countAfter) -> {
          if (VoidFishingCompat.isSameItemKey(key, excludedRodItemId)) return;
          int countBefore = before == null ? 0 : before.getOrDefault(key, 0);
          int delta = countAfter - countBefore;
          if (delta > 0) {
            confirmed.merge(key, delta, Math::max);
          }
        });
    return confirmed;
  }

  private FieldProof() {}
}
