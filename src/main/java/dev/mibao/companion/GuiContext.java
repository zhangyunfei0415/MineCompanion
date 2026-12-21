package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.components.events.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;

/**
 * Observe the actual container screen; no guessed coordinates, desktop input, chat, or settings
 * fields.
 */
public final class GuiContext {
  private static long view;
  private static Screen screen;
  private static String stamp = "";
  private static String widgetStamp = "";
  private static List<net.minecraft.world.item.ItemStack> observed = List.of();
  private static net.minecraft.world.item.ItemStack observedCursor =
      net.minecraft.world.item.ItemStack.EMPTY;
  private static final Map<Integer, AbstractWidget> widgets = new LinkedHashMap<>();

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  private static void require() {
    if (!(mc().gui.screen() instanceof AbstractContainerScreen)
            && !(mc().gui.screen() instanceof net.minecraft.client.gui.screens.inventory.LecternScreen)
        || mc().player.containerMenu.slots.size() > 512)
      throw new IllegalArgumentException("仅支持当前物品GUI且最多512槽；其他界面或虚拟仓储需专用适配");
  }

  static List<AbstractWidget> snapshotWidgets(Screen targetScreen) {
    if (!(targetScreen instanceof ContainerEventHandler parent)) return List.of();
    var prev = new LinkedHashMap<>(widgets);
    widgets.clear();
    collect(parent, 0);
    var out = List.copyOf(widgets.values());
    widgets.clear();
    widgets.putAll(prev);
    return out;
  }

  private static void collect(ContainerEventHandler parent, int depth) {
    if (depth > 4 || widgets.size() >= 128) return;
    for (var child : parent.children()) {
      if (child instanceof AbstractWidget w && widgets.size() < 128) widgets.put(widgets.size(), w);
      if (child instanceof ContainerEventHandler nested) collect(nested, depth + 1);
    }
  }

  private static String stamp() {
    return stamp(true);
  }

  private static String stamp(boolean contents) {
    var m = mc().player.containerMenu;
    StringBuilder s =
        new StringBuilder(
            m.containerId
                + ":"
                + m.getStateId()
                + ":"
                + mc().gui.screen().width
                + ":"
                + mc().gui.screen().height);
    if (!contents)
      s = new StringBuilder(m.containerId + ":" + mc().gui.screen().width + ":" + mc().gui.screen().height);
    if (contents) {
      if (m instanceof net.minecraft.world.inventory.LecternMenu lectern)
        s.append("|page:").append(lectern.getPage());
      for (var slot : m.slots)
        s.append('|')
            .append(slot.getItem().getCount())
            .append(':')
            .append(WorldSense.fingerprint(slot.getItem()));
      s.append('|')
          .append(m.getCarried().getCount())
          .append(':')
          .append(WorldSense.fingerprint(m.getCarried()));
    }
    for (var w : widgets.values())
      s.append('|')
          .append(w.getClass().getName())
          .append(':')
          .append(w.getX())
          .append(':')
          .append(w.getY())
          .append(':')
          .append(w.getWidth())
          .append(':')
          .append(w.getHeight())
          .append(':')
          .append(w.active)
          .append(':')
          .append(w.visible)
          .append(':')
          .append(w.getMessage().getString())
          .append(':')
          .append(w instanceof EditBox e ? e.getValue() : "");
    for (var slot : m.slots)
      s.append("|layout:")
          .append(slot.getClass().getName())
          .append(':')
          .append(slot.x)
          .append(',')
          .append(slot.y)
          .append(':')
          .append(slot.container == mc().player.getInventory());
    return s.toString();
  }

