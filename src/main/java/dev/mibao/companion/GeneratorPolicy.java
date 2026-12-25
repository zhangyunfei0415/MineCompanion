package dev.mibao.companion;

import java.util.*;

/**
 * Pure safety policy for cobblestone/basalt generators and background auto-clicker/hold actions.
 * Zero {@code net.minecraft.*} dependencies for offline JUnit verification.
 */
public final class GeneratorPolicy {
  public static final Set<String> GENERATOR_BLOCKS =
      Set.of(
          "minecraft:cobblestone",
          "minecraft:stone",
          "minecraft:cobbled_deepslate",
          "minecraft:deepslate",
          "minecraft:basalt",
          "minecraft:smooth_basalt",
          "minecraft:granite",
          "minecraft:diorite",
          "minecraft:andesite",
          "minecraft:obsidian",
          "create:limestone",
          "create:scoria",
          "create:veridium",
          "create:asurine",
          "create:crimsite",
          "create:ochrum");

  public enum FluidVerdict {
    OK,
    PLAYER_UNSAFE,
    ABOVE_HAZARD,
    HORIZONTAL_FIRE,
    BULK_FLUID,
    NOT_GENERATOR
  }

  public enum AutoMode {
    MINE_HOLD("刷石机/定点连挖"),
    ATTACK_CLICK("刷怪塔/满蓄力连点"),
    USE_HOLD("曲柄/长按右键"),
    USE_CLICK("筛网/定时连点右键"),
    SNEAK_PULSE("蹲起/催熟作物");

    public final String label;

    AutoMode(String label) {
      this.label = label;
    }

    public static AutoMode parse(String raw) {
      if (raw == null || raw.isBlank()) return MINE_HOLD;
      return switch (raw.strip().toUpperCase(Locale.ROOT)) {
        case "ATTACK_CLICK", "ATTACK", "MOB", "打怪" -> ATTACK_CLICK;
        case "USE_HOLD", "CRANK", "HOLD_USE", "曲柄" -> USE_HOLD;
        case "USE_CLICK", "SIEVE", "BONEMEAL", "筛网" -> USE_CLICK;
        case "SNEAK_PULSE", "SNEAK", "TWERK", "GROW", "催熟", "蹲起" -> SNEAK_PULSE;
        default -> MINE_HOLD;
      };
    }
  }

  public static boolean isPlantTargetComplete(
      String initialBlockId, String currentBlockId, int currentAge, int maxAge) {
    if (initialBlockId != null
        && currentBlockId != null
        && !initialBlockId.isEmpty()
        && !initialBlockId.equals(currentBlockId)) {
      return true;
    }
    return maxAge > 0 && currentAge >= maxAge;
  }

  public static boolean shouldDrainBlockEntity(
      boolean hasRemainingFilterItem,
      boolean hasBeContentsOrProgress,
      int drainClicksWithoutProgress,
      int maxDrainClicks) {
    return !hasRemainingFilterItem
        && hasBeContentsOrProgress
        && drainClicksWithoutProgress < Math.max(1, maxDrainClicks);
  }

  public static boolean hasAutoActionFoodNeed(int foodLevel, int threshold) {
    return foodLevel <= Math.max(4, Math.min(18, threshold));
  }

  public static boolean isAllowedAutoActionScreen(
      boolean hasRefillMove,
      boolean screenOpen,
      boolean isInventoryScreen,
      boolean isPlayerInventoryMenu) {
    if (!isPlayerInventoryMenu) return false;
    if (!screenOpen) return true;
    return hasRefillMove && isInventoryScreen;
  }

  private static final java.util.regex.Pattern QUOTED_RESOURCE_ID_PATTERN =
      java.util.regex.Pattern.compile("\"([a-z0-9_.-]+:[a-z0-9_./-]+)\"");
  private static final java.util.regex.Pattern BARE_RESOURCE_ID_PATTERN =
      java.util.regex.Pattern.compile(
          "(?<![a-z0-9_\"'])[a-z][a-z0-9_.-]*:[a-z][a-z0-9_./-]*(?![a-z0-9_\"'])");

