package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.ToggleKeyMapping;
import net.minecraft.client.gui.screens.Screen;
import org.lwjgl.glfw.GLFW;

/** Bounded game-window callbacks. All held input is released by normal job cancellation. */
public final class GameInputJob extends Actions.Job {
  public static boolean injecting;
  private final JsonObject args;
  private final String kind;
  private final int duration, key, mods, button;
  private Screen screen;
  private boolean started, held, clickPending;
  private boolean completing;
  private JsonObject navigationBefore = new JsonObject();
  private double x, y;
  private long worldLease;
  private long dispatchWindow;
  private Object dispatchPlayer;
  private KeyMapping worldMapping;
  private boolean worldMappingOwned, pointerStarted;

  public GameInputJob(JsonObject a, Consumer<String> done) {
    super(done);
    args = a.deepCopy();
    kind = Agent.str(a, "kind", "key");
    duration = GameInputPolicy.ticks(Agent.number(a, "ticks", 1));
    key = Agent.number(a, "key", 256);
    mods = GameInputPolicy.modifiers(Agent.number(a, "modifiers", 0));
    button = Agent.number(a, "button", 0);
    if (!Set.of("key", "text", "click", "drag", "scroll", "move").contains(kind)
        || button < 0
        || button > 2)
      throw new IllegalArgumentException(
          "[ARGUMENT_INVALID] kind为key/text/click/drag/scroll/move，鼠标button为0..2");
    if (kind.equals("key")) GameInputPolicy.key(key);
  }

  private void event(Runnable r) {
    boolean previous = injecting;
    injecting = true;
    try {
      r.run();
    } finally {
      injecting = previous;
    }
  }

  private void screenEvent(Runnable callback) {
    if (screen == null || Minecraft.getInstance().gui.screen() != screen) return;
    try (var scope = VirtualInput.modifierScope(screen, GameInputPolicy.modifierKeys(mods))) {
      event(callback);
    }
  }

  private void pressWorldMapping(KeyMapping mapping) {
    var binding = mapping.getKey();
    var matches = Arrays.stream(Minecraft.getInstance().options.keyMappings)
        .filter(candidate -> candidate.getKey().equals(binding)).toList();
    boolean toggle = matches.stream().anyMatch(ToggleKeyMapping.class::isInstance);
    String refusal = GameInputPolicy.worldKeyRefusal(
        binding.getType() == com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM
            ? binding.getValue() : 0, mods, toggle);
    if (!refusal.isEmpty()) {
      finish("[" + refusal + "] Raw world modifier/toggle holds are unsupported");
      return;
    }
    if (mapping.isUnbound() || !mapping.getKeyConflictContext().isActive()
        || mapping.getKeyModifier() != net.neoforged.neoforge.client.settings.KeyModifier.NONE
        || matches.size() != 1) {
      finish("[WORLD_KEY_UNAVAILABLE] A unique, active and unmodified binding is required");
      return;
    }
    worldMapping = mapping;
    if (mapping.isDown()) {
      finish("[INPUT_IN_USE] Binding is already held; no synthetic press sent");
      return;
    }
    worldMappingOwned = true;
    mapping.setDown(true);
    KeyMapping.click(mapping.getKey());
  }

  private static net.minecraft.client.gui.components.EditBox chatInput(
      net.minecraft.client.gui.screens.ChatScreen chat) {
    if (chat.getFocused() instanceof net.minecraft.client.gui.components.EditBox focused)
      return focused;
    for (var child : chat.children())
      if (child instanceof net.minecraft.client.gui.components.EditBox box) return box;
    return null;
  }

  private double coord(String name, int bound) {
    double v = Rules.requiredDouble(args, name);
    if (!Double.isFinite(v) || v < 0 || v >= bound)
      throw new IllegalArgumentException("[INPUT_BOUNDS] 坐标超出当前GUI");
    return v;
  }

