package dev.mibao.companion;

import com.google.gson.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.*;
import net.minecraft.world.phys.*;

public final class Actions {
  public static Job job;
  public static TransferReceipt lastTransfer;
  public static String status = "待命";

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public abstract static class Job {
    final long epoch = Agent.epoch;
    final Consumer<String> done;
    int ticks;
    boolean managed;
    boolean awaitingChild;
    Job parentJob;
    boolean owns(Job current) {
      for (Job p = current; p != null; p = p.parentJob) if (p == this) return true;
      return false;
    }
    private long childToken;
    private String deferredChildResult;
    private Consumer<String> deferredChildContinuation;
    final String dimension = mc().level.dimension().identifier().toString();
    final net.minecraft.client.multiplayer.ClientLevel world = mc().level;
    final String scope = Store.scope();

    Job(Consumer<String> d) {
      done = d;
    }

    abstract void tick();

    boolean allowedDuringRecovery() {
      return false;
    }

    void child(String tool, JsonObject args, Consumer<String> continuation) {
      if (job != this || awaitingChild) return;
      long token = ++childToken;
      awaitingChild = true;
      job = null;
      Agent.executeChild(
          this,
          tool,
          args,
          result -> {
            if (token != childToken) return;
            awaitingChild = false;
            if (epoch != Agent.epoch
                || !Agent.enabled
                || mc().level != world
                || !scope.equals(Store.scope())
                || !acceptsChildResult()) return;
            if (job != null && job != this) return;
            if (Agent.paused) {
              deferredChildResult = result;
              deferredChildContinuation = continuation;
              job = this;
              return;
            }
            job = this;
            continuation.accept(result);
          });
      bindChild();
    }

    void childJob(Job subJob, Consumer<String> continuation) {
      if (job != this || awaitingChild || subJob == null) return;
      long token = ++childToken;
      awaitingChild = true;
      subJob.parentJob = this;
      subJob.managed = true;
      job = subJob;
      subJob.doneHook =
          result -> {
            if (token != childToken) return;
            awaitingChild = false;
            if (epoch != Agent.epoch
                || !Agent.enabled
                || mc().level != world
                || !scope.equals(Store.scope())
                || !acceptsChildResult()) return;
            if (job != null && job != this && job != subJob) return;
            if (Agent.paused) {
              deferredChildResult = result;
              deferredChildContinuation = continuation;
              job = this;
              return;
            }
            job = this;
            continuation.accept(result);
          };
    }

    Consumer<String> doneHook;

    void bindChild() {
      if (awaitingChild && job != null && job != this && job.parentJob == null && !job.owns(this))
        job.parentJob = this;
    }

    boolean acceptsDeferredDispatch() {
      if (!awaitingChild || job != null || epoch != Agent.epoch || Agent.paused
          || world != mc().level || !scope.equals(Store.scope())) return false;
      for (Job p = this; p != null; p = p.parentJob) {
        if (p instanceof MaterialPrepJob && !p.acceptsChildResult()) return false;
      }
      return true;
    }

    boolean acceptsChildResult() {
      return true;
    }

    void stop() {
      deferredChildResult = null;
      deferredChildContinuation = null;
      Navigator.release();
      if (mc().player != null && mc().gameMode != null) mc().gameMode.stopDestroyBlock();
    }

    String interrupted() {
      return "";
    }

    void finish(String text) {
      Consumer<String> targetDone = doneHook != null ? doneHook : done;
      if (managed) {
        stop();
        if (job == this) job = parentJob;
        if (epoch == Agent.epoch && mc().level == world && scope.equals(Store.scope()))
          targetDone.accept(text);
        return;
      }
      if (job != this) return;
      stop();
      if (job == this) {
        job = null;
        status = ActionSummary.describe(text);
        if (epoch == Agent.epoch && mc().level == world && scope.equals(Store.scope()))
          targetDone.accept(text);
      }
    }
  }

  public static void cancel() {
    RollbackJob.recordingSuppressed = false;
    try {
      MiningExpedition.cancelActive();
      AgentPointer.clear();
      var interrupted = job;
      MaterialPrepJob.onCancel(interrupted);
      if (interrupted != null) {
        String message;
        try {
          message = interrupted.interrupted();
        } catch (RuntimeException e) {
          message = "动作已停止；现场证据读取失败，请重新观察。";
        } finally {
          interrupted.stop();
        }
        if (!message.isBlank()) Companion.notifyUser(message);
      }
    } finally {
      job = null;
      Navigator.release();
      status = "已停止";
    }
  }

