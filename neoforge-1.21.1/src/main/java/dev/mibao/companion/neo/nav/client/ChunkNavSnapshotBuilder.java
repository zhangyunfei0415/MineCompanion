package dev.mibao.companion.neo.nav.client;

import dev.mibao.companion.MovementPolicy;
import dev.mibao.companion.NeoItemCompat;
import dev.mibao.companion.Store;
import dev.mibao.companion.neo.nav.core.ArrayNavSnapshot;
import dev.mibao.companion.neo.nav.core.CellKind;
import dev.mibao.companion.neo.nav.core.EdgeBlacklist;
import dev.mibao.companion.neo.nav.core.NavContext;
import dev.mibao.companion.neo.nav.core.NavGoal;
import dev.mibao.companion.neo.nav.core.NavPos;
import dev.mibao.companion.neo.nav.core.NavSnapshot;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.neoforge.common.NeoForgeMod;

/**
 * Client-thread adapter building immutable {@link ArrayNavSnapshot} windows, {@link NavContext},
 * and {@link NavGoal.InteractStand} goals from a live {@link ClientLevel}.
 *
 * <p>Reads only already-loaded chunks via {@link ClientLevel#hasChunk(int, int)} / {@link
 * ClientLevel#getChunkNow(int, int)} so zero chunk loading occurs on or off the render thread.
 */
public final class ChunkNavSnapshotBuilder {
  public static final int DEFAULT_CHUNK_RADIUS = 4;
  public static final int MAX_CHUNK_RADIUS = 6;
  public static final int DEFAULT_Y_DOWN_MARGIN = 48;
  public static final int DEFAULT_Y_UP_MARGIN = 64;
  private static final int MAX_STANDABLE_Q = 34;

  private ChunkNavSnapshotBuilder() {}

  public static int[] computeVerticalWindow(
      int startY, int goalY, int minBuildY, int maxBuildY, int downMargin, int upMargin) {
    int rawMin = Math.max(minBuildY, Math.min(startY, goalY) - Math.max(0, downMargin));
    int rawMax = Math.min(maxBuildY, Math.max(startY, goalY) + Math.max(0, upMargin));
    int winMinY = Math.max(minBuildY, rawMin & ~15);
    int winMaxY = Math.min(maxBuildY, rawMax | 15);
    if (winMaxY < winMinY) {
      winMaxY = winMinY;
    }
    return new int[] {winMinY, winMaxY};
  }

  public static ArrayNavSnapshot capture(ClientLevel level, BlockPos start, BlockPos goal) {
    return capture(level, start, goal, DEFAULT_CHUNK_RADIUS);
  }

