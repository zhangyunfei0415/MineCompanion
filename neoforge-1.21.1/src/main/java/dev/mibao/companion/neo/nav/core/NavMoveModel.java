package dev.mibao.companion.neo.nav.core;

/**
 * Pure clean-room physical movement transition model.
 *
 * <p>Strictly non-destructive: never generates block-break or block-place transitions when {@code
 * !ctx.allowBreak()} / {@code !ctx.allowPlace()}.
 */
public final class NavMoveModel {
  public static final double WALK_COST = 20.0 / 4.317;
  public static final double SPRINT_COST = 20.0 / 5.612;
  public static final double SQRT_2 = Math.sqrt(2.0);
  public static final double STEP_UP_PENALTY = 1.0;
  public static final double JUMP_ASCEND_COST = 8.0;
  public static final double DESCEND_PENALTY = 0.8;
  public static final double OPEN_PASSAGE_EXTRA_COST = 4.0;
  public static final double CLIMB_UP_COST = 7.0;
  public static final double CLIMB_DOWN_COST = 5.0;
  public static final double SWIM_HORIZ_BASE = 10.0;
  public static final double SWIM_UP_COST = 7.0;
  public static final double SWIM_DOWN_COST = 5.0;
  public static final double PARKOUR_SHORT_COST = SPRINT_COST * 2.0 + 2.5;
  public static final double PARKOUR_LONG_COST = SPRINT_COST * 3.0 + 4.0;
  public static final double HAZARD_ADJACENT_PENALTY = 3.5;
  public static final double CLIFF_EXPOSURE_PENALTY = 0.6;
  public static final double PARKOUR_STEP_UP_EXTRA = 2.0;
  public static final double PARKOUR_STEP_DOWN_EXTRA = 1.0;
  public static final double PARKOUR_THREE_GAP_EXTRA = 4.5;

  public static final double FLY_TAKEOFF_COST = 4.0;
  public static final double FLY_HORIZ_COST = 2.2;
  public static final double FLY_DIAGONAL_COST = 2.2 * SQRT_2;
  public static final double FLY_UP_COST = 3.0;
  public static final double FLY_DOWN_COST = 3.0;
  public static final double FLY_LAND_COST = 4.0;

  private static final int[] CARDINAL_DX = {1, -1, 0, 0};
  private static final int[] CARDINAL_DZ = {0, 0, 1, -1};
  private static final int[] DIAG_DX = {1, 1, -1, -1};
  private static final int[] DIAG_DZ = {1, -1, 1, -1};

  private NavMoveModel() {}

  public interface MoveSink {
    void accept(long toKey, MoveAction action, double cost);

    default void onChunkBorderHit(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {}
  }

  public static void expand(
      NavSnapshot snap,
      NavContext ctx,
      int x,
      int y,
      int z,
      MoveAction incomingAction,
      MoveSink sink) {
    byte deducedMode =
        (incomingAction != null && incomingAction.isFlight() && incomingAction != MoveAction.FLY_LAND)
            ? NavWorkspace.MODE_FLYING
            : NavWorkspace.MODE_GROUND;
    expand(snap, ctx, x, y, z, deducedMode, incomingAction, sink);
  }

  public static void expand(
      NavSnapshot snap,
      NavContext ctx,
      int x,
      int y,
      int z,
      byte curMode,
      MoveAction incomingAction,
      MoveSink sink) {
    if (y < ctx.minY() || y + 1 > ctx.maxY() || !snap.isWithinWorldBorder(x, z)) {
      return;
    }

    short curFeet = snap.encodedCell(x, y, z);
    CellKind curKind = NavSnapshot.decodeKind(curFeet);
    boolean standableBelow =
        y - 1 >= ctx.minY() && isStandableFloor(snap, x, y - 1, z);
    boolean inWater = curKind.isWater();
    boolean onClimbable = ctx.allowClimb() && curKind.isClimbable() && NavSnapshot.hasFlag(curFeet, NavSnapshot.BIT_CLIMB_SUPPORT);
    boolean flyingFromFlightAction =
        curMode == NavWorkspace.MODE_FLYING
            || (incomingAction != null && incomingAction.isFlight() && incomingAction != MoveAction.FLY_LAND);
    boolean isFlying =
        ctx.canFly() && (flyingFromFlightAction || (!standableBelow && !inWater && !onClimbable));

    // 1. Flight transitions (ATM10 3D flight)
    if (ctx.canFly()) {
      if (isFlying) {
        expandFlight(snap, ctx, x, y, z, sink);
      } else if (standableBelow && !inWater) {
        // Takeoff directly upward from standable ground
        if (y + 2 <= ctx.maxY()
            && isFreeAirPassable(snap, x, y + 1, z, ctx)
            && isFreeAirPassable(snap, x, y + 2, z, ctx)) {
          sink.accept(NavPos.pack(x, y + 1, z), MoveAction.FLY_TAKEOFF, FLY_TAKEOFF_COST);
        }
      }
    }

    // 2. Climbable transitions (ladders, vines, scaffolding)
    if (onClimbable) {
      expandClimb(snap, ctx, x, y, z, sink);
    }

    // 3. Swim transitions
    if (inWater && ctx.allowSwim()) {
      expandSwim(snap, ctx, x, y, z, sink);
    }

    // 4. Ground / standing / water-exit transitions
    if (standableBelow || onClimbable || inWater) {
      expandGroundAndParkour(snap, ctx, x, y, z, standableBelow, inWater, sink);
    }
  }

