package dev.mibao.companion;

import com.mojang.blaze3d.platform.InputConstants;
import dev.mibao.companion.neo.input.InputControl;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;

/** Physical-input gate only. AI packets/KeyMappings still use their existing permission paths. */
public final class WatchMode {
  private static boolean watching;
  public static boolean keyHookSeen, mouseHookSeen, charHookSeen;

  private record PressKey(long window, int key, int scan) {}
  record PressOrigin(boolean forwarded, Object screen) {}

  record ReleasedPress(long window, int key, int scan, PressOrigin origin) {}

  static final class PressLedger {
    private final Map<PressKey, PressOrigin> presses = new HashMap<>();
    private final Map<PressKey, Integer> missingTicks = new HashMap<>();

    void record(long window, int key, int scan, boolean forwarded, Object screen) {
      var pk = new PressKey(window, key, scan);
      presses.put(pk, new PressOrigin(forwarded, screen));
      missingTicks.remove(pk);
    }

    PressOrigin query(long window, int key, int scan, boolean release) {
      var identity = new PressKey(window, key, scan);
      if (release) {
        PressOrigin exact = presses.remove(identity);
        if (exact != null) {
          missingTicks.remove(identity);
          return exact;
        }
      } else {
        PressOrigin exact = presses.get(identity);
        if (exact != null) return exact;
      }
      PressKey fallback = null;
      for (var candidate : presses.keySet()) {
        if (candidate.window() != window) continue;
        if (key == GLFW.GLFW_KEY_UNKNOWN && scan > 0 && candidate.scan() == scan) {
          fallback = candidate;
          break;
        }
        if (key != GLFW.GLFW_KEY_UNKNOWN && candidate.key() == key) {
          fallback = candidate;
          break;
        }
      }
      if (fallback == null) return null;
      if (release) {
        missingTicks.remove(fallback);
        return presses.remove(fallback);
      }
      return presses.get(fallback);
    }

    void clear() {
      presses.clear();
      missingTicks.clear();
    }

    List<ReleasedPress> reconcile(
        BiPredicate<Long, Integer> isPhysicallyDown, int thresholdTicks) {
      List<ReleasedPress> released = new ArrayList<>();
      if (presses.isEmpty() || isPhysicallyDown == null) return released;
      int limit = Math.max(1, thresholdTicks);
      for (var it = presses.entrySet().iterator(); it.hasNext(); ) {
        var entry = it.next();
        PressKey pk = entry.getKey();
        if (pk.key() == GLFW.GLFW_KEY_UNKNOWN) continue;
        boolean down;
        try {
          down = isPhysicallyDown.test(pk.window(), pk.key());
        } catch (RuntimeException e) {
          continue;
        }
        if (down) {
          missingTicks.remove(pk);
          continue;
        }
        int misses = missingTicks.getOrDefault(pk, 0) + 1;
        if (misses >= limit) {
          it.remove();
          missingTicks.remove(pk);
          released.add(new ReleasedPress(pk.window(), pk.key(), pk.scan(), entry.getValue()));
        } else {
          missingTicks.put(pk, misses);
        }
      }
      return released;
    }
  }

  private static final PressLedger KEYS = new PressLedger();
  private static final PressLedger MOUSE = new PressLedger();
  private static final ThreadLocal<Boolean> MANAGED_GRAB = new ThreadLocal<>();
  private static boolean screenReleaseAllowed;

  public static boolean managedMouseGrab() {
    return Boolean.TRUE.equals(MANAGED_GRAB.get());
  }

  public static void restoreWorldMouse() {
    var mc = Minecraft.getInstance();
    if (mc == null || mc.player == null || mc.level == null || mc.gui.screen() != null
        || LocalDialogue.editing || active() || !Companion.physicalWindowFocused()) return;
    MANAGED_GRAB.set(true);
    try {
      mc.mouseHandler.grabMouse();
    } finally {
      MANAGED_GRAB.remove();
    }
  }

