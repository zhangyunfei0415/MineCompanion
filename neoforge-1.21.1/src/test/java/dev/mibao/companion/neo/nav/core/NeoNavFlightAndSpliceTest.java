package dev.mibao.companion.neo.nav.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class NeoNavFlightAndSpliceTest {

  @Test
  void atm10FlightSequenceOverTallWallAndNoFlightWhenDisabled() {
    // Ground from x=0..15, tall solid wall at x=5 spanning z=0..15, y=64..69 (ceiling open above)
    ArrayNavSnapshot snap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 15, 63, 15, CellKind.SOLID_FULL)
            .fillBox(5, 64, 0, 5, 69, 15, CellKind.SOLID_FULL)
            .build();

    NavPlanner planner = new NavPlanner();
    long start = NavPos.pack(2, 64, 5);
    NavGoal goal = new NavGoal.ExactBlock(8, 64, 5);

    // Without flight: wall spans entire loaded area z=0..10 and exceeds step/jump -> FAILED
    NavPath noFly =
        planner.plan(
            snap, NavContext.safeDefault(0, 128, 0.6f, false, true), start, goal, null);
    assertEquals(PlanStatus.FAILED, noFly.status());
    for (MoveAction a : noFly.actions()) {
      assertFalse(a.isFlight());
    }

    // With ATM10 flight: FLY_TAKEOFF -> FLY_UP / FLY_HORIZ / FLY_DIAGONAL -> FLY_DOWN -> FLY_LAND
    NavPath fly =
        planner.plan(
            snap, NavContext.safeDefault(0, 128, 0.6f, true, true), start, goal, null);
    assertEquals(PlanStatus.REACHED_GOAL, fly.status());
    assertEquals(MoveAction.FLY_TAKEOFF, fly.actions()[0]);
    assertEquals(MoveAction.FLY_LAND, fly.actions()[fly.edgeCount() - 1]);
    assertTrue(
        Arrays.stream(fly.actions()).anyMatch(a -> a == MoveAction.FLY_HORIZ || a == MoveAction.FLY_DIAGONAL));
    assertTrue(Arrays.stream(fly.actions()).anyMatch(a -> a == MoveAction.FLY_UP));
    assertTrue(Arrays.stream(fly.actions()).anyMatch(a -> a == MoveAction.FLY_DOWN));
  }

  @Test
  void flightDiagonalCornerClearanceBlocksCornerClip() {
    // Airborne at (2, 70, 2); corner blocks at (3, 70..71, 2) and (2, 70..71, 3) force non-diagonal route
    ArrayNavSnapshot snap =
        ArrayNavSnapshot.builder(0, 128)
            .markLoadedArea(0, 0, 10, 10)
            .fillBox(3, 70, 2, 3, 71, 2, CellKind.SOLID_FULL)
            .fillBox(2, 70, 3, 2, 71, 3, CellKind.SOLID_FULL)
            .build();

    NavPlanner planner = new NavPlanner();
    NavPath path =
        planner.plan(
            snap,
            NavContext.safeDefault(0, 128, 0.6f, true, true),
            NavPos.pack(2, 70, 2),
            new NavGoal.ExactBlock(3, 70, 3),
            null);
    assertEquals(PlanStatus.REACHED_GOAL, path.status());
    // Cannot jump directly (2,70,2)->(3,70,3) in 1 edge because both corners are solid
    assertTrue(path.edgeCount() > 1);
  }

  @Test
  void navPathSpliceDirectConcatAndCutoffFrom() {
    long k0 = NavPos.pack(0, 64, 0);
    long k1 = NavPos.pack(1, 64, 0);
    long k2 = NavPos.pack(2, 64, 0);
    long k3 = NavPos.pack(3, 64, 0);

    NavPath prefix =
        new NavPath(
            new long[] {k0, k1, k2},
            new MoveAction[] {MoveAction.SPRINT, MoveAction.SPRINT},
            new double[] {3.5, 3.5},
            10,
            PlanStatus.PARTIAL_CHUNK_BORDER);
    NavPath suffix =
        new NavPath(
            new long[] {k2, k3},
            new MoveAction[] {MoveAction.WALK},
            new double[] {4.6},
            5,
            PlanStatus.REACHED_GOAL);

    NavPath spliced = prefix.spliceWith(suffix, 0, false);
    assertEquals(PlanStatus.REACHED_GOAL, spliced.status());
    assertArrayEquals(new long[] {k0, k1, k2, k3}, spliced.nodeKeys());
    assertArrayEquals(
        new MoveAction[] {MoveAction.SPRINT, MoveAction.SPRINT, MoveAction.WALK}, spliced.actions());
    assertEquals(15, spliced.nodesExpanded());

    NavPath trimmed = spliced.cutoffFrom(2);
    assertArrayEquals(new long[] {k2, k3}, trimmed.nodeKeys());
    assertArrayEquals(new MoveAction[] {MoveAction.WALK}, trimmed.actions());
  }

  @Test
  void navPathSpliceEarlyOverlapCutoff() {
    long a = NavPos.pack(0, 64, 0);
    long b = NavPos.pack(1, 64, 0);
    long c = NavPos.pack(2, 64, 0);
    long d = NavPos.pack(3, 64, 0);
    long e = NavPos.pack(4, 64, 0);
    long f = NavPos.pack(2, 64, 1);

    NavPath prefix =
        new NavPath(
            new long[] {a, b, c, d, e},
            new MoveAction[] {
              MoveAction.SPRINT, MoveAction.SPRINT, MoveAction.SPRINT, MoveAction.SPRINT
            },
            new double[] {3.5, 3.5, 3.5, 3.5},
            20,
            PlanStatus.PARTIAL_TIMEOUT);

    // Suffix starts at b, intersects c, then branches to f (respecting minPrefixCursor=2 -> joins at c)
    NavPath suffix =
        new NavPath(
            new long[] {b, c, f},
            new MoveAction[] {MoveAction.SPRINT, MoveAction.WALK},
            new double[] {3.5, 4.6},
            8,
            PlanStatus.REACHED_GOAL);

    NavPath spliced = prefix.spliceWith(suffix, 2, true);
    assertArrayEquals(new long[] {a, b, c, f}, spliced.nodeKeys());
    assertArrayEquals(
        new MoveAction[] {MoveAction.SPRINT, MoveAction.SPRINT, MoveAction.WALK}, spliced.actions());
    assertEquals(PlanStatus.REACHED_GOAL, spliced.status());
  }

  @Test
  void executorCollinearSkipAndNonSkippableProtection() {
    NavExecutorPolicy policy = new NavExecutorPolicy();
    ArrayNavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedArea(0, 0, 5, 5).build();

    NavPath straight =
        new NavPath(
            new long[] {
              NavPos.pack(0, 64, 0), NavPos.pack(1, 64, 0), NavPos.pack(2, 64, 0)
            },
            new MoveAction[] {MoveAction.SPRINT, MoveAction.SPRINT},
            new double[] {3.5, 3.5},
            2,
            PlanStatus.REACHED_GOAL);

    // Facing +X (-90 deg), lateral offset is 0 (< 0.14) -> skips node (1,64,0) directly to cursor 1
    NavBotState bot = NavBotState.onGroundAt(0.5, 64.0, 0.5, -90.0f, false, true, 1L);
    NavControlCommand cmd = policy.step(bot, straight, snap, null);
    assertEquals(1, cmd.nextCursor());
    assertTrue(cmd.sprint());

    // Never skip JUMP_ASCEND
    policy.reset();
    NavPath withJump =
        new NavPath(
            new long[] {
              NavPos.pack(0, 64, 0), NavPos.pack(1, 64, 0), NavPos.pack(2, 65, 0)
            },
            new MoveAction[] {MoveAction.SPRINT, MoveAction.JUMP_ASCEND},
            new double[] {3.5, 8.0},
            2,
            PlanStatus.REACHED_GOAL);
    NavControlCommand noSkip = policy.step(bot, withJump, snap, null);
    assertEquals(0, noSkip.nextCursor());
  }

  @Test
  void executorSoftAndHardLateralDrift() {
    NavExecutorPolicy policy = new NavExecutorPolicy();
    ArrayNavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedArea(0, 0, 5, 5).build();
    NavPath path =
        new NavPath(
            new long[] {NavPos.pack(0, 64, 0), NavPos.pack(5, 64, 0)},
            new MoveAction[] {MoveAction.SPRINT},
            new double[] {17.5},
            2,
            PlanStatus.REACHED_GOAL);

    // Soft drift = 2.2 blocks lateral (z = 2.7 vs centerline 0.5) -> steers back, no replan, no sprint
    NavBotState softBot = NavBotState.onGroundAt(2.0, 64.0, 2.7, -90.0f, false, true, 1L);
    NavControlCommand softCmd = policy.step(softBot, path, snap, null);
    assertFalse(softCmd.requestReplan());
    assertFalse(softCmd.sprint());
    assertEquals("SOFT_DRIFT_CORRECT", softCmd.reason());

    // Hard drift = 3.2 blocks lateral (z = 3.7 vs centerline 0.5) -> stop + requestReplan
    NavBotState hardBot = NavBotState.onGroundAt(2.0, 64.0, 3.7, -90.0f, false, true, 2L);
    NavControlCommand hardCmd = policy.step(hardBot, path, snap, null);
    assertTrue(hardCmd.requestReplan());
    assertEquals(0.0f, hardCmd.moveForward());
    assertEquals("HARD_DRIFT_REPLAN", hardCmd.reason());
  }

  @Test
  void executorStuckDetectionBlacklistsEdgeFor600TicksAndRequestsReplan() {
    NavExecutorPolicy policy = new NavExecutorPolicy();
    EdgeBlacklist blacklist = new EdgeBlacklist();
    ArrayNavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedArea(0, 0, 5, 5).build();

    long n0 = NavPos.pack(0, 64, 0);
    long n1 = NavPos.pack(1, 64, 0);
    NavPath path =
        new NavPath(
            new long[] {n0, n1},
            new MoveAction[] {MoveAction.WALK},
            new double[] {4.6},
            1,
            PlanStatus.REACHED_GOAL);

    NavControlCommand last = null;
    for (int t = 0; t <= 41; t++) {
      NavBotState stalled = NavBotState.onGroundAt(0.5, 64.0, 0.5, -90.0f, false, true, 100L + t);
      last = policy.step(stalled, path, snap, blacklist);
    }
    assertTrue(last.requestReplan());
    assertEquals("STUCK_REPLAN", last.reason());
    assertTrue(blacklist.isBlocked(n0, n1, 141L));
    assertTrue(blacklist.isBlocked(n0, n1, 141L + 599L));
    assertFalse(blacklist.isBlocked(n0, n1, 141L + 600L));
  }

  @Test
  void executorLookaheadSpliceTriggerAndMidAirSuppression() {
    NavExecutorPolicy policy = new NavExecutorPolicy();
    ArrayNavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedArea(0, 0, 10, 10).build();
    long dest = NavPos.pack(3, 64, 0);

    NavPath shortWalk =
        new NavPath(
            new long[] {
              NavPos.pack(0, 64, 0), NavPos.pack(1, 64, 0), NavPos.pack(2, 64, 0), dest
            },
            new MoveAction[] {MoveAction.WALK, MoveAction.WALK, MoveAction.WALK},
            new double[] {4.6, 4.6, 4.6},
            3,
            PlanStatus.PARTIAL_CHUNK_BORDER);

    NavBotState grounded = NavBotState.onGroundAt(0.5, 64.0, 0.5, -90.0f, false, false, 1L);
    NavControlCommand cmd = policy.step(grounded, shortWalk, snap, null);
    assertTrue(cmd.requestSpliceSuffix());
    assertEquals(dest, cmd.spliceFromKey());

    // Mid-air / parkour suppresses lookahead splice
    policy.reset();
    NavPath parkourPath =
        new NavPath(
            new long[] {NavPos.pack(0, 64, 0), NavPos.pack(2, 64, 0), dest},
            new MoveAction[] {MoveAction.PARKOUR_SHORT, MoveAction.WALK},
            new double[] {9.6, 4.6},
            2,
            PlanStatus.PARTIAL_CHUNK_BORDER);
    NavBotState midAir =
        new NavBotState(0.5, 64.5, 0.5, 0, 0, 0, -90.0f, 0.0f, false, false, false, false, false, true, 1L);
    NavControlCommand suppressed = policy.step(midAir, parkourPath, snap, null);
    assertFalse(suppressed.requestSpliceSuffix());
  }

  @Test
  void executorYawSlewGatingAndOpenPassageWait() {
    NavExecutorPolicy policy = new NavExecutorPolicy();
    ArrayNavSnapshot closedDoorSnap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 5, 63, 5, CellKind.SOLID_FULL)
            .setCell(1, 64, 0, CellKind.DOOR_WOOD_CLOSED)
            .setCell(1, 65, 0, CellKind.DOOR_WOOD_CLOSED)
            .build();

    NavPath doorPath =
        new NavPath(
            new long[] {NavPos.pack(0, 64, 0), NavPos.pack(1, 64, 0), NavPos.pack(2, 64, 0)},
            new MoveAction[] {MoveAction.OPEN_PASSAGE, MoveAction.WALK},
            new double[] {8.6, 4.6},
            2,
            PlanStatus.REACHED_GOAL);

    // Facing +Z (0 deg), target is +X (-90 deg) -> yawDiff = -90 (> 35 deg): forward gated, slews by -55 deg
    NavBotState unaligned = NavBotState.onGroundAt(0.5, 64.0, 0.5, 0.0f, false, false, 1L);
    NavControlCommand slew = policy.step(unaligned, doorPath, closedDoorSnap, null);
    assertEquals(-55.0f, slew.targetYaw(), 1e-3f);
    assertEquals(0.0f, slew.moveForward(), 1e-3f);
    assertTrue(slew.useInteract());
    assertEquals(NavPos.pack(1, 64, 0), slew.interactTargetKey());

    // Once door is open and yaw is aligned (-90 deg), forward engages without useInteract
    ArrayNavSnapshot openDoorSnap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 5, 63, 5, CellKind.SOLID_FULL)
            .setCell(1, 64, 0, CellKind.DOOR_WOOD_OPEN)
            .setCell(1, 65, 0, CellKind.DOOR_WOOD_OPEN)
            .build();
    NavBotState aligned = NavBotState.onGroundAt(0.5, 64.0, 0.5, -90.0f, false, false, 2L);
    NavControlCommand proceed = policy.step(aligned, doorPath, openDoorSnap, null);
    assertFalse(proceed.useInteract());
    assertEquals(1.0f, proceed.moveForward(), 1e-3f);
  }

  @Test
  void executorFlightLossEmergencyReplanAndArrivedSettleGate() {
    NavExecutorPolicy policy = new NavExecutorPolicy();
    ArrayNavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedArea(0, 0, 5, 5).build();

    NavPath flyPath =
        new NavPath(
            new long[] {NavPos.pack(0, 70, 0), NavPos.pack(1, 70, 0)},
            new MoveAction[] {MoveAction.FLY_HORIZ},
            new double[] {2.2},
            1,
            PlanStatus.REACHED_GOAL);

    // Flight loss (canFly = false while path action is FLY_HORIZ)
    NavBotState lostFlight = NavBotState.flyingAt(0.5, 70.0, 0.5, -90.0f, false, true, 1L);
    NavControlCommand emergency = policy.step(lostFlight, flyPath, snap, null);
    assertTrue(emergency.requestReplan());
    assertFalse(emergency.wantFlying());
    assertEquals("FLIGHT_LOSS_REPLAN", emergency.reason());

    // Arrival settle gate: requires 3 ticks at dest before arrived == true
    policy.reset();
    NavBotState atDest = NavBotState.onGroundAt(1.5, 70.0, 0.5, -90.0f, true, true, 2L);
    NavControlCommand t1 = policy.step(atDest, flyPath, snap, null);
    assertFalse(t1.arrived());
    NavControlCommand t2 = policy.step(atDest, flyPath, snap, null);
    assertFalse(t2.arrived());
    NavControlCommand t3 = policy.step(atDest, flyPath, snap, null);
    assertTrue(t3.arrived());
    assertEquals("ARRIVED", t3.reason());
  }
}
