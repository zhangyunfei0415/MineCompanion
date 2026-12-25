package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.*;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.*;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Bounded flat-floor builder backed by {@link PlatformControlStep}. */
public final class PlatformJob extends Actions.Job {
  private static JsonObject last = new JsonObject();
  private final PlatformPlan.Area area;
  private final String item;
  private final Block block;
  private final boolean isSlab;
  private final SlabType targetSlabType;
  private final double targetSurfaceY;
  private final List<PlatformPlan.Cell> cells;
  private final PlatformPlan.Layout layout;
  private final String scope = Store.scope() + "|" + dimension;
  private final int oldSlot, delay;
  private final boolean creative;
  private final SneakHold sneakHold = new SneakHold();
  private final PlatformControlStep controller = new PlatformControlStep();
  private boolean started, finished, terminalPublished;
  private long generation;
  private InventoryMove prepare;
  private AimGate aim = new AimGate();
  private BlockHitResult lockedHit;
  private BlockPos lockedClickPos;
  private Direction lockedFace;
  private String fingerprint = "";
  private int pendingTxSlot = -1;
  private long pendingBlockCheckRev;
  private int lastSkipResetPlaced = -1;

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  private BlockPos pos(PlatformPlan.Cell c) {
    return new BlockPos(c.x(), area.y(), c.z());
  }

  public PlatformJob(PlatformPlan.Area area, String item, int delay, Consumer<String> done) {
    this(area, item, delay, "", done);
  }

