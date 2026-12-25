package dev.mibao.companion;

import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

/** One real targeted use, no blind replay. Shared by direct tools and local farm jobs. */
public final class ItemOnBlockOperation {
  private final BlockPos target;
  private final String filter;
  private final boolean top;
  private final boolean sneak;
  private final boolean emptyHand;
  private final net.minecraft.core.Direction explicitFace;
  private final boolean explicitSubHit;
  private final FaceHitMath.UV targetUv;
  private final SneakHold sneakHold = new SneakHold();
  private boolean navigationStopped;
  private InteractionOutcome outcome;
  private final AimGate aim = new AimGate();
  private final Navigator nav = new Navigator();
  private InventoryMove prepare;
  private final InventorySession initial = new InventorySession(false),
      verify = new InventorySession(false);
  private final int oldSlot;
  private int phase, ticks, delay, beforeCount, velocitySettleTicks;
  private int terminal;
  private boolean sent, effect, targetEffect, adjacentPlaced, menu;
  private BooleanSupplier dispatchGuard = () -> true;
  private BlockPos expectedBucketDestination;
  private ItemStack before;
  private BlockState blockBefore, aboveBefore, placedBefore;
  private BlockPos placedPos;
  public String detail = "", error = "";
  private Item bucketResult;
  private int bucketResultBefore;
  private boolean glassBottleUse;
  private boolean moddedFluidUse;
  private boolean vanillaEmptyBucketOnBe;
  private int waterBucketsBefore, lavaBucketsBefore;
  private String fluidSigBefore = "", mainHandItemIdBefore = "", blockFluidBefore = "";
  boolean cauldronOnly;
  private int waterBottlesBefore;

  static boolean verifyVanillaBucket(
      boolean refill,
      boolean cauldronChanged,
      boolean worldFluidChanged,
      boolean blockEntityFluidChanged,
      boolean targetWasMatchingSource,
      boolean bagVerified,
      boolean hasExplicitDest) {
    if (!bagVerified) return false;
    if (hasExplicitDest) return worldFluidChanged;
    return cauldronChanged
        || worldFluidChanged
        || blockEntityFluidChanged
        || (refill && targetWasMatchingSource);
  }

  static boolean verifyModdedFluidUse(
      boolean handChanged,
      boolean worldBlockChanged,
      boolean blockEntityFluidChanged,
      boolean worldFluidChanged,
      boolean targetWasSource) {
    return handChanged
        && (worldBlockChanged || blockEntityFluidChanged || worldFluidChanged || targetWasSource);
  }

  private String captureBlockFluidSignature(BlockPos pos) {
    if (pos == null || mc().level == null || !mc().level.hasChunkAt(pos)) return "";
    StringBuilder sb = new StringBuilder();
    try {
      var beCap = mc().level.getBlockEntity(pos);
      var handler =
          beCap == null
              ? null
              : beCap
                  .getCapability(
                      net.minecraftforge.common.capabilities.ForgeCapabilities.FLUID_HANDLER, null)
                  .resolve()
                  .orElse(null);
      if (handler != null) {
        int tanks = Math.min(8, handler.getTanks());
        for (int t = 0; t < tanks; t++) {
          var fs = handler.getFluidInTank(t);
          String fid =
              fs.isEmpty()
                  ? "empty"
                  : net.minecraft.core.registries.BuiltInRegistries.FLUID
                      .getKey(fs.getFluid())
                      .toString();
          sb.append(t).append('=').append(fid).append(':').append(fs.getAmount()).append(';');
        }
      }
    } catch (RuntimeException | LinkageError ignored) {
    }
    var be = mc().level.getBlockEntity(pos);
    if (be != null) {
      sb.append("|nbt=")
          .append(
              GuiContext.extractNbtFluidsAndEnergy(NeoItemCompat.blockEntityTag(be).toString()));
    }
    return sb.toString();
  }

  private static boolean isEmptyBucket(ItemStack s) {
    if (s == null || s.isEmpty()) return false;
    if (s.is(Items.BUCKET)) return true;
    return s.getItem() instanceof BucketItem bi
        && bi.getFluid() == net.minecraft.world.level.material.Fluids.EMPTY;
  }

  private static boolean isVanillaBucket(ItemStack s) {
    return s != null && (s.is(Items.BUCKET) || s.is(Items.WATER_BUCKET) || s.is(Items.LAVA_BUCKET));
  }

  private static boolean isModdedFluidContainer(ItemStack s) {
    if (s == null || s.isEmpty() || isVanillaBucket(s)) return false;
    if (s.getItem() instanceof BucketItem) return true;
    try {
      return s.getCapability(
              net.minecraftforge.common.capabilities.ForgeCapabilities.FLUID_HANDLER_ITEM)
          .isPresent();
    } catch (RuntimeException | LinkageError ignored) {
      return false;
    }
  }

