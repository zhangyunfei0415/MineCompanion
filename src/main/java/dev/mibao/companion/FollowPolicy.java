package dev.mibao.companion;

/** Stable companion defaults shared by the follow executor and its tests. */
final class FollowPolicy {
  static final int PORTAL_RANGE = 40;
  static final int PORTAL_FRESH_TICKS = 120;
  static final int PORTAL_WALK_TICKS = 600;
  static final int MAX_LANDING_TICKS = 80;

  static boolean settledOnGround(boolean onGround, double velY) {
    return onGround && Math.abs(velY) < 0.08;
  }

  record FlightInput(
      boolean active,
      float yaw,
      float pitch,
      boolean forward,
      boolean sprint,
      boolean ascend,
      boolean descend,
      String phase) {}

  static boolean freshPortal(int ageTicks) {
    return ageTicks >= 0 && ageTicks <= PORTAL_FRESH_TICKS;
  }

  static boolean chase(double distance, boolean alreadyChasing) {
    return alreadyChasing ? distance > 4 : distance >= 7;
  }

  static boolean chase(double distance, boolean alreadyChasing, String rangeMode) {
    if ("CLOSE".equalsIgnoreCase(rangeMode)) return alreadyChasing ? distance > 3 : distance >= 5;
    if ("WIDE".equalsIgnoreCase(rangeMode)) return alreadyChasing ? distance > 8 : distance >= 12;
    return chase(distance, alreadyChasing);
  }

  static boolean allowPortal(String profile, String kind, boolean allowEnd) {
    return kind.equals("nether") && profile.equals("nether")
        || kind.equals("end") && profile.equals("end") && allowEnd;
  }

  static boolean shouldFlyFollow(
      boolean selfCanFly,
      boolean selfAlreadyFlying,
      boolean targetAirborne,
      boolean targetOnGround,
      double verticalGap,
      double horizontalDist,
      boolean groundBlocked) {
    return shouldFlyFollow(
        selfCanFly,
        selfAlreadyFlying,
        targetAirborne,
        targetOnGround,
        targetAirborne ? 2.0 : 0.0,
        verticalGap,
        horizontalDist,
        groundBlocked);
  }

  static boolean shouldFlyFollow(
      boolean selfCanFly,
      boolean selfAlreadyFlying,
      boolean targetAirborne,
      boolean targetOnGround,
      double targetAirClearance,
      double verticalGap,
      double horizontalDist,
      boolean groundBlocked) {
    if (!selfCanFly) return false;
    if (targetAirborne || targetAirClearance >= 1.5) return true;
    if (!targetOnGround && verticalGap >= 2.0) return true;
    if (selfAlreadyFlying) {
      return verticalGap >= 1.8
          || !targetOnGround
          || targetAirClearance >= 1.0
          || groundBlocked
          || horizontalDist > 6.0;
    }
    if (verticalGap >= 3.0 && (groundBlocked || horizontalDist > 5.0)) return true;
    return groundBlocked && Math.hypot(horizontalDist, verticalGap) >= 5.0;
  }

  static boolean shouldLandFromFlight(
      boolean selfFlying,
      boolean targetAirborne,
      boolean targetOnGround,
      double targetAirClearance,
      double verticalGap,
      double horizontalDist,
      boolean safeGroundBelow) {
    return selfFlying
        && !targetAirborne
        && targetOnGround
        && targetAirClearance < 0.6
        && Math.abs(verticalGap) <= 2.2
        && horizontalDist <= 6.5
        && safeGroundBelow;
  }

  static FlightInput steerFlight(
      double selfX,
      double selfY,
      double selfZ,
      double targetX,
      double targetY,
      double targetZ,
      String rangeMode,
      boolean alreadyChasing,
      boolean allowSprint,
      boolean horizontalBlockedAhead,
      boolean headBlockedAbove,
      boolean safeDescendBelow) {
    double stopHoriz =
        "CLOSE".equalsIgnoreCase(rangeMode) ? 3.0 : "WIDE".equalsIgnoreCase(rangeMode) ? 7.0 : 4.0;
    double startHoriz =
        "CLOSE".equalsIgnoreCase(rangeMode) ? 4.5 : "WIDE".equalsIgnoreCase(rangeMode) ? 10.0 : 6.0;
    double dx = targetX - selfX;
    double dz = targetZ - selfZ;
    double horizDist = Math.hypot(dx, dz);
    double desiredY = targetY + 0.5;
    double dy = desiredY - selfY;
    float yaw = horizDist > 1e-4 ? (float) Math.toDegrees(Math.atan2(-dx, dz)) : 0f;
    float pitch =
        (float)
            Math.max(-45.0, Math.min(45.0, Math.toDegrees(-Math.atan2(dy, Math.max(0.5, horizDist)))));
    boolean forward = alreadyChasing ? horizDist > stopHoriz : horizDist >= startHoriz;
    boolean sprint = forward && allowSprint && horizDist > stopHoriz + 3.5;
    boolean ascend = !headBlockedAbove && (dy > 0.75 || (forward && horizontalBlockedAhead));
    boolean descend = !ascend && safeDescendBelow && dy < -0.9;
    boolean active = forward || ascend || descend;
    String phase = active ? "flying_follow" : "flying_hover";
    return new FlightInput(active, yaw, pitch, forward, sprint, ascend, descend, phase);
  }

  private FollowPolicy() {}
}
