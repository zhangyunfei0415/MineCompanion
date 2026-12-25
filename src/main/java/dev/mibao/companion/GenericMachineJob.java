package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;

/**
 * Thin Minecraft runtime adapter executing {@link GenericMachineEngine} against any loaded custom
 * container screen with server revision synchronization, {@link Agent#allowsStationWrite} gating,
 * and cross-model {@link MachineSkillStore} verification tracking. Zero mod-specific hardcoding.
 */
final class GenericMachineJob extends Actions.Job {
  private final BlockPos stationPos;
  private final GenericMachineSpec.MachineProfile profile;
  private final GenericMachineSpec.ProcessRecipe recipe;
  private final JsonObject authSpec;
  private final int requestedBatches;
  private final String skillId;
  private final Consumer<GenericMachineEngine.RunResult> runObserver;

  private GenericMachineEngine engine;
  private boolean opening;
  private int syncWaitTicks;
  private int idleTicks;

  GenericMachineJob(
      BlockPos stationPos,
      GenericMachineSpec.MachineProfile profile,
      GenericMachineSpec.ProcessRecipe recipe,
      JsonObject authSpec,
      int requestedBatches,
      String skillId,
      Consumer<GenericMachineEngine.RunResult> runObserver,
      Consumer<String> done) {
    super(done);
    this.stationPos = stationPos.immutable();
    this.profile = Objects.requireNonNull(profile);
    this.recipe = Objects.requireNonNull(recipe);
    this.authSpec = authSpec == null ? new JsonObject() : authSpec.deepCopy();
    this.requestedBatches = Math.max(1, Math.min(64, requestedBatches));
    this.skillId = skillId == null ? "" : skillId;
    this.runObserver = runObserver;
  }

  static GenericMachineLayoutResolver.LiveMenuObservation observeOpenMenu(
      Minecraft mc, AbstractContainerMenu menu, Screen screen) {
    if (mc == null || mc.player == null || menu == null) return null;
    var player = mc.player;
    var playerInv = player.getInventory();
    List<GenericMachineLayoutResolver.LiveMenuSlot> liveSlots = new ArrayList<>(menu.slots.size());
    int bagEmpty = 0;

    for (int i = 0; i < menu.slots.size(); i++) {
      var s = menu.slots.get(i);
      boolean isPlayer = PlayerSlots.isPlayer(s, playerInv);
      int cSlot = isPlayer ? PlayerSlots.slotIndex(s, playerInv) : s.getContainerSlot();
      var stack = s.getItem();
      boolean mayPickup = s.mayPickup(player);
      boolean mayPlace =
          stack.isEmpty()
              ? !(s instanceof net.minecraft.world.inventory.ResultSlot
                  || s instanceof net.minecraft.world.inventory.FurnaceResultSlot)
              : s.mayPlace(stack);
      boolean active = s.isActive();
      boolean locked = !active;
      String itemId =
          stack.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
      String fp = stack.isEmpty() ? "" : WorldSense.fingerprint(stack);
      Set<String> tags =
          stack.isEmpty()
              ? Set.of()
              : stack
                  .tags()
                  .limit(32)
                  .map(tk -> tk.location().toString())
                  .collect(Collectors.toUnmodifiableSet());
      int maxStack =
          stack.isEmpty()
              ? Math.max(1, Math.min(64, s.getMaxStackSize()))
              : Math.max(1, Math.min(stack.getMaxStackSize(), s.getMaxStackSize()));
      if (isPlayer && cSlot >= 0 && cSlot < 36 && stack.isEmpty()) bagEmpty++;
      liveSlots.add(
          new GenericMachineLayoutResolver.LiveMenuSlot(
              i,
              cSlot,
              s.x,
              s.y,
              isPlayer,
              isPlayer ? cSlot : -1,
              itemId,
              fp,
              stack.getCount(),
              maxStack,
              tags,
              mayPickup,
              mayPlace,
              locked,
              menu.canDragTo(s)));
    }

    List<GenericMachineLayoutResolver.LiveControl> controls = new ArrayList<>();
    if (screen != null) {
      int guiLeft = screen instanceof AbstractContainerScreen<?> ac ? ac.getGuiLeft() : 0;
      int guiTop = screen instanceof AbstractContainerScreen<?> ac ? ac.getGuiTop() : 0;
      List<AbstractWidget> widgets = GuiContext.snapshotWidgets(screen);
      for (int i = 0; i < widgets.size(); i++) {
        AbstractWidget w = widgets.get(i);
        controls.add(
            new GenericMachineLayoutResolver.LiveControl(
                "w_" + i,
                Rules.clean(w.getMessage().getString(), 80),
                w.getClass().getName(),
                w.getX() - guiLeft,
                w.getY() - guiTop,
                w.getWidth(),
                w.getHeight(),
                w.active,
                w.visible));
      }
    }

    String blockId = "";
    BlockPos src = MenuContext.source();
    if (mc.level != null && src != null && mc.level.hasChunkAt(src)) {
      blockId =
          BuiltInRegistries.BLOCK.getKey(mc.level.getBlockState(src).getBlock()).toString();
    }
    var carried = menu.getCarried();
    String cursorId =
        carried.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(carried.getItem()).toString();
    String cursorFp = carried.isEmpty() ? "" : WorldSense.fingerprint(carried);
    String dim = mc.level == null ? "" : mc.level.dimension().identifier().toString();
    return new GenericMachineLayoutResolver.LiveMenuObservation(
        dim,
        blockId,
        menu.getClass().getName(),
        screen != null ? VisualAssist.portableSignature() : "",
        screen != null ? VisualAssist.layoutSignature() : "",
        menu.containerId,
        menu.getStateId(),
        MenuContext.revision(),
        MenuContext.dataSnapshot(),
        List.copyOf(liveSlots),
        List.copyOf(controls),
        bagEmpty,
        cursorId,
        cursorFp,
        carried.getCount());
  }