  static boolean forwardedPhysical(KeyMapping mapping) {
    var key = mapping.getKey();
    if (key.getType() == InputConstants.Type.MOUSE) {
      return MOUSE.presses.entrySet().stream().anyMatch(e -> e.getValue().forwarded()
          && e.getValue().screen() == null && e.getKey().key() == key.getValue());
    }
    return KEYS.presses.entrySet().stream().anyMatch(e -> e.getValue().forwarded()
        && e.getValue().screen() == null
        && key.equals(InputConstants.getKey(new net.minecraft.client.input.KeyEvent(e.getKey().key(), e.getKey().scan(), 0))));
  }

  private static void releaseMapping(Minecraft mc, InputConstants.Key input) {
    for (var mapping : mc.options.keyMappings) {
      if (input.equals(mapping.getKey()) && PlayerControls.ordinaryMapping(mapping)) {
        mapping.setDown(false);
      }
    }
  }

  public static void clearPhysicalLedger() {
    var mc = Minecraft.getInstance();
    if (mc != null) {
      KEYS.presses.forEach((key, origin) -> {
        if (origin.forwarded() && origin.screen() == null) {
          releaseMapping(mc, InputConstants.getKey(new net.minecraft.client.input.KeyEvent(key.key(), key.scan(), 0)));
        }
      });
      MOUSE.presses.forEach((key, origin) -> {
        if (origin.forwarded() && origin.screen() == null) {
          releaseMapping(mc, InputConstants.Type.MOUSE.getOrCreate(key.key()));
        }
      });
    }
    KEYS.clear();
    MOUSE.clear();
    screenReleaseAllowed = false;
    Cooperation.clearHeldKeys();
  }

  public static void reconcilePhysicalKeys() {
    if (KEYS.presses.isEmpty()) return;
    var mc = Minecraft.getInstance();
    if (mc == null || mc.getWindow() == null) return;
    long win = mc.getWindow().handle();
    List<ReleasedPress> released =
        KEYS.reconcile((w, key) -> w == win && InputConstants.isKeyDown(mc.getWindow(), key), 2);
    for (var rel : released) {
      if (rel.origin().forwarded() && rel.origin().screen() == null) {
        Cooperation.key(rel.key(), GLFW.GLFW_RELEASE);
        releaseMapping(mc, InputConstants.getKey(new net.minecraft.client.input.KeyEvent(rel.key(), rel.scan(), 0)));
      }
    }
  }

  private static boolean clientWindow(Minecraft mc, long window) {
    return mc != null && mc.getWindow() != null && window == mc.getWindow().handle();
  }

  // Called before vanilla/MCP keyboard dispatch. A release never re-runs today's hotkey policy.
  public static boolean physicalKey(long window, int key, int scan, int action, int mods) {
    var mc = Minecraft.getInstance();
    if (GameInputJob.injecting || !clientWindow(mc, window)) return false;
    keyHookSeen = true;
    if (action == GLFW.GLFW_RELEASE) {
      var origin = KEYS.query(window, key, scan, true);
      if (origin == null) return key == GLFW.GLFW_KEY_F3;
      if (origin.forwarded() && origin.screen() == null) {
        Cooperation.key(key, action);
        if (mc.gui.screen() != null) releaseMapping(mc, InputConstants.getKey(new net.minecraft.client.input.KeyEvent(key, scan, 0)));
      }
      return !origin.forwarded();
    }
    if (action == GLFW.GLFW_REPEAT) {
      var origin = KEYS.query(window, key, scan, false);
      if (origin == null) return true;
      if (!origin.forwarded() && LocalDialogue.editing && mc.gui.screen() == null) {
        LocalDialogue.key(key, scan, mods);
      }
      return !origin.forwarded() || origin.screen() != mc.gui.screen();
    }
    if (action != GLFW.GLFW_PRESS) return false;
    var screen = mc.gui.screen();
    boolean consumed = key(window, key, scan, action, mods)
        || (screen == null && !LocalDialogue.editing && InputControl.keyboard(window, key, scan, action));
    KEYS.record(window, key, scan, !consumed, screen);
    if (!consumed && screen == null) Cooperation.key(key, action);
    return consumed;
  }

