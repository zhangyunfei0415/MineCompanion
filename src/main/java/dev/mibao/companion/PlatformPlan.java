package dev.mibao.companion;

import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.function.ToDoubleBiFunction;

/** Pure bounded horizontal geometry. No world writes or optimistic walkable cells. */
public final class PlatformPlan {
  public record Cell(int x, int z) {
    public Cell offset(int x, int z) {
      return new Cell(this.x + x, this.z + z);
    }

    public List<Cell> neighbors() {
      return List.of(offset(1, 0), offset(-1, 0), offset(0, 1), offset(0, -1));
    }
  }

  public record Area(int x, int y, int z, int width, int depth) {
    public List<Cell> cells() {
      var out = new ArrayList<Cell>();
      for (int row = 0; row < depth; row++)
        for (int col = 0; col < width; col++)
          out.add(new Cell(x + (row % 2 == 0 ? col : width - 1 - col), z + row));
      return out;
    }
  }

  public static Area rectangle(int x, int y, int z, int width, int depth) {
    if (width < 1 || width > 32 || depth < 1 || depth > 32)
      throw new IllegalArgumentException("[BUILD_BOUNDS] 平台每边1..32格，单批最多1024格");
    return new Area(x, y, z, width, depth);
  }

  public static Area bridge(int x, int y, int z, String direction, int length, int width) {
    if (length < 1 || length > 64 || width < 1 || width > 5)
      throw new IllegalArgumentException("[BUILD_BOUNDS] 桥长1..64格、宽1..5格");
    int dx = 0, dz = 0;
    switch (direction) {
      case "north" -> dz = -1;
      case "south" -> dz = 1;
      case "east" -> dx = 1;
      case "west" -> dx = -1;
      default ->
          throw new IllegalArgumentException("[ARGUMENT_INVALID] direction为north/south/east/west");
    }
    int sx = -dz, sz = dx, lo = -(width / 2), hi = lo + width - 1;
    int a = x + sx * lo, b = x + dx * (length - 1) + sx * hi;
    int c = z + sz * lo, d = z + dz * (length - 1) + sz * hi;
    return new Area(Math.min(a, b), y, Math.min(c, d), Math.abs(a - b) + 1, Math.abs(c - d) + 1);
  }

  public static Map<Cell, Cell> reachable(Cell start, Predicate<Cell> allowed, int budget) {
    var parents = new LinkedHashMap<Cell, Cell>();
    var queue = new ArrayDeque<Cell>();
    if (!allowed.test(start)) return parents;
    parents.put(start, start);
    queue.add(start);
    while (!queue.isEmpty() && parents.size() < budget) {
      var current = queue.removeFirst();
      for (var next : current.neighbors()) {
        if (parents.size() >= budget) break;
        if (!parents.containsKey(next) && allowed.test(next)) {
          parents.put(next, current);
          queue.addLast(next);
        }
      }
    }
    return parents;
  }

  public static List<Cell> path(Map<Cell, Cell> parents, Cell end) {
    if (!parents.containsKey(end)) return List.of();
    var out = new ArrayList<Cell>();
    var at = end;
    for (int i = 0; i <= parents.size(); i++) {
      out.add(at);
      var previous = parents.get(at);
      if (previous.equals(at)) {
        Collections.reverse(out);
        return out;
      }
      at = previous;
    }
    throw new IllegalArgumentException("[BUILD_PATH] 路径父链异常");
  }

  public record Stance(double x, double z, boolean edgeLean) {}

  /** Ordered candidate stances: interior anchor positions first, then bounded sneak edge-leans. */
  public static List<Stance> candidateStances(Cell target, Cell anchor) {
    int dx = target.x() - anchor.x();
    int dz = target.z() - anchor.z();
    return List.of(
        new Stance(anchor.x() + 0.5, anchor.z() + 0.5, false),
        new Stance(anchor.x() + 0.5 + dx * 0.24, anchor.z() + 0.5 + dz * 0.24, false),
        new Stance(anchor.x() + 0.5 + dx * 0.56, anchor.z() + 0.5 + dz * 0.56, true),
        new Stance(anchor.x() + 0.5 + dx * 0.60, anchor.z() + 0.5 + dz * 0.60, true),
        new Stance(anchor.x() + 0.5 + dx * 0.63, anchor.z() + 0.5 + dz * 0.63, true));
  }

  public enum StepKind {
    FLAT,
    STEP_DOWN_HALF,
    STEP_UP_HALF,
    BLOCKED
  }

