package dev.mibao.companion.neo.nav.core;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Clean-room A* path planner backed by a zero-GC {@link NavWorkspace}.
 *
 * <p>Supports multi-weight {@code bestSoFar} partial fallback ({@code WEIGHTS = {1.0, 1.5, 3.0}},
 * {@code MIN_PROGRESS_DIST_SQ = 25.0}), chunk-border truncation ({@link
 * PlanStatus#PARTIAL_CHUNK_BORDER}), soft/hard timeouts, cooperative cancellation, {@link
 * EdgeBlacklist} avoidance, and {@link NavGoal.AvoidGoal} edge cost multipliers.
 */
public final class NavPlanner {
  public static final int DEFAULT_MAX_NODES = 200_000;
  public static final int DEFAULT_MAX_BORDER_HITS = 4096;
  public static final long DEFAULT_PRIMARY_TIMEOUT_MS = 500L;
  public static final long DEFAULT_FAILURE_TIMEOUT_MS = 2000L;

  public record PlanConfig(
      long primaryTimeoutMs,
      long failureTimeoutMs,
      int maxNodes,
      int maxBorderHits,
      long currentTick) {

    public PlanConfig {
      if (primaryTimeoutMs < 0 || failureTimeoutMs < 0) {
        throw new IllegalArgumentException("timeouts must be >= 0");
      }
      if (maxNodes <= 0) {
        throw new IllegalArgumentException("maxNodes must be > 0");
      }
      if (maxBorderHits <= 0) {
        throw new IllegalArgumentException("maxBorderHits must be > 0");
      }
    }

    public static PlanConfig defaults(long currentTick) {
      return new PlanConfig(
          DEFAULT_PRIMARY_TIMEOUT_MS,
          DEFAULT_FAILURE_TIMEOUT_MS,
          DEFAULT_MAX_NODES,
          DEFAULT_MAX_BORDER_HITS,
          currentTick);
    }
  }

  private final NavWorkspace workspace;

  public NavPlanner() {
    this(new NavWorkspace());
  }

  public NavPlanner(NavWorkspace workspace) {
    this.workspace = Objects.requireNonNull(workspace, "workspace");
  }

  public NavPath plan(
      NavSnapshot snapshot,
      NavContext context,
      long startKey,
      NavGoal goal,
      EdgeBlacklist blacklist) {
    return plan(snapshot, context, startKey, goal, blacklist, PlanConfig.defaults(0L), () -> false);
  }

  public NavPath plan(
      NavSnapshot snapshot,
      NavContext context,
      long startKey,
      NavGoal goal,
      EdgeBlacklist blacklist,
      PlanConfig config,
      BooleanSupplier cancelled) {
    return plan(snapshot, context, startKey, goal, blacklist, config, cancelled, false);
  }

  public NavPath plan(
      NavSnapshot snapshot,
      NavContext context,
      long startKey,
      NavGoal goal,
      EdgeBlacklist blacklist,
      PlanConfig config,
      BooleanSupplier cancelled,
      boolean startFlying) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(goal, "goal");
    Objects.requireNonNull(config, "config");
    Objects.requireNonNull(cancelled, "cancelled");

    int sx = NavPos.x(startKey);
    int sy = NavPos.y(startKey);
    int sz = NavPos.z(startKey);

    if (!snapshot.isWithinWorldBorder(sx, sz)
        || !snapshot.isPosLoaded(sx, sz)
        || sy < context.minY()
        || sy + 1 > context.maxY()) {
      return NavPath.EMPTY_FAILED;
    }

    boolean startHasSupport =
        (sy - 1 >= context.minY() && NavMoveModel.isStandableFloor(snapshot, sx, sy - 1, sz))
            || NavSnapshot.decodeKind(snapshot.encodedCell(sx, sy, sz)).isWater()
            || (context.allowClimb()
                && NavSnapshot.decodeKind(snapshot.encodedCell(sx, sy, sz)).isClimbable());
    boolean startIsGrounded = !startFlying && startHasSupport;

    if (goal.isSatisfied(sx, sy, sz)
        && (!goal.requiresGrounded() || startIsGrounded || (!context.canFly() && !startFlying))) {
      return new NavPath(
          new long[] {startKey},
          new MoveAction[0],
          new double[0],
          0,
          PlanStatus.REACHED_GOAL);
    }

    byte startMode =
        (context.canFly() && (startFlying || !startHasSupport))
            ? NavWorkspace.MODE_FLYING
            : NavWorkspace.MODE_GROUND;

    double startH = goal.heuristic(sx, sy, sz, context.canFly());
    final double hWeight = selectHeuristicWeight(goal, context, startH);
    workspace.reset(startH);

    int startId = workspace.getOrCreateNode(startKey, startMode, startH);
    workspace.pushOrDecrease(startId, 0.0, hWeight * startH, -1, (byte) -1);

    EdgeBlacklist blacklistSnap =
        blacklist == null ? null : blacklist.snapshotCopy(config.currentTick());

    final long startNano = System.nanoTime();
    final long primaryTimeoutNs = config.primaryTimeoutMs() * 1_000_000L;
    final long failureTimeoutNs = config.failureTimeoutMs() * 1_000_000L;

    final int[] nodesExpanded = {0};
    final int[] borderHits = {0};
    final int[] currentExpansionId = {startId};

    final NavMoveModel.MoveSink sink =
        new NavMoveModel.MoveSink() {
          @Override
          public void accept(long toKey, MoveAction action, double baseCost) {
            int curId = currentExpansionId[0];
            long fromKey = workspace.nodeKey(curId);
            if (blacklistSnap != null
                && blacklistSnap.isBlocked(fromKey, toKey, config.currentTick())) {
              return;
            }

            int nx = NavPos.x(toKey);
            int ny = NavPos.y(toKey);
            int nz = NavPos.z(toKey);
            byte nextMode =
                (action.isFlight() && action != MoveAction.FLY_LAND)
                    ? NavWorkspace.MODE_FLYING
                    : NavWorkspace.MODE_GROUND;

            double mult = avoidMultiplier(goal, nx, ny, nz);
            double edgeCost = baseCost * mult;
            double tentativeG = workspace.g(curId) + edgeCost;

            int nextId = workspace.findNode(toKey, nextMode);
            if (nextId < 0) {
              double h = goal.heuristic(nx, ny, nz, context.canFly());
              nextId = workspace.getOrCreateNode(toKey, nextMode, h);
            } else if (workspace.isClosed(nextId)) {
              return;
            }

            if (tentativeG < workspace.g(nextId)) {
              double f = tentativeG + hWeight * workspace.h(nextId);
              workspace.pushOrDecrease(nextId, tentativeG, f, curId, (byte) action.ordinal());
              workspace.considerBestSoFar(nextId, startKey);
            }
          }

          @Override
          public void onChunkBorderHit(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
            borderHits[0]++;
            workspace.considerBorderNode(currentExpansionId[0], startId, startKey);
          }
        };

    while (!workspace.isOpenEmpty()) {
      if ((nodesExpanded[0] & 63) == 0) {
        if (cancelled.getAsBoolean()) {
          return new NavPath(
              new long[0], new MoveAction[0], new double[0], nodesExpanded[0], PlanStatus.CANCELLED);
        }
        long elapsedNs = System.nanoTime() - startNano;
        if (elapsedNs >= primaryTimeoutNs) {
          int bestId = workspace.pickBestProgressNode();
          if (bestId >= 0) {
            return workspace.reconstructPath(bestId, nodesExpanded[0], PlanStatus.PARTIAL_TIMEOUT);
          }
          if (elapsedNs >= failureTimeoutNs) {
            if (borderHits[0] > 0 && workspace.borderNodeId() >= 0 && workspace.borderNodeId() != startId) {
              return workspace.reconstructPath(
                  workspace.borderNodeId(), nodesExpanded[0], PlanStatus.PARTIAL_CHUNK_BORDER);
            }
            return new NavPath(
                new long[0], new MoveAction[0], new double[0], nodesExpanded[0], PlanStatus.FAILED);
          }
        }
      }

      if (nodesExpanded[0] >= config.maxNodes()) {
        int bestId = workspace.pickBestProgressNode();
        if (bestId >= 0) {
          return workspace.reconstructPath(bestId, nodesExpanded[0], PlanStatus.PARTIAL_TIMEOUT);
        }
        if (borderHits[0] > 0 && workspace.borderNodeId() >= 0 && workspace.borderNodeId() != startId) {
          return workspace.reconstructPath(
              workspace.borderNodeId(), nodesExpanded[0], PlanStatus.PARTIAL_CHUNK_BORDER);
        }
        return new NavPath(
            new long[0], new MoveAction[0], new double[0], nodesExpanded[0], PlanStatus.FAILED);
      }

      if (borderHits[0] >= config.maxBorderHits()) {
        if (workspace.borderNodeId() >= 0 && workspace.borderNodeId() != startId) {
          return workspace.reconstructPath(
              workspace.borderNodeId(), nodesExpanded[0], PlanStatus.PARTIAL_CHUNK_BORDER);
        }
        break;
      }

      int curId = workspace.popMin();
      if (workspace.isClosed(curId)) {
        continue;
      }
      workspace.markClosed(curId);

      long curKey = workspace.nodeKey(curId);
      int cx = NavPos.x(curKey);
      int cy = NavPos.y(curKey);
      int cz = NavPos.z(curKey);

      if (goal.isSatisfied(cx, cy, cz)
          && (!goal.requiresGrounded() || workspace.nodeMode(curId) == NavWorkspace.MODE_GROUND)) {
        return workspace.reconstructPath(curId, nodesExpanded[0], PlanStatus.REACHED_GOAL);
      }

      nodesExpanded[0]++;
      workspace.considerBestSoFar(curId, startKey);

      currentExpansionId[0] = curId;
      byte curMode = workspace.nodeMode(curId);
      byte ord = workspace.parentActionOrdinal(curId);
      MoveAction incoming = ord >= 0 ? MoveAction.fromOrdinal(ord & 0xFF) : null;
      NavMoveModel.expand(snapshot, context, cx, cy, cz, curMode, incoming, sink);
    }

    if (borderHits[0] > 0 && workspace.borderNodeId() >= 0 && workspace.borderNodeId() != startId) {
      return workspace.reconstructPath(
          workspace.borderNodeId(), nodesExpanded[0], PlanStatus.PARTIAL_CHUNK_BORDER);
    }

    return new NavPath(
        new long[0], new MoveAction[0], new double[0], nodesExpanded[0], PlanStatus.FAILED);
  }

  public static double selectHeuristicWeight(NavGoal goal, NavContext context, double startH) {
    if (goal instanceof NavGoal.AvoidGoal || goal instanceof NavGoal.CompositeGoal) {
      return 1.001;
    }
    if (context.canFly() && startH > 24.0) {
      return 1.08;
    }
    if (startH > 60.0) {
      return 1.08;
    }
    return 1.001;
  }

  private static double avoidMultiplier(NavGoal goal, int x, int y, int z) {
    if (goal instanceof NavGoal.AvoidGoal avoid) {
      return avoid.edgeMultiplier(x, y, z);
    }
    if (goal instanceof NavGoal.CompositeGoal composite) {
      return composite.edgeMultiplier(x, y, z);
    }
    return 1.0;
  }
}