  public static ArrayNavSnapshot capture(
      ClientLevel level, BlockPos start, BlockPos goal, int radiusChunks) {
    Objects.requireNonNull(level, "level");
    Objects.requireNonNull(start, "start");
    Objects.requireNonNull(goal, "goal");

    int minBuildY = level.getMinBuildHeight();
    int maxBuildY = level.getMaxBuildHeight() - 1;
    int[] yWin =
        computeVerticalWindow(
            start.getY(),
            goal.getY(),
            minBuildY,
            maxBuildY,
            DEFAULT_Y_DOWN_MARGIN,
            DEFAULT_Y_UP_MARGIN);
    int winMinY = yWin[0];
    int winMaxY = yWin[1];
    ArrayNavSnapshot.Builder builder = ArrayNavSnapshot.builder(winMinY, winMaxY);

    WorldBorder border = level.getWorldBorder();
    int bMinX = clampCoord((int) Math.ceil(border.getMinX()), NavPos.MIN_X, NavPos.MAX_X);
    int bMaxX = clampCoord((int) Math.floor(border.getMaxX()) - 1, bMinX, NavPos.MAX_X);
    int bMinZ = clampCoord((int) Math.ceil(border.getMinZ()), NavPos.MIN_Z, NavPos.MAX_Z);
    int bMaxZ = clampCoord((int) Math.floor(border.getMaxZ()) - 1, bMinZ, NavPos.MAX_Z);
    builder.worldBorder(bMinX, bMaxX, bMinZ, bMaxZ);

    int r = Math.max(1, Math.min(MAX_CHUNK_RADIUS, radiusChunks));
    int maxSpan = Math.min(MAX_CHUNK_RADIUS, r + 1);
    int scx = start.getX() >> 4;
    int scz = start.getZ() >> 4;
    int gcx = goal.getX() >> 4;
    int gcz = goal.getZ() >> 4;

    int minCx = Math.max(scx - maxSpan, Math.min(scx - r, gcx));
    int maxCx = Math.min(scx + maxSpan, Math.max(scx + r, gcx));
    int minCz = Math.max(scz - maxSpan, Math.min(scz - r, gcz));
    int maxCz = Math.min(scz + maxSpan, Math.max(scz + r, gcz));

    BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
    for (int cx = minCx; cx <= maxCx; cx++) {
      for (int cz = minCz; cz <= maxCz; cz++) {
        if (!level.hasChunk(cx, cz)) {
          continue;
        }
        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
        if (chunk == null) {
          continue;
        }
        builder.markLoadedChunk(cx, cz);
        if (chunk.isEmpty()) {
          continue;
        }

        LevelChunkSection[] sections = chunk.getSections();
        int baseX = cx << 4;
        int baseZ = cz << 4;
        for (int secIdx = 0; secIdx < sections.length; secIdx++) {
          LevelChunkSection section = sections[secIdx];
          if (section == null || section.hasOnlyAir()) {
            continue;
          }
          int secY = level.getSectionYFromSectionIndex(secIdx) << 4;
          if (secY + 15 < winMinY || secY > winMaxY) {
            continue;
          }
          int y0 = Math.max(0, winMinY - secY);
          int y1 = Math.min(15, winMaxY - secY);
          for (int ly = y0; ly <= y1; ly++) {
            int wy = secY + ly;
            for (int lz = 0; lz < 16; lz++) {
              int wz = baseZ + lz;
              for (int lx = 0; lx < 16; lx++) {
                BlockState state = section.getBlockState(lx, ly, lz);
                if (state.isAir()) {
                  continue;
                }
                int wx = baseX + lx;
                pos.set(wx, wy, wz);
                short encoded = encodeBlock(level, pos, state);
                if (encoded != NavSnapshot.DEFAULT_AIR_CELL) {
                  builder.setCell(wx, wy, wz, encoded);
                }
              }
            }
          }
        }
      }
    }

    return builder.build();
  }

