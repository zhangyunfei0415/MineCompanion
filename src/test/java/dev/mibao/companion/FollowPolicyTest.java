package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class FollowPolicyTest {
  @Test void standingDistanceDoesNotRepeatedlyToggleChase() {
    assertFalse(FollowPolicy.chase(6, false));
    assertTrue(FollowPolicy.chase(7, false));
    assertTrue(FollowPolicy.chase(6, true));
    assertFalse(FollowPolicy.chase(4, true));
  }

  @Test void profilesOnlyAuthorizeTheirOwnNormalPortals() {
    assertTrue(FollowPolicy.allowPortal("nether", "nether", false));
    assertFalse(FollowPolicy.allowPortal("follow", "nether", false));
    assertFalse(FollowPolicy.allowPortal("end", "end", false));
    assertTrue(FollowPolicy.allowPortal("end", "end", true));
    assertFalse(FollowPolicy.allowPortal("end", "gateway", true));
  }

  @Test void creativeAndSurvivalFlightFollowRequireFlightCapabilityAndSteerIn3D() {
    // Player WITHOUT flight (neither creative mayfly nor /fly/modded flight) must NEVER fly.
    assertFalse(FollowPolicy.shouldFlyFollow(false, false, true, false, 4.0, 12.0, 4.0, true));

    // Survival /fly or modded flight (selfCanFly=true) triggers takeoff even when remote target abilities.flying isn't synced (air clearance >= 1.5).
    assertTrue(FollowPolicy.shouldFlyFollow(true, false, false, false, 1.8, 0.5, 3.0, false));
    assertTrue(FollowPolicy.shouldFlyFollow(true, false, true, false, 2.0, 0.5, 3.0, false));
    assertTrue(FollowPolicy.shouldFlyFollow(true, false, false, false, 0.5, 3.0, 2.0, false));
    assertTrue(FollowPolicy.shouldFlyFollow(true, false, false, true, 0.0, 4.0, 6.0, true));
    assertFalse(FollowPolicy.shouldFlyFollow(true, false, false, true, 0.0, 0.5, 3.0, false));

    // Landing only triggers when target is safely grounded (< 0.6 air clearance) nearby AND ground below is verified safe.
    assertTrue(FollowPolicy.shouldLandFromFlight(true, false, true, 0.0, 0.0, 4.0, true));
    assertFalse(FollowPolicy.shouldLandFromFlight(true, false, true, 1.2, 0.0, 4.0, true));
    assertFalse(FollowPolicy.shouldLandFromFlight(true, false, true, 0.0, 0.0, 4.0, false));
    assertFalse(FollowPolicy.shouldLandFromFlight(true, true, false, 2.5, 0.0, 4.0, true));

    // Climb & advance toward elevated distant target.
    var up = FollowPolicy.steerFlight(0, 64, 0, 0, 75, 12, "NORMAL", false, true, false, false, true);
    assertTrue(up.active());
    assertTrue(up.forward());
    assertTrue(up.sprint());
    assertTrue(up.ascend());
    assertFalse(up.descend());
    assertEquals("flying_follow", up.phase());

    // Descend toward lower target only when below is safe; obstacle ahead climbs instead of descending.
    var down = FollowPolicy.steerFlight(0, 80, 0, 0, 64, 2, "NORMAL", false, true, false, false, true);
    assertFalse(down.ascend());
    assertTrue(down.descend());

    var climbObstacle = FollowPolicy.steerFlight(0, 70, 0, 0, 66, 10, "NORMAL", false, false, true, false, true);
    assertTrue(climbObstacle.ascend());
    assertFalse(climbObstacle.descend());
  }
}
