package dev.mibao.companion;

import static dev.mibao.companion.GuiDistributeArgs.invalid;

import com.google.gson.JsonObject;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.ItemStack;

/** Multi-mode verified vanilla slot distribution job; zero screen pixel coordinates or external scanning. */
public final class GuiGestureJob extends Actions.Job {
  public record Request(long view, int source, List<Integer> targets, String mode, List<Integer> perSlot) {
    public Request(long view, int source, List<Integer> targets) {
      this(view, source, targets, "one_each", List.of());
    }

    public void validateCurrent() {
      validateMenu(view, source, targets, mode, perSlot);
    }
  }

  public static Request parse(JsonObject args) {
    var request = GuiDistributeArgs.parse(args);
    return new Request(request.view(), request.source(), request.targets(), request.mode(), request.perSlot());
  }

  private static GridFillPlanner.Plan buildPlan(
      AbstractContainerMenu m,
      AbstractContainerScreen<?> screen,
      int source,
      List<Integer> targets,
      String mode,
      List<Integer> perSlot,
      boolean allowDrag) {
    var mc = Minecraft.getInstance();
    var value = m.getSlot(source).getItem();
    String fp = WorldSense.fingerprint(value);
    Map<Integer, GridFillPlanner.SlotState> snapshot = new LinkedHashMap<>();
    snapshot.put(source, slotState(mc, m, screen, source, value));
    for (int t : targets) {
      snapshot.put(t, slotState(mc, m, screen, t, value));
    }
    return switch (mode) {
      case "even" -> GridFillPlanner.planEven(snapshot, source, targets, allowDrag);
      case "exact" -> {
        Map<Integer, Integer> desired = new LinkedHashMap<>();
        for (int i = 0; i < targets.size(); i++) {
          desired.put(targets.get(i), perSlot.get(i));
        }
        yield GridFillPlanner.planExact(snapshot, List.of(source), desired, fp, allowDrag);
      }
      default -> GridFillPlanner.planOneEach(snapshot, source, targets, allowDrag);
    };
  }

  private static GridFillPlanner.SlotState slotState(
      Minecraft mc,
      AbstractContainerMenu m,
      AbstractContainerScreen<?> screen,
      int index,
      ItemStack referenceSource) {
    var slot = m.getSlot(index);
    var stack = slot.getItem();
    boolean isProtected = isProtectedSlot(m, index, slot, stack);
    String fp = stack.isEmpty() ? "" : WorldSense.fingerprint(stack);
    int maxStack = stack.isEmpty() ? referenceSource.getMaxStackSize() : stack.getMaxStackSize();
    int limit = stack.isEmpty() ? slot.getMaxStackSize(referenceSource) : slot.getMaxStackSize(stack);
    return new GridFillPlanner.SlotState(
        index,
        fp,
        stack.getCount(),
        maxStack,
        limit,
        m.canDragTo(slot),
        ordinaryVisible(slot, screen),
        slot.mayPickup(mc.player),
        slot.mayPlace(referenceSource),
        isProtected);
  }

  private static boolean isProtectedSlot(
      AbstractContainerMenu m, int index, Slot slot, ItemStack stack) {
    if (slot instanceof ResultSlot || slot instanceof FurnaceResultSlot) return true;
    if (m.getClass() == CraftingMenu.class && index == 0) return true;
    if (m.getClass() == InventoryMenu.class && (index == 0 || (index >= 5 && index <= 8) || index == 45)) {
      return true;
    }
    if (!stack.isEmpty() && LogisticsRuntime.protectedItem(stack)) return true;
    return false;
  }