  private static void expandFlight(
      NavSnapshot snap, NavContext ctx, int x, int y, int z, MoveSink sink) {
    // In-place touchdown when hovering directly above standable ground (e.g. partial Y offset)
    if (y - 1 >= ctx.minY()
        && isStandableFloor(snap, x, y - 1, z)
        && isFreeAirPassable(snap, x, y, z, ctx)) {
      sink.accept(NavPos.pack(x, y, z), MoveAction.FLY_LAND, FLY_LAND_COST);
    }

    // Vertical up
    if (y + 2 <= ctx.maxY()
        && isFreeAirPassable(snap, x, y + 1, z, ctx)
        && isFreeAirPassable(snap, x, y + 2, z, ctx)) {
      sink.accept(NavPos.pack(x, y + 1, z), MoveAction.FLY_UP, FLY_UP_COST);
    }

    // Vertical down or land onto standable floor
    if (y - 1 >= ctx.minY()
        && isFreeAirPassable(snap, x, y - 1, z, ctx)
        && isFreeAirPassable(snap, x, y, z, ctx)) {
      if (y - 2 >= ctx.minY() && isStandableFloor(snap, x, y - 2, z)) {
        sink.accept(NavPos.pack(x, y - 1, z), MoveAction.FLY_LAND, FLY_LAND_COST);
      } else if (y - 2 >= ctx.minY() && !NavSnapshot.decodeKind(snap.encodedCell(x, y - 2, z)).isHazardous()) {
        sink.accept(NavPos.pack(x, y - 1, z), MoveAction.FLY_DOWN, FLY_DOWN_COST);
      } else if (y - 2 < ctx.minY()) {
        sink.accept(NavPos.pack(x, y - 1, z), MoveAction.FLY_DOWN, FLY_DOWN_COST);
      }
    }

    // Cardinal horizontal flight (keep airborne >= 1 block above standable ground; use FLY_LAND to touch down)
    for (int d = 0; d < 4; d++) {
      int nx = x + CARDINAL_DX[d];
      int nz = z + CARDINAL_DZ[d];
      if (!checkLoadedAndBorder(snap, x, y, z, nx, y, nz, sink)) {
        continue;
      }
      if ((y - 1 < ctx.minY() || !isStandableFloor(snap, nx, y - 1, nz))
          && isFreeAirPassable(snap, nx, y, nz, ctx)
          && isFreeAirPassable(snap, nx, y + 1, nz, ctx)) {
        sink.accept(NavPos.pack(nx, y, nz), MoveAction.FLY_HORIZ, FLY_HORIZ_COST);
      }
    }

    // Horizontal & stepped 3D diagonal flight with dual-corner clearance
    for (int d = 0; d < 4; d++) {
      int dx = DIAG_DX[d];
      int dz = DIAG_DZ[d];
      int nx = x + dx;
      int nz = z + dz;
      int c1x = x + dx;
      int c1z = z;
      int c2x = x;
      int c2z = z + dz;

      if (!checkLoadedAndBorder(snap, x, y, z, nx, y, nz, sink)
          || !snap.isPosLoaded(c1x, c1z)
          || !snap.isPosLoaded(c2x, c2z)) {
        continue;
      }

      boolean flatCornersClear =
          isFreeAirPassable(snap, c1x, y, c1z, ctx)
              && isFreeAirPassable(snap, c1x, y + 1, c1z, ctx)
              && isFreeAirPassable(snap, c2x, y, c2z, ctx)
              && isFreeAirPassable(snap, c2x, y + 1, c2z, ctx);

      if (flatCornersClear
          && (y - 1 < ctx.minY() || !isStandableFloor(snap, nx, y - 1, nz))
          && isFreeAirPassable(snap, nx, y, nz, ctx)
          && isFreeAirPassable(snap, nx, y + 1, nz, ctx)) {
        sink.accept(NavPos.pack(nx, y, nz), MoveAction.FLY_DIAGONAL, FLY_DIAGONAL_COST);
      }

      // Stepped 3D diagonal up (+1 Y)
      if (y + 2 <= ctx.maxY()
          && flatCornersClear
          && isFreeAirPassable(snap, x, y + 2, z, ctx)
          && isFreeAirPassable(snap, c1x, y + 2, c1z, ctx)
          && isFreeAirPassable(snap, c2x, y + 2, c2z, ctx)
          && isFreeAirPassable(snap, nx, y + 1, nz, ctx)
          && isFreeAirPassable(snap, nx, y + 2, nz, ctx)) {
        sink.accept(NavPos.pack(nx, y + 1, nz), MoveAction.FLY_DIAGONAL, FLY_DIAGONAL_COST + 2.6);
      }

      // Stepped 3D diagonal down (-1 Y) stays airborne; vertical FLY_LAND handles touchdown onto ground
      if (y - 1 >= ctx.minY()
          && flatCornersClear
          && (y - 2 < ctx.minY() || !isStandableFloor(snap, nx, y - 2, nz))
          && isFreeAirPassable(snap, c1x, y - 1, c1z, ctx)
          && isFreeAirPassable(snap, c2x, y - 1, c2z, ctx)
          && isFreeAirPassable(snap, nx, y - 1, nz, ctx)
          && isFreeAirPassable(snap, nx, y, nz, ctx)) {
        sink.accept(NavPos.pack(nx, y - 1, nz), MoveAction.FLY_DIAGONAL, FLY_DIAGONAL_COST + 2.6);
      }
    }
  }