  private static String fluidItemSignature(ItemStack s) {
    if (s == null || s.isEmpty()) return "empty";
    String id =
        net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
    if (s.getItem() instanceof BucketItem bi) {
      String fluidId =
          net.minecraft.core.registries.BuiltInRegistries.FLUID.getKey(bi.getFluid()).toString();
      return id + "|bucket:" + fluidId;
    }
    try {
      var handler =
          s.getCapability(
                  net.minecraftforge.common.capabilities.ForgeCapabilities.FLUID_HANDLER_ITEM)
              .resolve()
              .orElse(null);
      if (handler != null) {
        var sb = new StringBuilder(id).append('|');
        int tanks = Math.min(4, handler.getTanks());
        for (int t = 0; t < tanks; t++) {
          var fs = handler.getFluidInTank(t);
          String fid =
              fs.isEmpty()
                  ? "empty"
                  : net.minecraft.core.registries.BuiltInRegistries.FLUID
                      .getKey(fs.getFluid())
                      .toString();
          sb.append(t).append('=').append(fid).append(':').append(fs.getAmount()).append(';');
        }
        return sb.toString();
      }
    } catch (RuntimeException | LinkageError ignored) {
    }
    return id;
  }

  private int waterBottleCount() {
    int n = 0;
    for (int i = 0; i < 41; i++) {
      var s = mc().player.getInventory().getItem(i);
      if (s.is(Items.POTION)
          && net.minecraft.world.item.alchemy.PotionUtils.getCustomEffects(s).isEmpty()
          && net.minecraft.world.item.alchemy.PotionUtils.getPotion(s)
              == net.minecraft.world.item.alchemy.Potions.WATER) {
        n += s.getCount();
      }
    }
    return n;
  }

  private int itemCount(Item item) {
    int n = 0;
    for (int i = 0; i < 41; i++) {
      var s = mc().player.getInventory().getItem(i);
      if (s.is(item)) n += s.getCount();
    }
    return n;
  }

  private long usedAt;
  private net.minecraft.world.phys.Vec3 usedPosition;
  private String machineBefore;
  private long machineRevision;
  private WorkstationEvidence.WorkstationSnapshot workstationBefore;

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public ItemOnBlockOperation(BlockPos target, String item, boolean top) {
    this(target, item, top, false);
  }

  public ItemOnBlockOperation(BlockPos target, String item, boolean top, boolean sneak) {
    this(target, item, top, sneak, 3);
  }

  public ItemOnBlockOperation(
      BlockPos target, String item, boolean top, boolean sneak, int stanceRadius) {
    this(target, item, top ? "top" : "any", sneak, stanceRadius, null, null, "");
  }

  public ItemOnBlockOperation(
      BlockPos target,
      String item,
      String face,
      boolean sneak,
      int stanceRadius,
      Double hitU,
      Double hitV,
      String subSlot) {
    this.target = target.immutable();
    this.filter = item == null ? "" : item;
    this.explicitSubHit = FaceHitMath.hasExplicitSubHit(hitU, hitV, subSlot);
    String f = face == null || face.isBlank() ? "any" : face.strip().toLowerCase(java.util.Locale.ROOT);
    if (subSlot != null
        && subSlot.strip().toLowerCase(java.util.Locale.ROOT).startsWith("edge_")
        && f.equals("any")) {
      throw new IllegalArgumentException("[INVALID_ARGUMENT] edge_* sub_slot 需要明确指定 face");
    }
    if (f.equals("any")) {
      this.top = false;
      this.explicitFace = null;
    } else if (f.equals("top") && !this.explicitSubHit) {
      this.top = true;
      this.explicitFace = null;
    } else {
      var parsed = net.minecraft.core.Direction.byName(f.equals("top") ? "up" : f);
      if (parsed == null)
        throw new IllegalArgumentException("[INVALID_ARGUMENT] face须为 any/top/up/down/north/south/east/west");
      this.top = false;
      this.explicitFace = parsed;
    }
    this.targetUv =
        this.explicitFace != null
            ? FaceHitMath.resolveUVForFace(this.explicitFace.getName(), hitU, hitV, subSlot)
            : FaceHitMath.resolveUV(hitU, hitV, subSlot);
    this.sneak = sneak;
    this.emptyHand = this.filter.isBlank() || this.filter.equals("empty_hand");
    oldSlot = mc().player.getInventory().selected;
    nav.exactStance(true).maxRadius(stanceRadius);
  }

  private static String quantityIdentity(ItemStack stack) {
    var copy = stack.copy();
    if (copy.isDamageableItem() && copy.hasTag()) copy.getTag().remove("Damage");
    return WorldSense.fingerprint(copy);
  }

