package dev.mibao.companion.neo.nav.client;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import dev.mibao.companion.Agent;
import dev.mibao.companion.FollowControl;
import dev.mibao.companion.NavigationEngine;
import dev.mibao.companion.Reach;
import dev.mibao.companion.neo.input.InputControl;
import dev.mibao.companion.neo.nav.core.ArrayNavSnapshot;
import dev.mibao.companion.neo.nav.core.EdgeBlacklist;
import dev.mibao.companion.neo.nav.core.NavBotState;
import dev.mibao.companion.neo.nav.core.NavContext;
import dev.mibao.companion.neo.nav.core.NavControlCommand;
import dev.mibao.companion.neo.nav.core.NavExecutorPolicy;
import dev.mibao.companion.neo.nav.core.NavGoal;
import dev.mibao.companion.neo.nav.core.NavPath;
import dev.mibao.companion.neo.nav.core.NavPlanner;
import dev.mibao.companion.neo.nav.core.NavPos;
import dev.mibao.companion.neo.nav.core.PlanStatus;
import dev.mibao.companion.VirtualInput;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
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
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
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

  private final boolean busRegistered;
  private final boolean forceAvailable;
  private final ExecutorService plannerExecutor;
  private final NavPlanner planner = new NavPlanner();
  private final NavExecutorPolicy policy = new NavExecutorPolicy();
  private final EdgeBlacklist blacklist = new EdgeBlacklist();

  private final AtomicBoolean running = new AtomicBoolean(false);
  private final AtomicBoolean cancelled = new AtomicBoolean(false);
  private final AtomicBoolean replanInFlight = new AtomicBoolean(false);
  private final AtomicBoolean spliceInFlight = new AtomicBoolean(false);
  private final AtomicBoolean policyResetPending = new AtomicBoolean(false);
  private final AtomicLong sessionSeq = new AtomicLong(0L);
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
  private boolean ownsVirtualInput;
  private boolean ownedFlight;
  private boolean ownedSprint;
  private boolean hadFlightPermission;
  private float aimOverrideYaw = Float.NaN;
  private float aimOverridePitch = Float.NaN;
  private int openPassageTicks;
  private int openPassageCooldown;
  private long nextSpliceAllowedTick;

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

  @Override
  public boolean start(BlockPos target) {
    return start(target, null);
  }

  public boolean start(BlockPos target, NavGoal goalOverride) {
    if (target == null || !available()) {
      return false;
    }
    Minecraft mc = Minecraft.getInstance();
    if (mc == null || mc.player == null || mc.level == null) {
      return false;
    }
    if (mc.screen != null || mc.isPaused() || Agent.paused) {
      return false;
    }
    boolean armed = InputControl.isArmed();
    if (!Agent.enabled && !armed) {
      return false;
    }

    FollowControl.suspend("neonav takeover");
    stopInternal(Phase.IDLE, "restarting");

    LocalPlayer player = mc.player;
    ClientLevel level = mc.level;
    ArrayNavSnapshot snap = ChunkNavSnapshotBuilder.capture(level, player.blockPosition(), target);
    NavContext ctx = ChunkNavSnapshotBuilder.captureContext(mc, blacklist);
    NavGoal goal =
        goalOverride != null
            ? goalOverride
            : new NavGoal.NearBlock(target.getX(), target.getY(), target.getZ(), 1);

    BlockPos startBlock = resolveStartCell(player, snap, ctx);
    long startKey = NavPos.pack(startBlock.getX(), startBlock.getY(), startBlock.getZ());

    this.playerRef = player;
    this.levelRef = level;
    this.targetPos = target.immutable();
    this.activeGoal = goal;
    this.activeSnapshot = snap;
    this.lastContext = ctx;
    this.armedMode = armed;
    this.leaseEpoch = armed ? InputControl.epoch() : 0L;
    this.hadFlightPermission = ChunkNavSnapshotBuilder.hasFlightCapability(player);
    this.cancelled.set(false);
    this.lastNodesExpanded = 0;
    this.nextSpliceAllowedTick = 0L;
    this.policy.reset();
    this.policyResetPending.set(false);
    this.activePath.set(null);
    this.phase = Phase.PLANNING;
    this.lastReason = "planning";
    this.running.set(true);

    NavigationEngine.registerActive(this);
    submitPlan(snap, ctx, startKey, goal, level.getGameTime(), false);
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
  public void stop() {
    stopInternal(Phase.STOPPED, "stopped");
  }

  @Override
  public void cancel(String reason) {
    cancelled.set(true);
    stopInternal(Phase.CANCELLED, reason == null ? "cancelled" : reason);
  }

  @Override
  public void close() {
    stop();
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
    if ((hadFlightPermission || player.getAbilities().flying)
        && !ChunkNavSnapshotBuilder.hasFlightCapability(player)) {
      cancel("flight permission dropped");
      return;
    }
    hadFlightPermission |= ChunkNavSnapshotBuilder.hasFlightCapability(player);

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
    } else {
      updateVirtualInput(lastCmd, mc);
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

    if (policyResetPending.getAndSet(false)) {
      policy.reset();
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
      lastCmd = cmd;
      stopInternal(Phase.ARRIVED, "arrived");
      return;
    }

    if (cmd.requestReplan()) {
      lastCmd = cmd;
      aimOverrideYaw = Float.NaN;
      aimOverridePitch = Float.NaN;
      if (!replanInFlight.get()) {
        ArrayNavSnapshot snap =
            ChunkNavSnapshotBuilder.capture(level, player.blockPosition(), targetPos);
        NavContext ctx = ChunkNavSnapshotBuilder.captureContext(mc, blacklist);
        activeSnapshot = snap;
        lastContext = ctx;
        BlockPos startBlock = resolveStartCell(player, snap, ctx);
        long startKey = NavPos.pack(startBlock.getX(), startBlock.getY(), startBlock.getZ());
        phase = Phase.PLANNING;
        lastReason = cmd.reason();
        policy.reset();
        submitPlan(snap, ctx, startKey, activeGoal, gameTick, false);
      }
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
      ArrayNavSnapshot snap = ChunkNavSnapshotBuilder.capture(level, splicePos, targetPos);
      NavContext ctx = ChunkNavSnapshotBuilder.captureContext(mc, blacklist);
      activeSnapshot = snap;
      lastContext = ctx;
      nextSpliceAllowedTick = gameTick + SPLICE_RETRY_COOLDOWN_TICKS;
      submitSplice(snap, ctx, cmd.spliceFromKey(), activeGoal, gameTick, path, cmd.nextCursor());
    }

    if (cmd.useInteract()) {
      phase = Phase.OPEN_PASSAGE;
      lastReason = cmd.reason();
      handleOpenPassage(mc, level, player, path, cmd, gameTick);
    } else {
      openPassageTicks = 0;
      openPassageCooldown = 0;
      aimOverrideYaw = Float.NaN;
      aimOverridePitch = Float.NaN;
      phase = Phase.MOVING;
      lastReason = cmd.reason();
    }

    lastCmd = cmd;
    if (cmd.wantFlying() && !player.getAbilities().flying && ChunkNavSnapshotBuilder.hasFlightCapability(player)) {
      setFlying(player, true);
      ownedFlight = true;
    } else if (!cmd.wantFlying() && ownedFlight && player.onGround()) {
      setFlying(player, false);
      ownedFlight = false;
    }

    if (armedMode) {
      InputControl.beginLease(leaseEpoch, leaseKeysForCommand(lastCmd, mc), 350, false);
    } else {
      updateVirtualInput(lastCmd, mc);
    }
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
      zeroInput(input);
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
    input.up = forward;
    input.down = false;
    input.left = false;
    input.right = false;
    input.forwardImpulse = cmd.moveForward();
    input.leftImpulse = cmd.moveStrafe();
    input.jumping = cmd.jump() || cmd.flyAscend();
    input.shiftKeyDown = cmd.sneak() || cmd.flyDescend();

    if (cmd.sprint() && forward && !input.shiftKeyDown) {
      if (!playerRef.isSprinting()) {
        playerRef.setSprinting(true);
        ownedSprint = true;
      }
    } else {
      clearOwnedSprint();
    }
  }

  private void handleOpenPassage(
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
      if (!replanInFlight.get()) {
        ArrayNavSnapshot snap =
            ChunkNavSnapshotBuilder.capture(level, player.blockPosition(), targetPos);
        NavContext ctx = ChunkNavSnapshotBuilder.captureContext(mc, blacklist);
        activeSnapshot = snap;
        lastContext = ctx;
        BlockPos startBlock = resolveStartCell(player, snap, ctx);
        long startKey = NavPos.pack(startBlock.getX(), startBlock.getY(), startBlock.getZ());
        phase = Phase.PLANNING;
        lastReason = "OPEN_PASSAGE_BLOCKED_REPLAN";
        policy.reset();
        submitPlan(snap, ctx, startKey, activeGoal, gameTick, false);
      }
      return;
    }

    long interactKey = cmd.interactTargetKey();
    BlockPos doorPos =
        new BlockPos(NavPos.x(interactKey), NavPos.y(interactKey), NavPos.z(interactKey));
    BlockPos clickTarget = findPassageClickTarget(level, player, doorPos);
    if (clickTarget == null) {
      return;
    }

    BlockHitResult hit = Reach.mineFrom(clickTarget, player.getEyePosition());
    if (hit == null) {
      return;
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
      return;
    }
    if (mc.gameMode != null) {
      mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
      openPassageCooldown = OPEN_PASSAGE_RETRY_COOLDOWN;
    }
  }

  private void submitPlan(
      ArrayNavSnapshot snap,
      NavContext ctx,
      long startKey,
      NavGoal goal,
      long currentTick,
      boolean preserveCursor) {
    AtomicBoolean planCancel = new AtomicBoolean(false);
    currentPlanCancel.set(true);
    currentPlanCancel = planCancel;
    long seq = sessionSeq.get();
    replanInFlight.set(true);

    plannerExecutor.execute(
        () -> {
          try {
            if (planCancel.get() || seq != sessionSeq.get() || !running.get()) {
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
                    planCancel::get);
            if (planCancel.get() || seq != sessionSeq.get() || !running.get()) {
              return;
            }
            lastNodesExpanded = result.nodesExpanded();
            if (result.isEmpty() || result.status() == PlanStatus.CANCELLED) {
              activePath.set(null);
              lastReason = result.status().name();
              Minecraft mc = Minecraft.getInstance();
              if (mc != null) {
                mc.execute(
                    () -> {
                      if (seq == sessionSeq.get() && running.get()) {
                        stopInternal(Phase.FAILED, "no_path");
                      }
                    });
              } else {
                stopInternal(Phase.FAILED, "no_path");
              }
              return;
            }
            if (!preserveCursor) {
              policyResetPending.set(true);
            }
            activePath.set(result);
            phase = Phase.MOVING;
            lastReason = result.status().name();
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
      int minPrefixCursor) {
    AtomicBoolean planCancel = currentPlanCancel;
    long seq = sessionSeq.get();
    spliceInFlight.set(true);

    plannerExecutor.execute(
        () -> {
          try {
            if (planCancel.get() || seq != sessionSeq.get() || !running.get()) {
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
                    planCancel::get);
            if (planCancel.get()
                || seq != sessionSeq.get()
                || !running.get()
                || suffix.isEmpty()) {
              return;
            }
            lastNodesExpanded += suffix.nodesExpanded();
            NavPath live = activePath.get();
            if (live == basePath) {
              try {
                activePath.set(live.spliceWith(suffix, Math.max(0, minPrefixCursor), false));
              } catch (IllegalArgumentException ignored) {
                activePath.set(suffix);
                policyResetPending.set(true);
              }
            }
          } finally {
            spliceInFlight.set(false);
          }
        });
  }

  private void stopInternal(Phase nextPhase, String reason) {
    sessionSeq.incrementAndGet();
    currentPlanCancel.set(true);
    running.set(false);
    replanInFlight.set(false);
    spliceInFlight.set(false);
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
    if (ownsVirtualInput) {
      VirtualInput.clear();
      ownsVirtualInput = false;
    }

    Minecraft mc = Minecraft.getInstance();
    LocalPlayer currentPlayer = mc != null ? mc.player : null;
    if (ownedSprint && playerRef != null) {
      playerRef.setSprinting(false);
    }
    if (ownedFlight
        && playerRef != null
        && playerRef == currentPlayer
        && playerRef.onGround()) {
      setFlying(playerRef, false);
    }
    ownedSprint = false;
    ownedFlight = false;
    hadFlightPermission = false;
    armedMode = false;
    leaseEpoch = 0L;
    playerRef = null;
    levelRef = null;
    targetPos = null;
    activeGoal = null;
    activeSnapshot = null;

    phase = nextPhase;
    lastReason = reason;
    NavigationEngine.clearActive(this);
  }

  private boolean isAuthorized(Minecraft mc) {
    if (mc == null
        || mc.player == null
        || mc.level == null
        || mc.player != playerRef
        || mc.level != levelRef
        || mc.screen != null
        || mc.isPaused()
        || Agent.paused) {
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

  private static BlockPos findPassageClickTarget(
      ClientLevel level, LocalPlayer player, BlockPos doorPos) {
    if (!level.hasChunkAt(doorPos)) {
      return null;
    }
    BlockState lower = level.getBlockState(doorPos);
    BlockState upper = level.hasChunkAt(doorPos.above()) ? level.getBlockState(doorPos.above()) : Blocks.AIR.defaultBlockState();
    if (lower.is(Blocks.IRON_DOOR) || upper.is(Blocks.IRON_DOOR)) {
      BlockPos best = null;
      double bestDist = Double.MAX_VALUE;
      BlockPos origin = player.blockPosition();
      for (BlockPos p :
          BlockPos.betweenClosed(doorPos.offset(-2, -1, -2), doorPos.offset(2, 2, 2))) {
        if (!level.hasChunkAt(p)) {
          continue;
        }
        BlockState s = level.getBlockState(p);
        if (!s.is(BlockTags.BUTTONS) && !s.is(Blocks.LEVER)) {
          continue;
        }
        if (Reach.mineFrom(p, player.getEyePosition()) == null) {
          continue;
        }
        double dist = p.distSqr(origin);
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
    if (mc == null || mc.options == null || cmd == null) {
      if (ownsVirtualInput) {
        VirtualInput.clear();
        ownsVirtualInput = false;
      }
      return;
    }
    Set<Integer> keys = leaseKeysForCommand(cmd, mc);
    if (keys.isEmpty()) {
      if (ownsVirtualInput) {
        VirtualInput.clear();
        ownsVirtualInput = false;
      }
      return;
    }
    VirtualInput.begin(keys);
    VirtualInput.beat();
    ownsVirtualInput = true;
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
    if (cmd.jump() || cmd.flyAscend()) {
      addKeyCode(keys, opts.keyJump);
    }
    if (cmd.sneak() || cmd.flyDescend()) {
      addKeyCode(keys, opts.keyShift);
    }
    if (cmd.sprint() && cmd.moveForward() > 0.1f && !cmd.sneak() && !cmd.flyDescend()) {
      addKeyCode(keys, opts.keySprint);
    }
    return keys;
  }

  private static void addKeyCode(Set<Integer> keys, KeyMapping mapping) {
    if (mapping != null && mapping.getKey().getType() == InputConstants.Type.KEYSYM) {
      keys.add(mapping.getKey().getValue());
    }
  }

  private static void zeroInput(net.minecraft.client.player.Input input) {
    input.up = false;
    input.down = false;
    input.left = false;
    input.right = false;
    input.forwardImpulse = 0.0f;
    input.leftImpulse = 0.0f;
    input.jumping = false;
    input.shiftKeyDown = false;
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