  public static JsonObject observe() {
    require();
    JsonObject out = Actions.inspectMenuContents(0, 512);
    // inspect_menu owns the observation number: gui_view and view_id share one sequence, so a
    // view taken here also satisfies click_slot and vice versa.
    capture(out);
    out.addProperty("screen_class", screen.getClass().getName());
    out.addProperty("gui_width", screen.width);
    out.addProperty("gui_height", screen.height);
    out.addProperty("vanilla_resync_supported", MenuRefresh.supported());
    out.addProperty("menu_resync_mode", MenuRefresh.mode());
    out.add("vanilla_options", VanillaMenuModel.observe());
    var semanticControls = new JsonArray();
    var options = out.getAsJsonObject("vanilla_options");
    for (String kind : new String[] {"patterns", "enchant_options", "offers", "recipes"}) {
      if (!options.has(kind) || !options.get(kind).isJsonArray()) continue;
      for (var option : options.getAsJsonArray(kind)) {
        var control = option.getAsJsonObject().deepCopy();
        control.addProperty("kind", kind);
        control.addProperty("tool", "gui_action");
        control.addProperty("gui_view", view);
        control.addProperty("coordinate_independent", true);
        semanticControls.add(control);
      }
    }
    out.add("self_drawn_controls", semanticControls);
    var geometry = new JsonObject();
    if (screen instanceof AbstractContainerScreen<?> ac) {
      geometry.addProperty("gui_left", ac.getGuiLeft());
      geometry.addProperty("gui_top", ac.getGuiTop());
      geometry.addProperty("image_width", ac.getXSize());
      geometry.addProperty("image_height", ac.getYSize());
    }
    geometry.addProperty("gui_scale", mc().getWindow().getGuiScale());
    geometry.addProperty("framebuffer_width", mc().gameRenderer.mainRenderTarget().width);
    geometry.addProperty("framebuffer_height", mc().gameRenderer.mainRenderTarget().height);
    geometry.addProperty("slot_coordinates", "container_local; add gui_left/gui_top");
    geometry.addProperty("widget_coordinates", "logical_gui_absolute");
    out.add("geometry", geometry);
    String pSig = VisualAssist.portableSignature();
    String lSig = VisualAssist.layoutSignature();
    out.addProperty("semantic_signature", VisualAssist.signature());
    out.addProperty("portable_signature", pSig);
    out.addProperty("portable_layout_signature", lSig);
    JsonObject dataObj = new JsonObject();
    for (var entry : MenuContext.dataSnapshot().entrySet()) {
      dataObj.addProperty(Integer.toString(entry.getKey()), entry.getValue());
    }
    out.add("container_data", dataObj);
    out.addProperty("data_revision", MenuContext.dataRevision());
    var match =
        UiProfileStore.match(
            pSig, lSig, currentBlockId(), mc().player.containerMenu.getClass().getName());
    if (match != null) {
      JsonObject matched = match.entry().profile().summaryJson(match.entry().trust());
      matched.addProperty("match_source", match.entry().source());
      matched.addProperty("match_score", match.score());
      if (!match.entry().bundleId().isEmpty()) {
        matched.addProperty("bundle_id", match.entry().bundleId());
      }
      out.add("matched_ui_profile", matched);
    }
    if (RsTerminalBridge.available())
      try {
        out.add("rs_network", RsTerminalBridge.observe("", 0, 20));
      } catch (RuntimeException | LinkageError e) {
        out.addProperty("rs_network_unavailable", Rules.clean(e.getMessage(), 180));
      }
    if (AeTerminalBridge.available())
      try {
        out.add("ae_network", AeTerminalBridge.observe("", 0, 20));
      } catch (RuntimeException | LinkageError e) {
        out.addProperty("ae_network_unavailable", Rules.clean(e.getMessage(), 180));
      }
    if (Store.config.wirelessTerminalAdapt) {
      try {
        var caps = WirelessTerminalAdapter.inspectOpenMenu();
        out.add("container_capabilities", caps.toJson());
        var binding = WirelessTerminalAdapter.currentBinding();
        if (binding.isWirelessMenu()) {
          out.add("wireless_binding", WirelessTerminalAdapter.summaryJson());
        }
      } catch (RuntimeException | LinkageError ignored) {
      }
    }
    if (mc().player.containerMenu
        instanceof net.minecraft.world.inventory.AbstractFurnaceMenu furnace) {
      JsonObject state = new JsonObject();
      state.addProperty("lit", furnace.isLit());
      state.addProperty("burn_progress_scaled", furnace.getBurnProgress());
      state.addProperty("lit_progress_scaled", furnace.getLitProgress());
      state.addProperty("note", "进度为客户端同步刻度，产物数量仍查输出槽");
      out.add("furnace", state);
    }
    JsonArray controls = new JsonArray();
    for (var e : widgets.entrySet()) {
      var w = e.getValue();
      JsonObject o = new JsonObject();
      o.addProperty("widget", e.getKey());
      o.addProperty("x", w.getX());
      o.addProperty("y", w.getY());
      o.addProperty("width", w.getWidth());
      o.addProperty("height", w.getHeight());
      o.addProperty("label", Rules.clean(w.getMessage().getString(), 200));
      o.addProperty(
          "kind",
          w instanceof EditBox ? "text" : w instanceof AbstractButton ? "button" : "observe_only");
      o.addProperty("active", w.active);
      o.addProperty("visible", w.visible);
      if (w instanceof EditBox box) o.addProperty("has_text", !box.getValue().isEmpty());
      controls.add(o);
    }
    out.add("widgets", controls);
    out.addProperty(
        "guidance",
        "槽位用途未知时先观察/请求视觉，不按位置猜测。按钮触发不等于生产成功。鼠标物品先stow_cursor，再close_screen退出。虚拟槽优先jei_transfer_recipe或gui_slot_target；can_pickup=false不等于无法编辑配方。");
    return out;
  }