  private static void validateMenu(
      long view, int source, List<Integer> targets, String mode, List<Integer> perSlot) {
    var mc = Minecraft.getInstance();
    if (mc.player == null || !(mc.gui.screen() instanceof AbstractContainerScreen<?> screen))
      throw invalid("需要已打开并观察的物品菜单");
    var m = mc.player.containerMenu;
    if (screen.getMenu() != m) throw invalid("当前屏幕与服务器菜单不一致");
    var type = m.getClass();
    if (!Set.of(
            InventoryMenu.class,
            CraftingMenu.class,
            ChestMenu.class,
            HopperMenu.class,
            DispenserMenu.class,
            ShulkerBoxMenu.class)
        .contains(type))
      throw invalid("当前菜单未确认支持普通实体槽分配");
    if (type != InventoryMenu.class
        && type != CraftingMenu.class
        && !Rules.standardStorage(GuiContext.currentBlockId()))
      throw invalid("无法确认来源为原版实体容器，请用 open_container 打开已观察的原版容器");
    GuiContext.validateSlot(view, source);
    if (!MenuContext.synchronizedNow())
      throw new IllegalArgumentException("[MENU_UNCONFIRMED] 先取得真实菜单同步");
    if (!m.getCarried().isEmpty()) throw invalid("鼠标需为空");
    var from = m.getSlot(source);
    var value = from.getItem();
    if (value.isEmpty() || !ordinaryVisible(from, screen) || !from.mayPickup(mc.player) || !from.mayPlace(value))
      throw invalid("源槽需可见、可取出和归还源物品");
    for (int target : targets) GuiContext.validateSlot(view, target);
    boolean drag =
        Store.config.craftGestures && targets.stream().allMatch(t -> m.canDragTo(m.getSlot(t)));
    GridFillPlanner.Plan plan = buildPlan(m, screen, source, targets, mode, perSlot, drag);
    if (!plan.feasible()) {
      throw new IllegalArgumentException(plan.errorCode() + " " + plan.errorDetail());
    }
  }

  private static boolean ordinaryVisible(Slot slot, AbstractContainerScreen<?> screen) {
    int x = screen.getGuiLeft() + slot.x;
    int y = screen.getGuiTop() + slot.y;
    return slot.isActive()
        && x >= 0
        && y >= 0
        && x + 16 <= screen.width
        && y + 16 <= screen.height;
  }

  private final int source;
  private final List<Integer> targets;
  private final String mode;
  private final List<Integer> perSlot;
  private final long view;
  private GridFillPlanner.Plan plan;
  private int groupIdx;
  private int clickIdx;
  private Object menu;
  private Object screen;
  private long revision;
  private boolean waitingSync;
  private int clicksSent;
  private int syncCount;
  private final long startedNs = System.nanoTime();
  private final String telemetryOp = UUID.randomUUID().toString();
  private final Set<Integer> watchedSlots = new LinkedHashSet<>();
  private final Map<Integer, ItemStack> previous = new HashMap<>();
  private String sourceFingerprint = "";
  private ItemStack cursor = ItemStack.EMPTY;

  public GuiGestureJob(int source, List<Integer> targets, long view, Consumer<String> done) {
    this(source, targets, "one_each", List.of(), view, done);
  }

  public GuiGestureJob(
      int source,
      List<Integer> targets,
      String mode,
      List<Integer> perSlot,
      long view,
      Consumer<String> done) {
    super(done);
    this.source = source;
    this.targets = List.copyOf(targets);
    this.mode = mode == null ? "one_each" : mode;
    this.perSlot = perSlot == null ? List.of() : List.copyOf(perSlot);
    this.view = view;
  }