  @Override
  void tick() {
    var mc = Minecraft.getInstance();
    if (mc.player == null || mc.level == null) {
      completeFailure("UNCONNECTED", "世界未连接，停止通用机器任务", 0);
      return;
    }
    if (!mc.level.hasChunkAt(stationPos)) {
      completeFailure("STATION_UNLOADED", "目标工位区块未加载，零点击停止", 0);
      return;
    }

    Actions.status = "通用工位 · " + profile.displayName() + " · " + recipe.recipeId();

    if (engine == null) {
      if (mc.gui.screen() != null && !MenuContext.matches(stationPos)) {
        if (!opening) {
          opening = true;
          child("close_screen", new JsonObject(), r -> opening = false);
        }
        return;
      }
      if (mc.gui.screen() == null) {
        if (!Agent.allowsStationWrite(authSpec)) {
          completeFailure("PERMISSION_CHANGED", "[PERMISSION_CHANGED] 打开工位前写权限已撤销", 0);
          return;
        }
        if (!opening) {
          opening = true;
          var open = new JsonObject();
          open.addProperty("x", stationPos.getX());
          open.addProperty("y", stationPos.getY());
          open.addProperty("z", stationPos.getZ());
          child(
              "open_container",
              open,
              r -> {
                opening = false;
                if (Rules.actionFailed(r)) {
                  completeFailure("STATION_UNREACHABLE", Rules.clean(r, 160), 0);
                }
              });
        }
        return;
      }
      if (!MenuContext.matches(stationPos)
          || !MenuContext.synchronizedNow()
          || !MenuContext.receivedFullContent()) {
        if (++syncWaitTicks > 100) {
          completeFailure("MENU_NOT_SYNCED", "机器界面打开后未获得完整服务器内容同步", 0);
        }
        return;
      }
      syncWaitTicks = 0;
      engine = new GenericMachineEngine(profile, recipe, requestedBatches);
    }

    if (mc.gui.screen() == null || !MenuContext.matches(stationPos)) {
      completeFailure("STALE_VIEW", "操作期间机器界面已关闭或切换，保留现场不重复投料", engine.result() != null ? engine.result().clicks() : 0);
      return;
    }

    if (++idleTicks > 12_000) {
      completeFailure("PROCESS_TIMEOUT", "通用工位任务达到总 tick 预算上限，保留现场", 0);
      return;
    }

    HostAdapter host = new HostAdapter(mc);
    engine.tick(host);
    if (engine.finished()) {
      GenericMachineEngine.RunResult res = engine.result();
      if (!skillId.isEmpty() && Store.data != null) {
        MachineSkillStore.recordRunOutcome(
            Store.data.machineSkills, skillId, res.layoutHash(), res, Instant.now());
        Store.saveWorld();
      }
      if (runObserver != null) {
        try {
          runObserver.accept(res);
        } catch (RuntimeException ignored) {
        }
      }
      if (res.success()) {
        completeSuccess(res);
      } else {
        var out = new JsonObject();
        out.addProperty("status", res.clicks() == 0 ? "rejected" : "partial");
        out.addProperty("business_success", false);
        out.addProperty("reason_code", res.reasonCode());
        out.addProperty("detail", res.detail());
        out.addProperty("clicks", res.clicks());
        out.addProperty("syncs", res.syncs());
        out.addProperty("batches_completed", res.batchesCompleted());
        finish(out.toString());
      }
    }
  }