  private int count() {
    if (before == null || before.isEmpty()) return 0;
    int n = 0;
    String fp = quantityIdentity(before);
    for (int i = 0; i < 41; i++) {
      var s = mc().player.getInventory().getItem(i);
      if (!s.isEmpty() && quantityIdentity(s).equals(fp)) n += s.getCount();
    }
    return n;
  }

  /** Installs the parent's last precondition check before the single item-use dispatch. */
  public ItemOnBlockOperation beforeDispatch(BooleanSupplier guard) {
    if (phase != 0) throw new IllegalStateException("item operation already started");
    dispatchGuard = Objects.requireNonNull(guard);
    return this;
  }

  /** Binds a vanilla filled bucket to the exact editable cell required by the parent. */
  public ItemOnBlockOperation expectBucketDestination(BlockPos destination) {
    if (phase != 0) throw new IllegalStateException("item operation already started");
    expectedBucketDestination = Objects.requireNonNull(destination).immutable();
    return this;
  }

  public int tick() {
    if (terminal != 0) return terminal;
    if (phase < 3 && (LocalDialogue.editing || !Companion.inputFocusPermitted()))
      return fail("[INPUT_BLOCKED] Interaction input not authorized");
    if (++ticks > 1400)
      return fail(
          "[ITEM_ON_BLOCK_TIMEOUT] 已停止；" + (sent ? "动作已发出，先重新观察，不可盲目重放；" + context() : "尚未使用物品"));
    if (!mc().level.hasChunkAt(target) || !mc().level.hasChunkAt(target.above()))
      return fail("[UNKNOWN_UNLOADED] 目标区块未加载");
    if (phase == 0) {
      if (mc().player.containerMenu != mc().player.inventoryMenu)
        return fail("[WRONG_CONTEXT] 请先关闭其他容器");
      if (prepare == null && !emptyHand) {
        for (int i = 0; i < 9; i++)
          if (Actions.match(mc().player.getInventory().getItem(i), filter)) {
            mc().player.getInventory().selected = i;
            phase = 1;
            return 0;
          }
      }
      if (prepare == null)
        prepare =
            emptyHand
                ? InventoryMove.emptyHand()
                : InventoryMove.ensure(s -> Actions.match(s, filter));
      int r = prepare.tick();
      if (r < 0) return fail(prepare.error);
      if (r == 0) return 0;
      mc().player.getInventory().selected = prepare.readySlot;
      prepare = null;
      phase = 1;
      return 0;
    }
    if (phase == 1) {
      int r = initial.tick();
      if (r < 0) return fail(initial.error);
      if (r == 0) return 0;
      initial.close();
      if (mc().screen != null) return fail("[WRONG_CONTEXT] 背包无法安全关闭");
      before = mc().player.getMainHandItem().copy();
      if (emptyHand ? !before.isEmpty() : !Actions.match(before, filter))
        return fail("[ITEM_CHANGED] 手持物品变化");
      boolean started =
          explicitFace != null
              ? nav.startForFace(target, explicitFace)
              : (top ? nav.startForPlanting(target) : nav.startForInteraction(target));
      if (!started) return fail(navFailure());
      phase = 2;
      return 0;
    }
    if (phase == 2) {
      int r = navigationStopped ? 1 : nav.tick();
      if (r < 0) return fail(navFailure());
      if (r == 0) return 0;
      if (!navigationStopped) {
        nav.stop();
        navigationStopped = true;
      }
      if (mc().player.getDeltaMovement().horizontalDistanceSqr() > 0.0004)
        return ++velocitySettleTicks < 12 ? 0 : fail("[STANCE_MOVING] 站位未稳定，未发送");
      if (sneak && !sneakHold.holdReady("ItemOnBlockOperation")) {
        return sneakHold.failed() ? fail("[SNEAK_UNAVAILABLE] Sneak overlay not confirmed; no interaction sent") : 0;
      }
      if (mc().screen != null || mc().player.containerMenu != mc().player.inventoryMenu)
        return fail("[MENU_CHANGED] 使用前菜单变化");
      if (mc().player.isSpectator() || !mc().level.getWorldBorder().isWithinBounds(target))
        return fail("[WRONG_CONTEXT] 当前模式或世界边界不允许目标交互");
      if (emptyHand
          ? !mc().player.getMainHandItem().isEmpty()
          : !WorldSense.fingerprint(before)
              .equals(WorldSense.fingerprint(mc().player.getMainHandItem())))
        return fail("[ITEM_CHANGED] 手持物品变化");
      BlockHitResult hit =
          explicitFace != null
              ? (explicitSubHit
                  ? Reach.faceAt(
                      target,
                      mc().player.getEyePosition(),
                      explicitFace,
                      targetUv.u(),
                      targetUv.v())
                  : Reach.faceFrom(target, mc().player.getEyePosition(), explicitFace))
              : (top ? Reach.top(target) : Reach.hit(target));
      if (hit == null)
        return fail("[NO_VISIBLE_FACE] 没有可见且在距离内的交互面" + Reach.blockedBy(target));
      boolean bucket = before.getItem() instanceof BucketItem;
      boolean vanillaBucket = isVanillaBucket(before);
      boolean moddedFluid = isModdedFluidContainer(before);
      var targetState = mc().level.getBlockState(target);
      if (cauldronOnly && (!before.is(Items.WATER_BUCKET) || sneak || mc().player.isShiftKeyDown()
          || !(targetState.is(Blocks.CAULDRON) || (targetState.is(Blocks.WATER_CAULDRON)
              && targetState.getValue(net.minecraft.world.level.block.LayeredCauldronBlock.LEVEL) < 3))))
        return fail("[CAULDRON_CHANGED] 指定炼药锅不可补水，未使用水桶");
      boolean fillFromSource = before.is(Items.GLASS_BOTTLE) && targetState.is(Blocks.WATER);
      if (fillFromSource) {
        var waterHit = Reach.bucketRay(hit.getLocation(), true);
        if (!targetState.getFluidState().isSource() || waterHit == null || !target.equals(waterHit.getBlockPos()))
          return fail("[BOTTLE_RAY_MISMATCH] 装瓶射线未命中指定水源");
        hit = waterHit;
      }
      if ((vanillaBucket || bucket) && !targetState.hasBlockEntity()) {
        var live = Reach.bucketRay(hit.getLocation(), isEmptyBucket(before));
        if (live == null || !live.getBlockPos().equals(target) || live.getDirection() != hit.getDirection())
          return fail("[BUCKET_RAY_MISMATCH] 原版桶视线未命中指定方块与面");
        hit = live;
      }
      if (expectedBucketDestination != null
          && (!(before.is(Items.WATER_BUCKET) || before.is(Items.LAVA_BUCKET))
              || !expectedBucketDestination.equals(Reach.filledBucketDestination(hit, before.is(Items.WATER_BUCKET)))
              || !mc().level.hasChunkAt(expectedBucketDestination)
              || !mc().level.getWorldBorder().isWithinBounds(expectedBucketDestination)))
        return fail("[BUCKET_DESTINATION_CHANGED] 桶的预计落水格不是授权目标，未发送");
      if (!aim.ready(hit.getLocation()))
        return aim.timedOut() ? fail("[AIM_TIMEOUT] 瞄准未收敛，未发送") : 0;
      placedPos = hit.getBlockPos().relative(hit.getDirection());
      blockBefore = mc().level.getBlockState(target);
      aboveBefore = mc().level.getBlockState(target.above());
      placedBefore = mc().level.hasChunkAt(placedPos) ? mc().level.getBlockState(placedPos) : aboveBefore;
      machineBefore = MachineObservation.state(target);
      machineRevision = MachineObservation.revision(target);
      workstationBefore = captureWorkstationSnapshot();
      if (before.is(Items.BUCKET)) {
        var fluid = mc().level.getFluidState(target);
        bucketResult =
            fluid.is(net.minecraft.tags.FluidTags.WATER)
                || blockBefore.is(Blocks.WATER_CAULDRON)
                ? Items.WATER_BUCKET
                : fluid.is(net.minecraft.tags.FluidTags.LAVA)
                        || blockBefore.is(Blocks.LAVA_CAULDRON)
                    ? Items.LAVA_BUCKET
                    : null;
      } else if (before.is(Items.WATER_BUCKET) || before.is(Items.LAVA_BUCKET))
        bucketResult = Items.BUCKET;
      if (bucketResult != null) bucketResultBefore = itemCount(bucketResult);
      blockFluidBefore = captureBlockFluidSignature(target);
      vanillaEmptyBucketOnBe =
          before.is(Items.BUCKET) && blockBefore.hasBlockEntity() && bucketResult == null;
      waterBucketsBefore = vanillaEmptyBucketOnBe ? itemCount(Items.WATER_BUCKET) : 0;
      lavaBucketsBefore = vanillaEmptyBucketOnBe ? itemCount(Items.LAVA_BUCKET) : 0;
      moddedFluidUse = moddedFluid;
      fluidSigBefore = moddedFluid ? fluidItemSignature(before) : "";
      mainHandItemIdBefore =
          net.minecraft.core.registries.BuiltInRegistries.ITEM
              .getKey(before.getItem())
              .toString();
      beforeCount = count();
      glassBottleUse =
          before.is(Items.GLASS_BOTTLE)
              && (blockBefore.is(Blocks.WATER_CAULDRON)
                  || blockBefore.getFluidState().is(net.minecraft.tags.FluidTags.WATER));
      waterBottlesBefore = glassBottleUse ? waterBottleCount() : 0;
      if (!dispatchGuard.getAsBoolean() || terminal != 0)
        return fail("[DISPATCH_GUARD] 使用前复核未通过，未发送");
      outcome = InteractionOutcome.begin(target, placedPos, target.above());
      if (explicitSubHit) outcome.recordHitPoint(targetUv.u(), targetUv.v());
      PlayerEvidence.begin();
      PlayerEvidence.forget(target);
      PlayerEvidence.forget(target.above());
      PlayerEvidence.forget(placedPos);
      Actions.look(hit.getLocation());
      mc().player.setYHeadRot(mc().player.getYRot());
      if (mc().player.connection != null) {
        mc().player.connection.send(
            new net.minecraft.network.protocol.game.ServerboundMovePlayerPacket.Rot(
                mc().player.getYRot(), mc().player.getXRot(), mc().player.onGround()));
      }
      MenuContext.expect(target);
      sent = true;
      usedAt = System.nanoTime();
      usedPosition = hit.getLocation();
      if (bucket || moddedFluidUse) {
        if (expectedBucketDestination == null) {
          var blockOutcome = mc().gameMode.useItemOn(mc().player, InteractionHand.MAIN_HAND, hit);
          if (bucket && !cauldronOnly && !blockOutcome.consumesAction()) {
            mc().gameMode.useItem(mc().player, InteractionHand.MAIN_HAND);
          }
        } else {
          mc().gameMode.useItem(mc().player, InteractionHand.MAIN_HAND);
        }
      } else if (fillFromSource) {
        mc().gameMode.useItem(mc().player, InteractionHand.MAIN_HAND);
      } else mc().gameMode.useItemOn(mc().player, InteractionHand.MAIN_HAND, hit);
      mc().player.swing(InteractionHand.MAIN_HAND);
      sneakHold.release();
      phase = 3;
      return 0;
    }
    if (phase == 3) {
      delay++;
      outcome.tick();
      boolean hitTargetNow =
          changed(target, blockBefore)
              || MachineObservation.changed(target, machineBefore, machineRevision);
      boolean adjNow =
          placedPos != null && !placedPos.equals(target) && changed(placedPos, placedBefore);
      targetEffect |= hitTargetNow;
      adjacentPlaced |= adjNow;
      effect |= hitTargetNow || changed(target.above(), aboveBefore) || adjNow;
      menu = mc().player.containerMenu != mc().player.inventoryMenu;
      if (menu) {
        if (bucketResult != null)
          return fail("[MENU_CHANGED] 用桶后菜单变化，未核实流体效果，不重放");
        if (!MenuContext.matches(target)) return fail("[MENU_CHANGED] 物品使用后出现来源不明的菜单");
        if (MenuContext.synchronizedNow())
          return success("menu_synchronized", Math.max(0, beforeCount - count()));
        if (delay > 100) return fail("[MENU_UNCONFIRMED] 已打开但同步未完成，不重放；" + context());
        return 0;
      }
      if (workstationBefore != null && !(before.getItem() instanceof BucketItem)
          && Store.config.workstationFastConfirm) {
        var afterSnap = captureWorkstationSnapshot();
        boolean hasFreshWs =
            afterSnap != null
                && (!Objects.equals(workstationBefore.storedFingerprint(), afterSnap.storedFingerprint())
                    || workstationBefore.storedCount() != afterSnap.storedCount()
                    || workstationBefore.nearbyDrops().size() != afterSnap.nearbyDrops().size());
        var wsVerdict = WorkstationEvidence.evaluate(workstationBefore, afterSnap, hasFreshWs);
        if (wsVerdict.earlyConfirmAllowed()) {
          if (wsVerdict.status() == WorkstationEvidence.Status.PROCESSED_DROP_UNCOLLECTED
              && !WorkstationEvidence.shouldFailUncollectedDrop(wsVerdict, delay)) {
            return 0;
          }
          PrepTelemetry.shared()
              .recordOp(
                  Agent.task,
                  "workstation_use",
                  Agent.task,
                  target.toShortString(),
                  "1",
                  "",
                  0L,
                  delay,
                  0,
                  1,
                  1,
                  0);
          if (wsVerdict.status() == WorkstationEvidence.Status.PROCESSED_DROP_UNCOLLECTED) {
            return fail("[DROP_UNCOLLECTED] " + wsVerdict.detail());
          }
          return success(
              "workstation_" + wsVerdict.status().name().toLowerCase(java.util.Locale.ROOT),
              Math.max(0, beforeCount - count()));
        }
      }
      // Wait for packet processing before a full inventory verification. A no-effect use is not
      // retried.
      if (delay < 8 || !effect && delay < 30) return 0;
      phase = 4;
    }
    outcome.tick();
    int r = verify.tick();
    if (r < 0) return fail("[USE_UNCONFIRMED] " + verify.error + "；不重复使用");
    if (r == 0) return 0;
    boolean hitTargetFinal =
        changed(target, blockBefore)
            || MachineObservation.changed(target, machineBefore, machineRevision);
    boolean adjFinal =
        placedPos != null && !placedPos.equals(target) && changed(placedPos, placedBefore);
    targetEffect |= hitTargetFinal;
    adjacentPlaced |= adjFinal;
    effect |= hitTargetFinal || changed(target.above(), aboveBefore) || adjFinal;
    int consumed = Math.max(0, beforeCount - count());
    verify.close();
    if (glassBottleUse) {
      int afterWater = waterBottleCount();
      if (consumed == 1 && afterWater == waterBottlesBefore + 1) {
        return success("glass_bottle_filled", consumed);
      }
      return fail(
          "[BOTTLE_FILL_UNCONFIRMED] 空瓶减少="
              + consumed
              + "；水瓶变化="
              + (afterWater - waterBottlesBefore)
              + "；未确认装瓶成功，不重复取瓶"
              + context());
    }
    boolean containerOrSubTarget = blockBefore.hasBlockEntity() || explicitSubHit;
    if (containerOrSubTarget
        && !sneak
        && before.getItem() instanceof BlockItem
        && !blockBefore.is(Blocks.FARMLAND)
        && !targetEffect
        && adjacentPlaced) {
      String adjId =
          net.minecraft.core.registries.BuiltInRegistries.BLOCK
              .getKey(mc().level.getBlockState(placedPos).getBlock())
              .toString();
      return fail(
          "[PLACED_ADJACENT_NOT_INSERTED] 目标方块("
              + target.toShortString()
              + ")未接收物品，方块被放置到相邻格 "
              + placedPos.toShortString()
              + "（变为 "
              + adjId
              + "）；不是入库成功，请核对朝向/面内坐标/抽屉状态，不自动重放；消耗="
              + consumed
              + "；"
              + outcome.detail());
    }
    boolean beFluidChanged =
        !blockFluidBefore.equals(captureBlockFluidSignature(target))
            || MachineObservation.changed(target, machineBefore, machineRevision);
    if (bucketResult != null) {
      boolean refill = before.is(Items.BUCKET);
      var fluid =
          (refill ? bucketResult == Items.WATER_BUCKET : before.is(Items.WATER_BUCKET))
              ? net.minecraft.tags.FluidTags.WATER
              : net.minecraft.tags.FluidTags.LAVA;
      boolean cauldronVerified =
          expectedBucketDestination == null
              && (blockBefore.getBlock()
                      instanceof net.minecraft.world.level.block.AbstractCauldronBlock
                  || mc().level.getBlockState(target).getBlock()
                      instanceof net.minecraft.world.level.block.AbstractCauldronBlock)
              && changed(target, blockBefore);
      boolean worldFluidChanged =
          expectedBucketDestination != null
              ? bucketStateChanged(
                  expectedBucketDestination,
                  expectedBucketDestination.equals(target) ? blockBefore : placedBefore,
                  fluid,
                  false)
              : (bucketStateChanged(target, blockBefore, fluid, refill)
                  || (!refill && bucketStateChanged(placedPos, placedBefore, fluid, false)));
      boolean targetWasMatchingSource =
          refill
              && blockBefore.getFluidState().is(fluid)
              && blockBefore.getFluidState().isSource();
      boolean bagVerified =
          mc().player.isCreative()
              || (consumed == 1 && itemCount(bucketResult) == bucketResultBefore + 1);
      if (verifyVanillaBucket(
          refill,
          cauldronVerified,
          worldFluidChanged,
          beFluidChanged,
          targetWasMatchingSource,
          bagVerified,
          expectedBucketDestination != null)) {
        String proof =
            expectedBucketDestination != null || worldFluidChanged || cauldronVerified
                ? "bucket_world_and_exchange_verified"
                : beFluidChanged
                    ? "bucket_be_tank_verified"
                    : "bucket_source_refill_verified";
        return success(proof, consumed);
      }
      return fail("[BUCKET_UNCONFIRMED] 未同时核实指定位置的流体变化和桶交换，先观察，不重放");
    }
    if (vanillaEmptyBucketOnBe) {
      String idNow =
          net.minecraft.core.registries.BuiltInRegistries.ITEM
              .getKey(mc().player.getMainHandItem().getItem())
              .toString();
      boolean bagExchanged =
          mc().player.isCreative()
              || (consumed == 1
                  && (itemCount(Items.WATER_BUCKET) == waterBucketsBefore + 1
                      || itemCount(Items.LAVA_BUCKET) == lavaBucketsBefore + 1
                      || !mainHandItemIdBefore.equals(idNow)));
      if (bagExchanged && (beFluidChanged || hitTargetFinal)) {
        return success("bucket_be_extract_verified", consumed);
      }
      return fail("[BUCKET_UNCONFIRMED] 未同时核实容器流体变化和空桶盛取，先观察，不重放");
    }
    if (moddedFluidUse) {
      var mainNow = mc().player.getMainHandItem();
      String idNow =
          net.minecraft.core.registries.BuiltInRegistries.ITEM
              .getKey(mainNow.getItem())
              .toString();
      boolean handChanged =
          !fluidSigBefore.equals(fluidItemSignature(mainNow))
              || !mainHandItemIdBefore.equals(idNow)
              || consumed > 0;
      boolean worldBlockChanged = hitTargetFinal || adjFinal || changed(target, blockBefore);
      boolean placedFluidChanged =
          placedPos != null
              && placedBefore != null
              && mc().level.hasChunkAt(placedPos)
              && !placedBefore.getFluidState().equals(mc().level.getFluidState(placedPos));
      boolean targetFluidChanged =
          !blockBefore.getFluidState().equals(mc().level.getFluidState(target));
      boolean targetWasSource =
          isEmptyBucket(before) && blockBefore.getFluidState().isSource();
      if (verifyModdedFluidUse(
          handChanged,
          worldBlockChanged,
          beFluidChanged,
          placedFluidChanged || targetFluidChanged,
          targetWasSource)) {
        return success(
            targetWasSource
                ? "modded_bucket_world_pickup_verified"
                : beFluidChanged
                    ? "modded_bucket_be_tank_verified"
                    : "modded_fluid_container_verified",
            Math.max(consumed, 1));
      }
      return fail("[BUCKET_UNCONFIRMED] 未同时核实非原版流体容器变化与目标方块/流体变化，先观察，不重放");
    }
    if (blockBefore.is(Blocks.FARMLAND)
        && before.getItem() instanceof BlockItem placed
        && placed.getBlock() instanceof net.minecraft.world.level.block.CropBlock) {
      var actual = mc().level.getBlockState(target.above());
      var server = PlayerEvidence.block(target.above());
      if (aboveBefore.isAir()
          && actual.is(placed.getBlock())
          && actual.equals(server)
          && consumed == 1) return success("seed_consumed_and_seedling_confirmed", consumed);
      return fail("[PLANT_UNCONFIRMED] 种子消耗与对应幼苗未同时确认，不重复播种");
    }
    if (before.getItem() instanceof BoneMealItem
        && blockBefore.getBlock() instanceof net.minecraft.world.level.block.CropBlock) {
      // Beetroot bone meal can be consumed without an age increase. Consumption is verified
      // separately.
      if (consumed == 1 && mc().level.getBlockState(target).is(blockBefore.getBlock()))
        return success(
            effect ? "fertilizer_consumed_and_crop_changed" : "fertilizer_consumed_without_growth",
            consumed);
      return fail("[FERTILIZER_UNCONFIRMED] 未确认骨粉消耗或目标作物变化，不重复当前动作");
    }
    if (before.getItem() instanceof SpawnEggItem egg) {
      String id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(egg).toString();
      if (id.startsWith("minecraft:")
          && !before.hasTag()
          && EntitySpawnEvidence.confirms(egg.getType(null), usedPosition, usedAt, consumed))
        return success("egg_consumed_and_matching_server_entity_spawned", consumed);
      return fail("[USE_UNCONFIRMED] 刷怪蛋消耗=" + consumed + "；没有取得唯一匹配的新实体服务器同步，先观察，不重放");
    }
    if (EntitySpawnEvidence.placedEntityType(before) != null) {
      if (EntitySpawnEvidence.placedEntity(
          before, usedPosition, usedAt, consumed, mc().player.isCreative()))
        return success("matching_server_entity_spawn_and_item_use", consumed);
      return fail("[USE_UNCONFIRMED] 放置实体未取得唯一匹配的新实体同步；先观察，不重放");
    }
    if (BlockUseProof.verified(effect, false, true))
      return success(BlockUseProof.outcome(true, consumed), consumed);
    if (outcome.confirmed())
      return fail(
          "[USE_PARTIAL] 仅观察到目标处关联现象，未取得物品对方块使用的直接核验；"
              + context()
              + "；消耗="
              + consumed
              + "；"
              + outcome.detail()
              + "；先观察，不自动重放");
    return fail(
        "[USE_UNCONFIRMED] "
            + BlockUseProof.outcome(false, consumed)
            + "；"
            + context()
            + "；消耗="
            + consumed
            + "；"
            + outcome.detail()
            + "；先观察，不自动重放");
  }

