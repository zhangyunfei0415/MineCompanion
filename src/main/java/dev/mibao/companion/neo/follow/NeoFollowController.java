package dev.mibao.companion.neo.follow;

import dev.mibao.companion.NavigationEngine;
import dev.mibao.companion.Navigator;
import dev.mibao.companion.NeoFollowPolicyAccess;
import dev.mibao.companion.neo.input.InputControl;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.MovementInputUpdateEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.NeoForgeMod;

/** Client-only follow executor. All steering is gated by the active InputControl epoch. */
public final class NeoFollowController implements AutoCloseable {
  public enum Phase { STOPPED, WAITING_TARGET, GROUND, BLOCKED, TAKEOFF, FLYING, HOVER, LANDING }

  record Sample(double dx, double dy, double dz, boolean mayFly, boolean flying, boolean grounded,
                boolean targetFlying, boolean targetGrounded, double clearance, boolean blocked,
                boolean jumpClear, boolean ceiling, boolean descendClear, boolean safeLanding) {}

  record Motion(Phase phase, float yaw, float pitch, boolean forward, boolean up, boolean down,
                boolean sprint, boolean engageFlight, boolean disengageFlight) {
    static Motion idle(Phase phase) {
      return new Motion(phase, Float.NaN, Float.NaN, false, false, false, false, false, false);
    }
  }

  private static final int MAX_LANDING_TICKS = 80;
  // The client thread owns lifecycle transitions for this independently armed lane.
  private static NeoFollowController activeController;

  /** Relinquishes the armed follow lease before another engine acquires movement. */
  public static void stopForNavigation() {
    if (activeController != null) activeController.stop();
  }
  private final BooleanSupplier permitted;
  private final Consumer<ClientTickEvent.Pre> tickListener = this::tick;
  private final Consumer<MovementInputUpdateEvent> movementListener = this::movement;
  private final Consumer<ClientPlayerNetworkEvent.LoggingOut> logoutListener = this::logout;
  private UUID target;
  private LocalPlayer player;
  private ClientLevel level;
  private long epoch;
  private String range;
  private boolean sprint;
  private boolean lease;
  private boolean ownedFlight;
  private boolean ownedSprint;
  private boolean hadFlightPermission;
  private boolean chasing;
  private int landingTicks;
  private Motion motion = Motion.idle(Phase.STOPPED);

  /** Create once on the client thread. The authorization supplier must reflect the active driver. */
  public NeoFollowController(BooleanSupplier permitted) {
    this.permitted = Objects.requireNonNull(permitted);
    NeoForge.EVENT_BUS.addListener(tickListener);
    NeoForge.EVENT_BUS.addListener(movementListener);
    NeoForge.EVENT_BUS.addListener(logoutListener);
  }

  public boolean start(UUID playerToFollow, String rangeMode, boolean allowSprint) {
    Minecraft mc = Minecraft.getInstance();
    if (playerToFollow == null || !Navigator.motionAllowed()
        || !InputControl.isArmed() || !permitted.getAsBoolean()
        || mc.gui.screen() != null || playerToFollow.equals(mc.player.getUUID())) return false;
    NavigationEngine.cancelActive("follow takeover");
    if (target == null && InputControl.hasLease(InputControl.epoch())) return false;
    stopForNavigation();
    target = playerToFollow;
    player = mc.player;
    level = mc.level;
    epoch = InputControl.epoch();
    range = rangeMode;
    sprint = allowSprint;
    hadFlightPermission = canFly(player);
    motion = Motion.idle(Phase.WAITING_TARGET);
    activeController = this;
    return true;
  }

  public Phase phase() {
    return target == null || !authorized() ? Phase.STOPPED : motion.phase();
  }

