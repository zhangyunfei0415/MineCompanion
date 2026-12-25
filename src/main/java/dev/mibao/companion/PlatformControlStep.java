package dev.mibao.companion;

import java.util.*;

/**
 * Pure production state machine for {@link PlatformJob} and offline 3D physics simulation tests.
 * Zero {@code net.minecraft.*} dependencies.
 */
public final class PlatformControlStep {
  public static final int CELL_BUDGET_TICKS = 100;
  public static final int NO_PROGRESS_BUDGET_TICKS = 360;
  public static final int ROUTE_HOP_BUDGET_TICKS = 40;
  public static final int ROUTE_TOTAL_BUDGET_TICKS = 240;
  public static final int AIM_MAX_CALLS = 20;
  public static final int BRAKE_MAX_TICKS = 20;
  public static final int RETREAT_MAX_TICKS = 60;
  public static final int RETREAT_BRAKE_RESERVE_TICKS = 10;
  public static final int RECEIPT_MAX_TICKS = 100;
  public static final int MAX_STEP_DOWN_AIRBORNE_TICKS = 6;
  public static final int TRACE_RING_SIZE = 60;
  public static final double MIN_COAST_AREA = 0.075;
  public static final double MIN_PUSH_AREA = 0.08;
  public static final double STOP_SPEED_SQ = 1.6e-5;

  public enum State {
    PREPARE,
    CHOOSE,
    CROUCH_ARM,
    WALK_ROUTE,
    POSITION,
    BRAKE,
    AIM,
    WAIT_RECEIPT,
    SAFE_RETREAT
  }

  public enum PreAction {
    NONE,
    CANCEL_DIRECTIONAL,
    LATCH_RISK
  }

  public enum CommandKind {
    NONE,
    STILL_KEEP_SNEAK,
    MOVE_TOWARD,
    AIM_AND_CHECK,
    DISPATCH_PLACE,
    RELEASE_AND_REFILL,
    RELEASE_AND_COMPLETE,
    NEED_CHOOSE,
    NEED_PREPARE,
    TX_SETTLED_WAIT_DELAY,
    HALT
  }

  public enum RetreatMode {
    NONE,
    HALT,
    RETRY,
    REFILL,
    COMPLETE
  }

  public record PendingTx(
      String scope,
      PlatformPlan.Cell target,
      String expectedBlockId,
      String expectedSlabHalf,
      int slot,
      String fingerprint,
      int beforeCount,
      boolean creative,
      long evidenceRevBefore,
      int dispatchedTick) {}

  public record CandidateKey(
      PlatformPlan.Cell target,
      PlatformPlan.Cell anchor,
      int stanceIndex,
      int clickX,
      int clickY,
      int clickZ,
      String face,
      int uvBucket) {}

  public record PreSnapshot(
      boolean active,
      boolean authorized,
      double x,
      double z,
      double vx,
      double vz,
      double halfWidth,
      double drag,
      double refSurfaceY,
      PlatformPlan.StepTransition activeTransition,
      java.util.function.Predicate<PlatformPlan.Cell> confirmedSolid,
      java.util.function.ToDoubleFunction<PlatformPlan.Cell> surfaceY) {}

  public record TxEvidence(
      boolean serverBlockMatches,
      boolean clientBlockMatches,
      boolean freshInventoryReceipt,
      int actualCount,
      int confirmedCount) {}

  public record WorldSnapshot(
      int jobTick,
      boolean authorized,
      boolean fatalContext,
      String fatalCode,
      String fatalReason,
      boolean flying,
      boolean inLiquid,
      boolean onGround,
      boolean crouching,
      boolean shiftDown,
      boolean sneakReady,
      boolean sneakFailed,
      double x,
      double y,
      double z,
      double vx,
      double vz,
      double halfWidth,
      double refSurfaceY,
      double blockFriction,
      double baseMoveSpeed,
      double sneakScale,
      boolean liveHitValid,
      double signedOutwardDist,
      boolean aimConverged,
      boolean targetOccupied,
      boolean anchorWalkable,
      boolean canDispatchNow,
      boolean stepDownActiveValid,
      PlatformPlan.StepTransition activeTransition,
      java.util.function.Predicate<PlatformPlan.Cell> confirmedSolid,
      java.util.function.ToDoubleFunction<PlatformPlan.Cell> surfaceY,
      TxEvidence txEvidence,
      boolean missingAirLeft,
      boolean hasHotbarMaterial,
      boolean hasAnyMaterial,
      boolean creative) {}

  public record Command(
      CommandKind kind,
      double moveX,
      double moveZ,
      String code,
      String reason,
      PendingTx settledTx,
      boolean keepSneak) {
    static Command simple(CommandKind kind, boolean keepSneak) {
      return new Command(kind, 0.0, 0.0, "", "", null, keepSneak);
    }

    static Command move(double x, double z) {
      return new Command(CommandKind.MOVE_TOWARD, x, z, "", "", null, true);
    }

    static Command halt(String code, String reason) {
      return new Command(CommandKind.HALT, 0.0, 0.0, code, reason, null, false);
    }

    static Command settled(PendingTx tx) {
      return new Command(CommandKind.TX_SETTLED_WAIT_DELAY, 0.0, 0.0, "", "", tx, true);
    }
  }

  public record TickTrace(
      int tick,
      State state,
      double x,
      double y,
      double z,
      double vx,
      double vz,
      boolean onGround,
      boolean crouch,
      boolean shift,
      boolean hitValid,
      double signedDist,
      int cellBudgetUsed,
      int aimAttempts,
      boolean riskLatched,
      String note) {}