  /** Target, requested face, current hand and the delayed sample, for unconfirmed receipts. */
  private String context() {
    return "目标="
        + target.toShortString()
        + (top ? "/top" : "")
        + "；手持="
        + handText()
        + (outcome == null ? "" : "；" + InteractionReceipt.readout(outcome.evidence()));
  }

  private String handText() {
    var stack = mc().player.getMainHandItem();
    return stack.isEmpty()
        ? "空手"
        : net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()
            + "×"
            + stack.getCount();
  }

  /** Navigation failures keep the target and the stance-candidate diagnosis. */
  private String navFailure() {
    String candidates = nav.candidateReport();
    return "无法到达交互站位；目标="
        + target.toShortString()
        + "；手持="
        + handText()
        + "；"
        + nav.error()
        + (candidates.isEmpty() || nav.error().contains("candidates=") ? "" : "；" + candidates);
  }

  private boolean changed(BlockPos p, BlockState old) {
    var server = PlayerEvidence.block(p);
    return server != null && !server.equals(old) && server.equals(mc().level.getBlockState(p));
  }

  private boolean bucketStateChanged(
      BlockPos pos, BlockState old, net.minecraft.tags.TagKey<net.minecraft.world.level.material.Fluid> fluid,
      boolean removed) {
    if (pos == null || old == null || !mc().level.hasChunkAt(pos) || !changed(pos, old)) return false;
    var was = old.getFluidState();
    var current = mc().level.getFluidState(pos);
    return removed ? was.is(fluid) && was.isSource() && !current.is(fluid)
        : !(was.is(fluid) && was.isSource()) && current.is(fluid) && current.isSource();
  }

