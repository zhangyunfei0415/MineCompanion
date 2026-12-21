package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * Client crosshair inspection and single-dispatch targeted interaction (blocks, entities, or held
 * item in air) without triggering multiplexed {@code KeyMapping} bindings or blind replays.
 */
public final class CrosshairUseJob extends Actions.Job {
  private final InteractionHand hand;
  private final String filter;
  private final String mode;
  private final String expectedType;
  private final String expectedTarget;
  private final int holdTicks;
  private final int verifyTicks;
  private final int oldSlot;
  private final String boundDimension;
  private final CrosshairContext.HitFingerprint boundTarget;
  private final InventorySession initial = new InventorySession(false);
  private final InventorySession verify = new InventorySession(false);

  private InventoryMove prepare;
  private boolean baselineReady;
  private boolean dispatched;
  private boolean holdActive;
  private int phase; // 0=prepare/verify/dispatch, 1=holding, 2=post-verify
  private int held;
  private int verifyWaited;
  private ItemStack beforeHeld = ItemStack.EMPTY;
  private int beforeVehicleId = -1;
  private BlockPos beforeBlockPos;
  private BlockState beforeBlockState;
  private String interactionResult = "";
  private String screenBeforeClose = "";

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public CrosshairUseJob(JsonObject a, Consumer<String> done) {
    super(done);
    String handArg = a.has("hand") ? a.get("hand").getAsString().strip().toLowerCase(Locale.ROOT) : "main";
    this.hand =
        switch (handArg) {
          case "main" -> InteractionHand.MAIN_HAND;
          case "off" -> InteractionHand.OFF_HAND;
          default -> throw new IllegalArgumentException("[INVALID_ARGUMENT] hand须为 main/off");
        };
    this.filter = a.has("item") && !a.get("item").isJsonNull() ? a.get("item").getAsString().strip() : "*";
    this.mode = a.has("mode") ? a.get("mode").getAsString().strip().toLowerCase(Locale.ROOT) : "tap";
    if (!this.mode.equals("tap") && !this.mode.equals("hold")) {
      throw new IllegalArgumentException("[INVALID_ARGUMENT] mode须为 tap/hold");
    }
    this.holdTicks =
        this.mode.equals("tap") ? 1 : InputPolicy.ticks(SkillCatalog.bounded(a, "ticks", 20, 1, 200));
    this.verifyTicks = SkillCatalog.bounded(a, "verify_ticks", 3, 0, 20);
    this.expectedType =
        a.has("expected_type") && !a.get("expected_type").isJsonNull()
            ? a.get("expected_type").getAsString().strip().toLowerCase(Locale.ROOT)
            : "any";
    this.expectedTarget =
        a.has("expected_target") && !a.get("expected_target").isJsonNull()
            ? a.get("expected_target").getAsString().strip()
            : "";
    var mc = mc();
    if (mc.level == null || mc.player == null || mc.gameMode == null) {
      throw new IllegalArgumentException("[WRONG_CONTEXT] 请先进入当前世界");
    }
    this.oldSlot = mc.player.getInventory().getSelectedSlot();
    this.boundDimension = mc.level.dimension().identifier().toString();
    this.boundTarget = captureFingerprint(mc);
    String precheck =
        CrosshairContext.verifyPreconditions(
            expectedType,
            expectedTarget,
            boundTarget,
            mc.gui.screen() != null,
            companionUiOpen(mc),
            Agent.paused,
            GameInputJob.injecting,
            Companion.inputFocusPermitted());
    if (!precheck.isBlank()) {
      throw new IllegalArgumentException(precheck);
    }
  }