  private static void expandClimb(
      NavSnapshot snap, NavContext ctx, int x, int y, int z, MoveSink sink) {
    // Climb straight up
    if (y + 2 <= ctx.maxY()) {
      short upCell = snap.encodedCell(x, y + 1, z);
      CellKind upKind = NavSnapshot.decodeKind(upCell);
      if (upKind.isClimbable() && isFreeAirPassable(snap, x, y + 2, z, ctx)) {
        sink.accept(NavPos.pack(x, y + 1, z), MoveAction.CLIMB_UP, CLIMB_UP_COST);
      }
    }

    // Step from top of climbable onto adjacent ledge at y+1
    if (y + 2 <= ctx.maxY() && isFreeAirPassable(snap, x, y + 1, z, ctx) && isFreeAirPassable(snap, x, y + 2, z, ctx)) {
      for (int d = 0; d < 4; d++) {
        int nx = x + CARDINAL_DX[d];
        int nz = z + CARDINAL_DZ[d];
        if (!checkLoadedAndBorder(snap, x, y, z, nx, y + 1, nz, sink)) {
          continue;
        }
        if (isStandableFloor(snap, nx, y, nz)
            && isFreeAirPassable(snap, nx, y + 1, nz, ctx)
            && isFreeAirPassable(snap, nx, y + 2, nz, ctx)) {
          sink.accept(NavPos.pack(nx, y + 1, nz), MoveAction.CLIMB_UP, CLIMB_UP_COST + 1.0);
        }
      }
    }

    // Climb straight down
    if (y - 1 >= ctx.minY() && isFreeAirPassable(snap, x, y - 1, z, ctx)) {
      CellKind downKind = NavSnapshot.decodeKind(snap.encodedCell(x, y - 1, z));
      if (downKind.isClimbable() || (y - 2 >= ctx.minY() && isStandableFloor(snap, x, y - 2, z))) {
        sink.accept(NavPos.pack(x, y - 1, z), MoveAction.CLIMB_DOWN, CLIMB_DOWN_COST);
      }
    }
  }

  private static void expandSwim(
      NavSnapshot snap, NavContext ctx, int x, int y, int z, MoveSink sink) {
    double swimCost = swimHorizCost(ctx.depthStriderLevel());

    // Swim up
    if (y + 2 <= ctx.maxY()
        && NavSnapshot.decodeKind(snap.encodedCell(x, y + 1, z)).isWater()
        && isPassableBody(snap, x, y + 2, z, ctx)) {
      sink.accept(NavPos.pack(x, y + 1, z), MoveAction.SWIM_UP, SWIM_UP_COST);
    }

    // Swim down
    if (y - 1 >= ctx.minY()
        && NavSnapshot.decodeKind(snap.encodedCell(x, y - 1, z)).isWater()) {
      sink.accept(NavPos.pack(x, y - 1, z), MoveAction.SWIM_DOWN, SWIM_DOWN_COST);
    }

    // Cardinal swim & exit onto bank
    for (int d = 0; d < 4; d++) {
      int nx = x + CARDINAL_DX[d];
      int nz = z + CARDINAL_DZ[d];
      if (!checkLoadedAndBorder(snap, x, y, z, nx, y, nz, sink)) {
        continue;
      }
      CellKind destKind = NavSnapshot.decodeKind(snap.encodedCell(nx, y, nz));
      if (destKind.isWater() && isPassableBody(snap, nx, y + 1, nz, ctx)) {
        sink.accept(NavPos.pack(nx, y, nz), MoveAction.SWIM_HORIZ, swimCost);
      }
      // Step up out of water onto adjacent bank (y+1)
      if (y + 2 <= ctx.maxY()
          && isFreeAirPassable(snap, x, y + 2, z, ctx)
          && isStandableFloor(snap, nx, y, nz)
          && isFreeAirPassable(snap, nx, y + 1, nz, ctx)
          && isFreeAirPassable(snap, nx, y + 2, nz, ctx)) {
        sink.accept(NavPos.pack(nx, y + 1, nz), MoveAction.JUMP_ASCEND, JUMP_ASCEND_COST + 1.0);
      }
    }
  }