  private State state = State.PREPARE;
  private State lastPhase = State.PREPARE;
  private PendingTx pendingTx;
  private CandidateKey activeCandidate;
  private PlatformPlan.Cell activeTarget, activeAnchor, lastSafeCell, retreatCell;
  private double stanceX, stanceZ, activeRefY;
  private boolean stanceEdgeLean, pureOutwardEdgeLean;
  private Deque<PlatformPlan.Cell> route = new ArrayDeque<>();
  private Deque<PlatformPlan.Cell> retreatRoute = new ArrayDeque<>();
  private PlatformPlan.StepTransition activeTransition;
  private final Set<PlatformPlan.Cell> completed = new HashSet<>();
  private final Set<CandidateKey> rejectedCandidates = new HashSet<>();
  private final Map<PlatformPlan.Cell, Integer> cellBudgets = new HashMap<>();
  private final Deque<TickTrace> traceRing = new ArrayDeque<>(TRACE_RING_SIZE);
  private final Set<PlatformPlan.Cell> stepBackTried = new HashSet<>();

  private boolean preRiskLatched, queuedDirectional;
  private double queuedDirX, queuedDirZ, queuedAccel;
  private int settledTicks, brakeTicks, aimAttempts, lastAimAttempts, retreatTicks, hopTicks, routeTotalTicks;
  private int noProgressTicks, airborneStepDownTicks, singlePulseRetries, placed;
  private int delayTicks, delayMax = 2;
  private boolean steppedBackForCoarseSpeed;
  private RetreatMode retreatMode = RetreatMode.NONE;
  private String retreatCode = "", retreatReason = "", lastReturnReason = "";
  private int useCalls;

  public State state() { return state; }
  public State lastPhase() { return lastPhase; }
  public PendingTx pendingTx() { return pendingTx; }
  public CandidateKey activeCandidate() { return activeCandidate; }
  public PlatformPlan.Cell activeTarget() { return activeTarget; }
  public PlatformPlan.Cell activeAnchor() { return activeAnchor; }
  public PlatformPlan.Cell lastSafeCell() { return lastSafeCell; }
  public PlatformPlan.StepTransition activeTransition() { return activeTransition; }
  public Set<PlatformPlan.Cell> completed() { return Collections.unmodifiableSet(completed); }
  public Set<CandidateKey> rejectedCandidates() { return Collections.unmodifiableSet(rejectedCandidates); }
  public int placed() { return placed; }
  public int useCalls() { return useCalls; }
  public int aimAttempts() { return aimAttempts; }
  public int lastAimAttempts() { return lastAimAttempts; }
  public int cellBudgetUsed(PlatformPlan.Cell cell) { return cell == null ? 0 : cellBudgets.getOrDefault(cell, 0); }
  public String lastReturnReason() { return lastReturnReason; }
  public boolean preRiskLatched() { return preRiskLatched; }
  public boolean queuedDirectional() { return queuedDirectional; }
  public List<TickTrace> recentTrace() { return List.copyOf(traceRing); }
  public void setDelayTicks(int delay) { this.delayMax = Math.max(1, Math.min(20, delay)); }
  public void markLastSafe(PlatformPlan.Cell cell) { if (cell != null) this.lastSafeCell = cell; }
  public boolean isEdgeLean() { return stanceEdgeLean; }
  public boolean isPureOutwardEdgeLean() { return pureOutwardEdgeLean; }
  public double activeRefSurfaceY() { return activeRefY; }
  public double stanceX() { return stanceX; }
  public double stanceZ() { return stanceZ; }

  public void setPendingTx(PendingTx tx) {
    this.pendingTx = tx;
    this.useCalls++;
    setState(State.WAIT_RECEIPT);
    clearQueuedDirectional();
  }

  public void clearRejectedCandidates() {
    rejectedCandidates.clear();
  }

  public void rejectActiveCandidate(String reason) {
    if (activeCandidate != null) rejectedCandidates.add(activeCandidate);
    this.lastReturnReason = reason;
    clearQueuedDirectional();
    this.lastAimAttempts = this.aimAttempts;
    this.aimAttempts = 0;
    this.brakeTicks = 0;
    this.settledTicks = 0;
    this.singlePulseRetries = 0;
    this.steppedBackForCoarseSpeed = false;
    setState(State.CHOOSE);
  }

  public void beginCandidate(
      CandidateKey key,
      double stanceX,
      double stanceZ,
      boolean edgeLean,
      boolean pureOutward,
      double refSurfaceY,
      List<PlatformPlan.Cell> walkRoute) {
    this.activeCandidate = key;
    this.activeTarget = key.target();
    this.activeAnchor = key.anchor();
    this.stanceX = stanceX;
    this.stanceZ = stanceZ;
    this.stanceEdgeLean = edgeLean;
    this.pureOutwardEdgeLean = pureOutward;
    this.activeRefY = refSurfaceY;
    this.route = new ArrayDeque<>(walkRoute);
    this.hopTicks = 0;
    this.routeTotalTicks = 0;
    this.brakeTicks = 0;
    this.settledTicks = 0;
    this.aimAttempts = 0;
    this.singlePulseRetries = 0;
    this.steppedBackForCoarseSpeed = false;
    this.airborneStepDownTicks = 0;
    this.activeTransition = null;
    clearQueuedDirectional();
    setState(State.CROUCH_ARM);
  }

  public void enterDelay() {
    this.delayTicks = 0;
    this.activeCandidate = null;
    this.activeTarget = null;
    this.activeAnchor = null;
    this.activeTransition = null;
    clearQueuedDirectional();
    setState(State.PREPARE);
  }

  public void enterRetreat(
      RetreatMode mode,
      String code,
      String reason,
      double x,
      double z,
      java.util.function.Predicate<PlatformPlan.Cell> confirmedSolid) {
    clearQueuedDirectional();
    this.retreatMode = mode;
    this.retreatCode = code;
    this.retreatReason = reason;
    this.lastReturnReason = code + ":" + reason;
    if (this.state != State.SAFE_RETREAT) {
      this.retreatTicks = 0;
    }
    this.settledTicks = 0;
    PlatformPlan.Cell current = new PlatformPlan.Cell((int) Math.floor(x), (int) Math.floor(z));
    PlatformPlan.Cell goal =
        (lastSafeCell != null && confirmedSolid.test(lastSafeCell))
            ? lastSafeCell
            : (activeAnchor != null && confirmedSolid.test(activeAnchor) ? activeAnchor : current);
    List<PlatformPlan.Cell> path = PlatformPlan.verifiedRetreatPath(current, goal, confirmedSolid, 8);
    this.retreatRoute = new ArrayDeque<>(path);
    this.retreatCell = path.isEmpty() ? null : path.get(path.size() - 1);
    setState(State.SAFE_RETREAT);
  }

