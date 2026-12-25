package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Locale;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Semantic Pipez pipe side configuration tool ({@code configure_pipe}). Prepares a wrench, finds a
 * real OUTLINE raycast hitting the target pipe arm or core face (repositioning if occluded), sneaks,
 * clicks one transition at a time, and verifies the resulting side state from client pipe data.
 */
final class ConfigurePipeJob extends Actions.Job {
  private static final TagKey<Item> TAG_WRENCH_C =
      TagKey.create(Registries.ITEM, Identifier.fromNamespaceAndPath("c", "tools/wrench"));
  private static final TagKey<Item> TAG_WRENCH_FORGE =
      TagKey.create(Registries.ITEM, Identifier.fromNamespaceAndPath("forge", "tools/wrench"));

  private final BlockPos pos;
  private final Direction side;
  private final PipezCompat.TargetMode targetMode;
  private final String wrenchFilter;
  private final SneakHold sneakHold = new SneakHold();
  private final AimGate aim = new AimGate();
  private final Navigator nav = new Navigator();
  private final int oldSlot;

  private InventoryMove wrenchMove;
  private PipezCompat.SideState beforeState = PipezCompat.SideState.NONE;
  private PipezCompat.SideState clickBeforeState = PipezCompat.SideState.NONE;
  private PipezCompat.ClickTarget pendingTarget;
  private boolean movingToVantage, waitingVerify, initialized;
  private int clicks, verifyTicks;

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  ConfigurePipeJob(JsonObject args, Consumer<String> done) {
    super(done);
    this.pos = Actions.target(args);
    this.side = PipezCompat.parseDirection(SkillCatalog.required(args, "side"));
    this.targetMode = PipezCompat.TargetMode.parse(SkillCatalog.required(args, "mode"));
    this.wrenchFilter = Agent.str(args, "wrench", "").trim();
    this.oldSlot = mc().player != null ? mc().player.getInventory().getSelectedSlot() : 0;
  }

  private boolean matchesWrench(ItemStack stack) {
    if (stack == null || stack.isEmpty()) return false;
    if (!wrenchFilter.isBlank()) return Actions.match(stack, wrenchFilter);
    String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
    return id.equals("pipez:wrench")
        || stack.is(TAG_WRENCH_C)
        || stack.is(TAG_WRENCH_FORGE)
        || id.contains("wrench")
        || id.equals("mekanism:configurator");
  }

  private BlockHitResult raycastStep(Minecraft mc, Vec3 eye, PipezCompat.ClickTarget target) {
    double range = NeoItemCompat.blockReach() - 0.05;
    for (double[] local : PipezCompat.candidateLocalHitPoints(side.getName(), target)) {
      Vec3 aimPoint = new Vec3(pos.getX() + local[0], pos.getY() + local[1], pos.getZ() + local[2]);
      Vec3 delta = aimPoint.subtract(eye);
      double dist = delta.length();
      if (dist < 1e-4 || dist > range) continue;
      Vec3 end = eye.add(delta.scale(Math.min(range + 0.25, dist + 0.35) / dist));
      BlockHitResult hit =
          mc.level.clip(
              new ClipContext(
                  eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, CollisionContext.empty()));
      if (hit.getType() != HitResult.Type.BLOCK || hit.isInside() || !hit.getBlockPos().equals(pos)) {
        continue;
      }
      Vec3 loc = hit.getLocation();
      if (PipezCompat.isValidPipeHit(
          loc.x - pos.getX(),
          loc.y - pos.getY(),
          loc.z - pos.getZ(),
          hit.getDirection().getName(),
          side.getName(),
          target)) {
        return hit;
      }
    }
    return null;
  }