  private static void expandGroundAndParkour(
      NavSnapshot snap,
      NavContext ctx,
      int x,
      int y,
      int z,
      boolean standableBelow,
      boolean inWater,
      MoveSink sink) {
    double baseHoriz = ctx.canSprint() && !inWater ? SPRINT_COST : WALK_COST;
    MoveAction flatAction = ctx.canSprint() && !inWater ? MoveAction.SPRINT : MoveAction.WALK;
    double curTop = standableBelow ? surfaceHeight(snap, x, y - 1, z) : 1.0;

    // Scaffolding allows descending straight through the block beneath the player via sneak.
    if (ctx.allowClimb()
        && y - 1 >= ctx.minY()
        && snap.cellKind(x, y - 1, z) == CellKind.SCAFFOLDING
        && isClimbableWithSupport(snap, x, y - 1, z)
        && isFreeAirPassable(snap, x, y - 1, z, ctx)) {
      sink.accept(NavPos.pack(x, y - 1, z), MoveAction.CLIMB_DOWN, CLIMB_DOWN_COST);
    }

    // Cardinal moves: flat, door/gate, step-up/jump, descend/fall/water-fall, climb-down entry
    for (int d = 0; d < 4; d++) {
      int dx = CARDINAL_DX[d];
      int dz = CARDINAL_DZ[d];
      int nx = x + dx;
      int nz = z + dz;
      if (!checkLoadedAndBorder(snap, x, y, z, nx, y, nz, sink)) {
        continue;
      }

      boolean feetClosedPassage = isClosedPassage(snap, nx, y, nz);
      boolean headClosedPassage = isClosedPassage(snap, nx, y + 1, nz);

      if (feetClosedPassage || headClosedPassage) {
        if (ctx.allowDoorInteract()
            && isPassagePassable(snap, nx, y, nz)
            && isPassagePassable(snap, nx, y + 1, nz)
            && y - 1 >= ctx.minY()
            && isStandableFloor(snap, nx, y - 1, nz)) {
          sink.accept(
              NavPos.pack(nx, y, nz),
              MoveAction.OPEN_PASSAGE,
              baseHoriz + OPEN_PASSAGE_EXTRA_COST);
        }
        continue;
      }

      boolean destFeetClear = isFreeAirPassable(snap, nx, y, nz, ctx);
      boolean destHeadClear = isFreeAirPassable(snap, nx, y + 1, nz, ctx);

      // Flat walk/sprint onto standable floor (when swimming in water, let expandSwim handle water->water moves)
      if (destFeetClear && destHeadClear) {
        boolean destIsWater = NavSnapshot.decodeKind(snap.encodedCell(nx, y, nz)).isWater();
        if (y - 1 >= ctx.minY() && isStandableFloor(snap, nx, y - 1, nz)
            && !(inWater && ctx.allowSwim() && destIsWater)) {
          sink.accept(
              NavPos.pack(nx, y, nz),
              flatAction,
              baseHoriz + groundSafetyPenalty(snap, ctx, nx, y, nz));
        } else if (ctx.allowClimb()
            && y - 1 >= ctx.minY()
            && isClimbableWithSupport(snap, nx, y - 1, nz)) {
          // Step directly down onto top of ladder
          sink.accept(NavPos.pack(nx, y - 1, nz), MoveAction.CLIMB_DOWN, CLIMB_DOWN_COST);
        }

        // Descend / Fall / Water fall when dry and (nx, y-1, nz) is not standable
        if (!inWater && y - 1 >= ctx.minY() && !isStandableFloor(snap, nx, y - 1, nz)) {
          expandVerticalDrop(snap, ctx, nx, y, nz, baseHoriz, sink);
        }
      }

      // Step-up or jump ascend onto (nx, y+1, nz)
      if (y + 2 <= ctx.maxY()
          && isStandableFloor(snap, nx, y, nz)
          && isFreeAirPassable(snap, nx, y + 1, nz, ctx)
          && isFreeAirPassable(snap, nx, y + 2, nz, ctx)) {
        double destTop = surfaceHeight(snap, nx, y, nz);
        double deltaY = (1.0 + destTop) - curTop;
        if (deltaY <= ctx.stepHeight() + 1e-4) {
          // Continuous step-up does NOT require (x, y+2, z) jump headroom!
          sink.accept(
              NavPos.pack(nx, y + 1, nz),
              MoveAction.STEP_UP_WALK,
              baseHoriz + STEP_UP_PENALTY + groundSafetyPenalty(snap, ctx, nx, y + 1, nz));
        } else if (deltaY <= 1.25 && isFreeAirPassable(snap, x, y + 2, z, ctx)) {
          sink.accept(
              NavPos.pack(nx, y + 1, nz),
              MoveAction.JUMP_ASCEND,
              JUMP_ASCEND_COST + groundSafetyPenalty(snap, ctx, nx, y + 1, nz));
        }
      }
    }

    // Diagonal moves (flat + optional diagonal ascend/descend) with strict dual-corner clearance
    if (standableBelow && !inWater) {
      for (int d = 0; d < 4; d++) {
        int dx = DIAG_DX[d];
        int dz = DIAG_DZ[d];
        int nx = x + dx;
        int nz = z + dz;
        int c1x = x + dx;
        int c1z = z;
        int c2x = x;
        int c2z = z + dz;

        if (!checkLoadedAndBorder(snap, x, y, z, nx, y, nz, sink)
            || !snap.isPosLoaded(c1x, c1z)
            || !snap.isPosLoaded(c2x, c2z)) {
          continue;
        }

        boolean cornersClear =
            isFreeAirPassable(snap, c1x, y, c1z, ctx)
                && isFreeAirPassable(snap, c1x, y + 1, c1z, ctx)
                && isFreeAirPassable(snap, c2x, y, c2z, ctx)
                && isFreeAirPassable(snap, c2x, y + 1, c2z, ctx)
                && !isHazardousCorner(snap, ctx, c1x, y, c1z)
                && !isHazardousCorner(snap, ctx, c2x, y, c2z);

        if (!cornersClear) {
          continue;
        }

        // Flat diagonal
        if (y - 1 >= ctx.minY()
            && isStandableFloor(snap, nx, y - 1, nz)
            && isFreeAirPassable(snap, nx, y, nz, ctx)
            && isFreeAirPassable(snap, nx, y + 1, nz, ctx)) {
          sink.accept(
              NavPos.pack(nx, y, nz),
              MoveAction.DIAGONAL,
              baseHoriz * SQRT_2 + groundSafetyPenalty(snap, ctx, nx, y, nz));
        }

        // Diagonal ascend (+1 Y)
        if (ctx.allowDiagonalAscend()
            && y + 2 <= ctx.maxY()
            && isStandableFloor(snap, nx, y, nz)
            && isFreeAirPassable(snap, nx, y + 1, nz, ctx)
            && isFreeAirPassable(snap, nx, y + 2, nz, ctx)
            && isFreeAirPassable(snap, c1x, y + 2, c1z, ctx)
            && isFreeAirPassable(snap, c2x, y + 2, c2z, ctx)) {
          double deltaY = (1.0 + surfaceHeight(snap, nx, y, nz)) - curTop;
          if (deltaY <= ctx.stepHeight() + 1e-4) {
            sink.accept(
                NavPos.pack(nx, y + 1, nz),
                MoveAction.STEP_UP_WALK,
                baseHoriz * SQRT_2
                    + STEP_UP_PENALTY
                    + groundSafetyPenalty(snap, ctx, nx, y + 1, nz));
          } else if (deltaY <= 1.25 && isFreeAirPassable(snap, x, y + 2, z, ctx)) {
            sink.accept(
                NavPos.pack(nx, y + 1, nz),
                MoveAction.JUMP_ASCEND,
                JUMP_ASCEND_COST + 1.5 + groundSafetyPenalty(snap, ctx, nx, y + 1, nz));
          }
        }

        // Diagonal descend (-1 Y)
        if (ctx.allowDiagonalDescend()
            && y - 2 >= ctx.minY()
            && isFreeAirPassable(snap, nx, y + 1, nz, ctx)
            && isFreeAirPassable(snap, nx, y, nz, ctx)
            && isFreeAirPassable(snap, nx, y - 1, nz, ctx)
            && isStandableFloor(snap, nx, y - 2, nz)) {
          sink.accept(
              NavPos.pack(nx, y - 1, nz),
              MoveAction.DESCEND,
              baseHoriz * SQRT_2
                  + DESCEND_PENALTY
                  + groundSafetyPenalty(snap, ctx, nx, y - 1, nz));
        }
      }
    }

    // Parkour 1..2 block gaps
    if (ctx.allowParkour() && standableBelow && !inWater && y + 2 <= ctx.maxY()
        && isFreeAirPassable(snap, x, y + 2, z, ctx)) {
      expandParkour(snap, ctx, x, y, z, sink);
    }
  }