  public record StepTransition(Cell from, Cell to, double fromY, double toY, StepKind kind) {}

  public record FootprintEval(
      double samePlaneArea,
      double corridorArea,
      boolean centerSolid,
      double maxSurfaceY,
      boolean onAllowedStepDown) {}

  public static StepTransition classifyStep(
      Cell from,
      Cell to,
      boolean fromSolid,
      boolean toSolid,
      double fromY,
      double toY,
      double maxUpStep,
      boolean corridorClear) {
    int dist = Math.abs(from.x() - to.x()) + Math.abs(from.z() - to.z());
    if (dist != 1 || !fromSolid || !toSolid || !corridorClear) {
      return new StepTransition(from, to, fromY, toY, StepKind.BLOCKED);
    }
    double dy = toY - fromY;
    if (Math.abs(dy) <= 0.05) {
      return new StepTransition(from, to, fromY, toY, StepKind.FLAT);
    }
    if (dy <= -0.45 && dy >= -0.55) {
      return new StepTransition(from, to, fromY, toY, StepKind.STEP_DOWN_HALF);
    }
    if (dy >= 0.45 && dy <= Math.max(0.55, maxUpStep + 1e-4)) {
      return new StepTransition(from, to, fromY, toY, StepKind.STEP_UP_HALF);
    }
    return new StepTransition(from, to, fromY, toY, StepKind.BLOCKED);
  }

  public static boolean inStepDownCorridor(double x, double z, StepTransition trans) {
    if (trans == null || trans.kind() != StepKind.STEP_DOWN_HALF) return false;
    int dx = trans.to().x() - trans.from().x();
    int dz = trans.to().z() - trans.from().z();
    double fx = trans.from().x() + 0.5;
    double fz = trans.from().z() + 0.5;
    double along = (x - fx) * dx + (z - fz) * dz;
    double lateral = Math.abs((x - fx) * (-dz) + (z - fz) * dx);
    return along >= -0.25 && along <= 1.25 && lateral <= 0.30;
  }

  public static FootprintEval evaluateFootprint(
      double x,
      double z,
      double halfWidth,
      double refSurfaceY,
      StepTransition activeTransition,
      Predicate<Cell> isSolid,
      java.util.function.ToDoubleFunction<Cell> surfaceY) {
    double samePlane = 0.0;
    double corridor = 0.0;
    double maxY = Double.NEGATIVE_INFINITY;
    boolean aligned = inStepDownCorridor(x, z, activeTransition);
    Cell center = new Cell((int) Math.floor(x), (int) Math.floor(z));
    boolean centerSolid = false;
    for (int bx = (int) Math.floor(x - halfWidth); bx <= (int) Math.floor(x + halfWidth); bx++) {
      for (int bz = (int) Math.floor(z - halfWidth); bz <= (int) Math.floor(z + halfWidth); bz++) {
        Cell c = new Cell(bx, bz);
        if (!isSolid.test(c)) continue;
        double sy = surfaceY.applyAsDouble(c);
        double ov = overlap(x, z, halfWidth, c);
        if (ov > 0.0) {
          if (sy > maxY) maxY = sy;
          if (Math.abs(sy - refSurfaceY) <= 0.05) {
            samePlane += ov;
            if (c.equals(center)) centerSolid = true;
          }
          if (aligned && (c.equals(activeTransition.from()) || c.equals(activeTransition.to()))) {
            corridor += ov;
            if (c.equals(center)) centerSolid = true;
          }
        }
      }
    }
    return new FootprintEval(samePlane, corridor, centerSolid, maxY, aligned && corridor > 0.0);
  }

  public static double groundDrag(double blockFriction) {
    if (!Double.isFinite(blockFriction) || blockFriction <= 0.0) return 0.546;
    return Math.max(0.01, Math.min(0.99, blockFriction * 0.91));
  }

  public static double groundAccel(
      double baseMovementSpeed, double blockFriction, double sneakScale) {
    if (!Double.isFinite(baseMovementSpeed)
        || !Double.isFinite(blockFriction)
        || !Double.isFinite(sneakScale)
        || baseMovementSpeed <= 0.0
        || blockFriction <= 0.0
        || sneakScale <= 0.0) {
      return 0.0;
    }
    double clampedSneak = Math.min(1.0, sneakScale);
    double f3 = blockFriction * blockFriction * blockFriction;
    return baseMovementSpeed * (0.21600002 / f3) * clampedSneak * 0.98;
  }