  public static boolean beforePhysicalMouse(long window, int button, int action) {
    var mc = Minecraft.getInstance();
    if (GameInputJob.injecting || !clientWindow(mc, window)) return false;
    if (action == GLFW.GLFW_RELEASE) {
      var origin = MOUSE.query(window, button, 0, true);
      screenReleaseAllowed =
          origin != null
              ? (origin.forwarded() && origin.screen() == mc.gui.screen())
              : (!blockButtons() && !LocalDialogue.editing);
      if (origin != null && origin.forwarded() && origin.screen() == null && mc.gui.screen() != null) {
        releaseMapping(mc, InputConstants.Type.MOUSE.getOrCreate(button));
      }
      return false; // Always let vanilla drain its physical latches.
    }
    if (action == GLFW.GLFW_PRESS && InputControl.physicalMouseButton(window, action)) {
      MOUSE.record(window, button, 0, false, mc.gui.screen());
      return true;
    }
    return false;
  }

  static void recordMousePress(int button, boolean forwarded) {
    var mc = Minecraft.getInstance();
    MOUSE.record(mc.getWindow().handle(), button, 0, forwarded, mc.gui.screen());
  }

  static boolean allowScreenMouseRelease() {
    return screenReleaseAllowed;
  }

  public static boolean active() {
    return watching && Agent.enabled && !Cooperation.active();
  }

  public static void toggle() {
    if (Cooperation.active()) {
      Companion.notifyUser("协同模式保留人工操作；切回AI模式后可开启观看");
      return;
    }
    var mc = Minecraft.getInstance();
    if (!Agent.enabled) {
      Companion.notifyUser("先开启AI接管，再切换脱手观看");
      return;
    }
    if (!keyHookSeen) {
      Companion.notifyUser("物理输入桥尚未生效，不能安全启用观看；请查看日志并反馈");
      return;
    }
    watching = !watching;
    AgentPointer.clear();
    if (watching) {
      PlayerControls.isolatePhysical();
      mc.mouseHandler.releaseMouse();
    } else {
      restoreWorldMouse();
    }
    WatchPowerSaver.sync();
    Companion.notifyUser(watching ? "脱手观看：手动鼠标/游戏按键已隔离；本地对话与急停仍可用" : "已退出脱手观看");
  }

  public static void clear() {
    AgentPointer.clear();
    watching = false;
    WatchPowerSaver.sync();
  }

  public static boolean blocksWorldMouse() {
    mouseHookSeen = true;
    return active() || LocalDialogue.editing;
  }

  public static boolean blockButtons() {
    var screen = Minecraft.getInstance().gui.screen();
    return active() && !Panel.managing(screen);
  }

  static boolean isPrintableKey(int key) {
    return (key >= GLFW.GLFW_KEY_SPACE && key <= GLFW.GLFW_KEY_GRAVE_ACCENT)
        || key == GLFW.GLFW_KEY_WORLD_1
        || key == GLFW.GLFW_KEY_WORLD_2;
  }