  private static void expandVerticalDrop(
      NavSnapshot snap,
      NavContext ctx,
      int nx,
      int startY,
      int nz,
      double baseHoriz,
      MoveSink sink) {
    int maxDrop = Math.max(ctx.maxFallNoWater(), ctx.maxFallWithWater());
    int safeDryMax =
        ctx.maxFallNoWater()
            + (ctx.featherFallingLevel() > 0 ? Math.min(3, ctx.featherFallingLevel()) : 0);

    for (int drop = 1; drop <= maxDrop; drop++) {
      int landY = startY - drop;
      int supportY = landY - 1;
      if (landY < ctx.minY() || supportY < ctx.minY()) {
        break;
      }
      short cell = snap.encodedCell(nx, landY, nz);
      CellKind kind = NavSnapshot.decodeKind(cell);
      if (kind.isHazardous()) {
        break;
      }
      if (kind == CellKind.WATER_STILL) {
        if (drop <= ctx.maxFallWithWater()) {
          sink.accept(
              NavPos.pack(nx, landY, nz),
              MoveAction.WATER_FALL,
              baseHoriz + fallTicks(drop));
        }
        break;
      }
      if (kind == CellKind.WATER_FLOWING) {
        if (drop <= safeDryMax && ctx.allowSwim()) {
          sink.accept(
              NavPos.pack(nx, landY, nz),
              drop == 1 ? MoveAction.DESCEND : MoveAction.FALL,
              baseHoriz + fallTicks(drop));
        }
        break;
      }
      if (!isFreeAirPassable(snap, nx, landY, nz, ctx)) {
        break;
      }
      if (isStandableFloor(snap, nx, supportY, nz)) {
        if (drop <= safeDryMax) {
          MoveAction action = drop == 1 ? MoveAction.DESCEND : MoveAction.FALL;
          double cost =
              baseHoriz
                  + (drop == 1 ? DESCEND_PENALTY : fallTicks(drop) + 1.0)
                  + groundSafetyPenalty(snap, ctx, nx, landY, nz);
          sink.accept(NavPos.pack(nx, landY, nz), action, cost);
        }
        break;
      }
      if (NavSnapshot.decodeKind(snap.encodedCell(nx, supportY, nz)).isHazardous()) {
        break;
      }
    }
  }