  public static double coastDistance(double v, double drag) {
    if (!Double.isFinite(v) || !Double.isFinite(drag)) return 0.0;
    double d = Math.max(0.0, Math.min(0.99, drag));
    double vel = v;
    double dist = 0.0;
    for (int i = 0; i < 80; i++) {
      if (Math.abs(vel) < 0.003) break;
      dist += vel;
      vel *= d;
    }
    return dist;
  }

  public static double predictNextAndCoast(double v, double accel, double drag) {
    double v0 = Math.abs(v) < 0.003 ? 0.0 : v;
    double v1 = v0 + accel;
    return v1 + coastDistance(v1 * Math.max(0.0, Math.min(0.99, drag)), drag);
  }

  public static double minAreaAlongSegment(
      double x0,
      double z0,
      double x1,
      double z1,
      double halfWidth,
      double refSurfaceY,
      StepTransition activeTransition,
      Predicate<Cell> isSolid,
      java.util.function.ToDoubleFunction<Cell> surfaceY) {
    List<Double> ts = new ArrayList<>();
    ts.add(0.0);
    ts.add(1.0);
    double dx = x1 - x0;
    double dz = z1 - z0;
    addBoundaryCrossings(ts, x0 - halfWidth, dx);
    addBoundaryCrossings(ts, x0 + halfWidth, dx);
    addBoundaryCrossings(ts, z0 - halfWidth, dz);
    addBoundaryCrossings(ts, z0 + halfWidth, dz);
    Collections.sort(ts);
    double minArea = Double.POSITIVE_INFINITY;
    for (int i = 0; i < ts.size(); i++) {
      double t = ts.get(i);
      double area =
          sampleAreaAt(x0 + dx * t, z0 + dz * t, halfWidth, refSurfaceY, activeTransition, isSolid, surfaceY);
      if (area < minArea) minArea = area;
      if (i + 1 < ts.size() && ts.get(i + 1) - t > 1e-6) {
        double mid = (t + ts.get(i + 1)) * 0.5;
        double midArea =
            sampleAreaAt(
                x0 + dx * mid, z0 + dz * mid, halfWidth, refSurfaceY, activeTransition, isSolid, surfaceY);
        if (midArea < minArea) minArea = midArea;
      }
    }
    return Double.isFinite(minArea) ? minArea : 0.0;
  }

  private static void addBoundaryCrossings(List<Double> ts, double start, double delta) {
    if (Math.abs(delta) < 1e-9) return;
    double end = start + delta;
    int lo = (int) Math.floor(Math.min(start, end)) - 1;
    int hi = (int) Math.ceil(Math.max(start, end)) + 1;
    for (int b = lo; b <= hi; b++) {
      double t = (b - start) / delta;
      if (t > 1e-6 && t < 1.0 - 1e-6) ts.add(t);
    }
  }

  private static double sampleAreaAt(
      double x,
      double z,
      double halfWidth,
      double refSurfaceY,
      StepTransition activeTransition,
      Predicate<Cell> isSolid,
      java.util.function.ToDoubleFunction<Cell> surfaceY) {
    var eval = evaluateFootprint(x, z, halfWidth, refSurfaceY, activeTransition, isSolid, surfaceY);
    return eval.onAllowedStepDown() ? eval.corridorArea() : eval.samePlaneArea();
  }

  public static double signedFaceOutwardDistance(
      double eyeX,
      double eyeY,
      double eyeZ,
      int bx,
      int by,
      int bz,
      String face,
      double minX,
      double minY,
      double minZ,
      double maxX,
      double maxY,
      double maxZ) {
    if (face == null) return -1.0;
    return switch (face.strip().toLowerCase(Locale.ROOT)) {
      case "east" -> eyeX - (bx + maxX);
      case "west" -> (bx + minX) - eyeX;
      case "south" -> eyeZ - (bz + maxZ);
      case "north" -> (bz + minZ) - eyeZ;
      case "up", "top" -> eyeY - (by + maxY);
      case "down" -> (by + minY) - eyeY;
      default -> -1.0;
    };
  }

  public static boolean hasClickMargin(boolean pureOutwardEdgeLean, double signedOutwardDist) {
    return !pureOutwardEdgeLean || signedOutwardDist >= 0.04;
  }

