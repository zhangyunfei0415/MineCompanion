package dev.mibao.companion.neo.nav.core;

import java.util.Objects;

/**
 * Pure motor execution state machine translating a planned {@link NavPath} and {@link NavBotState}
 * into bounded {@link NavControlCommand}s.
 */
public final class NavExecutorPolicy {
  public static final float MAX_YAW_STEP = 55.0f;
  public static final float FORWARD_YAW_GATE_DEG = 35.0f;
  public static final double COLLINEAR_LATERAL_MAX = 0.14;
  public static final double SOFT_DRIFT_DIST = 2.0;
  public static final double HARD_DRIFT_DIST = 3.0;
  public static final int STUCK_TICKS_THRESHOLD = 40;
  public static final long STUCK_BLACKLIST_TTL_TICKS = 600L;
  public static final int SPLICE_LOOKAHEAD_REMAINING = 5;
  public static final int ARRIVED_SETTLE_TICKS = 3;
  public static final double WAYPOINT_REACH_RADIUS = 0.45;
  public static final double FLIGHT_WAYPOINT_REACH_RADIUS = 0.55;

  private int cursor = 0;
  private int stalledTicks = 0;
  private int settleTicks = 0;
  private boolean anchorInitialized = false;
  private double anchorX;
  private double anchorY;
  private double anchorZ;

  public void reset() {
    cursor = 0;
    stalledTicks = 0;
    settleTicks = 0;
    anchorInitialized = false;
  }

  public int cursor() {
    return cursor;
  }

  public void setCursor(int cursor) {
    this.cursor = Math.max(0, cursor);
  }

  public int stalledTicks() {
    return stalledTicks;
  }

  public int settleTicks() {
    return settleTicks;
  }

