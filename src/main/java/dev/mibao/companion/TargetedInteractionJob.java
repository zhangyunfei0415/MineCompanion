package dev.mibao.companion;

import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.*;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.GameType;

/** One normal face-specific action; left tap never continues mining. */
public final class TargetedInteractionJob extends Actions.Job {
  private final BlockPos pos;
  private final Direction face;
  private final String item;
  private final boolean left, sneak;
  private final InteractionHand hand;
  private final boolean explicitSubHit;
  private final FaceHitMath.UV targetUv;
  private final String subSlotLabel;
  private final Navigator nav = new Navigator();
  private final AimGate aim = new AimGate();
  private final SneakHold sneakHold = new SneakHold();
  private boolean navigationStopped;
  private InventoryMove prepare;
  private InteractionOutcome outcome;
  private int stage, delay, rotSettleTicks, velocitySettleTicks;
  private boolean hadBlockItem, targetHadBlockEntity;
  private boolean targetIsBed;
  private long beforeSetSpawnSeq, beforeBedStatusSeq;
  private static long setSpawnSeq, bedStatusSeq;
  private static String lastBedStatusKey = "";

  static String classifyBedTranslationKey(String key) {
    if (key == null || key.isEmpty()) return "";
    if ("block.minecraft.set_spawn".equals(key)) return "set_spawn";
    if (key.startsWith("block.minecraft.bed.")) return "bed_status";
    return "";
  }

  static void observeSystemMessage(net.minecraft.network.chat.Component message) {
    if (message == null
        || !(message.getContents()
            instanceof net.minecraft.network.chat.contents.TranslatableContents tc)) return;
    String key = tc.getKey();
    String kind = classifyBedTranslationKey(key);
    if ("set_spawn".equals(kind)) {
      setSpawnSeq++;
    } else if ("bed_status".equals(kind)) {
      lastBedStatusKey = key;
      bedStatusSeq++;
    }
  }

  private boolean tryFinishBedInteraction() {
    if (!targetIsBed) return false;
    var p = mc().player;
    if (p != null && p.isSleeping() && p.getSleepingPos().filter(b -> b.distSqr(pos) <= 2).isPresent()) {
      finish(
          "成功：指定床交互已确认进入睡眠；目标="
              + targetText()
              + "；动作只发送一次，不重放");
      return true;
    }
    if (setSpawnSeq > beforeSetSpawnSeq) {
      finish(
          "成功：指定床交互已由服务器确认设置重生点（block.minecraft.set_spawn）；目标="
              + targetText()
              + "；动作只发送一次，不重放");
      return true;
    }
    if (bedStatusSeq > beforeBedStatusSeq && delay >= 8) {
      finish(
          "部分完成：服务器已回复床交互状态（"
              + lastBedStatusKey
              + "）；目标="
              + targetText()
              + "；动作只发送一次，不重放");
      return true;
    }
    return false;
  }

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public TargetedInteractionJob(
      BlockPos pos,
      String face,
      String item,
      boolean left,
      boolean sneak,
      String hand,
      Consumer<String> done) {
    this(pos, face, item, left, sneak, hand, 3, null, null, "", done);
  }

  public TargetedInteractionJob(
      BlockPos pos,
      String face,
      String item,
      boolean left,
      boolean sneak,
      String hand,
      int stanceRadius,
      Consumer<String> done) {
    this(pos, face, item, left, sneak, hand, stanceRadius, null, null, "", done);
  }

  public TargetedInteractionJob(
      BlockPos pos,
      String face,
      String item,
      boolean left,
      boolean sneak,
      String hand,
      int stanceRadius,
      Double hitU,
      Double hitV,
      String subSlot,
      Consumer<String> done) {
    super(done);
    this.pos = pos;
    this.face = Direction.byName(face.equals("top") ? "up" : face);
    if (this.face == null) throw new IllegalArgumentException("face须为六个方向或top");
    this.item = item;
    this.left = left;
    this.sneak = sneak;
    if (!hand.equals("main") && !hand.equals("off"))
      throw new IllegalArgumentException("hand为main/off");
    this.hand = hand.equals("off") ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
    this.explicitSubHit = FaceHitMath.hasExplicitSubHit(hitU, hitV, subSlot);
    this.targetUv = FaceHitMath.resolveUVForFace(this.face.getName(), hitU, hitV, subSlot);
    this.subSlotLabel =
        subSlot != null && !subSlot.isBlank()
            ? subSlot.strip().toLowerCase(java.util.Locale.ROOT)
            : (explicitSubHit
                ? String.format(
                    java.util.Locale.ROOT, "(%.2f,%.2f)", targetUv.u(), targetUv.v())
                : "");
    nav.exactStance(true).maxRadius(stanceRadius);
  }

