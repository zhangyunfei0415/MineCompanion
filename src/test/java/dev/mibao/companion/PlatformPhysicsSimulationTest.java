package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Deterministic 3D voxel + ray-AABB + vanilla ground physics simulation driving the REAL production
 * {@link PlatformControlStep}, {@link PlatformPlan}, and {@link PlayerControls#computeMovementOverlay}.
 */
class PlatformPhysicsSimulationTest {

  private static final double HALF_W = 0.3;
  private static final double CROUCH_EYE_H = 1.27;
  private static final double STAND_EYE_H = 1.62;
  private static final double CROUCH_H = 1.5;
  private static final double BASE_SPEED = 0.1;
  private static final double FRICTION = 0.6;
  private static final double REACH = 4.45;

  enum BlockKind {
    AIR,
    FULL,
    SLAB_BOTTOM,
    SLAB_TOP
  }

  record Box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
    boolean intersects(Box o) {
      return minX < o.maxX && maxX > o.minX && minY < o.maxY && maxY > o.minY && minZ < o.maxZ && maxZ > o.minZ;
    }
  }

  record RayHit(int bx, int by, int bz, String face, double hx, double hy, double hz, double dist) {}

  static final class SimWorld {
    final Map<Long, BlockKind> blocks = new HashMap<>();
    final int floorY;

    SimWorld(int floorY) {
      this.floorY = floorY;
    }

    static long key(int x, int y, int z) {
      return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }

    void set(int x, int y, int z, BlockKind kind) {
      if (kind == BlockKind.AIR) blocks.remove(key(x, y, z));
      else blocks.put(key(x, y, z), kind);
    }

    BlockKind get(int x, int y, int z) {
      return blocks.getOrDefault(key(x, y, z), BlockKind.AIR);
    }

    boolean isSolidFloor(PlatformPlan.Cell c) {
      return get(c.x(), floorY, c.z()) != BlockKind.AIR;
    }

    double surfaceY(PlatformPlan.Cell c) {
      return get(c.x(), floorY, c.z()) == BlockKind.SLAB_BOTTOM ? floorY + 0.5 : floorY + 1.0;
    }

    Box shapeAt(int x, int y, int z, BlockKind k) {
      return switch (k) {
        case AIR -> null;
        case FULL -> new Box(x, y, z, x + 1.0, y + 1.0, z + 1.0);
        case SLAB_BOTTOM -> new Box(x, y, z, x + 1.0, y + 0.5, z + 1.0);
        case SLAB_TOP -> new Box(x, y + 0.5, z, x + 1.0, y + 1.0, z + 1.0);
      };
    }

    RayHit raycast(double ex, double ey, double ez, double tx, double ty, double tz) {
      double dx = tx - ex, dy = ty - ey, dz = tz - ez;
      double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
      if (dist < 1e-8) return null;
      double endScale = Math.min(REACH + 0.5, dist + 0.5) / dist;
      double vx = dx * endScale, vy = dy * endScale, vz = dz * endScale;
      RayHit best = null;
      double bestT = 1.01;
      int minX = (int) Math.floor(Math.min(ex, ex + vx)) - 1;
      int maxX = (int) Math.floor(Math.max(ex, ex + vx)) + 1;
      int minY = (int) Math.floor(Math.min(ey, ey + vy)) - 1;
      int maxY = (int) Math.floor(Math.max(ey, ey + vy)) + 1;
      int minZ = (int) Math.floor(Math.min(ez, ez + vz)) - 1;
      int maxZ = (int) Math.floor(Math.max(ez, ez + vz)) + 1;
      for (int x = minX; x <= maxX; x++) {
        for (int y = minY; y <= maxY; y++) {
          for (int z = minZ; z <= maxZ; z++) {
            BlockKind k = get(x, y, z);
            if (k == BlockKind.AIR) continue;
            Box b = shapeAt(x, y, z, k);
            double[] hit = intersectRayBox(ex, ey, ez, vx, vy, vz, b);
            if (hit == null) continue;
            double t = hit[0];
            if (t >= 0.0 && t < bestT) {
              double hx = ex + vx * t, hy = ey + vy * t, hz = ez + vz * t;
              double hdist = Math.sqrt((hx - ex) * (hx - ex) + (hy - ey) * (hy - ey) + (hz - ez) * (hz - ez));
              if (hdist <= REACH) {
                bestT = t;
                best = new RayHit(x, y, z, FACE_NAMES[(int) hit[1]], hx, hy, hz, hdist);
              }
            }
          }
        }
      }
      return best;
    }

    static final String[] FACE_NAMES = {"west", "east", "down", "up", "north", "south"};

    static double[] intersectRayBox(
        double ex, double ey, double ez, double vx, double vy, double vz, Box b) {
      double tmin = 0.0, tmax = 1.0;
      int hitFace = -1;
      double[] es = {ex, ey, ez};
      double[] vs = {vx, vy, vz};
      double[] bmin = {b.minX, b.minY, b.minZ};
      double[] bmax = {b.maxX, b.maxY, b.maxZ};
      for (int a = 0; a < 3; a++) {
        if (Math.abs(vs[a]) < 1e-12) {
          if (es[a] < bmin[a] || es[a] > bmax[a]) return null;
        } else {
          double t1 = (bmin[a] - es[a]) / vs[a];
          double t2 = (bmax[a] - es[a]) / vs[a];
          int f1 = a * 2, f2 = a * 2 + 1;
          if (t1 > t2) {
            double tmp = t1;
            t1 = t2;
            t2 = tmp;
            int tf = f1;
            f1 = f2;
            f2 = tf;
          }
          if (t1 > tmin) {
            tmin = t1;
            hitFace = f1;
          }
          if (t2 < tmax) tmax = t2;
          if (tmin > tmax) return null;
        }
      }
      return hitFace < 0 ? null : new double[] {tmin, hitFace};
    }

    boolean canStand(Box body) {
      int minX = (int) Math.floor(body.minX);
      int maxX = (int) Math.floor(body.maxX);
      int minY = (int) Math.floor(body.minY);
      int maxY = (int) Math.floor(body.maxY);
      int minZ = (int) Math.floor(body.minZ);
      int maxZ = (int) Math.floor(body.maxZ);
      for (int x = minX; x <= maxX; x++)
        for (int y = minY; y <= maxY; y++)
          for (int z = minZ; z <= maxZ; z++) {
            Box sb = shapeAt(x, y, z, get(x, y, z));
            if (sb != null && body.intersects(sb)) return false;
          }
      return true;
    }

    boolean hasFloorSupport(double x, double y, double z, double drop) {
      Box probe = new Box(x - HALF_W, y - drop - 1e-5, z - HALF_W, x + HALF_W, y, z + HALF_W);
      return !canStand(probe);
    }

    double groundYBelow(double x, double y, double z) {
      double best = Double.NEGATIVE_INFINITY;
      for (int bx = (int) Math.floor(x - HALF_W); bx <= (int) Math.floor(x + HALF_W); bx++) {
        for (int bz = (int) Math.floor(z - HALF_W); bz <= (int) Math.floor(z + HALF_W); bz++) {
          BlockKind k = get(bx, floorY, bz);
          if (k == BlockKind.AIR) continue;
          double top = k == BlockKind.SLAB_BOTTOM ? floorY + 0.5 : floorY + 1.0;
          if (top <= y + 0.05 && top > best) best = top;
        }
      }
      return best;
    }

    RayHit findPlacementHit(
        PlatformPlan.Cell target,
        PlatformPlan.Cell anchor,
        double eyeX,
        double eyeY,
        double eyeZ,
        Box body,
        BlockKind targetKind) {
      Box targetShape = shapeAt(target.x(), floorY, target.z(), targetKind);
      if (targetShape != null && body.intersects(targetShape)) return null;
      // Try neighbor side faces (anchor first).
      List<PlatformPlan.Cell> nbs = new ArrayList<>();
      if (anchor != null) nbs.add(anchor);
      for (var n : target.neighbors()) if (!n.equals(anchor)) nbs.add(n);
      for (var nb : nbs) {
        BlockKind nbk = get(nb.x(), floorY, nb.z());
        if (nbk == BlockKind.AIR) continue;
        int dx = target.x() - nb.x();
        int dz = target.z() - nb.z();
        if (Math.abs(dx) + Math.abs(dz) != 1) continue;
        String face = dx == 1 ? "east" : dx == -1 ? "west" : dz == 1 ? "south" : "north";
        double v;
        if (targetKind == BlockKind.SLAB_BOTTOM) {
          v = PlatformPlan.slabSideV(nbk == BlockKind.SLAB_BOTTOM, nbk == BlockKind.SLAB_TOP, true);
        } else if (targetKind == BlockKind.SLAB_TOP) {
          v = PlatformPlan.slabSideV(nbk == BlockKind.SLAB_BOTTOM, nbk == BlockKind.SLAB_TOP, false);
        } else {
          v = 0.78;
        }
        if (v < 0) continue;
        Box nbBox = shapeAt(nb.x(), floorY, nb.z(), nbk);
        double aimX = (nbBox.minX + nbBox.maxX) * 0.5;
        double aimY = nbBox.minY + (nbBox.maxY - nbBox.minY) * v;
        double aimZ = (nbBox.minZ + nbBox.maxZ) * 0.5;
        if (face.equals("east")) aimX = nbBox.maxX - 0.0001;
        else if (face.equals("west")) aimX = nbBox.minX + 0.0001;
        else if (face.equals("south")) aimZ = nbBox.maxZ - 0.0001;
        else if (face.equals("north")) aimZ = nbBox.minZ + 0.0001;
        RayHit h = raycast(eyeX, eyeY, eyeZ, aimX, aimY, aimZ);
        if (h != null && h.bx == nb.x() && h.by == floorY && h.bz == nb.z() && h.face.equals(face)) {
          // Verify vanilla SlabBlock placement rule: side hit y - floorY <= 0.5 => BOTTOM.
          if (targetKind == BlockKind.SLAB_BOTTOM && h.hy - floorY > 0.5) continue;
          if (targetKind == BlockKind.SLAB_TOP && h.hy - floorY <= 0.5) continue;
          return h;
        }
      }
      return null;
    }
  }

  record SimResult(
      boolean completed,
      String haltCode,
      int placed,
      int dispatches,
      int materialRemaining,
      boolean fell,
      int doubleSlabs,
      int ticks) {}

  private SimResult runBuilder(
      SimWorld serverWorld,
      PlatformPlan.Area area,
      BlockKind placeKind,
      double startX,
      double startY,
      double startZ,
      int startMaterial,
      double baseMoveSpeed,
      double sneakScale,
      int serverLatencyTicks,
      boolean dropReceipts,
      boolean creative) {
    // Client world mirror (lags behind server by serverLatencyTicks).
    SimWorld clientWorld = new SimWorld(serverWorld.floorY);
    clientWorld.blocks.putAll(serverWorld.blocks);
    PlatformControlStep ctrl = new PlatformControlStep();
    ctrl.setDelayTicks(1);
    double x = startX, y = startY, z = startZ;
    double vx = 0, vy = 0, vz = 0;
    boolean onGround = true, crouching = false, shift = false;
    double moveCmdX = 0, moveCmdZ = 0;
    boolean moving = false;
    int serverMaterial = startMaterial;
    int clientMaterial = startMaterial;
    long invRev = 0;
    boolean fell = false;
    int doubleSlabs = 0;
    int aimCalls = 0;
    int airborneTicks = 0;
    int aimConsecutive = 0;
    String lastHitKey = "";
    RayHit lockedHit = null;

    record Packet(int deliverTick, PlatformPlan.Cell target, BlockKind kind, int invAfter) {}
    List<Packet> inFlight = new ArrayList<>();
    Map<PlatformPlan.Cell, BlockKind> serverConfirmed = new HashMap<>();
    for (var entry : serverWorld.blocks.entrySet()) {
      // Initial blocks exist on both client and server.
    }
    Set<PlatformPlan.Cell> confirmedSet = new HashSet<>();
    for (int cx = area.x() - 6; cx <= area.x() + area.width() + 6; cx++) {
      for (int cz = area.z() - 6; cz <= area.z() + area.depth() + 6; cz++) {
        PlatformPlan.Cell c = new PlatformPlan.Cell(cx, cz);
        if (serverWorld.isSolidFloor(c)) confirmedSet.add(c);
      }
    }

    ctrl.markLastSafe(new PlatformPlan.Cell((int) Math.floor(x), (int) Math.floor(z)));
    PlatformPlan.Layout layout = PlatformPlan.Layout.of(area);
    double drag = PlatformPlan.groundDrag(FRICTION);

    for (int tick = 1; tick <= 3500; tick++) {
      // 1. Pre-tick edge guard.
      if (ctrl.state() != PlatformControlStep.State.PREPARE
          && ctrl.state() != PlatformControlStep.State.CHOOSE) {
        var preAct =
            ctrl.preGuard(
                new PlatformControlStep.PreSnapshot(
                    true,
                    true,
                    x,
                    z,
                    vx,
                    vz,
                    HALF_W,
                    drag,
                    ctrl.activeRefSurfaceY() > -1e9 ? ctrl.activeRefSurfaceY() : serverWorld.floorY + 1.0,
                    ctrl.activeTransition(),
                    confirmedSet::contains,
                    clientWorld::surfaceY));
        if (preAct != PlatformControlStep.PreAction.NONE) {
          moving = false;
        }
      }

      // 2. Vanilla input + PlayerControls.computeMovementOverlay + physics step.
      double eyeH = crouching ? CROUCH_EYE_H : STAND_EYE_H;
      var ov =
          PlayerControls.computeMovementOverlay(
              new PlayerControls.OverlayInput(false, false, false, false, 0f, 0f, false),
              moving,
              false,
              false,
              false,
              shift,
              crouching,
              true,
              sneakScale);
      crouching = shift;
      double fwd = ov.forwardImpulse();
      double dirX = 0, dirZ = 0;
      if (moving && Math.hypot(moveCmdX - x, moveCmdZ - z) > 1e-6) {
        double ddx = moveCmdX - x, ddz = moveCmdZ - z;
        double dl = Math.hypot(ddx, ddz);
        dirX = ddx / dl;
        dirZ = ddz / dl;
      }
      if (Math.abs(vx) < 0.003) vx = 0;
      if (Math.abs(vz) < 0.003) vz = 0;
      double accel = baseMoveSpeed * (0.21600002 / (FRICTION * FRICTION * FRICTION)) * Math.abs(fwd) * 0.98;
      vx += dirX * accel;
      vz += dirZ * accel;
      double stepX = vx, stepZ = vz;
      // Approximate Player.maybeBackOffFromEdge (0.05 step clip).
      if (crouching && onGround) {
        while (stepX != 0 && !clientWorld.hasFloorSupport(x + stepX, y, z, 0.6)) {
          if (Math.abs(stepX) <= 0.05) {
            stepX = 0;
            break;
          }
          stepX -= Math.signum(stepX) * 0.05;
        }
        while (stepZ != 0 && !clientWorld.hasFloorSupport(x, y, z + stepZ, 0.6)) {
          if (Math.abs(stepZ) <= 0.05) {
            stepZ = 0;
            break;
          }
          stepZ -= Math.signum(stepZ) * 0.05;
        }
      }
      x += stepX;
      z += stepZ;
      double gy = clientWorld.groundYBelow(x, y, z);
      if (gy > Double.NEGATIVE_INFINITY && y - gy <= 0.01) {
        y = gy;
        vy = 0;
        onGround = true;
        airborneTicks = 0;
      } else if (gy > Double.NEGATIVE_INFINITY && y - gy <= 0.55) {
        vy = (vy - 0.08) * 0.98;
        y += vy;
        if (y <= gy) {
          y = gy;
          vy = 0;
          onGround = true;
          airborneTicks = 0;
        } else {
          onGround = false;
          airborneTicks++;
        }
      } else {
        fell = true;
        return new SimResult(false, "FELL", ctrl.placed(), ctrl.useCalls(), serverMaterial, true, doubleSlabs, tick);
      }
      vx *= drag;
      vz *= drag;

      // 3. Deliver due server receipts.
      Iterator<Packet> it = inFlight.iterator();
      while (it.hasNext()) {
        Packet pk = it.next();
        if (tick >= pk.deliverTick) {
          clientWorld.set(pk.target.x(), serverWorld.floorY, pk.target.z(), pk.kind);
          serverConfirmed.put(pk.target, pk.kind);
          confirmedSet.add(pk.target);
          clientMaterial = pk.invAfter;
          invRev++;
          it.remove();
        }
      }

      // 4. Compute live hit and TxEvidence.
      PlatformControlStep.TxEvidence txEv = null;
      if (ctrl.pendingTx() != null) {
        var ptx = ctrl.pendingTx();
        boolean srvMatch = serverConfirmed.get(ptx.target()) == placeKind;
        boolean cliMatch = clientWorld.get(ptx.target().x(), serverWorld.floorY, ptx.target().z()) == placeKind;
        txEv =
            new PlatformControlStep.TxEvidence(
                srvMatch, cliMatch, invRev > ptx.evidenceRevBefore(), clientMaterial, clientMaterial);
      }
      RayHit liveHit = null;
      double signedDist = -1.0;
      boolean aimConv = false;
      if (ctrl.activeTarget() != null && ctrl.activeAnchor() != null) {
        Box realBody = new Box(x - HALF_W, y, z - HALF_W, x + HALF_W, y + CROUCH_H, z + HALF_W);
        liveHit =
            clientWorld.findPlacementHit(
                ctrl.activeTarget(),
                ctrl.activeAnchor(),
                x,
                y + (crouching ? CROUCH_EYE_H : STAND_EYE_H),
                z,
                realBody,
                placeKind);
        if (liveHit != null) {
          Box hb = clientWorld.shapeAt(liveHit.bx, liveHit.by, liveHit.bz, clientWorld.get(liveHit.bx, liveHit.by, liveHit.bz));
          signedDist =
              PlatformPlan.signedFaceOutwardDistance(
                  x, y + (crouching ? CROUCH_EYE_H : STAND_EYE_H), z,
                  liveHit.bx, liveHit.by, liveHit.bz, liveHit.face,
                  hb.minX - liveHit.bx, hb.minY - liveHit.by, hb.minZ - liveHit.bz,
                  hb.maxX - liveHit.bx, hb.maxY - liveHit.by, hb.maxZ - liveHit.bz);
          if (ctrl.state() == PlatformControlStep.State.AIM) {
            String hk = liveHit.bx + "," + liveHit.bz + ":" + liveHit.face;
            if (hk.equals(lastHitKey)) aimConsecutive++;
            else {
              lastHitKey = hk;
              aimConsecutive = 1;
            }
            aimConv = aimConsecutive >= 3;
          } else {
            aimConsecutive = 0;
          }
        }
      }

      boolean missingAir =
          area.cells().stream().anyMatch(c -> clientWorld.get(c.x(), serverWorld.floorY, c.z()) == BlockKind.AIR);
      boolean stepDownValid = false;
      var tr = ctrl.activeTransition();
      if (tr != null && tr.kind() == PlatformPlan.StepKind.STEP_DOWN_HALF) {
        stepDownValid =
            PlatformPlan.inStepDownCorridor(x, z, tr)
                && confirmedSet.contains(tr.to())
                && y >= Math.min(tr.fromY(), tr.toY()) - 0.1
                && y <= Math.max(tr.fromY(), tr.toY()) + 0.15;
      }

      var cmd =
          ctrl.stepPost(
              new PlatformControlStep.WorldSnapshot(
                  tick,
                  true,
                  false,
                  "",
                  "",
                  false,
                  false,
                  onGround,
                  crouching,
                  shift,
                  shift,
                  false,
                  x,
                  y,
                  z,
                  vx,
                  vz,
                  HALF_W,
                  ctrl.activeRefSurfaceY() > -1e9 ? ctrl.activeRefSurfaceY() : serverWorld.floorY + 1.0,
                  FRICTION,
                  baseMoveSpeed,
                  sneakScale,
                  liveHit != null,
                  signedDist,
                  aimConv,
                  ctrl.activeTarget() != null
                      && ctrl.pendingTx() == null
                      && clientWorld.get(ctrl.activeTarget().x(), serverWorld.floorY, ctrl.activeTarget().z()) != BlockKind.AIR,
                  ctrl.activeAnchor() != null && confirmedSet.contains(ctrl.activeAnchor()),
                  aimConv && liveHit != null && shift,
                  stepDownValid,
                  tr,
                  confirmedSet::contains,
                  clientWorld::surfaceY,
                  txEv,
                  missingAir,
                  clientMaterial > 0,
                  clientMaterial > 0,
                  creative));

      switch (cmd.kind()) {
        case NONE, STILL_KEEP_SNEAK, AIM_AND_CHECK, TX_SETTLED_WAIT_DELAY -> {
          moving = false;
          shift = cmd.keepSneak();
        }
        case MOVE_TOWARD -> {
          moving = true;
          moveCmdX = cmd.moveX();
          moveCmdZ = cmd.moveZ();
          shift = true;
        }
        case NEED_CHOOSE -> {
          moving = false;
          PlatformPlan.Cell startCell = new PlatformPlan.Cell((int) Math.floor(x), (int) Math.floor(z));
          var tree = PlatformPlan.walkTree(startCell, confirmedSet::contains, 256);
          Map<String, Object[]> pick = new HashMap<>();
          double curX = x;
          double curZ = z;
          var opt =
              PlatformPlan.nextPlacement(
                  layout,
                  tree,
                  confirmedSet::contains,
                  c -> clientWorld.get(c.x(), serverWorld.floorY, c.z()) == BlockKind.AIR,
                  (c, nb) -> {
                    double sy = clientWorld.surfaceY(nb);
                    var stances = PlatformPlan.candidateStances(c, nb);
                    for (int idx = 0; idx < stances.size(); idx++) {
                      var st = stances.get(idx);
                      double areaOv =
                          PlatformPlan.evaluateFootprint(
                                  st.x(), st.z(), HALF_W, sy, null, confirmedSet::contains, clientWorld::surfaceY)
                              .samePlaneArea();
                      if (areaOv < PlatformControlStep.MIN_PUSH_AREA) continue;
                      Box candBody = new Box(st.x() - HALF_W, sy, st.z() - HALF_W, st.x() + HALF_W, sy + CROUCH_H, st.z() + HALF_W);
                      RayHit hit =
                          clientWorld.findPlacementHit(c, nb, st.x(), sy + CROUCH_EYE_H, st.z(), candBody, placeKind);
                      if (hit == null) continue;
                      int dx = c.x() - nb.x(), dz = c.z() - nb.z();
                      String expectedFace =
                          dx == 1 ? "east" : dx == -1 ? "west" : dz == 1 ? "south" : "north";
                      boolean pureOut = hit.bx == nb.x() && hit.bz == nb.z() && hit.face.equals(expectedFace);
                      var ck =
                          new PlatformControlStep.CandidateKey(
                              c, nb, idx, hit.bx, hit.by, hit.bz, hit.face, 0);
                      if (ctrl.rejectedCandidates().contains(ck)) continue;
                      pick.put(c + "->" + nb, new Object[] {ck, st, pureOut, hit});
                      return true;
                    }
                    return false;
                  },
                  (c, nb) -> {
                    var info = pick.get(c + "->" + nb);
                    PlatformPlan.Stance st = (PlatformPlan.Stance) info[1];
                    return (st.x() - curX) * (st.x() - curX) + (st.z() - curZ) * (st.z() - curZ) + (st.edgeLean() ? 2.0 : 0.0);
                  });
          if (opt.isEmpty()) {
            return new SimResult(
                !missingAir, missingAir ? "BUILD_FRONTIER" : "NONE", ctrl.placed(), ctrl.useCalls(), serverMaterial, fell, doubleSlabs, tick);
          }
          var p = opt.get();
          Object[] info = pick.get(p.target() + "->" + p.anchor());
          lockedHit = (RayHit) info[3];
          List<PlatformPlan.Cell> walk = new ArrayList<>(tree.path(p.anchor()));
          if (!walk.isEmpty() && walk.get(0).equals(startCell)) walk.remove(0);
          ctrl.beginCandidate(
              (PlatformControlStep.CandidateKey) info[0],
              ((PlatformPlan.Stance) info[1]).x(),
              ((PlatformPlan.Stance) info[1]).z(),
              ((PlatformPlan.Stance) info[1]).edgeLean(),
              (Boolean) info[2],
              clientWorld.surfaceY(p.anchor()),
              walk);
          shift = true;
          aimConsecutive = 0;
        }
        case DISPATCH_PLACE -> {
          moving = false;
          shift = true;
          var tgt = ctrl.activeTarget();
          var tx =
              new PlatformControlStep.PendingTx(
                  "test", tgt, placeKind.name(), "", 0, "mat", clientMaterial, creative, invRev, tick);
          ctrl.setPendingTx(tx);
          // Independent simulated server applies placement immediately (or rejects double merge).
          if (serverWorld.get(tgt.x(), serverWorld.floorY, tgt.z()) == placeKind) doubleSlabs++;
          serverWorld.set(tgt.x(), serverWorld.floorY, tgt.z(), placeKind);
          if (!creative) serverMaterial--;
          if (!dropReceipts) {
            inFlight.add(new Packet(tick + serverLatencyTicks, tgt, placeKind, serverMaterial));
          }
        }
        case RELEASE_AND_COMPLETE -> {
          return new SimResult(true, "NONE", ctrl.placed(), ctrl.useCalls(), serverMaterial, fell, doubleSlabs, tick);
        }
        case HALT -> {
          return new SimResult(false, cmd.code(), ctrl.placed(), ctrl.useCalls(), serverMaterial, fell, doubleSlabs, tick);
        }
        default -> moving = false;
      }
    }
    return new SimResult(false, "SIM_TIMEOUT", ctrl.placed(), ctrl.useCalls(), serverMaterial, fell, doubleSlabs, 3500);
  }

  @Test
  void playerControlsComputeMovementOverlayScalesOnceAndRemovesArtificialFloor() {
    var base = new PlayerControls.OverlayInput(false, false, false, false, 0f, 0f, false);
    // AI holds forward while sneaking on first tick (playerMovingSlowly still false).
    var firstTick =
        PlayerControls.computeMovementOverlay(base, true, false, false, false, true, false, true, 0.3);
    assertTrue(firstTick.shiftKeyDown());
    assertEquals(0.3f, firstTick.forwardImpulse(), 1e-6);

    // Vanilla already scaled physical W by 0.3; AI also holds W => must still be 0.3, NOT 0.09 or 1.0.
    var alreadyScaled =
        new PlayerControls.OverlayInput(true, false, false, false, 0.3f, 0f, true);
    var merged =
        PlayerControls.computeMovementOverlay(alreadyScaled, true, false, false, false, true, true, true, 0.3);
    assertEquals(0.3f, merged.forwardImpulse(), 1e-6);

    // Opposing W+S cancels to 0.
    var opposed =
        PlayerControls.computeMovementOverlay(alreadyScaled, false, true, false, false, true, true, true, 0.3);
    assertEquals(0.0f, opposed.forwardImpulse(), 1e-6);

    // SneakingSpeed = 0.0 MUST remain 0.0 (NO 0.05 floor!).
    var zeroAttr =
        PlayerControls.computeMovementOverlay(base, true, false, false, false, true, true, true, 0.0);
    assertEquals(0.0f, zeroAttr.forwardImpulse(), 1e-6);

    // Non-finite NaN attribute refuses movement (0.0).
    var nanAttr =
        PlayerControls.computeMovementOverlay(base, true, false, false, false, true, true, true, Double.NaN);
    assertEquals(0.0f, nanAttr.forwardImpulse(), 1e-6);

    // SneakingSpeed = 1.0 (max allowed).
    var maxAttr =
        PlayerControls.computeMovementOverlay(base, true, false, false, false, true, true, true, 1.0);
    assertEquals(1.0f, maxAttr.forwardImpulse(), 1e-6);

    // Stationary Shift with physical input on first tick scales existing input once.
    var phys = new PlayerControls.OverlayInput(true, false, false, false, 0.8f, 0.4f, false);
    var stationaryShift =
        PlayerControls.computeMovementOverlay(phys, false, false, false, false, true, false, true, 0.3);
    assertEquals(0.24f, stationaryShift.forwardImpulse(), 1e-6);
    assertEquals(0.12f, stationaryShift.leftImpulse(), 1e-6);
  }

  @Test
  void caseA_innerCornerEastBridgePlacesAll10BlocksWithoutFalling() {
    SimWorld w = new SimWorld(71);
    for (int x = 4870; x <= 4873; x++) w.set(x, 71, 13036, BlockKind.FULL);
    for (int x = 4870; x <= 4874; x++) {
      w.set(x, 71, 13037, BlockKind.FULL);
      w.set(x, 71, 13038, BlockKind.FULL);
    }
    w.set(4875, 71, 13038, BlockKind.FULL);
    var area = PlatformPlan.bridge(4875, 71, 13037, "east", 5, 2);
    SimResult res =
        runBuilder(w, area, BlockKind.FULL, 4873.16, 72.0, 13036.65, 14, BASE_SPEED, 0.3, 3, false, false);
    assertTrue(res.completed(), "Case A failed: " + res);
    assertEquals(10, res.placed());
    assertEquals(10, res.dispatches());
    assertEquals(4, res.materialRemaining());
    assertFalse(res.fell());
  }

  @Test
  void caseB_singleRowVoidFrontierPlacesAll4BlocksFromStandingStart() {
    SimWorld w = new SimWorld(71);
    for (int x = 4870; x <= 4875; x++) w.set(x, 71, 13038, BlockKind.FULL);
    var area = PlatformPlan.bridge(4876, 71, 13038, "east", 4, 1);
    SimResult res =
        runBuilder(w, area, BlockKind.FULL, 4874.58, 72.0, 13037.5 + 1.0, 14, BASE_SPEED, 0.3, 2, false, false);
    assertTrue(res.completed(), "Case B failed: " + res);
    assertEquals(4, res.placed());
    assertEquals(4, res.dispatches());
    assertEquals(10, res.materialRemaining());
    assertFalse(res.fell());
  }

  @Test
  void caseC_bottomSlabPlatform4x4FromFullBlockEdgePlaces16BottomSlabs() {
    SimWorld w = new SimWorld(71);
    for (int x = 4870; x <= 4874; x++) {
      for (int z = 13036; z <= 13040; z++) w.set(x, 71, z, BlockKind.FULL);
    }
    var area = PlatformPlan.rectangle(4875, 71, 13037, 4, 4);
    SimResult res =
        runBuilder(w, area, BlockKind.SLAB_BOTTOM, 4874.5, 72.0, 13038.5, 24, BASE_SPEED, 0.3, 2, false, false);
    assertTrue(res.completed(), "Case C failed: " + res);
    assertEquals(16, res.placed());
    assertEquals(16, res.dispatches());
    assertEquals(8, res.materialRemaining());
    assertEquals(0, res.doubleSlabs());
    assertFalse(res.fell());
  }

  @Test
  void negativeYAndHighSpeedSwiftSneakPlusSpeedIIAndDiscreteBounds() {
    // Negative Y test (Y = -50).
    SimWorld neg = new SimWorld(-50);
    for (int x = 0; x <= 4; x++) neg.set(x, -50, 0, BlockKind.FULL);
    var negRes =
        runBuilder(neg, PlatformPlan.bridge(5, -50, 0, "east", 4, 1), BlockKind.FULL, 4.5, -49.0, 0.5, 8, BASE_SPEED, 0.3, 2, false, false);
    assertTrue(negRes.completed(), "Negative Y failed: " + negRes);
    assertEquals(4, negRes.placed());

    // Speed II (1.4x) + Swift Sneak III (0.75x) discrete step-back test.
    SimWorld fast = new SimWorld(71);
    for (int x = 0; x <= 4; x++) fast.set(x, 71, 0, BlockKind.FULL);
    var fastRes =
        runBuilder(fast, PlatformPlan.bridge(5, 71, 0, "east", 4, 1), BlockKind.FULL, 4.5, 72.0, 0.5, 8, BASE_SPEED * 1.4, 0.75, 2, false, false);
    assertFalse(fastRes.fell(), "Fast sneak fell!");
    // Either completes safely via coarse step-back or stops cleanly without falling/hanging.
    assertTrue(fastRes.completed() || fastRes.haltCode().startsWith("BUILD_"), "Fast result: " + fastRes);
  }

  @Test
  void stepDownCorridorActivatesBeforeHighSurfaceDropsAndRejectsSidewaysSlab() {
    var from = new PlatformPlan.Cell(4874, 13037);
    var to = new PlatformPlan.Cell(4875, 13037);
    var trans = PlatformPlan.classifyStep(from, to, true, true, 72.0, 71.5, 0.6, true);
    assertEquals(PlatformPlan.StepKind.STEP_DOWN_HALF, trans.kind());

    Set<PlatformPlan.Cell> solid = Set.of(from, to);
    // Test d = 0.75 from anchor center (4874.5 + 0.75 = 4875.25 -> 0.05 left on anchor => 0.03 area).
    var eval =
        PlatformPlan.evaluateFootprint(
            4875.25, 13037.5, 0.3, 72.0, trans, solid::contains, c -> c.equals(from) ? 72.0 : 71.5);
    assertEquals(0.03, eval.samePlaneArea(), 1e-6, "High surface should be 0.03 at d=0.75");
    assertTrue(eval.onAllowedStepDown());
    assertTrue(eval.corridorArea() >= 0.30);

    // Sideways slab next to void is NOT inside the forward corridor.
    var sideEval =
        PlatformPlan.evaluateFootprint(
            4874.5, 13038.1, 0.3, 72.0, trans, solid::contains, c -> c.equals(from) ? 72.0 : 71.5);
    assertFalse(sideEval.onAllowedStepDown());
  }

  @Test
  void packetLossNeverReplaysAndWaitReceiptAllowsRetreatWithoutDroppingTx() {
    SimWorld w = new SimWorld(71);
    for (int x = 0; x <= 4; x++) w.set(x, 71, 0, BlockKind.FULL);
    var area = PlatformPlan.bridge(5, 71, 0, "east", 4, 1);
    // Dropped receipt must halt BUILD_PLACE_UNCONFIRMED with exactly 1 dispatch!
    var dropped =
        runBuilder(w, area, BlockKind.FULL, 4.5, 72.0, 0.5, 8, BASE_SPEED, 0.3, 2, true, false);
    assertFalse(dropped.completed());
    assertEquals("BUILD_PLACE_UNCONFIRMED", dropped.haltCode());
    assertEquals(1, dropped.dispatches());
    assertEquals(0, dropped.placed());

    // Creative mode still requires server block evidence without material deduction.
    SimWorld cw = new SimWorld(71);
    for (int x = 0; x <= 4; x++) cw.set(x, 71, 0, BlockKind.FULL);
    var creativeRes =
        runBuilder(cw, area, BlockKind.FULL, 4.5, 72.0, 0.5, 1, BASE_SPEED, 0.3, 4, false, true);
    assertTrue(creativeRes.completed(), "Creative failed: " + creativeRes);
    assertEquals(4, creativeRes.placed());
    assertEquals(1, creativeRes.materialRemaining());
  }

  @Test
  void aimCapStopsBefore21stCallAndRetreatTimeoutNeverReportsComplete() {
    PlatformControlStep ctrl = new PlatformControlStep();
    var target = new PlatformPlan.Cell(1, 0);
    var anchor = new PlatformPlan.Cell(0, 0);
    Set<PlatformPlan.Cell> solid = Set.of(anchor);
    var ck = new PlatformControlStep.CandidateKey(target, anchor, 0, 0, 71, 0, "east", 0);
    ctrl.beginCandidate(ck, 0.5, 0.5, false, false, 72.0, List.of());

    PlatformControlStep.Command last = null;
    for (int t = 1; t <= 40; t++) {
      last =
          ctrl.stepPost(
              new PlatformControlStep.WorldSnapshot(
                  t, true, false, "", "", false, false, true, true, true, true, false,
                  0.5, 72.0, 0.5, 0.0, 0.0, 0.3, 72.0, 0.6, 0.1, 0.3,
                  true, 0.1, false, false, true, false, false, null,
                  solid::contains, c -> 72.0, null, true, true, true, false));
      if (last.kind() == PlatformControlStep.CommandKind.HALT) break;
    }
    assertNotNull(last);
    assertEquals(PlatformControlStep.CommandKind.HALT, last.kind());
    assertEquals("BUILD_AIM_TIMEOUT", last.code());
    assertEquals(PlatformControlStep.AIM_MAX_CALLS, ctrl.lastAimAttempts());

    // Retreat timeout (60 ticks unsettled over edge) MUST halt BUILD_RETREAT_UNSETTLED, never complete!
    PlatformControlStep rc = new PlatformControlStep();
    rc.enterRetreat(PlatformControlStep.RetreatMode.COMPLETE, "COMPLETE", "done", 0.95, 0.5, solid::contains);
    PlatformControlStep.Command rCmd = null;
    for (int t = 1; t <= 65; t++) {
      rCmd =
          rc.stepPost(
              new PlatformControlStep.WorldSnapshot(
                  t, true, false, "", "", false, false, true, true, true, true, false,
                  0.95, 72.0, 0.5, 0.05, 0.0, 0.3, 72.0, 0.6, 0.1, 0.3,
                  false, -1.0, false, false, true, false, false, null,
                  solid::contains, c -> 72.0, null, false, true, true, false));
      if (rCmd.kind() == PlatformControlStep.CommandKind.HALT) break;
    }
    assertNotNull(rCmd);
    assertEquals(PlatformControlStep.CommandKind.HALT, rCmd.kind());
    assertEquals("BUILD_RETREAT_UNSETTLED", rCmd.code());
  }

  @Test
  void waitReceiptDangerTriggersRetreatWhilePreservingPendingTx() {
    PlatformControlStep ctrl = new PlatformControlStep();
    var anchor = new PlatformPlan.Cell(0, 0);
    var target = new PlatformPlan.Cell(1, 0);
    Set<PlatformPlan.Cell> solid = Set.of(anchor);
    ctrl.markLastSafe(anchor);
    ctrl.beginCandidate(
        new PlatformControlStep.CandidateKey(target, anchor, 2, 0, 71, 0, "east", 0),
        1.06, 0.5, true, true, 72.0, List.of());
    ctrl.setPendingTx(
        new PlatformControlStep.PendingTx("s", target, "FULL", "", 0, "fp", 10, false, 1, 1));
    // Trigger Pre risk on tick 2 (vx pushes off edge).
    var pre =
        ctrl.preGuard(
            new PlatformControlStep.PreSnapshot(
                true, true, 1.15, 0.5, 0.05, 0.0, 0.3, 0.546, 72.0, null, solid::contains, c -> 72.0));
    assertEquals(PlatformControlStep.PreAction.LATCH_RISK, pre);
    var post2 =
        ctrl.stepPost(
            new PlatformControlStep.WorldSnapshot(
                2, true, false, "", "", false, false, true, true, true, true, false,
                1.15, 72.0, 0.5, 0.05, 0.0, 0.3, 72.0, 0.6, 0.1, 0.3,
                false, -1, false, false, true, false, false, null,
                solid::contains, c -> 72.0,
                new PlatformControlStep.TxEvidence(false, false, false, 10, 10),
                true, true, true, false));
    assertEquals(PlatformControlStep.State.SAFE_RETREAT, ctrl.state());
    assertNotNull(ctrl.pendingTx());
    assertEquals(1, ctrl.useCalls());
    assertNotEquals(PlatformControlStep.CommandKind.DISPATCH_PLACE, post2.kind());

    // Receipt arrives on tick 40 while retreating: settles ONCE and never replays!
    var post40 =
        ctrl.stepPost(
            new PlatformControlStep.WorldSnapshot(
                40, true, false, "", "", false, false, true, true, true, true, false,
                0.85, 72.0, 0.5, 0.0, 0.0, 0.3, 72.0, 0.6, 0.1, 0.3,
                false, -1, false, false, true, false, false, null,
                solid::contains, c -> 72.0,
                new PlatformControlStep.TxEvidence(true, true, true, 9, 9),
                true, true, true, false));
    assertEquals(1, ctrl.placed());
    assertEquals(1, ctrl.useCalls());
    assertNull(ctrl.pendingTx());
    assertEquals(PlatformControlStep.CommandKind.STILL_KEEP_SNEAK, post40.kind());
  }
}
