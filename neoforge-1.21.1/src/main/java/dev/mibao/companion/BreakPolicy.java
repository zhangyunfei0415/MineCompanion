package dev.mibao.companion;

import java.util.Set;

/**
 * Explicit dismantling is separate from broad resource collection. No container-content guessing.
 */
public final class BreakPolicy {
  private static final Set<String> CONTAINERS =
      Set.of(
          "minecraft:chest",
          "minecraft:trapped_chest",
          "minecraft:barrel",
          "minecraft:furnace",
          "minecraft:blast_furnace",
          "minecraft:smoker",
          "minecraft:hopper",
          "minecraft:dispenser",
          "minecraft:dropper",
          "minecraft:brewing_stand");

  public static boolean simpleDecoration(String id) {
    return id.startsWith("minecraft:")
        && (id.endsWith("_sign")
            || id.endsWith("_banner")
            || id.endsWith("_bed")
            || id.equals("minecraft:flower_pot")
            || id.startsWith("minecraft:potted_"));
  }

  public static boolean isSelfRetainingPortableContainer(String id) {
    if (id == null || id.isBlank()) return false;
    String lower = id.toLowerCase(java.util.Locale.ROOT);
    return (lower.startsWith("minecraft:") && lower.endsWith("shulker_box"))
        || (lower.startsWith("sophisticatedbackpacks:") && lower.contains("backpack"));
  }

  public static boolean requiresSneakToPlace(String id) {
    if (id == null || id.isBlank()) return false;
    String lower = id.toLowerCase(java.util.Locale.ROOT);
    return lower.startsWith("sophisticatedbackpacks:") && lower.contains("backpack");
  }

  public static String denial(
      String id, boolean blockEntity, boolean targeted, boolean confirm, boolean freshEmpty) {
    return denial(id, blockEntity, targeted, confirm, freshEmpty, false);
  }

  public static String denial(
      String id,
      boolean blockEntity,
      boolean targeted,
      boolean confirm,
      boolean freshEmpty,
      boolean verifiedGenericStorage) {
    return denial(id, blockEntity, targeted, confirm, freshEmpty, verifiedGenericStorage, false);
  }

  public static String denial(
      String id,
      boolean blockEntity,
      boolean targeted,
      boolean confirm,
      boolean freshEmpty,
      boolean verifiedGenericStorage,
      boolean isLeavesBlock) {
    return denial(
        id, blockEntity, targeted, confirm, freshEmpty, verifiedGenericStorage, isLeavesBlock, false);
  }

  public static String denial(
      String id,
      boolean blockEntity,
      boolean targeted,
      boolean confirm,
      boolean freshEmpty,
      boolean verifiedGenericStorage,
      boolean isLeavesBlock,
      boolean verifiedEmptyMachine) {
    if (DismantleCatalog.isHardRefused(id))
      return "[BLOCK_PROTECTED] 该目标属永久保护方块，不可由通用拆除执行器处理";
    if (!blockEntity || simpleDecoration(id)) return "";
    if (!targeted) {
      if (isLeavesBlock && DismantleCatalog.allows(id)) return "";
      return "[BLOCK_ENTITY_PROTECTED] 批量采集不拆存储/机器；使用定点break_block";
    }
    if (isSelfRetainingPortableContainer(id)) {
      return confirm ? "" : "[CONFIRM_REQUIRED] 拆收便携背包/潜影盒需要confirm=true";
    }
    if (!CONTAINERS.contains(id) && !verifiedGenericStorage) {
      if (DismantleCatalog.allows(id)) {
        return confirm ? "" : "[CONFIRM_REQUIRED] 拆除已登记的机器组件仍需confirm=true";
      }
      if (verifiedEmptyMachine) {
        return confirm ? "" : "[CONFIRM_REQUIRED] 机器已核实内部物品为空，拆除仍需confirm=true";
      }
      return "[UNSUPPORTED_MACHINE] 未登记机器可能含内部物品；请先 open_container 清空并核实槽位为空后再带 confirm=true 执行定点 break_block"
          + DismantleCatalog.hint(id);
    }
    if (!confirm) return "[CONFIRM_REQUIRED] 拆容器需要confirm=true与刚打开核实的空库存";
    return freshEmpty ? "" : "[CONTAINER_OBSERVATION_REQUIRED] 先实际打开并核实空容器，再明确拆除；历史库存不能证明现在为空";
  }

  private BreakPolicy() {}
}
