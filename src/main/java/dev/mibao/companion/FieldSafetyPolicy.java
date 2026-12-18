package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.*;

/**
 * Environment safety, closed-cell water hardening verification, hazard-avoiding container
 * approaches, energy-gated aerial checks, and restart/handoff state encapsulation. Zero {@code
 * net.minecraft.*} dependencies.
 */
public final class FieldSafetyPolicy {
  public record Pos3(int x, int y, int z) {}

  public record WorkspaceCheck(boolean safe, String code, String detail) {}

  public record StanceCandidate(
      Pos3 pos,
      boolean dry,
      boolean hazardAdjacent,
      boolean reachable,
      int distanceSq,
      int consecutiveFailures) {}

  public record AerialReadiness(boolean flightAssumedSafe, String recommendedMode, String reason) {}

  private FieldSafetyPolicy() {}

  public static WorkspaceCheck verifyConcreteHardeningWorkspace(
      boolean enclosureFourWallsClosed,
      boolean hasValidFluidRayHit,
      boolean hasEmptyBucketRecoveryRoom,
      boolean fluidStillPresent,
      boolean requestingDig) {
    if (!enclosureFourWallsClosed) {
      return new WorkspaceCheck(false, "[CONCRETE_ENCLOSURE_OPEN]", "4面封闭隔离框尚未闭合，禁止倒水防溢");
    }
    if (!hasValidFluidRayHit) {
      return new WorkspaceCheck(false, "[BUCKET_RAY_MISMATCH]", "流体放置/抽取视线未命中有效内壁目标");
    }
    if (!hasEmptyBucketRecoveryRoom) {
      return new WorkspaceCheck(false, "[BUCKET_RECOVERY_UNSAFE]", "空桶回收格或流体格未确认安全收回条件");
    }
    if (requestingDig && fluidStillPresent) {
      return new WorkspaceCheck(false, "[NEIGHBOR_HAZARD]", "中心流体尚未抽干并核实消退，保留水邻格挖掘拦截");
    }
    return new WorkspaceCheck(true, "", "");
  }

  public static Optional<StanceCandidate> selectSafeContainerApproach(
      List<StanceCandidate> candidates, int maxFailuresPerStance) {
    if (candidates == null || candidates.isEmpty()) return Optional.empty();
    return candidates.stream()
        .filter(c -> c != null && c.reachable() && !c.hazardAdjacent() && c.consecutiveFailures() < maxFailuresPerStance)
        .sorted(
            Comparator.comparing((StanceCandidate c) -> c.dry() ? 0 : 1)
                .thenComparingInt(StanceCandidate::consecutiveFailures)
                .thenComparingInt(StanceCandidate::distanceSq))
        .findFirst();
  }

  public static AerialReadiness assessAerialReadiness(
      boolean chunkLoadedToPerch,
      boolean hasSafeLandingPerch,
      boolean hasReturnRoute,
      Integer verifiedEnergyPercent,
      int minimumSafePercent) {
    if (!chunkLoadedToPerch) {
      return new AerialReadiness(false, "halt_unloaded", "目标落脚点区块未加载，不强行起飞");
    }
    if (!hasSafeLandingPerch || !hasReturnRoute) {
      return new AerialReadiness(false, "scaffold_or_ground", "缺少安全落脚点或返程路线，不依赖滞空作业");
    }
    if (verifiedEnergyPercent == null || verifiedEnergyPercent < minimumSafePercent) {
      return new AerialReadiness(
          false,
          "ground_or_charge",
          verifiedEnergyPercent == null
              ? "胸甲/鞘翅电量未知，禁止将飞行当作保底方案"
              : "胸甲续航电量偏低（" + verifiedEnergyPercent + "%），先行充能或改用安全脚手架");
    }
    return new AerialReadiness(true, "aerial_permitted", "");
  }

  public static JsonObject handoffSummary(
      String taskId,
      String scope,
      String dimension,
      Map<String, Integer> verifiedDelivered,
      Map<String, Integer> manualContributions,
      boolean humanPaused,
      boolean wasDisconnected,
      boolean takeoverReenabled) {
    var o = new JsonObject();
    o.addProperty("task_id", taskId == null ? "" : taskId);
    o.addProperty("scope", scope == null ? "" : scope);
    o.addProperty("dimension", dimension == null ? "" : dimension);
    o.addProperty("human_paused", humanPaused);
    o.addProperty("was_disconnected", wasDisconnected);
    // Never auto-enable takeover on reconnect or model handoff.
    o.addProperty("auto_takeover", false);
    o.addProperty("takeover_enabled", takeoverReenabled);
    var deliv = new JsonObject();
    if (verifiedDelivered != null) verifiedDelivered.forEach(deliv::addProperty);
    o.add("verified_delivered", deliv);
    var manual = new JsonObject();
    if (manualContributions != null) manualContributions.forEach(manual::addProperty);
    o.add("player_contributions", manual);
    o.addProperty("next_step", humanPaused ? "wait_player_resume" : "reobserve_before_resume");
    return o;
  }
}