  public static short encodeBlock(BlockGetter level, BlockPos pos, BlockState state) {
    if (state == null || state.isAir()) {
      return NavSnapshot.DEFAULT_AIR_CELL;
    }

    if (state.is(Blocks.NETHER_PORTAL)
        || state.is(Blocks.END_PORTAL)
        || state.is(Blocks.END_GATEWAY)) {
      return NavSnapshot.encodeCell(
          CellKind.PORTAL_AVOID, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_UNSAFE_BELOW);
    }

    FluidState fluid = state.getFluidState();
    if (fluid.is(FluidTags.LAVA) || isHotModdedFluid(fluid)) {
      return NavSnapshot.encodeCell(
          CellKind.LAVA, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_UNSAFE_BELOW);
    }

    if (isHazardBlock(state)) {
      return NavSnapshot.encodeCell(
          CellKind.HAZARD, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_UNSAFE_BELOW);
    }

    if (state.getBlock() instanceof DoorBlock) {
      boolean open =
          state.hasProperty(BlockStateProperties.OPEN) && state.getValue(BlockStateProperties.OPEN);
      if (open) {
        return NavSnapshot.encodeCell(
            CellKind.DOOR_WOOD_OPEN, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR);
      }
      CellKind kind =
          state.is(BlockTags.WOODEN_DOORS) ? CellKind.DOOR_WOOD_CLOSED : CellKind.DOOR_IRON_CLOSED;
      return NavSnapshot.encodeCell(kind, NavSnapshot.SURFACE_NONE, 0);
    }

    if (state.getBlock() instanceof FenceGateBlock) {
      boolean open =
          state.hasProperty(BlockStateProperties.OPEN) && state.getValue(BlockStateProperties.OPEN);
      return open
          ? NavSnapshot.encodeCell(
              CellKind.GATE_OPEN, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR)
          : NavSnapshot.encodeCell(CellKind.GATE_CLOSED, NavSnapshot.SURFACE_NONE, 0);
    }

    if (state.getBlock() instanceof TrapDoorBlock) {
      boolean open =
          state.hasProperty(BlockStateProperties.OPEN) && state.getValue(BlockStateProperties.OPEN);
      if (open) {
        return NavSnapshot.encodeCell(
            CellKind.TRAPDOOR_OPEN, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR);
      }
      VoxelShape shape = state.getCollisionShape(level, pos);
      int q = quantizeSurfaceTop(shape);
      int flags = hasStandableFootprint(shape, q) ? NavSnapshot.BIT_STANDABLE : 0;
      CellKind kind =
          state.is(BlockTags.WOODEN_TRAPDOORS)
              ? CellKind.TRAPDOOR_CLOSED
              : CellKind.SOLID_PARTIAL;
      return NavSnapshot.encodeCell(kind, q, flags);
    }

    if (state.getBlock() instanceof ScaffoldingBlock) {
      return NavSnapshot.encodeCell(
          CellKind.SCAFFOLDING,
          32,
          NavSnapshot.BIT_HEAD_CLEAR | NavSnapshot.BIT_CLIMB_SUPPORT | NavSnapshot.BIT_STANDABLE);
    }

    if (state.is(BlockTags.CLIMBABLE)) {
      return NavSnapshot.encodeCell(
          CellKind.CLIMBABLE,
          NavSnapshot.SURFACE_NONE,
          NavSnapshot.BIT_HEAD_CLEAR | NavSnapshot.BIT_CLIMB_SUPPORT);
    }

    boolean ironTrigger =
        state.is(BlockTags.BUTTONS)
            || state.is(Blocks.LEVER)
            || state.is(BlockTags.PRESSURE_PLATES);

    if (fluid.isEmpty() && !ironTrigger && state.isCollisionShapeFullBlock(level, pos)) {
      return NavSnapshot.encodeCell(CellKind.SOLID_FULL, 32, NavSnapshot.BIT_STANDABLE);
    }

    VoxelShape shape = state.getCollisionShape(level, pos);
    if (shape.isEmpty()) {
      if (fluid.is(FluidTags.WATER)) {
        CellKind waterKind = fluid.isSource() ? CellKind.WATER_STILL : CellKind.WATER_FLOWING;
        return NavSnapshot.encodeCell(
            waterKind, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR);
      }
      if (!fluid.isEmpty()) {
        return NavSnapshot.encodeCell(
            CellKind.WATER_FLOWING, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR);
      }
      return NavSnapshot.encodeCell(
          CellKind.AIR_PASSABLE,
          NavSnapshot.SURFACE_NONE,
          NavSnapshot.BIT_HEAD_CLEAR | (ironTrigger ? NavSnapshot.BIT_IRON_TRIGGER : 0));
    }

    if (Block.isShapeFullBlock(shape)) {
      return NavSnapshot.encodeCell(CellKind.SOLID_FULL, 32, NavSnapshot.BIT_STANDABLE);
    }

    double maxY = shape.max(Direction.Axis.Y);
    if (maxY <= 0.125 && !ironTrigger) {
      // Thin floor coverings (carpets, single snow layers, lily pads) remain walkable through the cell.
      return NavSnapshot.encodeCell(
          CellKind.AIR_PASSABLE, NavSnapshot.SURFACE_NONE, NavSnapshot.BIT_HEAD_CLEAR);
    }

    int q = quantizeSurfaceTop(shape);
    int flags = hasStandableFootprint(shape, q) ? NavSnapshot.BIT_STANDABLE : 0;
    if (ironTrigger) {
      flags |= NavSnapshot.BIT_IRON_TRIGGER;
    }
    return NavSnapshot.encodeCell(CellKind.SOLID_PARTIAL, q, flags);
  }

  public static NavContext captureContext(Minecraft mc, EdgeBlacklist blacklist) {
    if (blacklist != null && mc != null && mc.level != null) {
      blacklist.pruneExpired(mc.level.getGameTime());
    }
    if (mc == null || mc.player == null || mc.level == null) {
      return NavContext.safeDefault(-64, 319, 0.6f, false, true);
    }

    LocalPlayer player = mc.player;
    ClientLevel level = mc.level;
    int minY = level.getMinBuildHeight();
    int maxY = level.getMaxBuildHeight() - 1;

    float stepHeight = 0.6f;
    if (player.getAttributes().hasAttribute(Attributes.STEP_HEIGHT)) {
      stepHeight = (float) Math.max(0.0, player.getAttributeValue(Attributes.STEP_HEIGHT));
    }

    boolean canFly = hasFlightCapability(player);
    boolean canSprint =
        !player.isShiftKeyDown()
            && (canFly || player.getFoodData().getFoodLevel() > 6);

    int depthStrider = bootsEnchantLevel(player, Enchantments.DEPTH_STRIDER);
    int featherFalling = bootsEnchantLevel(player, Enchantments.FEATHER_FALLING);

    boolean allowParkour = true;
    boolean allowFullParkour = false;
    boolean allowDoorInteract = true;
    boolean allowClimb = true;
    boolean allowSwim = true;
    if (mc.gameDirectory != null && Store.config != null) {
      String pkMode = MovementPolicy.normalizeParkourMode(Store.config.parkourMode);
      allowParkour = !"OFF".equals(pkMode);
      allowFullParkour = "FULL".equals(pkMode);
      allowDoorInteract = Store.config.autoOpenDoors;
      allowClimb = Store.config.allowClimb;
      allowSwim = Store.config.wadeWater;
      canSprint = canSprint && Store.config.followSprint;
    }

    return new NavContext(
        minY,
        maxY,
        stepHeight,
        canFly,
        canSprint,
        allowParkour,
        allowFullParkour,
        allowDoorInteract,
        allowClimb,
        allowSwim,
        true,
        true,
        3,
        256,
        depthStrider,
        featherFalling,
        false,
        false);
  }

