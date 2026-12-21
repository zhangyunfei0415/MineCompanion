package dev.mibao.companion.neo.nav.core;

import java.util.List;
import java.util.Objects;

/**
 * Navigation goal definitions with exact satisfaction tests and admissible, consistent heuristics.
 */
public sealed interface NavGoal
    permits NavGoal.ExactBlock,
        NavGoal.GroundedExactBlock,
        NavGoal.NearBlock,
        NavGoal.GroundedNearBlock,
        NavGoal.InteractStand,
        NavGoal.XZTarget,
        NavGoal.YLevel,
        NavGoal.CompositeGoal,
        NavGoal.AvoidGoal {

  double SPRINT_ONE = 20.0 / 5.612;
  double MIN_ASCEND_Y_COST = 1.0;
  double MIN_DESCEND_Y_COST = 0.25;
  double MIN_FLY_ASCEND_Y_COST = 2.3;
  double MIN_FLY_DESCEND_Y_COST = 2.0;

  boolean isSatisfied(int x, int y, int z);

  default boolean requiresGrounded() {
    return false;
  }

  double heuristic(int x, int y, int z);

  default double heuristic(int x, int y, int z, boolean canFly) {
    double h = heuristic(x, y, z);
    if (!canFly) {
      return h;
    }
    return h * (NavMoveModel.FLY_HORIZ_COST / SPRINT_ONE);
  }

  static double horizUnit(boolean canFly) {
    return canFly ? NavMoveModel.FLY_HORIZ_COST : SPRINT_ONE;
  }

  static double yHeuristic(int currentY, int targetY) {
    if (currentY < targetY) {
      return (targetY - currentY) * MIN_ASCEND_Y_COST;
    }
    if (currentY > targetY) {
      return (currentY - targetY) * MIN_DESCEND_Y_COST;
    }
    return 0.0;
  }

  static double yHeuristic(int currentY, int targetY, boolean canFly) {
    if (!canFly) {
      return yHeuristic(currentY, targetY);
    }
    if (currentY < targetY) {
      return (targetY - currentY) * MIN_FLY_ASCEND_Y_COST;
    }
    if (currentY > targetY) {
      return (currentY - targetY) * MIN_FLY_DESCEND_Y_COST;
    }
    return 0.0;
  }

  static double yBandHeuristic(int currentY, int minTargetY, int maxTargetY, boolean canFly) {
    if (currentY < minTargetY) {
      return yHeuristic(currentY, minTargetY, canFly);
    }
    if (currentY > maxTargetY) {
      return yHeuristic(currentY, maxTargetY, canFly);
    }
    return 0.0;
  }

  record ExactBlock(int x, int y, int z) implements NavGoal {
    @Override
    public boolean isSatisfied(int px, int py, int pz) {
      return px == x && py == y && pz == z;
    }

    @Override
    public double heuristic(int px, int py, int pz) {
      return heuristic(px, py, pz, false);
    }

    @Override
    public double heuristic(int px, int py, int pz, boolean canFly) {
      return horizUnit(canFly) * NavPos.octileXZ(px - x, pz - z) + yHeuristic(py, y, canFly);
    }
  }

  record GroundedExactBlock(int x, int y, int z) implements NavGoal {
    @Override
    public boolean requiresGrounded() {
      return true;
    }

    @Override
    public boolean isSatisfied(int px, int py, int pz) {
      return px == x && py == y && pz == z;
    }

    @Override
    public double heuristic(int px, int py, int pz) {
      return heuristic(px, py, pz, false);
    }

    @Override
    public double heuristic(int px, int py, int pz, boolean canFly) {
      return horizUnit(canFly) * NavPos.octileXZ(px - x, pz - z) + yHeuristic(py, y, canFly);
    }
  }

  record NearBlock(int x, int y, int z, int radiusXZ, int radiusY) implements NavGoal {
    public NearBlock(int x, int y, int z, int radius) {
      this(x, y, z, radius, radius);
    }

    public NearBlock {
      if (radiusXZ < 0 || radiusY < 0) {
        throw new IllegalArgumentException("radius must be >= 0");
      }
    }

    public int radius() {
      return radiusXZ;
    }

    @Override
    public boolean isSatisfied(int px, int py, int pz) {
      long dx = (long) px - x;
      long dz = (long) pz - z;
      long dy = Math.abs((long) py - y);
      return dx * dx + dz * dz <= (long) radiusXZ * radiusXZ && dy <= radiusY;
    }

    @Override
    public double heuristic(int px, int py, int pz) {
      return heuristic(px, py, pz, false);
    }

    @Override
    public double heuristic(int px, int py, int pz, boolean canFly) {
      int dx = Math.max(0, Math.abs(px - x) - radiusXZ);
      int dz = Math.max(0, Math.abs(pz - z) - radiusXZ);
      double hXZ = horizUnit(canFly) * NavPos.octileXZ(dx, dz);
      double hY = yBandHeuristic(py, y - radiusY, y + radiusY, canFly);
      return hXZ + hY;
    }
  }

  record GroundedNearBlock(int x, int y, int z, int radiusXZ, int radiusY) implements NavGoal {
    public GroundedNearBlock(int x, int y, int z, int radius) {
      this(x, y, z, radius, radius);
    }

    public GroundedNearBlock {
      if (radiusXZ < 0 || radiusY < 0) {
        throw new IllegalArgumentException("radius must be >= 0");
      }
    }

    public int radius() {
      return radiusXZ;
    }

    @Override
    public boolean requiresGrounded() {
      return true;
    }

    @Override
    public boolean isSatisfied(int px, int py, int pz) {
      long dx = (long) px - x;
      long dz = (long) pz - z;
      long dy = Math.abs((long) py - y);
      return dx * dx + dz * dz <= (long) radiusXZ * radiusXZ && dy <= radiusY;
    }

    @Override
    public double heuristic(int px, int py, int pz) {
      return heuristic(px, py, pz, false);
    }

    @Override
    public double heuristic(int px, int py, int pz, boolean canFly) {
      int dx = Math.max(0, Math.abs(px - x) - radiusXZ);
      int dz = Math.max(0, Math.abs(pz - z) - radiusXZ);
      double hXZ = horizUnit(canFly) * NavPos.octileXZ(dx, dz);
      double hY = yBandHeuristic(py, y - radiusY, y + radiusY, canFly);
      return hXZ + hY;
    }
  }

  record InteractStand(
      int targetX, int targetY, int targetZ, double reach, List<StandCandidate> candidates)
      implements NavGoal {

    public record StandCandidate(int x, int y, int z, double eyeDistance) {}

    public InteractStand {
      if (reach <= 0.0) {
        throw new IllegalArgumentException("reach must be > 0");
      }
      candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }

    @Override
    public boolean isSatisfied(int px, int py, int pz) {
      if (!candidates.isEmpty()) {
        for (StandCandidate c : candidates) {
          if (c.x() == px && c.y() == py && c.z() == pz && c.eyeDistance() <= reach) {
            return true;
          }
        }
        return false;
      }
      double dx = (px + 0.5) - (targetX + 0.5);
      double dy = (py + 1.62) - (targetY + 0.5);
      double dz = (pz + 0.5) - (targetZ + 0.5);
      return dx * dx + dy * dy + dz * dz <= reach * reach;
    }

    @Override
    public double heuristic(int px, int py, int pz) {
      return heuristic(px, py, pz, false);
    }

    @Override
    public double heuristic(int px, int py, int pz, boolean canFly) {
      if (!candidates.isEmpty()) {
        double best = Double.POSITIVE_INFINITY;
        for (StandCandidate c : candidates) {
          if (c.eyeDistance() <= reach) {
            double h =
                horizUnit(canFly) * NavPos.octileXZ(px - c.x(), pz - c.z())
                    + yHeuristic(py, c.y(), canFly);
            if (h < best) {
              best = h;
            }
          }
        }
        if (Double.isFinite(best)) {
          return best;
        }
        for (StandCandidate c : candidates) {
          double h =
              horizUnit(canFly) * NavPos.octileXZ(px - c.x(), pz - c.z())
                  + yHeuristic(py, c.y(), canFly);
          if (h < best) {
            best = h;
          }
        }
        return best;
      }
      int r = (int) Math.ceil(reach);
      int dx = Math.max(0, Math.abs(px - targetX) - r);
      int dz = Math.max(0, Math.abs(pz - targetZ) - r);
      double hXZ = horizUnit(canFly) * NavPos.octileXZ(dx, dz);
      double hY = yBandHeuristic(py, targetY - r, targetY + r, canFly);
      return hXZ + hY;
    }
  }

  record XZTarget(int x, int z) implements NavGoal {
    @Override
    public boolean isSatisfied(int px, int py, int pz) {
      return px == x && pz == z;
    }

    @Override
    public double heuristic(int px, int py, int pz) {
      return SPRINT_ONE * NavPos.octileXZ(px - x, pz - z);
    }
  }

  record YLevel(int y) implements NavGoal {
    @Override
    public boolean isSatisfied(int px, int py, int pz) {
      return py == y;
    }

    @Override
    public double heuristic(int px, int py, int pz) {
      return yHeuristic(py, y, false);
    }

    @Override
    public double heuristic(int px, int py, int pz, boolean canFly) {
      return yHeuristic(py, y, canFly);
    }
  }

  record CompositeGoal(List<NavGoal> children) implements NavGoal {
    public CompositeGoal {
      Objects.requireNonNull(children, "children");
      if (children.isEmpty()) {
        throw new IllegalArgumentException("CompositeGoal requires at least one child");
      }
      children = List.copyOf(children);
    }

    private boolean hasTargetChild() {
      for (NavGoal child : children) {
        if (!(child instanceof AvoidGoal)) {
          return true;
        }
      }
      return false;
    }

    @Override
    public boolean isSatisfied(int px, int py, int pz) {
      boolean hasTarget = hasTargetChild();
      if (hasTarget) {
        for (NavGoal child : children) {
          if (!(child instanceof AvoidGoal) && child.isSatisfied(px, py, pz)) {
            return true;
          }
        }
        return false;
      }
      for (NavGoal child : children) {
        if (!child.isSatisfied(px, py, pz)) {
          return false;
        }
      }
      return true;
    }

    @Override
    public double heuristic(int px, int py, int pz) {
      return heuristic(px, py, pz, false);
    }

    @Override
    public double heuristic(int px, int py, int pz, boolean canFly) {
      boolean hasTarget = hasTargetChild();
      if (hasTarget) {
        double best = Double.POSITIVE_INFINITY;
        for (NavGoal child : children) {
          if (!(child instanceof AvoidGoal)) {
            double h = child.heuristic(px, py, pz, canFly);
            if (h < best) {
              best = h;
            }
          }
        }
        return best;
      }
      double worst = 0.0;
      for (NavGoal child : children) {
        double h = child.heuristic(px, py, pz, canFly);
        if (h > worst) {
          worst = h;
        }
      }
      return worst;
    }

    public double edgeMultiplier(int x, int y, int z) {
      double mult = 1.0;
      for (NavGoal child : children) {
        if (child instanceof AvoidGoal avoid) {
          mult = Math.max(mult, avoid.edgeMultiplier(x, y, z));
        } else if (child instanceof CompositeGoal nested) {
          mult = Math.max(mult, nested.edgeMultiplier(x, y, z));
        }
      }
      return mult;
    }
  }

  record AvoidGoal(List<AvoidZone> zones, double safeDistance, double penaltyWeight)
      implements NavGoal {

    public record AvoidZone(int x, int y, int z, double radius, double costMultiplier) {
      public AvoidZone {
        if (radius < 0.0) {
          throw new IllegalArgumentException("radius must be >= 0");
        }
        if (costMultiplier < 1.0) {
          throw new IllegalArgumentException("costMultiplier must be >= 1.0");
        }
      }
    }

    public AvoidGoal {
      if (safeDistance < 0.0) {
        throw new IllegalArgumentException("safeDistance must be >= 0");
      }
      if (penaltyWeight < 0.0) {
        throw new IllegalArgumentException("penaltyWeight must be >= 0");
      }
      zones = zones == null ? List.of() : List.copyOf(zones);
    }

    @Override
    public boolean isSatisfied(int px, int py, int pz) {
      for (AvoidZone zone : zones) {
        double req = Math.max(zone.radius(), safeDistance);
        double dist = Math.sqrt(NavPos.distanceSq(px, py, pz, zone.x(), zone.y(), zone.z()));
        if (dist < req) {
          return false;
        }
      }
      return true;
    }

    @Override
    public double heuristic(int px, int py, int pz) {
      double maxNeed = 0.0;
      for (AvoidZone zone : zones) {
        double req = Math.max(zone.radius(), safeDistance);
        double dist = Math.sqrt(NavPos.distanceSq(px, py, pz, zone.x(), zone.y(), zone.z()));
        if (dist < req) {
          double need = (req - dist) * MIN_DESCEND_Y_COST;
          if (need > maxNeed) {
            maxNeed = need;
          }
        }
      }
      return maxNeed;
    }

    public double edgeMultiplier(int x, int y, int z) {
      double mult = 1.0;
      double weight = penaltyWeight > 0.0 ? penaltyWeight : 1.0;
      for (AvoidZone zone : zones) {
        double dist = Math.sqrt(NavPos.distanceSq(x, y, z, zone.x(), zone.y(), zone.z()));
        double inner = zone.radius();
        double outer = Math.max(inner, safeDistance);
        double peak = Math.max(1.0, zone.costMultiplier() * weight);
        if (dist <= inner) {
          mult = Math.max(mult, peak);
        } else if (dist < outer && outer > inner) {
          double t = 1.0 - (dist - inner) / (outer - inner);
          double ramped = 1.0 + (peak - 1.0) * t;
          mult = Math.max(mult, ramped);
        }
      }
      return mult;
    }
  }
}
