// Kept in the follow-owned source directory; the shared FollowPolicy is package-private.
package dev.mibao.companion;

public final class NeoFollowPolicyAccess {
  public record Steering(float yaw, float pitch, boolean forward, boolean sprint,
                         boolean ascend, boolean descend) {}

  private NeoFollowPolicyAccess() {}

  public static boolean chase(double distance, boolean chasing, String range) {
    return FollowPolicy.chase(distance, chasing, range);
  }

  public static boolean fly(boolean allowed, boolean flying, boolean airborne, boolean grounded,
      double clearance, double dy, double horizontal, boolean blocked) {
    return FollowPolicy.shouldFlyFollow(allowed, flying, airborne, grounded, clearance, dy, horizontal, blocked);
  }

  public static boolean land(boolean flying, boolean airborne, boolean grounded, double clearance,
      double dy, double horizontal, boolean safeGround) {
    return FollowPolicy.shouldLandFromFlight(flying, airborne, grounded, clearance, dy, horizontal, safeGround);
  }

  public static Steering steer(double dx, double dy, double dz, String range, boolean chasing,
      boolean sprint, boolean blocked, boolean ceiling, boolean descend) {
    var input = FollowPolicy.steerFlight(0, 0, 0, dx, dy, dz, range, chasing, sprint, blocked, ceiling, descend);
    return new Steering(input.yaw(), input.pitch(), input.forward(), input.sprint(), input.ascend(), input.descend());
  }
}
