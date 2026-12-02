package dev.mibao.companion.neo.nav.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mibao.companion.neo.nav.client.NeoNavController;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

class CodexReviewDRegressionTest {

  @Test
  void groundedNearBlockRequiresGroundedLandingAndExecutorRejectsPartialTailArrival() {
    NavGoal.GroundedNearBlock grounded = new NavGoal.GroundedNearBlock(10, 64, 10, 2);
    assertTrue(grounded.requiresGrounded());

    NavGoal.NearBlock hover = new NavGoal.NearBlock(10, 64, 10, 2);
    assertFalse(hover.requiresGrounded());

    NavPath partialPlan =
        new NavPath(
            new long[] {NavPos.pack(0, 64, 0)},
            new MoveAction[0],
            new double[0],
            1,
            PlanStatus.PARTIAL_CHUNK_BORDER);

    NavExecutorPolicy policy = new NavExecutorPolicy();
    NavBotState bot = NavBotState.onGroundAt(0.5, 64.0, 0.5, 0.0f, false, true, 1L);
    NavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedChunk(0, 0).build();
    NavControlCommand cmd = policy.step(bot, partialPlan, snap, new EdgeBlacklist());
    assertFalse(cmd.arrived());
    assertEquals("PARTIAL_TAIL_REPLAN", cmd.reason());
  }

  @Test
  void ironDoorTriggerAdjacencyDetectsAdjacentAndRejectsFarBlocks() {
    BlockPos door = new BlockPos(10, 64, 10);
    assertTrue(NeoNavController.isAdjacentIronDoorTrigger(door, new BlockPos(11, 64, 10)));
    assertTrue(NeoNavController.isAdjacentIronDoorTrigger(door, new BlockPos(10, 64, 9)));
    assertFalse(NeoNavController.isAdjacentIronDoorTrigger(door, new BlockPos(13, 64, 10)));
    assertFalse(NeoNavController.isAdjacentIronDoorTrigger(door, new BlockPos(10, 68, 10)));
  }

  @Test
  void flightPlannerEmitsInPlaceLandingWhenHoveringAboveGroundedTarget() {
    NavGoal.GroundedExactBlock exactGrounded = new NavGoal.GroundedExactBlock(0, 65, 0);
    assertTrue(exactGrounded.requiresGrounded());
    assertTrue(exactGrounded.isSatisfied(0, 65, 0));
    assertFalse(exactGrounded.isSatisfied(1, 65, 0));

    ArrayNavSnapshot.Builder builder =
        ArrayNavSnapshot.builder(0, 128).markLoadedArea(-2, -2, 10, 2);
    short solid = NavSnapshot.encodeCell(CellKind.SOLID_FULL, 32, NavSnapshot.BIT_STANDABLE);
    short air = NavSnapshot.encodeCell(CellKind.AIR_PASSABLE, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR);
    for (int x = -2; x <= 10; x++) {
      for (int z = -2; z <= 2; z++) {
        builder.setCell(x, 64, z, solid);
        for (int y = 65; y <= 69; y++) {
          builder.setCell(x, y, z, air);
        }
      }
    }
    ArrayNavSnapshot snap = builder.build();
    NavContext flyCtx = NavContext.safeDefault(0, 128, 0.6f, true, true);
    NavPlanner planner = new NavPlanner();

    NavPath inPlace =
        planner.plan(
            snap,
            flyCtx,
            NavPos.pack(0, 65, 0),
            exactGrounded,
            new EdgeBlacklist(),
            NavPlanner.PlanConfig.defaults(0L),
            () -> false,
            true);
    assertEquals(PlanStatus.REACHED_GOAL, inPlace.status());
    assertEquals(1, inPlace.edgeCount());
    assertEquals(MoveAction.FLY_LAND, inPlace.actions()[0]);

    NavPath aerialToGround =
        planner.plan(
            snap,
            flyCtx,
            NavPos.pack(0, 67, 0),
            new NavGoal.GroundedNearBlock(6, 65, 0, 1),
            new EdgeBlacklist(),
            NavPlanner.PlanConfig.defaults(0L),
            () -> false,
            true);
    assertEquals(PlanStatus.REACHED_GOAL, aerialToGround.status());
    assertTrue(aerialToGround.edgeCount() >= 2);
    assertEquals(MoveAction.FLY_LAND, aerialToGround.actions()[aerialToGround.edgeCount() - 1]);
  }