  public static boolean key(long window, int key, int scan, int action, int mods) {
    var mc = Minecraft.getInstance();
    if (!clientWindow(mc, window) || mc.player == null) return false;
    // The only global hotkey over a real screen is emergency stop, not printable rebindings.
    if ((Agent.enabled || LocalDialogue.editing) && Companion.STOP.matches(new net.minecraft.client.input.KeyEvent(key, scan, 0))
        && (mc.gui.screen() == null && !LocalDialogue.editing || key >= GLFW.GLFW_KEY_F1 && key <= GLFW.GLFW_KEY_F25)) {
      if (action == GLFW.GLFW_PRESS) Agent.stop("[PHYSICAL_STOP]");
      return true;
    }
    if (mc.gui.screen() != null) return false;
    if (LocalDialogue.editing && isPrintableKey(key)) {
      if (action != GLFW.GLFW_RELEASE) LocalDialogue.key(key, scan, mods);
      return true;
    }
    if (Companion.QUICK_START.matches(new net.minecraft.client.input.KeyEvent(key, scan, 0))) {
      // Only a bare press in the world starts watching. Screens (chat, signs, key bindings, pause
      // menu), F3 debug combos (F3+F4 game-mode switcher) and the local dialogue keep the key.
      boolean debugCombo =
          com.mojang.blaze3d.platform.InputConstants.isKeyDown(mc.getWindow(), GLFW.GLFW_KEY_F3);
      if (mc.gui.screen() == null && !LocalDialogue.editing && !debugCombo) {
        if (action == GLFW.GLFW_PRESS) startWatching();
        return true;
      }
      if (!LocalDialogue.editing) return false;
    }
    if (Companion.DIALOGUE.matches(new net.minecraft.client.input.KeyEvent(key, scan, 0)) && !(Panel.managing(mc.gui.screen()))) {
      if (action == GLFW.GLFW_PRESS) LocalDialogue.toggle();
      return true;
    }
    if ((Agent.enabled || LocalDialogue.editing) && Companion.WATCH.matches(new net.minecraft.client.input.KeyEvent(key, scan, 0))) {
      if (action == GLFW.GLFW_PRESS) toggle();
      return true;
    }
    if (LocalDialogue.editing && Companion.PANEL.matches(new net.minecraft.client.input.KeyEvent(key, scan, 0))) {
      if (action == GLFW.GLFW_PRESS) {
        LocalDialogue.close();
        mc.gui.setScreen(new WorkbenchScreen());
      }
      return true;
    }
    if (LocalDialogue.editing) {
      if (action != GLFW.GLFW_RELEASE) LocalDialogue.key(key, scan, mods);
      return true;
    }
    if (Companion.COOP.matches(new net.minecraft.client.input.KeyEvent(key, scan, 0))) {
      if (action == GLFW.GLFW_PRESS) {
        if (!Agent.enabled) Agent.start();
        Cooperation.set(!Cooperation.active());
      }
      return true;
    }
    if (!active() || Panel.managing(mc.gui.screen())) return false;
    if (Companion.PANEL.matches(new net.minecraft.client.input.KeyEvent(key, scan, 0))) {
      if (action == GLFW.GLFW_PRESS) mc.gui.setScreen(new WorkbenchScreen());
      return true;
    }
    if (Companion.HUD.matches(new net.minecraft.client.input.KeyEvent(key, scan, 0))) {
      if (action == GLFW.GLFW_PRESS) {
        Store.config.hud = !Store.config.hud;
        Store.save();
      }
      return true;
    }
    if (key == GLFW.GLFW_KEY_ESCAPE && action == GLFW.GLFW_PRESS) {
      boolean itemScreen =
          mc.gui.screen() instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
      boolean safe = itemScreen && InventorySession.canClose();
      Agent.manualPause();
      if (safe) {
        mc.player.closeContainer();
        GuiContext.invalidate();
      }
      restoreWorldMouse();
      return true;
    }
    return true;
  }

  public static boolean character(long window, int code, int mods) {
    if (GameInputJob.injecting) return false;
    charHookSeen = true;
    var mc = Minecraft.getInstance();
    if (mc == null || mc.player == null || mc.getWindow() == null || window != mc.getWindow().handle()) return false;
    if (mc.gui.screen() != null) return false;
    if (LocalDialogue.editing) return LocalDialogue.character(code, mods);
    return active();
  }

  public static void startWatching() {
    var mc = Minecraft.getInstance();
    if (mc.player == null || mc.level == null) return;
    if (mc.player.isDeadOrDying()
        || (Agent.paused && PauseControl.source == PauseControl.Source.DEATH_RECOVERY)) {
      Companion.notifyUser("死亡恢复中：快速启动不会解除暂停，请等待重生流程完成后再开启观看");
      return;
    }
    LocalDialogue.close("watch", false);
    if (!Agent.enabled) Agent.start();
    if (Cooperation.active()) Cooperation.set(false);
    if (Agent.paused) Agent.pause(false);
    if (!active()) toggle();
  }
}