  public void stop() {
    if (activeController == this) activeController = null;
    if (lease) InputControl.endLease(epoch);
    if (ownedSprint && player != null) player.setSprinting(false);
    if (ownedFlight && player != null && player.onGround() && authorized()) setFlying(false);
    // An airborne stop releases motion immediately and leaves normal player flight available.
    target = null;
    player = null;
    level = null;
    lease = ownedFlight = ownedSprint = hadFlightPermission = chasing = false;
    landingTicks = 0;
    motion = Motion.idle(Phase.STOPPED);
  }

  @Override
  public void close() {
    stop();
    NeoForge.EVENT_BUS.unregister(tickListener);
    NeoForge.EVENT_BUS.unregister(movementListener);
    NeoForge.EVENT_BUS.unregister(logoutListener);
  }

  private void logout(ClientPlayerNetworkEvent.LoggingOut event) {
    stop();
  }

  private boolean authorized() {
    var mc = Minecraft.getInstance();
    return Navigator.motionAllowed()
        && InputControl.isArmed() && InputControl.epoch() == epoch && permitted.getAsBoolean()
        && player == mc.player && level == mc.level && mc.gui.screen() == null && !mc.isPaused();
  }

  private void tick(ClientTickEvent.Pre event) {
    if (target == null) return;
    if (NavigationEngine.anyExternalActive()) {
      stop();
      return;
    }
    if (!authorized() || (hadFlightPermission || player.getAbilities().flying) && !canFly(player) || player.isPassenger()
        || player.isFallFlying() || player.isSpectator()) {
      stop();
      return;
    }
    if (!InputControl.beginLease(epoch, Set.of(), 350, false)) {
      stop();
      return;
    }
    lease = true;
    Player leader = level.getPlayerByUUID(target);
    if (leader == null || !leader.isAlive() || leader.isSpectator()) {
      motion = Motion.idle(Phase.WAITING_TARGET);
      chasing = false;
      landingTicks = 0;
      return;
    }
    Sample sample = sample(player, leader, level);
    hadFlightPermission |= sample.mayFly();
    motion = plan(sample, range, sprint, chasing, landingTicks);
    landingTicks = motion.phase() == Phase.LANDING
        || landingTicks >= MAX_LANDING_TICKS && motion.phase() == Phase.HOVER ? landingTicks + 1 : 0;
    chasing = motion.forward() || motion.phase() == Phase.BLOCKED && chasing;
    if (!sample.flying()) ownedFlight = false;
    if (motion.engageFlight() && !sample.flying()) {
      setFlying(true);
      ownedFlight = true;
    } else if (motion.disengageFlight() && ownedFlight
        && player.onGround() && Math.abs(player.getDeltaMovement().y) < 0.08) {
      setFlying(false);
      ownedFlight = false;
    }
  }

  private void movement(MovementInputUpdateEvent event) {
    if (target == null || event.getEntity() != player || !authorized()
        || NavigationEngine.anyExternalActive() || !InputControl.hasLease(epoch)) return;
    if (hadFlightPermission && !canFly(player)) {
      stop();
      return;
    }
    if (Float.isFinite(motion.yaw())) player.setYRot(motion.yaw());
    if (Float.isFinite(motion.pitch())) player.setXRot(motion.pitch());
    var input = event.getInput();
    boolean curShift = input.keyPresses != null && input.keyPresses.shift();
    input.keyPresses =
        new net.minecraft.world.entity.player.Input(
            motion.forward(),
            false,
            false,
            false,
            motion.up(),
            curShift || motion.down(),
            motion.sprint());
    dev.mibao.companion.PlayerControls.setMoveVector(input, 0.0f, motion.forward() ? 1.0f : 0.0f);
    if (motion.sprint() && !player.isSprinting()) {
      player.setSprinting(true);
      ownedSprint = true;
    } else if (!motion.sprint() && ownedSprint) {
      player.setSprinting(false);
      ownedSprint = false;
    }
  }

  private static boolean canFly(LocalPlayer player) {
    return dev.mibao.companion.neo.nav.client.ChunkNavSnapshotBuilder.hasFlightCapability(player);
  }