  @Override
  void tick() {
    var mc = Minecraft.getInstance();
    if (!Store.config.fullGameControl) {
      finish("失败：[PERMISSION_REQUIRED] 完全游戏控制已关闭");
      return;
    }
    if (!Companion.inputFocusPermitted() || LocalDialogue.editing || mc.player == null
        || mc.level != world || epoch != Agent.epoch) {
      finish("[INPUT_BLOCKED] Game input not authorized in this context");
      return;
    }
    if (!started) {
      ScreenInput.validate(Rules.requiredLong(args, "screen_view"));
      screen = mc.gui.screen();
      dispatchWindow = mc.getWindow().handle();
      dispatchPlayer = mc.player;
      if (Panel.managing(screen)) {
        finish("失败：不允许Agent修改自己的设置/授权");
        return;
      }
      if (!Store.config.publicReply
          && !Store.config.allowChatTyping
          && (screen instanceof net.minecraft.client.gui.screens.ChatScreen
              || kind.equals("key")
                  && (key == 84
                      || key == 47
                      || mc.options.keyChat.matches(new net.minecraft.client.input.KeyEvent(key, 0, 0))
                      || mc.options.keyCommand.matches(new net.minecraft.client.input.KeyEvent(key, 0, 0))))) {
        finish("失败：[POLICY_DENIED] 公屏输入未授权");
        return;
      }
      if (screen instanceof net.minecraft.client.gui.screens.ChatScreen
          && kind.equals("key")
          && (key == 257 || key == 335)
          && !Store.config.allowChatSubmit) {
        finish("失败：[CHAT_SUBMIT_DENIED] 允许打字但未允许提交，文字保留供玩家检查");
        return;
      }
      // Commands must go through game_command (GameCommandPolicy); the chat box is not a bypass.
      if (screen == null
          && kind.equals("key")
          && (key == 47 || mc.options.keyCommand.matches(new net.minecraft.client.input.KeyEvent(key, 0, 0)))) {
        finish("失败：[COMMAND_VIA_GAME_COMMAND] 不通过按键打开指令框；指令请使用 game_command");
        return;
      }
      if (screen instanceof net.minecraft.client.gui.screens.ChatScreen chat) {
        var box = chatInput(chat);
        if (box == null) {
          finish("失败：[CHAT_INPUT_UNKNOWN] 无法读取聊天输入框内容，未发送输入");
          return;
        }
        String value = box.getValue();
        boolean command = value.stripLeading().startsWith("/");
        if (kind.equals("key") && (key == 257 || key == 335) && command) {
          finish("失败：[COMMAND_VIA_GAME_COMMAND] 聊天框内容是指令，未提交；指令请使用 game_command 校验执行");
          return;
        }
        if (kind.equals("text")) {
          String typed = Agent.str(args, "text", "");
          boolean atStart = value.isBlank() || box.getCursorPosition() == 0;
          if (command || (atStart && typed.stripLeading().startsWith("/"))) {
            finish("失败：[COMMAND_VIA_GAME_COMMAND] 不在聊天框输入指令；指令请使用 game_command");
            return;
          }
        }
      }
      if (!kind.equals("key") && !kind.equals("click") && screen == null) {
        finish("失败：拖动/滚动/文本操作需要当前GUI");
        return;
      }
      started = true;
      if (kind.equals("key")) {
        for (int k : GameInputPolicy.keys(key, mods))
          if (Companion.STOP.matches(new net.minecraft.client.input.KeyEvent(k, 0, 0))
              || Companion.PANEL.matches(new net.minecraft.client.input.KeyEvent(k, 0, 0))
              || Companion.QUICK_START.matches(new net.minecraft.client.input.KeyEvent(k, 0, 0))
              || Companion.WATCH.matches(new net.minecraft.client.input.KeyEvent(k, 0, 0))
              || Companion.COOP.matches(new net.minecraft.client.input.KeyEvent(k, 0, 0))
              || Companion.DIALOGUE.matches(new net.minecraft.client.input.KeyEvent(k, 0, 0))) {
            finish("失败：伙伴控制快捷键保留给玩家");
            return;
          }
        if (screen == null) {
          var bindings = Arrays.stream(mc.options.keyMappings)
              .filter(mapping -> mapping.matches(new net.minecraft.client.input.KeyEvent(key, 0, 0))).toList();
          String refusal = GameInputPolicy.worldKeyRefusal(key, mods,
              bindings.stream().anyMatch(ToggleKeyMapping.class::isInstance));
          if (!refusal.isEmpty()) {
            finish("[" + refusal + "] Raw world modifier/toggle holds are unsupported");
            return;
          }
          if (bindings.size() != 1) {
            finish("[WORLD_KEY_UNAVAILABLE] A unique ordinary world key binding is required");
            return;
          }
          worldLease = VirtualInput.acquireOwnerLease("GameInputJob", Set.of(key));
          if (worldLease == 0) {
            finish("[INPUT_LEASE_DENIED] World key input was not acquired");
            return;
          }
          pressWorldMapping(bindings.getFirst());
        } else {
          held = true;
          screenEvent(() -> screen.keyPressed(new net.minecraft.client.input.KeyEvent(key, 0, mods)));
        }
      } else if (kind.equals("text")) {
        String text = Agent.str(args, "text", "");
        if (text.length() > 1024 || text.codePoints().anyMatch(Character::isISOControl)) {
          finish("失败：文本最多1024字符且不含控制符");
          return;
        }
        for (int c : text.toCharArray()) screenEvent(() -> screen.charTyped(new net.minecraft.client.input.CharacterEvent(c)));
        finish("文本输入已发送到当前焦点；未按Enter，结果需观察。");
        return;
      } else if (screen == null) {
        if (button > 1) {
          finish("失败：世界鼠标仅支持左键攻击/右键使用");
          return;
        }
        if (mods != 0) {
          finish("[UNSUPPORTED_MODIFIER_HOLD] World mouse clicks do not accept raw modifiers");
          return;
        }
        pressWorldMapping(button == 0 ? mc.options.keyAttack : mc.options.keyUse);
      } else {
        x = coord("x", mc.getWindow().getGuiScaledWidth());
        y = coord("y", mc.getWindow().getGuiScaledHeight());
        navigationBefore = ScreenInput.navigationState();
        AgentPointer.begin(x, y);
        pointerStarted = AgentPointer.active();
        if (!pointerStarted) {
          finish("[INPUT_LEASE_DENIED] GUI pointer input was not acquired");
          return;
        }
        ScreenInput.position(x, y);
        if (kind.equals("move")) return;
        if (kind.equals("scroll")) {
          int amount = Agent.number(args, "amount", 1);
          if (amount == 0 || Math.abs((long) amount) > 10) {
            finish("失败：滚动amount为-10..10且非0");
            return;
          }
          screenEvent(() -> screen.mouseScrolled(x, y, 0, amount));
          completing = true;
          return;
        }
        if (button == 2
            && screen instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?>) {
          // Wait one render tick after positioning AgentPointer so hoveredSlot refreshes.
          clickPending = true;
          return;
        }
        held = true;
        AgentPointer.button(button, true);
        screenEvent(() -> ScreenMouseDispatch.click(screen, x, y, button));
      }
      return;
    }
    if (clickPending) {
      if (mc.gui.screen() != screen
          || mc.player != dispatchPlayer
          || mc.getWindow().handle() != dispatchWindow) {
        finish("输入已释放；界面已变化，请重新inspect_screen。");
        return;
      }
      if (pointerStarted) {
        if (!AgentPointer.active()) {
          finish("[INPUT_LEASE_REVOKED] GUI pointer input stopped");
          return;
        }
        AgentPointer.beat();
      }
      clickPending = false;
      held = true;
      AgentPointer.button(button, true);
      screenEvent(() -> ScreenMouseDispatch.click(screen, x, y, button));
      return;
    }
    if (mc.gui.screen() != screen || mc.player != dispatchPlayer || mc.getWindow().handle() != dispatchWindow) {
      finish("输入已释放；界面已变化，请重新inspect_screen。");
      return;
    }
    if (worldLease != 0 && !VirtualInput.beatOwner(worldLease)) {
      finish("[INPUT_LEASE_REVOKED] World key input stopped");
      return;
    }
    if (pointerStarted) {
      if (!AgentPointer.active()) {
        finish("[INPUT_LEASE_REVOKED] GUI pointer input stopped");
        return;
      }
      AgentPointer.beat();
    }
    if (completing) {
      var after = ScreenInput.navigationState();
      finish(
          "输入已发送并释放；导航前="
              + navigationBefore
              + "；导航后="
              + after
              + "；可读导航状态变化="
              + !navigationBefore.equals(after)
              + "。该变化不是任务完成或物品到账证明，请重新观察。");
      return;
    }
    if (kind.equals("key") && screen != null && ticks > 0 && ticks % 4 == 0)
      screenEvent(() -> screen.keyPressed(new net.minecraft.client.input.KeyEvent(key, 0, mods)));
    if (kind.equals("drag")) {
      double tx = coord("to_x", mc.getWindow().getGuiScaledWidth()),
          ty = coord("to_y", mc.getWindow().getGuiScaledHeight());
      double nx = x + (tx - x) / (duration - ticks), ny = y + (ty - y) / (duration - ticks);
      AgentPointer.move(nx, ny);
      ScreenInput.position(nx, ny);
      double dx = nx - x, dy = ny - y;
      screenEvent(() -> screen.mouseDragged(new net.minecraft.client.input.MouseButtonEvent(nx, ny, new net.minecraft.client.input.MouseButtonInfo(button, 0)), dx, dy));
      x = nx;
      y = ny;
    }
    if (++ticks >= duration) completing = true;
  }