  public static NavGoal.InteractStand buildInteractStandGoal(Minecraft mc, BlockPos target) {
    Objects.requireNonNull(target, "target");
    if (mc == null || mc.level == null || mc.player == null) {
      return new NavGoal.InteractStand(target.getX(), target.getY(), target.getZ(), 4.5, List.of());
    }
    return buildInteractStandGoal(mc.level, mc.player, target, NeoItemCompat.blockReach());
  }

  public static NavGoal.InteractStand buildInteractStandGoal(
      ClientLevel level, LocalPlayer player, BlockPos target, double reach) {
    return buildInteractStandGoal(level, player, target, reach, false);
  }

  public static NavGoal.InteractStand buildInteractStandGoal(
      ClientLevel level,
      LocalPlayer player,
      BlockPos target,
      double reach,
      boolean allowHoverCandidates) {
    Objects.requireNonNull(target, "target");
    double effectiveReach = Math.max(0.5, reach);
    if (level == null || player == null) {
      return new NavGoal.InteractStand(
          target.getX(), target.getY(), target.getZ(), effectiveReach, List.of());
    }

    int r = Math.min(6, Math.max(1, (int) Math.ceil(effectiveReach)));
    int minY = Math.max(level.getMinBuildHeight() + 1, target.getY() - 3);
    int maxY = Math.min(level.getMaxBuildHeight() - 2, target.getY() + 3);
    double eyeHeight = player.getEyeHeight();
    List<NavGoal.InteractStand.StandCandidate> safeCandidates = new ArrayList<>();
    List<NavGoal.InteractStand.StandCandidate> hazardAdjCandidates = new ArrayList<>();

    for (int dx = -r; dx <= r; dx++) {
      for (int dz = -r; dz <= r; dz++) {
        for (int y = minY; y <= maxY; y++) {
          BlockPos cand = new BlockPos(target.getX() + dx, y, target.getZ() + dz);
          if (cand.equals(target)
              || !level.hasChunkAt(cand)
              || !level.hasChunkAt(cand.below())
              || !level.hasChunkAt(cand.above())
              || !level.getWorldBorder().isWithinBounds(cand)) {
            continue;
          }

          short belowEnc = encodeBlock(level, cand.below(), level.getBlockState(cand.below()));
          CellKind belowKind = NavSnapshot.decodeKind(belowEnc);
          if (belowKind.isHazardous()
              || belowKind.isFluid()
              || !NavSnapshot.hasFlag(belowEnc, NavSnapshot.BIT_STANDABLE)) {
            continue;
          }
          int q = NavSnapshot.decodeSurfaceTopQ(belowEnc);
          if (q != NavSnapshot.SURFACE_NONE && q > MAX_STANDABLE_Q) {
            continue;
          }

          short feetEnc = encodeBlock(level, cand, level.getBlockState(cand));
          short headEnc = encodeBlock(level, cand.above(), level.getBlockState(cand.above()));
          if (!isBodyClearCell(feetEnc) || !isBodyClearCell(headEnc)) {
            continue;
          }

          double surfaceTop = NavSnapshot.decodeSurfaceTop(belowEnc);
          double feetY = Double.isFinite(surfaceTop) ? (cand.getY() - 1.0 + surfaceTop) : cand.getY();
          Vec3 eye = new Vec3(cand.getX() + 0.5, feetY + eyeHeight, cand.getZ() + 0.5);
          BlockHitResult hit = clipTargetBlock(level, player, target, eye, effectiveReach);
          if (hit == null) {
            continue;
          }
          double eyeDist = eye.distanceTo(hit.getLocation());
          if (eyeDist <= effectiveReach) {
            var sc =
                new NavGoal.InteractStand.StandCandidate(
                    cand.getX(), cand.getY(), cand.getZ(), eyeDist);
            if (isHazardAdjacent(level, cand)) {
              hazardAdjCandidates.add(sc);
            } else {
              safeCandidates.add(sc);
            }
          }
        }
      }
    }

    List<NavGoal.InteractStand.StandCandidate> candidates =
        safeCandidates.isEmpty() ? new ArrayList<>(hazardAdjCandidates) : new ArrayList<>(safeCandidates);
    if (allowHoverCandidates && candidates.isEmpty()) {
      List<NavGoal.InteractStand.StandCandidate> hoverSafe = new ArrayList<>();
      List<NavGoal.InteractStand.StandCandidate> hoverHazardAdj = new ArrayList<>();
      for (int dx = -r; dx <= r; dx++) {
        for (int dz = -r; dz <= r; dz++) {
          for (int y = minY; y <= maxY; y++) {
            BlockPos cand = new BlockPos(target.getX() + dx, y, target.getZ() + dz);
            if (cand.equals(target)
                || !level.hasChunkAt(cand)
                || !level.hasChunkAt(cand.above())
                || !level.getWorldBorder().isWithinBounds(cand)) {
              continue;
            }
            if (cand.getY() - 1 >= level.getMinBuildHeight() && level.hasChunkAt(cand.below())) {
              CellKind belowKind =
                  NavSnapshot.decodeKind(
                      encodeBlock(level, cand.below(), level.getBlockState(cand.below())));
              if (belowKind.isHazardous()) {
                continue;
              }
            }
            short feetEnc = encodeBlock(level, cand, level.getBlockState(cand));
            short headEnc = encodeBlock(level, cand.above(), level.getBlockState(cand.above()));
            if (!isBodyClearCell(feetEnc) || !isBodyClearCell(headEnc)) {
              continue;
            }
            Vec3 eye = new Vec3(cand.getX() + 0.5, cand.getY() + eyeHeight, cand.getZ() + 0.5);
            BlockHitResult hit = clipTargetBlock(level, player, target, eye, effectiveReach);
            if (hit == null) {
              continue;
            }
            double eyeDist = eye.distanceTo(hit.getLocation());
            if (eyeDist <= effectiveReach) {
              var sc =
                  new NavGoal.InteractStand.StandCandidate(
                      cand.getX(), cand.getY(), cand.getZ(), eyeDist);
              if (isHazardAdjacent(level, cand)) {
                hoverHazardAdj.add(sc);
              } else {
                hoverSafe.add(sc);
              }
            }
          }
        }
      }
      candidates = hoverSafe.isEmpty() ? hoverHazardAdj : hoverSafe;
    }

    candidates.sort(Comparator.comparingDouble(NavGoal.InteractStand.StandCandidate::eyeDistance));
    return new NavGoal.InteractStand(
        target.getX(), target.getY(), target.getZ(), effectiveReach, candidates);
  }

