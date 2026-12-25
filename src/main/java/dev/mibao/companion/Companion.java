package dev.mibao.companion;

import com.mojang.blaze3d.platform.InputConstants;
import dev.mibao.companion.neo.nav.client.NeoNavController;
import java.util.*;
import net.minecraft.client.*;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.client.event.*;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import org.lwjgl.glfw.GLFW;

@Mod(value = Companion.ID, dist = Dist.CLIENT)
public final class Companion {
  public static final String ID = "logistics_companion";
  public static final Deque<String> logs = new ArrayDeque<>();
  public static final KeyMapping.Category KEY_CATEGORY =
      KeyMapping.Category.register(NeoItemCompat.rl(ID, "main"));
  public static final KeyMapping PANEL =
      new KeyMapping(
          "key.logistics_companion.panel",
          InputConstants.Type.KEYSYM,
          GLFW.GLFW_KEY_F8,
          KEY_CATEGORY);
  public static final KeyMapping STOP =
      new KeyMapping(
          "key.logistics_companion.stop",
          InputConstants.Type.KEYSYM,
          GLFW.GLFW_KEY_F9,
          KEY_CATEGORY);
  public static final KeyMapping HUD =
      new KeyMapping(
          "key.logistics_companion.hud",
          InputConstants.Type.KEYSYM,
          GLFW.GLFW_KEY_F7,
          KEY_CATEGORY);
  public static final KeyMapping WATCH =
      new KeyMapping(
          "key.logistics_companion.watch",
          InputConstants.Type.KEYSYM,
          GLFW.GLFW_KEY_F6,
          KEY_CATEGORY);
  public static final KeyMapping DIALOGUE =
      new KeyMapping(
          "key.logistics_companion.dialogue",
          InputConstants.Type.KEYSYM,
          GLFW.GLFW_KEY_HOME,
          KEY_CATEGORY);
  public static final KeyMapping COOP =
      new KeyMapping(
          "key.logistics_companion.cooperative",
          InputConstants.Type.KEYSYM,
          GLFW.GLFW_KEY_F10,
          KEY_CATEGORY);
  private boolean connected;
  public static final KeyMapping QUICK_START =
      new KeyMapping(
          "key.logistics_companion.quick_start",
          InputConstants.Type.KEYSYM,
          GLFW.GLFW_KEY_F4,
          KEY_CATEGORY);
  private int ticks;
  private final ManualUseLatch manualUseLatch = new ManualUseLatch();
  private final Map<String, Long> tickFailures = new HashMap<>();

  /** Isolates one subsystem tick so a single failure cannot crash the client tick event. */
  private void guarded(String name, Runnable tick) {
    try {
      tick.run();
    } catch (RuntimeException failure) {
      long now = System.currentTimeMillis();
      String key = name + ":" + failure.getClass().getName();
      Long last = tickFailures.get(key);
      if (last != null && now - last < 60000) return;
      if (tickFailures.size() > 64) tickFailures.clear();
      tickFailures.put(key, now);
      log(
          name
              + " 刷新异常，已隔离本次调用："
              + failure.getClass().getSimpleName()
              + " "
              + Rules.clean(String.valueOf(failure.getMessage()), 160));
    }
  }

  @SubscribeEvent
  public void miningBoundary(PlayerInteractEvent.LeftClickBlock event) {
    if (!event.getLevel().isClientSide()
        || event.getEntity() != Minecraft.getInstance().player
        || event.getAction() != PlayerInteractEvent.LeftClickBlock.Action.START
            && event.getAction() != PlayerInteractEvent.LeftClickBlock.Action.CLIENT_HOLD) return;
    if (!MiningExpedition.guard(event.getPos()).isBlank()) event.setCanceled(true);
  }

  @SubscribeEvent
  public void miningPlacementBoundary(PlayerInteractEvent.RightClickBlock event) {
    if (!event.getLevel().isClientSide()
        || event.getEntity() != Minecraft.getInstance().player
        || !(event.getItemStack().getItem() instanceof net.minecraft.world.item.BlockItem)) return;
    var face = event.getFace();
    if (face != null
        && (!MiningExpedition.allowsPlacement(event.getPos())
            || !MiningExpedition.allowsPlacement(event.getPos().relative(face))))
      event.setCanceled(true);
  }