  private void setFlying(boolean flying) {
    if (player.getAbilities().flying == flying) return;
    player.getAbilities().flying = flying;
    player.onUpdateAbilities();
  }

  static Motion plan(Sample s, String range, boolean sprint, boolean chasing, int landingTicks) {
    double horizontal = Math.hypot(s.dx(), s.dz());
    float yaw = horizontal < 0.001 ? Float.NaN : (float) Math.toDegrees(Math.atan2(-s.dx(), s.dz()));
    boolean fly = NeoFollowPolicyAccess.fly(s.mayFly(), s.flying(), s.targetFlying(), s.targetGrounded(),
        s.clearance(), s.dy(), horizontal, s.blocked() && !s.jumpClear());
    boolean land = NeoFollowPolicyAccess.land(s.flying(), s.targetFlying(), s.targetGrounded(),
        s.clearance(), s.dy(), horizontal, s.safeLanding());
    boolean approachFromAbove = s.flying() && s.mayFly() && s.dy() < -2.2 && s.descendClear();
    if (s.flying()) {
      if (land && !s.grounded()) {
        return landingTicks >= MAX_LANDING_TICKS ? Motion.idle(Phase.HOVER)
            : new Motion(Phase.LANDING, yaw, 0, false, false, s.descendClear(), false, false, false);
      }
      if ((!land || !s.grounded()) && !fly && !approachFromAbove) return Motion.idle(Phase.HOVER);
    }
    if ((fly || approachFromAbove) && !land) {
      if (!s.flying()) {
        return s.ceiling() ? Motion.idle(Phase.BLOCKED)
            : new Motion(Phase.TAKEOFF, yaw, 0, false, true, false, false, true, false);
      }
      var steer = NeoFollowPolicyAccess.steer(s.dx(), s.dy(), s.dz(), range, chasing, sprint,
          s.blocked(), s.ceiling(), s.descendClear());
      boolean forward = steer.forward() && !s.blocked();
      Phase phase = forward || steer.ascend() || steer.descend() ? Phase.FLYING : Phase.HOVER;
      return new Motion(phase, yaw, steer.pitch(), forward, steer.ascend(),
          steer.descend(), forward && steer.sprint(), false, false);
    }
    boolean chase = NeoFollowPolicyAccess.chase(horizontal, chasing, range);
    boolean jump = chase && s.blocked() && s.jumpClear() && s.grounded();
    boolean forward = chase && (!s.blocked() || jump);
    return new Motion(chase && !forward ? Phase.BLOCKED : Phase.GROUND, yaw, 0,
        forward, jump, false, forward && !jump && sprint && horizontal > 11, false, land && s.grounded());
  }

  private static Sample sample(LocalPlayer player, Player target, ClientLevel level) {
    double dx = target.getX() - player.getX();
    double dy = target.getY() - player.getY();
    double dz = target.getZ() - player.getZ();
    double distance = Math.hypot(dx, dz);
    double step = Math.min(distance, 0.9);
    double nx = distance < 0.001 ? 0 : dx / distance * step;
    double nz = distance < 0.001 ? 0 : dz / distance * step;
    AABB self = player.getBoundingBox();
    AABB ahead = self.move(nx, 0, nz);
    AABB aboveAhead = ahead.move(0, 1, 0);
    boolean flying = player.getAbilities().flying;
    boolean aheadSolid = !clear(level, player, ahead);
    boolean blocked = aheadSolid || !flying && !safeSupport(level, ahead, 1.25);
    boolean ceiling = !clear(level, player, self.move(0, 0.45, 0));
    boolean jump = aheadSolid && !ceiling && clear(level, player, self.move(0, 1, 0))
        && clear(level, player, aboveAhead) && safeSupport(level, aboveAhead, 0.75);
    double clearance = clearanceBelow(level, target.getBoundingBox(), 8);
    boolean targetGround = clearance < 0 ? target.onGround() : clearance < 0.35;
    boolean targetAir = target.getAbilities().flying
        || !targetGround && !target.isInWater() && !target.onClimbable() && clearance >= 1.5;
    boolean safeLanding = safeSupport(level, self, 3.25);
    boolean descend = player.getY() > level.getMinY() + 2
        && loadedAndSafe(level, self.move(0, -0.7, 0));
    return new Sample(dx, dy, dz, canFly(player), flying, player.onGround(), targetAir, targetGround,
        targetGround || target.isInWater() || target.onClimbable() ? 0 : Math.max(0, clearance),
        blocked, jump, ceiling, descend, safeLanding);
  }