  public static boolean hasDrainableBlockEntityEntry(String key, String rawValue) {
    if (key == null || key.isBlank() || rawValue == null) return false;
    String lower = key.strip().toLowerCase(Locale.ROOT);
    if (Set.of("mesh", "x", "y", "z", "id", "forgecaps").contains(lower)
        || lower.contains("tick")
        || lower.contains("time")
        || lower.contains("anim")
        || lower.contains("render")
        || lower.contains("last")
        || lower.contains("cooldown")
        || lower.contains("uuid")
        || lower.contains("owner")
        || lower.contains("seed")
        || lower.contains("bob")) {
      return false;
    }
    String trimmed = rawValue.strip();
    if (trimmed.isEmpty()) return false;
    if (lower.contains("progress")) {
      String numeric = trimmed.replaceAll("[fFdDbBsSlL]$", "");
      try {
        return Double.parseDouble(numeric) > 1e-4;
      } catch (NumberFormatException ignored) {
        return !numeric.equals("0") && !numeric.equals("0.0");
      }
    }
    if (lower.contains("content")
        || lower.contains("input")
        || lower.contains("item")
        || lower.contains("inventory")
        || lower.contains("stack")
        || lower.contains("sieve")
        || lower.contains("stored")) {
      if (trimmed.equals("{}") || trimmed.equals("[]")) return false;
      String lowerVal = trimmed.toLowerCase(Locale.ROOT);
      boolean sawId = false;
      var quoted = QUOTED_RESOURCE_ID_PATTERN.matcher(lowerVal);
      while (quoted.find()) {
        sawId = true;
        String id = quoted.group(1);
        if (!id.equals("minecraft:air") && !id.equals("minecraft:empty")) return true;
      }
      if (!sawId) {
        var bare = BARE_RESOURCE_ID_PATTERN.matcher(lowerVal);
        while (bare.find()) {
          sawId = true;
          String id = bare.group();
          if (!id.equals("minecraft:air") && !id.equals("minecraft:empty")) return true;
        }
      }
      if (sawId) return false;
      if ((trimmed.startsWith("{") || trimmed.startsWith("["))
          && (lowerVal.contains("slot:") || lowerVal.contains("id:"))) {
        return false;
      }
      return !trimmed.equals("0") && !trimmed.equals("0b") && !trimmed.equals("0s");
    }
    return false;
  }

  private GeneratorPolicy() {}

  public static FluidVerdict verdict(
      String blockId,
      boolean targeted,
      boolean explicitAllowFluidNeighbor,
      boolean fluidOrFireAbove,
      boolean hasHorizontalFluid,
      boolean hasHorizontalFire,
      boolean playerDryAndSafe,
      Collection<String> extraGeneratorBlocks) {
    if (!playerDryAndSafe) return FluidVerdict.PLAYER_UNSAFE;
    if (fluidOrFireAbove) return FluidVerdict.ABOVE_HAZARD;
    if (hasHorizontalFire) return FluidVerdict.HORIZONTAL_FIRE;
    if (!hasHorizontalFluid) return FluidVerdict.OK;
    if (!targeted) return FluidVerdict.BULK_FLUID;
    if (explicitAllowFluidNeighbor) return FluidVerdict.OK;
    if (blockId == null || blockId.isBlank()) return FluidVerdict.NOT_GENERATOR;
    if (GENERATOR_BLOCKS.contains(blockId)
        || WhitelistPolicy.matchesPrefixOrExact(blockId, extraGeneratorBlocks)) {
      return FluidVerdict.OK;
    }
    return FluidVerdict.NOT_GENERATOR;
  }

  public static boolean allowFluidNeighbor(
      String blockId,
      boolean targeted,
      boolean explicitAllowFluidNeighbor,
      boolean fluidOrFireAbove,
      boolean hasHorizontalFluid,
      boolean playerDryAndSafe) {
    return allowFluidNeighbor(
        blockId,
        targeted,
        explicitAllowFluidNeighbor,
        fluidOrFireAbove,
        hasHorizontalFluid,
        playerDryAndSafe,
        List.of());
  }

  public static boolean allowFluidNeighbor(
      String blockId,
      boolean targeted,
      boolean explicitAllowFluidNeighbor,
      boolean fluidOrFireAbove,
      boolean hasHorizontalFluid,
      boolean playerDryAndSafe,
      Collection<String> extraGeneratorBlocks) {
    return verdict(
            blockId,
            targeted,
            explicitAllowFluidNeighbor,
            fluidOrFireAbove,
            hasHorizontalFluid,
            false,
            playerDryAndSafe,
            extraGeneratorBlocks)
        == FluidVerdict.OK;
  }

  public static int clampIntervalTicks(int ticks) {
    return Math.max(0, Math.min(200, ticks));
  }

  public static int clampMaxSeconds(int seconds) {
    return Math.max(5, Math.min(600, seconds));
  }
}
