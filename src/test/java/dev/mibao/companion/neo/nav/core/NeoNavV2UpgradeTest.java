package dev.mibao.companion.neo.nav.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mibao.companion.FlightProtectionPolicy;
import dev.mibao.companion.neo.nav.client.ChunkNavSnapshotBuilder;
import dev.mibao.companion.neo.nav.client.NeoNavController;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class NeoNavV2UpgradeTest {

  private static boolean containsAction(NavPath path, MoveAction action) {
    return Arrays.asList(path.actions()).contains(action);
  }

  private static NavContext fullParkourContext(boolean canSprint, boolean allowFullParkour) {
    return new NavContext(
        0,
        128,
        0.6f,
        false,
        canSprint,
        true,
        allowFullParkour,
        true,
        true,
        true,
        true,
        true,
        3,
        256,
        0,
        0,
        false,
        false);
  }

  @Test
  void scaffoldingClimbDownPlansFromTopAndHoldsSneakWhileLadderDoesNot() {
    ArrayNavSnapshot scaffoldSnap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 5, 63, 5, CellKind.SOLID_FULL)
            .fillBox(2, 64, 2, 2, 66, 2, CellKind.SCAFFOLDING)
            .build();

    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);
    NavPath scaffoldPath =
        planner.plan(
            scaffoldSnap, ctx, NavPos.pack(2, 67, 2), new NavGoal.ExactBlock(2, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, scaffoldPath.status());
    assertTrue(containsAction(scaffoldPath, MoveAction.CLIMB_DOWN));

    NavExecutorPolicy policy = new NavExecutorPolicy();
    NavBotState onTop = NavBotState.onGroundAt(2.5, 67.0, 2.5, 0.0f, false, true, 1L);
    NavControlCommand scaffoldCmd = policy.step(onTop, scaffoldPath, scaffoldSnap, null);
    assertTrue(scaffoldCmd.sneak(), "Descending through scaffolding must hold sneak");

    ArrayNavSnapshot ladderSnap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 5, 63, 5, CellKind.SOLID_FULL)
            .fillBox(2, 64, 2, 2, 66, 2, CellKind.CLIMBABLE)
            .build();
    NavPath ladderPath =
        new NavPath(
            new long[] {NavPos.pack(2, 66, 2), NavPos.pack(2, 65, 2)},
            new MoveAction[] {MoveAction.CLIMB_DOWN},
            new double[] {NavMoveModel.CLIMB_DOWN_COST},
            1,
            PlanStatus.REACHED_GOAL);
    policy.reset();
    NavBotState onLadder =
        new NavBotState(2.5, 66.0, 2.5, 0.0, 0.0, 0.0, 0.0f, 0.0f, false, false, true, false, false, false, 1L);
    NavControlCommand ladderCmd = policy.step(onLadder, ladderPath, ladderSnap, null);
    assertFalse(ladderCmd.sneak(), "Descending on a ladder must not hold sneak");
  }

  @Test
  void hazardProximityAndCliffExposurePreferSaferCenterRoute() {
    // Wide hallway z=1..4 with lava trench along z=0: path from (1,64,1) to (8,64,1) should step away from lava
    ArrayNavSnapshot lavaHall =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 10, 63, 4, CellKind.SOLID_FULL)
            .fillBox(1, 63, 0, 8, 63, 0, CellKind.LAVA)
            .build();
    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);
    NavPath safeLane =
        planner.plan(lavaHall, ctx, NavPos.pack(1, 64, 1), new NavGoal.ExactBlock(8, 64, 1), null);
    assertEquals(PlanStatus.REACHED_GOAL, safeLane.status());
    boolean steppedAwayFromLava = false;
    for (long k : safeLane.nodeKeys()) {
      if (NavPos.z(k) >= 2) {
        steppedAwayFromLava = true;
        break;
      }
    }
    assertTrue(steppedAwayFromLava, "Route should step off the lava-adjacent lane when space exists");

    // Narrow 1-wide lane next to lava must still succeed (soft penalty, never blocks the sole route)
    ArrayNavSnapshot narrowLava =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 6, 63, 1, CellKind.SOLID_FULL)
            .fillBox(0, 63, 0, 6, 63, 0, CellKind.LAVA)
            .build();
    NavPath solePath =
        planner.plan(narrowLava, ctx, NavPos.pack(0, 64, 1), new NavGoal.ExactBlock(6, 64, 1), null);
    assertEquals(PlanStatus.REACHED_GOAL, solePath.status());

    // 3-wide bridge (z=1..3) over deep drop prefers center lane (z=2) over cliff edges (z=1/3)
    ArrayNavSnapshot bridge =
        ArrayNavSnapshot.builder(0, 128)
            .markLoadedArea(0, 0, 10, 5)
            .fillBox(0, 63, 1, 10, 63, 3, CellKind.SOLID_FULL)
            .build();
    NavPath bridgePath =
        planner.plan(bridge, ctx, NavPos.pack(1, 64, 1), new NavGoal.ExactBlock(9, 64, 1), null);
    assertEquals(PlanStatus.REACHED_GOAL, bridgePath.status());
    long centerCount =
        Arrays.stream(bridgePath.nodeKeys()).filter(k -> NavPos.z(k) == 2).count();
    assertTrue(centerCount >= 3, "3-wide bridge route should prefer the center lane over cliff edges");
  }

  @Test
  void expandedParkourStepUpStepDownAndThreeBlockFullMode() {
    NavPlanner planner = new NavPlanner();
    NavContext safeCtx = fullParkourContext(true, false);
    NavContext fullCtx = fullParkourContext(true, true);

    // 1-block gap step-up (y=64 -> y=65 across gap at x=3)
    ArrayNavSnapshot stepUpSnap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 2, 2, 63, 2, CellKind.SOLID_FULL)
            .fillBox(4, 64, 2, 6, 64, 2, CellKind.SOLID_FULL)
            .build();
    NavPath stepUp =
        planner.plan(stepUpSnap, safeCtx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(4, 65, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, stepUp.status());
    assertTrue(containsAction(stepUp, MoveAction.PARKOUR_SHORT));
    assertTrue(
        NavExecutorPolicy.isStepSafe(
            stepUpSnap, safeCtx, NavPos.pack(2, 64, 2), NavPos.pack(4, 65, 2), MoveAction.PARKOUR_SHORT));

    // 2-block gap step-down (y=64 -> y=63 across gap at x=3..4)
    ArrayNavSnapshot stepDownSnap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 2, 2, 63, 2, CellKind.SOLID_FULL)
            .fillBox(5, 62, 2, 7, 62, 2, CellKind.SOLID_FULL)
            .build();
    NavPath stepDown =
        planner.plan(stepDownSnap, safeCtx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(5, 63, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, stepDown.status());
    assertTrue(containsAction(stepDown, MoveAction.PARKOUR_LONG));
    assertTrue(
        NavExecutorPolicy.isStepSafe(
            stepDownSnap, safeCtx, NavPos.pack(2, 64, 2), NavPos.pack(5, 63, 2), MoveAction.PARKOUR_LONG));

    // 3-block gap (gap at x=3..5, landing at x=6) with runup at x=1
    ArrayNavSnapshot threeGapSnap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(1, 63, 2, 2, 63, 2, CellKind.SOLID_FULL)
            .fillBox(6, 63, 2, 8, 63, 2, CellKind.SOLID_FULL)
            .build();
    assertEquals(
        PlanStatus.FAILED,
        planner.plan(threeGapSnap, safeCtx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(6, 64, 2), null).status());
    NavPath threeGapFull =
        planner.plan(threeGapSnap, fullCtx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(6, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, threeGapFull.status());
    assertTrue(containsAction(threeGapFull, MoveAction.PARKOUR_LONG));

    // Without runup block at x=1, 3-block gap must fail even in FULL parkour mode
    ArrayNavSnapshot noRunupSnap =
        ArrayNavSnapshot.builder(0, 128)
            .setCell(2, 63, 2, CellKind.SOLID_FULL)
            .fillBox(6, 63, 2, 8, 63, 2, CellKind.SOLID_FULL)
            .build();
    assertEquals(
        PlanStatus.FAILED,
        planner.plan(noRunupSnap, fullCtx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(6, 64, 2), null).status());
  }

  @Test
  void edgeGatedParkourWaitsNearCenterAndJumpsNearEdge() {
    NavExecutorPolicy policy = new NavExecutorPolicy();
    ArrayNavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedArea(0, 0, 6, 4).build();
    NavPath longJump =
        new NavPath(
            new long[] {NavPos.pack(0, 64, 2), NavPos.pack(3, 64, 2)},
            new MoveAction[] {MoveAction.PARKOUR_LONG},
            new double[] {NavMoveModel.PARKOUR_LONG_COST},
            1,
            PlanStatus.REACHED_GOAL);

    NavBotState atCenter = NavBotState.onGroundAt(0.5, 64.0, 2.5, -90.0f, false, true, 1L);
    NavControlCommand centerCmd = policy.step(atCenter, longJump, snap, null);
    assertFalse(centerCmd.jump(), "Must build runup before jumping a 2-block gap");
    assertEquals(1.0f, centerCmd.moveForward(), 1e-4f);
    assertTrue(centerCmd.sprint());

    NavBotState nearEdge = NavBotState.onGroundAt(0.80, 64.0, 2.5, -90.0f, false, true, 2L);
    NavControlCommand edgeCmd = policy.step(nearEdge, longJump, snap, null);
    assertTrue(edgeCmd.jump(), "Must jump once near the takeoff ledge edge");
  }

  @Test
  void diagonalAndFlightDiagonalCollinearSkipPreserveDirectionChanges() {
    ArrayNavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedArea(0, 0, 6, 6).build();
    NavExecutorPolicy policy = new NavExecutorPolicy();

    // Collinear ground DIAGONAL (+1,+1 -> +1,+1) skips middle node
    NavPath straightDiag =
        new NavPath(
            new long[] {NavPos.pack(0, 64, 0), NavPos.pack(1, 64, 1), NavPos.pack(2, 64, 2)},
            new MoveAction[] {MoveAction.DIAGONAL, MoveAction.DIAGONAL},
            new double[] {5.0, 5.0},
            2,
            PlanStatus.REACHED_GOAL);
    NavBotState diagBot = NavBotState.onGroundAt(0.5, 64.0, 0.5, -45.0f, false, true, 1L);
    assertEquals(1, policy.step(diagBot, straightDiag, snap, null).nextCursor());

    // Bending diagonal (+1,+1 -> +1,-1) must NOT skip
    policy.reset();
    NavPath bentDiag =
        new NavPath(
            new long[] {NavPos.pack(0, 64, 1), NavPos.pack(1, 64, 2), NavPos.pack(2, 64, 1)},
            new MoveAction[] {MoveAction.DIAGONAL, MoveAction.DIAGONAL},
            new double[] {5.0, 5.0},
            2,
            PlanStatus.REACHED_GOAL);
    NavBotState bentBot = NavBotState.onGroundAt(0.5, 64.0, 1.5, -45.0f, false, true, 1L);
    assertEquals(0, policy.step(bentBot, bentDiag, snap, null).nextCursor());

    // Collinear flat FLY_DIAGONAL (+1,+1 -> +1,+1) skips middle node
    policy.reset();
    NavPath straightFlyDiag =
        new NavPath(
            new long[] {NavPos.pack(0, 70, 0), NavPos.pack(1, 70, 1), NavPos.pack(2, 70, 2)},
            new MoveAction[] {MoveAction.FLY_DIAGONAL, MoveAction.FLY_DIAGONAL},
            new double[] {3.1, 3.1},
            2,
            PlanStatus.REACHED_GOAL);
    NavBotState flyBot = NavBotState.flyingAt(0.5, 70.0, 0.5, -45.0f, true, true, 1L);
    assertEquals(1, policy.step(flyBot, straightFlyDiag, snap, null).nextCursor());

    // Changing Y level on FLY_DIAGONAL must NOT skip
    policy.reset();
    NavPath climbingFlyDiag =
        new NavPath(
            new long[] {NavPos.pack(0, 70, 0), NavPos.pack(1, 70, 1), NavPos.pack(2, 71, 2)},
            new MoveAction[] {MoveAction.FLY_DIAGONAL, MoveAction.FLY_DIAGONAL},
            new double[] {3.1, 5.7},
            2,
            PlanStatus.REACHED_GOAL);
    assertEquals(0, policy.step(flyBot, climbingFlyDiag, snap, null).nextCursor());
  }

  @Test
  void gentleLateralStrafeCenteringHasCorrectSignAndZeroDeadband() {
    NavExecutorPolicy policy = new NavExecutorPolicy();
    ArrayNavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedArea(0, 0, 6, 4).build();
    NavPath path =
        new NavPath(
            new long[] {NavPos.pack(0, 64, 0), NavPos.pack(5, 64, 0)},
            new MoveAction[] {MoveAction.WALK},
            new double[] {23.0},
            1,
            PlanStatus.REACHED_GOAL);

    // Facing +X (yaw=-90, left is -Z). Drifted south (z=0.90 vs centerline 0.50) -> strafe left (+).
    NavBotState driftedSouth = NavBotState.onGroundAt(2.0, 64.0, 0.90, -90.0f, false, false, 1L);
    assertTrue(policy.step(driftedSouth, path, snap, null).moveStrafe() > 0.1f);

    // Drifted north (z=0.10 vs 0.50) -> strafe right (-).
    NavBotState driftedNorth = NavBotState.onGroundAt(2.0, 64.0, 0.10, -90.0f, false, false, 2L);
    assertTrue(policy.step(driftedNorth, path, snap, null).moveStrafe() < -0.1f);

    // Within 0.22 deadband (z=0.55) -> zero strafe.
    NavBotState centered = NavBotState.onGroundAt(2.0, 64.0, 0.55, -90.0f, false, false, 3L);
    assertEquals(0.0f, policy.step(centered, path, snap, null).moveStrafe(), 1e-6f);
  }

  @Test
  void microUnstuckNudgesBeforeStuckBlacklistReplan() {
    NavExecutorPolicy policy = new NavExecutorPolicy();
    EdgeBlacklist blacklist = new EdgeBlacklist();
    ArrayNavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedArea(0, 0, 5, 5).build();
    long n0 = NavPos.pack(0, 64, 0);
    long n1 = NavPos.pack(1, 64, 0);
    NavPath path =
        new NavPath(
            new long[] {n0, n1},
            new MoveAction[] {MoveAction.SPRINT},
            new double[] {3.5},
            1,
            PlanStatus.REACHED_GOAL);

    boolean nudgedAt18 = false;
    NavControlCommand last = null;
    for (int t = 0; t <= 41; t++) {
      NavBotState stalled = NavBotState.onGroundAt(0.5, 64.0, 0.5, -90.0f, false, true, 100L + t);
      last = policy.step(stalled, path, snap, blacklist);
      if (t >= 18 && t <= 20) {
        assertTrue(last.jump(), "Micro-unstuck must hop during ticks 18..20");
        assertFalse(last.sprint(), "Micro-unstuck must drop sprint during recovery");
        nudgedAt18 = true;
      }
    }
    assertTrue(nudgedAt18);
    assertTrue(last.requestReplan());
    assertEquals("STUCK_REPLAN", last.reason());
    assertTrue(blacklist.isBlocked(n0, n1, 141L));
    assertTrue(blacklist.isBlocked(n0, n1, 141L + 599L));
    assertFalse(blacklist.isBlocked(n0, n1, 141L + 600L));
  }

  @Test
  void smartVerticalWindowAlignsToSectionsAndClampsToBuildHeight() {
    int[] flat = ChunkNavSnapshotBuilder.computeVerticalWindow(64, 64, -64, 319, 48, 64);
    assertArrayEquals(new int[] {16, 143}, flat);

    int[] tall = ChunkNavSnapshotBuilder.computeVerticalWindow(20, 150, -64, 319, 48, 64);
    assertArrayEquals(new int[] {-32, 223}, tall);

    int[] clampedLow = ChunkNavSnapshotBuilder.computeVerticalWindow(-60, -50, -64, 319, 48, 64);
    assertEquals(-64, clampedLow[0]);
    assertEquals(15, clampedLow[1]);

    int[] clampedHigh = ChunkNavSnapshotBuilder.computeVerticalWindow(290, 315, -64, 319, 48, 64);
    assertEquals(240, clampedHigh[0]);
    assertEquals(319, clampedHigh[1]);
  }

  @Test
  void longRangeAndFlightWeightedAStarExpandsEfficientlyAndRespectsAvoidZones() {
    NavPlanner planner = new NavPlanner();
    ArrayNavSnapshot plain =
        ArrayNavSnapshot.builder(0, 128).fillBox(0, 63, 0, 52, 63, 12, CellKind.SOLID_FULL).build();
    NavContext groundCtx = NavContext.safeDefault(0, 128, 0.6f, false, true);
    NavGoal longGoal = new NavGoal.ExactBlock(50, 64, 6);
    assertEquals(1.08, NavPlanner.selectHeuristicWeight(longGoal, groundCtx, 180.0), 1e-6);
    NavPath groundPath = planner.plan(plain, groundCtx, NavPos.pack(2, 64, 6), longGoal, null);
    assertEquals(PlanStatus.REACHED_GOAL, groundPath.status());
    assertTrue(groundPath.nodesExpanded() < 400, "Expanded=" + groundPath.nodesExpanded());

    NavContext flyCtx = NavContext.safeDefault(0, 128, 0.6f, true, true);
    NavGoal flyGoal = new NavGoal.ExactBlock(30, 72, 6);
    assertEquals(1.08, NavPlanner.selectHeuristicWeight(flyGoal, flyCtx, 65.0), 1e-6);
    NavPath flyPath = planner.plan(plain, flyCtx, NavPos.pack(2, 64, 6), flyGoal, null);
    assertEquals(PlanStatus.REACHED_GOAL, flyPath.status());
    assertTrue(flyPath.nodesExpanded() < 600, "Fly expanded=" + flyPath.nodesExpanded());

    NavGoal.AvoidGoal avoid =
        new NavGoal.AvoidGoal(
            List.of(new NavGoal.AvoidGoal.AvoidZone(12, 64, 6, 2.5, 50.0)), 3.5, 1.0);
    NavGoal composite =
        new NavGoal.CompositeGoal(List.of(new NavGoal.ExactBlock(24, 64, 6), avoid));
    assertEquals(1.001, NavPlanner.selectHeuristicWeight(composite, groundCtx, 180.0), 1e-6);
    NavPath detoured = planner.plan(plain, groundCtx, NavPos.pack(2, 64, 6), composite, null);
    assertEquals(PlanStatus.REACHED_GOAL, detoured.status());
    assertFalse(detoured.containsKey(NavPos.pack(12, 64, 6)));
  }

  @Test
  void groundAerialGuardTriggersForUnauthorizedFlightAndIgnoresAuthorizedFlight() {
    FlightProtectionPolicy.Decision flyHit =
        NeoNavController.evaluateGroundAerialGuard(false, true, false, false, 65.0, 64.0, 2, false);
    assertTrue(flyHit.releaseOwnInputs());
    assertTrue(flyHit.cancelPath());
    assertFalse(flyHit.changeFlightState());

    FlightProtectionPolicy.Decision glideHit =
        NeoNavController.evaluateGroundAerialGuard(false, false, true, false, 66.0, 64.0, 4, false);
    assertTrue(glideHit.releaseOwnInputs());

    FlightProtectionPolicy.Decision ascentHit =
        NeoNavController.evaluateGroundAerialGuard(false, false, false, false, 68.5, 64.0, 20, false);
    assertTrue(ascentHit.releaseOwnInputs());

    assertFalse(
        NeoNavController.evaluateGroundAerialGuard(true, true, false, false, 90.0, 64.0, 40, false)
            .releaseOwnInputs());
    assertFalse(
        NeoNavController.evaluateGroundAerialGuard(false, false, false, false, 68.5, 64.0, 10, false)
            .releaseOwnInputs());
  }
}
