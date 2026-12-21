package dev.mibao.companion;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.AABB;
import dev.mibao.companion.BlueprintPlanner.BuildStep;

/** Optional correction pass. The parent owns control, the durable intent and the final scan. */
final class BlueprintFinishingJob extends Actions.Job {
  private static final String WRENCH = "create:wrench", BUCKET = "minecraft:water_bucket";
  private final List<BuildStep> targets;
  private final Map<BlockPos, BuildStep> water = new LinkedHashMap<>();
  private final List<BuildStep> sources = new ArrayList<>();
  private final Set<BlockPos> pending = new LinkedHashSet<>();
  private final Map<BlockPos, List<String>> trials;
  private final boolean align, fill;
  private final Minecraft mc = Minecraft.getInstance();
  private Predicate<BlockPos> checkpoint = p -> false;
  private Consumer<BlockPos> settled = p -> {};
  private ItemOnBlockOperation operation;
  private BlockPos target;
  private BlockState before;
  private int index, turns, pours, settle = 8;
  private int verifyIndex, sourceIndex;
  private boolean inspecting, pouring;
  private long startedAt = System.nanoTime();

  BlueprintFinishingJob(List<BuildStep> targets, boolean align, boolean fill,
      Map<BlockPos, List<String>> trials, Consumer<String> done) {
    super(done);
    this.trials = trials;
    this.targets = targets;
    this.align = align;
    this.fill = fill;
  }

  void beforeDispatch(Predicate<BlockPos> guard) { checkpoint = Objects.requireNonNull(guard); }
  void onSettled(Consumer<BlockPos> listener) { settled = Objects.requireNonNull(listener); }
  int confirmedUses() { return turns + pours; }
  Set<BlockPos> unresolvedPositions() { return Set.copyOf(pending); }

  private static BlockPos position(BuildStep s) { return new BlockPos(s.wx(), s.wy(), s.wz()); }
  private boolean loaded(BlockPos p) {
    return world.hasChunkAt(p) && !world.isOutsideBuildHeight(p) && world.getWorldBorder().isWithinBounds(p);
  }

  private static String id(BlockState s) {
    return BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString();
  }

  private boolean current() {
    return mc.level == world && mc.player != null && epoch == Agent.epoch && Agent.enabled
        && !Agent.paused && !Cooperation.yielding() && !LocalDialogue.editing
        && !mc.player.isDeadOrDying() && !mc.player.isShiftKeyDown()
        && !mc.options.keyShift.isDown() && mc.gui.screen() == null && Companion.inputFocusPermitted();
  }

