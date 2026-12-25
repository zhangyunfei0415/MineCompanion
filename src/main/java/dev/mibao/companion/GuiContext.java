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
    if (!(mc().screen instanceof AbstractContainerScreen)
            && !(mc().screen instanceof net.minecraft.client.gui.screens.inventory.LecternScreen)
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
                + mc().screen.width
                + ":"
                + mc().screen.height);
    if (!contents)
      s = new StringBuilder(m.containerId + ":" + mc().screen.width + ":" + mc().screen.height);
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
          .append(PlayerSlots.isPlayer(slot, mc().player.getInventory()));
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
    geometry.addProperty("framebuffer_width", mc().getMainRenderTarget().width);
    geometry.addProperty("framebuffer_height", mc().getMainRenderTarget().height);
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
    out.add("data_slots", observeDataSlots(mc().player.containerMenu, dataObj));
    observeMachineResources(mc().player.containerMenu, MenuContext.source(), out);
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
    if (!(mc().screen instanceof AbstractContainerScreen<?>)
        || mc().player.containerMenu.slots.size() > 512) return;
    capture(result);
  }

  private static void capture(JsonObject result) {
    screen = mc().screen;
    widgets.clear();
    collect(screen, 0);
    stamp = stamp();
    widgetStamp = stamp(false);
    observed = mc().player.containerMenu.slots.stream().map(s -> s.getItem().copy()).toList();
    observedCursor = mc().player.containerMenu.getCarried().copy();
    view = result.get("view_id").getAsLong();
    result.addProperty("gui_view", view);
  }

  private static java.lang.reflect.Field dataSlotsField;
  private static boolean dataSlotsFieldSearched;

  private static JsonArray observeDataSlots(
      net.minecraft.world.inventory.AbstractContainerMenu menu, JsonObject fallbackSnapshot) {
    JsonArray arr = new JsonArray();
    try {
      if (!dataSlotsFieldSearched) {
        dataSlotsFieldSearched = true;
        for (String name : new String[] {"dataSlots", "f_38840_"}) {
          try {
            var f = net.minecraft.world.inventory.AbstractContainerMenu.class.getDeclaredField(name);
            f.setAccessible(true);
            dataSlotsField = f;
            break;
          } catch (NoSuchFieldException ignored) {
          }
        }
      }
      if (dataSlotsField != null
          && dataSlotsField.get(menu) instanceof List<?> list
          && !list.isEmpty()) {
        int limit = Math.min(64, list.size());
        for (int i = 0; i < limit; i++) {
          Object entry = list.get(i);
          if (entry instanceof net.minecraft.world.inventory.DataSlot ds) {
            JsonObject row = new JsonObject();
            row.addProperty("index", i);
            row.addProperty("value", ds.get());
            arr.add(row);
          }
        }
      }
    } catch (RuntimeException | ReflectiveOperationException | LinkageError ignored) {
    }
    if (arr.isEmpty() && fallbackSnapshot != null) {
      for (var e : fallbackSnapshot.entrySet()) {
        if (arr.size() >= 64) break;
        JsonObject row = new JsonObject();
        row.addProperty("index", Integer.parseInt(e.getKey()));
        row.addProperty("value", e.getValue().getAsInt());
        arr.add(row);
      }
    }
    return arr;
  }

  private static void observeMachineResources(
      net.minecraft.world.inventory.AbstractContainerMenu menu,
      net.minecraft.core.BlockPos sourcePos,
      JsonObject out) {
    JsonArray fluids = new JsonArray();
    JsonObject energy = null;
    try {
      var level = mc().level;
      net.minecraft.world.level.block.entity.BlockEntity be =
          (level != null && sourcePos != null && level.hasChunkAt(sourcePos))
              ? level.getBlockEntity(sourcePos)
              : null;
      if (be == null) {
        Object probed = probeBlockEntityOnMenu(menu);
        if (probed instanceof net.minecraft.world.level.block.entity.BlockEntity found) be = found;
      }
      if (level != null && sourcePos != null && level.hasChunkAt(sourcePos)) {
        var fh =
            level.getCapability(
                net.neoforged.neoforge.capabilities.Capabilities.Fluid.BLOCK,
                sourcePos,
                null);
        if (fh != null) appendFluidResourceHandler(fh, fluids);
        var es =
            level.getCapability(
                net.neoforged.neoforge.capabilities.Capabilities.Energy.BLOCK,
                sourcePos,
                null);
        if (es != null) energy = buildEnergyJson(es.getAmountAsInt(), es.getCapacityAsInt());
      }
      if (fluids.isEmpty()) probeReflectiveFluids(menu, fluids);
      if (fluids.isEmpty() && be != null) probeReflectiveFluids(be, fluids);
      if (energy == null) energy = probeReflectiveEnergy(menu);
      if (energy == null && be != null) energy = probeReflectiveEnergy(be);
      if (be != null && (fluids.isEmpty() || energy == null)) {
        var tag = NeoItemCompat.blockEntityTag(be);
        var nbtSummary = extractNbtFluidsAndEnergy(tag.toString());
        if (fluids.isEmpty() && nbtSummary.has("fluids")) {
          fluids = nbtSummary.getAsJsonArray("fluids");
        }
        if (energy == null && nbtSummary.has("energy")) {
          energy = nbtSummary.getAsJsonObject("energy");
        }
      }
    } catch (RuntimeException | LinkageError ignored) {
    }
    if (!fluids.isEmpty()) out.add("fluids", fluids);
    if (energy != null) out.add("energy", energy);
  }

  private static Object probeBlockEntityOnMenu(Object menu) {
    if (menu == null) return null;
    for (String mName : new String[] {"getBlockEntity", "getTileEntity", "getTile"}) {
      try {
        var m = menu.getClass().getMethod(mName);
        Object val = m.invoke(menu);
        if (val != null) return val;
      } catch (ReflectiveOperationException | RuntimeException ignored) {
      }
    }
    for (String fName : new String[] {"blockEntity", "tile", "be", "te"}) {
      try {
        var f = menu.getClass().getDeclaredField(fName);
        f.setAccessible(true);
        Object val = f.get(menu);
        if (val != null) return val;
      } catch (ReflectiveOperationException | RuntimeException ignored) {
      }
    }
    return null;
  }

  private static void appendFluidResourceHandler(
      net.neoforged.neoforge.transfer.ResourceHandler<
              net.neoforged.neoforge.transfer.fluid.FluidResource>
          fh,
      JsonArray fluids) {
    int tanks = Math.min(16, fh.size());
    for (int i = 0; i < tanks && fluids.size() < 16; i++) {
      var fr = fh.getResource(i);
      if (fr == null || fr.isEmpty()) continue;
      long amount = fh.getAmountAsLong(i);
      if (amount <= 0L) continue;
      JsonObject row = new JsonObject();
      row.addProperty("tank", i);
      row.addProperty(
          "fluid",
          net.minecraft.core.registries.BuiltInRegistries.FLUID.getKey(fr.getFluid()).toString());
      row.addProperty("amount_mb", amount);
      long cap = fh.getCapacityAsLong(i, fr);
      if (cap > 0L) row.addProperty("capacity_mb", cap);
      fluids.add(row);
    }
  }

  private static void appendFluidHandler(
      net.neoforged.neoforge.fluids.capability.IFluidHandler fh, JsonArray fluids) {
    int tanks = Math.min(16, fh.getTanks());
    for (int i = 0; i < tanks && fluids.size() < 16; i++) {
      var fs = fh.getFluidInTank(i);
      if (fs == null || fs.isEmpty()) continue;
      JsonObject row = new JsonObject();
      row.addProperty("tank", i);
      row.addProperty(
          "fluid",
          net.minecraft.core.registries.BuiltInRegistries.FLUID.getKey(fs.getFluid()).toString());
      row.addProperty("amount_mb", fs.getAmount());
      int cap = fh.getTankCapacity(i);
      if (cap > 0) row.addProperty("capacity_mb", cap);
      fluids.add(row);
    }
  }

  private static void probeReflectiveFluids(Object target, JsonArray fluids) {
    if (target == null) return;
    for (String name :
        new String[] {
          "getFluidTank", "getTank", "getFluid", "getFluidHandler", "getSmelteryTank", "getInputTank", "getOutputTank"
        }) {
      if (fluids.size() >= 16) return;
      try {
        var m = target.getClass().getMethod(name);
        Object val = m.invoke(target);
        if (val instanceof net.neoforged.neoforge.fluids.capability.IFluidHandler fh) {
          appendFluidHandler(fh, fluids);
        } else if (val instanceof net.neoforged.neoforge.fluids.FluidStack fs && !fs.isEmpty()) {
          JsonObject row = new JsonObject();
          row.addProperty("tank", fluids.size());
          row.addProperty(
              "fluid",
              net.minecraft.core.registries.BuiltInRegistries.FLUID.getKey(fs.getFluid()).toString());
          row.addProperty("amount_mb", fs.getAmount());
          fluids.add(row);
        }
      } catch (ReflectiveOperationException | RuntimeException ignored) {
      }
    }
  }

  private static JsonObject buildEnergyJson(long stored, long max) {
    JsonObject o = new JsonObject();
    o.addProperty("stored_fe", Math.max(0L, stored));
    if (max > 0L) o.addProperty("max_fe", max);
    return o;
  }

  private static JsonObject probeReflectiveEnergy(Object target) {
    if (target == null) return null;
    for (String name : new String[] {"getEnergyStorage", "getEnergyContainer"}) {
      try {
        var m = target.getClass().getMethod(name);
        Object val = m.invoke(target);
        if (val instanceof net.neoforged.neoforge.energy.IEnergyStorage es) {
          return buildEnergyJson(es.getEnergyStored(), es.getMaxEnergyStored());
        }
        if (val != null) {
          Object eVal = val.getClass().getMethod("getEnergy").invoke(val);
          if (eVal instanceof Number n) {
            long max = 0L;
            try {
              Object mVal = val.getClass().getMethod("getMaxEnergy").invoke(val);
              if (mVal instanceof Number mn) max = mn.longValue();
            } catch (ReflectiveOperationException ignored) {
            }
            return buildEnergyJson(n.longValue(), max);
          }
        }
      } catch (ReflectiveOperationException | RuntimeException ignored) {
      }
    }
    try {
      Object stored = target.getClass().getMethod("getEnergyStored").invoke(target);
      if (stored instanceof Number n) {
        long max = 0L;
        for (String maxName : new String[] {"getMaxEnergyStored", "getMaxEnergy"}) {
          try {
            Object mv = target.getClass().getMethod(maxName).invoke(target);
            if (mv instanceof Number mn) {
              max = mn.longValue();
              break;
            }
          } catch (ReflectiveOperationException ignored) {
          }
        }
        return buildEnergyJson(n.longValue(), max);
      }
    } catch (ReflectiveOperationException | RuntimeException ignored) {
    }
    return null;
  }

  /**
   * Pure SNBT summary parser extracting fluid amounts (mB) and energy values (FE) from a client
   * block-entity tag string without touching server capabilities or external mod classes.
   */
  static JsonObject extractNbtFluidsAndEnergy(String snbt) {
    JsonObject summary = new JsonObject();
    if (snbt == null || snbt.isBlank()) return summary;
    JsonArray fluids = new JsonArray();
    var fluidMatcher =
        java.util.regex.Pattern.compile(
                "(?i)(?:id|FluidName)\"?\\s*:\\s*\"([a-z0-9_.-]+:[a-z0-9_./-]+)\"[^{}]{0,120}?(?:amount|Amount)\"?\\s*:\\s*(\\d+)")
            .matcher(snbt);
    while (fluidMatcher.find() && fluids.size() < 16) {
      String fid = fluidMatcher.group(1);
      long amt = Long.parseLong(fluidMatcher.group(2));
      if (amt <= 0 || fid.equals("minecraft:empty")) continue;
      JsonObject row = new JsonObject();
      row.addProperty("tank", fluids.size());
      row.addProperty("fluid", fid);
      row.addProperty("amount_mb", amt);
      fluids.add(row);
    }
    if (!fluids.isEmpty()) summary.add("fluids", fluids);

    var energyMatcher =
        java.util.regex.Pattern.compile(
                "(?i)\\b(?:EnergyStored|ForgeEnergy|energy_stored|energy|FE)\"?\\s*:\\s*(\\d+)[LlsSbB]?")
            .matcher(snbt);
    if (energyMatcher.find()) {
      long stored = Long.parseLong(energyMatcher.group(1));
      long max = 0L;
      var maxMatcher =
          java.util.regex.Pattern.compile(
                  "(?i)\\b(?:MaxEnergy|EnergyCapacity|max_energy|capacity)\"?\\s*:\\s*(\\d+)[LlsSbB]?")
              .matcher(snbt);
      if (maxMatcher.find()) max = Long.parseLong(maxMatcher.group(1));
      summary.add("energy", buildEnergyJson(stored, max));
    }
    return summary;
  }

  public static void validate(long expected) {
    require();
    widgets.clear();
    collect(mc().screen, 0);
    if (!GuiGuard.valid(expected, view, screen, mc().screen, stamp, stamp()))
      throw new IllegalArgumentException(
          ViewReject.stale("界面/内容/按钮/尺寸已改变，请重新inspect_gui，不复用旧GUI编号", expected, view));
  }

  private static void validateWidgets(long expected) {
    require();
    widgets.clear();
    collect(mc().screen, 0);
    if (!GuiGuard.valid(expected, view, screen, mc().screen, widgetStamp, stamp(false)))
      throw new IllegalArgumentException(
          ViewReject.stale("界面/控件已改变，请重新inspect_gui", expected, view));
  }

  public static void validateSlot(long expected, int slot) {
    require();
    MenuContext.validateStored(expected, slot);
    validateSlotCommon(expected, slot);
  }

  public static void validateSlotNonSync(long expected, int slot) {
    require();
    MenuContext.validateStoredNonSync(expected, slot);
    validateSlotCommon(expected, slot);
  }

  private static void validateSlotCommon(long expected, int slot) {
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
              mc().getMainRenderTarget().width,
              mc().getMainRenderTarget().height,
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
              i, s.x, s.y, PlayerSlots.isPlayer(s, p.getInventory()), itemId, stack.getCount(), fp));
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
    collect(mc().screen, 0);
    List<AbstractWidget> found = new ArrayList<>();
    for (var w : widgets.values()) {
      if (w.active && w.visible && w.getMessage().getString().equals(label)) found.add(w);
    }
    return found;
  }

  public static int[] validateRelativePoint(long expectedView, int dx, int dy) {
    validate(expectedView);
    if (Panel.managing(mc().screen)) {
      throw new IllegalArgumentException("禁止操作伴侣管理面板");
    }
    if (!(mc().screen instanceof AbstractContainerScreen<?> ac)) {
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
