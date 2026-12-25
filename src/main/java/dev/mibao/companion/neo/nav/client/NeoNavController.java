package dev.mibao.companion.neo.nav.client;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import dev.mibao.companion.Agent;
import dev.mibao.companion.FlightProtectionPolicy;
import dev.mibao.companion.FollowControl;
import dev.mibao.companion.NavigationEngine;
import dev.mibao.companion.Navigator;
import dev.mibao.companion.Reach;
import dev.mibao.companion.neo.follow.NeoFollowController;
import dev.mibao.companion.neo.input.InputControl;
import dev.mibao.companion.neo.nav.core.ArrayNavSnapshot;
import dev.mibao.companion.neo.nav.core.EdgeBlacklist;
import dev.mibao.companion.neo.nav.core.MoveAction;
import dev.mibao.companion.neo.nav.core.NavBotState;
import dev.mibao.companion.neo.nav.core.NavContext;
import dev.mibao.companion.neo.nav.core.NavControlCommand;
import dev.mibao.companion.neo.nav.core.NavExecutorPolicy;
import dev.mibao.companion.neo.nav.core.NavGoal;
import dev.mibao.companion.neo.nav.core.NavMoveModel;
import dev.mibao.companion.neo.nav.core.NavPath;
import dev.mibao.companion.neo.nav.core.NavPlanner;
import dev.mibao.companion.neo.nav.core.NavPos;
import dev.mibao.companion.neo.nav.core.NavSnapshot;
import dev.mibao.companion.neo.nav.core.PlanStatus;
import dev.mibao.companion.VirtualInput;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import net.minecraft.world.level.BlockGetter;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.MovementInputUpdateEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Client adapter implementing {@link NavigationEngine} for the clean-room {@code "neonav"}
 * engine.
 *
 * <p>Synchronous {@link ArrayNavSnapshot} capture runs in &lt;1ms on the client thread; A*
 * planning and lookahead path splicing run asynchronously on a single daemon thread.
 */
public final class NeoNavController implements NavigationEngine, AutoCloseable {
  public enum Phase {
    IDLE,
    PLANNING,
    MOVING,
    OPEN_PASSAGE,
    ARRIVED,
    FAILED,
    CANCELLED,
    STOPPED
  }

  private static final int OPEN_PASSAGE_MAX_WAIT_TICKS = 40;
  private static final int OPEN_PASSAGE_RETRY_COOLDOWN = 5;
  private static final int SPLICE_RETRY_COOLDOWN_TICKS = 20;
  private static final int MAX_PARTIAL_TAIL_RETRIES = 5;
  private static final int MAX_TOUCHDOWN_TICKS = 80;

  private static volatile NeoNavController sharedInstance;
  private static volatile boolean aerialAbortPending;
  private static volatile String aerialAbortReason = "";

  public static boolean isAerialAbortActive() {
    return aerialAbortPending;
  }

  public static String consumeAerialAbort() {
    if (!aerialAbortPending) {
      return "";
    }
    String reason = aerialAbortReason;
    aerialAbortPending = false;
    aerialAbortReason = "";
    return reason;
  }

  public static void clearAerialAbort() {
    aerialAbortPending = false;
    aerialAbortReason = "";
  }

  public static void guardAerialIfActive() {
    if (NavigationEngine.activeEngine() instanceof NeoNavController neo) {
      neo.checkAerialGuard();
    }
  }

  public static FlightProtectionPolicy.Decision evaluateGroundAerialGuard(
      boolean authorizedFlightMode,
      boolean flying,
      boolean fallFlying,
      boolean onGround,
      double currentY,
      double startY,
      int airborneTicks,
      boolean inWaterOrClimbable) {
    if (authorizedFlightMode) {
      return FlightProtectionPolicy.Decision.NONE;
    }
    return FlightProtectionPolicy.evaluate(
        new FlightProtectionPolicy.Observation(
            flying,
            fallFlying,
            onGround,
            false,
            true,
            currentY - startY,
            airborneTicks,
            inWaterOrClimbable));
  }

  public static synchronized NeoNavController shared() {
    if (sharedInstance == null || sharedInstance.closed.get()) {
      sharedInstance = new NeoNavController(true, false);
    }
    return sharedInstance;
  }

  private final boolean busRegistered;
  private final boolean forceAvailable;
  private final ExecutorService plannerExecutor;
  private final NavPlanner planner = new NavPlanner();
  private final NavExecutorPolicy policy = new NavExecutorPolicy();
  private final EdgeBlacklist blacklist = new EdgeBlacklist();

  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final AtomicBoolean running = new AtomicBoolean(false);
  private final AtomicBoolean cancelled = new AtomicBoolean(false);
  private final AtomicBoolean replanInFlight = new AtomicBoolean(false);
  private final AtomicBoolean spliceInFlight = new AtomicBoolean(false);
  private final AtomicLong sessionSeq = new AtomicLong(0L);
  private volatile long cancelledSession;
  private final AtomicLong planSeq = new AtomicLong(0L);
  private final Object commitLock = new Object();
  private final AtomicReference<NavPath> activePath = new AtomicReference<>();

  private volatile AtomicBoolean currentPlanCancel = new AtomicBoolean(false);
  private volatile Phase phase = Phase.IDLE;
  private volatile String lastReason = "idle";
  private volatile int lastNodesExpanded = 0;
  private volatile NavContext lastContext;

  private final Consumer<ClientTickEvent.Pre> tickListener = this::tick;
  private final Consumer<MovementInputUpdateEvent> movementListener = this::movement;
  private final Consumer<ClientPlayerNetworkEvent.LoggingOut> logoutListener = this::logout;

  private LocalPlayer playerRef;
  private ClientLevel levelRef;
  private BlockPos targetPos;
  private NavGoal activeGoal;
  private ArrayNavSnapshot activeSnapshot;
  private NavControlCommand lastCmd;

  private boolean armedMode;
  private long leaseEpoch;
  private boolean holdsLease;
  private long virtualInputToken;
  private Set<Integer> virtualInputKeys = Set.of();
  private final String virtualInputOwner = "NeoNav:" + java.util.UUID.randomUUID();
  private boolean ownedFlight;
  private boolean ownedSprint;
  private boolean hadFlightPermission;
  private boolean authorizedFlightMode;
  private double groundStartY;
  private int groundAirborneTicks;
  private int ticksSinceJumpRelease = 100;
  private boolean prevJumpInputSent;
  private long lastGuardGameTick = Long.MIN_VALUE;
  private boolean hasExplicitGoalOverride;
  private volatile int replanCount;
  private volatile int spliceCount;
  private boolean hoverGoal;
  private boolean awaitingTouchdown;
  private int touchdownTicks;
  private boolean touchdownRetryDone;
  private int partialWaitRetries;
  private float aimOverrideYaw = Float.NaN;
  private float aimOverridePitch = Float.NaN;
  private int openPassageTicks;
  private int openPassageCooldown;
  private long nextSpliceAllowedTick;
  private final Set<BlockPos> triedIronTriggers = new HashSet<>();
  private BlockPos lastClickedIronTrigger;