  public static JsonObject inspect() {
    var mc = mc();
    JsonObject out = new JsonObject();
    if (mc.level == null || mc.player == null) {
      out.addProperty("available", false);
      out.addProperty("error", "[WRONG_CONTEXT] 当前未进入世界");
      return out;
    }
    out.addProperty("available", true);
    String dim = mc.level.dimension().identifier().toString();
    out.addProperty("dimension", dim);
    CrosshairContext.HitFingerprint fp = captureFingerprint(mc);
    out.addProperty("hit_type", fp.hitType());
    out.addProperty("coordinate_space", fp.coordinateSpace());
    out.addProperty("world_action_safe", CrosshairContext.allowsWorldCoordinateActions(fp.coordinateSpace()));
    out.addProperty("crosshair_fingerprint", fp.shortHash());
    HitResult hr = mc.hitResult;
    if (hr instanceof BlockHitResult bhr && hr.getType() == HitResult.Type.BLOCK) {
      BlockPos pos = bhr.getBlockPos();
      boolean loaded = mc.level.hasChunkAt(pos);
      BlockState state = loaded ? mc.level.getBlockState(pos) : null;
      out.addProperty("block_id", fp.blockId());
      if (state != null) {
        out.addProperty("block_name", state.getBlock().getName().getString());
        out.addProperty("block_state", BlueprintBuildJob.extractProperties(state).toString());
      }
      out.addProperty("chunk_loaded", loaded);
      out.add("pos", intArray(pos.getX(), pos.getY(), pos.getZ()));
      out.addProperty("face", fp.face());
      var loc = bhr.getLocation();
      out.add("hit_pos", doubleArray(loc.x, loc.y, loc.z));
      out.add(
          "local_hit",
          doubleArray(loc.x - pos.getX(), loc.y - pos.getY(), loc.z - pos.getZ()));
      out.addProperty(
          "distance_from_player",
          Math.sqrt(mc.player.distanceToSqr(loc.x, loc.y, loc.z)));
      if (!CrosshairContext.allowsWorldCoordinateActions(fp.coordinateSpace())) {
        out.addProperty(
            "subspace_warning",
            "命中坐标疑似子空间/船坞局部坐标系，禁止送往 go_to/game_command/blueprint_capture/blueprint_build；可直接用 use_crosshair 交互。");
      }
    } else if (hr instanceof EntityHitResult ehr) {
      Entity e = ehr.getEntity();
      out.addProperty("entity_id", e.getId());
      out.addProperty("entity_type", fp.entityType());
      out.addProperty("entity_name", e.getDisplayName().getString());
      out.add("entity_pos", doubleArray(e.getX(), e.getY(), e.getZ()));
      var loc = ehr.getLocation();
      out.add("hit_pos", doubleArray(loc.x, loc.y, loc.z));
      out.addProperty("distance_from_player", mc.player.distanceTo(e));
    }
    out.add("main_hand", Actions.item(mc.player.getMainHandItem()));
    out.add("off_hand", Actions.item(mc.player.getItemInHand(InteractionHand.OFF_HAND)));
    out.addProperty("passenger", mc.player.isPassenger());
    if (mc.player.getVehicle() != null) {
      out.addProperty(
          "vehicle_type",
          BuiltInRegistries.ENTITY_TYPE.getKey(mc.player.getVehicle().getType()).toString());
      out.addProperty("vehicle_id", mc.player.getVehicle().getId());
    }
    out.addProperty("screen_open", mc.gui.screen() != null);
    if (mc.gui.screen() != null) {
      out.addProperty("screen_title", mc.gui.screen().getTitle().getString());
      out.addProperty("screen_class", mc.gui.screen().getClass().getName());
    }
    out.addProperty("companion_ui_open", companionUiOpen(mc));
    out.addProperty("focus_permitted", Companion.inputFocusPermitted());
    return out;
  }