  @Test
  void executorEnforcesLandingStateAndBrakesBeforeFinalFlightWaypoint() {
    assertTrue(NavExecutorPolicy.requiresStandableBelow(MoveAction.FLY_LAND));
    NavSnapshot snap = ArrayNavSnapshot.builder(0, 128).markLoadedChunk(0, 0).build();

    NavPath landPath =
        new NavPath(
            new long[] {NavPos.pack(0, 65, 0), NavPos.pack(0, 65, 0)},
            new MoveAction[] {MoveAction.FLY_LAND},
            new double[] {NavMoveModel.FLY_LAND_COST},
            1,
            PlanStatus.REACHED_GOAL);
    NavExecutorPolicy landPolicy = new NavExecutorPolicy();

    NavBotState hoveringBot = NavBotState.flyingAt(0.5, 65.0, 0.5, 0.0f, true, true, 1L);
    NavControlCommand hoveringCmd = landPolicy.step(hoveringBot, landPath, snap, new EdgeBlacklist());
    assertFalse(hoveringCmd.arrived());
    assertFalse(hoveringCmd.wantFlying());
    assertTrue(hoveringCmd.flyDescend());

    NavBotState landedBot = NavBotState.onGroundAt(0.5, 65.0, 0.5, 0.0f, true, true, 2L);
    NavControlCommand settled = null;
    for (int i = 0; i < NavExecutorPolicy.ARRIVED_SETTLE_TICKS; i++) {
      settled = landPolicy.step(landedBot, landPath, snap, new EdgeBlacklist());
    }
    assertTrue(settled != null && settled.arrived());

    NavPath flyPath =
        new NavPath(
            new long[] {NavPos.pack(0, 67, 0), NavPos.pack(0, 67, 1)},
            new MoveAction[] {MoveAction.FLY_HORIZ},
            new double[] {NavMoveModel.FLY_HORIZ_COST},
            1,
            PlanStatus.REACHED_GOAL);
    NavExecutorPolicy flyPolicy = new NavExecutorPolicy();
    NavBotState farFlyBot = NavBotState.flyingAt(0.5, 67.0, 0.5, 0.0f, true, true, 1L);
    NavControlCommand flyBrakeCmd = flyPolicy.step(farFlyBot, flyPath, snap, new EdgeBlacklist());
    assertFalse(flyBrakeCmd.sprint(), "Sprint must stay off on final approach segment");
    assertTrue(flyBrakeCmd.wantFlying());

    NavPath walkHoverPath =
        new NavPath(
            new long[] {NavPos.pack(0, 65, 0), NavPos.pack(0, 65, 1)},
            new MoveAction[] {MoveAction.WALK},
            new double[] {NavMoveModel.WALK_COST},
            1,
            PlanStatus.REACHED_GOAL);
    NavExecutorPolicy walkPolicy = new NavExecutorPolicy();
    NavControlCommand walkHoverCmd =
        walkPolicy.step(NavBotState.flyingAt(0.5, 65.0, 0.5, 0.0f, true, true, 1L), walkHoverPath, snap, new EdgeBlacklist());
    assertFalse(walkHoverCmd.wantFlying());
    assertTrue(walkHoverCmd.flyDescend());
  }

  @Test
  void nearBlockWithZeroRadiusYReachesExactTargetLevelAndTightensFinalHoverY() {
    NavGoal.NearBlock sameY = new NavGoal.NearBlock(-37, -53, -11, 1, 0);
    assertFalse(sameY.isSatisfied(-37, -54, -11));
    assertFalse(sameY.isSatisfied(-37, -52, -11));
    assertTrue(sameY.isSatisfied(-37, -53, -11));
    assertTrue(sameY.isSatisfied(-36, -53, -11));

    ArrayNavSnapshot.Builder builder =
        ArrayNavSnapshot.builder(-64, 128).markLoadedArea(-45, -18, -30, -2);
    short solid = NavSnapshot.encodeCell(CellKind.SOLID_FULL, 32, NavSnapshot.BIT_STANDABLE);
    short air =
        NavSnapshot.encodeCell(
            CellKind.AIR_PASSABLE, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR);
    for (int x = -45; x <= -30; x++) {
      for (int z = -18; z <= -2; z++) {
        builder.setCell(x, -61, z, solid);
        for (int y = -60; y <= -48; y++) {
          builder.setCell(x, y, z, air);
        }
      }
    }
    ArrayNavSnapshot snap = builder.build();
    NavPlanner planner = new NavPlanner();
    NavPath ascend =
        planner.plan(
            snap,
            NavContext.safeDefault(-64, 128, 0.6f, true, true),
            NavPos.pack(-37, -60, -11),
            sameY,
            new EdgeBlacklist(),
            NavPlanner.PlanConfig.defaults(0L),
            () -> false,
            false);
    assertEquals(PlanStatus.REACHED_GOAL, ascend.status());
    assertEquals(-53, NavPos.y(ascend.dest()));

    NavPath finalFlyUp =
        new NavPath(
            new long[] {NavPos.pack(-37, -54, -11), NavPos.pack(-37, -53, -11)},
            new MoveAction[] {MoveAction.FLY_UP},
            new double[] {NavMoveModel.FLY_UP_COST},
            1,
            PlanStatus.REACHED_GOAL);
    NavExecutorPolicy policy = new NavExecutorPolicy();
    NavControlCommand low =
        policy.step(
            NavBotState.flyingAt(-36.5, -53.35, -10.5, 0.0f, true, true, 1L),
            finalFlyUp,
            snap,
            new EdgeBlacklist());
    assertFalse(low.arrived());
    assertTrue(low.flyAscend());

    NavBotState centered = NavBotState.flyingAt(-36.5, -53.05, -10.5, 0.0f, true, true, 2L);
    NavControlCommand settled = null;
    for (int i = 0; i < NavExecutorPolicy.ARRIVED_SETTLE_TICKS; i++) {
      settled = policy.step(centered, finalFlyUp, snap, new EdgeBlacklist());
    }
    assertTrue(settled != null && settled.arrived());
  }
}
