package dev.mibao.companion;

import com.google.gson.JsonObject;
import dev.mibao.companion.neo.follow.NeoFollowController;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/** One owner of the optional pathfinder and its global settings during a navigation. */
public final class BaritoneNavigation implements NavigationEngine {
  private static final class Api {
    final Method getProvider;
    final Method getPrimaryBaritone;
    final Method getSettings;
    final Constructor<?> newGoalNear;
    final Method getCustomGoalProcess;
    final Method setGoalAndPath;
    final Method getMineProcess;
    final Method mineByName;
    final Method isActive;
    final Method getPathingBehavior;
    final Method getInProgress;
    final Method isPathing;
    final Method cancelEverything;

    Api() throws ReflectiveOperationException {
      Class<?> baritoneApi = Class.forName("baritone.api.BaritoneAPI");
      getProvider = baritoneApi.getMethod("getProvider");
      getSettings = baritoneApi.getMethod("getSettings");
      getPrimaryBaritone =
          Class.forName("baritone.api.IBaritoneProvider").getMethod("getPrimaryBaritone");
      Class<?> iBaritone = Class.forName("baritone.api.IBaritone");
      getCustomGoalProcess = iBaritone.getMethod("getCustomGoalProcess");
      getMineProcess = iBaritone.getMethod("getMineProcess");
      getPathingBehavior = iBaritone.getMethod("getPathingBehavior");
      newGoalNear =
          Class.forName("baritone.api.pathing.goals.GoalNear")
              .getConstructor(BlockPos.class, int.class);
      setGoalAndPath =
          Class.forName("baritone.api.process.ICustomGoalProcess")
              .getMethod("setGoalAndPath", Class.forName("baritone.api.pathing.goals.Goal"));
      mineByName =
          Class.forName("baritone.api.process.IMineProcess")
              .getMethod("mineByName", int.class, String[].class);
      isActive = Class.forName("baritone.api.process.IBaritoneProcess").getMethod("isActive");
      Class<?> behaviorType = Class.forName("baritone.api.behavior.IPathingBehavior");
      getInProgress = behaviorType.getMethod("getInProgress");
      isPathing = behaviorType.getMethod("isPathing");
      cancelEverything = behaviorType.getMethod("cancelEverything");
    }
  }

  private static volatile Api cachedApi;
  private static BaritoneNavigation owner;
  private static final java.util.function.Consumer<ClientTickEvent.Pre> INPUT_GUARD =
      event -> stopIfInputBlocked();
  private static boolean guardInstalled;

  private static boolean worldInputPermitted() {
    return Navigator.motionAllowed() && Minecraft.getInstance().screen == null;
  }

  /** Called synchronously when the text overlay takes focus, and before each pathfinder tick. */
  public static void stopIfInputBlocked() {
    if (owner != null && !worldInputPermitted()) cancelActive("world_input_blocked");
  }
  private static String diagnostic = "idle";
  private final Map<Object, Object> previous = new LinkedHashMap<>();
  private Object instance;
  private boolean mining, cancelled;
  private boolean startedAirborne;
  private double startY;
  private int airborneTicks;
  private static java.util.List<Object> protectedBlocks;

  private static Api api() throws ReflectiveOperationException {
    Api a = cachedApi;
    if (a == null) {
      a = new Api();
      cachedApi = a;
    }
    return a;
  }