  /**
   * Authoritative flight check matching NeoForge's server-side {@code player.mayFly()} contract.
   * Deliberately ignores bare {@code abilities.flying} and heuristic attribute-name substring
   * matches so removing flight gear or non-flight survival gear never over-grants flight.
   */
  public static boolean hasAuthoritativeFlight(
      boolean spectator,
      boolean creative,
      boolean abilitiesMayFly,
      boolean neoForgeMayFly,
      double creativeFlightAttr) {
    if (spectator) {
      return false;
    }
    return creative || abilitiesMayFly || neoForgeMayFly || creativeFlightAttr > 0.0;
  }

  public static boolean hasFlightCapability(Player player) {
    if (player == null) {
      return false;
    }
    var abilities = player.getAbilities();
    double creativeFlight =
        player.getAttributes().hasAttribute(NeoForgeMod.CREATIVE_FLIGHT)
            ? player.getAttributeValue(NeoForgeMod.CREATIVE_FLIGHT)
            : 0.0;
    return hasAuthoritativeFlight(
        player.isSpectator(),
        player.isCreative(),
        abilities.mayfly,
        player.mayFly(),
        creativeFlight);
  }

  private static boolean isHotModdedFluid(FluidState fluid) {
    if (fluid == null || fluid.isEmpty() || fluid.is(FluidTags.WATER)) {
      return false;
    }
    try {
      return fluid.getFluidType().getTemperature() >= 500;
    } catch (RuntimeException | LinkageError ignored) {
      return false;
    }
  }

