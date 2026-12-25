package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import net.minecraft.client.*;
import net.minecraft.client.gui.screens.inventory.*;
import net.minecraft.client.player.ClientInput;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec2;
import net.minecraft.client.player.LocalPlayer;
import net.neoforged.neoforge.client.settings.KeyModifier;

public final class PlayerControls {
  private static final InputOwnership<KeyMapping> held = new InputOwnership<>();
  private static final Set<KeyMapping> clicked = new HashSet<>();
  private static boolean eating;
  public static long generation;

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  private static final String MOTION_SNEAK = "player-controls-motion";
  private static long keyLease, sneakSequence, sneakToken, sneakSampleToken, sneakSampleTick, ticks;
  private static String sneakOwner;
  private static LocalPlayer movementPlayer;
  private static Object movementLevel;
  private static long movementEpoch;
  private static boolean sprintRequested;

  public static boolean isModifierKeyCode(int keyCode) {
    return VirtualInput.modifierKey(keyCode);
  }

  static boolean ordinaryMapping(KeyMapping key) {
    return key != null && !(key instanceof ToggleKeyMapping)
        && !(key.getKey().getType() == com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM
            && isModifierKeyCode(key.getKey().getValue()));
  }

  private static boolean authorized() {
    var mc = mc();
    return mc != null && mc.player != null && mc.level != null && mc.player.isAlive()
        && Agent.enabled && !Agent.paused && mc.gui.screen() == null && !mc.isPaused()
        && !LocalDialogue.editing && Companion.inputFocusPermitted()
        && !NavigationEngine.anyExternalActive()
        && !dev.mibao.companion.neo.input.InputControl.isArmed()
        && !Cooperation.yielding();
  }

  private static boolean movementCurrent() {
    var mc = mc();
    return mc != null && movementPlayer == mc.player && movementLevel == mc.level
        && movementEpoch == Agent.epoch;
  }

  private static void bindMovement() {
    if (!movementCurrent()) release();
    movementPlayer = mc().player;
    movementLevel = mc().level;
    movementEpoch = Agent.epoch;
  }

  public static long requestSneak(String owner) {
    if (owner == null || owner.isBlank() || !authorized() || mc().player.isPassenger()) return 0L;
    bindMovement();
    if (sneakToken != 0) return owner.equals(sneakOwner) ? sneakToken : 0L;
    sneakOwner = owner;
    sneakToken = ++sneakSequence;
    return sneakToken;
  }

  public static boolean sneakTickApplied(long token) {
    return token != 0 && token == sneakToken && token == sneakSampleToken
        && ticks > sneakSampleTick && movementCurrent() && authorized()
        && !mc().player.isPassenger() && mc().player.isShiftKeyDown();
  }

  public static void releaseSneak(long token) {
    if (token == 0 || token != sneakToken) return;
    sneakToken = sneakSampleToken = 0;
    sneakOwner = null;
  }

  static void completedVanillaTick() {
    ticks++;
  }

  static boolean mergedSneak(boolean vanilla, boolean ai) {
    return vanilla || ai;
  }

  public static void setMoveVector(ClientInput input, float leftImpulse, float forwardImpulse) {
    float lenSq = leftImpulse * leftImpulse + forwardImpulse * forwardImpulse;
    Vec2 v =
        lenSq > 1.0f
            ? new Vec2(leftImpulse, forwardImpulse).normalized()
            : new Vec2(leftImpulse, forwardImpulse);
    ((dev.mibao.companion.neo.mixin.ClientInputAccessor) input).minecompanion$setMoveVector(v);
  }

  public record OverlayInput(
      boolean up,
      boolean down,
      boolean left,
      boolean right,
      float forwardImpulse,
      float leftImpulse,
      boolean shiftKeyDown) {}

