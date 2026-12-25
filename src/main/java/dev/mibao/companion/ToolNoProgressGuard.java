package dev.mibao.companion;

import java.util.Locale;
import java.util.Set;

/**
 * Pure consecutive no-progress durability wear guard (zero {@code net.minecraft.*} dependencies).
 *
 * <p>Prevents burning through hammers/tools when smashing incompatible blocks (e.g. a compressed
 * iron hammer on uncompressed netherrack dropping the same netherrack) or hitting blocks that yield
 * zero drops across consecutive breaks.
 */
public final class ToolNoProgressGuard {
  public static final int DEFAULT_STRIKE_LIMIT = 3;
  public static final ToolNoProgressGuard SHARED = new ToolNoProgressGuard(DEFAULT_STRIKE_LIMIT);

  public enum Verdict {
    OK,
    STRIKE,
    TRIGGERED
  }

  public record Observation(Verdict verdict, int consecutiveStrikes, String reason) {}

  private final int strikeLimit;
  private String lastToolKey = "";
  private String lastBlockId = "";
  private int strikes;

  public ToolNoProgressGuard() {
    this(DEFAULT_STRIKE_LIMIT);
  }

  public ToolNoProgressGuard(int strikeLimit) {
    this.strikeLimit = Math.max(1, strikeLimit);
  }

  public static boolean isCrushingOrHammerTool(String toolId) {
    if (toolId == null || toolId.isBlank()) return false;
    String low = toolId.toLowerCase(Locale.ROOT);
    return low.contains("hammer") || low.contains("crook") || low.contains("crusher");
  }

  public static boolean isNoProgressLoss(
      String toolId,
      String brokenBlockId,
      int damageDelta,
      boolean blockChanged,
      int totalGainedItems,
      Set<String> gainedItemIds,
      boolean newGroundDropSeen) {
    return isNoProgressLoss(
        toolId,
        brokenBlockId,
        damageDelta,
        blockChanged,
        totalGainedItems,
        gainedItemIds,
        newGroundDropSeen,
        Set.of());
  }

  public static boolean isNoProgressLoss(
      String toolId,
      String brokenBlockId,
      int damageDelta,
      boolean blockChanged,
      int totalGainedItems,
      Set<String> gainedItemIds,
      boolean newGroundDropSeen,
      Set<String> groundDropIds) {
    if (damageDelta <= 0) return false;
    if (!blockChanged) return true;
    if (totalGainedItems <= 0 && !newGroundDropSeen) return true;
    if (isCrushingOrHammerTool(toolId) && brokenBlockId != null && !brokenBlockId.isBlank()) {
      Set<String> observed = new java.util.LinkedHashSet<>();
      if (gainedItemIds != null) observed.addAll(gainedItemIds);
      if (groundDropIds != null) observed.addAll(groundDropIds);
      if (!observed.isEmpty() && observed.size() == 1 && observed.contains(brokenBlockId)) {
        return true;
      }
    }
    return false;
  }

  public synchronized Observation record(String toolKey, String blockId, boolean noProgress) {
    String cleanTool = toolKey == null ? "" : toolKey;
    String cleanBlock = blockId == null ? "" : blockId;
    if (!cleanTool.equals(lastToolKey) || !cleanBlock.equals(lastBlockId)) {
      lastToolKey = cleanTool;
      lastBlockId = cleanBlock;
      strikes = 0;
    }
    if (!noProgress) {
      strikes = 0;
      return new Observation(Verdict.OK, 0, "");
    }
    strikes++;
    if (strikes >= strikeLimit) {
      return new Observation(
          Verdict.TRIGGERED,
          strikes,
          "[NO_PROGRESS_DURABILITY_LOSS] 工具 "
              + cleanTool
              + " 对 "
              + cleanBlock
              + " 连续 "
              + strikes
              + " 次消耗耐久但未产生有效新产出，已自动停手；请检查工具/方块是否匹配，或传 allow_break=true 强制继续");
    }
    return new Observation(
        Verdict.STRIKE,
        strikes,
        "工具 " + cleanTool + " 对 " + cleanBlock + " 磨损无有效新产出（" + strikes + "/" + strikeLimit + "）");
  }

  public synchronized boolean isTripped(String toolKey, String blockId) {
    String cleanTool = toolKey == null ? "" : toolKey;
    String cleanBlock = blockId == null ? "" : blockId;
    return cleanTool.equals(lastToolKey) && cleanBlock.equals(lastBlockId) && strikes >= strikeLimit;
  }

  public synchronized int strikes() {
    return strikes;
  }

  public synchronized void reset() {
    lastToolKey = "";
    lastBlockId = "";
    strikes = 0;
  }
}
