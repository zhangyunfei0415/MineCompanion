package dev.mibao.companion.neo.nav.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class NeoNavCoreTest {

  private static ArrayNavSnapshot.Builder flatFloorBuilder(
      int minX, int maxX, int minZ, int maxZ, int floorY) {
    return ArrayNavSnapshot.builder(0, 128)
        .fillBox(minX, floorY, minZ, maxX, floorY, maxZ, CellKind.SOLID_FULL);
  }

  private static boolean containsAction(NavPath path, MoveAction action) {
    return Arrays.asList(path.actions()).contains(action);
  }

  @Test
  void navPosPackUnpackAndGeometryHelpers() {
    long k1 = NavPos.pack(-123_456, -64, 456_789);
    assertEquals(-123_456, NavPos.x(k1));
    assertEquals(-64, NavPos.y(k1));
    assertEquals(456_789, NavPos.z(k1));

    long extremes = NavPos.pack(NavPos.MIN_X, NavPos.MAX_Y, NavPos.MAX_Z);
    assertEquals(NavPos.MIN_X, NavPos.x(extremes));
    assertEquals(NavPos.MAX_Y, NavPos.y(extremes));
    assertEquals(NavPos.MAX_Z, NavPos.z(extremes));

    long origin = NavPos.pack(0, 64, 0);
    long diag = NavPos.pack(3, 64, 4);
    assertEquals(25.0, NavPos.distanceSq(origin, diag), 1e-9);
    assertEquals(7, NavPos.manhattan(origin, diag));
    assertEquals(1.0 + 3.0 * Math.sqrt(2.0), NavPos.octileXZ(origin, diag), 1e-9);
    assertEquals(NavPos.chunkKey(-3, 7), NavPos.chunkKey(-3, 7));
    assertEquals(-3, NavPos.chunkX(NavPos.chunkKey(-3, 7)));
    assertEquals(7, NavPos.chunkZ(NavPos.chunkKey(-3, 7)));
  }

  @Test
  void snapshotBitEncodingAndUniformSectionFastPath() {
    short encoded =
        NavSnapshot.encodeCell(
            CellKind.SOLID_PARTIAL,
            16,
            NavSnapshot.BIT_STANDABLE | NavSnapshot.BIT_UNSAFE_BELOW);
    assertEquals(CellKind.SOLID_PARTIAL, NavSnapshot.decodeKind(encoded));
    assertEquals(16, NavSnapshot.decodeSurfaceTopQ(encoded));
    assertEquals(0.5, NavSnapshot.decodeSurfaceTop(encoded), 1e-6);
    assertTrue(NavSnapshot.hasFlag(encoded, NavSnapshot.BIT_STANDABLE));
    assertTrue(NavSnapshot.hasFlag(encoded, NavSnapshot.BIT_UNSAFE_BELOW));
    assertFalse(NavSnapshot.hasFlag(encoded, NavSnapshot.BIT_HEAD_CLEAR));

    ArrayNavSnapshot snap =
        ArrayNavSnapshot.builder(-64, 319)
            .worldBorder(-100, 100, -100, 100)
            .fillBox(0, 0, 0, 15, 15, 15, CellKind.SOLID_FULL)
            .markLoadedChunk(1, 0)
            .build();

    assertTrue(snap.isChunkLoaded(0, 0));
    assertTrue(snap.isChunkLoaded(1, 0));
    assertFalse(snap.isChunkLoaded(2, 0));
    assertEquals(CellKind.SOLID_FULL, snap.cellKind(7, 8, 9));
    assertEquals(CellKind.AIR_PASSABLE, snap.cellKind(20, 64, 5));
    assertTrue(snap.isWithinWorldBorder(100, -100));
    assertFalse(snap.isWithinWorldBorder(101, 0));
  }

  @Test
  void flatWalkSprintAndObstacleDetour() {
    ArrayNavSnapshot snap =
        flatFloorBuilder(0, 15, 0, 15, 63)
            .fillBox(4, 64, 2, 4, 66, 6, CellKind.SOLID_FULL)
            .build();

    NavPlanner planner = new NavPlanner();
    NavGoal goal = new NavGoal.ExactBlock(8, 64, 4);

    NavPath sprintPath =
        planner.plan(
            snap,
            NavContext.safeDefault(0, 128, 0.6f, false, true),
            NavPos.pack(1, 64, 4),
            goal,
            null);
    assertEquals(PlanStatus.REACHED_GOAL, sprintPath.status());
    assertTrue(containsAction(sprintPath, MoveAction.SPRINT) || containsAction(sprintPath, MoveAction.DIAGONAL));
    for (long k : sprintPath.nodeKeys()) {
      assertFalse(NavPos.x(k) == 4 && NavPos.z(k) >= 2 && NavPos.z(k) <= 6);
    }

    NavPath walkPath =
        planner.plan(
            snap,
            NavContext.safeDefault(0, 128, 0.6f, false, false),
            NavPos.pack(1, 64, 4),
            goal,
            null);
    assertEquals(PlanStatus.REACHED_GOAL, walkPath.status());
    assertFalse(containsAction(walkPath, MoveAction.SPRINT));
    assertTrue(containsAction(walkPath, MoveAction.WALK) || containsAction(walkPath, MoveAction.DIAGONAL));
  }

  @Test
  void diagonalDualCornerBlockingAndHazardCornerRejection() {
    // Wall blocks corner (2, 64..65, 1) while (1, 64..65, 2) is open -> direct diagonal (1,1)->(2,2) blocked, must detour
    ArrayNavSnapshot wallCorner =
        flatFloorBuilder(0, 5, 0, 5, 63)
            .setCell(2, 64, 1, CellKind.SOLID_FULL)
            .setCell(2, 65, 1, CellKind.SOLID_FULL)
            .build();

    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);
    NavPath blockedByCorner =
        planner.plan(wallCorner, ctx, NavPos.pack(1, 64, 1), new NavGoal.ExactBlock(2, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, blockedByCorner.status());
    assertTrue(blockedByCorner.length() > 2, "Must not cut diagonally through blocked corner");
    assertFalse(containsAction(blockedByCorner, MoveAction.DIAGONAL));

    // Lava corner at (2, 63, 1): diagonal (1,64,1) -> (2,64,2) must NOT cut across lava corner!
    ArrayNavSnapshot lavaCorner =
        flatFloorBuilder(0, 5, 0, 5, 63)
            .setCell(2, 63, 1, CellKind.LAVA)
            .build();
    NavPath avoidLavaCorner =
        planner.plan(lavaCorner, ctx, NavPos.pack(1, 64, 1), new NavGoal.ExactBlock(2, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, avoidLavaCorner.status());
    assertTrue(avoidLavaCorner.length() > 2, "Must not cut diagonal corner over lava");
    assertFalse(containsAction(avoidLavaCorner, MoveAction.DIAGONAL));
  }

  @Test
  void stepHeightOneAllowsContinuousStepUpUnderTwoHighCeiling() {
    // Player stands at (1, 64, 2) under 2-high ceiling (1, 66, 2) = SOLID_FULL.
    // Step up onto (2, 65, 2) where (2, 64, 2) is SOLID_FULL and (2, 65..66, 2) are air.
    ArrayNavSnapshot snap =
        flatFloorBuilder(0, 5, 0, 5, 63)
            .setCell(1, 66, 2, CellKind.SOLID_FULL)
            .setCell(2, 64, 2, CellKind.SOLID_FULL)
            // Block side detours so step-up from (1,64,2) -> (2,65,2) is the only way
            .fillBox(0, 64, 1, 5, 66, 1, CellKind.SOLID_FULL)
            .fillBox(0, 64, 3, 5, 66, 3, CellKind.SOLID_FULL)
            .setCell(0, 64, 2, CellKind.SOLID_FULL)
            .setCell(0, 65, 2, CellKind.SOLID_FULL)
            .build();

    NavPlanner planner = new NavPlanner();
    NavGoal goal = new NavGoal.ExactBlock(2, 65, 2);

    NavPath stepUp =
        planner.plan(
            snap,
            NavContext.safeDefault(0, 128, 1.0f, false, true),
            NavPos.pack(1, 64, 2),
            goal,
            null);
    assertEquals(PlanStatus.REACHED_GOAL, stepUp.status());
    assertTrue(containsAction(stepUp, MoveAction.STEP_UP_WALK));

    NavPath vanillaBlocked =
        planner.plan(
            snap,
            NavContext.safeDefault(0, 128, 0.6f, false, true),
            NavPos.pack(1, 64, 2),
            goal,
            null);
    assertEquals(PlanStatus.FAILED, vanillaBlocked.status());
  }

  @Test
  void vanillaJumpAscendAndSafeVsUnsafeFall() {
    ArrayNavSnapshot snap =
        flatFloorBuilder(0, 10, 0, 5, 63)
            .setCell(3, 64, 2, CellKind.SOLID_FULL)
            .fillBox(3, 64, 0, 3, 66, 1, CellKind.SOLID_FULL)
            .fillBox(3, 64, 3, 3, 66, 5, CellKind.SOLID_FULL)
            .build();

    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    NavPath jumpPath =
        planner.plan(snap, ctx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(3, 65, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, jumpPath.status());
    assertTrue(containsAction(jumpPath, MoveAction.JUMP_ASCEND));

    // Safe 3-block fall (y=67 -> y=64) vs unsafe 4-block fall (y=68 -> y=64)
    ArrayNavSnapshot cliff =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 6, 63, 4, CellKind.SOLID_FULL)
            .fillBox(0, 64, 0, 2, 66, 4, CellKind.SOLID_FULL)
            .build();
    NavPath safeFall =
        planner.plan(cliff, ctx, NavPos.pack(2, 67, 2), new NavGoal.ExactBlock(4, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, safeFall.status());
    assertTrue(containsAction(safeFall, MoveAction.FALL));

    ArrayNavSnapshot lethalCliff =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 6, 63, 4, CellKind.SOLID_FULL)
            .fillBox(0, 64, 0, 2, 67, 4, CellKind.SOLID_FULL)
            .build();
    NavPath unsafe =
        planner.plan(lethalCliff, ctx, NavPos.pack(2, 68, 2), new NavGoal.ExactBlock(4, 64, 2), null);
    assertEquals(PlanStatus.FAILED, unsafe.status());
  }

  @Test
  void waterFallIntoStillWaterPool() {
    // 10-block drop from (2, 74, 2) into still water at (3, 64, 2)
    ArrayNavSnapshot snap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 62, 0, 6, 62, 4, CellKind.SOLID_FULL)
            .fillBox(0, 63, 0, 2, 73, 4, CellKind.SOLID_FULL)
            .setCell(3, 63, 2, CellKind.SOLID_FULL)
            .setCell(3, 64, 2, CellKind.WATER_STILL)
            .build();

    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);
    NavPath path =
        planner.plan(snap, ctx, NavPos.pack(2, 74, 2), new NavGoal.ExactBlock(3, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, path.status());
    assertTrue(containsAction(path, MoveAction.WATER_FALL));
  }

  @Test
  void parkourOneAndTwoBlockGapAndLavaGapRejection() {
    // 1-block gap at x=3, landing at x=4; 2-block gap at x=5..6, landing at x=7
    ArrayNavSnapshot snap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 2, 2, 63, 2, CellKind.SOLID_FULL)
            .setCell(4, 63, 2, CellKind.SOLID_FULL)
            .fillBox(7, 63, 2, 9, 63, 2, CellKind.SOLID_FULL)
            .build();

    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    NavPath parkour =
        planner.plan(snap, ctx, NavPos.pack(1, 64, 2), new NavGoal.ExactBlock(8, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, parkour.status());
    assertTrue(containsAction(parkour, MoveAction.PARKOUR_SHORT));
    assertTrue(containsAction(parkour, MoveAction.PARKOUR_LONG));

    // Lava under 1-block gap must reject parkour
    ArrayNavSnapshot lavaGap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 2, 2, 63, 2, CellKind.SOLID_FULL)
            .setCell(3, 61, 2, CellKind.LAVA)
            .fillBox(4, 63, 2, 6, 63, 2, CellKind.SOLID_FULL)
            .build();
    NavPath rejected =
        planner.plan(lavaGap, ctx, NavPos.pack(1, 64, 2), new NavGoal.ExactBlock(5, 64, 2), null);
    assertEquals(PlanStatus.FAILED, rejected.status());
  }

  @Test
  void ladderClimbUpAndClimbDown() {
    ArrayNavSnapshot snap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 8, 63, 4, CellKind.SOLID_FULL)
            .fillBox(4, 64, 0, 6, 67, 4, CellKind.SOLID_FULL)
            .fillBox(3, 64, 2, 3, 67, 2, CellKind.CLIMBABLE)
            .build();

    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    NavPath climbUp =
        planner.plan(snap, ctx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(4, 68, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, climbUp.status());
    assertTrue(containsAction(climbUp, MoveAction.CLIMB_UP));

    NavPath climbDown =
        planner.plan(snap, ctx, NavPos.pack(4, 68, 2), new NavGoal.ExactBlock(2, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, climbDown.status());
    assertTrue(containsAction(climbDown, MoveAction.CLIMB_DOWN));
  }

  @Test
  void swimHorizontalAndVerticalInWater() {
    ArrayNavSnapshot snap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 60, 0, 8, 60, 4, CellKind.SOLID_FULL)
            .fillBox(1, 61, 1, 7, 65, 3, CellKind.WATER_STILL)
            .build();

    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    NavPath swimUpPath =
        planner.plan(snap, ctx, NavPos.pack(2, 61, 2), new NavGoal.ExactBlock(6, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, swimUpPath.status());
    assertTrue(containsAction(swimUpPath, MoveAction.SWIM_HORIZ));
    assertTrue(containsAction(swimUpPath, MoveAction.SWIM_UP));

    NavPath swimDownPath =
        planner.plan(snap, ctx, NavPos.pack(6, 64, 2), new NavGoal.ExactBlock(2, 61, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, swimDownPath.status());
    assertTrue(containsAction(swimDownPath, MoveAction.SWIM_DOWN));
  }

  @Test
  void woodenDoorGateOpenPassageVsLockedAndTriggeredIronDoor() {
    ArrayNavSnapshot.Builder b =
        flatFloorBuilder(0, 10, 0, 4, 63)
            .fillBox(4, 64, 0, 4, 67, 4, CellKind.SOLID_FULL)
            .setCell(4, 64, 2, CellKind.DOOR_WOOD_CLOSED)
            .setCell(4, 65, 2, CellKind.DOOR_WOOD_CLOSED);

    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    NavPath woodDoor =
        planner.plan(b.build(), ctx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(6, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, woodDoor.status());
    assertTrue(containsAction(woodDoor, MoveAction.OPEN_PASSAGE));

    // Gate
    ArrayNavSnapshot gateSnap =
        flatFloorBuilder(0, 10, 0, 4, 63)
            .fillBox(4, 64, 0, 4, 67, 4, CellKind.SOLID_FULL)
            .setCell(4, 64, 2, CellKind.GATE_CLOSED)
            .setCell(4, 65, 2, CellKind.AIR_PASSABLE)
            .build();
    NavPath gatePath =
        planner.plan(gateSnap, ctx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(6, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, gatePath.status());
    assertTrue(containsAction(gatePath, MoveAction.OPEN_PASSAGE));

    // Locked iron door without trigger -> FAILED
    ArrayNavSnapshot.Builder ironBuilder =
        flatFloorBuilder(0, 10, 0, 4, 63)
            .fillBox(4, 64, 0, 4, 67, 4, CellKind.SOLID_FULL)
            .setCell(4, 64, 2, CellKind.DOOR_IRON_CLOSED)
            .setCell(4, 65, 2, CellKind.DOOR_IRON_CLOSED);
    NavPath lockedIron =
        planner.plan(
            ironBuilder.build(), ctx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(6, 64, 2), null);
    assertEquals(PlanStatus.FAILED, lockedIron.status());

    // Add button trigger beside iron door -> succeeds with OPEN_PASSAGE
    ironBuilder.setIronTrigger(3, 65, 2);
    NavPath triggeredIron =
        planner.plan(
            ironBuilder.build(), ctx, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(6, 64, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, triggeredIron.status());
    assertTrue(containsAction(triggeredIron, MoveAction.OPEN_PASSAGE));
  }

  @Test
  void goalExactBlockNearBlockXZTargetAndYLevel() {
    ArrayNavSnapshot snap =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 12, 63, 12, CellKind.SOLID_FULL)
            .fillBox(5, 64, 5, 7, 65, 7, CellKind.SOLID_FULL)
            .setCell(4, 64, 6, CellKind.CLIMBABLE)
            .setCell(4, 65, 6, CellKind.CLIMBABLE)
            .build();

    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    NavPath near =
        planner.plan(snap, ctx, NavPos.pack(0, 64, 0), new NavGoal.NearBlock(10, 64, 10, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, near.status());
    assertTrue(new NavGoal.NearBlock(10, 64, 10, 2)
        .isSatisfied(NavPos.x(near.dest()), NavPos.y(near.dest()), NavPos.z(near.dest())));

    NavPath xz =
        planner.plan(snap, ctx, NavPos.pack(0, 64, 0), new NavGoal.XZTarget(9, 2), null);
    assertEquals(PlanStatus.REACHED_GOAL, xz.status());
    assertEquals(9, NavPos.x(xz.dest()));
    assertEquals(2, NavPos.z(xz.dest()));

    NavPath yLevel =
        planner.plan(snap, ctx, NavPos.pack(2, 64, 6), new NavGoal.YLevel(66), null);
    assertEquals(PlanStatus.REACHED_GOAL, yLevel.status());
    assertEquals(66, NavPos.y(yLevel.dest()));
  }

  @Test
  void goalInteractStandWithCandidatesAndReachFallback() {
    ArrayNavSnapshot snap = flatFloorBuilder(0, 10, 0, 10, 63).build();
    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    NavGoal.InteractStand withCandidates =
        new NavGoal.InteractStand(
            8,
            65,
            8,
            4.5,
            List.of(
                new NavGoal.InteractStand.StandCandidate(6, 64, 8, 2.5),
                new NavGoal.InteractStand.StandCandidate(8, 64, 6, 2.5)));
    NavPath p1 = planner.plan(snap, ctx, NavPos.pack(0, 64, 0), withCandidates, null);
    assertEquals(PlanStatus.REACHED_GOAL, p1.status());
    assertTrue(withCandidates.isSatisfied(NavPos.x(p1.dest()), NavPos.y(p1.dest()), NavPos.z(p1.dest())));

    NavGoal.InteractStand fallbackReach = new NavGoal.InteractStand(8, 65, 8, 3.0, List.of());
    NavPath p2 = planner.plan(snap, ctx, NavPos.pack(0, 64, 0), fallbackReach, null);
    assertEquals(PlanStatus.REACHED_GOAL, p2.status());
    assertTrue(fallbackReach.isSatisfied(NavPos.x(p2.dest()), NavPos.y(p2.dest()), NavPos.z(p2.dest())));
  }

  @Test
  void goalCompositeAndAvoidGoalCostPenalty() {
    ArrayNavSnapshot snap = flatFloorBuilder(0, 14, 0, 10, 63).build();
    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    // Avoid zone directly on centerline (7, 64, 5) with radius 2.5 and multiplier 50
    NavGoal.AvoidGoal avoid =
        new NavGoal.AvoidGoal(
            List.of(new NavGoal.AvoidGoal.AvoidZone(7, 64, 5, 2.5, 50.0)), 3.5, 1.0);
    NavGoal composite = new NavGoal.CompositeGoal(List.of(new NavGoal.ExactBlock(13, 64, 5), avoid));

    NavPath detour = planner.plan(snap, ctx, NavPos.pack(1, 64, 5), composite, null);
    assertEquals(PlanStatus.REACHED_GOAL, detour.status());
    assertEquals(NavPos.pack(13, 64, 5), detour.dest());
    assertFalse(detour.containsKey(NavPos.pack(7, 64, 5)), "Path should detour around AvoidZone");

    // Standalone AvoidGoal escape from inside zone
    NavPath escaped = planner.plan(snap, ctx, NavPos.pack(7, 64, 5), avoid, null);
    assertEquals(PlanStatus.REACHED_GOAL, escaped.status());
    assertTrue(avoid.isSatisfied(NavPos.x(escaped.dest()), NavPos.y(escaped.dest()), NavPos.z(escaped.dest())));
  }

  @Test
  void multiWeightBestSoFarPartialTimeoutAndShortDeadEndFailure() {
    ArrayNavSnapshot longHall = flatFloorBuilder(0, 63, 0, 4, 63).build();
    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    // Tight node budget: cannot reach x=60, should return PARTIAL_TIMEOUT with progress >= 5 blocks
    NavPath partial =
        planner.plan(
            longHall,
            ctx,
            NavPos.pack(1, 64, 2),
            new NavGoal.ExactBlock(60, 64, 2),
            null,
            new NavPlanner.PlanConfig(0L, 1000L, 40, 4096, 0L),
            () -> false);
    assertEquals(PlanStatus.PARTIAL_TIMEOUT, partial.status());
    assertTrue(NavPos.distance(NavPos.pack(1, 64, 2), partial.dest()) >= 5.0);

    // Short 3-block dead-end (< 5.0 blocks): must return FAILED, not PARTIAL_TIMEOUT
    ArrayNavSnapshot shortDeadEnd =
        flatFloorBuilder(0, 15, 0, 4, 63)
            .fillBox(4, 64, 0, 4, 66, 4, CellKind.SOLID_FULL)
            .fillBox(0, 64, 0, 4, 66, 0, CellKind.SOLID_FULL)
            .fillBox(0, 64, 4, 4, 66, 4, CellKind.SOLID_FULL)
            .fillBox(0, 64, 0, 0, 66, 4, CellKind.SOLID_FULL)
            .build();
    NavPath failedDeadEnd =
        planner.plan(
            shortDeadEnd,
            ctx,
            NavPos.pack(1, 64, 2),
            new NavGoal.ExactBlock(10, 64, 2),
            null,
            new NavPlanner.PlanConfig(0L, 1000L, 40, 4096, 0L),
            () -> false);
    assertEquals(PlanStatus.FAILED, failedDeadEnd.status());
  }

  @Test
  void partialChunkBorderWhenReachingUnloadedChunkEdge() {
    // Only chunk (0, 0) (x=0..15) is loaded; goal is at (25, 64, 8) in unloaded chunk (1, 0)
    ArrayNavSnapshot snap = flatFloorBuilder(0, 15, 0, 15, 63).build();
    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);

    NavPath partial =
        planner.plan(snap, ctx, NavPos.pack(2, 64, 8), new NavGoal.ExactBlock(25, 64, 8), null);
    assertEquals(PlanStatus.PARTIAL_CHUNK_BORDER, partial.status());
    assertEquals(15, NavPos.x(partial.dest()));
  }

  @Test
  void edgeBlacklistTtlExpiryAndPlannerDetour() {
    EdgeBlacklist blacklist = new EdgeBlacklist();
    long from = NavPos.pack(3, 64, 2);
    long to = NavPos.pack(4, 64, 2);
    blacklist.block(from, to, 100L, 600L);

    assertTrue(blacklist.isBlocked(from, to, 100L));
    assertTrue(blacklist.isBlocked(from, to, 699L));
    assertFalse(blacklist.isBlocked(from, to, 700L));

    // Planner detours around blocked direct edge when active
    blacklist.block(from, to, 100L, 600L);
    ArrayNavSnapshot snap = flatFloorBuilder(0, 8, 0, 4, 63).build();
    NavPlanner planner = new NavPlanner();
    NavContext ctx = NavContext.safeDefault(0, 128, 0.6f, false, true);
    NavPath detoured =
        planner.plan(
            snap,
            ctx,
            from,
            new NavGoal.ExactBlock(5, 64, 2),
            blacklist,
            NavPlanner.PlanConfig.defaults(200L),
            () -> false);
    assertEquals(PlanStatus.REACHED_GOAL, detoured.status());
    // Must not use direct edge (3,64,2) -> (4,64,2)
    for (int i = 0; i < detoured.edgeCount(); i++) {
      assertFalse(detoured.nodeKeys()[i] == from && detoured.nodeKeys()[i + 1] == to);
    }
  }

  @Test
  void hardBaseSafetyNeverBreachesSolidEnclosure() {
    ArrayNavSnapshot sealedBox =
        ArrayNavSnapshot.builder(0, 128)
            .fillBox(0, 63, 0, 10, 63, 10, CellKind.SOLID_FULL)
            .fillBox(0, 64, 0, 4, 67, 4, CellKind.SOLID_FULL)
            .fillBox(1, 64, 1, 3, 66, 3, CellKind.AIR_PASSABLE)
            .build();

    NavContext safe = NavContext.safeDefault(0, 128, 1.0f, true, true);
    assertFalse(safe.allowBreak());
    assertFalse(safe.allowPlace());

    NavPlanner planner = new NavPlanner();
    NavPath res =
        planner.plan(sealedBox, safe, NavPos.pack(2, 64, 2), new NavGoal.ExactBlock(8, 64, 8), null);
    assertEquals(PlanStatus.FAILED, res.status());
  }
}