  private static boolean clear(ClientLevel level, Player player, AABB box) {
    return loadedAndSafe(level, box) && level.noCollision(player, box);
  }

  private static boolean loadedAndSafe(ClientLevel level, AABB box) {
    for (BlockPos pos : cells(box)) {
      if (level.isOutsideBuildHeight(pos) || !level.hasChunkAt(pos) || hazard(level, pos)) return false;
    }
    return true;
  }

  private static boolean hazard(ClientLevel level, BlockPos pos) {
    var state = level.getBlockState(pos);
    return !state.getFluidState().isEmpty() || state.is(BlockTags.FIRE) || state.is(BlockTags.CAMPFIRES)
        || state.is(Blocks.CACTUS) || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.POWDER_SNOW)
        || state.is(Blocks.SWEET_BERRY_BUSH) || state.is(Blocks.WITHER_ROSE)
        || state.is(Blocks.POINTED_DRIPSTONE);
  }

  private static boolean safeSupport(ClientLevel level, AABB box, double maxDrop) {
    // Require a continuous safe column and support under all four footprint samples.
    var feet = box.deflate(0.055, 0, 0.055);
    return loadedAndSafe(level, new AABB(feet.minX, feet.minY - maxDrop, feet.minZ,
        feet.maxX, feet.minY + 0.05, feet.maxZ))
        && supportAt(level, feet.minX, feet.minY, feet.minZ, maxDrop)
        && supportAt(level, feet.minX, feet.minY, feet.maxZ, maxDrop)
        && supportAt(level, feet.maxX, feet.minY, feet.minZ, maxDrop)
        && supportAt(level, feet.maxX, feet.minY, feet.maxZ, maxDrop);
  }

  private static boolean supportAt(ClientLevel level, double x, double y, double z, double maxDrop) {
    double clearance = clearanceBelow(level, new AABB(x, y, z, x, y, z), maxDrop);
    return clearance >= 0 && clearance <= maxDrop;
  }

  private static double clearanceBelow(ClientLevel level, AABB box, double depth) {
    double nearest = Double.POSITIVE_INFINITY;
    var column = new AABB(box.minX, box.minY - depth, box.minZ, box.maxX, box.minY, box.maxZ);
    for (BlockPos pos : cells(column)) {
      if (!level.hasChunkAt(pos)) return -1;
      var state = level.getBlockState(pos);
      for (var shape : state.getCollisionShape(level, pos).toAabbs()) {
        var bounds = shape.move(pos.getX(), pos.getY(), pos.getZ());
        if (bounds.maxX >= box.minX && bounds.minX <= box.maxX && bounds.maxZ >= box.minZ
            && bounds.minZ <= box.maxZ && bounds.maxY <= box.minY + 0.06) {
          nearest = Math.min(nearest, Math.max(0, box.minY - bounds.maxY));
        }
      }
      if (!state.getFluidState().isEmpty()) nearest = Math.min(nearest, Math.max(0, box.minY - pos.getY() - 0.9));
    }
    return nearest;
  }

  private static Iterable<BlockPos> cells(AABB box) {
    return BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ),
        BlockPos.containing(box.maxX, box.maxY, box.maxZ));
  }
}
