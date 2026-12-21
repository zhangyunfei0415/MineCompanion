package dev.mibao.companion;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/** Game-local polling, with separate scoped GUI modifiers and expiring world input owners. */
public final class VirtualInput {
  public interface Scope extends AutoCloseable {
    @Override void close();
  }

  private static final Scope NO_SCOPE = () -> {};
  private static final ThreadLocal<Boolean> PHYSICAL = new ThreadLocal<>();
  private static final FrameStack FRAMES = new FrameStack();
  private static final VirtualKeyState state = new VirtualKeyState();
  private static final String LEGACY = "legacy";
  private static String owner;
  private static Object player, level;
  private static long token, sequence, legacyToken;
  private static volatile long frameGeneration;
  public static boolean keyHookSeen, focusHookSeen;

  public static void physicalText(Runnable action) {
    Boolean old = PHYSICAL.get();
    PHYSICAL.set(true);
    try {
      action.run();
    } finally {
      if (old == null) PHYSICAL.remove();
      else PHYSICAL.set(old);
    }
  }

  public static boolean modifierKey(int key) {
    return key >= 340 && key <= 347;
  }

  private static boolean scopedModifier(int key) {
    return modifierKey(key) && key != 343 && key != 347;
  }

  public static boolean passthrough(long window) {
    if (Boolean.TRUE.equals(PHYSICAL.get())) return true;
    var mc = Minecraft.getInstance();
    return mc == null || mc.getWindow() == null || mc.getWindow().handle() != window;
  }

  record FrameContext(long window, Object screen, Object player, Object level, long epoch, long generation) {}

  static final class FrameStack {
    private final ThreadLocal<Frame> current = new ThreadLocal<>();

    private static final class Frame {
      final FrameContext context;
      final Set<Integer> keys;
      final Frame parent;
      boolean closed;

      Frame(FrameContext context, Set<Integer> keys, Frame parent) {
        this.context = context;
        this.keys = keys;
        this.parent = parent;
      }
    }

    Scope push(FrameContext context, Collection<Integer> keys) {
      Set<Integer> valid = new HashSet<>();
      if (keys != null) for (int key : keys) if (scopedModifier(key)) valid.add(key);
      Frame frame = new Frame(context, Set.copyOf(valid), current.get());
      current.set(frame);
      Thread thread = Thread.currentThread();
      return () -> {
        if (Thread.currentThread() != thread) throw new IllegalStateException("Foreign input scope");
        frame.closed = true;
        Frame top = current.get();
        while (top != null && top.closed) top = top.parent;
        if (top == null) current.remove();
        else current.set(top);
      };
    }

    int query(FrameContext ctx, int key) {
      Frame f = current.get();
      if (f == null || !scopedModifier(key)) return -1;
      var expected = f.context;
      if (expected.window != ctx.window || expected.screen != ctx.screen
          || expected.player != ctx.player || expected.level != ctx.level
          || expected.epoch != ctx.epoch || expected.generation != ctx.generation) return -1;
      return f.keys.contains(key) ? 1 : 0;
    }
  }

  private static FrameContext context(Minecraft mc, long window) {
    return new FrameContext(window, mc.gui.screen(), mc.player, mc.level, Agent.epoch, frameGeneration);
  }

  public static Scope modifierScope(Screen expectedScreen, Collection<Integer> modifierKeys) {
    var mc = Minecraft.getInstance();
    if (expectedScreen == null || mc == null || !mc.isSameThread() || mc.getWindow() == null
        || mc.gui.screen() != expectedScreen || !Agent.enabled || Agent.paused
        || LocalDialogue.editing || !Companion.inputFocusPermitted()) {
      return NO_SCOPE;
    }
    return FRAMES.push(context(mc, mc.getWindow().handle()), modifierKeys);
  }

  private static boolean world(Minecraft mc) {
    return mc != null && mc.isSameThread() && mc.getWindow() != null
        && Agent.enabled && !Agent.paused && !LocalDialogue.editing && mc.gui.screen() == null
        && mc.player != null && mc.player.isAlive() && mc.level != null && !mc.isPaused()
        && Companion.inputFocusPermitted();
  }

  private static boolean live(Minecraft mc, long now) {
    return token != 0 && world(mc) && player == mc.player && level == mc.level
        && state.active(mc.getWindow().handle(), Agent.epoch, now);
  }

  public static long acquireOwnerLease(String requestedOwner, Collection<Integer> keys) {
    if (requestedOwner == null || requestedOwner.isBlank() || keys == null || keys.isEmpty()
        || keys.stream().anyMatch(key -> key == null || key < 0 || modifierKey(key))) return 0L;
    var mc = Minecraft.getInstance();
    if (!world(mc)) return 0L;
    long now = System.nanoTime();
    if (live(mc, now) && !requestedOwner.equals(owner)) return 0L;
    owner = requestedOwner;
    player = mc.player;
    level = mc.level;
    token = ++sequence;
    state.begin(mc.getWindow().handle(), Agent.epoch, now, keys);
    return token;
  }

  public static boolean beatOwner(long leaseToken) {
    var mc = Minecraft.getInstance();
    long now = System.nanoTime();
    return leaseToken != 0 && leaseToken == token && live(mc, now)
        && state.beatIfActive(mc.getWindow().handle(), Agent.epoch, now);
  }

  public static void releaseOwner(long leaseToken) {
    if (leaseToken == 0 || leaseToken != token) return;
    state.clear();
    token = 0;
    owner = null;
    player = level = null;
  }

  public static void begin(Collection<Integer> keys) {
    if (keys == null || keys.isEmpty()) {
      releaseOwner(legacyToken);
      legacyToken = 0;
      return;
    }
    legacyToken = acquireOwnerLease(LEGACY, keys);
  }

  public static void beat() {
    beatOwner(legacyToken);
  }

  public static void clear() {
    releaseOwner(token);
    legacyToken = 0;
    frameGeneration++;
  }

  public static boolean owned() {
    return token != 0;
  }

  public static int keyState(long window, int key) {
    keyHookSeen = true;
    if (key < 0 || passthrough(window)) return -1;
    var mc = Minecraft.getInstance();
    if (modifierKey(key)) {
      if (!mc.isSameThread() || !Agent.enabled || Agent.paused || LocalDialogue.editing
          || !Companion.inputFocusPermitted()) return -1;
      return FRAMES.query(context(mc, window), key);
    }
    long now = System.nanoTime();
    return live(mc, now) ? state.query(window, Agent.epoch, now, key) : -1;
  }
}
