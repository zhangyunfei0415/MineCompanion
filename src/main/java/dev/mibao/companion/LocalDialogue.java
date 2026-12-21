package dev.mibao.companion;

import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

/**
 * Local overlay: never opens ChatScreen, sends chat packets or replaces the active machine Screen.
 */
public final class LocalDialogue {
  public record Line(long id, String role, String text) {}

  private static final Deque<Line> lines = new ArrayDeque<>();
  private static long sequence, lastMessage;
  private static EditBox box;
  private static Object editingPlayer, editingLevel;
  private static boolean restoreGrab;
  public static boolean editing;
  private static int width, height, offset;
  private static String draft = "";
  private static long wrappedSequence = -1;
  private static int wrappedWidth = -1;
  private static List<net.minecraft.util.FormattedCharSequence> cachedWrapped = List.of();

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public static void add(String role, String text) {
    if (text == null || text.isBlank() || text.startsWith("{") || text.startsWith("[")) return;
    lines.addLast(new Line(++sequence, role, Rules.clean(text, 1200)));
    lastMessage = System.currentTimeMillis();
    if (offset > 0) offset++;
    while (lines.size() > 100) lines.removeFirst();
  }

  public static List<Line> messages() {
    return List.copyOf(lines);
  }

  public static void reset() {
    close("dialogue reset", false);
    lines.clear();
    box = null;
    draft = "";
    offset = 0;
    wrappedSequence = -1;
    wrappedWidth = -1;
    cachedWrapped = List.of();
    ProcessHud.reset();
  }

  public static void toggle() {
    if (editing) close();
    else open();
  }

  private static void open() {
    var mc = mc();
    if (mc == null || mc.player == null || mc.level == null || mc.gui.screen() != null
        || !Companion.physicalWindowFocused()) return;
    if (!WatchMode.keyHookSeen) {
      Companion.notifyUser("[LOCAL_INPUT_UNAVAILABLE]");
      return;
    }
    layout();
    editingPlayer = mc.player;
    editingLevel = mc.level;
    restoreGrab = mc.mouseHandler.isMouseGrabbed();
    editing = true;
    Store.config.localDialogue = true;
    box.setFocused(true);
    try {
      BaritoneNavigation.stopIfInputBlocked();
      NavigationEngine.cancelActive("local_dialogue");
      PlayerControls.release();
      VirtualInput.clear();
      AgentPointer.clear();
      AgentPointer.endProbe();
      dev.mibao.companion.neo.input.InputControl.stop("local dialogue took physical input");
      LocalExecutor.textEntryStarted();
    } finally {
      mc.mouseHandler.releaseMouse();
    }
  }

  public static void close() {
    close("user closed dialogue", true);
  }

  public static void close(String reason, boolean restoreMouse) {
    if (!editing) return;
    var mc = mc();
    boolean restore = restoreMouse && restoreGrab && mc != null
        && editingPlayer == mc.player && editingLevel == mc.level;
    editing = false;
    editingPlayer = editingLevel = null;
    restoreGrab = false;
    if (box != null) {
      draft = box.getValue();
      box.setFocused(false);
    }
    if (restore) WatchMode.restoreWorldMouse();
  }

  static void validateContext() {
    if (!editing) return;
    var mc = mc();
    if (mc == null || mc.player != editingPlayer || mc.level != editingLevel || mc.gui.screen() != null
        || !Companion.physicalWindowFocused()) close("dialogue context changed", false);
  }

  private static void layout() {
    int w = mc().getWindow().getGuiScaledWidth(), h = mc().getWindow().getGuiScaledHeight();
    var r = Hud.layout(w, h).dialogue();
    if (box == null || width != w || height != h) {
      if (box != null) draft = box.getValue();
      box =
          new DeskEditBox(
                  mc().font,
                  r.x() + 6,
                  r.bottom() - 28,
                  Math.max(20, r.width() - 12),
                  18,
                  Component.literal("本地伙伴对话"))
              .placeholder("输入指令或聊天，Enter 发送...");
      box.setMaxLength(2000);
      box.setValue(draft);
    }
    width = w;
    height = h;
    box.setX(r.x() + 6);
    box.setY(r.bottom() - 28);
    box.setWidth(Math.max(20, r.width() - 12));
    box.setFocused(editing);
  }

  public static boolean key(int key, int scan, int mods) {
    if (!editing) return false;
    layout();
    if (key == GLFW.GLFW_KEY_TAB) {
      close("opening timeline", false);
      mc().gui.setScreen(new TaskTimelineScreen(null));
      return true;
    }
    if (key == GLFW.GLFW_KEY_ESCAPE) {
      close();
      return true;
    }
    if (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) {
      String text = box.getValue().trim();
      box.setValue("");
      draft = "";
      offset = 0;
      if (!text.isBlank()) submit(text);
      return true;
    }
    VirtualInput.physicalText(() -> box.keyPressed(new net.minecraft.client.input.KeyEvent(key, scan, mods)));
    return true;
  }

  public static boolean character(int code, int mods) {
    if (!editing) return false;
    layout();
    VirtualInput.physicalText(
        () -> {
          for (char c : Character.toChars(code)) box.charTyped(new net.minecraft.client.input.CharacterEvent(c));
        });
    return true;
  }

