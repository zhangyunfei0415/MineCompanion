package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.*;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.*;

/**
 * Built-in background auto-clicker & sustained-action engine for cobblestone generators (auto
 * tool-swap), Create hand cranks (with auto-eat), sieves/bonemeal, and mob grinders. Never hijacks
 * OS cursor and respects F4 eco mode & F9 emergency stop.
 */
public final class AutoActionJob extends Actions.Job {
  private final GeneratorPolicy.AutoMode mode;
  private final int targetCount, intervalTicks, maxTicks, minDurability, eatThreshold;
  private final boolean untilToolsSpent, stopOnChange, sweepDrops;
  private final String toolFilter, holdKey;
  private String itemFilter;
  private BlockPos targetPos;
  private final Navigator nav = new Navigator();
  private final AimGate aim = new AimGate();
  private final SneakHold pulseSneak = new SneakHold();
  private InventoryMove refillMove;
  private boolean movingToReach, wasBreaking, miningStarted, eatingFood, inventoryChecked;
  private boolean pulseDown, drainingContents, holdKeyActive, sawBrokenTool, allowBreak;
  private boolean sawCriticalDurability;
  private final ToolNoProgressGuard noProgressGuard = new ToolNoProgressGuard();
  private String mineToolId = "", lowDurabilityNote = "";
  private int minePreDamage = -1;
  private Map<String, Integer> minePreBag = Map.of();
  private final Set<UUID> mineDropsBefore = new HashSet<>();

  public AutoActionJob allowBreak(boolean value) {
    this.allowBreak = value;
    return this;
  }
  private int completedActions,
      toolSwitches,
      waitRegenTicks,
      lastActionTick,
      prevSlot = -1,
      prevUseSlot = -1,
      pulseTicks,
      drainStaleClicks,
      drainSyncWaitTicks,
      drainEmptyTicks;
  private final Map<String, Integer> before;
  private final Set<UUID> existingDrops = new HashSet<>();
  private BlockState lastTargetState;
  private String lastBrokenId = "", initialPulseBlockId = "", lastDrainState = "";

  public boolean isMineMode() {
    return mode == GeneratorPolicy.AutoMode.MINE_HOLD;
  }

  public AutoActionJob(
      GeneratorPolicy.AutoMode mode,
      BlockPos targetPos,
      int count,
      int intervalTicks,
      int maxSeconds,
      boolean untilToolsSpent,
      int minDurability,
      String itemFilter,
      Consumer<String> done) {
    this(
        mode,
        targetPos,
        count,
        intervalTicks,
        maxSeconds,
        untilToolsSpent,
        minDurability,
        itemFilter,
        "",
        "",
        true,
        false,
        12,
        done);
  }

  public AutoActionJob(
      GeneratorPolicy.AutoMode mode,
      BlockPos targetPos,
      int count,
      int intervalTicks,
      int maxSeconds,
      boolean untilToolsSpent,
      int minDurability,
      String itemFilter,
      String toolFilter,
      String holdKey,
      boolean stopOnChange,
      boolean sweepDrops,
      int eatThreshold,
      Consumer<String> done) {
    super(done);
    this.mode = mode;
    this.targetPos = targetPos == null ? null : targetPos.immutable();
    this.targetCount = Math.max(0, Math.min(2000, count));
    this.intervalTicks = GeneratorPolicy.clampIntervalTicks(intervalTicks);
    int computedTicks =
        maxSeconds < 0 ? Math.max(1, Math.min(200, -maxSeconds)) : GeneratorPolicy.clampMaxSeconds(maxSeconds) * 20;
    this.maxTicks = computedTicks;
    this.untilToolsSpent = untilToolsSpent;
    this.minDurability = Math.max(0, Math.min(256, minDurability));
    this.itemFilter = itemFilter == null ? "" : itemFilter.trim();
    String cleanTool = toolFilter == null ? "" : toolFilter.trim();
    this.toolFilter =
        (mode == GeneratorPolicy.AutoMode.MINE_HOLD && cleanTool.isEmpty() && !this.itemFilter.isEmpty())
            ? this.itemFilter
            : cleanTool;
    String cleanKey = holdKey == null ? "" : holdKey.trim();
    if (!cleanKey.isEmpty()) {
      var key = PlayerControls.find(cleanKey);
      String reason = PlayerControls.blocked(key, PlayerControls.effectiveModifier(key));
      if (!reason.isBlank() || !PlayerControls.keyAccess(cleanKey, true).equals("allowed")) {
        throw new IllegalArgumentException("[MODIFIER_KEY] " + reason + "；检查按键权限");
      }
    }
    this.holdKey = cleanKey;
    this.stopOnChange = stopOnChange;
    this.sweepDrops = sweepDrops;
    this.eatThreshold = Math.max(4, Math.min(18, eatThreshold));
    if (sweepDrops && mc().level != null && mc().player != null) {
      BlockPos center = this.targetPos != null ? this.targetPos : mc().player.blockPosition();
      for (var e :
          mc().level
              .getEntitiesOfClass(
                  net.minecraft.world.entity.item.ItemEntity.class,
                  new AABB(center).inflate(6))) {
        existingDrops.add(e.getUUID());
      }
    }
    PlayerEvidence.begin();
    this.before = PlayerEvidence.actual("*");
  }

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  private BlockPos resolveInitialTarget() {
    if (targetPos != null) return targetPos;
    var p = mc().player;
    if (p == null) return null;
    double range = NeoItemCompat.blockReach();
    var hit = p.pick(range, 1.0f, false);
    if (hit instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
      targetPos = bhr.getBlockPos().immutable();
      return targetPos;
    }
    var fluidHit = p.pick(range, 1.0f, true);
    if (fluidHit instanceof BlockHitResult fhr && fhr.getType() == HitResult.Type.BLOCK) {
      targetPos = fhr.getBlockPos().immutable();
      return targetPos;
    }
    return null;
  }