  public Companion(IEventBus modBus) {
    if (FMLEnvironment.getDist() != Dist.CLIENT) return;
    Navigator.registerEngine("neonav", NeoNavController::shared);
    Store.init();
    DismantleCatalog.bind(Store.ROOT.resolve(DismantleCatalog.FILE));
    modBus.addListener(this::keys);
    modBus.addListener(this::overlays);
    NeoForge.EVENT_BUS.register(this);
  }

  private void keys(RegisterKeyMappingsEvent e) {
    e.registerCategory(KEY_CATEGORY);
    e.register(PANEL);
    e.register(STOP);
    e.register(HUD);
    e.register(WATCH);
    e.register(DIALOGUE);
    e.register(COOP);
    e.register(QUICK_START);
  }

  @SubscribeEvent
  public void recipesUpdated(net.neoforged.neoforge.client.event.RecipesReceivedEvent e) {
    ClientRecipes.onRecipesReceived(e.getRecipeMap());
    RecipeBridge.changed();
  }

  @SubscribeEvent
  public void datapackSync(net.neoforged.neoforge.event.OnDatapackSyncEvent e) {
    e.sendRecipes(
        net.minecraft.world.item.crafting.RecipeType.CRAFTING,
        net.minecraft.world.item.crafting.RecipeType.SMELTING,
        net.minecraft.world.item.crafting.RecipeType.BLASTING,
        net.minecraft.world.item.crafting.RecipeType.SMOKING,
        net.minecraft.world.item.crafting.RecipeType.CAMPFIRE_COOKING,
        net.minecraft.world.item.crafting.RecipeType.STONECUTTING,
        net.minecraft.world.item.crafting.RecipeType.SMITHING);
  }

  private void overlays(RegisterGuiLayersEvent e) {
    e.registerAboveAll(
        NeoItemCompat.rl(ID, "companion_status"),
        (g, deltaTracker) -> {
          var mc = Minecraft.getInstance();
          int w = mc.getWindow().getGuiScaledWidth();
          int h = mc.getWindow().getGuiScaledHeight();
          var screen = mc.gui.screen();
          HarnessController.frame(screen);
          Hud.render(g, w, h);
          SceneOverlay.hud(g);
          if (!(screen
              instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen)) {
            LocalDialogue.render(g);
            WatchAvatar.render(g, w, h);
          }
        });
  }

  public static void log(String s) {
    String clean = Rules.clean(s, 1200);
    logs.addLast(clean);
    while (logs.size() > 160) logs.removeFirst();
    Store.journal(clean);
  }

  public static void notifyUser(String s) {
    Messages.notice(s);
  }

  @SubscribeEvent(priority = EventPriority.LOW)
  public void movementOverlay(MovementInputUpdateEvent event) {
    if (event.getEntity() instanceof net.minecraft.client.player.LocalPlayer lp) {
      PlayerControls.applyMovementOverlay(lp, event.getInput());
    }
  }

  @SubscribeEvent
  public void tickPre(ClientTickEvent.Pre e) {
    guarded("LocalDialogue", LocalDialogue::validateContext);
    if (Actions.job instanceof GameInputJob
        && (!inputFocusPermitted() || LocalDialogue.editing || !Agent.enabled || Agent.paused)) {
      Actions.job.finish("[INPUT_BLOCKED] Game input revoked before vanilla tick");
    }
    if (Actions.job instanceof PlatformJob building)
      guarded("PlatformJob", building::guardEdge);
    guarded("AgentPointer", AgentPointer::tick);
    var mc = Minecraft.getInstance();
    var use = mc.options.keyUse.getKey();
    if (use.getType() == InputConstants.Type.KEYSYM) {
      if (InputConstants.isKeyDown(mc.getWindow(), use.getValue()))
        manualUseLatch.press();
      else manualUseLatch.release();
    }
    guarded("PlayerControls", PlayerControls::guard);
  }