  public static void tick() {
    if (job == null) return;
    if (mc().player == null
        || mc().level == null
        || job.epoch != Agent.epoch
        || mc().level != job.world
        || !job.scope.equals(Store.scope())) {
      cancel();
      return;
    }
    if (!job.dimension.equals(mc().level.dimension().identifier().toString())) {
      job.finish("失败：维度已切换，旧动作作废，请重新观察。");
      return;
    }
    if (mc().player.isDeadOrDying()) {
      DeathRecovery.tick();
      return;
    }
    if (SurvivalPolicy.blocked(
            mc().player.getHealth(),
            SurvivalPolicy.critical(mc().player.getMaxHealth()),
            Store.config.testIgnoreLowHealth)
        && !HealthRecovery.active()
        && !HealthRecovery.preservesActiveJob(job)) {
      job.finish("失败：[RECOVERY_REQUIRED] 生命偏低，停止当前作业，先观察并恢复。");
      return;
    }
    if (Agent.paused) {
      NavigationEngine.cancelActive("AI已暂停");
      if (job instanceof UseHandJob use) use.suspend();
      if (job instanceof TerraformJob tf) tf.onExternalPause();
      if (job instanceof GameInputJob) job.finish("输入已中断并释放：AI已暂停，请重新观察。");
      Navigator.release();
      return;
    }
    if (Panel.managing(mc().gui.screen())) {
      NavigationEngine.cancelActive("进入伙伴面板");
      if (job instanceof GameInputJob) job.finish("输入已中断并释放：进入伙伴面板，不自动续按。");
      Navigator.release();
      return;
    }
    Job current = job;
    if (current.deferredChildContinuation != null) {
      var cont = current.deferredChildContinuation;
      String res = current.deferredChildResult;
      current.deferredChildContinuation = null;
      current.deferredChildResult = null;
      try {
        cont.accept(res);
      } catch (Exception e) {
        if (job == current)
          current.finish(
              "失败：" + e.getClass().getSimpleName() + " " + Rules.clean(e.getMessage(), 160));
      }
      return;
    }
    try {
      current.tick();
    } catch (Exception e) {
      if (job == current)
        current.finish(
            "失败：" + e.getClass().getSimpleName() + " " + Rules.clean(e.getMessage(), 160));
    }
  }

  public static JsonObject observe() {
    return observation(true);
  }

  public static JsonObject compact() {
    var o = new JsonObject();
    var p = mc().player;
    o.addProperty("build", BuildInfo.ID);
    o.addProperty("epoch", Agent.epoch);
    o.addProperty("epoch_reason", Agent.lastEpochReason);
    o.add("cooperation", Cooperation.view());
    o.addProperty("connected", p != null);
    if (p == null) return o;
    o.addProperty("server_scope", Store.scope());
    o.addProperty("dimension", mc().level.dimension().identifier().toString());
    o.addProperty("x", p.getX());
    o.addProperty("y", p.getY());
    o.addProperty("z", p.getZ());
    o.addProperty("job", status);
    int freeSlots = 0;
    for (int i = 0; i < p.getInventory().getNonEquipmentItems().size(); i++) {
      if (p.getInventory().getNonEquipmentItems().get(i).isEmpty()) freeSlots++;
    }
    o.addProperty("free_inventory_slots", freeSlots);
    WorldTimeTracker.append(o);
    if (p.fishing != null) {
      var fishing = new JsonObject();
      fishing.addProperty("hook_id", p.fishing.getId());
      fishing.addProperty("void_locked", VoidFishingCompat.isHookLockedOnVoid(p.fishing));
      Boolean biting = FishingSignal.biting(p.fishing);
      if (biting != null) fishing.addProperty("biting", biting);
      o.add("fishing", fishing);
    }
    o.add("menu_summary", menuSummary());
    o.addProperty("details", "inspect_menu offset/limit; inspect_gui; observe compact=false");
    return o;
  }

  public static JsonObject menuSummary() {
    var o = new JsonObject();
    var m = mc().player.containerMenu;
    int slots = 0, empty = 0;
    for (var s : m.slots)
      if (!PlayerSlots.isPlayer(s, mc().player.getInventory())) {
        slots++;
        if (!s.hasItem()) empty++;
      }
    o.addProperty("menu_id", m.containerId);
    o.addProperty("total_slots", m.slots.size());
    o.addProperty("container_slots", slots);
    o.addProperty("container_empty", empty);
    o.addProperty("sync", MenuContext.syncStatus());
    o.add("cursor", item(m.getCarried()));
    return o;
  }

  public static JsonObject snapshot() {
    return observation(false);
  }