  @Override
  void tick() {
    var mc = mc();
    if (mc.player == null || mc.level == null || mc.gameMode == null) {
      finish("失败：[WRONG_CONTEXT] 世界未就绪。");
      return;
    }
    boolean screenAllowed =
        GeneratorPolicy.isAllowedAutoActionScreen(
            refillMove != null,
            mc.gui.screen() != null,
            mc.gui.screen() instanceof net.minecraft.client.gui.screens.inventory.InventoryScreen,
            mc.player.containerMenu == mc.player.inventoryMenu);
    if (!screenAllowed) {
      finishSummary("打开了菜单界面，后台挂机已安全停手");
      return;
    }
    if (HealthRecovery.restricted()) {
      finishSummary("触发低血保护，后台挂机已安全停手");
      return;
    }
    if (++ticks > maxTicks) {
      finishSummary("达到时间上限（" + (maxTicks / 20) + "秒）");
      return;
    }
    if (targetCount > 0 && !untilToolsSpent && completedActions >= targetCount) {
      finishSummary("已达到目标次数 " + completedActions);
      return;
    }
    if (refillMove != null) {
      int r = refillMove.tick();
      if (r < 0) {
        String err = refillMove.error;
        refillMove = null;
        finishSummary("物料或工具补给耗尽（" + err + "）");
        return;
      }
      if (r == 0) return;
      mc.player.getInventory().setSelectedSlot(refillMove.readySlot);
      refillMove = null;
      return;
    }

    switch (mode) {
      case MINE_HOLD -> tickMineHold(mc);
      case ATTACK_CLICK -> tickAttackClick(mc);
      case USE_HOLD -> tickUse(mc, true);
      case USE_CLICK -> tickUse(mc, false);
      case SNEAK_PULSE -> tickSneakPulse(mc);
    }
  }