  @SubscribeEvent
  public void tick(ClientTickEvent.Post e) {
    PlayerControls.completedVanillaTick();
    WatchMode.reconcilePhysicalKeys();
    Minecraft mc = Minecraft.getInstance();
    while (PANEL.consumeClick()) mc.gui.setScreen(new WorkbenchScreen());
    while (QUICK_START.consumeClick()) WatchMode.startWatching();
    while (STOP.consumeClick()) Agent.stop("紧急停止");
    while (WATCH.consumeClick()) WatchMode.toggle();
    while (DIALOGUE.consumeClick()) LocalDialogue.toggle();
    while (COOP.consumeClick()) {
      if (!Agent.enabled) Agent.start();
      Cooperation.set(!Cooperation.active());
    }
    while (HUD.consumeClick()) {
      Store.config.hud = !Store.config.hud;
      Store.save();
    }
    boolean now = mc.player != null && mc.level != null && mc.getConnection() != null;
    if (now && !connected) {
      Store.connect();
      CommunityTasks.reconnect();
      CommunityTasks.resetTransientDialogue();
      Perception.reset();
      WorldSense.reset();
      DynamicScene.reset();
      ClientEvidence.reset();
      VisualAssist.reset();
      TooltipCapture.reset();
      AgentPointer.endProbe();
      StatusLink.reset();
      Hud.FEED.clear();
      LocalDialogue.reset();
      CompanionIdentity.restoreDialogue();
      Messages.reset();
      ChatBuffer.clear();
      QuestBookBridge.reset();
      RecentWrites.clear();
      RestockTask.latest = null;
      SoundSense.attach();
      EnvironmentWatch.reset();
      SoundReflex.reset();
      Agent.stop("已连接。请在 " + PANEL.getTranslatedKeyMessage().getString() + " 面板明确开启 AI。");
      if (Store.data != null && Store.data.checkpoints != null && !Store.data.checkpoints.isEmpty()) {
        int auto =
            RecoveryReview.autoReconcile(
                Store.data.checkpoints, Store::saveWorld, java.time.Instant.now());
        var snap = RecoveryReview.inspect(Store.scope(), Store.data.checkpoints);
        if (auto > 0 || !snap.actionable().isEmpty() || !snap.anomalies().isEmpty())
          notifyUser(
              "自动核验结清 "
                  + auto
                  + " 项；"
                  + RecoveryReview.humanSummary(snap));
      }
    }
    if (!now && connected) {
      Agent.stop("游戏断开，休息");
      resetOnDisconnect();
    }
    connected = now;
    if (now) {
      guarded("DeathRecovery", DeathRecovery::tick);
      if ((WatchMode.active() || LocalDialogue.editing) && mc.mouseHandler.isMouseGrabbed())
        mc.mouseHandler.releaseMouse();
      guarded("Cooperation", Cooperation::poll);
      guarded("HarnessController", HarnessController::tick);
      guarded("ClientEvidence", ClientEvidence::tick);
      guarded("RegionQueries", RegionQueries::tick);
      guarded("MenuContext", MenuContext::tick);
      guarded("WorldSense", WorldSense::tick);
      guarded("ExplorationMemory", ExplorationMemory::tick);
      guarded("MenuContextMemory", MenuContext::refreshMemory);
      guarded("StreamProgress", StreamProgress::tick);
      guarded("LocalExecutor", LocalExecutor::tick);
      guarded("InventoryMemory", InventoryMemory::tick);
      guarded("VisualAssist", VisualAssist::tick);
      guarded("Messages", Messages::tick);
      guarded("CommunityMention", CommunityTasks::tickMentionRuntime);
      guarded("StatusLink", StatusLink::tick);
      guarded("QuestBookBridge", QuestBookBridge::tick);
      guarded("SoundSense", SoundSense::attach);
      guarded("EnvironmentWatch", EnvironmentWatch::tick);
      if (++ticks % 20 == 0 && WatchPowerSaver.active())
        guarded("WatchPowerSaver", WatchPowerSaver::tick);
      if (ticks % 600 == 0) Store.saveSoon();
      if (ticks % 100 == 0) guarded("Store", Store::flushPending);
      if (ticks % 100 == 0 && Actions.job == null) {
        guarded(
            "RecoveryAuto",
            () -> {
              if (Store.data != null && Store.data.checkpoints != null)
                RecoveryReview.autoReconcile(
                    Store.data.checkpoints, Store::saveWorld, java.time.Instant.now(),
                    MaterialTransferOperation::observePending);
              MaterialPrepJob.reconcileTransfers();
            });
      }
    }
  }

  @SubscribeEvent
  public void leaveWorld(ClientPlayerNetworkEvent.LoggingOut e) {
    dev.mibao.companion.neo.input.InputControl.disconnect();
    NavigationEngine.cancelActive("logout");
    FollowControl.stop("退出世界，停止跟随");
    PlayerControls.release();
    VirtualInput.clear();
    AgentPointer.clear();
    AgentPointer.endProbe();
    LocalDialogue.close("logout", false);
    WatchMode.clearPhysicalLedger();
    var mc = Minecraft.getInstance();
    if (mc != null && mc.player != null && mc.gameMode != null) {
      mc.gameMode.stopDestroyBlock();
    }
    Agent.stop("离开世界，已撤销输入、导航与租约");
    if (connected) resetOnDisconnect();
    else Store.flushPending();
  }