  public PlatformJob(
      PlatformPlan.Area area, String item, int delay, String halfArg, Consumer<String> done) {
    super(done);
    this.area = area;
    this.delay = delay;
    this.controller.setDelayTicks(delay);
    cells = area.cells();
    layout = PlatformPlan.Layout.of(area);
    var resource = ResourceLocation.tryParse(item);
    if (resource == null
        || !BuiltInRegistries.ITEM.containsKey(resource)
        || !(BuiltInRegistries.ITEM.get(resource) instanceof BlockItem bi))
      throw new IllegalArgumentException("[BUILD_MATERIAL] 指定普通完整方块或半砖注册ID");
    this.item = resource.toString();
    block = bi.getBlock();
    boolean slabBlock = block instanceof SlabBlock;
    String normHalf = halfArg == null ? "" : halfArg.strip().toLowerCase(Locale.ROOT);
    if (slabBlock) {
      this.isSlab = true;
      if (normHalf.isEmpty() || normHalf.equals("bottom")) {
        this.targetSlabType = SlabType.BOTTOM;
      } else if (normHalf.equals("top")) {
        this.targetSlabType = SlabType.TOP;
      } else {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] half须为 bottom 或 top");
      }
      this.targetSurfaceY =
          area.y() + (this.targetSlabType == SlabType.BOTTOM ? 0.5 : 1.0);
    } else {
      this.isSlab = false;
      this.targetSlabType = null;
      this.targetSurfaceY = area.y() + 1.0;
    }
    if (block instanceof FallingBlock
        || block instanceof LeavesBlock
        || block instanceof EntityBlock
        || block instanceof TntBlock
        || block == Blocks.MAGMA_BLOCK
        || (!slabBlock
            && !Block.isShapeFullBlock(
                block.defaultBlockState().getCollisionShape(mc().level, mc().player.blockPosition()))))
      throw new IllegalArgumentException("[BUILD_MATERIAL] 仅支持非掉落/非机器的完整实体方块或半砖");
    creative = mc().gameMode.getPlayerMode() == GameType.CREATIVE;
    if (!creative && mc().gameMode.getPlayerMode() != GameType.SURVIVAL)
      throw new IllegalArgumentException("[MODE_REQUIRED] 需要生存或创造模式");
    oldSlot = mc().player.getInventory().selected;
    validateArea(area, isSlab, targetSurfaceY);
  }

  public static void validateArea(PlatformPlan.Area a) {
    validateArea(a, false, a.y() + 1.0);
  }

  public static void validateArea(PlatformPlan.Area a, boolean allowSlab, double targetSurfaceY) {
    var p = mc().player;
    if (a.y() < mc().level.getMinBuildHeight() || a.y() >= mc().level.getMaxBuildHeight() - 2)
      throw new IllegalArgumentException("[BUILD_BOUNDS] 地板高度超出建筑范围");
    double dx = Math.max(Math.max(a.x() - p.getX(), 0), p.getX() - (a.x() + a.width()));
    double dz = Math.max(Math.max(a.z() - p.getZ(), 0), p.getZ() - (a.z() + a.depth()));
    boolean yOk =
        allowSlab
            ? (p.getY() >= a.y() + 0.35 && p.getY() <= a.y() + 1.20)
            : Math.abs(p.getY() - targetSurfaceY) <= .2;
    if (dx * dx + dz * dz > 36 || !yOk)
      throw new IllegalArgumentException("[BUILD_START] 请站在同高度、距离施工范围6格内的实体平台上");
  }

  private boolean confirmedSolidCell(PlatformPlan.Cell c) {
    var pt = controller.pendingTx();
    if (pt != null && c.equals(pt.target())) return false;
    var b = pos(c);
    if (!mc().level.hasChunkAt(b)) return false;
    var state = mc().level.getBlockState(b);
    var name = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
    return state.getFluidState().isEmpty()
        && !name.contains("magma")
        && !name.contains("campfire")
        && !name.contains("cactus")
        && !(state.getBlock() instanceof FallingBlock)
        && !(state.getBlock() instanceof LeavesBlock)
        && (state.getBlock() instanceof SlabBlock
            || Block.isShapeFullBlock(state.getCollisionShape(mc().level, b)));
  }

  private double cellSurfaceY(PlatformPlan.Cell c) {
    var b = pos(c);
    if (!mc().level.hasChunkAt(b)) return targetSurfaceY;
    var state = mc().level.getBlockState(b);
    if (state.getBlock() instanceof SlabBlock
        && state.getValue(SlabBlock.TYPE) == SlabType.BOTTOM) {
      return area.y() + 0.5;
    }
    return area.y() + 1.0;
  }

  private VoxelShape plannedTargetShape() {
    BlockState planned =
        isSlab ? block.defaultBlockState().setValue(SlabBlock.TYPE, targetSlabType) : block.defaultBlockState();
    return planned.getCollisionShape(mc().level, mc().player.blockPosition());
  }

  private AABB bodyAt(double x, double footY, double z, EntityDimensions dims) {
    double hw = dims.width * 0.5;
    return new AABB(x - hw, footY, z - hw, x + hw, footY + dims.height, z + hw);
  }

  private boolean clearAt(double x, double footY, double z, EntityDimensions dims) {
    return mc().level.noCollision(mc().player, bodyAt(x, footY + 0.01, z, dims));
  }

  private boolean walkable(PlatformPlan.Cell c) {
    if (!confirmedSolidCell(c)) return false;
    if (c.x() < Math.min(area.x(), mc().player.getBlockX()) - 3
        || c.x() > Math.max(area.x() + area.width(), mc().player.getBlockX()) + 3
        || c.z() < Math.min(area.z(), mc().player.getBlockZ()) - 3
        || c.z() > Math.max(area.z() + area.depth(), mc().player.getBlockZ()) + 3) {
      return false;
    }
    return clearAt(c.x() + 0.5, cellSurfaceY(c), c.z() + 0.5, mc().player.getDimensions(Pose.CROUCHING));
  }

  private BlockHitResult placementHitFor(
      PlatformPlan.Cell targetCell,
      PlatformPlan.Cell anchorCell,
      Vec3 eyePos,
      AABB candidateBody,
      VoxelShape targetShape) {
    BlockPos targetPos = pos(targetCell);
    if (Reach.bodyIntersectsShape(targetPos, candidateBody, targetShape)) return null;
    if (!isSlab) {
      return Reach.placementFrom(targetPos, eyePos, candidateBody, targetShape, null, hit -> true);
    }
    boolean targetIsBottom = targetSlabType == SlabType.BOTTOM;
    List<PlatformPlan.Cell> neighbors = new ArrayList<>(4);
    if (anchorCell != null) neighbors.add(anchorCell);
    for (var n : targetCell.neighbors()) {
      if (!n.equals(anchorCell)) neighbors.add(n);
    }
    for (var nb : neighbors) {
      if (!confirmedSolidCell(nb)) continue;
      var nbPos = pos(nb);
      var nbState = mc().level.getBlockState(nbPos);
      boolean nbIsSlab = nbState.getBlock() instanceof SlabBlock;
      boolean nbBottom = nbIsSlab && nbState.getValue(SlabBlock.TYPE) == SlabType.BOTTOM;
      boolean nbTop = nbIsSlab && nbState.getValue(SlabBlock.TYPE) == SlabType.TOP;
      double v = PlatformPlan.slabSideV(nbBottom, nbTop, targetIsBottom);
      if (v < 0) continue;
      int dx = targetCell.x() - nb.x();
      int dz = targetCell.z() - nb.z();
      if (Math.abs(dx) + Math.abs(dz) != 1) continue;
      Direction side =
          dx == 1 ? Direction.EAST : dx == -1 ? Direction.WEST : dz == 1 ? Direction.SOUTH : Direction.NORTH;
      BlockHitResult sideHit = Reach.faceAt(nbPos, eyePos, side, 0.5, v);
      if (sideHit != null && validPlacementResult(targetPos, sideHit)) return sideHit;
    }
    BlockHitResult fallback =
        Reach.placementFrom(targetPos, eyePos, candidateBody, targetShape, null, hit -> validPlacementResult(targetPos, hit));
    return fallback;
  }

  private boolean validPlacementResult(BlockPos targetPos, BlockHitResult hit) {
    if (hit == null) return false;
    var p = mc().player;
    var stack = p.getMainHandItem();
    if (!material(stack)) return false;
    var ctx = new BlockPlaceContext(p, InteractionHand.MAIN_HAND, stack, hit);
    if (!ctx.canPlace() || !ctx.getClickedPos().equals(targetPos)) return false;
    if (isSlab) {
      BlockState planned = block.getStateForPlacement(ctx);
      if (planned == null
          || !(planned.getBlock() instanceof SlabBlock)
          || planned.getValue(SlabBlock.TYPE) != targetSlabType) {
        return false;
      }
    }
    return true;
  }

  private double signedOutwardDistance(Vec3 eye, BlockHitResult hit) {
    if (hit == null || mc().level == null) return -1.0;
    BlockPos bp = hit.getBlockPos();
    var shape = mc().level.getBlockState(bp).getShape(mc().level, bp);
    if (shape.isEmpty()) return -1.0;
    AABB b = shape.bounds();
    return PlatformPlan.signedFaceOutwardDistance(
        eye.x, eye.y, eye.z,
        bp.getX(), bp.getY(), bp.getZ(),
        hit.getDirection().getName(),
        b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ);
  }

  private boolean isPureOutwardFace(PlatformPlan.Cell target, PlatformPlan.Cell anchor, BlockHitResult hit) {
    if (hit == null || target == null || anchor == null) return false;
    BlockPos anchorPos = pos(anchor);
    if (!hit.getBlockPos().equals(anchorPos)) return false;
    int dx = target.x() - anchor.x();
    int dz = target.z() - anchor.z();
    Direction expected =
        dx == 1 ? Direction.EAST : dx == -1 ? Direction.WEST : dz == 1 ? Direction.SOUTH : Direction.NORTH;
    return hit.getDirection() == expected;
  }

  private int materialCount() {
    int count = 0;
    for (int i = 0; i < 36; i++) {
      var s = mc().player.getInventory().getItem(i);
      if (!s.isEmpty()
          && !s.hasTag()
          && BuiltInRegistries.ITEM.getKey(s.getItem()).toString().equals(item))
        count += s.getCount();
    }
    return count;
  }

  private boolean material(ItemStack stack) {
    return !stack.isEmpty()
        && !stack.hasTag()
        && stack.getItem() instanceof BlockItem b
        && b.getBlock() == block;
  }

  private double currentBlockFriction() {
    var p = mc().player;
    BlockPos below = BlockPos.containing(p.getX(), p.getY() - 0.500001, p.getZ());
    if (!mc().level.hasChunkAt(below)) return 0.6;
    float f = mc().level.getBlockState(below).getFriction(mc().level, below, p);
    return Double.isFinite(f) && f > 0.0f ? f : 0.6;
  }

  private double currentSneakScale() {
    double v =
        Math.min(
            1.0,
            0.3
                + net.minecraft.world.item.enchantment.EnchantmentHelper.getSneakingSpeedBonus(
                    mc().player));
    return Double.isFinite(v) && v >= 0.0 ? Math.min(1.0, v) : 0.0;
  }

  private boolean authorizedNow() {
    return Agent.enabled
        && !Agent.paused
        && !LocalDialogue.editing
        && Companion.inputFocusPermitted();
  }

  public static JsonObject status() {
    return status(false);
  }

  public static JsonObject status(boolean includeTrace) {
    if (last.size() == 0 && Store.data.checkpoints.containsKey("platform_build"))
      last = Store.data.checkpoints.get("platform_build").deepCopy();
    var o = last.deepCopy();
    if (Actions.job instanceof PlatformJob job) {
      o = survey(job.area);
      o.addProperty("scope", job.scope);
      o.addProperty("state", "running");
      o.addProperty("placed_verified", job.controller.placed());
      o.addProperty("item", job.item);
      o.addProperty("phase", job.controller.state().name());
      o.addProperty("last_phase", job.controller.lastPhase().name());
      o.addProperty("last_return_reason", job.controller.lastReturnReason());
      o.addProperty("use_calls", job.controller.useCalls());
      o.addProperty("aim_attempts", job.controller.aimAttempts());
      o.addProperty("trace_count", job.controller.recentTrace().size());
      if (job.controller.activeTarget() != null) {
        o.addProperty("pending", job.pos(job.controller.activeTarget()).toShortString());
        o.addProperty(
            "cell_budget_used", job.controller.cellBudgetUsed(job.controller.activeTarget()));
      }
      if (job.controller.pendingTx() != null) {
        o.addProperty("pending_tx", job.pos(job.controller.pendingTx().target()).toShortString());
      }
      if (includeTrace) {
        var arr = new JsonArray();
        for (var tr : job.controller.recentTrace()) {
          var row = new JsonObject();
          row.addProperty("t", tr.tick());
          row.addProperty("s", tr.state().name());
          row.addProperty("x", Math.round(tr.x() * 1000.0) / 1000.0);
          row.addProperty("y", Math.round(tr.y() * 1000.0) / 1000.0);
          row.addProperty("z", Math.round(tr.z() * 1000.0) / 1000.0);
          row.addProperty("vx", Math.round(tr.vx() * 10000.0) / 10000.0);
          row.addProperty("vz", Math.round(tr.vz() * 10000.0) / 10000.0);
          row.addProperty("g", tr.onGround());
          row.addProperty("cr", tr.crouch());
          row.addProperty("sh", tr.shift());
          row.addProperty("hit", tr.hitValid());
          row.addProperty("d", Math.round(tr.signedDist() * 1000.0) / 1000.0);
          row.addProperty("note", tr.note());
          arr.add(row);
        }
        o.add("trace", arr);
      }
    }
    o.addProperty(
        "historical_context",
        !Agent.str(o, "scope", "").equals(Store.scope() + "|" + mc().level.dimension().location()));
    return o;
  }

  public static JsonObject preview(PlatformPlan.Area area) {
    validateArea(area, true, area.y() + 1.0);
    return survey(area);
  }

  private static JsonObject survey(PlatformPlan.Area area) {
    var o = new JsonObject();
    int air = 0, occupied = 0, unknown = 0;
    for (var c : area.cells()) {
      var p = new BlockPos(c.x(), area.y(), c.z());
      if (!mc().level.hasChunkAt(p)) unknown++;
      else if (mc().level.getBlockState(p).isAir() && mc().level.getFluidState(p).isEmpty()) air++;
      else occupied++;
    }
    o.addProperty("cells", area.width() * area.depth());
    o.addProperty("missing_air_cells", air);
    o.addProperty("preserved_existing", occupied);
    o.addProperty("unloaded", unknown);
    o.addProperty("floor_y", area.y());
    o.addProperty("note", "只填空气，不拆现有方块；预览不保证路径或材料足够");
    return o;
  }

  private void publish(String state, String reason) {
    if (!scope.equals(Store.scope() + "|" + mc().level.dimension().location())) return;
    var o = survey(area);
    o.addProperty("scope", scope);
    o.addProperty("state", state);
    o.addProperty("phase", controller.state().name());
    o.addProperty("last_phase", controller.lastPhase().name());
    o.addProperty("reason", reason);
    o.addProperty("placed_verified", controller.placed());
    o.addProperty("item", item);
    if (controller.activeTarget() != null)
      o.addProperty("pending", pos(controller.activeTarget()).toShortString());
    if (controller.pendingTx() != null)
      o.addProperty("pending_tx", pos(controller.pendingTx().target()).toShortString());
    o.addProperty("x", area.x());
    o.addProperty("y", area.y());
    o.addProperty("z", area.z());
    o.addProperty("width", area.width());
    o.addProperty("depth", area.depth());
    last = o;
    Store.data.checkpoints.put("platform_build", o.deepCopy());
    Store.save();
  }

  private void halt(String code, String reason) {
    if (finished) return;
    finished = true;
    terminalPublished = true;
    var p = mc().player;
    String diag =
        p == null
            ? ""
            : "；diag={"
                + controller.diagnosticSummary(p.getX(), p.getY(), p.getZ(), p.getDeltaMovement().x, p.getDeltaMovement().z)
                + "}";
    publish("stopped", reason);
    finish(
        (controller.placed() > 0 ? "部分完成：" : "失败：")
            + "["
            + code
            + "] "
            + reason
            + "；已核实放置"
            + controller.placed()
            + "格；不重放未确认点击"
            + diag
            + "。");
  }

  public void interruptedBy(String reason) {
    halt("BUILD_INTERRUPTED", reason);
  }

  private void stillKeepSneak() {
    PlayerControls.motionState(false, false, false, false);
    sneakHold.holdReady("PlatformJob");
  }

  private void moveToward(double tx, double tz) {
    var p = mc().player;
    double dx = tx - p.getX(), dz = tz - p.getZ();
    p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
    p.setXRot(35);
    PlayerControls.motionState(true, false, false, false);
  }

  public void guardEdge() {
    var p = mc().player;
    if (p == null || mc().level == null || !started || finished) return;
    if (mc().screen != null || !authorizedNow()) return;
    double drag = PlatformPlan.groundDrag(currentBlockFriction());
    var act =
        controller.preGuard(
            new PlatformControlStep.PreSnapshot(
                true,
                true,
                p.getX(),
                p.getZ(),
                p.getDeltaMovement().x,
                p.getDeltaMovement().z,
                p.getBbWidth() * 0.5,
                drag,
                controller.activeRefSurfaceY() > -1e9 ? controller.activeRefSurfaceY() : targetSurfaceY,
                controller.activeTransition(),
                this::confirmedSolidCell,
                this::cellSurfaceY));
    if (act != PlatformControlStep.PreAction.NONE) {
      PlayerControls.motionState(false, false, false, false);
    }
  }

  private void choose() {
    PlayerControls.motionState(false, false, false, false);
    var p = mc().player;
    var start = new PlatformPlan.Cell(p.getBlockX(), p.getBlockZ());
    if (!walkable(start)) {
      halt("BUILD_FOOTING", "脚下不是可通行完整方块或半砖，请先回到平台中心");
      return;
    }
    for (var c : cells) {
      if (!mc().level.hasChunkAt(pos(c))) {
        halt("UNLOADED_TARGET", "施工区域有未加载方块");
        return;
      }
    }
    var tree = PlatformPlan.walkTree(start, this::walkable, 4096);
    var crouchDims = p.getDimensions(Pose.CROUCHING);
    double crouchEyeH = p.getEyeHeight(Pose.CROUCHING);
    VoxelShape targetShape = plannedTargetShape();
    record Chosen(
        PlatformControlStep.CandidateKey key,
        PlatformPlan.Stance stance,
        boolean pureOutward,
        BlockHitResult hit) {}
    Map<String, Chosen> picked = new HashMap<>();

    var placement =
        PlatformPlan.nextPlacement(
            layout,
            tree,
            this::walkable,
            c -> {
              var at = pos(c);
              return mc().level.getBlockState(at).isAir() && mc().level.getFluidState(at).isEmpty();
            },
            (c, neighbor) -> {
              double sy = cellSurfaceY(neighbor);
              var stances = PlatformPlan.candidateStances(c, neighbor);
              for (int idx = 0; idx < stances.size(); idx++) {
                var st = stances.get(idx);
                double area =
                    PlatformPlan.evaluateFootprint(
                            st.x(), st.z(), crouchDims.width * 0.5, sy, null, this::confirmedSolidCell, this::cellSurfaceY)
                        .samePlaneArea();
                if (area < PlatformControlStep.MIN_PUSH_AREA) continue;
                if (!clearAt(st.x(), sy, st.z(), crouchDims)) continue;
                AABB body = bodyAt(st.x(), sy, st.z(), crouchDims);
                Vec3 eye = new Vec3(st.x(), sy + crouchEyeH, st.z());
                BlockHitResult hit = placementHitFor(c, neighbor, eye, body, targetShape);
                if (hit == null || !validPlacementResult(pos(c), hit)) continue;
                boolean pureOut = isPureOutwardFace(c, neighbor, hit);
                int uvBucket = (int) Math.round((hit.getLocation().y - hit.getBlockPos().getY()) * 8.0);
                var key =
                    new PlatformControlStep.CandidateKey(
                        c,
                        neighbor,
                        idx,
                        hit.getBlockPos().getX(),
                        hit.getBlockPos().getY(),
                        hit.getBlockPos().getZ(),
                        hit.getDirection().getName(),
                        uvBucket);
                if (controller.rejectedCandidates().contains(key)) continue;
                picked.put(c.x() + "," + c.z() + "->" + neighbor.x() + "," + neighbor.z(), new Chosen(key, st, pureOut, hit));
                return true;
              }
              return false;
            },
            (c, neighbor) -> {
              var ch = picked.get(c.x() + "," + c.z() + "->" + neighbor.x() + "," + neighbor.z());
              double sx = ch != null ? ch.stance().x() : neighbor.x() + 0.5;
              double sz = ch != null ? ch.stance().z() : neighbor.z() + 0.5;
              double dx = sx - p.getX(), dy = cellSurfaceY(neighbor) - p.getY(), dz = sz - p.getZ();
              return (dx * dx + dy * dy + dz * dz) * 0.1 + (ch != null && ch.stance().edgeLean() ? 2.0 : 0.0);
            });

    if (placement.isEmpty()) {
      if (!controller.rejectedCandidates().isEmpty() && controller.placed() > lastSkipResetPlaced) {
        lastSkipResetPlaced = controller.placed();
        controller.clearRejectedCandidates();
        return;
      }
      int missing = survey(area).get("missing_air_cells").getAsInt();
      if (missing > 0) {
        halt("BUILD_FRONTIER", "剩余" + missing + "个空位没有安全可达支撑面");
        return;
      }
      finished = true;
      terminalPublished = true;
      publish("complete", "空气位已铺完，现有方块保持不变");
      finish("成功：施工范围空气位已铺完；本次服务器方块与材料核实" + controller.placed() + "格，保留原有占用。");
      return;
    }

    var pl = placement.get();
    var ch = picked.get(pl.target().x() + "," + pl.target().z() + "->" + pl.anchor().x() + "," + pl.anchor().z());
    if (ch == null) return;
    lockedHit = ch.hit();
    lockedClickPos = ch.hit().getBlockPos().immutable();
    lockedFace = ch.hit().getDirection();
    aim = new AimGate();
    List<PlatformPlan.Cell> walk = new ArrayList<>(tree.path(pl.anchor()));
    if (!walk.isEmpty() && walk.get(0).equals(start)) walk.remove(0);
    controller.beginCandidate(
        ch.key(),
        ch.stance().x(),
        ch.stance().z(),
        ch.stance().edgeLean(),
        ch.pureOutward(),
        cellSurfaceY(pl.anchor()),
        walk);
  }

  private BlockHitResult liveRayMatchesLocked() {
    var p = mc().player;
    var target = controller.activeTarget();
    var anchor = controller.activeAnchor();
    if (target == null || anchor == null) return null;
    Vec3 eye = p.getEyePosition();
    AABB body = p.getBoundingBox();
    VoxelShape shape = plannedTargetShape();
    BlockHitResult hit = placementHitFor(target, anchor, eye, body, shape);
    if (hit == null || !validPlacementResult(pos(target), hit)) return null;
    if (lockedClickPos != null && !hit.getBlockPos().equals(lockedClickPos)) {
      lockedHit = hit;
      lockedClickPos = hit.getBlockPos().immutable();
      lockedFace = hit.getDirection();
      aim.reset();
    }
    return hit;
  }

  private boolean liveLookRayHitsLocked(BlockHitResult expected) {
    if (expected == null) return false;
    var p = mc().player;
    Vec3 eye = p.getEyePosition();
    Vec3 look = p.getLookAngle();
    double range = NeoItemCompat.blockReach();
    var hit =
        mc().level.clip(
            new ClipContext(
                eye,
                eye.add(look.scale(range)),
                ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE,
                p));
    return hit.getType() == HitResult.Type.BLOCK
        && hit.getBlockPos().equals(expected.getBlockPos())
        && hit.getDirection() == expected.getDirection();
  }

  @Override
  void tick() {
    if (finished) return;
    var p = mc().player;
    if (p == null || mc().level == null || mc().gameMode == null) {
      halt("WRONG_CONTEXT", "世界未就绪");
      return;
    }
    if (++ticks > 72000) {
      halt("BUILD_TIMEOUT", "单批施工超过一小时");
      return;
    }
    if (!started) {
      PlayerControls.release();
      generation = PlayerControls.generation;
      started = true;
      controller.markLastSafe(new PlatformPlan.Cell(p.getBlockX(), p.getBlockZ()));
      if (survey(area).get("unloaded").getAsInt() > 0) {
        halt("UNLOADED_TARGET", "施工区域未完全加载");
        return;
      }
      publish("running", "预检完成，准备材料和安全落脚点");
    }

    var curState = controller.state();
    Actions.status =
        "平台施工 · 已核实"
            + controller.placed()
            + "格 · "
            + switch (curState) {
              case SAFE_RETREAT -> "潜行安全回退";
              case WAIT_RECEIPT -> "等待服务器放置核验";
              case AIM -> "锁定支撑面瞄准";
              case BRAKE -> "潜行制动稳定";
              case POSITION, WALK_ROUTE -> "潜行安全推进";
              default -> "准备下一格";
            };

    boolean fatal = false;
    String fatalCode = "", fatalReason = "";
    if (curState != PlatformControlStep.State.PREPARE
        && curState != PlatformControlStep.State.CHOOSE
        && curState != PlatformControlStep.State.WAIT_RECEIPT
        && generation != PlayerControls.generation) {
      fatal = true;
      fatalCode = "BUILD_INTERRUPTED";
      fatalReason = "控制输入已被其他操作释放";
    } else if (prepare == null
        && curState != PlatformControlStep.State.WAIT_RECEIPT
        && (mc().screen != null || p.containerMenu != p.inventoryMenu)) {
      fatal = true;
      fatalCode = "SCREEN_BLOCKING";
      fatalReason = "施工时界面发生变化";
    } else if (prepare != null) {
      int r = prepare.tick();
      if (r < 0) {
        halt("BUILD_MATERIAL", prepare.error);
        return;
      }
      if (r == 0) return;
      p.getInventory().selected = prepare.readySlot;
      prepare = null;
      generation = PlayerControls.generation;
    }

    // Only poll sneak overlay while actively needing sneak (or during WAIT_RECEIPT).
    boolean sneakReady = false;
    boolean sneakFailed = false;
    if (curState != PlatformControlStep.State.PREPARE && curState != PlatformControlStep.State.CHOOSE) {
      sneakReady = sneakHold.holdReady("PlatformJob");
      sneakFailed = sneakHold.failed();
    }

    // Compute live hit and margin only when targeting an active cell.
    BlockHitResult liveHit = null;
    double signedDist = -1.0;
    boolean targetOccupied = false;
    boolean anchorWalkable = true;
    boolean aimConverged = false;
    boolean canDispatch = false;
    if (controller.activeTarget() != null && controller.activeAnchor() != null) {
      BlockPos tgt = pos(controller.activeTarget());
      targetOccupied =
          controller.pendingTx() == null
              && (!mc().level.hasChunkAt(tgt) || !mc().level.getBlockState(tgt).isAir());
      anchorWalkable = walkable(controller.activeAnchor());
      if (curState == PlatformControlStep.State.POSITION
          || curState == PlatformControlStep.State.BRAKE
          || curState == PlatformControlStep.State.AIM) {
        liveHit = liveRayMatchesLocked();
        if (liveHit != null) {
          signedDist = signedOutwardDistance(p.getEyePosition(), liveHit);
          if (curState == PlatformControlStep.State.AIM) {
            aimConverged = aim.ready(liveHit.getLocation());
            canDispatch =
                aimConverged
                    && liveLookRayHitsLocked(liveHit)
                    && validPlacementResult(tgt, liveHit)
                    && sneakReady;
          }
        }
      }
    }

    // Build transaction evidence when a PendingTx is active.
    PlatformControlStep.TxEvidence txEv = null;
    var ptx = controller.pendingTx();
    if (ptx != null) {
      BlockPos tgt = pos(ptx.target());
      BlockState server = PlayerEvidence.block(tgt);
      boolean clientMatch =
          mc().level.hasChunkAt(tgt)
              && mc().level.getBlockState(tgt).is(block)
              && (!isSlab || mc().level.getBlockState(tgt).getValue(SlabBlock.TYPE) == targetSlabType);
      boolean serverMatch =
          server != null
              && server.is(block)
              && server.equals(mc().level.getBlockState(tgt))
              && (!isSlab || server.getValue(SlabBlock.TYPE) == targetSlabType);
      boolean freshInv = PlayerEvidence.revision > ptx.evidenceRevBefore();
      txEv =
          new PlatformControlStep.TxEvidence(
              serverMatch,
              clientMatch,
              freshInv,
              PlayerEvidence.total(PlayerEvidence.actual(ptx.fingerprint())),
              PlayerEvidence.total(PlayerEvidence.confirmed(ptx.fingerprint())));
    }

    int hotSlot = -1;
    for (int i = 0; i < 9; i++) {
      if (material(p.getInventory().getItem(i))) {
        hotSlot = i;
        break;
      }
    }
    if (curState == PlatformControlStep.State.PREPARE && hotSlot >= 0) {
      p.getInventory().selected = hotSlot;
      fingerprint = WorldSense.fingerprint(p.getMainHandItem());
    }

    boolean stepDownValid = false;
    var trans = controller.activeTransition();
    if (trans != null && trans.kind() == PlatformPlan.StepKind.STEP_DOWN_HALF) {
      stepDownValid =
          PlatformPlan.inStepDownCorridor(p.getX(), p.getZ(), trans)
              && p.getY() >= Math.min(trans.fromY(), trans.toY()) - 0.1
              && p.getY() <= Math.max(trans.fromY(), trans.toY()) + 0.15
              && confirmedSolidCell(trans.to());
    }

    boolean missingAirLeft =
        curState == PlatformControlStep.State.PREPARE
            ? survey(area).get("missing_air_cells").getAsInt() > 0
            : true;

    double refY =
        controller.activeRefSurfaceY() > -1e9
            ? controller.activeRefSurfaceY()
            : targetSurfaceY;
    var snap =
        new PlatformControlStep.WorldSnapshot(
            ticks,
            authorizedNow(),
            fatal,
            fatalCode,
            fatalReason,
            p.getAbilities().flying,
            p.isInWater() || p.isInLava(),
            p.onGround(),
            p.isCrouching(),
            p.isShiftKeyDown(),
            sneakReady,
            sneakFailed,
            p.getX(),
            p.getY(),
            p.getZ(),
            p.getDeltaMovement().x,
            p.getDeltaMovement().z,
            p.getBbWidth() * 0.5,
            refY,
            currentBlockFriction(),
            p.getAttributeValue(Attributes.MOVEMENT_SPEED),
            currentSneakScale(),
            liveHit != null,
            signedDist,
            aimConverged,
            targetOccupied,
            anchorWalkable,
            canDispatch,
            stepDownValid,
            trans,
            this::confirmedSolidCell,
            this::cellSurfaceY,
            txEv,
            missingAirLeft,
            hotSlot >= 0,
            materialCount() > 0,
            creative);

    var cmd = controller.stepPost(snap);
    switch (cmd.kind()) {
      case NONE, STILL_KEEP_SNEAK -> {
        if (cmd.keepSneak()) stillKeepSneak();
        else PlayerControls.motionState(false, false, false, false);
      }
      case MOVE_TOWARD -> moveToward(cmd.moveX(), cmd.moveZ());
      case AIM_AND_CHECK -> stillKeepSneak();
      case NEED_CHOOSE -> choose();
      case NEED_PREPARE -> stillKeepSneak();
      case DISPATCH_PLACE -> {
        BlockHitResult hit = liveHit != null ? liveHit : lockedHit;
        var tgtCell = controller.activeTarget();
        if (tgtCell == null || hit == null || !validPlacementResult(pos(tgtCell), hit)) {
          controller.rejectActiveCandidate("dispatch_recheck_failed");
          return;
        }
        BlockPos tgt = pos(tgtCell);
        int beforeCount = PlayerEvidence.total(PlayerEvidence.actual(fingerprint));
        long revBefore = PlayerEvidence.revision;
        PlayerEvidence.forget(tgt);
        var tx =
            new PlatformControlStep.PendingTx(
                scope,
                tgtCell,
                BuiltInRegistries.BLOCK.getKey(block).toString(),
                isSlab ? targetSlabType.name() : "",
                p.getInventory().selected,
                fingerprint,
                beforeCount,
                creative,
                revBefore,
                ticks);
        // Bind PendingTx BEFORE calling useItemOn so even an exception cannot cause a replay.
        controller.setPendingTx(tx);
        stillKeepSneak();
        mc().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
        p.swing(InteractionHand.MAIN_HAND);
      }
      case TX_SETTLED_WAIT_DELAY -> {
        var stx = cmd.settledTx();
        if (stx != null) {
          BlockPos tgt = pos(stx.target());
          BlockState server = PlayerEvidence.block(tgt);
          if (server != null) {
            WorldSense.record(tgt, server);
            RollbackJob.recordPlace(tgt, null, server, "PlatformJob");
          }
          if (controller.placed() % 16 == 0) publish("running", "最近16格已核实");
        }
        stillKeepSneak();
      }
      case RELEASE_AND_REFILL -> {
        PlayerControls.motionState(false, false, false, false);
        sneakHold.release();
        prepare = InventoryMove.ensure(this::material);
      }
      case RELEASE_AND_COMPLETE -> {
        PlayerControls.motionState(false, false, false, false);
        sneakHold.release();
        finished = true;
        terminalPublished = true;
        publish("complete", "空气位已铺完");
        finish("成功：平台补空位施工结束；本次已核实" + controller.placed() + "格，原有方块未拆改。");
      }
      case HALT -> halt(cmd.code(), cmd.reason());
    }
  }

  @Override
  void stop() {
    PlayerControls.release();
    sneakHold.release();
    if (mc().player != null) mc().player.getInventory().selected = oldSlot;
    if (!finished && started && !terminalPublished) {
      try {
        publish("interrupted", "人工停止或执行中断；不自动续做");
      } catch (RuntimeException ignored) {
      }
    }
    if (prepare != null) prepare.stop();
    super.stop();
  }

  @Override
  String interrupted() {
    return "平台施工已停止；已核实" + controller.placed() + "格。再次施工须重新观察，不重放点击。";
  }
}