  private void tickMineHold(Minecraft mc) {
    if (mc.gameMode.getPlayerMode() != GameType.SURVIVAL) {
      finish("失败：[MODE_REQUIRED] 刷石机连挖需要生存模式。");
      return;
    }
    BlockPos pos = resolveInitialTarget();
    if (pos == null || !mc.level.hasChunkAt(pos)) {
      finish("失败：[NO_TARGET] 请先准星对准刷石机方块，或显式提供 x/y/z 坐标。");
      return;
    }
    Actions.status =
        "刷石机连挖 "
            + completedActions
            + (untilToolsSpent ? "（直到耗尽镐子）" : targetCount > 0 ? "/" + targetCount : "")
            + (toolSwitches > 0 ? " · 换镐 " + toolSwitches : "");

    // The air check must run before the reach search. A fast block (dirt, sand) is gone on the tick
    // after the swing landed, but the target coordinates stay the same, so an out-of-range player
    // used to look "unable to reach the block it had just broken": the reach search ran first, found
    // no line of sight to empty air, and finished with [OUT_OF_REACH] while skipping both the
    // completed-action count and the rollback record.
    BlockState state = mc.level.getBlockState(pos);
    boolean air = state.isAir() || !state.getFluidState().isEmpty();
    switch (AutoActionVerdict.classify(air, wasBreaking, lastTargetState != null)) {
      case BROKEN -> {
        if (lastTargetState != null) RollbackJob.recordBreak(pos, lastTargetState, "AutoActionJob");
        ItemStack heldAfter = mc.player.getMainHandItem();
        int afterDmg = heldAfter.isDamageableItem() ? heldAfter.getDamageValue() : -1;
        int dmgDelta =
            (minePreDamage >= 0 && afterDmg >= minePreDamage) ? (afterDmg - minePreDamage) : 0;
        if (ToolDurabilityPolicy.isLowWarning(heldAfter)) {
          ToolDurabilityPolicy.maybeWakeupLowDurability(heldAfter, mc.player.getInventory().getSelectedSlot());
          var snap = ToolDurabilityPolicy.inspectStack(heldAfter);
          if (snap != null) {
            lowDurabilityNote =
                " [TOOL_LOW_DURABILITY] 剩余 " + snap.remaining() + "/" + snap.maxDamage()
                    + "（" + snap.durabilityPct() + "%）";
          }
        }
        boolean newDropSeen = false;
        Set<String> groundDropIds = new LinkedHashSet<>();
        for (var e :
            mc.level.getEntitiesOfClass(
                net.minecraft.world.entity.item.ItemEntity.class, new AABB(pos).inflate(3.5))) {
          if (mineDropsBefore.add(e.getUUID())) {
            newDropSeen = true;
            var dropped = e.getItem();
            if (!dropped.isEmpty()) {
              groundDropIds.add(BuiltInRegistries.ITEM.getKey(dropped.getItem()).toString());
            }
          }
        }
        Map<String, Integer> afterBag = PlayerEvidence.actual("*");
        Set<String> gainedIds = new LinkedHashSet<>();
        int totalGained = 0;
        for (var entry : afterBag.entrySet()) {
          int diff = entry.getValue() - minePreBag.getOrDefault(entry.getKey(), 0);
          if (diff > 0) {
            totalGained += diff;
            gainedIds.add(entry.getKey().split("#", 2)[0]);
          }
        }
        if (!allowBreak && !mineToolId.isEmpty() && dmgDelta > 0) {
          boolean noProg =
              ToolNoProgressGuard.isNoProgressLoss(
                  mineToolId,
                  lastBrokenId,
                  dmgDelta,
                  true,
                  totalGained,
                  gainedIds,
                  newDropSeen,
                  groundDropIds);
          var obs = noProgressGuard.record(mineToolId, lastBrokenId, noProg);
          if (obs.verdict() == ToolNoProgressGuard.Verdict.TRIGGERED) {
            releaseHoldKey();
            finish("失败：" + obs.reason() + summaryJson());
            return;
          }
        }
        completedActions++;
        wasBreaking = false;
        miningStarted = false;
        inventoryChecked = false;
        waitRegenTicks = 0;
        releaseHoldKey();
        return;
      }
      case NO_TARGET -> {
        releaseHoldKey();
        finish(
            "失败：[NO_TARGET] 目标格 "
                + pos.toShortString()
                + " 当前是空气；先放置方块，或把准星对准刷石机。");
        return;
      }
      case WAITING -> {
        miningStarted = false;
        releaseHoldKey();
        if (++waitRegenTicks > 160) finishSummary("目标格超过8秒未刷新出新方块");
        return;
      }
      case PRESENT -> {}
    }

    if (movingToReach) {
      if (Reach.mine(pos) != null) {
        nav.stop();
        movingToReach = false;
      } else {
        int r = nav.tick();
        if (r < 0) {
          finish("失败：" + nav.error());
          return;
        }
        if (r > 0) movingToReach = false;
        return;
      }
    } else if (Reach.mine(pos) == null && pos.distSqr(mc.player.blockPosition()) > 12) {
      if (!nav.startForInteraction(pos)) {
        finish("失败：[OUT_OF_REACH] 无法走到目标方块附近：" + nav.error());
        return;
      }
      movingToReach = true;
      return;
    }

    waitRegenTicks = 0;
    lastTargetState = state;
    lastBrokenId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();

    if (state.hasBlockEntity()) {
      finish(
          "失败：[PROTECTED_BLOCK_ENTITY] 目标含方块实体（容器/机器），刷石机模式禁止破坏："
              + lastBrokenId
              + " @ "
              + pos.toShortString()
              + "。"
              + summaryJson());
      return;
    }
    if (state.getDestroySpeed(mc.level, pos) < 0) {
      finish(
          "失败：[UNBREAKABLE_BLOCK] 目标方块不可破坏："
              + lastBrokenId
              + " @ "
              + pos.toShortString()
              + "。"
              + summaryJson());
      return;
    }
    if (!isGeneratorSafeNow(mc, pos, state)) {
      finish("失败：[NEIGHBOR_HAZARD] 目标上方有流体/火或玩家不在干燥安全地面。");
      return;
    }
    if (!inventoryChecked && !hasPickupCapacity(mc, state)) {
      finishSummary("背包已满，已安全停机");
      return;
    }
    inventoryChecked = true;

    int chosenSlot = chooseMineToolSlot(mc, state);
    if (chosenSlot < 0) {
      if (sawCriticalDurability && !sawBrokenTool) {
        finish(
            "失败：[TOOL_LOW_DURABILITY_STOP] 工具剩余耐久低于保护线（<5% 或 ≤5 点），已自动停机防打碎；请更换或传 allow_break=true。"
                + summaryJson());
      } else if (sawBrokenTool) {
        finish("失败：[TOOL_BROKEN] 可用工具已破损或触发耐久保护，请修复或更换新工具。" + summaryJson());
      } else {
        finishSummary("可用镐子已全部用尽或达到耐久保护线");
      }
      return;
    }
    if (chosenSlot >= 9) {
      var stack = mc.player.getInventory().getItem(chosenSlot).copy();
      refillMove = InventoryMove.ensure(s -> NeoItemCompat.isSameItemSameTags(s, stack));
      toolSwitches++;
      miningStarted = false;
      return;
    }
    if (mc.player.getInventory().getSelectedSlot() != chosenSlot) {
      mc.player.getInventory().setSelectedSlot(chosenSlot);
      if (prevSlot != chosenSlot && prevSlot >= 0) toolSwitches++;
      miningStarted = false;
    }
    prevSlot = chosenSlot;

    var hit = Reach.mine(pos);
    if (hit == null) {
      if (!nav.startForInteraction(pos)) {
        finish("失败：[TARGET_OCCLUDED] 准星无法命中目标：" + pos.toShortString());
        return;
      }
      movingToReach = true;
      return;
    }
    if (!aim.ready(hit.getLocation())) return;

    if (!holdKey.isEmpty() && !holdKeyActive) {
      holdKeyActive = PlayerControls.holdMod(holdKey);
      if (!holdKeyActive) {
        finish("失败：[MODIFIER_KEY] 无法按住修饰键 " + holdKey + "，请检查按键权限或窗口焦点。");
        return;
      }
    }
    if (!miningStarted) {
      ItemStack activeTool = mc.player.getMainHandItem();
      mineToolId =
          activeTool.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(activeTool.getItem()).toString();
      minePreDamage = activeTool.isDamageableItem() ? activeTool.getDamageValue() : -1;
      minePreBag = PlayerEvidence.actual("*");
      mineDropsBefore.clear();
      for (var e :
          mc.level.getEntitiesOfClass(
              net.minecraft.world.entity.item.ItemEntity.class, new AABB(pos).inflate(3.5))) {
        mineDropsBefore.add(e.getUUID());
      }
      mc.gameMode.startDestroyBlock(pos, hit.getDirection());
      miningStarted = true;
    } else {
      mc.gameMode.continueDestroyBlock(pos, hit.getDirection());
    }
    mc.player.swing(InteractionHand.MAIN_HAND);
    wasBreaking = true;
  }

