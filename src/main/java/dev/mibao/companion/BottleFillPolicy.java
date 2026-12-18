package dev.mibao.companion;

/**
 * Pure preflight for filling empty glass bottles from an explicitly supplied loaded water source.
 * It never selects an unobserved source and never consumes bottles unless every preflight passes.
 */
final class BottleFillPolicy {
  record Decision(
      boolean ready,
      boolean needsFill,
      int fillCount,
      String code,
      String detail) {}

  private BottleFillPolicy() {}

  static Decision plan(
      int needed,
      int waterBottles,
      int emptyBottles,
      boolean sourceGiven,
      boolean sourceIsWater,
      boolean fillAllowed) {
    return plan(
        needed,
        waterBottles,
        emptyBottles,
        sourceGiven,
        sourceIsWater,
        fillAllowed,
        Integer.MAX_VALUE);
  }

  static Decision plan(
      int needed,
      int waterBottles,
      int emptyBottles,
      boolean sourceGiven,
      boolean sourceIsWater,
      boolean fillAllowed,
      int sourceFillCapacity) {
    return plan(
        needed,
        waterBottles,
        emptyBottles,
        1,
        Integer.MAX_VALUE,
        sourceGiven,
        sourceIsWater,
        fillAllowed,
        sourceFillCapacity);
  }

  static Decision plan(
      int needed,
      int waterBottles,
      int emptyBottles,
      int emptyBottleStacks,
      int freeMainSlots,
      boolean sourceGiven,
      boolean sourceIsWater,
      boolean fillAllowed,
      int sourceFillCapacity) {
    int want = Math.max(0, needed);
    int have = Math.max(0, waterBottles);
    if (have >= want) return new Decision(true, false, 0, "", "");
    int fill = want - have;
    if (!sourceGiven) {
      return new Decision(
          false, false, 0, "MISSING_WATER", "缺少水瓶且未指定已加载水源坐标（water_source）");
    }
    if (!fillAllowed) {
      return new Decision(false, false, 0, "FILL_NOT_AUTHORIZED", "已指定水源但 fill=false，不自动装瓶");
    }
    if (!sourceIsWater) {
      return new Decision(false, false, 0, "WATER_SOURCE_INVALID", "指定水源不是已加载的水或含水炼药锅");
    }
    if (emptyBottles < fill) {
      return new Decision(
          false, false, 0, "MISSING_EMPTY_BOTTLE", "空玻璃瓶不足：需要 " + fill + "，实际 " + Math.max(0, emptyBottles));
    }
    int freedBottleSlot = (emptyBottles == fill && emptyBottleStacks == 1) ? 1 : 0;
    int requiredFreeSlots = Math.max(0, fill - freedBottleSlot);
    if (Math.max(0, freeMainSlots) < requiredFreeSlots) {
      return new Decision(
          false,
          false,
          0,
          "NO_BAG_SPACE_FOR_WATER_BOTTLES",
          "主背包空格不足以接收 " + fill + " 个装水玻璃瓶（需要 " + requiredFreeSlots + " 个空格，否则会掉落在地上）");
    }
    if (sourceFillCapacity < fill) {
      return new Decision(
          false,
          false,
          0,
          "WATER_SOURCE_INSUFFICIENT",
          "已观察水源只够装 " + Math.max(0, sourceFillCapacity) + " 瓶，需要 " + fill + " 瓶；零点击等待补水");
    }
    return new Decision(true, true, fill, "WATER_FILL", "需从已观察水源装瓶 " + fill + " 次");
  }
}