  public void clearQueuedDirectional() {
    queuedDirectional = false;
    queuedDirX = 0.0;
    queuedDirZ = 0.0;
    queuedAccel = 0.0;
  }

  private void setState(State next) {
    if (next != this.state) {
      this.lastPhase = this.state;
      this.state = next;
    }
  }

  private void recordTrace(WorldSnapshot w, String note) {
    if (traceRing.size() >= TRACE_RING_SIZE) traceRing.removeFirst();
    traceRing.addLast(
        new TickTrace(
            w.jobTick(),
            state,
            w.x(),
            w.y(),
            w.z(),
            w.vx(),
            w.vz(),
            w.onGround(),
            w.crouching(),
            w.shiftDown(),
            w.liveHitValid(),
            w.signedOutwardDist(),
            cellBudgetUsed(activeTarget),
            aimAttempts,
            preRiskLatched,
            note));
  }

  public PreAction preGuard(PreSnapshot s) {
    if (!s.active() || !s.authorized() || state == State.PREPARE || state == State.CHOOSE) {
      return PreAction.NONE;
    }
    double coastX = s.x() + PlatformPlan.coastDistance(s.vx(), s.drag());
    double coastZ = s.z() + PlatformPlan.coastDistance(s.vz(), s.drag());
    double coastMinArea =
        PlatformPlan.minAreaAlongSegment(
            s.x(),
            s.z(),
            coastX,
            coastZ,
            s.halfWidth(),
            s.refSurfaceY(),
            s.activeTransition(),
            s.confirmedSolid(),
            s.surfaceY());
    if (coastMinArea < MIN_COAST_AREA) {
      preRiskLatched = true;
      clearQueuedDirectional();
      return PreAction.LATCH_RISK;
    }
    if (queuedDirectional && queuedAccel > 0.0) {
      double len = Math.hypot(queuedDirX, queuedDirZ);
      if (len > 1e-6) {
        double ux = queuedDirX / len;
        double uz = queuedDirZ / len;
        double v0x = Math.abs(s.vx()) < 0.003 ? 0.0 : s.vx();
        double v0z = Math.abs(s.vz()) < 0.003 ? 0.0 : s.vz();
        double v1x = v0x + ux * queuedAccel;
        double v1z = v0z + uz * queuedAccel;
        double pushX = s.x() + v1x + PlatformPlan.coastDistance(v1x * s.drag(), s.drag());
        double pushZ = s.z() + v1z + PlatformPlan.coastDistance(v1z * s.drag(), s.drag());
        double pushMinArea =
            PlatformPlan.minAreaAlongSegment(
                s.x(),
                s.z(),
                pushX,
                pushZ,
                s.halfWidth(),
                s.refSurfaceY(),
                s.activeTransition(),
                s.confirmedSolid(),
                s.surfaceY());
        if (pushMinArea < MIN_PUSH_AREA) {
          clearQueuedDirectional();
          return PreAction.CANCEL_DIRECTIONAL;
        }
      }
    }
    return PreAction.NONE;
  }

  public Command stepPost(WorldSnapshot w) {
    if (!w.authorized()) {
      clearQueuedDirectional();
      recordTrace(w, "unauthorized");
      return Command.halt("BUILD_INTERRUPTED", "授权失效或人工接管，已立即释放输入");
    }
    if (w.fatalContext()) {
      clearQueuedDirectional();
      recordTrace(w, w.fatalCode());
      return Command.halt(w.fatalCode(), w.fatalReason());
    }
    if (w.flying() || w.inLiquid()) {
      clearQueuedDirectional();
      recordTrace(w, "flying_or_liquid");
      return Command.halt("BUILD_FOOTING", "飞行或流体状态不支持潜行搭桥，已释放输入");
    }
    boolean allowAirborne =
        state == State.WALK_ROUTE
            && w.stepDownActiveValid()
            && airborneStepDownTicks < MAX_STEP_DOWN_AIRBORNE_TICKS;
    if (!w.onGround()) {
      if (allowAirborne) {
        airborneStepDownTicks++;
      } else if (pendingTx == null) {
        clearQueuedDirectional();
        recordTrace(w, "airborne_drop");
        return Command.halt("BUILD_FOOTING", "离地或跌出已确认支撑面，已释放控制并停止");
      } else {
        if (w.txEvidence() != null && txMatches(w.txEvidence(), pendingTx)) {
          PendingTx settled = pendingTx;
          settleTx(settled);
          recordTrace(w, "tx_settled_airborne");
          return Command.halt(
              "BUILD_FOOTING", "待核实格已确认但玩家离地，已停止并释放控制（目标 " + settled.target() + "）");
        }
        clearQueuedDirectional();
        recordTrace(w, "airborne_with_pending_tx");
        return Command.halt(
            "BUILD_FOOTING",
            "玩家离地且存在未决放置 " + pendingTx.target() + "，立即交还控制且不重发");
      }
    } else {
      airborneStepDownTicks = 0;
    }

    if (pendingTx != null) {
      if (w.txEvidence() != null && txMatches(w.txEvidence(), pendingTx)) {
        PendingTx settled = pendingTx;
        settleTx(settled);
        recordTrace(w, "tx_settled");
        if (state == State.SAFE_RETREAT) {
          return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
        }
        return Command.settled(settled);
      }
      if (w.jobTick() - pendingTx.dispatchedTick() > RECEIPT_MAX_TICKS) {
        String tgt = pendingTx.target().toString();
        clearQueuedDirectional();
        recordTrace(w, "tx_timeout");
        return Command.halt(
            "BUILD_PLACE_UNCONFIRMED",
            "等待服务器方块与材料回执超过" + RECEIPT_MAX_TICKS + "刻（目标 " + tgt + "）；保留未决记录，不重发");
      }
      if (w.sneakFailed()) {
        clearQueuedDirectional();
        recordTrace(w, "sneak_failed_during_tx");
        return Command.halt(
            "SNEAK_UNAVAILABLE",
            "等待回执期间潜行失效（未决目标 " + pendingTx.target() + "），已停止新输入且不重发");
      }
    }

    boolean riskNow = preRiskLatched;
    preRiskLatched = false;
    if (riskNow && state != State.SAFE_RETREAT) {
      recordTrace(w, "risk_latched_retreat");
      enterRetreat(
          pendingTx != null ? RetreatMode.HALT : RetreatMode.RETRY,
          "BUILD_EDGE",
          "逐刻边缘保护触发，已保持潜行回退",
          w.x(),
          w.z(),
          w.confirmedSolid());
    }

    double hSpeedSq = w.vx() * w.vx() + w.vz() * w.vz();
    if (hSpeedSq < STOP_SPEED_SQ) settledTicks++;
    else settledTicks = 0;

    if (state != State.SAFE_RETREAT && state != State.PREPARE && state != State.CHOOSE) {
      if (++noProgressTicks > NO_PROGRESS_BUDGET_TICKS) {
        clearQueuedDirectional();
        recordTrace(w, "no_progress_timeout");
        return Command.halt("BUILD_NO_PROGRESS", "连续" + NO_PROGRESS_BUDGET_TICKS + "刻无已核实进度");
      }
    }

    return switch (state) {
      case PREPARE -> stepPrepare(w);
      case CHOOSE -> {
        clearQueuedDirectional();
        recordTrace(w, "choose");
        yield Command.simple(CommandKind.NEED_CHOOSE, w.shiftDown());
      }
      case CROUCH_ARM -> stepCrouchArm(w);
      case WALK_ROUTE -> stepWalkRoute(w);
      case POSITION -> stepPosition(w);
      case BRAKE -> stepBrake(w, hSpeedSq);
      case AIM -> stepAim(w, hSpeedSq);
      case WAIT_RECEIPT -> stepWaitReceipt(w);
      case SAFE_RETREAT -> stepRetreat(w, hSpeedSq);
    };
  }

