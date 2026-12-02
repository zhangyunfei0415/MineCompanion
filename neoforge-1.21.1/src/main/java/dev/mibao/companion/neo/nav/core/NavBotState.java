package dev.mibao.companion.neo.nav.core;

/** Immutable per-tick bot kinematic & capability observation consumed by {@link NavExecutorPolicy}. */
public record NavBotState(
    double x,
    double y,
    double z,
    double vx,
    double vy,
    double vz,
    float yaw,
    float pitch,
    boolean onGround,
    boolean inWater,
    boolean onClimbable,
    boolean isFlying,
    boolean canFly,
    boolean canSprint,
    long currentTick) {

  public static NavBotState onGroundAt(
      double x, double y, double z, float yaw, boolean canFly, boolean canSprint, long tick) {
    return new NavBotState(
        x, y, z, 0.0, 0.0, 0.0, yaw, 0.0f, true, false, false, false, canFly, canSprint, tick);
  }

  public static NavBotState flyingAt(
      double x, double y, double z, float yaw, boolean canFly, boolean canSprint, long tick) {
    return new NavBotState(
        x, y, z, 0.0, 0.0, 0.0, yaw, 0.0f, false, false, false, true, canFly, canSprint, tick);
  }
}