  private BlockPos findVantagePoint(Minecraft mc, PipezCompat.ClickTarget target) {
    double eyeH = mc.player.getEyeHeight(net.minecraft.world.entity.Pose.CROUCHING);
    double[][] eyeOffsets = {{0.5, 0.5}, {0.75, 0.5}, {0.25, 0.5}, {0.5, 0.75}, {0.5, 0.25}};
    BlockPos best = null;
    double bestDist = Double.MAX_VALUE;
    for (int dx = -4; dx <= 4; dx++) {
      for (int dy = -2; dy <= 2; dy++) {
        for (int dz = -4; dz <= 4; dz++) {
          BlockPos stand = pos.offset(dx, dy, dz);
          if (!mc.level.hasChunkAt(stand) || !mc.level.hasChunkAt(stand.below())) continue;
          if (!mc.level.getBlockState(stand).getCollisionShape(mc.level, stand).isEmpty()) continue;
          if (!mc.level.getBlockState(stand.above()).getCollisionShape(mc.level, stand.above()).isEmpty())
            continue;
          if (mc.level.getBlockState(stand.below()).getCollisionShape(mc.level, stand.below()).isEmpty())
            continue;
          for (double[] off : eyeOffsets) {
            Vec3 eye = new Vec3(stand.getX() + off[0], stand.getY() + eyeH, stand.getZ() + off[1]);
            if (raycastStep(mc, eye, target) != null) {
              double d = stand.distSqr(mc.player.blockPosition());
              if (d < bestDist) {
                bestDist = d;
                best = stand.immutable();
              }
              break;
            }
          }
        }
      }
    }
    return best;
  }

  @Override
  void tick() {
    if (++ticks > 600) {
      finishError("PIPE_TIMEOUT", "失败：[PIPE_TIMEOUT] 管道配置超时（已点击 " + clicks + " 次）");
      return;
    }
    var mc = mc();
    if (mc.player == null || mc.level == null || mc.gameMode == null) {
      finishError("NO_WORLD", "失败：世界未就绪");
      return;
    }
    if (!mc.level.hasChunkAt(pos)) {
      finishError("UNLOADED_TARGET", "失败：[UNLOADED_TARGET] 目标管道未加载");
      return;
    }
    BlockState state = mc.level.getBlockState(pos);
    if (!PipezCompat.isPipezBlock(state)) {
      finishError(
          "NOT_A_PIPE",
          "失败：[NOT_A_PIPE] 目标方块不是 Pipez 管道: "
              + BuiltInRegistries.BLOCK.getKey(state.getBlock()));
      return;
    }
    if (!initialized) {
      initialized = true;
      beforeState = PipezCompat.readSideState(mc.level, pos, side);
      boolean samePipe = PipezCompat.isNeighborSamePipe(mc.level, pos, side);
      boolean connectable = PipezCompat.isNeighborConnectable(mc.level, pos, side);
      var plan = PipezCompat.planTransitions(beforeState, targetMode, samePipe, connectable);
      if (!plan.valid()) {
        finishError("PIPE_INVALID", "失败：" + plan.error());
        return;
      }
      if (plan.alreadyMatches()) {
        finishVerified(beforeState);
        return;
      }
      wrenchMove = InventoryMove.ensure(this::matchesWrench);
    }

    if (wrenchMove != null) {
      Actions.status = "配置管道 · 准备扳手";
      int r = wrenchMove.tick();
      if (r < 0) {
        finishError("MISSING_WRENCH", "失败：[MISSING_WRENCH] 背包未找到可用扳手（" + wrenchMove.error + "）");
        return;
      }
      if (r == 0) return;
      mc.player.getInventory().setSelectedSlot(wrenchMove.readySlot);
      wrenchMove = null;
      return;
    }

    if (waitingVerify) {
      PipezCompat.SideState current = PipezCompat.readSideState(mc.level, pos, side);
      if (current != clickBeforeState) {
        waitingVerify = false;
        verifyTicks = 0;
        pendingTarget = null;
        boolean samePipe = PipezCompat.isNeighborSamePipe(mc.level, pos, side);
        boolean connectable = PipezCompat.isNeighborConnectable(mc.level, pos, side);
        var plan = PipezCompat.planTransitions(current, targetMode, samePipe, connectable);
        if (plan.alreadyMatches()) {
          finishVerified(current);
          return;
        }
        if (!plan.valid() || clicks >= 4) {
          finishError(
              "PIPE_STATE_MISMATCH",
              "部分完成：[PIPE_STATE_MISMATCH] 管道端面当前为 " + current.wire + "，未到达 " + targetMode.wire);
          return;
        }
      } else if (++verifyTicks > 25) {
        finishError(
            "PIPE_CLICK_UNCONFIRMED",
            "部分完成：[PIPE_CLICK_UNCONFIRMED] 扳手点击后 25 tick 内状态未变化（当前="
                + current.wire
                + "，已点击 "
                + clicks
                + " 次）");
      }
      return;
    }

    if (pendingTarget == null) {
      PipezCompat.SideState current = PipezCompat.readSideState(mc.level, pos, side);
      boolean samePipe = PipezCompat.isNeighborSamePipe(mc.level, pos, side);
      boolean connectable = PipezCompat.isNeighborConnectable(mc.level, pos, side);
      var plan = PipezCompat.planTransitions(current, targetMode, samePipe, connectable);
      if (plan.alreadyMatches()) {
        finishVerified(current);
        return;
      }
      if (!plan.valid() || plan.steps().isEmpty()) {
        finishError("PIPE_INVALID", "失败：" + plan.error());
        return;
      }
      pendingTarget = plan.steps().get(0);
    }

    Actions.status = "配置管道 · " + side.getName() + " → " + targetMode.wire + " (" + pendingTarget + ")";
    if (movingToVantage) {
      int r = nav.tick();
      if (r < 0) {
        finishError("PIPE_FACE_OCCLUDED", "失败：[PIPE_FACE_OCCLUDED] 无法走到可见站位：" + nav.error());
        return;
      }
      if (r == 0) return;
      movingToVantage = false;
    }

    if (!sneakHold.holdReady("configure_pipe")) {
      if (sneakHold.failed()) {
        finishError("SNEAK_DENIED", "失败：[SNEAK_DENIED] 无法进入潜行状态以使用管道扳手");
      }
      return;
    }

    BlockHitResult hit = raycastStep(mc, mc.player.getEyePosition(), pendingTarget);
    if (hit == null) {
      sneakHold.release();
      BlockPos vantage = findVantagePoint(mc, pendingTarget);
      if (vantage == null || !nav.startExact(vantage)) {
        finishError(
            "PIPE_FACE_OCCLUDED",
            "失败：[PIPE_FACE_OCCLUDED] 无法从当前或附近 4 格内瞄准管道 "
                + side.getName()
                + " 的 "
                + pendingTarget);
        return;
      }
      movingToVantage = true;
      return;
    }

    if (!aim.ready(hit.getLocation())) return;
    if (!mc.player.isShiftKeyDown()) return;
    if (!matchesWrench(mc.player.getMainHandItem())) {
      wrenchMove = InventoryMove.ensure(this::matchesWrench);
      return;
    }

    clickBeforeState = PipezCompat.readSideState(mc.level, pos, side);
    mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
    clicks++;
    waitingVerify = true;
    verifyTicks = 0;
  }