  private static CrosshairContext.HitFingerprint captureFingerprint(Minecraft mc) {
    if (mc == null || mc.level == null || mc.player == null) {
      return new CrosshairContext.HitFingerprint("NONE", "", "unknown", 0, 0, 0, "", "", null, "");
    }
    String dim = mc.level.dimension().identifier().toString();
    HitResult hr = mc.hitResult;
    if (hr instanceof BlockHitResult bhr && hr.getType() == HitResult.Type.BLOCK) {
      BlockPos pos = bhr.getBlockPos();
      String blockId =
          mc.level.hasChunkAt(pos)
              ? BuiltInRegistries.BLOCK.getKey(mc.level.getBlockState(pos).getBlock()).toString()
              : "unloaded";
      String space =
          CrosshairContext.classifyCoordinateSpace(
              pos.getX() + 0.5,
              pos.getY() + 0.5,
              pos.getZ() + 0.5,
              mc.player.getX(),
              mc.player.getY(),
              mc.player.getZ(),
              16.0);
      return new CrosshairContext.HitFingerprint(
          "BLOCK",
          dim,
          space,
          pos.getX(),
          pos.getY(),
          pos.getZ(),
          blockId,
          bhr.getDirection().getName(),
          null,
          "");
    }
    if (hr instanceof EntityHitResult ehr) {
      Entity e = ehr.getEntity();
      String space =
          CrosshairContext.classifyCoordinateSpace(
              e.getX(),
              e.getY(),
              e.getZ(),
              mc.player.getX(),
              mc.player.getY(),
              mc.player.getZ(),
              16.0);
      return new CrosshairContext.HitFingerprint(
          "ENTITY",
          dim,
          space,
          e.getBlockX(),
          e.getBlockY(),
          e.getBlockZ(),
          "",
          "",
          e.getId(),
          BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString());
    }
    return new CrosshairContext.HitFingerprint("MISS", dim, "none", 0, 0, 0, "", "", null, "");
  }

  private static boolean companionUiOpen(Minecraft mc) {
    return WatchMode.active()
        || LocalDialogue.editing
        || mc.gui.screen() instanceof WorkbenchScreen
        || mc.gui.screen() instanceof WorkbenchRecoveryScreen;
  }

  private ItemStack currentHandStack(Minecraft mc) {
    return mc.player.getItemInHand(hand);
  }

  @Override
  void tick() {
    var mc = mc();
    if (++ticks > 300) {
      releaseUseIfNeeded();
      finish(receipt("timeout", "[USE_TIMEOUT] 准星交互超时已停止；不会重复点击"));
      return;
    }
    if (mc.level == null || mc.player == null || mc.gameMode == null) {
      releaseUseIfNeeded();
      finish(receipt("aborted", "[WRONG_CONTEXT] 世界连接已断开"));
      return;
    }
    if (!boundDimension.equals(mc.level.dimension().identifier().toString())) {
      releaseUseIfNeeded();
      finish(receipt("aborted", "[WRONG_CONTEXT] 维度已变化"));
      return;
    }
    if (phase == 0) {
      if (prepare != null) {
        int r = prepare.tick();
        if (r < 0) {
          finish(receipt("failed", prepare.error));
          return;
        }
        if (r == 0) return;
        if (hand == InteractionHand.MAIN_HAND) mc.player.getInventory().setSelectedSlot(prepare.readySlot);
        prepare = null;
      }
      boolean anyItem = filter.equals("*") || filter.isBlank();
      if (!anyItem && !Actions.match(currentHandStack(mc), filter)) {
        prepare =
            new InventoryMove(
                s -> Actions.match(s, filter),
                hand == InteractionHand.MAIN_HAND ? "hotbar" : "offhand",
                -1);
        return;
      }
      if (anyItem && currentHandStack(mc).isEmpty() && "MISS".equals(boundTarget.hitType())) {
        finish(receipt("failed", "[EMPTY_HAND] 朝空气使用时目标手不能为空"));
        return;
      }
      if (!baselineReady) {
        int r = initial.tick();
        if (r < 0) {
          finish(receipt("failed", initial.error));
          return;
        }
        if (r == 0) return;
        initial.close();
        baselineReady = true;
      }
      CrosshairContext.HitFingerprint live = captureFingerprint(mc);
      String pre =
          CrosshairContext.verifyPreconditions(
              expectedType,
              expectedTarget,
              live,
              mc.gui.screen() != null,
              companionUiOpen(mc),
              Agent.paused,
              GameInputJob.injecting,
              Companion.inputFocusPermitted());
      if (!pre.isBlank()) {
        finish(receipt("blocked_before_dispatch", pre));
        return;
      }
      String drift = CrosshairContext.verifyDrift(boundTarget, live);
      if (!drift.isBlank()) {
        finish(receipt("drifted_before_dispatch", drift));
        return;
      }

      beforeHeld = currentHandStack(mc).copy();
      beforeVehicleId = mc.player.getVehicle() == null ? -1 : mc.player.getVehicle().getId();
      if ("BLOCK".equals(live.hitType())) {
        beforeBlockPos = new BlockPos(live.blockX(), live.blockY(), live.blockZ());
        if (mc.level.hasChunkAt(beforeBlockPos)) {
          beforeBlockState = mc.level.getBlockState(beforeBlockPos);
        }
      }

      InteractionResult res = dispatchSingleInteraction(mc);
      dispatched = true;
      interactionResult = interactionName(res);
      if (mc.gui.screen() != null) {
        screenBeforeClose = mc.gui.screen().getTitle().getString();
      }
      if ("hold".equals(mode) && mc.player.isUsingItem() && mc.gui.screen() == null) {
        holdActive = true;
        phase = 1;
        Actions.status = "准星交互 · 维持使用";
        return;
      }
      phase = 2;
      Actions.status = "准星交互 · 等待结果";
      return;
    }

    if (phase == 1) {
      if (mc.gui.screen() != null || Agent.paused || GameInputJob.injecting || !Companion.inputFocusPermitted()) {
        releaseUseIfNeeded();
        finish(receipt("interrupted", "[INPUT_INTERRUPTED] 维持使用被界面、暂停或失焦打断，已释放"));
        return;
      }
      if (!mc.player.isUsingItem() || ++held >= holdTicks) {
        releaseUseIfNeeded();
        phase = 2;
        return;
      }
      return;
    }

    if (mc.gui.screen() != null) {
      finish(receipt("executed", ""));
      return;
    }
    int r = verify.tick();
    if (r < 0) {
      finish(receipt("partial", verify.error));
      return;
    }
    if (r == 0) return;
    if (verifyWaited < verifyTicks) {
      verifyWaited++;
      return;
    }
    verify.close();
    finish(receipt("executed", ""));
  }