  /**
   * Shared, idempotent disconnect reset used by both the LoggingOut event and the tick-side
   * connection loss detection. Guarded by {@code connected} so the second caller is a no-op and
   * old-world data (Store scope, sound listeners, client evidence, ...) is never left behind.
   */
  private void resetOnDisconnect() {
    if (!connected) return;
    connected = false;
    CommunityTasks.resetTransientDialogue();
    WatchPowerSaver.resetOnDisconnect();
    ExplorationMemory.leave();
    Store.flushPending();
    Store.disconnect();
    Perception.reset();
    WorldSense.reset();
    DynamicScene.reset();
    ClientEvidence.reset();
    ClientRecipes.clear();
    VisualAssist.reset();
    TooltipCapture.reset();
    AgentPointer.endProbe();
    StatusLink.reset();
    Messages.reset();
    ChatBuffer.clear();
    QuestBookBridge.reset();
    RecentWrites.clear();
    AeWorkflowJob.clearIntents();
    BlueprintPreview.reset();
    BlueprintCapture.reset();
    RestockTask.latest = null;
    SoundSense.detach();
    EnvironmentWatch.reset();
    SoundReflex.reset();
  }

  /** True when virtual input may run now: window focused, or background input is enabled. */
  public static boolean physicalWindowFocused() {
    var mc = Minecraft.getInstance();
    return mc != null && mc.getWindow() != null
        && GLFW.glfwGetWindowAttrib(mc.getWindow().handle(), GLFW.GLFW_FOCUSED) == GLFW.GLFW_TRUE;
  }

  public static boolean inputFocusPermitted() {
    var mc = Minecraft.getInstance();
    if (mc == null || mc.getWindow() == null) return false;
    boolean background = Store.config != null && Store.config.backgroundInput;
    return PermissionPolicy.inputFocusPermitted(background, physicalWindowFocused());
  }

  public static void onWindowFocusChanged(boolean focused) {
    if (!focused) {
      WatchMode.clearPhysicalLedger();
      LocalDialogue.validateContext();
    }
    dev.mibao.companion.neo.input.InputControl.windowFocusChanged(focused);
    if (!focused && (Store.config == null || !Store.config.backgroundInput)) {
      NavigationEngine.cancelActive("window_lost_focus");
      PlayerControls.release();
      VirtualInput.clear();
      AgentPointer.clear();
      AgentPointer.endProbe();
      var mc = Minecraft.getInstance();
      if (mc != null && mc.player != null && mc.gameMode != null) {
        mc.gameMode.stopDestroyBlock();
      }
    }
  }

  @SubscribeEvent
  public void physicalMouse(InputEvent.MouseButton.Pre e) {
    boolean release = e.getAction() == GLFW.GLFW_RELEASE;
    if (!WatchMode.blockButtons()) AgentPointer.intervene();
    var use = Minecraft.getInstance().options.keyUse.getKey();
    if (use.getType() == InputConstants.Type.MOUSE && use.getValue() == e.getButton()) {
      if (release) manualUseLatch.release();
      else if (e.getAction() == GLFW.GLFW_PRESS) manualUseLatch.press();
    }
    if (e.getAction() == GLFW.GLFW_PRESS) Cooperation.human("人工鼠标操作", false);
    boolean handledDialogue = LocalDialogue.mouse(e.getButton(), e.getAction());
    boolean canceled = !release && (handledDialogue || WatchMode.blockButtons());
    if (e.getAction() == GLFW.GLFW_PRESS) {
      WatchMode.recordMousePress(e.getButton(), !canceled);
    }
    if (canceled) {
      e.setCanceled(true);
    }
  }

  @SubscribeEvent
  public void physicalScroll(InputEvent.MouseScrollingEvent e) {
    if (!WatchMode.blockButtons()) AgentPointer.intervene();
    Cooperation.human("人工滚轮操作", false);
    if (LocalDialogue.scroll(e.getScrollDeltaY()) || WatchMode.blockButtons()) e.setCanceled(true);
  }

  @SubscribeEvent
  public void onGatherTooltip(RenderTooltipEvent.GatherComponents e) {
    GuiTooltipProbe.onGather(e);
  }

  @SubscribeEvent
  public void onRenderTooltipPre(RenderTooltipEvent.Pre e) {
    GuiTooltipProbe.onRenderPre(e);
  }