  @Override void tick() {
    if (++ticks > 6000 || System.nanoTime() - startedAt > 360_000_000_000L) {
      halt("FINISH_TIMEOUT");
      return;
    }
    if (operation != null) {
      int r = operation.tick();
      if (r == 0) return;
      BlockState state = loaded(target) ? world.getBlockState(target) : null;
      if (r < 0 || state == null || state.equals(before) || !state.equals(PlayerEvidence.block(target))) {
        halt(r < 0 ? Rules.clean(operation.error, 180) : "NO_SERVER_PROOF");
        return;
      }
      if (pouring) {
        if (!state.is(Blocks.WATER) || !state.getFluidState().isSource()) {
          halt("BUCKET_UNCONFIRMED");
          return;
        }
        pours++;
        sourceIndex++;
        settle = 30;
      } else {
        if (!state.is(before.getBlock())) {
          halt("PART_CHANGED");
          return;
        }
        turns++;
        settle = 8;
      }
      pending.remove(target);
      settled.accept(target);
      operation = null;
      return;
    }
    if (settle > 0) { settle--; return; }
    if (!inspecting) {
      Actions.status = "蓝图 · 校向核对 " + index + "/" + targets.size();
      for (int budget = 96; index < targets.size() && budget-- > 0; ) {
        BuildStep s = targets.get(index);
        BlockPos p = position(s);
        if (!loaded(p)) { halt("UNLOADED"); return; }
        if (s.blockId().equals(BlueprintFinishPolicy.WATER)) {
          water.put(p, s);
          if (BlueprintFinishPolicy.waterSource(s.targetState())) sources.add(s);
        } else if (align) {
          String key = BlueprintFinishPolicy.property(s.blockId(), s.targetState());
          var live = world.getBlockState(p);
          if (!key.isEmpty() && id(live).equals(s.blockId())) {
            var props = BlueprintBuildJob.extractProperties(live);
            if (!s.targetState().get(key).equals(props.get(key))) {
              var prior = trials.getOrDefault(p, List.of());
              if (!BlueprintFinishPolicy.canTurn(s.blockId(), key, props, s.targetState(),
                  Set.copyOf(prior), prior.size())) {
                halt("ROTATION_LIMIT_OR_UNSUPPORTED");
                return;
              }
              use(p, p, Direction.UP, WRENCH);
              return;
            }
          }
        }
        index++;
      }
      if (index < targets.size()) return;
      inspecting = true;
    }
    if (!fill || sources.isEmpty()) { complete(); return; }
    Actions.status = "蓝图 · 注水前检查围挡";
    for (int budget = 128; verifyIndex < targets.size() && budget-- > 0; ) {
      var step = targets.get(verifyIndex++);
      BlockPos p = position(step);
      if (!loaded(p)) { halt("UNLOADED"); return; }
      if (step.blockId().equals(BlueprintFinishPolicy.WATER)) continue;
      var state = world.getBlockState(p);
      if (!BlueprintPlanner.stateMatches(id(state), BlueprintBuildJob.extractProperties(state), step)) {
        halt("STRUCTURE_NOT_READY");
        return;
      }
    }
    if (verifyIndex < targets.size()) return;
    if (sourceIndex >= sources.size()) { complete(); return; }
    BlockPos p = position(sources.get(sourceIndex));
    if (!loaded(p)) { halt("UNLOADED"); return; }
    var state = world.getBlockState(p);
    if (state.is(Blocks.WATER) && state.getFluidState().isSource()) {
      sourceIndex++;
      return;
    }
    BlockPos support = safeWaterSupport(p);
    if (support == null) { halt("WATER_CONTAINMENT_UNKNOWN"); return; }
    Direction face = directionFromDelta(p.getX()-support.getX(), p.getY()-support.getY(), p.getZ()-support.getZ());
    if (face == null) { halt("WATER_SUPPORT_CHANGED"); return; }
    pouring = true;
    use(p, support, face, BUCKET);
  }

  private void use(BlockPos p, BlockPos support, Direction face, String item) {
    target = p;
    before = world.getBlockState(p);
    operation = new ItemOnBlockOperation(support, item, face.getName(), false, 4, null, null, "");
    if (pouring) operation.expectBucketDestination(p);
    operation.beforeDispatch(() -> {
      if (!current() || !loaded(p) || !before.equals(world.getBlockState(p))
          || !Actions.match(mc.player.getMainHandItem(), item)) return false;
      if (pouring && !support.equals(safeWaterSupport(p))) return false;
      if (!pouring) {
        var step = targets.get(index);
        var key = BlueprintFinishPolicy.property(step.blockId(), step.targetState());
        var prior = trials.computeIfAbsent(p, k -> new ArrayList<>());
        var props = BlueprintBuildJob.extractProperties(before);
        if (!BlueprintFinishPolicy.canTurn(step.blockId(), key, props, step.targetState(),
            Set.copyOf(prior), prior.size())) return false;
        prior.add(props.get(key));
        if (!checkpoint.test(p)) {
          prior.remove(prior.size() - 1);
          return false;
        }
      } else if (!checkpoint.test(p)) return false;
      pending.add(p);
      return true;
    });
  }

  // An open middle or a half-slab can let water escape. Require a second, dry containment
  // barrier in those cases. The player owns the basin; never build or remove one implicitly.
  private static Direction directionFromDelta(int dx, int dy, int dz) {
    if (dx == 1 && dy == 0 && dz == 0) return Direction.EAST;
    if (dx == -1 && dy == 0 && dz == 0) return Direction.WEST;
    if (dx == 0 && dy == 1 && dz == 0) return Direction.UP;
    if (dx == 0 && dy == -1 && dz == 0) return Direction.DOWN;
    if (dx == 0 && dy == 0 && dz == 1) return Direction.SOUTH;
    if (dx == 0 && dy == 0 && dz == -1) return Direction.NORTH;
    return null;
  }