  private static JsonObject observation(boolean capture) {
    JsonObject o = new JsonObject();
    o.addProperty("build", BuildInfo.ID);
    o.addProperty("environment", EnvironmentKey.current());
    var p = mc().player;
    if (p == null) {
      o.addProperty("connected", false);
      return o;
    }
    o.add("runtime_stats", RuntimeStats.snapshot());
    o.add("client_debug", ClientDebug.inspect(null));
    o.add("execution_plan", ProgressBoard.snapshot());
    o.addProperty("game_mode", mc().gameMode.getPlayerMode().getName());
    o.addProperty("command_permission_level_2", p.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER));
    o.addProperty("connected", true);
    o.addProperty("epoch", Agent.epoch);
    o.addProperty("driver", Store.config.driver);
    o.addProperty("watching", WatchMode.active());
    o.addProperty("combat", HuntJob.detail);
    o.addProperty("server_scope", Store.scope());
    o.addProperty("dimension", mc().level.dimension().identifier().toString());
    o.addProperty("yaw", p.getYRot());
    o.addProperty("pitch", p.getXRot());
    o.addProperty("on_ground", p.onGround());
    o.add(
        "velocity",
        Store.GSON.toJsonTree(
            new double[] {p.getDeltaMovement().x, p.getDeltaMovement().y, p.getDeltaMovement().z}));
    o.addProperty("x", p.getX());
    o.addProperty("y", p.getY());
    o.addProperty("z", p.getZ());
    o.addProperty("health", p.getHealth());
    o.addProperty("max_health", p.getMaxHealth());
    o.addProperty("food", p.getFoodData().getFoodLevel());
    WorldTimeTracker.append(o);
    o.addProperty("job", ActionSummary.describe(status));
    o.add("local_execution", LocalExecutor.observe());
    JsonArray inv = new JsonArray();
    for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
      ItemStack s = p.getInventory().getItem(i);
      if (!s.isEmpty()) {
        JsonObject v = item(s);
        v.addProperty("inventory_slot", i);
        inv.add(v);
      }
    }
    o.add("inventory", inv);
    o.add("inventory_memory", InventoryMemory.summary());
    JsonArray slots = new JsonArray();
    var menu = p.containerMenu;
    for (int i = 0; i < Math.min(menu.slots.size(), 96); i++) slots.add(describeSlot(i));
    o.add("menu_slots", slots);
    o.add("menu_summary", menuSummary());
    o.addProperty("menu_slot_count", menu.slots.size());
    o.addProperty("menu_slots_truncated", menu.slots.size() > 96);
    o.add("controls", PlayerControls.context());
    o.addProperty("container_open", menu != p.inventoryMenu);
    o.addProperty("menu_type", menu.getClass().getName());
    o.addProperty("screen", mc().gui.screen() == null ? "world" : mc().gui.screen().getTitle().getString());
    o.addProperty("menu_id", menu.containerId);
    o.addProperty("menu_state_id", menu.getStateId());
    o.addProperty("menu_kind", MenuContext.kind());
    o.add("cursor_stack", item(menu.getCarried()));
    // A passive observe must not revoke the newest click view; only inspect_menu/inspect_gui
    // capture, so the model can finish its turn before clicking.
    o.addProperty("view_id", capture ? MenuContext.view() : -1);
    o.addProperty("menu_sync", MenuContext.syncStatus());
    o.addProperty("receipt_tap_attached", ClientEvidence.attached());
    if (MenuContext.source() != null)
      o.addProperty(
          "menu_source",
          WorldMemory.key(
              mc().level.dimension().identifier().toString(),
              MenuContext.source().getX(),
              MenuContext.source().getY(),
              MenuContext.source().getZ()));
    if (mc().hitResult instanceof BlockHitResult h) {
      var hp = h.getBlockPos();
      o.addProperty("looking_block", mc().level.getBlockState(hp).getBlock().getDescriptionId());
      o.add(
          "looking_position",
          Store.GSON.toJsonTree(new int[] {hp.getX(), hp.getY(), hp.getZ()}));
      String space =
          CrosshairContext.classifyCoordinateSpace(
              hp.getX() + 0.5,
              hp.getY() + 0.5,
              hp.getZ() + 0.5,
              mc().player.getX(),
              mc().player.getY(),
              mc().player.getZ(),
              16.0);
      o.addProperty("looking_coordinate_space", space);
      if (!CrosshairContext.allowsWorldCoordinateActions(space)) {
        o.addProperty(
            "looking_subspace_warning",
            "疑似子空间/船坞局部坐标，禁止送往 go_to/game_command/blueprint；可直接用 use_crosshair 交互。");
      }
    } else if (mc().hitResult instanceof EntityHitResult ehr) {
      var ent = ehr.getEntity();
      JsonObject eo = new JsonObject();
      eo.addProperty("id", ent.getId());
      eo.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(ent.getType()).toString());
      eo.addProperty("name", ent.getDisplayName().getString());
      o.add("looking_entity", eo);
    }
    Perception.append(o);
    WorldSense.appendEntities(o);
    o.add("dynamic_scene", DynamicScene.inspect());
    o.add("permissions", PermissionView.current());
    o.add("world_objects_nearby", WorldSense.query("", "all", 32, 8));
    o.add("places", Store.GSON.toJsonTree(Store.data.places));
    o.add("recent_chat", ChatBuffer.recentJson(Store.scope(), 10));
    o.add("visual_assistance", VisualAssist.context());
    return o;
  }

  public static JsonObject item(ItemStack s) {
    JsonObject o = new JsonObject();
    o.addProperty("id", BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
    o.addProperty("count", s.getCount());
    if (!s.isEmpty()) {
      o.addProperty("name", s.getHoverName().getString());
      o.addProperty("fingerprint", WorldSense.fingerprint(s));
      var dur = ToolDurabilityPolicy.inspectStack(s);
      if (dur != null) {
        o.addProperty("damage", dur.damage());
        o.addProperty("max_damage", dur.maxDamage());
        o.addProperty("remaining", dur.remaining());
        o.addProperty("durability_pct", dur.durabilityPct());
        if (dur.lowWarning()) o.addProperty("low_durability", true);
        if (dur.criticalStop()) o.addProperty("critical_durability", true);
      }
      if (NeoItemCompat.hasTag(s)) o.addProperty("nbt", NeoItemCompat.tagString(s, 1800));
    }
    return o;
  }

  public static JsonArray lowDurabilityTools() {
    JsonArray arr = new JsonArray();
    var p = mc().player;
    if (p == null) return arr;
    for (int i = 0; i < 36; i++) {
      ItemStack s = p.getInventory().getItem(i);
      var dur = ToolDurabilityPolicy.inspectStack(s);
      if (dur == null || !dur.lowWarning()) continue;
      JsonObject v = new JsonObject();
      v.addProperty("slot", i);
      v.addProperty("id", BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
      v.addProperty("name", s.getHoverName().getString());
      v.addProperty("damage", dur.damage());
      v.addProperty("max_damage", dur.maxDamage());
      v.addProperty("remaining", dur.remaining());
      v.addProperty("durability_pct", dur.durabilityPct());
      v.addProperty("critical_durability", dur.criticalStop());
      arr.add(v);
    }
    return arr;
  }

  private static JsonObject describeSlot(int i) {
    var p = mc().player;
    var slot = p.containerMenu.slots.get(i);
    JsonObject v = item(slot.getItem());
    v.addProperty("menu_slot", i);
    boolean isPlayer = PlayerSlots.isPlayer(slot, p.getInventory());
    int playerIdx = isPlayer ? PlayerSlots.slotIndex(slot, p.getInventory()) : -1;
    v.addProperty(
        "role",
        isPlayer
            ? (playerIdx >= 0 && playerIdx <= 40
                ? "player_"
                    + InventoryLayout.role(InventoryLayout.menuSlot(playerIdx))
                : "player_extra")
            : MenuRefresh.role(i));
    v.addProperty("player_inventory", isPlayer);
    v.addProperty("container_slot", slot.getContainerSlot());
    v.addProperty("x", slot.x);
    v.addProperty("y", slot.y);
    v.addProperty("slot_class", slot.getClass().getName());
    if (mc().gui.screen()
        instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?> screen) {
      int x = screen.getGuiLeft() + slot.x + 8, y = screen.getGuiTop() + slot.y + 8;
      v.addProperty("gui_x", x);
      v.addProperty("gui_y", y);
      v.addProperty("coordinate_space", "logical_gui_absolute; x/y remain container_local");
      v.addProperty(
          "visible", slot.isActive() && x >= 0 && y >= 0 && x < screen.width && y < screen.height);
    }
    v.addProperty("can_pickup", slot.mayPickup(p));
    v.addProperty("max_stack", slot.getMaxStackSize());
    if (Store.config.wirelessTerminalAdapt && !isPlayer) {
      String semId = "";
      try {
        Object sem =
            p.containerMenu
                .getClass()
                .getMethod("getSlotSemantic", net.minecraft.world.inventory.Slot.class)
                .invoke(p.containerMenu, slot);
        if (sem != null) semId = String.valueOf(sem.getClass().getMethod("id").invoke(sem));
      } catch (Throwable ignored) {
      }
      var st = slot.getItem();
      var probed =
          ContainerCapabilityProbe.classifySlot(
              new ContainerCapabilityProbe.SlotDescriptor(
                  i,
                  slot.getClass().getName(),
                  semId,
                  false,
                  slot.getContainerSlot(),
                  slot.mayPickup(p),
                  slot.mayPlace(st),
                  st.getCount(),
                  Math.max(1, st.getMaxStackSize())));
      v.addProperty("slot_role_probed", probed.name().toLowerCase(Locale.ROOT));
    }
    if (!p.containerMenu.getCarried().isEmpty())
      v.addProperty("accepts_cursor", slot.mayPlace(p.containerMenu.getCarried()));
    if (QedStationContract.isKnownMenu(p.containerMenu.getClass().getName()) && !isPlayer) {
      v.addProperty("machine_slot_role", QedStationContract.roleForMenuSlot(i));
    }
    return v;
  }

  public static JsonObject inspectMenu(int offset, int limit) {
    JsonObject result = inspectMenuContents(offset, limit);
    GuiContext.captureMenuSnapshot(result);
    return result;
  }

  static JsonObject inspectMenuContents(int offset, int limit) {
    var menu = mc().player.containerMenu;
    JsonObject o = new JsonObject();
    o.addProperty("menu_id", menu.containerId);
    o.addProperty("menu_state_id", menu.getStateId());
    o.addProperty("view_id", MenuContext.capture(offset, limit));
    o.addProperty("menu_type", menu.getClass().getName());
    o.addProperty("menu_kind", MenuContext.kind());
    o.addProperty("total_slots", menu.slots.size());
    o.add("cursor_stack", item(menu.getCarried()));
    JsonArray slots = new JsonArray();
    int containerSlots = 0, containerEmpty = 0, playerEmptySlots = 0;
    for (int i = 0; i < menu.slots.size(); i++) {
      var s = menu.slots.get(i);
      if (PlayerSlots.isPlayer(s, mc().player.getInventory())) {
        if (PlayerSlots.isPlayerMainOrHotbar(s, mc().player.getInventory()) && !s.hasItem()) {
          playerEmptySlots++;
        }
      } else {
        containerSlots++;
        if (!s.hasItem()) containerEmpty++;
      }
    }
    for (int i = Math.max(0, offset); i < Math.min(menu.slots.size(), offset + limit); i++)
      slots.add(describeSlot(i));
    o.add("slots", slots);
    o.addProperty("container_slots", containerSlots);
    o.addProperty("container_empty", containerEmpty);
    o.addProperty("container_occupied", Math.max(0, containerSlots - containerEmpty));
    o.addProperty("container_full", containerSlots > 0 && containerEmpty == 0);
    o.addProperty("player_empty_slots", playerEmptySlots);
    o.addProperty("menu_sync", MenuContext.syncStatus());
    if (QedStationContract.isKnownMenu(menu.getClass().getName())) {
      var nonPlayer = new ArrayList<QedStationContract.SlotInfo>();
      for (int i = 0; i < menu.slots.size(); i++) {
        var slot = menu.slots.get(i);
        if (!PlayerSlots.isPlayer(slot, mc().player.getInventory())) {
          nonPlayer.add(new QedStationContract.SlotInfo(i, slot.getContainerSlot()));
        }
      }
      var contract = QedStationContract.inspect(nonPlayer).toJson();
      Integer progress = reflectedInt(menu, "getProgress");
      Integer maxProgress = reflectedInt(menu, "getMaxProgress");
      Integer crystals = reflectedInt(menu, "getAmountNearbyCrystals");
      if (progress == null) contract.add("progress", JsonNull.INSTANCE);
      else contract.addProperty("progress", progress);
      if (maxProgress == null) contract.add("max_progress", JsonNull.INSTANCE);
      else contract.addProperty("max_progress", maxProgress);
      if (crystals == null) contract.add("nearby_crystals", JsonNull.INSTANCE);
      else contract.addProperty("nearby_crystals", crystals);
      o.add("machine_contract", contract);
    }
    if (menu != mc().player.inventoryMenu && !(menu instanceof net.minecraft.world.inventory.ChestMenu)) {
      var obs = GenericMachineJob.observeOpenMenu(mc(), menu, mc().gui.screen());
      if (obs != null) {
        o.add("machine_observation", GenericMachineLayoutResolver.summarizeObservation(obs));
      }
    }
    return o;
  }

  static Integer reflectedInt(Object target, String method) {
    try {
      var m = target.getClass().getMethod(method);
      if (m.getParameterCount() == 0 && m.getReturnType() == int.class) {
        return (Integer) m.invoke(target);
      }
    } catch (ReflectiveOperationException | RuntimeException absentOrIncompatible) {
      // Optional machine progress is reported as null instead of fabricated zero.
    }
    return null;
  }

  public static String rememberPlace(String name) {
    var p = mc().player;
    BlockPos b = p.blockPosition();
    String block = "站立点";
    if (mc().hitResult instanceof BlockHitResult h
        && h.getType() == HitResult.Type.BLOCK
        && p.distanceToSqr(Vec3.atCenterOf(h.getBlockPos())) < 64) {
      b = h.getBlockPos();
      block = BuiltInRegistries.BLOCK.getKey(mc().level.getBlockState(b).getBlock()).toString();
    }
    return rememberPosition(name, b);
  }

  public static String rememberPosition(String name, BlockPos b) {
    if (name.isBlank()) throw new IllegalArgumentException("地点名不能为空");
    Store.Place place = new Store.Place();
    place.name = Rules.clean(name, 80);
    place.x = b.getX();
    place.y = b.getY();
    place.z = b.getZ();
    place.block =
        mc().level.hasChunkAt(b)
            ? BuiltInRegistries.BLOCK.getKey(mc().level.getBlockState(b).getBlock()).toString()
            : "未知未加载";
    place.dimension = mc().level.dimension().identifier().toString();
    place.updated = Instant.now().toString();
    if (MenuContext.matches(b) && MenuContext.synchronizedNow()) {
      WorldSense.rememberInventory(b);
      place.inventory = inventorySnapshot();
    }
    Store.data.places.put(place.name, place);
    if (mc().level.hasChunkAt(b)) {
      WorldSense.record(b, mc().level.getBlockState(b));
      var point =
          Store.data.world.get(WorldMemory.key(place.dimension, b.getX(), b.getY(), b.getZ()));
      if (point != null) point.label = place.name;
    }
    Store.save();
    return "已记住 " + place.name + " " + place.dimension + " " + b.toShortString();
  }

  private static String inventorySnapshot() {
    JsonArray a = new JsonArray();
    for (var slot : mc().player.containerMenu.slots)
      if (!PlayerSlots.isPlayer(slot, mc().player.getInventory()) && !slot.getItem().isEmpty())
        a.add(item(slot.getItem()));
    return Rules.clean(a.toString(), 20000);
  }

  public static boolean match(ItemStack s, String filter) {
    if (s.isEmpty()) return false;
    if (filter == null || filter.isBlank() || filter.equals("*")) return true;
    String[] parts = filter.split("#", 2);
    boolean base =
        BuiltInRegistries.ITEM.getKey(s.getItem()).toString().equals(parts[0])
            || parts[0].isEmpty()
            || net.minecraft.ChatFormatting.stripFormatting(s.getHoverName().getString())
                .strip()
                .equals(parts[0].strip());
    return base
        && (parts.length == 1
            || (parts[1].startsWith("sha256:")
                ? WorldSense.fingerprint(s).equals(filter)
                : tagContains(s, parts[1])));
  }

  /** Null-safe: a stack whose components cannot be encoded never matches a tag filter. */
  static boolean tagContains(ItemStack s, String needle) {
    if (needle == null || !NeoItemCompat.hasTag(s)) return false;
    var tag = NeoItemCompat.tagOf(s);
    return tag != null && tag.toString().contains(needle);
  }

  public static void move(BlockPos p, Consumer<String> done) {
    move(p, false, done);
  }

  static final class MoveJob extends Job {
    final Navigator nav = new Navigator();
    final BlockPos goal;
    final boolean exact;
    private final List<Consumer<String>> extraCallbacks = new ArrayList<>();
    private boolean started;

    MoveJob(BlockPos goal, boolean exact, Consumer<String> done) {
      super(done);
      this.goal = goal.immutable();
      this.exact = exact;
    }

    void attachCallback(Consumer<String> extra) {
      if (extra != null) extraCallbacks.add(extra);
    }

    @Override
    void tick() {
      status = (exact ? "精确前往 " : "前往 ") + goal.toShortString();
      if (!started) {
        started = true;
        if (!(exact ? nav.startExact(goal) : nav.start(goal))) {
          finish("失败：" + nav.error());
          return;
        }
      }
      int r = nav.tick();
      if (r == 1) {
        BlockPos landed =
            !exact && nav.usedFallback() && nav.resolvedTarget() != null ? nav.resolvedTarget() : goal;
        boolean fellBack = !exact && nav.usedFallback() && !landed.equals(goal);
        boolean aerialHover =
            mc().player != null
                && mc().player.getAbilities().flying
                && !mc().player.onGround();
        if (aerialHover) {
          finish(
              "成功：已飞行悬停至目标位置："
                  + landed.toShortString()
                  + "；"
                  + ArrivalReceipt.landingText(
                      mc().player.getX(),
                      mc().player.getY(),
                      mc().player.getZ(),
                      landed.getX(),
                      landed.getY(),
                      landed.getZ(),
                      Double.NaN)
                  + (exact ? "（精确飞行悬停模式）" : "（飞行悬停模式）"));
        } else {
          finish(
              (fellBack
                      ? "成功：原目标格 "
                          + goal.toShortString()
                          + " 被占用或受阻，已自动回退至同高度最近安全格 "
                          + landed.toShortString()
                          + " 稳定落地；"
                      : (exact ? "成功：已精确落地：" : "成功：已在目标高度附近稳定落地：")
                          + goal.toShortString()
                          + "；")
                  + ArrivalReceipt.landingText(
                      mc().player.getX(),
                      mc().player.getY(),
                      mc().player.getZ(),
                      landed.getX(),
                      landed.getY(),
                      landed.getZ(),
                      Navigator.surfaceY(landed))
                  + (exact
                      ? "（精确模式水平容差0.4格）"
                      : fellBack
                          ? "（室内障碍自动回退，未将隔层视为到达）"
                          : "（普通移动允许水平2格接近范围）"));
        }
      } else if (r < 0) {
        finish("失败：" + nav.error());
      }
    }

    @Override
    void stop() {
      nav.stop();
      super.stop();
    }

    @Override
    void finish(String text) {
      super.finish(text);
      for (var extra : extraCallbacks) {
        if (epoch == Agent.epoch && mc().level == world && scope.equals(Store.scope())) {
          extra.accept(text);
        }
      }
      extraCallbacks.clear();
    }
  }

  public static void move(BlockPos p, boolean exact, Consumer<String> done) {
    if (job instanceof MoveJob active && active.goal.equals(p) && active.exact == exact) {
      active.attachCallback(done);
      return;
    }
    job = new MoveJob(p, exact, done);
  }

  private static final java.util.regex.Pattern WORLD_POSITION =
      java.util.regex.Pattern.compile("([a-z0-9_.-]+:[a-z0-9_./-]+)@(-?[0-9]{1,8}),(-?[0-9]{1,8}),(-?[0-9]{1,8})");

  static String namedDimension(String name) {
    var point = Store.data.world.get(name);
    if (point != null) return java.util.Objects.toString(point.dimension, "");
    var place = Store.data.places.get(name);
    if (place != null) return java.util.Objects.toString(place.dimension, "");
    var position = WORLD_POSITION.matcher(name);
    return position.matches() ? position.group(1) : "";
  }

  static boolean otherDimension(String name) {
    if (name.isBlank()) return false;
    String dimension = namedDimension(name);
    return !dimension.isBlank() && !dimension.equals(mc().level.dimension().identifier().toString());
  }

  static void requireDeliveryDimension(String name) {
    if (otherDimension(name))
      throw new IllegalArgumentException("[DELIVERY_OTHER_DIMENSION] 交付箱在 "
          + namedDimension(name) + "：" + name + "。请指定当前维度的交付箱。");
  }

  public static BlockPos target(JsonObject args) {
    if (args.has("x")
        && args.has("z")
        && !args.has("y")
        && !args.has("object")
        && !args.has("place")) {
      BlockPos surface =
          ColumnProbe.nearest(
              SkillCatalog.boundedFloor(args, "x", 0, -30_000_000, 30_000_000),
              SkillCatalog.boundedFloor(args, "z", 0, -30_000_000, 30_000_000),
              mc().player.blockPosition().getY(),
              32);
      if (surface == null)
        throw new IllegalArgumentException("[HEIGHT_UNKNOWN] 未找到已加载安全支撑面，请column_probe或提供y");
      return surface;
    }
    if (args.has("object") || args.has("place")) {
      String name = Agent.str(args, "object", Agent.str(args, "place", ""));
      var point = Store.data.world.get(name);
      if (point != null) {
        if (otherDimension(name))
          throw new IllegalArgumentException("[TARGET_OTHER_DIMENSION] 对象在 " + point.dimension);
        if (!point.present) throw new IllegalArgumentException("对象已被观察为消失，请重新查询");
        return new BlockPos(point.x, point.y, point.z);
      }
      var place = Store.data.places.get(name);
      if (otherDimension(name))
        throw new IllegalArgumentException("[TARGET_OTHER_DIMENSION] 地点在 " + namedDimension(name));
      var position = WORLD_POSITION.matcher(name);
      if (place == null && position.matches())
        return new BlockPos(Integer.parseInt(position.group(2)), Integer.parseInt(position.group(3)),
            Integer.parseInt(position.group(4)));
      if (place == null)
        throw new IllegalArgumentException("未知地点/对象，请先 scan_world 或 query_world 查询");
      return place.pos();
    }
    if (!args.has("x") || !args.has("y") || !args.has("z"))
      throw new IllegalArgumentException("[INVALID_ARGUMENT] 请指定 place、object 或完整 x/y/z");
    return new BlockPos(
        SkillCatalog.boundedFloor(args, "x", 0, -30_000_000, 30_000_000),
        SkillCatalog.boundedFloor(args, "y", 0, -30_000_000, 30_000_000),
        SkillCatalog.boundedFloor(args, "z", 0, -30_000_000, 30_000_000));
  }

  public static void transfer(
      BlockPos pos, String filter, int count, boolean deposit, Consumer<String> done) {
    lastTransfer = null;
    job = new ContainerJob(pos, filter, count, deposit, done);
  }

  static void click(int slot, int button, ContainerInput type) {
    var menu = mc().player.containerMenu;
    mc().gameMode.handleContainerInput(menu.containerId, slot, button, type, mc().player);
  }

  public static void open(BlockPos b) {
    BlockHitResult hit = Reach.interact(b);
    if (hit == null) throw new IllegalArgumentException("目标不在可见交互距离内，不能隔墙操作；请重新选择站位");
    InteractionHand hand = InteractionHand.MAIN_HAND;
    if (!mc().player.getMainHandItem().isEmpty() && !HandPreparation.allowsHeld(b)) {
      int empty = -1;
      for (int i = 0; i < 9; i++)
        if (mc().player.getInventory().getItem(i).isEmpty()) {
          empty = i;
          break;
        }
      if (empty < 0) throw new IllegalArgumentException("打开容器需要空主手，请先准备空快捷栏");
      mc().player.getInventory().setSelectedSlot(empty);
    }
    look(hit.getLocation());
    MenuContext.expect(b);
    mc().gameMode.useItemOn(mc().player, hand, hit);
  }

  public static void survey(int radius, Consumer<String> done) {
    survey(radius, 0, 24, done);
  }

  public static void survey(int radius, int offset, int limit, Consumer<String> done) {
    job =
        new Job(done) {
          long ticket = -1;

          void tick() {
            status = "观察附近世界 · 半径 " + radius;
            if (ticket < 0) ticket = Perception.refresh(radius);
            if (Perception.generation() >= ticket) {
              Store.save();
              finish(WorldSense.query("", "all", radius, offset, limit).toString());
            } else if (++ticks > 400) finish("失败：扫描超时，请站定后重新环视。");
          }
        };
  }

  public static void interact(BlockPos pos, boolean requireMenu, Consumer<String> done) {
    job =
        new Job(done) {
          final Navigator nav = new Navigator();
          final HandPreparation hand = new HandPreparation(pos);
          final AimGate aim = new AimGate();
          final InventorySession proof = new InventorySession(false);
          java.util.Map<String, Integer> baseline;
          int stage, delay;
          boolean started;
          String before;

          void tick() {
            if (++ticks > 3000) {
              finish("失败：交互超时");
              return;
            }
            status = "工作中 · " + (stage == 0 ? "寻找可见站位" : "确认交互结果");
            if (stage == 0) {
              if (!started) {
                started = true;
                if (!nav.startForInteraction(pos)) {
                  finish("失败：" + nav.error());
                  return;
                }
              }
              int r = nav.tick();
              if (r < 0) {
                finish("失败：" + nav.error());
                return;
              }
              if (r > 0) stage = 1;
              return;
            }
            if (stage == 1) {
              int r = hand.tick();
              if (r < 0) {
                finish("失败：打开前准备空手未完成：" + hand.error);
                return;
              }
              if (r == 0) return;
              var hit = Reach.interact(pos);
              if (hit == null) {
                finish("失败：准备空手后目标已不可见，请重新观察" + Reach.blockedBy(pos));
                return;
              }
              if (!aim.ready(hit.getLocation())) return;
              before = mc().level.getBlockState(pos).toString();
              baseline = PlayerEvidence.actual("*");
              PlayerEvidence.begin();
              open(pos);
              stage = 2;
              return;
            }
            if (++delay < 6) return;
            if (mc().player.containerMenu != mc().player.inventoryMenu) {
              if (!MenuContext.matches(pos)) {
                finish("失败：菜单来源不明");
                return;
              }
              if (MenuContext.synchronizedNow()) {
                if (!WorldSense.category(mc().level.getBlockState(pos)).isEmpty())
                  WorldSense.rememberInventory(pos);
                Store.save();
                finish(observe().toString());
                return;
              }
              if (delay > 100) finish("失败：已打开菜单，但没有取得完整且稳定的服务器槽位同步；库存仍未知。");
              return;
            }
            if (!requireMenu && !before.equals(mc().level.getBlockState(pos).toString())) {
              finish(WorldSense.inspect(pos).toString());
              return;
            }
            if (!requireMenu) {
              int r = proof.tick();
              if (r == 0) return;
              if (r < 0) {
                finish("部分完成：交互已发送，" + proof.error);
                return;
              }
              if (!baseline.equals(PlayerEvidence.actual("*"))
                  && PlayerEvidence.actual("*").equals(PlayerEvidence.confirmed("*"))) {
                finish("成功：交互后的服务器背包数量变化已核对；具体物品见observe，不代表生产流程全部完成。");
                return;
              }
            }
            if (delay > 80) finish("失败：未观察到" + (requireMenu ? "容器菜单" : "方块状态或菜单变化") + "；不宣称交互已成功。");
          }

          void stop() {
            proof.close();
            hand.stop();
            nav.stop();
            super.stop();
          }
        };
  }

  public static void look(Vec3 v) {
    Vec3 d = v.subtract(mc().player.getEyePosition());
    mc().player.setYRot((float) Math.toDegrees(Math.atan2(-d.x, d.z)));
    mc().player.setXRot((float) -Math.toDegrees(Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z))));
  }

  public static void mine(String id, int count, int radius, Consumer<String> done) {
    if (Agent.resource != null) throw new IllegalArgumentException("已有采集任务");
    Agent.resource = new ResourceTask(id, count, radius, ResourceTask.isWood(id), done);
  }
}