  @Override
  void tick() {
    if (stage < 2 && (LocalDialogue.editing || !Companion.inputFocusPermitted())) {
      finish("[INPUT_BLOCKED] Interaction input not authorized");
      return;
    }
    Actions.status = stage == 0 ? "背包准备 · 定向交互" : stage == 1 ? "前往目标并瞄准指定面" : "界面交互 · 核对可复核证据";
    if (++ticks > 1400) {
      finish("失败：定向交互超时；已发动作不重放");
      return;
    }
    if (stage == 0) {
      if (!InventorySession.canClose() || mc().player.containerMenu != mc().player.inventoryMenu) {
        finish("失败：先收好鼠标并关闭菜单");
        return;
      }
      if (prepare == null) {
        if (item.isBlank() || item.equals("empty_hand")) {
          if (hand == InteractionHand.MAIN_HAND) {
            if (!HandPreparation.allowsHeld(pos) || item.equals("empty_hand"))
              prepare = InventoryMove.emptyHand();
          } else if (!mc().player.getOffhandItem().isEmpty())
            throw new IllegalArgumentException("副手需为空，或指定item");
        } else
          prepare =
              hand == InteractionHand.MAIN_HAND
                  ? InventoryMove.ensure(s -> Actions.match(s, item))
                  : new InventoryMove(s -> Actions.match(s, item), "offhand", -1);
      }
      if (prepare != null) {
        int r = prepare.tick();
        if (r < 0) {
          finish("失败：" + prepare.error);
          return;
        }
        if (r == 0) return;
        if (hand == InteractionHand.MAIN_HAND)
          mc().player.getInventory().setSelectedSlot(prepare.readySlot);
      }
      if (!nav.startForFace(pos, face)) {
        finish(navFailure());
        return;
      }
      stage = 1;
      return;
    }
    if (stage == 1) {
      int r = navigationStopped ? 1 : nav.tick();
      if (r < 0) {
        finish(navFailure());
        return;
      }
      if (r == 0) return;
      if (!navigationStopped) {
        nav.stop();
        navigationStopped = true;
      }
      if (mc().player.getDeltaMovement().horizontalDistanceSqr() > 0.0004) {
        if (++velocitySettleTicks >= 12) finish("[STANCE_MOVING] 站位未稳定，未发送");
        return;
      }
      if (sneak && !sneakHold.holdReady("TargetedInteractionJob")) {
        if (sneakHold.failed()) finish("[SNEAK_UNAVAILABLE] Sneak overlay not confirmed; no interaction sent");
        return;
      }
      var hit =
          explicitSubHit
              ? Reach.faceAt(
                  pos, mc().player.getEyePosition(), face, targetUv.u(), targetUv.v())
              : Reach.faceFrom(pos, mc().player.getEyePosition(), face);
      if (hit == null) {
        finish((explicitSubHit ? "失败：指定面子区域(" + subSlotLabel + ")不可见" : "失败：指定面不可见")
            + Reach.blockedBy(pos));
        return;
      }
      if (!aim.ready(hit.getLocation())) {
        rotSettleTicks = 0;
        if (aim.timedOut()) finish("[AIM_TIMEOUT] 瞄准未收敛，未发送");
        return;
      }
      if (left && explicitSubHit && ++rotSettleTicks < 2) {
        Actions.look(hit.getLocation());
        return;
      }
      if (mc().gui.screen() != null || mc().player.containerMenu != mc().player.inventoryMenu
          || mc().player.isSpectator() || !mc().level.getWorldBorder().isWithinBounds(pos)) {
        finish("[WRONG_CONTEXT] 当前菜单、模式或边界已变化，未发送定向交互");
        return;
      }
      var held = mc().player.getItemInHand(hand);
      if (item.equals("empty_hand") ? !held.isEmpty()
          : !item.isBlank() && !Actions.match(held, item)) {
        finish("[ITEM_CHANGED] 手持物品已变化，未发送定向交互");
        return;
      }
      var state = mc().level.getBlockState(pos);
      if (left
          && !InteractionPolicy.leftTap(
              mc().gameMode.getPlayerMode() == GameType.SURVIVAL,
              mc().player.getMainHandItem().isEmpty(),
              hand == InteractionHand.MAIN_HAND ? "main" : "off",
              net.minecraft.core.registries.BuiltInRegistries.BLOCK
                  .getKey(state.getBlock())
                  .toString(),
              state.getDestroyProgress(mc().player, mc().level, pos),
              Store.config.customLeftTapPrefixes)) {
        finish("失败：非破坏左键仅支持生存空主手抽屉（Functional Storage / Storage Drawers / 自定义左键白名单）");
        return;
      }
      hadBlockItem =
          !mc().player.getItemInHand(hand).isEmpty()
              && mc().player.getItemInHand(hand).getItem()
                  instanceof net.minecraft.world.item.BlockItem;
      targetHadBlockEntity = state.hasBlockEntity();
      targetIsBed = !left && state.getBlock() instanceof net.minecraft.world.level.block.BedBlock;
      beforeSetSpawnSeq = setSpawnSeq;
      beforeBedStatusSeq = bedStatusSeq;
      BlockPos placedPos = pos.relative(face);
      outcome = InteractionOutcome.begin(pos, placedPos);
      if (explicitSubHit) outcome.recordHitPoint(targetUv.u(), targetUv.v());
      PlayerEvidence.forget(pos);
      PlayerEvidence.forget(placedPos);
      Actions.look(hit.getLocation());
      mc().player.setYHeadRot(mc().player.getYRot());
      if (mc().player.connection != null) {
        mc().player.connection.send(
            new net.minecraft.network.protocol.game.ServerboundMovePlayerPacket.Rot(
                mc().player.getYRot(), mc().player.getXRot(), mc().player.onGround(), mc().player.horizontalCollision));
      }
      MenuContext.expect(pos);
      if (left) {
        mc().gameMode.startDestroyBlock(pos, face);
        mc().gameMode.stopDestroyBlock();
      } else mc().gameMode.useItemOn(mc().player, hand, hit);
      if (!(left && sneak)) sneakHold.release();
      stage = 2;
      return;
    }
    if (stage == 2) {
      outcome.tick();
      if (++delay >= 2 && left && sneak) sneakHold.release();
      if (delay >= 2 && tryFinishBedInteraction()) return;
      if (delay < 8) return;
      if (mc().player.containerMenu != mc().player.inventoryMenu) {
        if (MenuContext.synchronizedNow()) {
          finish(
              !item.isBlank()
                      && !item.equals("empty_hand")
                      && mc().player.getItemInHand(hand).getItem()
                          instanceof net.minecraft.world.item.BlockItem
                  ? "部分完成：[MENU_OPENED_NOT_PLACED] 打开了目标菜单，不是放置成功；用place_block指定目标空格与支撑面"
                  : "成功：指定面交互打开已同步菜单；物资变化另核对");
          return;
        }
        if (delay > 100) finish("部分完成：菜单同步未完成，不重放");
        return;
      }
      stage = 3;
      sneakHold.release();
    } else {
      if (tryFinishBedInteraction()) return;
      outcome.tick();
    }
    if (!outcome.ready()) return;
    if (!left
        && !sneak
        && hadBlockItem
        && (targetHadBlockEntity || explicitSubHit)
        && outcome.placedAdjacentWithoutTargetEffect()) {
      finish(
          "部分完成：[PLACED_ADJACENT_NOT_INSERTED] 目标="
              + targetText()
              + " 未接收物品，方块被放置到相邻格 "
              + pos.relative(face).toShortString()
              + "（"
              + outcome.adjacentBlockAfter()
              + "）；不是入库成功，请核对朝向/面内坐标/抽屉空满或锁定状态；"
              + outcome.detail()
              + "；"
              + InteractionReceipt.readout(outcome.evidence())
              + "；动作只发送一次，不重放");
      return;
    }
    String evidence = outcome.detail();
    finish(
        outcome.confirmed()
            ? "成功：指定面交互已取得可复核证据；目标="
                + targetText()
                + "；手持="
                + handText()
                + "；"
                + evidence
                + "；动作只发送一次，不重放"
            : "部分完成：未确认效果；目标="
                + targetText()
                + "；手持="
                + handText()
                + "；"
                + evidence
                + "；"
                + InteractionReceipt.readout(outcome.evidence())
                + "；动作只发送一次，不重放");
  }

  /** Target position plus the requested face and optional sub-slot, for receipts. */
  private String targetText() {
    return pos.toShortString()
        + "/"
        + face.getName()
        + (subSlotLabel.isBlank() ? "" : "@" + subSlotLabel);
  }

  /** Actual held item after the interaction, for receipts. */
  private String handText() {
    var stack = mc().player.getItemInHand(hand);
    String name =
        stack.isEmpty()
            ? "空手"
            : net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(stack.getItem())
                    .toString()
                + "×"
                + stack.getCount();
    return name + (hand == InteractionHand.OFF_HAND ? "(副手)" : "");
  }

  /** Navigation failures keep the target and the stance-candidate diagnosis. */
  private String navFailure() {
    String candidates = nav.candidateReport();
    return "失败：无法到达交互站位；目标="
        + targetText()
        + "；"
        + nav.error()
        + (candidates.isEmpty() || nav.error().contains("candidates=") ? "" : "；" + candidates);
  }

  @Override
  void stop() {
    sneakHold.release();
    nav.stop();
    if (prepare != null) prepare.stop();
    super.stop();
  }
}