  public static boolean canSafeSinglePulseReach(
      double currentSignedDist,
      double vAlong,
      double accel,
      double drag,
      double currentX,
      double currentZ,
      double dirX,
      double dirZ,
      double halfWidth,
      double refY,
      double minPushArea,
      Predicate<Cell> isSolid,
      java.util.function.ToDoubleFunction<Cell> surfaceY) {
    if (accel <= 0.0) return false;
    double len = Math.hypot(dirX, dirZ);
    if (len < 1e-6) return false;
    double ux = dirX / len;
    double uz = dirZ / len;
    double disp = predictNextAndCoast(vAlong, accel, drag);
    double endDist = currentSignedDist + disp;
    if (endDist < 0.04) return false;
    double minArea =
        minAreaAlongSegment(
            currentX,
            currentZ,
            currentX + ux * disp,
            currentZ + uz * disp,
            halfWidth,
            refY,
            null,
            isSolid,
            surfaceY);
    return minArea >= minPushArea;
  }

  public static List<Cell> verifiedRetreatPath(
      Cell start, Cell goal, Predicate<Cell> confirmedSolid, int maxSteps) {
    if (goal != null && confirmedSolid.test(goal)) {
      var direct = cardinalPath(start, goal, confirmedSolid, maxSteps);
      if (!direct.isEmpty()) return direct;
    }
    var parents = new LinkedHashMap<Cell, Cell>();
    var queue = new ArrayDeque<Cell>();
    if (confirmedSolid.test(start)) {
      parents.put(start, start);
      queue.add(start);
    } else {
      Cell best = null;
      double bestD = Double.MAX_VALUE;
      for (int dx = -1; dx <= 1; dx++) {
        for (int dz = -1; dz <= 1; dz++) {
          if (Math.abs(dx) + Math.abs(dz) == 0 || Math.abs(dx) + Math.abs(dz) > 1) continue;
          Cell c = start.offset(dx, dz);
          if (confirmedSolid.test(c)) {
            double d = dx * dx + dz * dz;
            if (d < bestD) {
              bestD = d;
              best = c;
            }
          }
        }
      }
      return best == null ? List.of() : List.of(best);
    }
    while (!queue.isEmpty() && parents.size() < Math.max(4, maxSteps * 4)) {
      Cell cur = queue.removeFirst();
      if (goal != null && cur.equals(goal)) return path(parents, cur);
      for (Cell nb : cur.neighbors()) {
        if (!parents.containsKey(nb) && confirmedSolid.test(nb)) {
          parents.put(nb, cur);
          queue.addLast(nb);
        }
      }
    }
    return List.of(start);
  }

  private static List<Cell> cardinalPath(
      Cell start, Cell goal, Predicate<Cell> allowed, int maxSteps) {
    if (start.equals(goal) && allowed.test(goal)) return List.of(goal);
    if (!allowed.test(start) && Math.abs(start.x() - goal.x()) + Math.abs(start.z() - goal.z()) == 1) {
      return List.of(goal);
    }
    var tree = walkTree(start, allowed, Math.max(16, maxSteps * 8));
    return tree.contains(goal) ? tree.path(goal) : List.of();
  }

  /** Vertical click coordinate on a neighbor side face for placing a slab half, or -1 if incompatible. */
  public static double slabSideV(
      boolean anchorIsBottomSlab, boolean anchorIsTopSlab, boolean targetIsBottom) {
    if (targetIsBottom) {
      return anchorIsBottomSlab ? 0.5 : (anchorIsTopSlab ? -1.0 : 0.25);
    }
    return anchorIsTopSlab ? 0.5 : (anchorIsBottomSlab ? -1.0 : 0.75);
  }

  public static boolean isSafelyInsideCell(double x, double z, Cell cell) {
    return x >= cell.x() + 0.22
        && x <= cell.x() + 0.78
        && z >= cell.z() + 0.22
        && z <= cell.z() + 0.78;
  }

  public static boolean requiresSafeRetreat(
      double x, double z, double halfWidth, Predicate<Cell> isSolid) {
    Cell center = new Cell((int) Math.floor(x), (int) Math.floor(z));
    if (!isSolid.test(center)) return true;
    double coverage = 0.0;
    for (int bx = (int) Math.floor(x - halfWidth); bx <= (int) Math.floor(x + halfWidth); bx++) {
      for (int bz = (int) Math.floor(z - halfWidth); bz <= (int) Math.floor(z + halfWidth); bz++) {
        Cell c = new Cell(bx, bz);
        if (isSolid.test(c)) coverage += overlap(x, z, halfWidth, c);
      }
    }
    return coverage < 0.22;
  }

