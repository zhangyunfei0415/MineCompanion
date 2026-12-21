package dev.mibao.companion;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Small loaded-water search. Shore candidates use the same support geometry as navigation. */
final class FishingSite {
  private static final int[][] SHORE_OFFSETS = {
    {3, 0}, {-3, 0}, {0, 3}, {0, -3}, {3, 3}, {3, -3}, {-3, 3}, {-3, -3}
  };
  private final BlockPos origin = Minecraft.getInstance().player.blockPosition();
  private final boolean allowVoid;
  private int cursor;
  private double score = Double.MAX_VALUE;
  BlockPos shore;
  Vec3 water;
  boolean voidSpot;

  FishingSite() {
    this(false);
  }

  FishingSite(boolean allowVoid) {
    this.allowVoid = allowVoid;
  }

  boolean advance() {
    var mc = Minecraft.getInstance();
    long started = System.nanoTime();
    for (int budget = 0; cursor < 17 * 17 * 7 && budget < 128; budget++) {
      if (budget > 0 && System.nanoTime() - started > 1_000_000) break;
      int i = cursor++;
      var pos = origin.offset(i % 17 - 8, i / (17 * 17) - 3, i / 17 % 17 - 8);
      if (!mc.level.hasChunkAt(pos) || !mc.level.hasChunkAt(pos.above())) continue;
      boolean waterSpot =
          mc.level.getFluidState(pos).is(FluidTags.WATER)
              && mc.level.getFluidState(pos.above()).isEmpty()
              && mc.level
                  .getBlockState(pos.above())
                  .getCollisionShape(mc.level, pos.above())
                  .isEmpty();
      if (waterSpot) {
        Vec3 target = Vec3.atLowerCornerOf(pos).add(.5, .85, .5);
        consider(Navigator.standingCell(), mc.player.getEyePosition(), target, 0, false);
        for (int[] offset : SHORE_OFFSETS) {
          BlockPos stand = pos.offset(offset[0], 1, offset[1]);
          if (!mc.level.hasChunkAt(stand) || !Navigator.stand(stand)) continue;
          Vec3 foot = Navigator.foot(stand);
          consider(
              stand,
              foot.add(0, mc.player.getEyeHeight(), 0),
              target,
              foot.distanceToSqr(mc.player.position()) + 1,
              false);
        }
        continue;
      }
      if (!allowVoid) continue;
      boolean clearVoid =
          mc.level.getFluidState(pos).isEmpty()
              && mc.level.getFluidState(pos.above()).isEmpty()
              && mc.level
                  .getBlockState(pos.above())
                  .getCollisionShape(mc.level, pos.above())
                  .isEmpty()
              && VoidFishingCompat.columnClearToVoid(mc.level, pos);
      if (!clearVoid) continue;
      Vec3 target = Vec3.atLowerCornerOf(pos).add(.5, .2, .5);
      if (pos.getY() < origin.getY()) {
        consider(Navigator.standingCell(), mc.player.getEyePosition(), target, 100.0, true);
      }
      for (int[] offset : SHORE_OFFSETS) {
        BlockPos stand = pos.offset(offset[0], 1, offset[1]);
        if (pos.getY() >= stand.getY()) continue;
        if (!mc.level.hasChunkAt(stand) || !Navigator.stand(stand)) continue;
        Vec3 foot = Navigator.foot(stand);
        consider(
            stand,
            foot.add(0, mc.player.getEyeHeight(), 0),
            target,
            foot.distanceToSqr(mc.player.position()) + 101.0,
            true);
      }
    }
    return cursor >= 17 * 17 * 7;
  }

  private void consider(BlockPos stand, Vec3 eye, Vec3 target, double travel, boolean isVoid) {
    var mc = Minecraft.getInstance();
    if (!Navigator.stand(stand)) return;
    double distance = eye.distanceToSqr(target);
    double minDistSq = isVoid ? 4.0 : 9.0;
    if (distance < minDistSq || distance > 49 || travel >= score) return;
    if (isVoid && stand.getY() <= target.y) return;
    var ray =
        mc.level.clip(
            new ClipContext(
                eye, target, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
    if (ray.getType() != HitResult.Type.MISS) return;
    shore = stand;
    water = target;
    voidSpot = isVoid;
    score = travel;
  }

  static Vec3 findForwardVoidTarget(net.minecraft.client.player.LocalPlayer player) {
    var mc = Minecraft.getInstance();
    if (mc == null || mc.level == null || player == null) return null;
    Vec3 eye = player.getEyePosition();
    Vec3 look = player.getLookAngle();
    Vec3 horiz = new Vec3(look.x, 0, look.z);
    if (horiz.lengthSqr() < 1e-4) return null;
    horiz = horiz.normalize();
    int targetY = player.blockPosition().getY() - 1;
    for (double dist = 2.5; dist <= 6.5; dist += 1.0) {
      double tx = player.getX() + horiz.x * dist;
      double tz = player.getZ() + horiz.z * dist;
      BlockPos col = BlockPos.containing(tx, targetY, tz);
      if (!VoidFishingCompat.columnClearToVoid(mc.level, col)) continue;
      Vec3 target = new Vec3(tx, targetY + 0.2, tz);
      var ray =
          mc.level.clip(
              new ClipContext(
                  eye, target, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
      if (ray.getType() == HitResult.Type.MISS) return target;
    }
    return null;
  }
}