  private void finishVerified(PipezCompat.SideState after) {
    JsonObject out = new JsonObject();
    out.addProperty("source", "configure_pipe");
    out.addProperty("status", "verified");
    out.addProperty("business_success", true);
    out.addProperty("block", BuiltInRegistries.BLOCK.getKey(mc().level.getBlockState(pos).getBlock()).toString());
    JsonArray p = new JsonArray();
    p.add(pos.getX());
    p.add(pos.getY());
    p.add(pos.getZ());
    out.add("pos", p);
    out.addProperty("side", side.getName());
    out.addProperty("before_state", beforeState.wire);
    out.addProperty("after_state", after.wire);
    out.addProperty("clicks", clicks);
    JsonObject info = PipezCompat.inspectPipe(mc().level, pos);
    if (info != null) out.add("pipez", info);
    out.addProperty(
        "summary",
        "成功：管道 "
            + pos.toShortString()
            + " "
            + side.getName()
            + " 面已从 "
            + beforeState.wire
            + " 设为 "
            + after.wire
            + "（点击 "
            + clicks
            + " 次）。");
    finish(out.toString());
  }

  private void finishError(String code, String msg) {
    JsonObject out = new JsonObject();
    out.addProperty("source", "configure_pipe");
    out.addProperty("status", clicks > 0 ? "partial" : "failed");
    out.addProperty("business_success", false);
    out.addProperty("reason_code", code);
    out.addProperty("side", side.getName());
    out.addProperty("clicks", clicks);
    out.addProperty("summary", msg);
    finish(out.toString());
  }

  @Override
  void stop() {
    sneakHold.release();
    nav.stop();
    if (wrenchMove != null) wrenchMove.stop();
    if (mc().player != null) mc().player.getInventory().setSelectedSlot(oldSlot);
    super.stop();
  }

  @Override
  String interrupted() {
    return "管道配置已停止；已点击 " + clicks + " 次，请用 inspect_block 核对当前端面状态。";
  }
}