  private boolean txMatches(TxEvidence ev, PendingTx tx) {
    if (!ev.serverBlockMatches() || !ev.clientBlockMatches()) return false;
    if (tx.creative()) return true;
    return ev.freshInventoryReceipt()
        && PlacementProof.accepted(true, true, true, tx.beforeCount(), ev.actualCount(), ev.confirmedCount());
  }

  private void settleTx(PendingTx tx) {
    completed.add(tx.target());
    placed++;
    pendingTx = null;
    noProgressTicks = 0;
    lastReturnReason = "tx_verified:" + tx.target();
    if (state == State.WAIT_RECEIPT) {
      enterDelay();
    }
  }

  private Command stepPrepare(WorldSnapshot w) {
    clearQueuedDirectional();
    if (pendingTx != null) {
      setState(State.WAIT_RECEIPT);
      recordTrace(w, "prepare_blocked_by_tx");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    if (!w.missingAirLeft()) {
      if (PlatformPlan.requiresSafeRetreat(w.x(), w.z(), w.halfWidth(), w.confirmedSolid())) {
        enterRetreat(RetreatMode.COMPLETE, "COMPLETE", "完成前退回实心格", w.x(), w.z(), w.confirmedSolid());
        recordTrace(w, "complete_retreat");
        return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
      }
      recordTrace(w, "complete");
      return Command.simple(CommandKind.RELEASE_AND_COMPLETE, false);
    }
    if (!w.hasHotbarMaterial()) {
      if (!w.hasAnyMaterial() || w.creative()) {
        if (PlatformPlan.requiresSafeRetreat(w.x(), w.z(), w.halfWidth(), w.confirmedSolid())) {
          enterRetreat(
              RetreatMode.HALT,
              "BUILD_MATERIAL",
              "材料不足；创造模式请先将普通材料放到快捷栏",
              w.x(),
              w.z(),
              w.confirmedSolid());
          recordTrace(w, "no_mat_retreat");
          return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
        }
        recordTrace(w, "no_mat");
        return Command.halt("BUILD_MATERIAL", "材料不足；创造模式请先将普通材料放到快捷栏");
      }
      if (PlatformPlan.requiresSafeRetreat(w.x(), w.z(), w.halfWidth(), w.confirmedSolid())) {
        enterRetreat(RetreatMode.REFILL, "REFILL", "补料前退回实心格", w.x(), w.z(), w.confirmedSolid());
        recordTrace(w, "refill_retreat");
        return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
      }
      recordTrace(w, "refill");
      return Command.simple(CommandKind.RELEASE_AND_REFILL, false);
    }
    if (delayTicks < delayMax) {
      delayTicks++;
      recordTrace(w, "post_delay");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, w.shiftDown());
    }
    recordTrace(w, "ready_to_choose");
    setState(State.CHOOSE);
    return Command.simple(CommandKind.NEED_CHOOSE, w.shiftDown());
  }