  private static void expandParkour(
      NavSnapshot snap, NavContext ctx, int x, int y, int z, MoveSink sink) {
    int maxGap = (ctx.allowFullParkour() && ctx.canSprint()) ? 3 : 2;
    for (int d = 0; d < 4; d++) {
      int dx = CARDINAL_DX[d];
      int dz = CARDINAL_DZ[d];

      for (int gap = 1; gap <= maxGap; gap++) {
        if (gap == 2 && !ctx.canSprint() && !ctx.allowFullParkour()) {
          continue;
        }
        if (gap == 3
            && (!ctx.allowFullParkour()
                || !ctx.canSprint()
                || !hasParkourRunup(snap, ctx, x, y, z, dx, dz))) {
          continue;
        }
        // Validate gap columns step-by-step first so a solid wall blocks before any border check beyond it
        boolean gapValid = true;
        for (int k = 1; k <= gap; k++) {
          int gx = x + dx * k;
          int gz = z + dz * k;
          if (!checkLoadedAndBorder(snap, x, y, z, gx, y, gz, sink)
              || !isFreeAirPassable(snap, gx, y, gz, ctx)
              || !isFreeAirPassable(snap, gx, y + 1, gz, ctx)
              || !isFreeAirPassable(snap, gx, y + 2, gz, ctx)
              || isStandableFloor(snap, gx, y - 1, gz)
              || hasHazardBelowColumn(snap, ctx, gx, y - 1, gz)) {
            gapValid = false;
            break;
          }
        }
        if (!gapValid) {
          continue;
        }

        int dist = gap + 1;
        int lx = x + dx * dist;
        int lz = z + dz * dist;
        if (!checkLoadedAndBorder(snap, x, y, z, lx, y, lz, sink)) {
          continue;
        }

        MoveAction action = gap == 1 ? MoveAction.PARKOUR_SHORT : MoveAction.PARKOUR_LONG;
        double baseCost =
            gap == 1
                ? PARKOUR_SHORT_COST
                : (gap == 2 ? PARKOUR_LONG_COST : PARKOUR_LONG_COST + PARKOUR_THREE_GAP_EXTRA);

        // Flat landing (ly = y)
        if (y - 1 >= ctx.minY()
            && isStandableFloor(snap, lx, y - 1, lz)
            && isFreeAirPassable(snap, lx, y, lz, ctx)
            && isFreeAirPassable(snap, lx, y + 1, lz, ctx)
            && isFreeAirPassable(snap, lx, y + 2, lz, ctx)) {
          sink.accept(
              NavPos.pack(lx, y, lz),
              action,
              baseCost + groundSafetyPenalty(snap, ctx, lx, y, lz));
        }

        // 1-block step-up parkour across a 1-block gap (ly = y + 1)
        if (gap == 1
            && y + 2 <= ctx.maxY()
            && isStandableFloor(snap, lx, y, lz)
            && isFreeAirPassable(snap, lx, y + 1, lz, ctx)
            && isFreeAirPassable(snap, lx, y + 2, lz, ctx)) {
          sink.accept(
              NavPos.pack(lx, y + 1, lz),
              MoveAction.PARKOUR_SHORT,
              PARKOUR_SHORT_COST
                  + PARKOUR_STEP_UP_EXTRA
                  + groundSafetyPenalty(snap, ctx, lx, y + 1, lz));
        }

        // 1-block step-down parkour (ly = y - 1)
        if (y - 2 >= ctx.minY()
            && !isStandableFloor(snap, lx, y - 1, lz)
            && isStandableFloor(snap, lx, y - 2, lz)
            && isFreeAirPassable(snap, lx, y - 1, lz, ctx)
            && isFreeAirPassable(snap, lx, y, lz, ctx)
            && isFreeAirPassable(snap, lx, y + 1, lz, ctx)) {
          sink.accept(
              NavPos.pack(lx, y - 1, lz),
              action,
              baseCost
                  + PARKOUR_STEP_DOWN_EXTRA
                  + groundSafetyPenalty(snap, ctx, lx, y - 1, lz));
        }
      }
    }
  }