  private void completeSuccess(GenericMachineEngine.RunResult res) {
    var out = new JsonObject();
    out.addProperty("status", "verified");
    out.addProperty("business_success", true);
    out.addProperty("profile_id", res.profileId());
    out.addProperty("recipe_id", res.recipeId());
    out.addProperty("batches_completed", res.batchesCompleted());
    out.addProperty("clicks", res.clicks());
    out.addProperty("syncs", res.syncs());
    out.addProperty("trigger_used", res.triggerUsed());
    out.addProperty("extraction_fallback_used", res.extractionFallbackUsed());
    out.add("produced", Store.GSON.toJsonTree(res.produced()));
    out.add("consumed", Store.GSON.toJsonTree(res.consumed()));
    finish(out.toString());
  }

  private void completeFailure(String code, String detail, int clicks) {
    var res =
        new GenericMachineEngine.RunResult(
            false,
            code,
            detail,
            requestedBatches,
            0,
            Map.of(),
            Map.of(),
            clicks,
            0,
            false,
            false,
            idleTicks,
            GenericMachineSpec.layoutHash(profile),
            profile.profileId(),
            recipe.recipeId());
    if (runObserver != null) {
      try {
        runObserver.accept(res);
      } catch (RuntimeException ignored) {
      }
    }
    var out = new JsonObject();
    out.addProperty("status", clicks == 0 ? "rejected" : "partial");
    out.addProperty("business_success", false);
    out.addProperty("reason_code", code);
    out.addProperty("detail", detail);
    out.addProperty("clicks", clicks);
    finish(out.toString());
  }

  private final class HostAdapter implements GenericMachineEngine.Host {
    private final Minecraft mc;

    HostAdapter(Minecraft mc) {
      this.mc = mc;
    }

    @Override
    public GenericMachineLayoutResolver.LiveMenuObservation observe() {
      if (mc.player == null) return null;
      return observeOpenMenu(mc, mc.player.containerMenu, mc.gui.screen());
    }

    @Override
    public boolean writeAuthorized() {
      return Agent.allowsStationWrite(authSpec);
    }

    @Override
    public boolean clickSlot(int menuSlot, int button, String clickType) {
      if (mc.player == null || mc.player.containerMenu == null) return false;
      ContainerInput type = ContainerInput.valueOf(clickType);
      Actions.click(menuSlot, button, type);
      GuiContext.invalidate();
      return true;
    }

    @Override
    public boolean clickControl(GenericMachineLayoutResolver.LiveControl control) {
      if (mc.gui.screen() == null || control == null) return false;
      List<AbstractWidget> widgets = GuiContext.snapshotWidgets(mc.gui.screen());
      int idx = control.id().startsWith("w_") ? parseWidgetIdx(control.id()) : -1;
      if (idx >= 0 && idx < widgets.size()) {
        AbstractWidget w = widgets.get(idx);
        if (w.active && w.visible) {
          if (w instanceof AbstractButton b) {
            b.onPress(new net.minecraft.client.input.MouseButtonInfo(0, 0));
            GuiContext.invalidate();
            return true;
          }
          int cx = w.getX() + Math.max(1, w.getWidth() / 2);
          int cy = w.getY() + Math.max(1, w.getHeight() / 2);
          boolean ok = GuiProfileActions.dispatchNativeButtonClick(mc.gui.screen(), cx, cy, 0, false);
          GuiContext.invalidate();
          return ok;
        }
      }
      if (mc.gui.screen() instanceof AbstractContainerScreen<?> ac) {
        int gx = ac.getGuiLeft() + control.x() + Math.max(1, control.width() / 2);
        int gy = ac.getGuiTop() + control.y() + Math.max(1, control.height() / 2);
        boolean ok = GuiProfileActions.dispatchNativeButtonClick(mc.gui.screen(), gx, gy, 0, false);
        GuiContext.invalidate();
        return ok;
      }
      return false;
    }

    @Override
    public boolean requestSync() {
      return MenuRefresh.request();
    }

    @Override
    public boolean allowDrag() {
      return Store.config.craftGestures;
    }

    private int parseWidgetIdx(String id) {
      try {
        return Integer.parseInt(id.substring(2));
      } catch (NumberFormatException invalid) {
        return -1;
      }
    }
  }
}