  private Command stepCrouchArm(WorldSnapshot w) {
    clearQueuedDirectional();
    if (w.sneakFailed()) {
      recordTrace(w, "sneak_failed");
      return Command.halt("SNEAK_UNAVAILABLE", "Sneak overlay not confirmed; no movement or placement sent");
    }
    if (!w.sneakReady() || !w.crouching() || !w.shiftDown()) {
      recordTrace(w, "arming_sneak");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    setState(route.isEmpty() ? State.POSITION : State.WALK_ROUTE);
    recordTrace(w, "sneak_armed");
    return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
  }

  private Command stepWalkRoute(WorldSnapshot w) {
    if (w.sneakFailed()) {
      clearQueuedDirectional();
      return Command.halt("SNEAK_UNAVAILABLE", "潜行覆盖失效，已停止移动");
    }
    if (route.isEmpty()) {
      clearQueuedDirectional();
      activeTransition = null;
      setState(State.POSITION);
      recordTrace(w, "route_done");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    if (++routeTotalTicks > ROUTE_TOTAL_BUDGET_TICKS) {
      clearQueuedDirectional();
      enterRetreat(RetreatMode.HALT, "BUILD_STUCK", "接近路径总耗时超过" + ROUTE_TOTAL_BUDGET_TICKS + "刻", w.x(), w.z(), w.confirmedSolid());
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    if (++hopTicks > ROUTE_HOP_BUDGET_TICKS) {
      clearQueuedDirectional();
      enterRetreat(RetreatMode.HALT, "BUILD_STUCK", "单跳潜行超过" + ROUTE_HOP_BUDGET_TICKS + "刻", w.x(), w.z(), w.confirmedSolid());
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    PlatformPlan.Cell next = route.peekFirst();
    if (!w.confirmedSolid().test(next)) {
      clearQueuedDirectional();
      enterRetreat(RetreatMode.HALT, "BUILD_PATH_CHANGED", "路径方块发生变化", w.x(), w.z(), w.confirmedSolid());
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    PlatformPlan.Cell curCell = new PlatformPlan.Cell((int) Math.floor(w.x()), (int) Math.floor(w.z()));
    double toY = w.surfaceY().applyAsDouble(next);
    double curStepDrop = w.y() - toY;
    boolean elevatedAboveNext = w.onGround() && curStepDrop >= 0.45 && curStepDrop <= 0.55;
    if (!w.onGround()
        && activeTransition != null
        && activeTransition.kind() == PlatformPlan.StepKind.STEP_DOWN_HALF) {
      // Keep the active step-down transition intact while airborne until landing.
    } else if (elevatedAboveNext) {
      PlatformPlan.Cell highAnchor =
          findHighFootprintAnchor(
              next, w.x(), w.z(), w.halfWidth(), w.y(), w.confirmedSolid(), w.surfaceY());
      PlatformPlan.Cell stepTarget = next;
      double stepToY = toY;
      if (highAnchor == null
          && w.confirmedSolid().test(curCell)
          && w.y() - w.surfaceY().applyAsDouble(curCell) >= 0.45
          && w.y() - w.surfaceY().applyAsDouble(curCell) <= 0.55) {
        highAnchor =
            findHighFootprintAnchor(
                curCell, w.x(), w.z(), w.halfWidth(), w.y(), w.confirmedSolid(), w.surfaceY());
        stepTarget = curCell;
        stepToY = w.surfaceY().applyAsDouble(curCell);
      }
      if (highAnchor != null) {
        double highY = w.surfaceY().applyAsDouble(highAnchor);
        activeTransition =
            PlatformPlan.classifyStep(highAnchor, stepTarget, true, true, highY, stepToY, 0.6, true);
        activeRefY = highY;
      } else if (!curCell.equals(next)) {
        double fromY = w.confirmedSolid().test(curCell) ? w.surfaceY().applyAsDouble(curCell) : w.refSurfaceY();
        activeTransition =
            PlatformPlan.classifyStep(
                curCell, next, w.confirmedSolid().test(curCell), true, fromY, toY, 0.6, true);
        if (activeTransition.kind() == PlatformPlan.StepKind.BLOCKED) {
          clearQueuedDirectional();
          enterRetreat(RetreatMode.HALT, "BUILD_PATH_HEIGHT", "路径高差不安全", w.x(), w.z(), w.confirmedSolid());
          return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
        }
        if (activeTransition.kind() == PlatformPlan.StepKind.STEP_DOWN_HALF) {
          activeRefY = fromY;
        }
      }
    } else if (!curCell.equals(next)) {
      double fromY = w.confirmedSolid().test(curCell) ? w.surfaceY().applyAsDouble(curCell) : w.refSurfaceY();
      activeTransition =
          PlatformPlan.classifyStep(
              curCell, next, w.confirmedSolid().test(curCell), true, fromY, toY, 0.6, true);
      if (activeTransition.kind() == PlatformPlan.StepKind.BLOCKED) {
        clearQueuedDirectional();
        enterRetreat(RetreatMode.HALT, "BUILD_PATH_HEIGHT", "路径高差不安全", w.x(), w.z(), w.confirmedSolid());
        return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
      }
      if (activeTransition.kind() == PlatformPlan.StepKind.STEP_DOWN_HALF) {
        activeRefY = fromY;
      }
    } else if (w.onGround()) {
      markLastSafe(next);
      activeRefY = toY;
      activeTransition = null;
    }
    double tx = next.x() + 0.5;
    double tz = next.z() + 0.5;
    double dist = Math.hypot(tx - w.x(), tz - w.z());
    if (dist < 0.16 && w.onGround() && Math.abs(w.y() - toY) <= 0.05) {
      route.removeFirst();
      markLastSafe(next);
      activeRefY = w.surfaceY().applyAsDouble(next);
      activeTransition = null;
      hopTicks = 0;
      clearQueuedDirectional();
      recordTrace(w, "hop_arrived");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    double drag = PlatformPlan.groundDrag(w.blockFriction());
    double accel = PlatformPlan.groundAccel(w.baseMoveSpeed(), w.blockFriction(), w.sneakScale());
    if (accel <= 0.0) {
      clearQueuedDirectional();
      return Command.halt("BUILD_MOVEMENT_BLOCKED", "当前潜行移动系数为0或无效，无法推进");
    }
    double dx = tx - w.x(), dz = tz - w.z();
    double stepX = tx, stepZ = tz;
    if (Math.abs(dx) > 0.15 && Math.abs(dz) > 0.15) {
      if (Math.abs(dx) >= Math.abs(dz)) stepZ = w.z();
      else stepX = w.x();
    }
    double gdx = stepX - w.x(), gdz = stepZ - w.z();
    double glen = Math.hypot(gdx, gdz);
    if (glen < 1e-4) {
      clearQueuedDirectional();
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    queueDirectional(gdx / glen, gdz / glen, accel);
    double vAlong = (w.vx() * gdx + w.vz() * gdz) / glen;
    double stopAhead = PlatformPlan.predictNextAndCoast(vAlong, accel, drag);
    double nx = w.x() + (gdx / glen) * stopAhead;
    double nz = w.z() + (gdz / glen) * stopAhead;
    double refForSeg =
        activeTransition != null && activeTransition.kind() == PlatformPlan.StepKind.STEP_DOWN_HALF
            ? activeTransition.fromY()
            : w.refSurfaceY();
    double minArea =
        PlatformPlan.minAreaAlongSegment(
            w.x(), w.z(), nx, nz, w.halfWidth(), refForSeg, activeTransition, w.confirmedSolid(), w.surfaceY());
    if (minArea < MIN_PUSH_AREA) {
      clearQueuedDirectional();
      recordTrace(w, "route_brake_margin");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    recordTrace(w, "walk_route");
    return Command.move(stepX, stepZ);
  }

  private static PlatformPlan.Cell findHighFootprintAnchor(
      PlatformPlan.Cell target,
      double x,
      double z,
      double halfWidth,
      double playerY,
      java.util.function.Predicate<PlatformPlan.Cell> confirmedSolid,
      java.util.function.ToDoubleFunction<PlatformPlan.Cell> surfaceY) {
    PlatformPlan.Cell best = null;
    double bestOverlap = 0.0;
    for (int bx = (int) Math.floor(x - halfWidth); bx <= (int) Math.floor(x + halfWidth); bx++) {
      for (int bz = (int) Math.floor(z - halfWidth); bz <= (int) Math.floor(z + halfWidth); bz++) {
        PlatformPlan.Cell c = new PlatformPlan.Cell(bx, bz);
        if (Math.abs(c.x() - target.x()) + Math.abs(c.z() - target.z()) != 1) continue;
        if (!confirmedSolid.test(c)) continue;
        double sy = surfaceY.applyAsDouble(c);
        if (Math.abs(sy - playerY) > 0.05) continue;
        double ov = PlatformPlan.overlap(x, z, halfWidth, c);
        if (ov > bestOverlap) {
          bestOverlap = ov;
          best = c;
        }
      }
    }
    return best;
  }

  private int chargeCellBudget() {
    if (activeTarget == null) return 0;
    int used = cellBudgets.getOrDefault(activeTarget, 0) + 1;
    cellBudgets.put(activeTarget, used);
    return used;
  }

  private Command stepPosition(WorldSnapshot w) {
    if (w.sneakFailed()) {
      clearQueuedDirectional();
      return Command.halt("SNEAK_UNAVAILABLE", "潜行覆盖失效，已停止推进");
    }
    if (w.targetOccupied()) {
      clearQueuedDirectional();
      return Command.halt("BUILD_TARGET_CHANGED", "目标格已被占用");
    }
    if (!w.anchorWalkable()) {
      clearQueuedDirectional();
      enterRetreat(RetreatMode.RETRY, "BUILD_SUPPORT_CHANGED", "锚点支撑发生变化", w.x(), w.z(), w.confirmedSolid());
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    int used = chargeCellBudget();
    if (used > CELL_BUDGET_TICKS) {
      clearQueuedDirectional();
      recordTrace(w, "cell_timeout_pos");
      return timeoutOrRetreat(w, "BUILD_CELL_TIMEOUT", "单格局部定位超过" + CELL_BUDGET_TICKS + "刻");
    }
    double drag = PlatformPlan.groundDrag(w.blockFriction());
    double accel = PlatformPlan.groundAccel(w.baseMoveSpeed(), w.blockFriction(), w.sneakScale());
    if (accel <= 0.0) {
      clearQueuedDirectional();
      return Command.halt("BUILD_MOVEMENT_BLOCKED", "当前潜行移动系数为0或无效，无法推进");
    }

    double coastX = w.x() + PlatformPlan.coastDistance(w.vx(), drag);
    double coastZ = w.z() + PlatformPlan.coastDistance(w.vz(), drag);
    double coastMinArea =
        PlatformPlan.minAreaAlongSegment(
            w.x(), w.z(), coastX, coastZ, w.halfWidth(), w.refSurfaceY(), null, w.confirmedSolid(), w.surfaceY());
    boolean coastSafe = coastMinArea >= MIN_COAST_AREA;

    if (w.liveHitValid() && coastSafe && PlatformPlan.hasClickMargin(pureOutwardEdgeLean, w.signedOutwardDist())) {
      clearQueuedDirectional();
      brakeTicks = 0;
      settledTicks = 0;
      setState(State.BRAKE);
      recordTrace(w, "pos_hit_ready_brake");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }

    double dx = stanceX - w.x();
    double dz = stanceZ - w.z();
    double dist = Math.hypot(dx, dz);
    if (dist < 0.06) {
      clearQueuedDirectional();
      brakeTicks = 0;
      settledTicks = 0;
      setState(State.BRAKE);
      recordTrace(w, "pos_reached_brake");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    double ux = dx / dist;
    double uz = dz / dist;
    double vAlong = w.vx() * ux + w.vz() * uz;
    double coastAlong = PlatformPlan.coastDistance(vAlong, drag);
    double pushAlong = PlatformPlan.predictNextAndCoast(vAlong, accel, drag);
    double pushX = w.x() + ux * pushAlong;
    double pushZ = w.z() + uz * pushAlong;
    double pushMinArea =
        PlatformPlan.minAreaAlongSegment(
            w.x(), w.z(), pushX, pushZ, w.halfWidth(), w.refSurfaceY(), null, w.confirmedSolid(), w.surfaceY());

    if (!stanceEdgeLean && coastAlong >= dist - 0.02) {
      clearQueuedDirectional();
      brakeTicks = 0;
      settledTicks = 0;
      setState(State.BRAKE);
      recordTrace(w, "pos_coast_to_interior_brake");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    if (pushMinArea < MIN_PUSH_AREA) {
      clearQueuedDirectional();
      brakeTicks = 0;
      settledTicks = 0;
      setState(State.BRAKE);
      recordTrace(w, "pos_push_unsafe_brake");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    if (pureOutwardEdgeLean && w.liveHitValid() && w.signedOutwardDist() + coastAlong >= 0.04) {
      clearQueuedDirectional();
      brakeTicks = 0;
      settledTicks = 0;
      setState(State.BRAKE);
      recordTrace(w, "pos_coast_to_margin_brake");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    if (pureOutwardEdgeLean
        && w.liveHitValid()
        && w.signedOutwardDist() >= -0.02
        && w.signedOutwardDist() + pushAlong > 0.14) {
      clearQueuedDirectional();
      brakeTicks = 0;
      settledTicks = 0;
      setState(State.BRAKE);
      recordTrace(w, "pos_avoid_overshoot_brake");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }

    queueDirectional(ux, uz, accel);
    recordTrace(w, "pos_push");
    return Command.move(stanceX, stanceZ);
  }

  private Command stepBrake(WorldSnapshot w, double hSpeedSq) {
    clearQueuedDirectional();
    int used = chargeCellBudget();
    if (used > CELL_BUDGET_TICKS) {
      recordTrace(w, "cell_timeout_brake");
      return timeoutOrRetreat(w, "BUILD_CELL_TIMEOUT", "单格制动超过" + CELL_BUDGET_TICKS + "刻");
    }
    brakeTicks++;
    if (settledTicks >= 2) {
      if (w.liveHitValid() && PlatformPlan.hasClickMargin(pureOutwardEdgeLean, w.signedOutwardDist())) {
        aimAttempts = 0;
        setState(State.AIM);
        recordTrace(w, "brake_settled_to_aim");
        return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
      }
      if (pureOutwardEdgeLean && w.signedOutwardDist() < 0.04) {
        double drag = PlatformPlan.groundDrag(w.blockFriction());
        double accel = PlatformPlan.groundAccel(w.baseMoveSpeed(), w.blockFriction(), w.sneakScale());
        double dx = stanceX - w.x();
        double dz = stanceZ - w.z();
        double dist = Math.hypot(dx, dz);
        if (dist > 1e-4 && singlePulseRetries < 3) {
          boolean canPulse =
              PlatformPlan.canSafeSinglePulseReach(
                  w.signedOutwardDist(),
                  0.0,
                  accel,
                  drag,
                  w.x(),
                  w.z(),
                  dx,
                  dz,
                  w.halfWidth(),
                  w.refSurfaceY(),
                  MIN_PUSH_AREA,
                  w.confirmedSolid(),
                  w.surfaceY());
          if (canPulse) {
            singlePulseRetries++;
            queueDirectional(dx / dist, dz / dist, accel);
            setState(State.POSITION);
            recordTrace(w, "brake_single_pulse");
            return Command.move(stanceX, stanceZ);
          }
        }
        if (!steppedBackForCoarseSpeed && activeAnchor != null && activeTarget != null && stepBackTried.add(activeTarget)) {
          steppedBackForCoarseSpeed = true;
          int ox = activeTarget.x() - activeAnchor.x();
          int oz = activeTarget.z() - activeAnchor.z();
          double backX = activeAnchor.x() + 0.5 - ox * 0.08;
          double backZ = activeAnchor.z() + 0.5 - oz * 0.08;
          if (PlatformPlan.isSafelyInsideCell(backX, backZ, activeAnchor)) {
            double bdx = backX - w.x(), bdz = backZ - w.z();
            double bdist = Math.hypot(bdx, bdz);
            if (bdist > 0.06) {
              queueDirectional(bdx / bdist, bdz / bdist, accel);
              setState(State.POSITION);
              recordTrace(w, "brake_coarse_stepback");
              return Command.move(backX, backZ);
            }
          }
        }
      }
      rejectActiveCandidate("brake_settled_no_valid_hit");
      recordTrace(w, "brake_reject_cand");
      return Command.simple(CommandKind.NEED_CHOOSE, true);
    }
    if (brakeTicks >= BRAKE_MAX_TICKS) {
      rejectActiveCandidate("brake_timeout");
      recordTrace(w, "brake_timeout");
      return Command.simple(CommandKind.NEED_CHOOSE, true);
    }
    recordTrace(w, "braking");
    return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
  }

  private Command stepAim(WorldSnapshot w, double hSpeedSq) {
    clearQueuedDirectional();
    int used = chargeCellBudget();
    if (used > CELL_BUDGET_TICKS) {
      recordTrace(w, "cell_timeout_aim");
      return timeoutOrRetreat(w, "BUILD_CELL_TIMEOUT", "单格瞄准超过" + CELL_BUDGET_TICKS + "刻");
    }
    if (w.sneakFailed()) {
      return Command.halt("SNEAK_UNAVAILABLE", "瞄准期间潜行失效");
    }
    if (w.targetOccupied()) {
      return Command.halt("BUILD_TARGET_CHANGED", "瞄准期间目标格被占用");
    }
    if (!w.anchorWalkable()) {
      enterRetreat(RetreatMode.RETRY, "BUILD_SUPPORT_CHANGED", "瞄准期间支撑变化", w.x(), w.z(), w.confirmedSolid());
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    if (hSpeedSq >= STOP_SPEED_SQ
        || !w.liveHitValid()
        || !PlatformPlan.hasClickMargin(pureOutwardEdgeLean, w.signedOutwardDist())) {
      brakeTicks = 0;
      settledTicks = 0;
      setState(State.BRAKE);
      recordTrace(w, "aim_lost_stability_to_brake");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    if (aimAttempts >= AIM_MAX_CALLS) {
      rejectActiveCandidate("aim_max_calls");
      recordTrace(w, "aim_max_calls");
      return timeoutOrRetreat(w, "BUILD_AIM_TIMEOUT", "瞄准达" + AIM_MAX_CALLS + "次上限未收敛");
    }
    aimAttempts++;
    if (w.aimConverged() && w.canDispatchNow() && pendingTx == null) {
      recordTrace(w, "aim_dispatch");
      return Command.simple(CommandKind.DISPATCH_PLACE, true);
    }
    recordTrace(w, "aiming");
    return Command.simple(CommandKind.AIM_AND_CHECK, true);
  }

  private Command stepWaitReceipt(WorldSnapshot w) {
    clearQueuedDirectional();
    recordTrace(w, "wait_receipt");
    return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
  }

  private Command stepRetreat(WorldSnapshot w, double hSpeedSq) {
    clearQueuedDirectional();
    retreatTicks++;
    PlatformPlan.Cell curCell =
        retreatCell != null && PlatformPlan.isSafelyInsideCell(w.x(), w.z(), retreatCell)
            ? retreatCell
            : null;
    boolean insideSafe =
        curCell != null
            && w.confirmedSolid().test(curCell)
            && !PlatformPlan.requiresSafeRetreat(w.x(), w.z(), w.halfWidth(), w.confirmedSolid());
    boolean physicallySettled = w.onGround() && insideSafe && settledTicks >= 2;
    if (physicallySettled) {
      if (pendingTx != null) {
        recordTrace(w, "retreat_settled_pending_tx");
        return Command.halt(
            "BUILD_PENDING_TX_AFTER_RETREAT",
            "已退回安全格，但放置 " + pendingTx.target() + " 仍未决；停止且不重发");
      }
      RetreatMode mode = retreatMode;
      String code = retreatCode;
      String reason = retreatReason;
      retreatMode = RetreatMode.NONE;
      retreatTicks = 0;
      if (mode == RetreatMode.REFILL) {
        setState(State.PREPARE);
        recordTrace(w, "retreat_to_refill");
        return Command.simple(CommandKind.RELEASE_AND_REFILL, false);
      }
      if (mode == RetreatMode.COMPLETE) {
        recordTrace(w, "retreat_to_complete");
        return Command.simple(CommandKind.RELEASE_AND_COMPLETE, false);
      }
      if (mode == RetreatMode.RETRY) {
        rejectActiveCandidate("retreat_retry:" + reason);
        recordTrace(w, "retreat_to_retry");
        return Command.simple(CommandKind.NEED_CHOOSE, true);
      }
      recordTrace(w, "retreat_halt");
      return Command.halt(code, reason);
    }
    if (retreatTicks >= RETREAT_MAX_TICKS) {
      recordTrace(w, "retreat_unsettled_timeout");
      return Command.halt(
          "BUILD_RETREAT_UNSETTLED",
          "回退" + RETREAT_MAX_TICKS + "刻仍未在安全格停稳"
              + (pendingTx != null ? "（未决目标 " + pendingTx.target() + "）" : "")
              + "；释放控制请求人工接管");
    }
    if (retreatTicks >= RETREAT_MAX_TICKS - RETREAT_BRAKE_RESERVE_TICKS) {
      recordTrace(w, "retreat_reserve_brake");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    if (retreatRoute.isEmpty() || retreatCell == null || !w.confirmedSolid().test(retreatCell)) {
      recordTrace(w, "retreat_no_safe_route");
      return Command.halt(
          "BUILD_RETREAT_UNSETTLED",
          "无已核实安全退路"
              + (pendingTx != null ? "（未决目标 " + pendingTx.target() + "）" : "")
              + "；已撤方向输入并请求人工接管");
    }
    PlatformPlan.Cell next = retreatRoute.peekFirst();
    if (!w.confirmedSolid().test(next)) {
      recordTrace(w, "retreat_step_vanished");
      return Command.halt("BUILD_RETREAT_UNSETTLED", "退路格不再确认安全，停止并交还控制");
    }
    double tx = next.x() + 0.5;
    double tz = next.z() + 0.5;
    if (PlatformPlan.isSafelyInsideCell(w.x(), w.z(), next) && retreatRoute.size() > 1) {
      retreatRoute.removeFirst();
      next = retreatRoute.peekFirst();
      tx = next.x() + 0.5;
      tz = next.z() + 0.5;
    }
    double dx = tx - w.x(), dz = tz - w.z();
    double dist = Math.hypot(dx, dz);
    double drag = PlatformPlan.groundDrag(w.blockFriction());
    double accel = PlatformPlan.groundAccel(w.baseMoveSpeed(), w.blockFriction(), w.sneakScale());
    if (dist < 0.08 || accel <= 0.0) {
      recordTrace(w, "retreat_brake_center");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    double vAlong = (w.vx() * dx + w.vz() * dz) / dist;
    if (PlatformPlan.coastDistance(vAlong, drag) >= dist - 0.02) {
      recordTrace(w, "retreat_coast_center");
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    queueDirectional(dx / dist, dz / dist, accel);
    recordTrace(w, "retreating");
    return Command.move(tx, tz);
  }

  private Command timeoutOrRetreat(WorldSnapshot w, String code, String reason) {
    if (PlatformPlan.requiresSafeRetreat(w.x(), w.z(), w.halfWidth(), w.confirmedSolid())) {
      enterRetreat(RetreatMode.HALT, code, reason, w.x(), w.z(), w.confirmedSolid());
      return Command.simple(CommandKind.STILL_KEEP_SNEAK, true);
    }
    return Command.halt(code, reason);
  }

  private void queueDirectional(double ux, double uz, double accel) {
    this.queuedDirectional = true;
    this.queuedDirX = ux;
    this.queuedDirZ = uz;
    this.queuedAccel = accel;
  }

  public String diagnosticSummary(double x, double y, double z, double vx, double vz) {
    return "last_phase="
        + lastPhase
        + ",phase="
        + state
        + ",target="
        + (activeTarget == null ? "none" : activeTarget)
        + ",anchor="
        + (activeAnchor == null ? "none" : activeAnchor)
        + ",pos=("
        + String.format(Locale.ROOT, "%.2f,%.2f,%.2f", x, y, z)
        + "),vel=("
        + String.format(Locale.ROOT, "%.4f,%.4f", vx, vz)
        + "),cell_used="
        + cellBudgetUsed(activeTarget)
        + ",aim_calls="
        + aimAttempts
        + ",use_calls="
        + useCalls
        + ",rejected="
        + rejectedCandidates.size()
        + (pendingTx != null ? ",pending_tx=" + pendingTx.target() : "")
        + (lastReturnReason.isEmpty() ? "" : ",reason=" + lastReturnReason);
  }
}