  private static boolean hasParkourRunup(
      NavSnapshot snap, NavContext ctx, int x, int y, int z, int dx, int dz) {
    int rx = x - dx;
    int rz = z - dz;
    return snap.isWithinWorldBorder(rx, rz)
        && snap.isPosLoaded(rx, rz)
        && y - 1 >= ctx.minY()
        && isStandableFloor(snap, rx, y - 1, rz)
        && isFreeAirPassable(snap, rx, y, rz, ctx)
        && isFreeAirPassable(snap, rx, y + 1, rz, ctx);
  }

  private static double groundSafetyPenalty(
      NavSnapshot snap, NavContext ctx, int nx, int ny, int nz) {
    boolean nearHazard = false;
    boolean nearCliff = false;
    int safeDryMax =
        ctx.maxFallNoWater()
            + (ctx.featherFallingLevel() > 0 ? Math.min(3, ctx.featherFallingLevel()) : 0);
    for (int d = 0; d < 4; d++) {
      int ax = nx + CARDINAL_DX[d];
      int az = nz + CARDINAL_DZ[d];
      if (!snap.isWithinWorldBorder(ax, az) || !snap.isPosLoaded(ax, az)) {
        continue;
      }
      if (NavSnapshot.decodeKind(snap.encodedCell(ax, ny, az)).isHazardous()) {
        nearHazard = true;
      } else if (ny - 1 >= ctx.minY()
          && NavSnapshot.decodeKind(snap.encodedCell(ax, ny - 1, az)).isHazardous()) {
        nearHazard = true;
      } else if (!nearCliff
          && ny - 1 >= ctx.minY()
          && !isStandableFloor(snap, ax, ny - 1, az)
          && !NavSnapshot.decodeKind(snap.encodedCell(ax, ny - 1, az)).isWater()
          && snap.cellKind(ax, ny, az) == CellKind.AIR_PASSABLE) {
        boolean foundSafe = false;
        int maxCheck = safeDryMax + 1;
        for (int drop = 1; drop <= maxCheck; drop++) {
          int cy = ny - 1 - drop;
          if (cy < ctx.minY()) {
            break;
          }
          CellKind k = NavSnapshot.decodeKind(snap.encodedCell(ax, cy, az));
          if (k.isHazardous()) {
            foundSafe = false;
            break;
          }
          if (isStandableFloor(snap, ax, cy, az) || k.isWater()) {
            foundSafe = drop <= safeDryMax;
            break;
          }
        }
        if (!foundSafe) {
          nearCliff = true;
        }
      }
      if (nearHazard && nearCliff) {
        break;
      }
    }
    return (nearHazard ? HAZARD_ADJACENT_PENALTY : 0.0)
        + (nearCliff ? CLIFF_EXPOSURE_PENALTY : 0.0);
  }

  private static boolean checkLoadedAndBorder(
      NavSnapshot snap, int fx, int fy, int fz, int tx, int ty, int tz, MoveSink sink) {
    if (!snap.isWithinWorldBorder(tx, tz)) {
      return false;
    }
    if (!snap.isPosLoaded(tx, tz)) {
      sink.onChunkBorderHit(fx, fy, fz, tx, ty, tz);
      return false;
    }
    return true;
  }

  private static boolean hasHazardBelowColumn(
      NavSnapshot snap, NavContext ctx, int x, int startY, int z) {
    int floorLimit = Math.max(ctx.minY(), startY - 12);
    for (int cy = startY; cy >= floorLimit; cy--) {
      CellKind kind = NavSnapshot.decodeKind(snap.encodedCell(x, cy, z));
      if (kind.isHazardous()) {
        return true;
      }
      if (kind.isSolid() || kind.isWater()) {
        return false;
      }
    }
    return false;
  }