  private static void submit(String text) {
    add("你", text);
    HarnessController.userMessage(text);
    switch (text) {
      case "/stop", "停止" -> Agent.stop("本地对话急停");
      case "/pause", "暂停" -> Agent.pause(true);
      case "/resume", "继续" -> Agent.pause(false);
      case "/watch" -> WatchMode.toggle();
      case "/ok" -> Hud.FEED.acknowledge();
      default -> {
        Hud.FEED.acknowledge();
        close("explicit submission", true);
        Agent.submit(text, true);
      }
    }
  }

  public static boolean mouse(int button, int action) {
    if (!editing) return false;
    layout();
    double x = mc().mouseHandler.xpos() * width / mc().getWindow().getScreenWidth(),
        y = mc().mouseHandler.ypos() * height / mc().getWindow().getScreenHeight();
    if (action == GLFW.GLFW_PRESS) {
      if (ProcessHud.click(x, y, button)) return true;
      if (!Store.config.processDetailed && Store.config.hud && button == 0
          && Hud.clickCompactToggle(x, y)) {
        ProcessHud.toggle();
        return true;
      }
      var r = Hud.layout(width, height).dialogue();
      String a = "推理强度:" + PlanningPolicy.title(Store.config.planningEffort),
          b = "执行风格:" + (ExecutionStyle.fluent(Store.config.executionStyle) ? "快速" : "严谨");
      int split = r.x() + 7 + mc().font.width(a) + 12, end = split + mc().font.width(b) + 8;
      if (button == 0 && y >= r.bottom() - 11 && y < r.bottom() && x >= r.x() + 7 && x < end) {
        if (x < split)
          Store.config.planningEffort = PlanningPolicy.next(Store.config.planningEffort);
        else
          Store.config.executionStyle =
              ExecutionStyle.fluent(Store.config.executionStyle) ? "STRICT" : "FLUENT";
        Store.save();
        return true;
      }
      box.mouseClicked(new net.minecraft.client.input.MouseButtonEvent(x, y, new net.minecraft.client.input.MouseButtonInfo(button, 0)), false);
    }
    return true;
  }

  public static boolean scroll(double delta) {
    if (!editing) return false;
    layout();
    double mx = mc().mouseHandler.xpos() * width / mc().getWindow().getScreenWidth(),
        my = mc().mouseHandler.ypos() * height / mc().getWindow().getScreenHeight();
    if (ProcessHud.scroll(mx, my, delta)) return true;
    offset = Math.max(0, offset + (delta > 0 ? 1 : -1));
    return true;
  }

  public static void render(GuiGraphicsExtractor g) {
    if (mc().player == null
        || !Store.config.localDialogue
        || mc().gui.hud.isHidden()
        || mc().gui.screen() != null && !editing) return;
    layout();
    var r = Hud.layout(width, height).dialogue();
    int size = r.width(), x = r.x(), y = r.y();
    if (size < 100) return;
    UiTheme t = UiTheme.current();
    boolean recent = System.currentTimeMillis() - lastMessage < 15_000;
    if (!editing && !recent) {
      if (WatchMode.active())
        g.text(
            mc().font,
            Companion.DIALOGUE.getTranslatedKeyMessage().getString() + " 本地交流",
            x + 7,
            r.bottom() - 10,
            t.textSecondary(),
            false);
      return;
    }
    UiDraw.fillRounded(
        g, x, y, size, r.height(), t.hudBg(Store.config.hudOpacity), t.border());
    UiDraw.fillHGradient(g, x + 1, y, size - 2, 1, t.accent(), t.accentAlt());
    // Cache styled wrapping across frames until a message is added or panel width changes.
    if (wrappedSequence != sequence || wrappedWidth != size) {
      var list = new ArrayList<net.minecraft.util.FormattedCharSequence>();
      for (var line : lines)
        list.addAll(
            mc().font.split(Component.literal(line.role() + "：" + line.text()), size - 14));
      cachedWrapped = List.copyOf(list);
      wrappedSequence = sequence;
      wrappedWidth = size;
    }
    var wrapped = cachedWrapped;
    offset = Math.min(offset, Math.max(0, wrapped.size() - 1));
    int end = Math.max(0, wrapped.size() - offset), start = Math.max(0, end - (editing ? 3 : 2));
    int yy = y + 4;
    for (int i = start; i < end; i++) {
      g.text(mc().font, wrapped.get(i), x + 7, yy, t.text(), false);
      yy += 10;
    }
    if (editing) {
      box.extractRenderState(g, 0, 0, 0);
      String a = "推理强度:" + PlanningPolicy.title(Store.config.planningEffort),
          b = "执行风格:" + (ExecutionStyle.fluent(Store.config.executionStyle) ? "快速" : "严谨");
      g.text(mc().font, a, x + 7, r.bottom() - 9, t.accent(), false);
      g.text(
          mc().font, b, x + 7 + mc().font.width(a) + 12, r.bottom() - 9, t.accent(), false);
      int startX = x + 7 + mc().font.width(a) + 12 + mc().font.width(b) + 12;
      if (r.right() - startX > 70)
        g.text(
            mc().font,
            mc().font
                .plainSubstrByWidth(
                    "仅本地，不发公屏（公屏回复"
                        + (Store.config.publicReply ? "已单独开启" : "关闭")
                        + "）· Enter发送 · Esc收起",
                    r.right() - startX - 5),
            startX,
            r.bottom() - 9,
            t.textSecondary(),
            false);
    } else
      g.text(
          mc().font,
          Companion.DIALOGUE.getTranslatedKeyMessage().getString() + " 本地交流",
          x + 7,
          r.bottom() - 9,
          t.textSecondary(),
          false);
  }
}
