package dev.mibao.companion.neo.nav.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mibao.companion.FollowControl;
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
    assertTrue(NeoNavController.isAdjacentIronDoorTrigger(door, new BlockPos(11, 65, 10)));
    // Loose 2-block-away coordinates without direct coupling must be rejected
    assertFalse(NeoNavController.isAdjacentIronDoorTrigger(door, new BlockPos(12, 64, 10)));
    assertFalse(NeoNavController.isAdjacentIronDoorTrigger(door, new BlockPos(11, 64, 11)));
    assertFalse(NeoNavController.isAdjacentIronDoorTrigger(door, new BlockPos(13, 64, 10)));
    assertFalse(NeoNavController.isAdjacentIronDoorTrigger(door, new BlockPos(10, 68, 10)));

    // Wall-mounted button attached to a conductive block directly adjacent to the door is valid
    BlockPos adjacentSupport = new BlockPos(11, 64, 10);
    BlockPos mountedButton = new BlockPos(11, 64, 9);
    assertTrue(
        NeoNavController.isDirectlyCoupledIronDoorTrigger(door, mountedButton, adjacentSupport));

    // Unrelated 2-block-away button attached to a non-adjacent block is rejected
    BlockPos unrelatedSupport = new BlockPos(12, 64, 10);
    BlockPos unrelatedButton = new BlockPos(12, 64, 9);
    assertFalse(
        NeoNavController.isDirectlyCoupledIronDoorTrigger(door, unrelatedButton, unrelatedSupport));

    // Same-side check accepts trigger on player's side (z=9) and rejects opposite-side (z=11)
    assertTrue(NeoNavController.isSameSideTrigger(10.5, 64.0, 8.5, door, new BlockPos(11, 64, 9)));
    assertFalse(
        NeoNavController.isSameSideTrigger(10.5, 64.0, 8.5, door, new BlockPos(10, 64, 11)));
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

  @Test
  void followMayEndOnlyOwnedFlightOnTheSamePlayerAndLevelAfterLanding() {
    Object player = new Object();
    Object level = new Object();
    assertFalse(FollowControl.canFinishOwnedLanding(null, player, null, level, true, true, 0.0));
    assertFalse(FollowControl.canFinishOwnedLanding(player, new Object(), level, level, true, true, 0.0));
    assertFalse(FollowControl.canFinishOwnedLanding(player, player, level, new Object(), true, true, 0.0));
    assertFalse(FollowControl.canFinishOwnedLanding(player, player, level, level, true, false, 0.0));
    assertFalse(FollowControl.canFinishOwnedLanding(player, player, level, level, true, true, -0.25));
    assertTrue(FollowControl.canFinishOwnedLanding(player, player, level, level, true, true, 0.0));
  }

  @Test
  void flyLandSettlesOnHalfHeightBottomSlabAndTouchdownRequiresGroundProof() {
    ArrayNavSnapshot.Builder builder =
        ArrayNavSnapshot.builder(0, 128).markLoadedArea(-2, -2, 2, 2);
    short bottomSlab =
        NavSnapshot.encodeCell(CellKind.SOLID_PARTIAL, 16, NavSnapshot.BIT_STANDABLE);
    short air =
        NavSnapshot.encodeCell(
            CellKind.AIR_PASSABLE, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR);
    builder.setCell(0, 64, 0, bottomSlab);
    builder.setCell(0, 65, 0, air);
    builder.setCell(0, 66, 0, air);
    ArrayNavSnapshot snap = builder.build();

    NavPath landPath =
        new NavPath(
            new long[] {NavPos.pack(0, 66, 0), NavPos.pack(0, 65, 0)},
            new MoveAction[] {MoveAction.FLY_LAND},
            new double[] {NavMoveModel.FLY_LAND_COST},
            1,
            PlanStatus.REACHED_GOAL);
    NavExecutorPolicy policy = new NavExecutorPolicy();

    // Still hovering at y=65.0 above the 0.5-height slab at y=64..64.5
    NavControlCommand hovering =
        policy.step(
            NavBotState.flyingAt(0.5, 65.0, 0.5, 0.0f, true, true, 1L),
            landPath,
            snap,
            new EdgeBlacklist());
    assertFalse(hovering.arrived());
    assertFalse(hovering.wantFlying());
    assertTrue(hovering.flyDescend());

    // Touching down at y=64.5 on the bottom slab must reach FLY_LAND and settle to arrived=true
    NavBotState landedOnSlab = NavBotState.onGroundAt(0.5, 64.5, 0.5, 0.0f, true, true, 2L);
    NavControlCommand settled = null;
    for (int i = 0; i < NavExecutorPolicy.ARRIVED_SETTLE_TICKS; i++) {
      settled = policy.step(landedOnSlab, landPath, snap, new EdgeBlacklist());
    }
    assertTrue(settled != null && settled.arrived());

    assertFalse(NeoNavController.isTouchdownSettled(false, 0.0, false, false));
    assertFalse(NeoNavController.isTouchdownSettled(true, -0.25, false, false));
    assertTrue(NeoNavController.isTouchdownSettled(true, 0.0, false, false));
  }

  @Test
  void fallLiveStepSafetyChecksLandingSupportFallColumnAndSweeps() {
    assertTrue(NavExecutorPolicy.requiresStandableBelow(MoveAction.FALL));

    ArrayNavSnapshot.Builder builder =
        ArrayNavSnapshot.builder(0, 128).markLoadedArea(-2, -2, 6, 6);
    short solid = NavSnapshot.encodeCell(CellKind.SOLID_FULL, 32, NavSnapshot.BIT_STANDABLE);
    short air =
        NavSnapshot.encodeCell(
            CellKind.AIR_PASSABLE, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR);
    short lava =
        NavSnapshot.encodeCell(
            CellKind.LAVA, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_UNSAFE_BELOW);
    for (int x = -2; x <= 6; x++) {
      for (int z = -2; z <= 6; z++) {
        builder.setCell(x, 64, z, solid);
        for (int y = 65; y <= 71; y++) {
          builder.setCell(x, y, z, air);
        }
      }
    }
    builder.setCell(0, 67, 0, solid);
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    long fromFall = NavPos.pack(0, 68, 0);
    long toFall = NavPos.pack(1, 65, 0);
    assertTrue(
        NavExecutorPolicy.isStepSafe(builder.build(), ctx, fromFall, toFall, MoveAction.FALL));

    // Removing the landing floor under (1, 65, 0) must fail FALL safety
    builder.setCell(1, 64, 0, air);
    assertFalse(
        NavExecutorPolicy.isStepSafe(builder.build(), ctx, fromFall, toFall, MoveAction.FALL));

    // Restoring floor but placing lava mid-column at (1, 67, 0) must also fail FALL safety
    builder.setCell(1, 64, 0, solid);
    builder.setCell(1, 67, 0, lava);
    assertFalse(
        NavExecutorPolicy.isStepSafe(builder.build(), ctx, fromFall, toFall, MoveAction.FALL));

    // Diagonal step must reject when either corner is blocked
    builder.setCell(1, 67, 0, air);
    long diagFrom = NavPos.pack(2, 65, 2);
    long diagTo = NavPos.pack(3, 65, 3);
    assertTrue(
        NavExecutorPolicy.isStepSafe(builder.build(), ctx, diagFrom, diagTo, MoveAction.DIAGONAL));
    builder.setCell(3, 66, 2, solid);
    assertFalse(
        NavExecutorPolicy.isStepSafe(builder.build(), ctx, diagFrom, diagTo, MoveAction.DIAGONAL));
  }

  @Test
  void passageCommandPreservesPressurePlateOverrideAndSpliceHonorsStartFlying() {
    NavControlCommand policyWait =
        new NavControlCommand(
            0.0f,
            0.0f,
            0.0f,
            0.0f,
            false,
            false,
            false,
            true,
            123L,
            false,
            false,
            false,
            false,
            false,
            false,
            0L,
            0,
            "OPEN_PASSAGE_WAIT");
    NavControlCommand plateStep =
        new NavControlCommand(
            1.0f,
            0.0f,
            45.0f,
            0.0f,
            false,
            false,
            false,
            false,
            0L,
            false,
            false,
            false,
            false,
            false,
            false,
            0L,
            0,
            "STEP_ON_PRESSURE_PLATE");

    NavControlCommand preserved =
        NeoNavController.resolveCommandAfterPassage(
            policyWait, NeoNavController.PassageResult.OVERRIDE, plateStep);
    assertEquals("STEP_ON_PRESSURE_PLATE", preserved.reason());
    assertEquals(1.0f, preserved.moveForward(), 1e-4f);

    NavControlCommand policyKept =
        NeoNavController.resolveCommandAfterPassage(
            policyWait, NeoNavController.PassageResult.POLICY, plateStep);
    assertEquals("OPEN_PASSAGE_WAIT", policyKept.reason());

    assertNull(
        NeoNavController.resolveCommandAfterPassage(
            policyWait, NeoNavController.PassageResult.TERMINATED, plateStep));

    // Verify aerial splice planning requires startFlying=true when starting mid-air above ground
    ArrayNavSnapshot.Builder builder =
        ArrayNavSnapshot.builder(0, 128).markLoadedArea(-2, -2, 6, 2);
    short solid = NavSnapshot.encodeCell(CellKind.SOLID_FULL, 32, NavSnapshot.BIT_STANDABLE);
    short air =
        NavSnapshot.encodeCell(
            CellKind.AIR_PASSABLE, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR);
    for (int x = -2; x <= 6; x++) {
      for (int z = -2; z <= 2; z++) {
        builder.setCell(x, 64, z, solid);
        for (int y = 65; y <= 72; y++) {
          builder.setCell(x, y, z, air);
        }
      }
    }
    ArrayNavSnapshot snap = builder.build();
    NavContext flyCtx = NavContext.safeDefault(0, 128, 0.6f, true, true);
    NavPlanner planner = new NavPlanner();
    NavPath aerialSplice =
        planner.plan(
            snap,
            flyCtx,
            NavPos.pack(0, 68, 0),
            new NavGoal.NearBlock(4, 68, 0, 0, 0),
            new EdgeBlacklist(),
            NavPlanner.PlanConfig.defaults(0L),
            () -> false,
            true);
    assertEquals(PlanStatus.REACHED_GOAL, aerialSplice.status());
    assertEquals(MoveAction.FLY_HORIZ, aerialSplice.actions()[0]);
  }
}