  private static boolean isHazardousCorner(
      NavSnapshot snap, NavContext ctx, int cx, int y, int cz) {
    if (NavSnapshot.hasFlag(snap.encodedCell(cx, y, cz), NavSnapshot.BIT_UNSAFE_BELOW)) {
      return true;
    }
    for (int dy = -2; dy <= 1; dy++) {
      int cy = y + dy;
      if (cy < ctx.minY() || cy > ctx.maxY()) {
        continue;
      }
      if (NavSnapshot.decodeKind(snap.encodedCell(cx, cy, cz)).isHazardous()) {
        return true;
      }
    }
    return false;
  }

  public static boolean isStandableFloor(NavSnapshot snap, int x, int y, int z) {
    short enc = snap.encodedCell(x, y, z);
    CellKind kind = NavSnapshot.decodeKind(enc);
    if (kind.isHazardous() || kind.isFluid()) {
      return false;
    }
    if (!NavSnapshot.hasFlag(enc, NavSnapshot.BIT_STANDABLE)) {
      return false;
    }
    int q = NavSnapshot.decodeSurfaceTopQ(enc);
    return q == NavSnapshot.SURFACE_NONE || q <= 34;
  }

  private static boolean isFreeAirPassable(
      NavSnapshot snap, int x, int y, int z, NavContext ctx) {
    short enc = snap.encodedCell(x, y, z);
    CellKind kind = NavSnapshot.decodeKind(enc);
    if (kind.isHazardous() || kind.isSolid() || kind.isClosedPassage()) {
      return false;
    }
    if (kind.isWater()) {
      return ctx.allowSwim();
    }
    return NavSnapshot.hasFlag(enc, NavSnapshot.BIT_HEAD_CLEAR);
  }

  private static boolean isPassableBody(
      NavSnapshot snap, int x, int y, int z, NavContext ctx) {
    short enc = snap.encodedCell(x, y, z);
    CellKind kind = NavSnapshot.decodeKind(enc);
    if (kind.isHazardous() || kind.isSolid() || kind.isClosedPassage()) {
      return false;
    }
    return NavSnapshot.hasFlag(enc, NavSnapshot.BIT_HEAD_CLEAR);
  }

  private static boolean isClosedPassage(NavSnapshot snap, int x, int y, int z) {
    return NavSnapshot.decodeKind(snap.encodedCell(x, y, z)).isClosedPassage();
  }

  private static boolean isPassagePassable(NavSnapshot snap, int x, int y, int z) {
    short enc = snap.encodedCell(x, y, z);
    CellKind kind = NavSnapshot.decodeKind(enc);
    if (kind == CellKind.DOOR_IRON_CLOSED) {
      return hasAdjacentIronDoorTrigger(snap, x, y, z);
    }
    if (kind == CellKind.DOOR_WOOD_CLOSED
        || kind == CellKind.GATE_CLOSED
        || kind == CellKind.TRAPDOOR_CLOSED) {
      return true;
    }
    return !kind.isHazardous() && !kind.isSolid() && NavSnapshot.hasFlag(enc, NavSnapshot.BIT_HEAD_CLEAR);
  }

  private static boolean hasAdjacentIronDoorTrigger(NavSnapshot snap, int x, int y, int z) {
    for (int dy = 0; dy <= 1; dy++) {
      int cy = y + dy;
      if (cy > snap.maxY()) {
        continue;
      }
      if (snap.hasIronTrigger(x, cy, z)) {
        return true;
      }
      for (int d = 0; d < 4; d++) {
        int ax = x + CARDINAL_DX[d];
        int az = z + CARDINAL_DZ[d];
        if (snap.isPosLoaded(ax, az) && snap.hasIronTrigger(ax, cy, az)) {
          return true;
        }
      }
    }
    if (y - 1 >= snap.minY() && snap.hasIronTrigger(x, y - 1, z)) {
      return true;
    }
    if (y + 2 <= snap.maxY() && snap.hasIronTrigger(x, y + 2, z)) {
      return true;
    }
    return false;
  }

  private static boolean isClimbableWithSupport(NavSnapshot snap, int x, int y, int z) {
    short enc = snap.encodedCell(x, y, z);
    return NavSnapshot.decodeKind(enc).isClimbable()
        && NavSnapshot.hasFlag(enc, NavSnapshot.BIT_CLIMB_SUPPORT);
  }

  private static double surfaceHeight(NavSnapshot snap, int x, int y, int z) {
    int q = snap.surfaceTopQ(x, y, z);
    return q == NavSnapshot.SURFACE_NONE ? 1.0 : q / 32.0;
  }

  private static double fallTicks(int dropBlocks) {
    // Clean-room freefall estimate under g=0.08 blocks/tick^2
    return Math.sqrt((2.0 * dropBlocks) / 0.08);
  }

  private static double swimHorizCost(int depthStriderLevel) {
    int clamped = Math.min(3, Math.max(0, depthStriderLevel));
    return switch (clamped) {
      case 1 -> 7.5;
      case 2 -> 6.0;
      case 3 -> 4.8;
      default -> SWIM_HORIZ_BASE;
    };
  }
}