  @SubscribeEvent
  public void releaseWorldInputOnScreenOpen(ScreenEvent.Opening e) {
    if (e.getNewScreen() != null) PlayerControls.release();
  }

  @SubscribeEvent
  public void overlayOnMenu(ScreenEvent.Render.Post e) {
    AgentPointer.render(e.getGuiGraphics());
    HarnessController.frame(e.getScreen());
    if (e.getScreen()
        instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen) {
      if (Store.config.processDetailed)
        Hud.render(e.getGuiGraphics(), e.getScreen().width, e.getScreen().height);
      LocalDialogue.render(e.getGuiGraphics());
      WatchAvatar.render(e.getGuiGraphics(), e.getScreen().width, e.getScreen().height);
    }
  }

  @SubscribeEvent
  public void debugScene(RenderLevelStageEvent e) {
    SceneOverlay.render(e);
  }

  @SubscribeEvent
  public void manualUse(InputEvent.InteractionKeyMappingTriggered e) {
    var mc = Minecraft.getInstance();
    boolean bucket =
        mc.player != null
            && (mc.player.getMainHandItem().getItem() instanceof net.minecraft.world.item.BucketItem
                || mc.player.getOffhandItem().getItem()
                    instanceof net.minecraft.world.item.BucketItem);
    if (e.isUseItem() && !Agent.enabled && bucket && !manualUseLatch.allow()) {
      e.setCanceled(true);
      e.setSwingHand(false);
      return;
    }
    if (e.isUseItem()
        && !Agent.enabled
        && !bucket
        && mc.player != null
        && !mc.player.isShiftKeyDown()
        && mc.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit
        && hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK) {
      var block = mc.level.getBlockState(hit.getBlockPos()).getBlock();
      boolean once =
          block instanceof net.minecraft.world.level.block.DoorBlock
              || block instanceof net.minecraft.world.level.block.TrapDoorBlock
              || block instanceof net.minecraft.world.level.block.FenceGateBlock
              || block instanceof net.minecraft.world.level.block.AbstractChestBlock
              || block instanceof net.minecraft.world.level.block.BarrelBlock
              || block instanceof net.minecraft.world.level.block.AbstractFurnaceBlock
              || block instanceof net.minecraft.world.level.block.CraftingTableBlock;
      if (once && !manualUseLatch.allow()) {
        e.setCanceled(true);
        e.setSwingHand(false);
        return;
      }
    }
    VisualAssist.manual(e.isUseItem() ? "玩家使用物品/方块" : "玩家交互");
    if (Agent.enabled && e.isUseItem()) MenuContext.reset();
    else if (e.isUseItem()
        && Minecraft.getInstance().hitResult instanceof net.minecraft.world.phys.BlockHitResult h
        && h.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK)
      MenuContext.expect(h.getBlockPos());
  }

  @SubscribeEvent
  public void manualMenuClick(ScreenEvent.MouseButtonPressed.Pre e) {
    if (GameInputJob.injecting) return;
    if (Cooperation.active()
        && e.getScreen()
            instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen)
      Cooperation.human("人工接手物品界面", true);
    else if (!WatchMode.active()
        && Agent.enabled
        && (Agent.routine != null
            || Actions.job != null
            || Agent.production != null
            || Agent.session != null)
        && e.getScreen()
            instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen)
      Agent.stop("玩家正在操作物品界面，已交还控制权");
    if (e.getScreen() instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen)
      VisualAssist.manual("玩家菜单点击；原始坐标不用于重放");
  }

  @SubscribeEvent
  public void manualMenuRelease(ScreenEvent.MouseButtonReleased.Pre e) {
    if (!GameInputJob.injecting && !WatchMode.allowScreenMouseRelease()) {
      e.setCanceled(true);
    }
  }

  @SubscribeEvent
  public void stopInsideScreen(ScreenEvent.KeyPressed.Pre e) {
    // Vanilla does not click ordinary KeyMappings while a container/config screen is open.
    // Handle the user's rebound function-key stop before that screen consumes it (never hijack printable keys).
    int keyCode = e.getKeyCode();
    if ((Agent.enabled || Actions.job != null || LocalDialogue.editing)
        && keyCode >= GLFW.GLFW_KEY_F1
        && keyCode <= GLFW.GLFW_KEY_F25
        && STOP.matches(new net.minecraft.client.input.KeyEvent(keyCode, e.getScanCode(), 0))) {
      while (STOP.consumeClick()) {}
      Agent.stop("界面内紧急停止");
      e.setCanceled(true);
    }
  }