  static void captureMenuSnapshot(JsonObject result) {
    if (!(mc().gui.screen() instanceof AbstractContainerScreen<?>)
        || mc().player.containerMenu.slots.size() > 512) return;
    capture(result);
  }

  private static void capture(JsonObject result) {
    screen = mc().gui.screen();
    widgets.clear();
    collect(screen, 0);
    stamp = stamp();
    widgetStamp = stamp(false);
    observed = mc().player.containerMenu.slots.stream().map(s -> s.getItem().copy()).toList();
    observedCursor = mc().player.containerMenu.getCarried().copy();
    view = result.get("view_id").getAsLong();
    result.addProperty("gui_view", view);
  }

  public static void validate(long expected) {
    require();
    widgets.clear();
    collect(mc().gui.screen(), 0);
    if (!GuiGuard.valid(expected, view, screen, mc().gui.screen(), stamp, stamp()))
      throw new IllegalArgumentException(
          ViewReject.stale("界面/内容/按钮/尺寸已改变，请重新inspect_gui，不复用旧GUI编号", expected, view));
  }

  private static void validateWidgets(long expected) {
    require();
    widgets.clear();
    collect(mc().gui.screen(), 0);
    if (!GuiGuard.valid(expected, view, screen, mc().gui.screen(), widgetStamp, stamp(false)))
      throw new IllegalArgumentException(
          ViewReject.stale("界面/控件已改变，请重新inspect_gui", expected, view));
  }

  public static void validateSlot(long expected, int slot) {
    require();
    MenuContext.validateStored(expected, slot);
    validateWidgets(expected);
    var m = mc().player.containerMenu;
    if (slot < 0
        || slot >= observed.size()
        || slot >= m.slots.size()
        || !StackSyncMatcher.syncStable(observed.get(slot), m.getSlot(slot).getItem())
        || !StackSyncMatcher.syncStable(observedCursor, m.getCarried()))
      throw new IllegalArgumentException(
          ViewReject.stale("目标槽位或鼠标物品已改变，请重新inspect_gui", expected, view));
  }

  public static AbstractWidget widget(long expected, int index) {
    validateWidgets(expected);
    var w = widgets.get(index);
    if (w == null || !w.active || !w.visible)
      throw new IllegalArgumentException("[GUI_TARGET_INVALID] 按钮不存在、隐藏或不可用");
    return w;
  }

  public static String summary() {
    var o = observe();
    StringBuilder s =
        new StringBuilder(
            "GUI观察编号 "
                + o.get("gui_view")
                + "；菜单 "
                + o.get("menu_kind")
                + "；共 "
                + o.get("total_slots")
                + " 槽。\n");
    int n = 0;
    for (var el : o.getAsJsonArray("slots")) {
      var v = el.getAsJsonObject();
      if (!v.get("player_inventory").getAsBoolean() || v.get("count").getAsInt() > 0) {
        s.append("槽")
            .append(v.get("menu_slot"))
            .append(' ')
            .append(v.get("role").getAsString())
            .append(' ')
            .append(v.get("id").getAsString())
            .append('×')
            .append(v.get("count"))
            .append('\n');
        if (++n >= 12) break;
      }
    }
    for (var el : o.getAsJsonArray("widgets")) {
      var v = el.getAsJsonObject();
      s.append("控件")
          .append(v.get("widget"))
          .append(' ')
          .append(v.get("kind").getAsString())
          .append(' ')
          .append(v.get("label").getAsString())
          .append('\n');
      if (++n >= 18) break;
    }
    return s.toString();
  }

  public static String point(JsonObject a) {
    validate(Rules.requiredLong(a, "gui_view"));
    double x = Rules.requiredDouble(a, "x"), y = Rules.requiredDouble(a, "y");
    String space = Agent.str(a, "space", "gui");
    if (space.equals("framebuffer")) {
      var p =
          GuiGeometry.toGui(
              x,
              y,
              mc().gameRenderer.mainRenderTarget().width,
              mc().gameRenderer.mainRenderTarget().height,
              screen.width,
              screen.height);
      x = p.x();
      y = p.y();
    } else if (!space.equals("gui")) throw new IllegalArgumentException("space为gui/framebuffer");
    if (!Double.isFinite(x)
        || !Double.isFinite(y)
        || !GuiGeometry.inside(x, y, 0, 0, screen.width, screen.height))
      throw new IllegalArgumentException("坐标不在当前GUI中");
    boolean target = false;
    if (screen instanceof AbstractContainerScreen<?> ac)
      for (var slot : mc().player.containerMenu.slots)
        if (GuiGeometry.inside(x, y, ac.getGuiLeft() + slot.x, ac.getGuiTop() + slot.y, 16, 16))
          throw new IllegalArgumentException("坐标命中物品槽，须用gui_slot取得服务器核验");
    for (var widget : widgets.values())
      if (widget.active
          && widget.visible
          && GuiGeometry.inside(
              x, y, widget.getX(), widget.getY(), widget.getWidth(), widget.getHeight()))
        target = true;
    if (!target)
      throw new IllegalArgumentException(
          "[GUI_SEMANTIC_ACTION_REQUIRED]"
              + " 未命中已观察控件；织布图案/附魔等请用inspect_gui.self_drawn_controls的gui_action和index");
    int button = SkillCatalog.bounded(a, "button", 0, 0, 1);
    var evt = new net.minecraft.client.input.MouseButtonEvent(x, y, new net.minecraft.client.input.MouseButtonInfo(button, 0));
    boolean handled = screen.mouseClicked(evt, false);
    screen.mouseReleased(evt);
    invalidate();
    return handled ? "界面控件点击已发送一次；功能效果未核验，请重新观察。" : "部分完成：控件未接收点击，不重放。";
  }

