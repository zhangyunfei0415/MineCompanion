package dev.mibao.companion.neo.follow;

import static org.junit.jupiter.api.Assertions.*;

import dev.mibao.companion.neo.follow.NeoFollowController.Phase;
import dev.mibao.companion.neo.follow.NeoFollowController.Sample;
import org.junit.jupiter.api.Test;

class NeoFollowControllerTest {
  @Test
  void groundChaseUsesSharedHysteresisAndJumpsOnlyWhenClear() {
    var ground = new Sample(6, 0, 0, false, false, true, false, true, 0,
        false, false, false, true, true);
    assertFalse(NeoFollowController.plan(ground, "STANDARD", true, false, 0).forward());
    assertTrue(NeoFollowController.plan(ground, "STANDARD", true, true, 0).forward());
    var step = new Sample(10, 0, 0, false, false, true, false, true, 0,
        true, true, false, true, true);
    var jump = NeoFollowController.plan(step, "STANDARD", true, false, 0);
    assertEquals(Phase.GROUND, jump.phase());
    assertTrue(jump.forward());
    assertTrue(jump.up());
    assertFalse(jump.engageFlight());
    var gap = new Sample(10, 0, 0, false, false, true, false, true, 0,
        true, false, false, true, true);
    assertEquals(Phase.BLOCKED, NeoFollowController.plan(gap, "STANDARD", true, false, 0).phase());
  }

  @Test
  void clearanceAloneEnablesFlightAndSteeringCombinesHorizontalAndVerticalMotion() {
    var takeoff = new Sample(0, 8, 10, true, false, true, false, false, 3,
        false, false, false, true, true);
    var takeoffMotion = NeoFollowController.plan(takeoff, "STANDARD", true, false, 0);
    assertEquals(Phase.TAKEOFF, takeoffMotion.phase());
    assertTrue(takeoffMotion.engageFlight());
    var air = new Sample(0, 8, 10, true, true, false, false, false, 3,
        false, false, false, true, false);
    var chase = NeoFollowController.plan(air, "STANDARD", true, false, 0);
    assertEquals(Phase.FLYING, chase.phase());
    assertTrue(chase.forward());
    assertTrue(chase.up());
    assertTrue(chase.pitch() < 0);
    var blocked = new Sample(0, 8, 10, true, true, false, true, false, 3,
        true, false, true, false, false);
    assertEquals(Phase.HOVER, NeoFollowController.plan(blocked, "STANDARD", true, false, 0).phase());
  }

  @Test
  void landsWithSupportAndReturnsToGroundOnlyAfterTouchdown() {
    var highApproach = new Sample(2, -8, 0, true, true, false, false, true, 0,
        false, false, false, true, false);
    var lowerAltitude = NeoFollowController.plan(highApproach, "STANDARD", false, false, 0);
    assertEquals(Phase.FLYING, lowerAltitude.phase());
    assertTrue(lowerAltitude.down());
    var approach = new Sample(2, -1, 0, true, true, false, false, true, 0,
        false, false, false, true, true);
    var descend = NeoFollowController.plan(approach, "STANDARD", true, false, 0);
    assertEquals(Phase.LANDING, descend.phase());
    assertTrue(descend.down());
    assertFalse(descend.disengageFlight());
    assertEquals(Phase.HOVER, NeoFollowController.plan(approach, "STANDARD", true, false, 80).phase());
    var noSupport = new Sample(2, -1, 0, true, true, false, false, true, 0,
        false, false, false, true, false);
    assertEquals(Phase.HOVER, NeoFollowController.plan(noSupport, "STANDARD", true, false, 0).phase());
    var touchdown = new Sample(2, 0, 0, true, true, true, false, true, 0,
        false, false, false, true, true);
    var ground = NeoFollowController.plan(touchdown, "STANDARD", true, false, 0);
    assertEquals(Phase.GROUND, ground.phase());
    assertTrue(ground.disengageFlight());
  }
}