  private Object acquire() throws ReflectiveOperationException {
    if (owner != null && owner != this)
      throw new IllegalStateException("another_navigation_active");
    Api a = api();
    Object provider = a.getProvider.invoke(null);
    instance = a.getPrimaryBaritone.invoke(provider);
    if (!guardInstalled) {
      NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, INPUT_GUARD);
      guardInstalled = true;
    }
    NeoFollowController.stopForNavigation();
    FollowControl.suspend("Baritone takeover");
    owner = this;
    NavigationEngine.registerActive(this);
    return a.getSettings.invoke(null);
  }

  @Override
  public String id() {
    return "baritone";
  }

  @Override
  public boolean available() {
    if (!"baritone".equals(NavigationEngine.configured())) return false;
    try {
      api();
      return true;
    } catch (ReflectiveOperationException | LinkageError e) {
      return false;
    }
  }

  @Override
  public boolean start(BlockPos target) {
    if (!worldInputPermitted()) {
      diagnostic = "world_input_blocked";
      return false;
    }
    if (!"baritone".equals(NavigationEngine.configured())) {
      diagnostic = "disabled_by_navEngine";
      return false;
    }
    if (owner != null && owner != this) {
      diagnostic = "another_navigation_active";
      return false;
    }
    try {
      cancelled = false;
      Object settings = acquire();
      Api a = api();
      boolean protectedBreak = protectBlockEntities(settings);
      boolean full = "FULL".equals(Store.config.permission) || Store.config.fullGameControl;
      setting(
          settings,
          "allowBreak",
          NavigationPermissions.canBreak()
              && (full || Store.config.allowMine)
              && (MiningExpedition.active() != null || Store.config.navigationBreak)
              && protectedBreak
              && MiningExpedition.navigationTerrain());
      setting(
          settings,
          "allowPlace",
          NavigationPermissions.canPlace()
              && (full || Store.config.allowPlace)
              && MiningExpedition.navigationTerrain());
      setting(settings, "allowBreakAnyway", java.util.List.of());
      setting(
          settings,
          "allowInventory",
          NavigationPermissions.canPlace() && MiningExpedition.navigationTerrain());
      setting(settings, "allowParkour", false);
      Object goal = a.newGoalNear.newInstance(target, 1);
      Object process = a.getCustomGoalProcess.invoke(instance);
      owner = this;
      recordAerialBaseline();
      a.setGoalAndPath.invoke(process, goal);
      diagnostic = "running";
      return true;
    } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
      diagnostic = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
      stop();
      return false;
    }
  }

  boolean startMining(
      java.util.List<net.minecraft.world.level.block.Block> blocks,
      boolean terrain,
      int durability) {
    if (!worldInputPermitted()) {
      diagnostic = "world_input_blocked";
      return false;
    }
    if (!"baritone".equals(NavigationEngine.configured()) || !available()) {
      diagnostic = "disabled_by_navEngine";
      return false;
    }
    try {
      Object settings = acquire();
      Api a = api();
      setting(settings, "allowBreak", terrain);
      setting(settings, "allowBreakAnyway", java.util.List.copyOf(blocks));
      setting(settings, "allowPlace", terrain && NavigationPermissions.canPlace());
      setting(settings, "allowInventory", false);
      setting(settings, "autoTool", false);
      setting(settings, "allowParkour", false);
      setting(settings, "mineScanDroppedItems", false);
      setting(settings, "allowOnlyExposedOres", !terrain);
      setting(settings, "maxCachedWorldScanCount", 0);
      setting(settings, "itemSaver", true);
      setting(settings, "itemSaverThreshold", durability);
      Object process = a.getMineProcess.invoke(instance);
      String[] ids =
          blocks.stream()
              .map(b -> net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).toString())
              .toArray(String[]::new);
      mining = true;
      recordAerialBaseline();
      a.mineByName.invoke(process, 0, ids);
      diagnostic = "mining";
      return true;
    } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
      diagnostic = "mine: " + e.getClass().getSimpleName() + " " + String.valueOf(e.getMessage());
      stop();
      return false;
    }
  }

  boolean miningActive() {
    if (!mining || instance == null) return false;
    try {
      Api a = api();
      Object process = a.getMineProcess.invoke(instance);
      return (boolean) a.isActive.invoke(process);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return false;
    }
  }

  private void setting(Object settings, String name, Object value)
      throws ReflectiveOperationException {
    Object setting = settings.getClass().getField(name).get(settings);
    Field field = setting.getClass().getField("value");
    previous.putIfAbsent(setting, field.get(setting));
    field.set(setting, value);
  }

  public boolean active() {
    if (instance == null) return false;
    try {
      Api a = api();
      Object behavior = a.getPathingBehavior.invoke(instance);
      java.util.Optional<?> calculation =
          (java.util.Optional<?>) a.getInProgress.invoke(behavior);
      return (boolean) a.isPathing.invoke(behavior) || calculation.isPresent();
    } catch (ReflectiveOperationException | RuntimeException e) {
      return false;
    }
  }

  public void stop() {
    if (instance != null) {
      try {
        Api a = api();
        Object behavior = a.getPathingBehavior.invoke(instance);
        a.cancelEverything.invoke(behavior);
      } catch (ReflectiveOperationException | RuntimeException e) {
        diagnostic = "cancel: " + e.getClass().getSimpleName();
      }
    }
    previous.forEach(
        (setting, value) -> {
          try {
            setting.getClass().getField("value").set(setting, value);
          } catch (ReflectiveOperationException e) {
            diagnostic = "restore: " + e.getClass().getSimpleName();
          }
        });
    previous.clear();
    instance = null;
    mining = false;
    if (owner == this) owner = null;
    NavigationEngine.clearActive(this);
  }

  /** Navigation-only paths never break block-entity blocks (containers, machines, cables). */
  private boolean protectBlockEntities(Object settings) {
    try {
      if (protectedBlocks == null) {
        var blocks = new java.util.ArrayList<Object>();
        for (var block : net.minecraft.core.registries.BuiltInRegistries.BLOCK)
          if (block instanceof net.minecraft.world.level.block.EntityBlock) blocks.add(block);
        protectedBlocks = java.util.List.copyOf(blocks);
      }
      Object setting = settings.getClass().getField("blocksToDisallowBreaking").get(settings);
      Object current = setting.getClass().getField("value").get(setting);
      var merged = new java.util.LinkedHashSet<Object>();
      if (current instanceof java.util.Collection<?> existing) merged.addAll(existing);
      merged.addAll(protectedBlocks);
      setting(settings, "blocksToDisallowBreaking", new java.util.ArrayList<>(merged));
      return true;
    } catch (ReflectiveOperationException | RuntimeException e) {
      diagnostic = "protect: " + e.getClass().getSimpleName();
      return false;
    }
  }

  private void recordAerialBaseline() {
    var player = Minecraft.getInstance().player;
    if (player == null) return;
    startedAirborne =
        player.getAbilities().flying || player.isFallFlying() || !player.onGround();
    startY = player.getY();
    airborneTicks = 0;
  }

  private static volatile boolean aerialAbortPending;
  private static volatile String aerialAbortReason = "";

  static void clearAerialAbort() {
    aerialAbortPending = false;
    aerialAbortReason = "";
  }

  static boolean isAerialAbortActive() {
    return aerialAbortPending;
  }

  static String consumeAerialAbort() {
    if (!aerialAbortPending) return "";
    String reason = aerialAbortReason;
    aerialAbortPending = false;
    aerialAbortReason = "";
    return reason;
  }

  /**
   * A ground-mode path that unexpectedly enters flight or sustained ascent must yield. The guard
   * releases this mod's path and virtual inputs only; it never changes flight state or equipment.
   */
  public static void guardAerial() {
    BaritoneNavigation active = owner;
    if (active == null) return;
    var mc = Minecraft.getInstance();
    var player = mc.player;
    if (player == null) return;
    if (player.onGround()) active.airborneTicks = 0;
    else if (!active.startedAirborne) active.airborneTicks++;
    var decision =
        FlightProtectionPolicy.evaluate(
            new FlightProtectionPolicy.Observation(
                player.getAbilities().flying,
                player.isFallFlying(),
                player.onGround(),
                active.startedAirborne,
                true,
                player.getY() - active.startY,
                active.airborneTicks,
                player.isInWater() || player.isInLava() || player.onClimbable()));
    if (!decision.releaseOwnInputs()) return;
    aerialAbortPending = true;
    aerialAbortReason =
        "[AERIAL_GUARD] 地面导航期间意外升空或触发飞行防护（"
            + decision.reason()
            + "），已强制中止导航并禁止切飞";
    active.cancelled = true;
    active.stop();
    PlayerControls.release();
    VirtualInput.clear();
    diagnostic = "aerial_guard:" + decision.reason();
  }

  /** Cancels this mod's active Baritone path/mine process; the owning navigator re-plans on resume. */
  public static void cancelActive(String reason) {
    try {
      BaritoneNavigation active = owner;
      if (active == null) return;
      active.cancelled = true;
      active.stop();
      diagnostic = "cancelled: " + String.valueOf(reason);
    } catch (RuntimeException | LinkageError e) {
      // An interruption must never fail because the optional pathfinder misbehaved.
    }
  }

  @Override
  public void cancel(String reason) {
    try {
      cancelled = true;
      stop();
      diagnostic = "cancelled: " + String.valueOf(reason);
    } catch (RuntimeException | LinkageError e) {
      // An interruption must never fail because the optional pathfinder misbehaved.
    }
  }

  @Override
  public boolean consumeCancelled() {
    boolean value = cancelled;
    cancelled = false;
    return value;
  }

  static boolean externalActive() {
    return owner != null;
  }

  @Override
  public JsonObject engineStatus() {
    return status();
  }

  public static JsonObject status() {
    JsonObject result = new JsonObject();
    String configured = NavigationEngine.configured();
    boolean available;
    if (!"baritone".equals(configured)) {
      available = false;
    } else {
      try {
        api();
        available = true;
      } catch (ReflectiveOperationException | LinkageError e) {
        available = false;
      }
    }
    result.addProperty("configured_engine", configured);
    result.addProperty("available", available);
    result.addProperty(
        "backend",
        owner == null ? "idle" : owner.mining ? "baritone_mining" : "baritone_navigation");
    result.addProperty("detail", diagnostic);
    result.addProperty("allow_break", NavigationPermissions.canBreak());
    result.addProperty("allow_place", NavigationPermissions.canPlace());
    return result;
  }
}