  static OverlayInput computeMovementOverlay(
      OverlayInput current,
      boolean aiUp,
      boolean aiDown,
      boolean aiLeft,
      boolean aiRight,
      boolean aiSneak,
      boolean playerMovingSlowly,
      boolean canSlowBySneak,
      double sneakSpeedAttr) {
    boolean shift = mergedSneak(current.shiftKeyDown(), aiSneak);
    boolean validAttr = Double.isFinite(sneakSpeedAttr) && sneakSpeedAttr >= 0.0;
    float scale = validAttr ? (float) Math.min(1.0, sneakSpeedAttr) : 0.0f;
    boolean directional = aiUp || aiDown || aiLeft || aiRight;
    boolean shouldSlow = playerMovingSlowly || (aiSneak && canSlowBySneak);
    if (directional) {
      boolean up = current.up() || aiUp;
      boolean down = current.down() || aiDown;
      boolean left = current.left() || aiLeft;
      boolean right = current.right() || aiRight;
      float rawFwd = (up ? 1.0f : 0.0f) - (down ? 1.0f : 0.0f);
      float rawLeft = (left ? 1.0f : 0.0f) - (right ? 1.0f : 0.0f);
      float mult = shouldSlow ? scale : 1.0f;
      return new OverlayInput(up, down, left, right, rawFwd * mult, rawLeft * mult, shift);
    }
    float fwd = current.forwardImpulse();
    float leftImp = current.leftImpulse();
    if (aiSneak && canSlowBySneak && !playerMovingSlowly) {
      fwd *= scale;
      leftImp *= scale;
    }
    return new OverlayInput(
        current.up(), current.down(), current.left(), current.right(), fwd, leftImp, shift);
  }