  @Override
  void stop() {
    var mc = Minecraft.getInstance();
    try {
      boolean sameContext = epoch == Agent.epoch && mc.level == world && mc.player == dispatchPlayer
          && mc.getWindow().handle() == dispatchWindow && mc.gui.screen() == screen;
      if (held && screen != null && sameContext && !LocalDialogue.editing
          && Companion.inputFocusPermitted()) {
        if (kind.equals("key")) screenEvent(() -> screen.keyReleased(new net.minecraft.client.input.KeyEvent(key, 0, mods)));
        else if (pointerStarted && AgentPointer.active()) {
          screenEvent(() -> ScreenMouseDispatch.release(screen, x, y, button));
        }
      }
      if (worldMappingOwned && worldMapping != null) {
        var binding = worldMapping.getKey();
        // Only clear the ordinary state we set; preserve a real press that took over the binding.
        boolean physicallyDown = switch (binding.getType()) {
          case KEYSYM -> GLFW.glfwGetKey(dispatchWindow, binding.getValue()) == GLFW.GLFW_PRESS;
          case MOUSE -> GLFW.glfwGetMouseButton(dispatchWindow, binding.getValue()) == GLFW.GLFW_PRESS;
          default -> false;
        };
        if (!physicallyDown) worldMapping.setDown(false);
      }
    } catch (RuntimeException releaseFailure) {
      RuntimeStats.add("game_input_release_errors");
    } finally {
      held = false;
      worldMappingOwned = false;
      VirtualInput.releaseOwner(worldLease);
      if (pointerStarted && AgentPointer.active()) AgentPointer.clear();
      pointerStarted = false;
    }
  }
}