  private static boolean isHazardAdjacent(ClientLevel level, BlockPos cand) {
    for (Direction dir : Direction.Plane.HORIZONTAL) {
      BlockPos side = cand.relative(dir);
      if (level.hasChunkAt(side)) {
        CellKind k = NavSnapshot.decodeKind(encodeBlock(level, side, level.getBlockState(side)));
        if (k.isHazardous()) {
          return true;
        }
      }
      BlockPos sideBelow = side.below();
      if (sideBelow.getY() >= level.getMinBuildHeight() && level.hasChunkAt(sideBelow)) {
        CellKind kb =
            NavSnapshot.decodeKind(encodeBlock(level, sideBelow, level.getBlockState(sideBelow)));
        if (kb.isHazardous()) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isHazardBlock(BlockState state) {
    if (state.getBlock() instanceof net.minecraft.world.level.block.CampfireBlock) {
      return !state.hasProperty(net.minecraft.world.level.block.CampfireBlock.LIT)
          || state.getValue(net.minecraft.world.level.block.CampfireBlock.LIT);
    }
    return state.is(BlockTags.FIRE)
        || state.is(Blocks.MAGMA_BLOCK)
        || state.is(Blocks.CACTUS)
        || state.is(Blocks.SWEET_BERRY_BUSH)
        || state.is(Blocks.POWDER_SNOW)
        || state.is(Blocks.WITHER_ROSE)
        || state.is(Blocks.POINTED_DRIPSTONE)
        || state.is(Blocks.COBWEB);
  }

  private static int quantizeSurfaceTop(VoxelShape shape) {
    if (shape == null || shape.isEmpty()) {
      return NavSnapshot.SURFACE_NONE;
    }
    double maxY = shape.max(Direction.Axis.Y);
    if (!Double.isFinite(maxY)) {
      return NavSnapshot.SURFACE_NONE;
    }
    return Math.max(0, Math.min(48, (int) Math.round(maxY * 32.0)));
  }

  private static boolean hasStandableFootprint(VoxelShape shape, int surfaceTopQ) {
    if (shape == null || shape.isEmpty() || surfaceTopQ > MAX_STANDABLE_Q) {
      return false;
    }
    for (AABB box : shape.toAabbs()) {
      if ((box.maxX - box.minX) >= 0.2
          && (box.maxZ - box.minZ) >= 0.2
          && box.maxY > 0.0
          && box.maxY <= 1.0625) {
        return true;
      }
    }
    return false;
  }

  private static boolean isBodyClearCell(short encoded) {
    CellKind kind = NavSnapshot.decodeKind(encoded);
    return !kind.isHazardous()
        && !kind.isSolid()
        && !kind.isClosedPassage()
        && NavSnapshot.hasFlag(encoded, NavSnapshot.BIT_HEAD_CLEAR);
  }

  private static BlockHitResult clipTargetBlock(
      ClientLevel level, LocalPlayer player, BlockPos target, Vec3 eye, double reach) {
    BlockState state = level.getBlockState(target);
    VoxelShape shape = state.getShape(level, target);
    Vec3 center =
        shape.isEmpty()
            ? Vec3.atCenterOf(target)
            : shape.bounds().getCenter().add(target.getX(), target.getY(), target.getZ());

    for (int i = 0; i < 7; i++) {
      Vec3 aim = center;
      if (i > 0) {
        Direction d = Direction.values()[i - 1];
        aim = center.add(d.getStepX() * 0.25, d.getStepY() * 0.25, d.getStepZ() * 0.25);
      }
      BlockHitResult hit =
          level.clip(
              new ClipContext(
                  eye, aim, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
      if (hit.getType() == HitResult.Type.BLOCK
          && hit.getBlockPos().equals(target)
          && eye.distanceTo(hit.getLocation()) <= reach - 0.05) {
        return hit;
      }
    }
    return null;
  }

  private static int bootsEnchantLevel(LocalPlayer player, ResourceKey<Enchantment> key) {
    var boots = player.getItemBySlot(EquipmentSlot.FEET);
    if (boots.isEmpty()) {
      return 0;
    }
    return NeoItemCompat.registryAccess()
        .lookup(Registries.ENCHANTMENT)
        .flatMap(reg -> reg.get(key))
        .map(holder -> EnchantmentHelper.getItemEnchantmentLevel(holder, boots))
        .orElse(0);
  }

  private static int clampCoord(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }
}