  public static void invalidate() {
    view = 0;
    screen = null;
    stamp = "";
    widgets.clear();
  }

  public static String currentBlockId() {
    var pos = MenuContext.source();
    if (pos == null || mc().level == null || !mc().level.hasChunkAt(pos)) return "";
    return net.minecraft.core.registries.BuiltInRegistries.BLOCK
        .getKey(mc().level.getBlockState(pos).getBlock())
        .toString();
  }

  public static List<UiProfile.LiveSlot> liveSlots() {
    var p = mc().player;
    if (p == null) return List.of();
    var m = p.containerMenu;
    List<UiProfile.LiveSlot> out = new ArrayList<>(m.slots.size());
    for (int i = 0; i < m.slots.size(); i++) {
      var s = m.getSlot(i);
      var stack = s.getItem();
      String itemId =
          net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
      String fp = stack.isEmpty() ? "" : WorldSense.fingerprint(stack);
      out.add(
          new UiProfile.LiveSlot(
              i, s.x, s.y, s.container == p.getInventory(), itemId, stack.getCount(), fp));
    }
    return List.copyOf(out);
  }

  public static UiProfile resolveProfile(String requestedId) {
    if (requestedId != null && !requestedId.isBlank()) {
      var found = UiProfileStore.get(requestedId.trim());
      if (found == null) throw new IllegalArgumentException("未找到 UiProfile：" + requestedId);
      return found.profile();
    }
    var m = mc().player == null ? null : mc().player.containerMenu;
    String menuClass = m == null ? "" : m.getClass().getName();
    var match =
        UiProfileStore.match(
            VisualAssist.portableSignature(),
            VisualAssist.layoutSignature(),
            currentBlockId(),
            menuClass);
    if (match == null) {
      throw new IllegalArgumentException(
          "当前界面尚未匹配任何 UiProfile；请先 inspect_gui / inspect_tooltip 并用 ui_profile_draft 创建或传入 profile");
    }
    return match.entry().profile();
  }

  /** The unique active widget with this label; null when absent or ambiguous (never the first). */
  public static AbstractWidget findActiveWidgetByLabel(String label) {
    var all = findActiveWidgetsByLabel(label);
    return all.size() == 1 ? all.get(0) : null;
  }

  /** Every active, visible widget whose label equals {@code label}, in traversal order. */
  public static List<AbstractWidget> findActiveWidgetsByLabel(String label) {
    require();
    widgets.clear();
    collect(mc().gui.screen(), 0);
    List<AbstractWidget> found = new ArrayList<>();
    for (var w : widgets.values()) {
      if (w.active && w.visible && w.getMessage().getString().equals(label)) found.add(w);
    }
    return found;
  }

  public static int[] validateRelativePoint(long expectedView, int dx, int dy) {
    validate(expectedView);
    if (Panel.managing(mc().gui.screen())) {
      throw new IllegalArgumentException("禁止操作伴侣管理面板");
    }
    if (!(mc().gui.screen() instanceof AbstractContainerScreen<?> ac)) {
      throw new IllegalArgumentException("[WRONG_CONTEXT] gui_relative_point 需要容器界面");
    }
    int x = ac.getGuiLeft() + dx;
    int y = ac.getGuiTop() + dy;
    if (x < 0 || y < 0 || x >= ac.width || y >= ac.height) {
      throw new IllegalArgumentException("[INPUT_BOUNDS] 相对偏移超出当前GUI窗口：(" + x + "," + y + ")");
    }
    for (var slot : mc().player.containerMenu.slots) {
      if (GuiGeometry.inside(x, y, ac.getGuiLeft() + slot.x, ac.getGuiTop() + slot.y, 16, 16)) {
        throw new IllegalArgumentException(
            "相对坐标命中标准物品槽，须使用 gui_slot / gui_put_role / gui_take_role 取得服务端核验");
      }
    }
    return new int[] {x, y};
  }
}