  public static double overlap(double x, double z, double half, Cell cell) {
    return Math.max(0, Math.min(x + half, cell.x + 1) - Math.max(x - half, cell.x))
        * Math.max(0, Math.min(z + half, cell.z + 1) - Math.max(z - half, cell.z));
  }

  @FunctionalInterface
  public interface Floor {
    boolean walkable(Cell cell);
  }

  public record Layout(Area area, List<Cell> cells) {
    public static Layout of(Area area) {
      return new Layout(area, List.copyOf(new LinkedHashSet<>(area.cells())));
    }
  }

  public record WalkTree(Cell start, Map<Cell, Cell> parents, Map<Cell, Integer> depths) {
    public boolean contains(Cell cell) {
      return parents.containsKey(cell);
    }

    public int distance(Cell cell) {
      return depths.getOrDefault(cell, -1);
    }

    public List<Cell> path(Cell end) {
      return PlatformPlan.path(parents, end);
    }
  }

  public record Placement(
      Cell target, Cell anchor, int supportNeighbors, int routeSteps, double cost) {}

  private record TargetAnchor(Cell target, Cell anchor) {}

  /** Single-BFS reachability tree recording both parent pointers and exact hop distances. */
  public static WalkTree walkTree(Cell start, Predicate<Cell> allowed, int budget) {
    var parents = new LinkedHashMap<Cell, Cell>();
    var depths = new LinkedHashMap<Cell, Integer>();
    var queue = new ArrayDeque<Cell>();
    if (budget > 0 && allowed.test(start)) {
      parents.put(start, start);
      depths.put(start, 0);
      queue.add(start);
      while (!queue.isEmpty() && parents.size() < budget) {
        var current = queue.removeFirst();
        int nextDepth = depths.get(current) + 1;
        for (var next : current.neighbors()) {
          if (parents.size() >= budget) break;
          if (!parents.containsKey(next) && allowed.test(next)) {
            parents.put(next, current);
            depths.put(next, nextDepth);
            queue.addLast(next);
          }
        }
      }
    }
    return new WalkTree(
        start, Collections.unmodifiableMap(parents), Collections.unmodifiableMap(depths));
  }

  /**
   * Chooses the best next placement using single-BFS depth lookup, support-first ordering (cells
   * with more existing walkable neighbors before dead-end cantilevers), and {@code (target, anchor)}
   * deduplication.
   */
  public static Optional<Placement> nextPlacement(
      Layout layout,
      WalkTree tree,
      Floor floor,
      Predicate<Cell> openAir,
      BiPredicate<Cell, Cell> validStance,
      ToDoubleBiFunction<Cell, Cell> tieCost) {
    Placement best = null;
    for (var target : layout.cells()) {
      if (!openAir.test(target)) continue;
      Cell n0 = target.offset(1, 0), n1 = target.offset(-1, 0), n2 = target.offset(0, 1), n3 = target.offset(0, -1);
      boolean w0 = floor.walkable(n0), w1 = floor.walkable(n1), w2 = floor.walkable(n2), w3 = floor.walkable(n3);
      int supportNeighbors = (w0 ? 1 : 0) + (w1 ? 1 : 0) + (w2 ? 1 : 0) + (w3 ? 1 : 0);
      if (supportNeighbors == 0) continue;

      for (int k = 0; k < 4; k++) {
        boolean walkableAnchor = switch (k) { case 0 -> w0; case 1 -> w1; case 2 -> w2; default -> w3; };
        if (!walkableAnchor) continue;
        Cell anchor = switch (k) { case 0 -> n0; case 1 -> n1; case 2 -> n2; default -> n3; };
        if (!tree.contains(anchor) || !validStance.test(target, anchor)) continue;
        int steps = tree.distance(anchor);
        double tie = tieCost.applyAsDouble(target, anchor);
        if (best == null || betterPlacement(supportNeighbors, steps, tie, best)) {
          best = new Placement(target, anchor, supportNeighbors, steps, tie);
        }
      }
    }
    return Optional.ofNullable(best);
  }

  private static boolean betterPlacement(
      int supportNeighbors, int steps, double tie, Placement current) {
    if (supportNeighbors != current.supportNeighbors()) {
      return supportNeighbors > current.supportNeighbors();
    }
    if (steps != current.routeSteps()) {
      return steps < current.routeSteps();
    }
    return tie < current.cost();
  }
}