  private void tickAttackClick(Minecraft mc) {
    Actions.status =
        "刷怪塔连点 · 已挥击 "
            + completedActions
            + (targetCount > 0 ? " / " + targetCount : " 次");
    var mobs =
        mc.level.getEntitiesOfClass(
            LivingEntity.class,
            mc.player.getBoundingBox().inflate(3.8),
            e ->
                e != mc.player
                    && e.isAlive()
                    && e instanceof Monster
                    && !(e instanceof WitherBoss)
                    && !(e instanceof EnderDragon)
                    && (!e.hasCustomName() || Store.config.attackNamed));
    mobs.sort(Comparator.comparingDouble(e -> mc.player.distanceToSqr(e)));
    LivingEntity mob = null;
    for (var cand : mobs) {
      if (MeleeOps.canStrike(cand)) {
        mob = cand;
        break;
      }
    }
    if (mob == null) {
      if (!mobs.isEmpty()) Actions.look(MeleeOps.aim(mobs.get(0)));
      return;
    }
    boolean ready =
        intervalTicks <= 0
            ? mc.player.getAttackStrengthScale(0.5f) >= 0.95f
            : (ticks - lastActionTick >= intervalTicks);
    if (!ready) return;
    MeleeOps.strike(mob);
    lastActionTick = ticks;
    completedActions++;
  }