  @SubscribeEvent
  public void chat(ClientChatReceivedEvent e) {
    var mc = Minecraft.getInstance();
    if (mc.player == null) return;
    String text = e.getMessage().getString();
    String senderName = "";
    String senderUuidStr = e.getSender() != null ? e.getSender().toString() : "";
    if (e.getSender() != null && mc.getConnection() != null) {
      var senderInfo = mc.getConnection().getPlayerInfo(e.getSender());
      if (senderInfo != null) senderName = senderInfo.getProfile().name();
    }
    String chatKind = e instanceof ClientChatReceivedEvent.System ? "system" : "player";
    ChatBuffer.record(
        Store.scope(), chatKind, senderName, senderUuidStr, text, System.currentTimeMillis());
    HarnessController.chatEvent(chatKind, senderName, text);
    if (e instanceof ClientChatReceivedEvent.System) {
      CommandJob.feedback(e.getMessage());
      TargetedInteractionJob.observeSystemMessage(e.getMessage());
    }
    if (!ClientRolePolicy.shouldProcessPublicChat(
        mc.player.getGameProfile().name(),
        Store.config.owner,
        Agent.enabled,
        Store.hasControl())) return;
    String rawBody =
        e instanceof ClientChatReceivedEvent.Player player
            ? player.getPlayerChatMessage().signedContent()
            : text;
    List<String> knownOthers = new ArrayList<>();
    if (mc.getConnection() != null) {
      for (var pInfo : mc.getConnection().getOnlinePlayers()) {
        if (pInfo != null && pInfo.getProfile() != null) knownOthers.add(pInfo.getProfile().name());
      }
    }
    for (var m : Store.data.members) {
      if (m != null && m.name != null && !m.name.isBlank()) knownOthers.add(m.name);
    }
    String botGameName = mc.player.getGameProfile().name();
    MentionPolicy.ExtractedMention extracted =
        MentionPolicy.extractMention(
            rawBody, Store.config.name, botGameName, Store.config.mentionAliases, knownOthers);
    if (extracted == null && !(e instanceof ClientChatReceivedEvent.Player)) {
      extracted =
          MentionPolicy.extractMention(
              text, Store.config.name, botGameName, Store.config.mentionAliases, knownOthers);
    }
    boolean cryptographicallySigned =
        e instanceof ClientChatReceivedEvent.Player signedPlayer
            && signedPlayer.getPlayerChatMessage().hasSignature();
    if (extracted == null) {
      if (e.getSender() != null && mc.getConnection() != null && !Messages.isOwnReply(text)) {
        var info = mc.getConnection().getPlayerInfo(e.getSender());
        if (info != null) {
          String senderUuid = e.getSender().toString();
          String sender = info.getProfile().name();
          if (CommunityTasks.hasActiveFollowupOrBurst(senderUuid)
              && !MentionPolicy.mentionsOtherPlayer(
                  rawBody, Store.config.name, botGameName, Store.config.mentionAliases, knownOthers)) {
            try {
              CommunityTasks.receiveFollowup(senderUuid, sender, rawBody, cryptographicallySigned);
            } catch (Exception failure) {
              Messages.teamReport(
                  sender, "续话未执行：" + Rules.clean(failure.getMessage(), 180), Store.config.teamReport);
            }
          }
        }
      }
      return;
    }
    if (e.getSender() == null || mc.getConnection() == null) {
      TaskTimeline.add("mention_no_sender_uuid", Rules.clean(text, 120), "");
      HarnessController.unverifiedSystemMention(extracted.alias(), text);
      return;
    }
    var info = mc.getConnection().getPlayerInfo(e.getSender());
    if (info == null) {
      TaskTimeline.add("mention_unknown_player", Rules.clean(text, 120), "");
      HarnessController.unverifiedSystemMention(extracted.alias(), text);
      return;
    }
    String sender = info.getProfile().name();
    if (sender.equalsIgnoreCase(botGameName) && Messages.isOwnReply(text)) return;
    try {
      CommunityTasks.receiveMention(
          e.getSender().toString(), sender, extracted, rawBody, cryptographicallySigned);
    } catch (Exception failure) {
      Messages.teamReport(
          sender, "接单未执行：" + Rules.clean(failure.getMessage(), 180), Store.config.teamReport);
    }
  }
}