  private int success(String proof, int consumed) {
    terminal = 1;
    detail =
        "成功：物品对方块使用已核实；目标 "
            + target.toShortString()
            + "；证据="
            + proof
            + "；物品减少="
            + consumed
            + (outcome == null ? "" : "；" + outcome.detail())
            + "。";
    WorldSense.record(target, mc().level.getBlockState(target));
    WorldSense.record(target.above(), mc().level.getBlockState(target.above()));
    stop();
    return 1;
  }

  private int fail(String why) {
    terminal = -1;
    error = why;
    stop();
    return -1;
  }

  private WorkstationEvidence.WorkstationSnapshot captureWorkstationSnapshot() {
    if (!Store.config.workstationFastConfirm) return null;
    var mc = mc();
    if (mc.level == null || mc.player == null) return null;
    var be = mc.level.getBlockEntity(target);
    if (be == null || !MachineObservation.isCustomPacketSyncedWorkstation(target)) return null;
    String storedFp = "";
    int storedCount = 0;
    try {
      var m = be.getClass().getMethod("getStoredItem");
      if (m.invoke(be) instanceof ItemStack st && !st.isEmpty()) {
        storedFp = WorldSense.fingerprint(st);
        storedCount = st.getCount();
      }
    } catch (Throwable ignored) {
    }
    ItemStack held = mc.player.getMainHandItem();
    String heldFp = held.isEmpty() ? "" : WorldSense.fingerprint(held);
    Map<String, Integer> bag = new java.util.LinkedHashMap<>();
    for (int i = 0; i < 36; i++) {
      var st = mc.player.getInventory().getItem(i);
      if (!st.isEmpty()) bag.merge(WorldSense.fingerprint(st), st.getCount(), Integer::sum);
    }
    java.util.List<WorkstationEvidence.DropLocation> drops = new java.util.ArrayList<>();
    var box = new net.minecraft.world.phys.AABB(target).inflate(3.5);
    for (var ie : mc.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, box)) {
      var st = ie.getItem();
      if (!st.isEmpty()) {
        drops.add(
            new WorkstationEvidence.DropLocation(
                net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(st.getItem()).toString(),
                st.getCount(),
                ie.getX(),
                ie.getY(),
                ie.getZ(),
                ie.getStringUUID()));
      }
    }
    return new WorkstationEvidence.WorkstationSnapshot(
        storedFp,
        storedCount,
        heldFp,
        held.getCount(),
        held.getDamageValue(),
        java.util.Map.copyOf(bag),
        java.util.List.copyOf(drops));
  }

  public void stop() {
    if (terminal == 0) {
      terminal = -1;
      error = sent ? "[INTERRUPTED] 动作已发，先观察，不重放" : "[INTERRUPTED] 使用物品已停止，未发送";
    }
    sneakHold.release();
    nav.stop();
    if (prepare != null) prepare.stop();
    initial.close();
    verify.close();
    if (mc().player != null) mc().player.getInventory().selected = oldSlot;
  }

  public boolean sent() {
    return sent;
  }
}