  private void tickSneakPulse(Minecraft mc) {
    BlockPos pos = targetPos != null ? targetPos : resolveCrosshairPlant(mc);
    if (pos != null) {
      if (!mc.level.hasChunkAt(pos)) {
        pulseSneak.release();
        finish("失败：[UNLOADED_TARGET] 催熟目标区块未加载。");
        return;
      }
      BlockState state = mc.level.getBlockState(pos);
      String currentId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
      if (initialPulseBlockId.isEmpty()) {
        initialPulseBlockId = currentId;
      } else if (stopOnChange) {
        int age = -1, maxAge = -1;
        for (var prop : state.getProperties()) {
          if (prop instanceof net.minecraft.world.level.block.state.properties.IntegerProperty ip
              && ip.getName().equals("age")) {
            age = state.getValue(ip);
            maxAge = ip.getPossibleValues().stream().mapToInt(Integer::intValue).max().orElse(-1);
            break;
          }
        }
        if (GeneratorPolicy.isPlantTargetComplete(initialPulseBlockId, currentId, age, maxAge)) {
          pulseSneak.release();
          lastBrokenId = currentId;
          finishSummary("目标作物/树苗已成熟或生长变化（" + initialPulseBlockId + " -> " + currentId + "）");
          return;
        }
      }
      // Step off the exact sapling cell before twerking so tree growth cannot suffocate the player.
      if (movingToReach) {
        int r = nav.tick();
        if (r < 0) {
          pulseSneak.release();
          finish("失败：" + nav.error());
          return;
        }
        if (r > 0) movingToReach = false;
        return;
      }
      if (mc.player.blockPosition().equals(pos)) {
        BlockPos safeAdj = findSafeAdjacentStand(mc, pos);
        if (safeAdj == null || !nav.start(safeAdj)) {
          pulseSneak.release();
          finish("失败：[UNSAFE_STANCE] 玩家位于目标正中心且无安全邻格可避让，停止催熟以防窒息。");
          return;
        }
        movingToReach = true;
        return;
      }
    }

    int halfCycle = Math.max(2, intervalTicks <= 0 ? 2 : intervalTicks);
    Actions.status =
        "蹲起催熟 · 第 " + completedActions + (targetCount > 0 ? "/" + targetCount : "") + " 次";
    if (!pulseDown) {
      if (!pulseSneak.holdReady("AutoActionJob")) {
        if (pulseSneak.failed()) finish("失败：[SNEAK_UNAVAILABLE] 无法确认潜行输入。");
        return;
      }
      if (++pulseTicks >= halfCycle) {
        pulseDown = true;
        pulseTicks = 0;
      }
    } else {
      pulseSneak.release();
      if (++pulseTicks >= halfCycle) {
        pulseDown = false;
        pulseTicks = 0;
        completedActions++;
      }
    }
  }

  private static BlockPos resolveCrosshairPlant(Minecraft mc) {
    if (mc.player == null || mc.level == null) return null;
    var hit = mc.player.pick(NeoItemCompat.blockReach(), 1.0f, false);
    if (hit instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
      BlockPos p = bhr.getBlockPos();
      BlockState st = mc.level.getBlockState(p);
      if (st.getBlock() instanceof net.minecraft.world.level.block.SaplingBlock
          || st.getBlock() instanceof net.minecraft.world.level.block.CropBlock
          || st.getBlock() instanceof net.minecraft.world.level.block.SugarCaneBlock) {
        return p.immutable();
      }
    }
    return null;
  }

  private static BlockPos findSafeAdjacentStand(Minecraft mc, BlockPos center) {
    for (Direction d : Direction.Plane.HORIZONTAL) {
      BlockPos cand = center.relative(d);
      if (!mc.level.hasChunkAt(cand) || !mc.level.hasChunkAt(cand.below())) continue;
      BlockState floor = mc.level.getBlockState(cand.below());
      BlockState feet = mc.level.getBlockState(cand);
      BlockState head = mc.level.getBlockState(cand.above());
      if (floor.isSolid()
          && floor.getFluidState().isEmpty()
          && feet.getCollisionShape(mc.level, cand).isEmpty()
          && head.getCollisionShape(mc.level, cand.above()).isEmpty()
          && feet.getFluidState().isEmpty()) {
        return cand;
      }
    }
    return null;
  }

  private void releaseHoldKey() {
    if (holdKeyActive) {
      PlayerControls.release();
      holdKeyActive = false;
    }
  }

  private static boolean hasInventoryMatch(Minecraft mc, String filter) {
    for (int i = 0; i < 36; i++) {
      var s = mc.player.getInventory().getItem(i);
      if (!s.isEmpty() && Actions.match(s, filter)) return true;
    }
    return false;
  }