  private InteractionResult dispatchSingleInteraction(Minecraft mc) {
    HitResult hr = mc.hitResult;
    InteractionResult res;
    if ("hold".equals(mode) && (!beforeHeld.isEmpty()) && (hr == null || hr.getType() == HitResult.Type.MISS)) {
      res = mc.gameMode.useItem(mc.player, hand);
      if (res.consumesAction()) mc.player.swing(hand);
      return res;
    }
    if (hr instanceof BlockHitResult bhr && hr.getType() == HitResult.Type.BLOCK) {
      res = mc.gameMode.useItemOn(mc.player, hand, bhr);
      if (res.consumesAction()) {
        mc.player.swing(hand);
        return res;
      }
      if (!beforeHeld.isEmpty() && ("any".equals(expectedType) || expectedType.isBlank())) {
        InteractionResult fallback = mc.gameMode.useItem(mc.player, hand);
        if (fallback.consumesAction()) mc.player.swing(hand);
        return fallback;
      }
      return res;
    }
    if (hr instanceof EntityHitResult ehr) {
      res = mc.gameMode.interact(mc.player, ehr.getEntity(), ehr, hand);
      if (res.consumesAction()) {
        mc.player.swing(hand);
        return res;
      }
      if (!beforeHeld.isEmpty() && ("any".equals(expectedType) || expectedType.isBlank())) {
        InteractionResult fallback = mc.gameMode.useItem(mc.player, hand);
        if (fallback.consumesAction()) mc.player.swing(hand);
        return fallback;
      }
      return res;
    }
    res = mc.gameMode.useItem(mc.player, hand);
    if (res.consumesAction()) mc.player.swing(hand);
    return res;
  }

  private static String interactionName(InteractionResult res) {
    if (res == null || res == InteractionResult.PASS) return "PASS";
    if (res == InteractionResult.SUCCESS) return "SUCCESS";
    if (res == InteractionResult.SUCCESS_SERVER) return "SUCCESS_SERVER";
    if (res == InteractionResult.CONSUME) return "CONSUME";
    if (res == InteractionResult.FAIL) return "FAIL";
    if (res == InteractionResult.TRY_WITH_EMPTY_HAND) return "TRY_WITH_EMPTY_HAND";
    return res.consumesAction() ? "SUCCESS" : "PASS";
  }