  public NavControlCommand step(
      NavBotState bot, NavPath path, NavSnapshot snapshot, EdgeBlacklist blacklist) {
    Objects.requireNonNull(bot, "bot");
    if (path == null || path.isEmpty()) {
      return NavControlCommand.stop(
          bot.yaw(), bot.pitch(), false, false, true, 0, "EMPTY_PATH_REPLAN");
    }

    int lastIdx = path.length() - 1;
    if (cursor > lastIdx) {
      cursor = lastIdx;
    }

    // Advance cursor across already-reached waypoints
    while (cursor < lastIdx) {
      long targetKey = path.nodeKeys()[cursor + 1];
      MoveAction edgeAction = path.actions()[cursor];
      if (hasReachedNode(bot, targetKey, edgeAction, cursor + 1 == lastIdx, snapshot)) {
        cursor++;
        stalledTicks = 0;
        resetAnchor(bot);
      } else {
        break;
      }
    }

    // Arrival & settle gate (3 ticks). Partial paths NEVER claim global arrival!
    if (cursor >= lastIdx) {
      long destKey = path.dest();
      MoveAction finalAction = lastIdx > 0 ? path.actions()[lastIdx - 1] : null;
      if (hasReachedNode(bot, destKey, finalAction, true, snapshot)) {
        if (path.status() != PlanStatus.REACHED_GOAL) {
          return NavControlCommand.stop(
              bot.yaw(), bot.pitch(), bot.isFlying(), false, true, cursor, "PARTIAL_TAIL_REPLAN");
        }
        settleTicks++;
        if (settleTicks >= ARRIVED_SETTLE_TICKS) {
          return NavControlCommand.stop(
              bot.yaw(), bot.pitch(), bot.isFlying(), true, false, cursor, "ARRIVED");
        }
        return NavControlCommand.stop(
            bot.yaw(), bot.pitch(), bot.isFlying(), false, false, cursor, "SETTLING");
      }
      // If bot is at cursor == lastIdx but slightly outside arrival radius, target dest
      if (lastIdx > 0) {
        cursor = lastIdx - 1;
      }
    } else {
      settleTicks = 0;
    }

    if (lastIdx == 0) {
      if (path.status() != PlanStatus.REACHED_GOAL) {
        return NavControlCommand.stop(
            bot.yaw(), bot.pitch(), bot.isFlying(), false, true, 0, "PARTIAL_TAIL_REPLAN");
      }
      settleTicks++;
      boolean done = settleTicks >= ARRIVED_SETTLE_TICKS;
      return NavControlCommand.stop(
          bot.yaw(),
          bot.pitch(),
          bot.isFlying(),
          done,
          false,
          0,
          done ? "ARRIVED" : "SETTLING");
    }

    MoveAction action = path.actions()[cursor];

    // Emergency flight loss check
    if (action.isFlight() && action != MoveAction.FLY_LAND && !bot.canFly()) {
      return NavControlCommand.stop(
          bot.yaw(), bot.pitch(), false, false, true, cursor, "FLIGHT_LOSS_REPLAN");
    }

    // Lateral drift check against active segment
    double drift = segmentLateralDrift(bot, path.nodeKeys()[cursor], path.nodeKeys()[cursor + 1]);
    if (drift >= HARD_DRIFT_DIST) {
      return NavControlCommand.stop(
          bot.yaw(), bot.pitch(), bot.isFlying(), false, true, cursor, "HARD_DRIFT_REPLAN");
    }
    boolean softDrifted = drift >= SOFT_DRIFT_DIST;

    // Collinear skip for WALK / SPRINT / FLY_HORIZ (never skip jumps/drops/parkour/climb/doors/takeoff/land)
    if (!softDrifted) {
      while (cursor + 1 < lastIdx && canCollinearSkip(bot, path, cursor)) {
        cursor++;
        action = path.actions()[cursor];
      }
    }

    // Stuck detection (> 40 stalled ticks -> blacklist edge 600 ticks + replan)
    if (!anchorInitialized) {
      resetAnchor(bot);
      stalledTicks = 0;
    } else {
      double dxA = bot.x() - anchorX;
      double dyA = bot.y() - anchorY;
      double dzA = bot.z() - anchorZ;
      if (dxA * dxA + dyA * dyA + dzA * dzA >= 0.0625) {
        resetAnchor(bot);
        stalledTicks = 0;
      } else {
        stalledTicks++;
      }
    }

    if (stalledTicks > STUCK_TICKS_THRESHOLD) {
      if (blacklist != null && cursor < lastIdx) {
        blacklist.block(
            path.nodeKeys()[cursor],
            path.nodeKeys()[cursor + 1],
            bot.currentTick(),
            STUCK_BLACKLIST_TTL_TICKS);
      }
      return NavControlCommand.stop(
          bot.yaw(), bot.pitch(), bot.isFlying(), false, true, cursor, "STUCK_REPLAN");
    }

    long targetKey = path.nodeKeys()[cursor + 1];
    int tx = NavPos.x(targetKey);
    int ty = NavPos.y(targetKey);
    int tz = NavPos.z(targetKey);

    double dx = (tx + 0.5) - bot.x();
    double dz = (tz + 0.5) - bot.z();
    double horizDist = Math.hypot(dx, dz);

    // Smooth bounded yaw slew (MAX_YAW_STEP = 55 deg) and forward gating (|yawDiff| <= 35 deg)
    float desiredYaw =
        horizDist > 1e-4 ? wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz))) : bot.yaw();
    float yawDiff = wrapDegrees(desiredYaw - bot.yaw());
    float yawStep = Math.max(-MAX_YAW_STEP, Math.min(MAX_YAW_STEP, yawDiff));
    float targetYaw = wrapDegrees(bot.yaw() + yawStep);
    boolean aligned = Math.abs(yawDiff) <= FORWARD_YAW_GATE_DEG;

    // Lookahead Path Splicing trigger (remaining <= 5 nodes and not mid-air/parkour)
    int remaining = lastIdx - cursor;
    boolean airborneOrParkour =
        action.isAirborneOrParkour()
            || (!bot.onGround() && !bot.isFlying() && !bot.inWater() && !bot.onClimbable());
    boolean requestSpliceSuffix = remaining > 0 && remaining <= SPLICE_LOOKAHEAD_REMAINING && !airborneOrParkour;
    long spliceFromKey = requestSpliceSuffix ? path.dest() : 0L;

    // Door / gate / trapdoor interaction wait
    if (action == MoveAction.OPEN_PASSAGE && snapshot != null && isDoorStillClosed(snapshot, tx, ty, tz)) {
      return new NavControlCommand(
          0.0f,
          0.0f,
          targetYaw,
          bot.pitch(),
          false,
          false,
          false,
          true,
          targetKey,
          bot.isFlying(),
          false,
          false,
          false,
          false,
          requestSpliceSuffix,
          spliceFromKey,
          cursor,
          "OPEN_PASSAGE_WAIT");
    }

    float moveForward = 0.0f;
    boolean jump = false;
    boolean sneak = false;
    boolean sprint = false;
    boolean wantFlying = bot.isFlying();
    boolean flyAscend = false;
    boolean flyDescend = false;
    String reason = softDrifted ? "SOFT_DRIFT_CORRECT" : action.name();

    switch (action) {
      case WALK, STEP_UP_WALK, DESCEND, OPEN_PASSAGE -> {
        wantFlying = false;
        flyDescend = bot.isFlying() && !bot.onGround();
        moveForward = aligned ? 1.0f : 0.0f;
      }
      case SPRINT, DIAGONAL -> {
        wantFlying = false;
        flyDescend = bot.isFlying() && !bot.onGround();
        moveForward = aligned ? 1.0f : 0.0f;
        sprint = !softDrifted && !flyDescend && bot.canSprint() && aligned;
      }
      case JUMP_ASCEND -> {
        wantFlying = false;
        moveForward = aligned ? 1.0f : 0.0f;
        jump = aligned && bot.onGround();
      }
      case FALL, WATER_FALL -> {
        wantFlying = false;
        moveForward = aligned ? 1.0f : 0.0f;
      }
      case PARKOUR_SHORT, PARKOUR_LONG -> {
        wantFlying = false;
        moveForward = aligned ? 1.0f : 0.0f;
        sprint = bot.canSprint() && aligned;
        jump = aligned && bot.onGround();
      }
      case CLIMB_UP -> {
        wantFlying = false;
        moveForward = aligned ? 0.8f : 0.0f;
        jump = true;
      }
      case CLIMB_DOWN -> {
        wantFlying = false;
        moveForward = aligned && horizDist > 0.2 ? 0.6f : 0.0f;
        sneak = false;
      }
      case SWIM_HORIZ -> {
        wantFlying = false;
        moveForward = aligned ? 1.0f : 0.0f;
        jump = bot.inWater() && bot.y() < ty + 0.1;
      }
      case SWIM_UP -> {
        wantFlying = false;
        moveForward = aligned && horizDist > 0.25 ? 0.5f : 0.0f;
        jump = true;
      }
      case SWIM_DOWN -> {
        wantFlying = false;
        moveForward = aligned && horizDist > 0.25 ? 0.5f : 0.0f;
        sneak = true;
      }
      case FLY_TAKEOFF -> {
        wantFlying = true;
        flyAscend = true;
        jump = !bot.isFlying();
        moveForward = 0.0f;
      }
      case FLY_HORIZ, FLY_DIAGONAL -> {
        wantFlying = true;
        moveForward =
            aligned ? ((remaining <= 1 && horizDist < 0.85) ? 0.45f : 1.0f) : 0.0f;
        sprint =
            !softDrifted
                && remaining > 2
                && horizDist >= 1.5
                && bot.canSprint()
                && aligned;
        double yDeadband = remaining <= 1 ? 0.08 : 0.25;
        flyAscend = (ty - bot.y()) > yDeadband;
        flyDescend = (bot.y() - ty) > yDeadband;
      }
      case FLY_UP -> {
        wantFlying = true;
        if (remaining <= 1) {
          flyAscend = (ty - bot.y()) > 0.08;
          flyDescend = (bot.y() - ty) > 0.08;
        } else {
          flyAscend = bot.y() < ty + 0.15;
          flyDescend = bot.y() > ty + 0.55;
        }
        moveForward = aligned && horizDist > 0.25 ? 0.5f : 0.0f;
      }
      case FLY_DOWN -> {
        wantFlying = true;
        if (remaining <= 1) {
          flyDescend = (bot.y() - ty) > 0.08;
          flyAscend = (ty - bot.y()) > 0.08;
        } else {
          flyDescend = bot.y() > ty + 0.05;
          flyAscend = bot.y() < ty - 0.35;
        }
        moveForward = aligned && horizDist > 0.25 ? 0.5f : 0.0f;
      }
      case FLY_LAND -> {
        wantFlying = false;
        flyDescend = !bot.onGround();
        moveForward = aligned && horizDist > 0.20 ? 0.40f : 0.0f;
      }
    }

    return new NavControlCommand(
        moveForward,
        0.0f,
        targetYaw,
        bot.pitch(),
        jump,
        sneak,
        sprint,
        false,
        0L,
        wantFlying,
        flyAscend,
        flyDescend,
        false,
        false,
        requestSpliceSuffix,
        spliceFromKey,
        cursor,
        reason);
  }

  public static float wrapDegrees(float deg) {
    float d = deg % 360.0f;
    if (d >= 180.0f) {
      d -= 360.0f;
    }
    if (d < -180.0f) {
      d += 360.0f;
    }
    return d;
  }

  private void resetAnchor(NavBotState bot) {
    anchorX = bot.x();
    anchorY = bot.y();
    anchorZ = bot.z();
    anchorInitialized = true;
  }

  private static boolean hasReachedNode(
      NavBotState bot, long nodeKey, MoveAction action, boolean isFinal, NavSnapshot snapshot) {
    int btx = NavPos.x(nodeKey);
    int bty = NavPos.y(nodeKey);
    int btz = NavPos.z(nodeKey);
    double tx = btx + 0.5;
    double ty = bty;
    if ((action == MoveAction.FLY_LAND || requiresStandableBelow(action))
        && snapshot != null
        && bty - 1 >= snapshot.minY()) {
      short belowEnc = snapshot.encodedCell(btx, bty - 1, btz);
      if (NavSnapshot.hasFlag(belowEnc, NavSnapshot.BIT_STANDABLE)) {
        double surfaceTop = NavSnapshot.decodeSurfaceTop(belowEnc);
        if (Double.isFinite(surfaceTop)) {
          ty = (bty - 1.0) + surfaceTop;
        }
      }
    }
    double tz = btz + 0.5;
    double horizDist = Math.hypot(bot.x() - tx, bot.z() - tz);
    double dy = Math.abs(bot.y() - ty);
    if (action == MoveAction.FLY_LAND) {
      double radius = isFinal ? 0.35 : FLIGHT_WAYPOINT_REACH_RADIUS;
      return horizDist <= radius && dy <= 0.20 && bot.onGround() && !bot.isFlying();
    }
    boolean isFly = action != null && action.isFlight();
    double radius =
        isFinal ? 0.32 : (isFly ? FLIGHT_WAYPOINT_REACH_RADIUS : WAYPOINT_REACH_RADIUS);
    double yTol = isFinal ? (isFly ? 0.18 : 0.50) : (isFly ? 0.75 : 0.65);
    return horizDist <= radius && dy <= yTol;
  }

  private static boolean canCollinearSkip(NavBotState bot, NavPath path, int idx) {
    MoveAction cur = path.actions()[idx];
    MoveAction next = path.actions()[idx + 1];
    if (!cur.isCollinearSkippable() || !next.isCollinearSkippable()) {
      return false;
    }
    if ((cur == MoveAction.FLY_HORIZ) != (next == MoveAction.FLY_HORIZ)) {
      return false;
    }
    long n1 = path.nodeKeys()[idx + 1];
    long n2 = path.nodeKeys()[idx + 2];
    if (NavPos.y(n1) != NavPos.y(n2) || Math.abs(bot.y() - NavPos.y(n1)) > 0.65) {
      return false;
    }

    double ax = bot.x();
    double az = bot.z();
    double px = NavPos.x(n1) + 0.5;
    double pz = NavPos.z(n1) + 0.5;
    double bx = NavPos.x(n2) + 0.5;
    double bz = NavPos.z(n2) + 0.5;

    double dx = bx - ax;
    double dz = bz - az;
    double lenSq = dx * dx + dz * dz;
    if (lenSq < 1e-6) {
      return false;
    }
    if (Math.hypot(px - ax, pz - az) > 1.5) {
      return false;
    }
    double t = ((px - ax) * dx + (pz - az) * dz) / lenSq;
    if (t <= 0.0 || t >= 1.0) {
      return false;
    }
    double lateral = Math.abs((px - ax) * dz - (pz - az) * dx) / Math.sqrt(lenSq);
    return lateral < COLLINEAR_LATERAL_MAX;
  }

  private static double segmentLateralDrift(NavBotState bot, long fromKey, long toKey) {
    double ax = NavPos.x(fromKey) + 0.5;
    double az = NavPos.z(fromKey) + 0.5;
    double bx = NavPos.x(toKey) + 0.5;
    double bz = NavPos.z(toKey) + 0.5;
    double dx = bx - ax;
    double dz = bz - az;
    double lenSq = dx * dx + dz * dz;
    if (lenSq < 1e-6) {
      return Math.hypot(bot.x() - ax, bot.z() - az);
    }
    double t = ((bot.x() - ax) * dx + (bot.z() - az) * dz) / lenSq;
    t = Math.max(0.0, Math.min(1.0, t));
    double projX = ax + t * dx;
    double projZ = az + t * dz;
    return Math.hypot(bot.x() - projX, bot.z() - projZ);
  }

  private static boolean isDoorStillClosed(NavSnapshot snap, int x, int y, int z) {
    if (snap.cellKind(x, y, z).isClosedPassage()) {
      return true;
    }
    return y + 1 <= snap.maxY() && snap.cellKind(x, y + 1, z).isClosedPassage();
  }

  public static boolean requiresStandableBelow(MoveAction action) {
    if (action == null) return false;
    return switch (action) {
      case WALK,
          SPRINT,
          DIAGONAL,
          STEP_UP_WALK,
          JUMP_ASCEND,
          DESCEND,
          FALL,
          PARKOUR_SHORT,
          PARKOUR_LONG,
          FLY_LAND ->
          true;
      default -> false;
    };
  }

  /**
   * Re-validates a planned edge against live world state using both endpoints: landing support
   * (including {@code FALL}), vertical fall/ascend column clearance, diagonal corners, and
   * parkour gap clearance/hazard checks.
   */
  public static boolean isStepSafe(
      NavSnapshot snap, NavContext ctx, long fromKey, long toKey, MoveAction action) {
    if (snap == null || action == null) {
      return false;
    }
    int fx = NavPos.x(fromKey);
    int fy = NavPos.y(fromKey);
    int fz = NavPos.z(fromKey);
    int nx = NavPos.x(toKey);
    int ny = NavPos.y(toKey);
    int nz = NavPos.z(toKey);
    int minY = ctx != null ? ctx.minY() : snap.minY();
    int maxY = ctx != null ? ctx.maxY() : snap.maxY();

    boolean allowPassage = action == MoveAction.OPEN_PASSAGE;
    if (!isStepCellClear(snap, nx, ny, nz, minY, maxY, allowPassage)
        || !isStepCellClear(snap, nx, ny + 1, nz, minY, maxY, allowPassage)) {
      return false;
    }
    if (action == MoveAction.WATER_FALL && !snap.cellKind(nx, ny, nz).isWater()) {
      return false;
    }

    if (requiresStandableBelow(action)) {
      if (ny - 1 < minY) {
        return false;
      }
      if (action == MoveAction.FALL
          && snap.cellKind(nx, ny, nz) == CellKind.WATER_FLOWING
          && (ctx == null || ctx.allowSwim())) {
        if (snap.cellKind(nx, ny - 1, nz).isHazardous()) {
          return false;
        }
      } else if (!NavMoveModel.isStandableFloor(snap, nx, ny - 1, nz)) {
        return false;
      }
    }

    if (nx != fx && nz != fz) {
      if (!isDiagonalCornerSafe(snap, nx, fy, fz, minY, maxY)
          || !isDiagonalCornerSafe(snap, fx, fy, nz, minY, maxY)) {
        return false;
      }
      if (ny > fy
          && (!isStepCellClear(snap, nx, fy + 2, fz, minY, maxY, false)
              || !isStepCellClear(snap, fx, fy + 2, nz, minY, maxY, false)
              || !isStepCellClear(snap, nx, ny + 1, nz, minY, maxY, false))) {
        return false;
      }
    }

    return switch (action) {
      case JUMP_ASCEND -> isStepCellClear(snap, fx, fy + 2, fz, minY, maxY, false);
      case DESCEND, FALL, WATER_FALL -> {
        int topY = Math.max(ny + 1, fy + 1);
        for (int cy = ny; cy <= topY; cy++) {
          if (!isStepCellClear(snap, nx, cy, nz, minY, maxY, false)) {
            yield false;
          }
        }
        yield true;
      }
      case PARKOUR_SHORT, PARKOUR_LONG -> {
        if (!isStepCellClear(snap, fx, fy + 2, fz, minY, maxY, false)
            || !isStepCellClear(snap, nx, ny + 2, nz, minY, maxY, false)) {
          yield false;
        }
        int dx = Integer.compare(nx, fx);
        int dz = Integer.compare(nz, fz);
        int steps = Math.max(Math.abs(nx - fx), Math.abs(nz - fz));
        for (int k = 1; k < steps; k++) {
          int gx = fx + dx * k;
          int gz = fz + dz * k;
          if (!isStepCellClear(snap, gx, fy, gz, minY, maxY, false)
              || !isStepCellClear(snap, gx, fy + 1, gz, minY, maxY, false)
              || !isStepCellClear(snap, gx, fy + 2, gz, minY, maxY, false)
              || hasHazardBelowColumn(snap, minY, gx, fy - 1, gz)) {
            yield false;
          }
        }
        yield true;
      }
      default -> true;
    };
  }

  private static boolean isStepCellClear(
      NavSnapshot snap, int x, int y, int z, int minY, int maxY, boolean allowClosedPassage) {
    if (y < minY || y > maxY || !snap.isWithinWorldBorder(x, z) || !snap.isPosLoaded(x, z)) {
      return false;
    }
    CellKind kind = snap.cellKind(x, y, z);
    if (kind.isHazardous() || kind.isSolid()) {
      return false;
    }
    return allowClosedPassage || !kind.isClosedPassage();
  }

  private static boolean isDiagonalCornerSafe(
      NavSnapshot snap, int cx, int fy, int cz, int minY, int maxY) {
    if (!isStepCellClear(snap, cx, fy, cz, minY, maxY, false)
        || !isStepCellClear(snap, cx, fy + 1, cz, minY, maxY, false)) {
      return false;
    }
    if (NavSnapshot.hasFlag(snap.encodedCell(cx, fy, cz), NavSnapshot.BIT_UNSAFE_BELOW)) {
      return false;
    }
    for (int dy = -2; dy <= 1; dy++) {
      int cy = fy + dy;
      if (cy >= minY && cy <= maxY && snap.cellKind(cx, cy, cz).isHazardous()) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasHazardBelowColumn(
      NavSnapshot snap, int minY, int x, int startY, int z) {
    int floorLimit = Math.max(minY, startY - 12);
    for (int cy = startY; cy >= floorLimit; cy--) {
      CellKind kind = snap.cellKind(x, cy, z);
      if (kind.isHazardous()) {
        return true;
      }
      if (kind.isSolid() || kind.isWater()) {
        return false;
      }
    }
    return false;
  }
}