  private static boolean hasBlockEntityContentsOrProgress(Minecraft mc, BlockPos pos) {
    if (mc.level == null || !mc.level.hasChunkAt(pos)) return false;
    var rootState = mc.level.getBlockState(pos);
    if (singleBlockEntityHasWork(mc, pos)) return true;
    // Check orthogonal same-block neighbors (e.g. Ex Deorum connected multi-block sieves).
    var rootBlock = rootState.getBlock();
    for (int dx = -2; dx <= 2; dx++) {
      for (int dz = -2; dz <= 2; dz++) {
        int dist = Math.abs(dx) + Math.abs(dz);
        if (dist == 0 || dist > 2) continue;
        BlockPos nb = pos.offset(dx, 0, dz);
        if (!mc.level.hasChunkAt(nb)) continue;
        if (mc.level.getBlockState(nb).is(rootBlock) && singleBlockEntityHasWork(mc, nb)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean singleBlockEntityHasWork(Minecraft mc, BlockPos pos) {
    var be = mc.level.getBlockEntity(pos);
    if (be == null) return false;
    var tag = NeoItemCompat.blockEntityTag(be);
    for (String key : tag.keySet()) {
      String lower = key.toLowerCase(Locale.ROOT);
      if (lower.contains("progress")) {
        try {
          if (tag.getDoubleOr(key, 0.0) > 1e-4) return true;
        } catch (RuntimeException ignored) {
        }
      }
      if (GeneratorPolicy.hasDrainableBlockEntityEntry(key, tag.get(key).toString())) {
        return true;
      }
    }
    return false;
  }

  private void tickUse(Minecraft mc, boolean holdMode) {
    BlockPos pos = resolveInitialTarget();
    if (pos == null || !mc.level.hasChunkAt(pos)) {
      finish("失败：[NO_TARGET] 请先准星对准机械/方块，或显式提供 x/y/z 坐标。");
      return;
    }
    // Auto-eat in BOTH USE_HOLD (crank) and USE_CLICK (sieve/bonemeal).
    if (eatingFood) {
      if (!mc.player.isUsingItem() || mc.player.getFoodData().getFoodLevel() >= Math.min(18, eatThreshold + 6)) {
        if (mc.player.isUsingItem()) mc.gameMode.releaseUsingItem(mc.player);
        PlayerControls.release();
        eatingFood = false;
        if (prevUseSlot >= 0 && prevUseSlot < 9) {
          mc.player.getInventory().setSelectedSlot(prevUseSlot);
          prevUseSlot = -1;
        }
      }
      Actions.status = mode.label + " · 自动进食恢复饱食";
      return;
    }
    if (GeneratorPolicy.hasAutoActionFoodNeed(mc.player.getFoodData().getFoodLevel(), eatThreshold)) {
      int foodSlot = findFoodSlot(mc);
      if (foodSlot >= 0) {
        if (prevUseSlot < 0) prevUseSlot = mc.player.getInventory().getSelectedSlot();
        if (foodSlot >= 9) {
          var copy = mc.player.getInventory().getItem(foodSlot).copy();
          refillMove = InventoryMove.ensure(s -> NeoItemCompat.isSameItemSameTags(s, copy));
          return;
        }
        mc.player.getInventory().setSelectedSlot(foodSlot);
        mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
        PlayerControls.holdFood();
        eatingFood = true;
        return;
      }
    }

    if (!holdMode && !drainingContents && itemFilter.isBlank() && !mc.player.getMainHandItem().isEmpty()) {
      itemFilter = BuiltInRegistries.ITEM.getKey(mc.player.getMainHandItem().getItem()).toString();
    }
    if (!holdMode && !itemFilter.isBlank() && !itemFilter.equals("*")) {
      if (!Actions.match(mc.player.getMainHandItem(), itemFilter)) {
        if (!drainingContents && hasInventoryMatch(mc, itemFilter)) {
          drainSyncWaitTicks = 0;
          drainEmptyTicks = 0;
          refillMove = InventoryMove.ensure(s -> Actions.match(s, itemFilter));
          return;
        }
        // Drain tail phase: wait briefly for server BE sync after the last input, then empty completely.
        boolean hasBeLeft = hasBlockEntityContentsOrProgress(mc, pos);
        if (!drainingContents && !hasBeLeft && completedActions > 0 && drainSyncWaitTicks < 6) {
          drainSyncWaitTicks++;
          return;
        }
        if (hasBeLeft) {
          drainSyncWaitTicks = 0;
          drainEmptyTicks = 0;
        } else if (drainingContents && drainEmptyTicks < 4) {
          drainEmptyTicks++;
          return;
        }
        String drainStateNow = MachineObservation.state(pos);
        if (!drainingContents) {
          lastDrainState = drainStateNow == null ? "" : drainStateNow;
          drainStaleClicks = 0;
        } else if (drainStateNow != null && !drainStateNow.equals(lastDrainState)) {
          lastDrainState = drainStateNow;
          drainStaleClicks = 0;
        }
        if (GeneratorPolicy.shouldDrainBlockEntity(false, hasBeLeft, drainStaleClicks, 25)) {
          drainingContents = true;
          if (mc.player.getMainHandItem().getItem() instanceof BlockItem) {
            int emptyHotbar = -1;
            for (int i = 0; i < 9; i++) {
              if (mc.player.getInventory().getItem(i).isEmpty()) {
                emptyHotbar = i;
                break;
              }
            }
            if (emptyHotbar >= 0) {
              mc.player.getInventory().setSelectedSlot(emptyHotbar);
            } else {
              refillMove = InventoryMove.emptyHand();
              return;
            }
          }
        } else {
          finishSummary(drainingContents ? "筛底/容器内容已清空" : "目标原料已耗尽");
          return;
        }
      }
    }

    if (movingToReach) {
      if (Reach.interact(pos) != null) {
        nav.stop();
        movingToReach = false;
      } else {
        int r = nav.tick();
        if (r < 0) {
          finish("失败：" + nav.error());
          return;
        }
        if (r > 0) movingToReach = false;
        return;
      }
    }
    var hit = Reach.interact(pos);
    if (hit == null) {
      if (!nav.startForInteraction(pos)) {
        finish("失败：[OUT_OF_REACH] 无法接近并交互目标：" + pos.toShortString());
        return;
      }
      movingToReach = true;
      return;
    }
    if (!aim.ready(hit.getLocation())) return;

    int step = holdMode ? 2 : Math.max(1, intervalTicks);
    Actions.status =
        mode.label + " · 已交互 " + completedActions + (targetCount > 0 ? " / " + targetCount : " 次");
    if (ticks - lastActionTick < step) return;
    mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
    mc.player.swing(InteractionHand.MAIN_HAND);
    if (drainingContents) drainStaleClicks++;
    lastActionTick = ticks;
    completedActions++;
  }

  private boolean isGeneratorSafeNow(Minecraft mc, BlockPos pos, BlockState state) {
    boolean aboveBad = false;
    boolean horizFluid = false;
    boolean horizFire = false;
    for (var d : Direction.values()) {
      BlockPos n = pos.relative(d);
      if (!mc.level.hasChunkAt(n)) return false;
      var s = mc.level.getBlockState(n);
      var fs = s.getFluidState();
      boolean isFire = s.is(Blocks.FIRE) || s.is(Blocks.SOUL_FIRE);
      if (!fs.isEmpty() || isFire) {
        if (d == Direction.UP) {
          aboveBad = true;
        } else if (d == Direction.DOWN) {
          if (isFire || !fs.is(FluidTags.WATER)) {
            aboveBad = true;
          }
        } else if (isFire) {
          horizFire = true;
        } else if (fs.is(FluidTags.WATER) || fs.is(FluidTags.LAVA)) {
          horizFluid = true;
        } else {
          aboveBad = true;
        }
      }
    }
    BlockPos feet = mc.player.blockPosition();
    boolean dry =
        !mc.player.isInLava()
            && !mc.player.isOnFire()
            && mc.level.hasChunkAt(feet)
            && mc.level.getBlockState(feet).getFluidState().isEmpty();
    return GeneratorPolicy.verdict(
            BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(),
            true,
            false,
            aboveBad,
            horizFluid,
            horizFire,
            dry,
            Store.config.customGeneratorBlocks)
        == GeneratorPolicy.FluidVerdict.OK;
  }

  private boolean hasPickupCapacity(Minecraft mc, BlockState state) {
    String guessId = BuiltInRegistries.ITEM.getKey(state.getBlock().asItem()).toString();
    if ("minecraft:stone".equals(guessId)) guessId = "minecraft:cobblestone";
    List<PickupCapacity.Slot> slots = new ArrayList<>();
    for (int i = 0; i < 36; i++) {
      var s = mc.player.getInventory().getItem(i);
      slots.add(new PickupCapacity.Slot(WorldSense.fingerprint(s), s.getCount(), s.getMaxStackSize()));
    }
    return PickupCapacity.room(slots, guessId, 64) > 0;
  }

  private int chooseMineToolSlot(Minecraft mc, BlockState state) {
    sawBrokenTool = false;
    sawCriticalDurability = false;
    if (!toolFilter.isEmpty()) {
      int bestSlot = -1;
      float bestScore = untilToolsSpent ? Float.MAX_VALUE : -Float.MAX_VALUE;
      for (int i = 0; i < 36; i++) {
        var s = mc.player.getInventory().getItem(i);
        if (s.isEmpty() || !Actions.match(s, toolFilter)) continue;
        if (ToolDurabilityPolicy.isBrokenStack(s, minDurability, state)) {
          sawBrokenTool = true;
          continue;
        }
        int effReserve =
            ToolDurabilityPolicy.effectiveReserve(s.getMaxDamage(), minDurability, allowBreak);
        if (!allowBreak && ToolDurabilityPolicy.isBrokenStack(s, effReserve, state)) {
          sawCriticalDurability = true;
          continue;
        }
        float speed = s.getDestroySpeed(state);
        if (untilToolsSpent ? speed < bestScore : speed > bestScore) {
          bestScore = speed;
          bestSlot = i;
        }
      }
      return bestSlot;
    }
    int bestSlot = -1;
    float bestScore = untilToolsSpent ? Float.MAX_VALUE : -Float.MAX_VALUE;
    boolean needsTool = state.requiresCorrectToolForDrops();
    for (int i = 0; i < 36; i++) {
      var s = mc.player.getInventory().getItem(i);
      if (s.isEmpty()) continue;
      if (needsTool && !s.isCorrectToolForDrops(state)) continue;
      if (ToolDurabilityPolicy.isBrokenStack(s, minDurability, state)) {
        sawBrokenTool = true;
        continue;
      }
      int effReserve =
          ToolDurabilityPolicy.effectiveReserve(s.getMaxDamage(), minDurability, allowBreak);
      if (!allowBreak && ToolDurabilityPolicy.isBrokenStack(s, effReserve, state)) {
        sawCriticalDurability = true;
        continue;
      }
      float speed = s.getDestroySpeed(state);
      if (speed <= 1.0f && needsTool) continue;
      if (!needsTool && speed <= 1.0f) continue;
      if (untilToolsSpent) {
        if (speed < bestScore) {
          bestScore = speed;
          bestSlot = i;
        }
      } else {
        if (speed > bestScore) {
          bestScore = speed;
          bestSlot = i;
        }
      }
    }
    if (bestSlot < 0 && !needsTool && !untilToolsSpent) {
      var held = mc.player.getMainHandItem();
      if (!held.isEmpty() && ToolDurabilityPolicy.isBrokenStack(held, minDurability, state)) {
        sawBrokenTool = true;
        return -1;
      }
      return mc.player.getInventory().getSelectedSlot();
    }
    return bestSlot;
  }

  private static int findFoodSlot(Minecraft mc) {
    for (int i = 0; i < 36; i++) {
      var s = mc.player.getInventory().getItem(i);
      if (EatJob.isSafeAutoFood(s, mc.player)) return i;
    }
    return -1;
  }

  private JsonObject summaryJson() {
    int gained =
        PlayerEvidence.revision == 0
            ? 0
            : DeltaProof.gained(before, PlayerEvidence.actual("*"), PlayerEvidence.confirmed("*"));
    var json = new JsonObject();
    json.addProperty("mode", mode.name());
    json.addProperty("completed_actions", completedActions);
    json.addProperty("tool_switches", toolSwitches);
    json.addProperty("inventory_gained", gained);
    if (!lastBrokenId.isBlank()) json.addProperty("last_block", lastBrokenId);
    return json;
  }

  private void finishSummary(String reason) {
    var json = summaryJson();
    int gained = json.get("inventory_gained").getAsInt();
    String summaryMsg =
        "成功："
            + mode.label
            + " 结束（"
            + reason
            + "）：累计 "
            + completedActions
            + " 次，换工具 "
            + toolSwitches
            + " 次，净增 "
            + gained
            + " 件。"
            + lowDurabilityNote
            + json;
    if (sweepDrops
        && !managed
        && targetPos != null
        && mc().level != null
        && !HealthRecovery.restricted()
        && mc().gui.screen() == null) {
      stop();
      BlockPos center = targetPos;
      Actions.job =
          new CollectionJob(
              "*",
              Integer.MAX_VALUE,
              5,
              center,
              e -> !existingDrops.contains(e.getUUID()),
              true,
              r -> done.accept(summaryMsg + "；拾取阶段：" + r));
      return;
    }
    finish(summaryMsg);
  }

  @Override
  void stop() {
    if (mc().player != null && mc().gameMode != null) {
      mc().gameMode.stopDestroyBlock();
      if (eatingFood && mc().player.isUsingItem()) mc().gameMode.releaseUsingItem(mc().player);
    }
    pulseSneak.release();
    releaseHoldKey();
    PlayerControls.release();
    nav.stop();
    if (refillMove != null) refillMove.stop();
    super.stop();
  }

  @Override
  String interrupted() {
    return mode.label + " 已安全停止，累计执行 " + completedActions + " 次。";
  }
}