  @Override
  void tick() {
    var mc = Minecraft.getInstance();
    var m = mc.player.containerMenu;
    if (plan == null) {
      validateMenu(view, source, targets, mode, perSlot);
      var screenObj = (AbstractContainerScreen<?>) mc.gui.screen();
      var srcStack = m.getSlot(source).getItem();
      sourceFingerprint = WorldSense.fingerprint(srcStack);
      boolean drag =
          Store.config.craftGestures && targets.stream().allMatch(t -> m.canDragTo(m.getSlot(t)));
      plan = buildPlan(m, screenObj, source, targets, mode, perSlot, drag);
      menu = m;
      screen = mc.gui.screen();
      watchedSlots.add(source);
      watchedSlots.addAll(targets);
      if (plan.groups().isEmpty()) {
        finish(
            "成功：目标槽已符合期望数量，无需点击（模式="
                + mode
                + "，分配格数 "
                + targets.size()
                + "，点击=0，同步=0）；生产结果须另核验");
        return;
      }
      snapshotPrevious(m);
    }
    if (menu != m || screen != mc.gui.screen()) {
      recordTelemetry();
      finish("部分完成：手势期间菜单改变，保留现场");
      return;
    }
    if (!waitingSync) {
      var group = plan.groups().get(groupIdx);
      if (!matchesPrevious(m)) {
        recordTelemetry();
        finish("部分完成：[GESTURE_CHANGED] 槽位或鼠标已改变，保留现场，不继续点击");
        return;
      }
      // Dispatch the entire verified ClickGroup atomically before awaiting server confirmation.
      for (var step : group.clicks()) {
        Actions.click(step.slot(), step.button(), ContainerInput.valueOf(step.type()));
        clicksSent++;
      }
      clickIdx = group.clicks().size();
      GuiContext.invalidate();
      revision = MenuContext.revision();
      waitingSync = true;
      ticks = 0;
      if (!MenuRefresh.request()) {
        recordTelemetry();
        finish("部分完成：菜单无法同步，保留现场，不重放");
        return;
      }
      return;
    }
    if (MenuContext.revision() > revision && MenuContext.synchronizedNow()) {
      syncCount++;
      var group = plan.groups().get(groupIdx);
      boolean groupOk = !group.requiresEmptyCursorAfter() || m.getCarried().isEmpty();
      if (groupOk) {
        for (var e : group.expectedAfter().entrySet()) {
          var actual = m.getSlot(e.getKey()).getItem();
          int expCount = e.getValue();
          if (expCount == 0) {
            groupOk &= actual.isEmpty();
          } else {
            groupOk &= actual.getCount() == expCount && sourceFingerprint.equals(WorldSense.fingerprint(actual));
          }
        }
      }
      if (!groupOk) {
        recordTelemetry();
        finish("部分完成：手势第 " + (groupIdx + 1) + " 组结果与预测不同，未重放");
        return;
      }
      groupIdx++;
      if (groupIdx >= plan.groups().size()) {
        recordTelemetry();
        finish(
            "成功：精准分配事务经服务器槽位核对（模式="
                + mode
                + "，点击="
                + clicksSent
                + "，同步="
                + syncCount
                + "，拖拽="
                + plan.usedDrag()
                + "）；分配格数 "
                + targets.size()
                + "，生产结果须另核验");
        return;
      }
      clickIdx = 0;
      waitingSync = false;
      snapshotPrevious(m);
      return;
    }
    if (!MenuContext.synchronizedNow() && (ticks == 6 || ticks == 25 || ticks == 60)) {
      MenuRefresh.request();
    }
    if (++ticks > 120) {
      recordTelemetry();
      finish("部分完成：手势已发送但未取得服务器确认，不重放");
    }
  }

  private void snapshotPrevious(AbstractContainerMenu m) {
    previous.clear();
    for (int s : watchedSlots) previous.put(s, m.getSlot(s).getItem().copy());
    cursor = m.getCarried().copy();
  }

  private boolean matchesPrevious(AbstractContainerMenu menu) {
    if (!StackSyncMatcher.syncStable(cursor, menu.getCarried())) return false;
    for (int slot : watchedSlots) {
      if (!StackSyncMatcher.syncStable(previous.get(slot), menu.getSlot(slot).getItem())) return false;
    }
    return true;
  }

  private void recordTelemetry() {
    long wallMs = Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
    PrepTelemetry.shared()
        .recordOp(
            Agent.task,
            "gesture_" + mode,
            Agent.task,
            telemetryOp,
            "1",
            "",
            wallMs,
            ticks,
            clicksSent,
            syncCount,
            0,
            0);
  }
}