  public static void applyMovementOverlay(LocalPlayer player, ClientInput input) {
    var mc = mc();
    if (mc == null || mc.player != player || mc.gui.screen() != null) return;
    boolean external = NavigationEngine.anyExternalActive()
        || dev.mibao.companion.neo.input.InputControl.isArmed();
    Input k = input.keyPresses == null ? Input.EMPTY : input.keyPresses;
    boolean up = k.forward();
    boolean down = k.backward();
    boolean left = k.left();
    boolean right = k.right();
    boolean jump = k.jump();
    boolean shift = k.shift();
    boolean sprint = k.sprint();
    float forwardImpulse = (up ? 1 : 0) - (down ? 1 : 0);
    float leftImpulse = (left ? 1 : 0) - (right ? 1 : 0);
    if (LocalDialogue.editing || (WatchMode.active() && !external)) {
      up = down = left = right = jump = shift = sprint = false;
      forwardImpulse = leftImpulse = 0;
    }
    if (!authorized() || !movementCurrent()) {
      input.keyPresses = new Input(up, down, left, right, jump, shift, sprint);
      setMoveVector(input, leftImpulse, forwardImpulse);
      return;
    }
    var o = mc.options;
    boolean aiSneak = sneakToken != 0 && !player.isPassenger();
    boolean canSlow = !player.getAbilities().flying && !player.isSwimming() && !player.isPassenger();
    double sneakSpeed =
        player.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.SNEAKING_SPEED);
    OverlayInput next =
        computeMovementOverlay(
            new OverlayInput(up, down, left, right, forwardImpulse, leftImpulse, shift),
            held.contains(o.keyUp),
            held.contains(o.keyDown),
            held.contains(o.keyLeft),
            held.contains(o.keyRight),
            aiSneak,
            player.isMovingSlowly(),
            canSlow,
            sneakSpeed);
    up = next.up();
    down = next.down();
    left = next.left();
    right = next.right();
    forwardImpulse = next.forwardImpulse();
    leftImpulse = next.leftImpulse();
    jump |= held.contains(o.keyJump);
    shift = next.shiftKeyDown();
    if (aiSneak && sneakSampleToken != sneakToken) {
      sneakSampleToken = sneakToken;
      sneakSampleTick = ticks;
    }
    input.keyPresses = new Input(up, down, left, right, jump, shift, sprint);
    setMoveVector(input, leftImpulse, forwardImpulse);
    if (sprintRequested && forwardImpulse > 0 && !shift && !player.isPassenger()) {
      if (!player.isSprinting()) player.setSprinting(true);
    }
  }

  private static boolean moveKey(KeyMapping k) {
    var o = mc().options;
    return k == o.keyUp || k == o.keyDown || k == o.keyLeft || k == o.keyRight || k == o.keyJump;
  }

  public static void hold(KeyMapping mapping) {
    if (!authorized()) {
      release();
      return;
    }
    bindMovement();
    var o = mc().options;
    if (mapping == o.keyShift) {
      requestSneak(MOTION_SNEAK);
      return;
    }
    if (mapping == o.keySprint) {
      sprintRequested = true;
      return;
    }
    if (mapping == null || (!moveKey(mapping) && !ordinaryMapping(mapping))) return;
    if (moveKey(mapping)) held.add(mapping);
    else if (!mapping.isDown() && !WatchMode.forwardedPhysical(mapping)) {
      mapping.setDown(true);
      held.add(mapping);
    }
    updatePolling();
  }

  private static void updatePolling() {
    var codes = new HashSet<Integer>();
    for (var k : held) {
      var key = k.getKey();
      if (key.getType() == com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM
          && key.getValue() >= 0 && !isModifierKeyCode(key.getValue())) codes.add(key.getValue());
    }
    if (codes.isEmpty()) {
      VirtualInput.releaseOwner(keyLease);
      keyLease = 0;
    } else keyLease = VirtualInput.acquireOwnerLease("PlayerControls", codes);
  }

  public static void holdFood() {
    if (!authorized()) return;
    hold(mc().options.keyUse);
    eating = held.contains(mc().options.keyUse);
  }

  public static void isolatePhysical() {
    // Watch suppresses consumer input; it does not change physical key latches.
    release();
  }

  public static void reapply() {
    // Never re-press physical mappings across screen/focus transitions.
    if (!authorized()) release();
  }

  public static void motionState(boolean forward, boolean jump) {
    motionState(forward, jump, false, false);
  }

  public static void motionState(boolean forward, boolean jump, boolean sprint, boolean sneak) {
    if (!authorized()) {
      release();
      return;
    }
    bindMovement();
    var o = mc().options;
    if (forward) held.add(o.keyUp); else held.remove(o.keyUp);
    if (jump) held.add(o.keyJump); else held.remove(o.keyJump);
    sprintRequested = sprint && forward;
    if (sneak) requestSneak(MOTION_SNEAK);
    else if (MOTION_SNEAK.equals(sneakOwner)) releaseSneak(sneakToken);
    updatePolling();
  }

  public static void guard() {
    if (!authorized() || !movementCurrent() || (eating && !mc().player.isUsingItem())) {
      release();
      return;
    }
    if (keyLease != 0 && !VirtualInput.beatOwner(keyLease)) release();
  }

  public static void release() {
    if (held.isEmpty() && clicked.isEmpty() && !eating && sneakToken == 0
        && !sprintRequested && keyLease == 0) return;
    VirtualInput.releaseOwner(keyLease);
    keyLease = 0;
    releaseSneak(sneakToken);
    sprintRequested = false;
    held.release(key -> {
      if (mc() != null && !moveKey(key) && ordinaryMapping(key) && !WatchMode.forwardedPhysical(key)) {
        key.setDown(false);
      }
    });
    for (var key : clicked) if (!WatchMode.forwardedPhysical(key)) key.consumeClick();
    clicked.clear();
    eating = false;
    generation++;
  }

  public static KeyMapping motion(String name) {
    return switch (name) {
      case "forward" -> mc().options.keyUp;
      case "back" -> mc().options.keyDown;
      case "left" -> mc().options.keyLeft;
      case "right" -> mc().options.keyRight;
      case "jump" -> mc().options.keyJump;
      case "sneak" -> mc().options.keyShift;
      case "sprint" -> mc().options.keySprint;
      default -> throw new IllegalArgumentException("未知动作");
    };
  }

  private static java.lang.reflect.Field clicks;

  public static String effectiveModifier(KeyMapping key) {
    String known = InputPolicy.knownModifier(key.getName());
    String forge =
        key.getKeyModifier() == KeyModifier.NONE
            ? ""
            : switch (key.getKeyModifier()) {
              case CONTROL -> "CTRL";
              case SHIFT -> "SHIFT";
              case ALT -> "ALT";
              default -> "";
            };
    return InputPolicy.modifiers(known + "+" + forge);
  }

  public static String keyAccess(String name, boolean approved) {
    return InputPolicy.access(
        Store.config.permission,
        Store.config.allowInput,
        ControlPolicy.approved(name, Store.config.allowedKeys),
        approved);
  }

  public static KeyMapping find(String name) {
    var keys =
        Arrays.stream(mc().options.keyMappings).filter(k -> k.getName().equals(name)).toList();
    if (keys.size() != 1) throw new IllegalArgumentException("[UNKNOWN_KEY] 按键注册名不唯一或不存在");
    return keys.get(0);
  }

  public static String blocked(KeyMapping key, String modifiers) {
    if (InputPolicy.protectedKey(key.getName()))
      return "PROTECTED_KEY:原版使用请调用use_hand，破坏请用break_block，实体攻击请用hunt_mobs；不能靠白名单绕过";
    if (key.isUnbound()) return "UNBOUND_KEY:按键未绑定";
    if (!key.getKeyConflictContext().isActive()) return "WRONG_CONTEXT:按键上下文不允许";
    if (!modifiers.isEmpty() && !VirtualInput.keyHookSeen) return "HOOK_UNAVAILABLE:组合键轮询桥尚未生效";
    if (key.getKey().getType() != com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM
        && !modifiers.isEmpty()) return "UNSUPPORTED_KEY_TYPE:组合键目前需要键盘绑定";
    for (var other : mc().options.keyMappings)
      if (other != key
          && !other.isUnbound()
          && other.getKey().equals(key.getKey())
          && conflictsInContext(key.getKeyConflictContext(), other.getKeyConflictContext())
          && !shouldIgnoreConflict(
              key.getName(),
              other.getName(),
              mc().gui.screen() == null,
              other.getKeyConflictContext()
                  == net.neoforged.neoforge.client.settings.KeyConflictContext.GUI,
              Store.config == null ? List.of() : Store.config.customIgnoreKeyConflicts)
          && InputPolicy.conflict(other.getName(), modifiers, effectiveModifier(other)))
        return "KEY_CONFLICT:与 " + other.getName() + " 的完整组合冲突";
    return "";
  }

  public static boolean pressMod(String name, String requested) {
    if (!authorized()) return false;
    var key = find(name);
    String mods = InputPolicy.modifiers(effectiveModifier(key) + "+" + requested);
    String why = blocked(key, mods);
    if (!why.isBlank()) throw new IllegalArgumentException("[" + why + "]");
    if (!keyAccess(name, true).equals("allowed"))
      throw new IllegalArgumentException(
          "[PERMISSION_REQUIRED] 有限模式须允许通用输入并把该注册名加入白名单；FULL全部允许，ASK一次审批");
    if (!mods.isEmpty() || !ordinaryMapping(key)) {
      throw new IllegalArgumentException("[UNSUPPORTED_INPUT] modifier polling and toggle bindings are not synthesized in the world");
    }
    bindMovement();
    if (key.isDown() || WatchMode.forwardedPhysical(key)) return false;
    try {
      if (clicks == null) {
        clicks = KeyMapping.class.getDeclaredField("clickCount");
        clicks.setAccessible(true);
      }
      clicks.setInt(key, clicks.getInt(key) + 1);
      clicked.add(key);
      return true;
    } catch (ReflectiveOperationException ex) {
      release();
      throw new IllegalArgumentException("[KEY_CLICK_UNAVAILABLE] 无法安全投递独立按键，不广播到其他绑定");
    }
  }

  static boolean isGuiOnlyModKey(String keyName) {
    if (keyName == null || keyName.isBlank()) return false;
    String lower = keyName.strip().toLowerCase(Locale.ROOT);
    return lower.contains("invtweaks")
        || lower.contains("sort_inventory")
        || lower.contains("inventory_sort")
        || lower.contains("ftbquests.gui.")
        || lower.contains("key.jei.")
        || lower.contains("key.emi.")
        || lower.contains("key.rei.")
        || lower.contains("key.curios.open")
        || lower.contains("key.inventoryprofiles")
        || lower.endsWith(".gui.move_up")
        || lower.endsWith(".gui.move_down");
  }

  static boolean shouldIgnoreConflict(
      String selectedName,
      String otherName,
      boolean inWorldScreenNull,
      boolean otherContextGuiOnly,
      Collection<String> ignoredConflictKeys) {
    if (WhitelistPolicy.matchesPrefixOrExact(selectedName, ignoredConflictKeys)
        || WhitelistPolicy.matchesPrefixOrExact(otherName, ignoredConflictKeys)) {
      return true;
    }
    return inWorldScreenNull && (otherContextGuiOnly || isGuiOnlyModKey(otherName));
  }

  static boolean conflictsInContext(
      net.neoforged.neoforge.client.settings.IKeyConflictContext selected,
      net.neoforged.neoforge.client.settings.IKeyConflictContext other) {
    return selected.conflicts(other) || other.conflicts(selected) || other.isActive();
  }

  static boolean holdMod(String name) {
    if (!authorized()) return false;
    var key = find(name);
    String mods = effectiveModifier(key);
    String reason = blocked(key, mods);
    if (!reason.isBlank()) throw new IllegalArgumentException("[" + reason + "]");
    if (!keyAccess(name, true).equals("allowed")) {
      throw new IllegalArgumentException("[PERMISSION_REQUIRED] 模组按键需要通用输入与按键授权");
    }
    if (!mods.isEmpty() || !ordinaryMapping(key)
        || key.getKey().getType() != com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM
        || isModifierKeyCode(key.getKey().getValue()) || !VirtualInput.keyHookSeen) {
      throw new IllegalArgumentException("[UNSUPPORTED_INPUT] 持续按住需要普通键盘绑定及轮询桥");
    }
    hold(key);
    if (held.contains(key) && keyLease != 0) return true;
    release();
    return false;
  }

  public static JsonObject context() {
    var p = mc().player;
    JsonObject o = new JsonObject();
    String kind =
        mc().gui.screen() == null
            ? "world"
            : mc().gui.screen() instanceof InventoryScreen
                ? "player_inventory"
                : mc().gui.screen() instanceof AbstractContainerScreen ? "container" : "other_screen";
    o.addProperty("screen_kind", kind);
    o.addProperty("screen_class", mc().gui.screen() == null ? "" : mc().gui.screen().getClass().getName());
    o.addProperty("cursor_occupied", !p.containerMenu.getCarried().isEmpty());
    o.addProperty("can_close_safely", InventorySession.canClose());
    o.addProperty("selected_hotbar", p.getInventory().getSelectedSlot());
    o.addProperty("inventory_full_receipt", InventoryEvidence.fullRevision);
    o.addProperty("held_controls", held.size());
    o.addProperty(
        "foreground_physical",
        org.lwjgl.glfw.GLFW.glfwGetWindowAttrib(
                mc().getWindow().handle(), org.lwjgl.glfw.GLFW.GLFW_FOCUSED)
            == 1);
    o.addProperty("background_input", Store.config.backgroundInput);
    o.addProperty("key_poll_bridge", VirtualInput.keyHookSeen);
    o.addProperty("focus_bridge", VirtualInput.focusHookSeen);
    o.addProperty("panel_key", Companion.PANEL.getTranslatedKeyMessage().getString());
    o.addProperty("stop_key", Companion.STOP.getTranslatedKeyMessage().getString());
    o.addProperty(
        "guidance",
        "先观察界面。open_inventory打开背包；move_inventory准备快捷栏/装备；stow_cursor收好鼠标物品；eat_food核对进食。press_control有界移动；模组按键按FULL/ASK/LIMITED授权；限定模式需通用输入和白名单，实际效果另核验。");
    return o;
  }

  public static JsonArray bindings(String query) {
    JsonArray out = new JsonArray();
    for (var key : mc().options.keyMappings) {
      if (out.size() >= 256) break;
      if (!query.isBlank() && !key.getName().contains(query) && !key.getCategory().id().toString().contains(query))
        continue;
      JsonObject o = new JsonObject();
      o.addProperty("name", key.getName());
      o.addProperty("label", net.minecraft.client.resources.language.I18n.get(key.getName()));
      o.addProperty("category", key.getCategory().id().toString());
      o.addProperty("bound_key", key.getTranslatedKeyMessage().getString());
      o.addProperty("unbound", key.isUnbound());
      o.addProperty("context_active", key.getKeyConflictContext().isActive());
      String mods = effectiveModifier(key);
      String reason = blocked(key, mods);
      o.addProperty("approved", keyAccess(key.getName(), false).equals("allowed"));
      o.addProperty("access", keyAccess(key.getName(), false));
      o.addProperty("modifiers", mods);
      o.addProperty("supported", reason.isBlank());
      o.addProperty("blocked_reason", reason);
      o.addProperty("max_hold_ticks", 200);
      out.add(o);
    }
    return out;
  }
}
