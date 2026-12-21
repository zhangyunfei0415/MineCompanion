package dev.mibao.companion.neo.nav.core;

/** Immutable per-tick motor control output produced by {@link NavExecutorPolicy}. */
public record NavControlCommand(
    float moveForward,
    float moveStrafe,
    float targetYaw,
    float targetPitch,
    boolean jump,
    boolean sneak,
    boolean sprint,
    boolean useInteract,
    long interactTargetKey,
    boolean wantFlying,
    boolean flyAscend,
    boolean flyDescend,
    boolean arrived,
    boolean requestReplan,
    boolean requestSpliceSuffix,
    long spliceFromKey,
    int nextCursor,
    String reason) {

  public static NavControlCommand stop(
      float yaw,
      float pitch,
      boolean wantFlying,
      boolean arrived,
      boolean requestReplan,
      int nextCursor,
      String reason) {
    return new NavControlCommand(
        0.0f,
        0.0f,
        yaw,
        pitch,
        false,
        false,
        false,
        false,
        0L,
        wantFlying,
        false,
        false,
        arrived,
        requestReplan,
        false,
        0L,
        nextCursor,
        reason);
  }
}