  private void releaseUseIfNeeded() {
    if (!holdActive) return;
    holdActive = false;
    var mc = mc();
    if (mc.player != null && mc.gameMode != null && mc.player.isUsingItem()) {
      mc.gameMode.releaseUsingItem(mc.player);
    }
  }

  private String receipt(String status, String error) {
    var mc = mc();
    JsonObject out = new JsonObject();
    out.addProperty("status", status);
    out.addProperty("executed", dispatched);
    out.addProperty("single_dispatch", true);
    out.addProperty("replay_safe", false);
    if (error != null && !error.isBlank()) out.addProperty("error", error);
    if (!interactionResult.isBlank()) out.addProperty("interaction_result", interactionResult);
    out.add("bound_target", boundTarget.toJson());
    CrosshairContext.HitFingerprint afterFp =
        mc.level != null && mc.player != null ? captureFingerprint(mc) : null;
    if (afterFp != null) out.add("after_target", afterFp.toJson());
    out.addProperty("hand", hand == InteractionHand.MAIN_HAND ? "main" : "off");
    if (!beforeHeld.isEmpty()) out.add("held_before", Actions.item(beforeHeld));
    if (mc.player != null) {
      ItemStack afterHeld = currentHandStack(mc);
      out.add("held_after", Actions.item(afterHeld));
      boolean heldChanged =
          (beforeHeld.isEmpty() != afterHeld.isEmpty())
              || (!beforeHeld.isEmpty()
                  && (beforeHeld.getCount() != afterHeld.getCount()
                      || !NeoItemCompat.isSameItemSameTags(beforeHeld, afterHeld)));
      out.addProperty("held_changed", heldChanged);
      int afterVehicleId = mc.player.getVehicle() == null ? -1 : mc.player.getVehicle().getId();
      out.addProperty("vehicle_mounted", beforeVehicleId != afterVehicleId && afterVehicleId >= 0);
      out.addProperty("vehicle_dismounted", beforeVehicleId >= 0 && afterVehicleId != beforeVehicleId);
      if (mc.player.getVehicle() != null) {
        out.addProperty(
            "vehicle_type",
            BuiltInRegistries.ENTITY_TYPE.getKey(mc.player.getVehicle().getType()).toString());
      }
    }
    if (beforeBlockPos != null && beforeBlockState != null && mc.level != null && mc.level.hasChunkAt(beforeBlockPos)) {
      BlockState afterState = mc.level.getBlockState(beforeBlockPos);
      boolean changed = !Objects.equals(beforeBlockState, afterState);
      out.addProperty("block_state_changed", changed);
      if (changed) {
        out.addProperty(
            "after_block_id",
            BuiltInRegistries.BLOCK.getKey(afterState.getBlock()).toString());
      }
    }
    out.addProperty("screen_opened", mc.gui.screen() != null);
    if (mc.gui.screen() != null) {
      out.addProperty("screen_title", mc.gui.screen().getTitle().getString());
      out.addProperty("screen_class", mc.gui.screen().getClass().getName());
    } else if (!screenBeforeClose.isBlank()) {
      out.addProperty("screen_title", screenBeforeClose);
    }
    return out.toString();
  }

  @Override
  void stop() {
    releaseUseIfNeeded();
    if (prepare != null) prepare.stop();
    initial.close();
    verify.close();
    if (!dispatched && mc().player != null) mc().player.getInventory().setSelectedSlot(oldSlot);
    super.stop();
  }

  @Override
  String interrupted() {
    releaseUseIfNeeded();
    return receipt("interrupted", "[INTERRUPTED] 准星交互已中止；未重放点击，请先 inspect_crosshair");
  }

  private static JsonArray intArray(int x, int y, int z) {
    JsonArray a = new JsonArray();
    a.add(x);
    a.add(y);
    a.add(z);
    return a;
  }

  private static JsonArray doubleArray(double x, double y, double z) {
    JsonArray a = new JsonArray();
    a.add(x);
    a.add(y);
    a.add(z);
    return a;
  }
}