  private BlockPos safeWaterSupport(BlockPos p) {
    if (Boolean.TRUE.equals(world.environmentAttributes().getDimensionValue(net.minecraft.world.attribute.EnvironmentAttributes.WATER_EVAPORATES))
        || mc.player.getBoundingBox().intersects(new AABB(p)))
      return null;
    int depth = 1;
    BlockPos bottom = p;
    while (water.containsKey(bottom.below())) {
      bottom = bottom.below();
      if (++depth > BlueprintFinishPolicy.MAX_WATER_DEPTH
          || !BlueprintFinishPolicy.falling(water.get(bottom).targetState())) return null;
    }
    for (int i = 0; i < depth; i++) {
      BlockPos cell = p.below(i);
      if (!loaded(cell) || !world.getBlockState(cell).isAir()
          || mc.player.getBoundingBox().intersects(new AABB(cell))) return null;
    }
    BlockPos floor = bottom.below();
    if (!loaded(floor) || !fullSupport(floor)) return null;
    int topClosed = 0, bottomClosed = 0, solidSides = 0;
    BlockPos support = null;
    for (var d : Direction.Plane.HORIZONTAL) {
      BlockPos side = p.relative(d), drain = bottom.relative(d);
      for (int y = 0; y < depth; y++) {
        BlockPos wall = side.below(y);
        if (!loaded(wall)) return null;
        if (fullSupport(wall)) solidSides++;
      }
      if (closed(side)) topClosed++;
      if (closed(drain)) bottomClosed++;
      if (support == null && fullSupport(side)) support = side;
    }
    if (support == null && depth == 1 && fullSupport(floor)) support = floor;
    boolean basin = solidSides != 4 * depth && outerBasin(p, depth);
    return BlueprintFinishPolicy.shellReady(depth, topClosed, bottomClosed, solidSides, basin,
        true, support != null, false)
        ? support : null;
  }

  private boolean outerBasin(BlockPos p, int depth) {
    for (int x = -2; x <= 2; x++) {
      for (int z = -2; z <= 2; z++) {
        BlockPos floor = p.offset(x, -depth, z);
        if (!loaded(floor) || !fullSupport(floor)) return false;
        boolean perimeter = Math.abs(x) == 2 || Math.abs(z) == 2;
        for (int y = 0; y < depth; y++) {
          BlockPos cell = p.offset(x, -y, z);
          if (!loaded(cell)) return false;
          var state = world.getBlockState(cell);
          if (fullSupport(cell)) continue;
          if (perimeter) return false;
          if (!state.getFluidState().isEmpty()) {
            var planned = water.get(cell);
            if (planned != null && state.is(Blocks.WATER)
                && BlueprintPlanner.stateMatches(id(state),
                    BlueprintBuildJob.extractProperties(state), planned)) continue;
            return false;
          }
          if (!state.isAir() && !closed(cell) && !id(state).equals("create:water_wheel")) return false;
        }
      }
    }
    return true;
  }

  private boolean closed(BlockPos pos) {
    BlockState state = world.getBlockState(pos);
    if (!state.getFluidState().isEmpty()) return false;
    return fullSupport(pos)
        || state.getBlock() instanceof SlabBlock && state.getValue(SlabBlock.TYPE) == SlabType.BOTTOM;
  }

  private boolean fullSupport(BlockPos p) {
    var s = world.getBlockState(p);
    if (s.hasBlockEntity() || s.canBeReplaced() || !s.getFluidState().isEmpty()
        || !s.isCollisionShapeFullBlock(world, p)) return false;
    return !s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED)
        || s.getBlock() instanceof SlabBlock && s.getValue(SlabBlock.TYPE) == SlabType.DOUBLE;
  }

  private void complete() {
    finish("校向操作已核实 " + turns + " 次，水源操作已核实 " + pours + " 次，等待整图终检。");
  }

  private void halt(String reason) {
    finish("部分完成：[BLUEPRINT_FINISH_PENDING] " + reason + "，请复查对应方块及原操作。");
  }

  @Override void stop() {
    if (operation != null) operation.stop();
    super.stop();
  }
}