  public NeoNavController() {
    this(true, false);
  }

  NeoNavController(boolean registerBusListeners) {
    this(registerBusListeners, false);
  }

  NeoNavController(boolean registerBusListeners, boolean forceAvailable) {
    this.busRegistered = registerBusListeners;
    this.forceAvailable = forceAvailable;
    this.plannerExecutor =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "NeoNav-Planner");
              t.setDaemon(true);
              return t;
            });
    if (registerBusListeners) {
      NeoForge.EVENT_BUS.addListener(tickListener);
      NeoForge.EVENT_BUS.addListener(movementListener);
      NeoForge.EVENT_BUS.addListener(logoutListener);
    }
  }

  @Override
  public String id() {
    return "neonav";
  }

  @Override
  public boolean available() {
    return forceAvailable || "neonav".equals(NavigationEngine.configured());
  }

  public boolean availableWhenForced() {
    return true;
  }

  public Phase phase() {
    return phase;
  }

  public String detail() {
    return lastReason;
  }

  @Override
  public boolean start(BlockPos target) {
    return start(target, null);
  }

  public boolean start(BlockPos target, NavGoal goalOverride) {
    if (!available()) {
      return false;
    }
    return startInternal(target, goalOverride, false);
  }

  /**
   * Starts 3D flight navigation on the shared controller regardless of configured ground engine,
   * provided the player currently holds flight capability.
   */
  public boolean startFlight(BlockPos target, NavGoal goalOverride) {
    return startInternal(target, goalOverride, true);
  }

  private boolean startInternal(BlockPos target, NavGoal goalOverride, boolean flightBypass) {
    if (target == null) {
      return false;
    }
    Minecraft mc = Minecraft.getInstance();
    if (mc == null || mc.player == null || mc.level == null) {
      return false;
    }
    if (mc.gui.screen() != null || !Navigator.motionAllowed()) {
      return false;
    }
    boolean canFly = ChunkNavSnapshotBuilder.hasFlightCapability(mc.player);
    if (flightBypass && !canFly) {
      return false;
    }
    boolean armed = InputControl.isArmed();
    if (!Agent.enabled && !armed) {
      return false;
    }

    NeoFollowController.stopForNavigation();
    FollowControl.suspend(flightBypass ? "flight nav takeover" : "neonav takeover");
    stopInternal(Phase.IDLE, "restarting");

    LocalPlayer player = mc.player;
    ClientLevel level = mc.level;
    int radius =
        level.hasChunkAt(target)
            ? ChunkNavSnapshotBuilder.DEFAULT_CHUNK_RADIUS
            : Math.min(
                ChunkNavSnapshotBuilder.MAX_CHUNK_RADIUS,
                ChunkNavSnapshotBuilder.DEFAULT_CHUNK_RADIUS + 1);
    ArrayNavSnapshot snap =
        ChunkNavSnapshotBuilder.capture(level, player.blockPosition(), target, radius);
    NavContext ctx =
        ChunkNavSnapshotBuilder.captureContext(mc, blacklist).withYBounds(snap.minY(), snap.maxY());
    NavGoal goal;
    if (goalOverride != null) {
      goal = goalOverride;
    } else {
      boolean targetGrounded =
          target.getY() - 1 >= ctx.minY()
              && NavMoveModel.isStandableFloor(snap, target.getX(), target.getY() - 1, target.getZ());
      goal =
          targetGrounded
              ? new NavGoal.GroundedNearBlock(target.getX(), target.getY(), target.getZ(), 1, 0)
              : new NavGoal.NearBlock(target.getX(), target.getY(), target.getZ(), 1, 0);
    }

    BlockPos startBlock = resolveStartCell(player, snap, ctx);
    long startKey = NavPos.pack(startBlock.getX(), startBlock.getY(), startBlock.getZ());
    boolean startFlying = player.getAbilities().flying && !player.onGround();

    this.playerRef = player;
    this.levelRef = level;
    this.targetPos = target.immutable();
    this.activeGoal = goal;
    this.hasExplicitGoalOverride = goalOverride != null;
    this.hoverGoal = !goal.requiresGrounded();
    this.awaitingTouchdown = false;
    this.touchdownTicks = 0;
    this.touchdownRetryDone = false;
    this.partialWaitRetries = 0;
    this.replanCount = 0;
    this.spliceCount = 0;
    this.triedIronTriggers.clear();
    this.lastClickedIronTrigger = null;
    this.activeSnapshot = snap;
    this.lastContext = ctx;
    this.armedMode = armed;
    this.leaseEpoch = armed ? InputControl.epoch() : 0L;
    this.hadFlightPermission = canFly;
    this.authorizedFlightMode = flightBypass || canFly || startFlying;
    this.groundStartY = player.getY();
    this.groundAirborneTicks = 0;
    this.ticksSinceJumpRelease = 100;
    this.prevJumpInputSent = false;
    this.lastGuardGameTick = Long.MIN_VALUE;
    this.cancelled.set(false);
    this.lastNodesExpanded = 0;
    this.nextSpliceAllowedTick = 0L;
    this.policy.reset();
    this.activePath.set(null);
    this.phase = Phase.PLANNING;
    this.lastReason = "planning";
    this.running.set(true);

    NavigationEngine.registerActive(this);
    submitPlan(snap, ctx, startKey, goal, level.getGameTime(), startFlying);
    return true;
  }

  @Override
  public boolean active() {
    return running.get();
  }

  @Override
  public boolean consumeCancelled() {
    return cancelled.getAndSet(false);
  }

  @Override
  public boolean consumeCancelledIfSession(long expectedSession) {
    if (expectedSession != 0L && cancelledSession != expectedSession) {
      return false;
    }
    return cancelled.getAndSet(false);
  }

  /** Handle of the current navigation task; changes on every start and every stop. */
  @Override
  public long session() {
    return sessionSeq.get();
  }

  @Override
  public boolean stopIfSession(long expectedSession, String reason) {
    if (expectedSession != 0L
        && (!running.get() || sessionSeq.get() != expectedSession)) {
      return false;
    }
    stopInternal(Phase.STOPPED, reason == null || reason.isBlank() ? "stopped" : reason);
    return true;
  }

  @Override
  public void stop() {
    stopInternal(Phase.STOPPED, "stopped");
  }

  @Override
  public void cancel(String reason) {
    cancelledSession = sessionSeq.get();
    cancelled.set(true);
    stopInternal(Phase.CANCELLED, reason == null ? "cancelled" : reason);
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    if (running.get() || holdsLease || virtualInputToken != 0L) {
      stop();
    }
    if (busRegistered) {
      NeoForge.EVENT_BUS.unregister(tickListener);
      NeoForge.EVENT_BUS.unregister(movementListener);
      NeoForge.EVENT_BUS.unregister(logoutListener);
    }
    plannerExecutor.shutdownNow();
  }

  @Override
  public JsonObject engineStatus() {
    NavPath path = activePath.get();
    NavContext ctx = lastContext;
    boolean canFly = false;
    float stepHeight = 0.6f;
    Minecraft mc = Minecraft.getInstance();
    if (mc != null && mc.player != null) {
      canFly = ChunkNavSnapshotBuilder.hasFlightCapability(mc.player);
      if (mc.player.getAttributes().hasAttribute(Attributes.STEP_HEIGHT)) {
        stepHeight = (float) Math.max(0.0, mc.player.getAttributeValue(Attributes.STEP_HEIGHT));
      }
    } else if (ctx != null) {
      canFly = ctx.canFly();
      stepHeight = ctx.stepHeight();
    }

    JsonObject out = new JsonObject();
    out.addProperty("configured_engine", NavigationEngine.configured());
    out.addProperty("engine", id());
    out.addProperty("available", available());
    out.addProperty("active", active());
    out.addProperty("phase", phase.name().toLowerCase(Locale.ROOT));
    out.addProperty("cursor", policy.cursor());
    out.addProperty("path_length", path == null ? 0 : path.length());
    out.addProperty("nodes_expanded", lastNodesExpanded);
    out.addProperty("can_fly", canFly);
    out.addProperty("step_height", stepHeight);
    out.addProperty("allow_break", false);
    out.addProperty("allow_place", false);
    out.addProperty("detail", lastReason);
    out.addProperty("engine_version", "2.0");
    out.addProperty("replan_count", replanCount);
    out.addProperty("splice_count", spliceCount);
    out.addProperty("blacklisted_edges", blacklist.size());
    out.addProperty("aerial_guard_active", aerialAbortPending);
    return out;
  }

  private void logout(ClientPlayerNetworkEvent.LoggingOut event) {
    cancel("logout");
  }

  private void tick(ClientTickEvent.Pre event) {
    if (!running.get()) {
      return;
    }
    Minecraft mc = Minecraft.getInstance();
    if (!isAuthorized(mc)) {
      cancel("unauthorized");
      return;
    }

    LocalPlayer player = mc.player;
    ClientLevel level = mc.level;
    if (!player.getAbilities().flying) ownedFlight = false;
    if ((hadFlightPermission || player.getAbilities().flying)
        && !ChunkNavSnapshotBuilder.hasFlightCapability(player)) {
      ownedFlight = false;
      stopMovementOnly();
      cancel("flight permission dropped");
      return;
    }
    hadFlightPermission |= ChunkNavSnapshotBuilder.hasFlightCapability(player);
    if (!authorizedFlightMode && !ownedFlight && checkAerialGuard()) {
      return;
    }

    if (armedMode) {
      if (InputControl.epoch() != leaseEpoch) {
        cancel("input epoch changed");
        return;
      }
      if (!InputControl.beginLease(leaseEpoch, leaseKeysForCommand(lastCmd, mc), 350, false)) {
        cancel("input lease denied");
        return;
      }
      holdsLease = true;
    }

    if (awaitingTouchdown) {
      // Independent ground proof (collision-derived onGround works for slabs/carpets alike); a
      // dropped flying bit alone is not evidence of touchdown.
      if (isTouchdownSettled(
          player.onGround(),
          player.getDeltaMovement().y,
          player.isInWater(),
          player.onClimbable())) {
        if (ownedFlight && player.onGround()) setFlying(player, false);
        ownedFlight = false;
        awaitingTouchdown = false;
        touchdownTicks = 0;
        stopInternal(Phase.ARRIVED, "arrived");
        return;
      }
      if (++touchdownTicks > MAX_TOUCHDOWN_TICKS) {
        awaitingTouchdown = false;
        touchdownTicks = 0;
        if (!touchdownRetryDone) {
          touchdownRetryDone = true;
          beginReplan(mc, level, player, level.getGameTime(), "TOUCHDOWN_TIMEOUT_REPLAN");
        } else {
          stopMovementOnly();
          stopInternal(Phase.FAILED, "touchdown_timeout");
        }
        return;
      }
      lastCmd =
          new NavControlCommand(
              0.0f,
              0.0f,
              player.getYRot(),
              player.getXRot(),
              false,
              false,
              false,
              false,
              0L,
              true,
              false,
              true,
              false,
              false,
              false,
              0L,
              0,
              "VERIFYING_TOUCHDOWN");
      if (armedMode) {
        InputControl.beginLease(leaseEpoch, leaseKeysForCommand(lastCmd, mc), 350, false);
      } else {
        updateVirtualInput(lastCmd, mc);
      }
      return;
    }

    NavPath path = activePath.get();
    if (path == null) {
      lastCmd = null;
      aimOverrideYaw = Float.NaN;
      aimOverridePitch = Float.NaN;
      if (!replanInFlight.get() && phase != Phase.PLANNING) {
        stopInternal(Phase.FAILED, lastReason);
      }
      return;
    }

    long gameTick = level.getGameTime();
    NavBotState bot = observeBot(player, gameTick);
    NavControlCommand cmd = policy.step(bot, path, activeSnapshot, blacklist);

    // Refresh snapshot immediately if an OPEN_PASSAGE block opened in the live world.
    if (cmd.useInteract() && !isPassageClosedInLevel(level, cmd.interactTargetKey())) {
      activeSnapshot =
          ChunkNavSnapshotBuilder.capture(level, player.blockPosition(), targetPos);
      cmd = policy.step(bot, path, activeSnapshot, blacklist);
    }

    if (cmd.arrived()) {
      if (!hoverGoal
          && player.getAbilities().flying
          && (!player.onGround() || Math.abs(player.getDeltaMovement().y) >= 0.08)) {
        awaitingTouchdown = true;
        touchdownTicks = 0;
        lastCmd =
            new NavControlCommand(
                0.0f,
                0.0f,
                player.getYRot(),
                player.getXRot(),
                false,
                false,
                false,
                false,
                0L,
                true,
                false,
                true,
                false,
                false,
                false,
                0L,
                cmd.nextCursor(),
                "VERIFYING_TOUCHDOWN");
        if (armedMode) {
          InputControl.beginLease(leaseEpoch, leaseKeysForCommand(lastCmd, mc), 350, false);
        } else {
          updateVirtualInput(lastCmd, mc);
        }
        return;
      }
      if (!hoverGoal && ownedFlight && player.getAbilities().flying && player.onGround()) {
        setFlying(player, false);
        ownedFlight = false;
      }
      lastCmd = cmd;
      stopInternal(Phase.ARRIVED, "arrived");
      return;
    }

    if (cmd.requestReplan()) {
      if ("PARTIAL_TAIL_REPLAN".equals(cmd.reason())) {
        if (++partialWaitRetries > MAX_PARTIAL_TAIL_RETRIES) {
          stopMovementOnly();
          stopInternal(Phase.FAILED, "PARTIAL_CHUNK_TIMEOUT");
          return;
        }
      } else {
        partialWaitRetries = 0;
      }
      beginReplan(mc, level, player, gameTick, cmd.reason());
      return;
    }

    int edgeIdx = cmd.nextCursor();
    if (edgeIdx >= 0
        && edgeIdx < path.edgeCount()
        && !isLiveNextStepSafe(
            level,
            lastContext,
            path.nodeKeys()[edgeIdx],
            path.nodeKeys()[edgeIdx + 1],
            path.actions()[edgeIdx])) {
      blacklist.block(
          path.nodeKeys()[edgeIdx],
          path.nodeKeys()[edgeIdx + 1],
          gameTick,
          NavExecutorPolicy.STUCK_BLACKLIST_TTL_TICKS);
      beginReplan(mc, level, player, gameTick, "LIVE_STEP_BLOCKED_REPLAN");
      return;
    }

    if (cmd.requestSpliceSuffix()
        && path.status() != PlanStatus.REACHED_GOAL
        && gameTick >= nextSpliceAllowedTick
        && !spliceInFlight.get()
        && !replanInFlight.get()) {
      BlockPos splicePos =
          new BlockPos(
              NavPos.x(cmd.spliceFromKey()),
              NavPos.y(cmd.spliceFromKey()),
              NavPos.z(cmd.spliceFromKey()));
      int spliceRadius =
          level.hasChunkAt(targetPos)
              ? ChunkNavSnapshotBuilder.DEFAULT_CHUNK_RADIUS
              : Math.min(
                  ChunkNavSnapshotBuilder.MAX_CHUNK_RADIUS,
                  ChunkNavSnapshotBuilder.DEFAULT_CHUNK_RADIUS + 1);
      ArrayNavSnapshot snap =
          ChunkNavSnapshotBuilder.capture(level, splicePos, targetPos, spliceRadius);
      NavContext ctx =
          ChunkNavSnapshotBuilder.captureContext(mc, blacklist)
              .withYBounds(snap.minY(), snap.maxY());
      activeSnapshot = snap;
      lastContext = ctx;
      if (!hasExplicitGoalOverride
          && targetPos != null
          && hoverGoal
          && level.hasChunkAt(targetPos)
          && targetPos.getY() - 1 >= ctx.minY()
          && NavMoveModel.isStandableFloor(snap, targetPos.getX(), targetPos.getY() - 1, targetPos.getZ())) {
        activeGoal =
            new NavGoal.GroundedNearBlock(targetPos.getX(), targetPos.getY(), targetPos.getZ(), 1, 0);
        hoverGoal = false;
      }
      nextSpliceAllowedTick = gameTick + SPLICE_RETRY_COOLDOWN_TICKS;
      boolean spliceStartFlying =
          path.edgeCount() > 0
              ? (path.actions()[path.edgeCount() - 1].isFlight()
                  && path.actions()[path.edgeCount() - 1] != MoveAction.FLY_LAND)
              : (player.getAbilities().flying && !player.onGround());
      submitSplice(
          snap,
          ctx,
          cmd.spliceFromKey(),
          activeGoal,
          gameTick,
          path,
          cmd.nextCursor(),
          spliceStartFlying);
    }

    NavControlCommand finalCmd = cmd;
    if (cmd.useInteract()) {
      phase = Phase.OPEN_PASSAGE;
      lastReason = cmd.reason();
      PassageResult passage = handleOpenPassage(mc, level, player, path, cmd, gameTick);
      finalCmd = resolveCommandAfterPassage(cmd, passage, lastCmd);
      if (finalCmd == null) {
        // Replan/stop already issued; never write the stale policy command back.
        return;
      }
    } else {
      openPassageTicks = 0;
      openPassageCooldown = 0;
      triedIronTriggers.clear();
      lastClickedIronTrigger = null;
      aimOverrideYaw = Float.NaN;
      aimOverridePitch = Float.NaN;
      phase = Phase.MOVING;
      lastReason = cmd.reason();
    }

    lastCmd = finalCmd;
    if (finalCmd.wantFlying()
        && !player.getAbilities().flying
        && ChunkNavSnapshotBuilder.hasFlightCapability(player)) {
      setFlying(player, true);
      ownedFlight = true;
    } else if (!finalCmd.wantFlying()
        && !hoverGoal
        && player.getAbilities().flying
        && player.onGround()) {
      setFlying(player, false);
      ownedFlight = false;
    }

    if (armedMode) {
      InputControl.beginLease(leaseEpoch, leaseKeysForCommand(lastCmd, mc), 350, false);
    } else {
      updateVirtualInput(lastCmd, mc);
    }
  }

  public record GroundFlightInput(boolean jump, boolean descend, boolean clearFlyingFlag) {}

  /**
   * Prevents ground pathing from triggering vanilla double-tap flight or skyrocketing under active
   * {@code CREATIVE_FLIGHT} (e.g. jetpack/gravichest armor).
   */
  public static GroundFlightInput sanitizeGroundFlightInput(
      boolean wantFlying,
      boolean currentlyFlying,
      boolean hasFlightCapability,
      boolean onGround,
      boolean cmdJump,
      boolean cmdFlyAscend,
      boolean cmdFlyDescend,
      int ticksSinceLastJumpRelease) {
    if (wantFlying) {
      return new GroundFlightInput(cmdJump || cmdFlyAscend, cmdFlyDescend, false);
    }
    if (currentlyFlying) {
      return onGround
          ? new GroundFlightInput(false, false, true)
          : new GroundFlightInput(false, true, false);
    }
    if (hasFlightCapability && cmdJump && (!onGround || ticksSinceLastJumpRelease < 8)) {
      return new GroundFlightInput(false, cmdFlyDescend, false);
    }
    return new GroundFlightInput(cmdJump, cmdFlyDescend, false);
  }

  private void movement(MovementInputUpdateEvent event) {
    if (!running.get()) {
      return;
    }
    Minecraft mc = Minecraft.getInstance();
    if (event.getEntity() != playerRef || !isAuthorized(mc)) {
      return;
    }
    if (armedMode && !InputControl.hasLease(leaseEpoch)) {
      return;
    }
    if ((hadFlightPermission || playerRef.getAbilities().flying)
        && !ChunkNavSnapshotBuilder.hasFlightCapability(playerRef)) {
      cancel("flight permission dropped");
      return;
    }

    NavControlCommand cmd = lastCmd;
    var input = event.getInput();
    if (cmd == null) {
      clearOwnedSprint();
      return;
    }

    float yaw = Float.isFinite(aimOverrideYaw) ? aimOverrideYaw : cmd.targetYaw();
    float pitch = Float.isFinite(aimOverridePitch) ? aimOverridePitch : cmd.targetPitch();
    if (Float.isFinite(yaw)) {
      playerRef.setYRot(yaw);
    }
    if (Float.isFinite(pitch)) {
      playerRef.setXRot(pitch);
    }

    boolean forward = cmd.moveForward() > 0.1f;
    boolean left = cmd.moveStrafe() > 0.1f;
    boolean right = cmd.moveStrafe() < -0.1f;
    var gf =
        sanitizeGroundFlightInput(
            cmd.wantFlying() || hoverGoal,
            playerRef.getAbilities().flying,
            ChunkNavSnapshotBuilder.hasFlightCapability(playerRef),
            playerRef.onGround(),
            cmd.jump(),
            cmd.flyAscend(),
            cmd.flyDescend(),
            ticksSinceJumpRelease);
    if (gf.clearFlyingFlag() && !hoverGoal) {
      setFlying(playerRef, false);
      ownedFlight = false;
    }
    if (gf.jump()) {
      prevJumpInputSent = true;
      ticksSinceJumpRelease = 0;
    } else {
      if (prevJumpInputSent) {
        prevJumpInputSent = false;
        ticksSinceJumpRelease = 0;
      } else if (ticksSinceJumpRelease < 1000) {
        ticksSinceJumpRelease++;
      }
    }
    boolean jump = gf.jump();
    boolean shift =
        (input.keyPresses != null && input.keyPresses.shift()) || cmd.sneak() || gf.descend();
    boolean sprint = cmd.sprint() && forward && !shift;
    input.keyPresses =
        new net.minecraft.world.entity.player.Input(
            forward, false, left, right, jump, shift, sprint);
    dev.mibao.companion.PlayerControls.setMoveVector(input, cmd.moveStrafe(), cmd.moveForward());

    if (sprint) {
      if (!playerRef.isSprinting()) {
        playerRef.setSprinting(true);
        ownedSprint = true;
      }
    } else {
      clearOwnedSprint();
    }
  }

  /** Independent touchdown proof so slabs/carpets settle cleanly and mid-air loss does not pass. */
  public static boolean isTouchdownSettled(
      boolean onGround, double velY, boolean inWater, boolean onClimbable) {
    return (onGround && Math.abs(velY) < 0.08) || inWater || onClimbable;
  }

  /** Resolves the tick's final command from the passage handler outcome without clobbering overrides. */
  public static NavControlCommand resolveCommandAfterPassage(
      NavControlCommand policyCmd, PassageResult result, NavControlCommand passageCmd) {
    if (result == PassageResult.TERMINATED) {
      return null;
    }
    if (result == PassageResult.OVERRIDE && passageCmd != null) {
      return passageCmd;
    }
    return policyCmd;
  }

  /** Outcome of {@link #handleOpenPassage}: who owns this tick's final command. */
  public enum PassageResult {
    /** Keep the policy command. */
    POLICY,
    /** handleOpenPassage chose its own command and stored it in lastCmd. */
    OVERRIDE,
    /** A replan/stop was already issued; the tick must end without writing a command. */
    TERMINATED
  }

  private PassageResult handleOpenPassage(
      Minecraft mc,
      ClientLevel level,
      LocalPlayer player,
      NavPath path,
      NavControlCommand cmd,
      long gameTick) {
    openPassageTicks++;
    if (openPassageTicks > OPEN_PASSAGE_MAX_WAIT_TICKS) {
      int curIdx = Math.max(0, Math.min(cmd.nextCursor(), path.edgeCount() - 1));
      if (curIdx < path.edgeCount()) {
        blacklist.block(
            path.nodeKeys()[curIdx],
            path.nodeKeys()[curIdx + 1],
            gameTick,
            NavExecutorPolicy.STUCK_BLACKLIST_TTL_TICKS);
      }
      openPassageTicks = 0;
      openPassageCooldown = 0;
      triedIronTriggers.clear();
      lastClickedIronTrigger = null;
      beginReplan(mc, level, player, gameTick, "OPEN_PASSAGE_BLOCKED_REPLAN");
      return PassageResult.TERMINATED;
    }

    long interactKey = cmd.interactTargetKey();
    BlockPos doorPos =
        new BlockPos(NavPos.x(interactKey), NavPos.y(interactKey), NavPos.z(interactKey));
    if (lastClickedIronTrigger != null && openPassageCooldown == 0 && isPassageClosedInLevel(level, interactKey)) {
      triedIronTriggers.add(lastClickedIronTrigger);
      lastClickedIronTrigger = null;
    }
    BlockPos platePos = findAdjacentPressurePlate(level, player, doorPos);
    if (platePos != null) {
      Vec3 plateCenter = Vec3.atCenterOf(platePos);
      Vec3 delta = plateCenter.subtract(player.position());
      double horiz = Math.hypot(delta.x, delta.z);
      if (horiz > 0.15) {
        aimOverrideYaw = NavExecutorPolicy.wrapDegrees((float) Math.toDegrees(Math.atan2(-delta.x, delta.z)));
        lastCmd =
            new NavControlCommand(
                1.0f,
                0.0f,
                aimOverrideYaw,
                player.getXRot(),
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
                cmd.nextCursor(),
                "STEP_ON_PRESSURE_PLATE");
        return PassageResult.OVERRIDE;
      }
      return PassageResult.POLICY;
    }
    BlockPos clickTarget = findPassageClickTarget(level, player, doorPos, triedIronTriggers);
    if (clickTarget == null) {
      int curIdx = Math.max(0, Math.min(cmd.nextCursor(), path.edgeCount() - 1));
      if (curIdx < path.edgeCount()) {
        blacklist.block(
            path.nodeKeys()[curIdx],
            path.nodeKeys()[curIdx + 1],
            gameTick,
            NavExecutorPolicy.STUCK_BLACKLIST_TTL_TICKS);
      }
      beginReplan(mc, level, player, gameTick, "IRON_DOOR_NO_VERIFIED_TRIGGER");
      return PassageResult.TERMINATED;
    }

    BlockHitResult hit = Reach.mineFrom(clickTarget, player.getEyePosition());
    if (hit == null) {
      return PassageResult.POLICY;
    }

    Vec3 delta = hit.getLocation().subtract(player.getEyePosition());
    double horiz = Math.hypot(delta.x, delta.z);
    if (horiz > 1e-4) {
      aimOverrideYaw = NavExecutorPolicy.wrapDegrees((float) Math.toDegrees(Math.atan2(-delta.x, delta.z)));
    }
    aimOverridePitch =
        (float) Math.max(-85.0, Math.min(85.0, -Math.toDegrees(Math.atan2(delta.y, Math.max(1e-4, horiz)))));

    if (openPassageCooldown > 0) {
      openPassageCooldown--;
      return PassageResult.POLICY;
    }
    if (mc.gameMode != null) {
      mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
      if (!clickTarget.equals(doorPos) && !clickTarget.equals(doorPos.above())) {
        lastClickedIronTrigger = clickTarget.immutable();
      }
      openPassageCooldown = OPEN_PASSAGE_RETRY_COOLDOWN;
    }
    return PassageResult.POLICY;
  }

  private void stopMovementOnly() {
    activePath.set(null);
    lastCmd = null;
    aimOverrideYaw = Float.NaN;
    aimOverridePitch = Float.NaN;
    releaseVirtualInput();
    if (armedMode && holdsLease) {
      InputControl.beginLease(leaseEpoch, Set.of(), 350, false);
    }
    clearOwnedSprint();
  }

  private void beginReplan(
      Minecraft mc, ClientLevel level, LocalPlayer player, long gameTick, String reason) {
    stopMovementOnly();
    if (replanInFlight.get()) {
      return;
    }
    replanCount++;
    int radius =
        level.hasChunkAt(targetPos)
            ? ChunkNavSnapshotBuilder.DEFAULT_CHUNK_RADIUS
            : Math.min(
                ChunkNavSnapshotBuilder.MAX_CHUNK_RADIUS,
                ChunkNavSnapshotBuilder.DEFAULT_CHUNK_RADIUS + 1);
    ArrayNavSnapshot snap =
        ChunkNavSnapshotBuilder.capture(level, player.blockPosition(), targetPos, radius);
    NavContext ctx =
        ChunkNavSnapshotBuilder.captureContext(mc, blacklist).withYBounds(snap.minY(), snap.maxY());
    activeSnapshot = snap;
    lastContext = ctx;
    BlockPos startBlock = resolveStartCell(player, snap, ctx);
    long startKey = NavPos.pack(startBlock.getX(), startBlock.getY(), startBlock.getZ());
    phase = Phase.PLANNING;
    lastReason = reason;
    policy.reset();
    boolean startFlying = player.getAbilities().flying && !player.onGround();
    submitPlan(snap, ctx, startKey, activeGoal, gameTick, startFlying);
  }

  public static boolean isLiveNextStepSafe(
      ClientLevel level, NavContext ctx, long fromKey, long toKey, MoveAction action) {
    if (level == null || action == null) {
      return false;
    }
    var border = level.getWorldBorder();
    NavSnapshot liveView =
        new NavSnapshot() {
          @Override
          public int minY() {
            return level.getMinY();
          }

          @Override
          public int maxY() {
            return level.getMaxY();
          }

          @Override
          public int borderMinX() {
            return (int) Math.floor(border.getMinX());
          }

          @Override
          public int borderMaxX() {
            return (int) Math.ceil(border.getMaxX()) - 1;
          }

          @Override
          public int borderMinZ() {
            return (int) Math.floor(border.getMinZ());
          }

          @Override
          public int borderMaxZ() {
            return (int) Math.ceil(border.getMaxZ()) - 1;
          }

          @Override
          public boolean isChunkLoaded(int cx, int cz) {
            return level.hasChunk(cx, cz);
          }

          @Override
          public short encodedCell(int x, int y, int z) {
            BlockPos pos = new BlockPos(x, y, z);
            if (!level.hasChunkAt(pos)) {
              return DEFAULT_AIR_CELL;
            }
            return ChunkNavSnapshotBuilder.encodeBlock(level, pos, level.getBlockState(pos));
          }
        };
    return NavExecutorPolicy.isStepSafe(liveView, ctx, fromKey, toKey, action);
  }

  private void submitPlan(
      ArrayNavSnapshot snap,
      NavContext ctx,
      long startKey,
      NavGoal goal,
      long currentTick,
      boolean startFlying) {
    AtomicBoolean planCancel = new AtomicBoolean(false);
    currentPlanCancel.set(true);
    currentPlanCancel = planCancel;
    long seq = sessionSeq.get();
    long pSeq = planSeq.incrementAndGet();
    replanInFlight.set(true);

    plannerExecutor.execute(
        () -> {
          try {
            if (planCancel.get() || seq != sessionSeq.get() || pSeq != planSeq.get() || !running.get()) {
              return;
            }
            NavPath result =
                planner.plan(
                    snap,
                    ctx,
                    startKey,
                    goal,
                    blacklist,
                    NavPlanner.PlanConfig.defaults(currentTick),
                    () -> planCancel.get() || seq != sessionSeq.get() || pSeq != planSeq.get(),
                    startFlying);
            if (planCancel.get() || seq != sessionSeq.get() || pSeq != planSeq.get() || !running.get()) {
              return;
            }
            Runnable commit =
                () -> {
                  synchronized (commitLock) {
                    if (planCancel.get()
                        || seq != sessionSeq.get()
                        || pSeq != planSeq.get()
                        || !running.get()) {
                      return;
                    }
                    lastNodesExpanded = result.nodesExpanded();
                    if (result.isEmpty() || result.status() == PlanStatus.CANCELLED) {
                      activePath.set(null);
                      lastReason = result.status().name();
                      stopInternal(Phase.FAILED, "no_path");
                      return;
                    }
                    if (result.status() == PlanStatus.REACHED_GOAL) {
                      partialWaitRetries = 0;
                    }
                    policy.reset();
                    activePath.set(result);
                    phase = Phase.MOVING;
                    lastReason = result.status().name();
                  }
                };
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && !mc.isSameThread()) {
              mc.execute(commit);
            } else {
              commit.run();
            }
          } finally {
            replanInFlight.set(false);
          }
        });
  }

  private void submitSplice(
      ArrayNavSnapshot snap,
      NavContext ctx,
      long spliceFromKey,
      NavGoal goal,
      long currentTick,
      NavPath basePath,
      int minPrefixCursor,
      boolean startFlying) {
    AtomicBoolean planCancel = currentPlanCancel;
    long seq = sessionSeq.get();
    long pSeq = planSeq.get();
    spliceInFlight.set(true);

    plannerExecutor.execute(
        () -> {
          try {
            if (planCancel.get() || seq != sessionSeq.get() || pSeq != planSeq.get() || !running.get()) {
              return;
            }
            NavPath suffix =
                planner.plan(
                    snap,
                    ctx,
                    spliceFromKey,
                    goal,
                    blacklist,
                    NavPlanner.PlanConfig.defaults(currentTick),
                    () -> planCancel.get() || seq != sessionSeq.get() || pSeq != planSeq.get(),
                    startFlying);
            if (planCancel.get()
                || seq != sessionSeq.get()
                || pSeq != planSeq.get()
                || !running.get()
                || suffix.isEmpty()) {
              return;
            }
            Runnable commit =
                () -> {
                  synchronized (commitLock) {
                    if (planCancel.get()
                        || seq != sessionSeq.get()
                        || pSeq != planSeq.get()
                        || !running.get()) {
                      return;
                    }
                    lastNodesExpanded += suffix.nodesExpanded();
                    NavPath live = activePath.get();
                    if (live == basePath) {
                      try {
                        activePath.set(live.spliceWith(suffix, Math.max(0, minPrefixCursor), false));
                        spliceCount++;
                        if (suffix.status() == PlanStatus.REACHED_GOAL) {
                          partialWaitRetries = 0;
                        }
                      } catch (IllegalArgumentException directMismatch) {
                        try {
                          activePath.set(
                              live.spliceWith(suffix, Math.max(0, minPrefixCursor), true));
                          spliceCount++;
                          if (suffix.status() == PlanStatus.REACHED_GOAL) {
                            partialWaitRetries = 0;
                          }
                        } catch (IllegalArgumentException ignored) {
                          policy.reset();
                          activePath.set(suffix);
                          spliceCount++;
                        }
                      }
                    }
                  }
                };
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && !mc.isSameThread()) {
              mc.execute(commit);
            } else {
              commit.run();
            }
          } finally {
            spliceInFlight.set(false);
          }
        });
  }

  private void stopInternal(Phase nextPhase, String reason) {
    sessionSeq.incrementAndGet();
    planSeq.incrementAndGet();
    currentPlanCancel.set(true);
    running.set(false);
    replanInFlight.set(false);
    spliceInFlight.set(false);
    awaitingTouchdown = false;
    touchdownTicks = 0;
    touchdownRetryDone = false;
    activePath.set(null);
    lastCmd = null;
    aimOverrideYaw = Float.NaN;
    aimOverridePitch = Float.NaN;
    openPassageTicks = 0;
    openPassageCooldown = 0;

    if (holdsLease) {
      InputControl.endLease(leaseEpoch);
      holdsLease = false;
    }
    releaseVirtualInput();

    Minecraft mc = Minecraft.getInstance();
    LocalPlayer currentPlayer = mc != null ? mc.player : null;
    if (ownedSprint && playerRef != null) {
      playerRef.setSprinting(false);
    }
    if (!hoverGoal
        && ownedFlight
        && playerRef != null
        && playerRef == currentPlayer
        && playerRef.onGround()
        && Math.abs(playerRef.getDeltaMovement().y) < 0.08) {
      setFlying(playerRef, false);
    }
    ownedSprint = false;
    ownedFlight = false;
    hadFlightPermission = false;
    this.authorizedFlightMode = false;
    this.groundAirborneTicks = 0;
    this.lastGuardGameTick = Long.MIN_VALUE;
    hasExplicitGoalOverride = false;
    armedMode = false;
    leaseEpoch = 0L;
    playerRef = null;
    levelRef = null;
    targetPos = null;
    activeGoal = null;
    activeSnapshot = null;

    phase = nextPhase;
    lastReason = reason;
    NavigationEngine.recordStatus(engineStatus());
    NavigationEngine.clearActive(this);
  }

  private boolean isAuthorized(Minecraft mc) {
    if (mc == null
        || mc.player == null
        || mc.level == null
        || mc.player != playerRef
        || mc.level != levelRef
        || mc.gui.screen() != null
        || !Navigator.motionAllowed()) {
      return false;
    }
    if (playerRef.isPassenger() || playerRef.isFallFlying() || playerRef.isSpectator()) {
      return false;
    }
    return armedMode ? InputControl.isArmed() : Agent.enabled;
  }

  private NavBotState observeBot(LocalPlayer player, long gameTick) {
    Vec3 vel = player.getDeltaMovement();
    boolean canFly = ChunkNavSnapshotBuilder.hasFlightCapability(player);
    boolean canSprint =
        !player.isShiftKeyDown()
            && (canFly || player.getFoodData().getFoodLevel() > 6);
    return new NavBotState(
        player.getX(),
        player.getY(),
        player.getZ(),
        vel.x,
        vel.y,
        vel.z,
        player.getYRot(),
        player.getXRot(),
        player.onGround(),
        player.isInWater(),
        player.onClimbable(),
        player.getAbilities().flying,
        canFly,
        canSprint,
        gameTick);
  }

  private static BlockPos resolveStartCell(
      LocalPlayer player, ArrayNavSnapshot snap, NavContext ctx) {
    BlockPos pos = player.blockPosition();
    if (snap.cellKind(pos.getX(), pos.getY(), pos.getZ()).isSolid()
        && pos.getY() + 1 <= ctx.maxY()
        && !snap.cellKind(pos.getX(), pos.getY() + 1, pos.getZ()).isSolid()) {
      return pos.above();
    }
    return pos;
  }

  private static boolean isPassageClosedInLevel(ClientLevel level, long targetKey) {
    BlockPos pos =
        new BlockPos(NavPos.x(targetKey), NavPos.y(targetKey), NavPos.z(targetKey));
    return isClosedPassageBlock(level, pos) || isClosedPassageBlock(level, pos.above());
  }

  private static boolean isClosedPassageBlock(ClientLevel level, BlockPos pos) {
    if (!level.hasChunkAt(pos)) {
      return false;
    }
    BlockState state = level.getBlockState(pos);
    return (state.getBlock() instanceof DoorBlock
            || state.getBlock() instanceof FenceGateBlock
            || state.getBlock() instanceof TrapDoorBlock)
        && state.hasProperty(BlockStateProperties.OPEN)
        && !state.getValue(BlockStateProperties.OPEN);
  }

  public static boolean isAdjacentIronDoorTrigger(BlockPos doorPos, BlockPos triggerPos) {
    if (doorPos == null || triggerPos == null) return false;
    int manhattanLower =
        Math.abs(triggerPos.getX() - doorPos.getX())
            + Math.abs(triggerPos.getY() - doorPos.getY())
            + Math.abs(triggerPos.getZ() - doorPos.getZ());
    int manhattanUpper =
        Math.abs(triggerPos.getX() - doorPos.getX())
            + Math.abs(triggerPos.getY() - (doorPos.getY() + 1))
            + Math.abs(triggerPos.getZ() - doorPos.getZ());
    return manhattanLower == 1 || manhattanUpper == 1;
  }

  /**
   * Returns true only when {@code triggerPos} directly touches the iron door or is attached to a
   * supporting redstone-conductive block directly adjacent to the door's lower or upper block.
   */
  public static boolean isDirectlyCoupledIronDoorTrigger(
      BlockPos doorPos, BlockPos triggerPos, BlockPos supportPos) {
    if (isAdjacentIronDoorTrigger(doorPos, triggerPos)) {
      return true;
    }
    return supportPos != null && isAdjacentIronDoorTrigger(doorPos, supportPos);
  }

  /**
   * Ensures a trigger lies on the player's side of the door rather than behind the closed door.
   */
  public static boolean isSameSideTrigger(
      double playerX, double playerY, double playerZ, BlockPos doorPos, BlockPos triggerPos) {
    if (doorPos == null || triggerPos == null) return false;
    double doorDistSq = doorPos.distToCenterSqr(playerX, doorPos.getY() + 0.5, playerZ);
    double triggerDistSq = triggerPos.distToCenterSqr(playerX, triggerPos.getY() + 0.5, playerZ);
    return triggerDistSq <= doorDistSq + 0.25;
  }

  private static BlockPos resolveTriggerSupportPos(
      ClientLevel level, BlockPos triggerPos, BlockState state) {
    if (level == null || triggerPos == null || state == null) return null;
    if (!state.hasProperty(BlockStateProperties.ATTACH_FACE)
        || !state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
      return null;
    }
    AttachFace face = state.getValue(BlockStateProperties.ATTACH_FACE);
    Direction facing = state.getValue(BlockStateProperties.HORIZONTAL_FACING);
    BlockPos support =
        switch (face) {
          case FLOOR -> triggerPos.below();
          case CEILING -> triggerPos.above();
          case WALL -> triggerPos.relative(facing.getOpposite());
        };
    if (!level.hasChunkAt(support)) return null;
    return level.getBlockState(support).isRedstoneConductor(level, support) ? support : null;
  }

  private static BlockPos findAdjacentPressurePlate(
      ClientLevel level, LocalPlayer player, BlockPos doorPos) {
    if (!level.hasChunkAt(doorPos)) return null;
    BlockState lower = level.getBlockState(doorPos);
    BlockState upper =
        level.hasChunkAt(doorPos.above())
            ? level.getBlockState(doorPos.above())
            : Blocks.AIR.defaultBlockState();
    if (!lower.is(Blocks.IRON_DOOR) && !upper.is(Blocks.IRON_DOOR)) return null;
    BlockPos best = null;
    double bestDistSq = Double.MAX_VALUE;
    for (var dir : Direction.Plane.HORIZONTAL) {
      BlockPos adj = doorPos.relative(dir);
      if (!level.hasChunkAt(adj) || !level.getBlockState(adj).is(BlockTags.PRESSURE_PLATES)) {
        continue;
      }
      if (player != null) {
        if (!isSameSideTrigger(player.getX(), player.getY(), player.getZ(), doorPos, adj)
            && Reach.mineFrom(adj, player.getEyePosition()) == null) {
          continue;
        }
        double adjDistSq =
            adj.distToCenterSqr(player.getX(), doorPos.getY() + 0.5, player.getZ());
        if (adjDistSq < bestDistSq) {
          bestDistSq = adjDistSq;
          best = adj.immutable();
        }
      } else {
        return adj.immutable();
      }
    }
    return best;
  }

  private static BlockPos findPassageClickTarget(
      ClientLevel level, LocalPlayer player, BlockPos doorPos, Set<BlockPos> excludeTriggers) {
    if (!level.hasChunkAt(doorPos)) {
      return null;
    }
    BlockState lower = level.getBlockState(doorPos);
    BlockState upper = level.hasChunkAt(doorPos.above()) ? level.getBlockState(doorPos.above()) : Blocks.AIR.defaultBlockState();
    if (lower.is(Blocks.IRON_DOOR) || upper.is(Blocks.IRON_DOOR)) {
      BlockPos best = null;
      double bestDist = Double.MAX_VALUE;
      for (BlockPos p :
          BlockPos.betweenClosed(doorPos.offset(-2, -1, -2), doorPos.offset(2, 2, 2))) {
        if (!level.hasChunkAt(p) || (excludeTriggers != null && excludeTriggers.contains(p))) {
          continue;
        }
        BlockState s = level.getBlockState(p);
        if (!s.is(BlockTags.BUTTONS) && !s.is(Blocks.LEVER)) {
          continue;
        }
        BlockPos supportPos = resolveTriggerSupportPos(level, p, s);
        if (!isDirectlyCoupledIronDoorTrigger(doorPos, p, supportPos)) {
          continue;
        }
        if (!isSameSideTrigger(player.getX(), player.getY(), player.getZ(), doorPos, p)) {
          continue;
        }
        if (Reach.mineFrom(p, player.getEyePosition()) == null) {
          continue;
        }
        double dist = p.distToCenterSqr(player.position());
        if (dist < bestDist) {
          bestDist = dist;
          best = p.immutable();
        }
      }
      return best;
    }
    if (isClosedPassageBlock(level, doorPos)) {
      return doorPos;
    }
    if (isClosedPassageBlock(level, doorPos.above())) {
      return doorPos.above();
    }
    return null;
  }

  private void updateVirtualInput(NavControlCommand cmd, Minecraft mc) {
    Set<Integer> keys = leaseKeysForCommand(cmd, mc);
    if (keys.isEmpty()) {
      releaseVirtualInput();
      return;
    }
    if (keys.equals(virtualInputKeys) && VirtualInput.beatOwner(virtualInputToken)) return;
    // The old command's keys must never survive a denied acquisition.
    releaseVirtualInput();
    virtualInputToken = VirtualInput.acquireOwnerLease(virtualInputOwner, keys);
    if (virtualInputToken == 0L) {
      cancel("virtual_input_lease_denied");
      return;
    }
    virtualInputKeys = Set.copyOf(keys);
  }

  private void releaseVirtualInput() {
    VirtualInput.releaseOwner(virtualInputToken);
    virtualInputToken = 0L;
    virtualInputKeys = Set.of();
  }

  private static Set<Integer> leaseKeysForCommand(NavControlCommand cmd, Minecraft mc) {
    if (cmd == null || mc == null || mc.options == null) {
      return Set.of();
    }
    Options opts = mc.options;
    Set<Integer> keys = new HashSet<>();
    if (cmd.moveForward() > 0.1f) {
      addKeyCode(keys, opts.keyUp);
    }
    if (cmd.moveStrafe() > 0.1f) {
      addKeyCode(keys, opts.keyLeft);
    }
    if (cmd.moveStrafe() < -0.1f) {
      addKeyCode(keys, opts.keyRight);
    }
    if (cmd.jump() || cmd.flyAscend()) {
      addKeyCode(keys, opts.keyJump);
    }
    // Sprint/sneak are movement intents, never virtual presses of the user's toggle bindings.
    keys.remove(opts.keySprint.getKey().getValue());
    keys.remove(opts.keyShift.getKey().getValue());
    return keys;
  }

  private static void addKeyCode(Set<Integer> keys, KeyMapping mapping) {
    if (mapping != null && mapping.getKey().getType() == InputConstants.Type.KEYSYM) {
      int code = mapping.getKey().getValue();
      // Do not inject modifier keys (Shift/Ctrl/Alt) into VirtualInput/InputControl key polling.
      if (code >= 0 && !VirtualInput.modifierKey(code)) {
        keys.add(code);
      }
    }
  }

  private boolean checkAerialGuard() {
    if (!running.get() || authorizedFlightMode || ownedFlight) {
      return false;
    }
    Minecraft mc = Minecraft.getInstance();
    LocalPlayer player = mc != null ? mc.player : null;
    if (player == null || player != playerRef) {
      return false;
    }
    long gameTick = levelRef != null ? levelRef.getGameTime() : Long.MIN_VALUE;
    if (gameTick != lastGuardGameTick) {
      lastGuardGameTick = gameTick;
      if (player.onGround()) {
        groundAirborneTicks = 0;
      } else {
        groundAirborneTicks++;
      }
    }
    FlightProtectionPolicy.Decision decision =
        evaluateGroundAerialGuard(
            authorizedFlightMode,
            player.getAbilities().flying,
            player.isFallFlying(),
            player.onGround(),
            player.getY(),
            groundStartY,
            groundAirborneTicks,
            player.isInWater() || player.isInLava() || player.onClimbable());
    if (!decision.releaseOwnInputs()) {
      return false;
    }
    aerialAbortPending = true;
    aerialAbortReason =
        "[AERIAL_GUARD] 地面导航期间意外升空或触发飞行防护（"
            + decision.reason()
            + "），已强制中止导航并禁止切飞";
    ownedFlight = false;
    cancel("aerial_guard:" + decision.reason());
    return true;
  }

  private void clearOwnedSprint() {
    if (ownedSprint && playerRef != null) {
      playerRef.setSprinting(false);
    }
    ownedSprint = false;
  }

  private static void setFlying(LocalPlayer player, boolean flying) {
    if (player.getAbilities().flying == flying) {
      return;
    }
    player.getAbilities().flying = flying;
    player.onUpdateAbilities();
  }
}
