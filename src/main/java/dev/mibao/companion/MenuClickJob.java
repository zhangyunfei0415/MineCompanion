package dev.mibao.companion;

import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.ItemStack;

/** Standard menu operation plus strict conservation verification and stale-view-safe autoStow. */
public final class MenuClickJob extends Actions.Job {
  private final int slot, button;
  private final ContainerInput type;
  private long view;
  private final boolean stow;
  private final boolean menuView;
  private final boolean autoStow;
  private final boolean hasExplicitMenuIds;
  private int expectedMenuId, expectedMenuStateId;
  private boolean initialViewValidated;
  private boolean stowIssued, stowDone;
  private long stowBeforeContentRev, stowBeforeBindGen, stowBeforeCursorRev, stowBeforeTargetRev;
  private int stowTarget = -1;
  private ItemStack stowTargetPre = ItemStack.EMPTY;
  private String stowNote = "";
  private Object menu;
  private Screen screen;
  private long beforeBindGen, beforeContentRev, beforeCursorRev, beforeTargetRev;
  private long[] beforeSlotRevs = new long[0];
  private List<MenuClickVerdict.SlotSnap> priorSnaps = List.of();
  private MenuClickVerdict.SlotSnap priorCursorSnap;
  private boolean issued, destinationHasCapacity = true;
  private int affected;
  private ItemStack priorTarget = ItemStack.EMPTY;
  private boolean refreshRequested, preSyncRequested, preSyncCapturedTarget;
  private int preSyncTicks;
  private long preSyncBindGen;
  private ItemStack preSyncTargetBefore = ItemStack.EMPTY;
  private final String style = RuntimeStrategy.executionStyle();

  static boolean shouldForceRefresh(
      String style, ContainerInput type, boolean isCraftingMenu, boolean isResultSlot) {
    return !ExecutionStyle.fluent(style)
        || type == ContainerInput.QUICK_MOVE
        || isCraftingMenu
        || isResultSlot;
  }

  static boolean shouldRetryRefresh(int ticks, boolean isCraftingMenu, boolean synchronizedNow) {
    if (synchronizedNow) return false;
    return isCraftingMenu
        ? (ticks == 4 || ticks == 15 || ticks == 40 || ticks == 75)
        : (ticks == 15 || ticks == 45 || ticks == 75);
  }

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public MenuClickJob(
      int slot, int button, String type, long view, boolean stow, Consumer<String> done) {
    this(slot, button, type, view, stow, false, false, false, -1, -1, done);
  }

  /**
   * click_slot path: {@code view} is the newest menu observation number from inspect_menu or
   * inspect_gui, validated through MenuContext instead of the GUI stamp.
   */
  public MenuClickJob(int slot, int button, String type, long view, Consumer<String> done) {
    this(slot, button, type, view, false, true, false, false, -1, -1, done);
  }

  /** click_slot path with autoStow: a held cursor is first stored in the player inventory. */
  public static MenuClickJob clickSlot(
      int slot, int button, String type, long view, boolean autoStow, Consumer<String> done) {
    return new MenuClickJob(slot, button, type, view, false, true, autoStow, false, -1, -1, done);
  }

  /** click_slot path retaining explicit caller menu_id and menu_state_id for upfront checks. */
  public static MenuClickJob clickSlot(
      int slot,
      int button,
      String type,
      long view,
      int expectedMenuId,
      int expectedMenuStateId,
      boolean autoStow,
      Consumer<String> done) {
    return new MenuClickJob(
        slot, button, type, view, false, true, autoStow, true, expectedMenuId, expectedMenuStateId, done);
  }

  /** gui_slot path with optional autoStow before QUICK_MOVE/SWAP. */
  public static MenuClickJob guiSlot(
      int slot, int button, String type, long view, boolean autoStow, Consumer<String> done) {
    return new MenuClickJob(slot, button, type, view, false, false, autoStow, false, -1, -1, done);
  }

  private MenuClickJob(
      int slot,
      int button,
      String type,
      long view,
      boolean stow,
      boolean menuView,
      boolean autoStow,
      boolean hasExplicitMenuIds,
      int expectedMenuId,
      int expectedMenuStateId,
      Consumer<String> done) {
    super(done);
    this.slot = slot;
    this.button = button;
    this.view = view;
    this.stow = stow;
    this.menuView = menuView;
    this.autoStow = autoStow;
    this.hasExplicitMenuIds = hasExplicitMenuIds;
    this.expectedMenuId = expectedMenuId;
    this.expectedMenuStateId = expectedMenuStateId;
    String normalizedType = type == null ? "PICKUP" : type.strip().toUpperCase(Locale.ROOT);
    if (!Set.of("PICKUP", "QUICK_MOVE", "SWAP").contains(normalizedType))
      throw new IllegalArgumentException("仅支持PICKUP/QUICK_MOVE/SWAP");
    this.type = ContainerInput.valueOf(normalizedType);
    if (button < 0 || button > (normalizedType.equals("SWAP") ? 8 : 1))
      throw new IllegalArgumentException("PICKUP/QUICK_MOVE按钮0..1；SWAP为快捷栏0..8");
  }

  private void validateOriginalViewNonSync() {
    if (stow || initialViewValidated) return;
    if (menuView) {
      if (hasExplicitMenuIds) {
        MenuContext.validateNonSync(expectedMenuId, expectedMenuStateId, view, slot, !autoStow);
      } else {
        MenuContext.validateStoredNonSync(view, slot);
      }
    } else {
      GuiContext.validateSlotNonSync(view, slot);
    }
    initialViewValidated = true;
  }

  private static String strictKey(ItemStack stack) {
    return stack == null || stack.isEmpty() ? "" : WorldSense.fingerprint(stack);
  }

  private static boolean isResultSlotObj(Slot s) {
    return s instanceof ResultSlot
        || s instanceof FurnaceResultSlot
        || s instanceof MerchantResultSlot;
  }

  private static MenuClickVerdict.SlotSnap snapOf(
      AbstractContainerMenu m, int index, ItemStack stack) {
    var inv = mc().player.getInventory();
    Slot slotObj = m.getSlot(index);
    boolean isPlayer = PlayerSlots.isPlayer(slotObj, inv);
    boolean isResult = isResultSlotObj(slotObj) || (m instanceof CraftingMenu && index == 0);
    int max = stack.isEmpty() ? 64 : Math.max(stack.getMaxStackSize(), slotObj.getMaxStackSize(stack));
    return new MenuClickVerdict.SlotSnap(
        index, isPlayer, isResult, strictKey(stack), stack.isEmpty() ? 0 : stack.getCount(), max);
  }

  private static MenuClickVerdict.SlotSnap cursorSnap(ItemStack carried) {
    return new MenuClickVerdict.SlotSnap(
        -1, false, false, strictKey(carried), carried.isEmpty() ? 0 : carried.getCount(), 64);
  }

  private static List<MenuClickVerdict.SlotSnap> snapAll(
      AbstractContainerMenu m, List<ItemStack> stacks) {
    int count = Math.min(m.slots.size(), stacks.size());
    List<MenuClickVerdict.SlotSnap> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) out.add(snapOf(m, i, stacks.get(i)));
    return out;
  }

  static boolean allowsOverstackQuickMove(
      boolean sophisticatedMenu, boolean sophisticatedMixinApplied) {
    return sophisticatedMenu && sophisticatedMixinApplied;
  }

  private static MenuClickVerdict.MenuKind classifyMenuKind(
      AbstractContainerMenu m, int clickedSlot) {
    Slot s = m.getSlot(clickedSlot);
    if (m instanceof CraftingMenu && (clickedSlot == 0 || s instanceof ResultSlot)) {
      return MenuClickVerdict.MenuKind.CRAFTING_RESULT;
    }
    if (s instanceof FurnaceResultSlot || s instanceof MerchantResultSlot) {
      return MenuClickVerdict.MenuKind.FURNACE_OR_MERCHANT_RESULT;
    }
    if (m instanceof ChestMenu
        || m instanceof HopperMenu
        || m instanceof DispenserMenu
        || m instanceof ShulkerBoxMenu
        || ModMenuReceipts.isSophisticatedMenuClass(m.getClass())
        || MenuContext.isSafeGenericStorageMenu()) {
      return MenuClickVerdict.MenuKind.TWO_PARTITION_STORAGE;
    }
    if (m instanceof InventoryMenu || m instanceof CraftingMenu) {
      return MenuClickVerdict.MenuKind.KNOWN_INVENTORY_OR_INPUT;
    }
    return MenuClickVerdict.MenuKind.UNKNOWN_MENU;
  }

  private static boolean checkDestHasCapacity(AbstractContainerMenu m, int clickedSlot) {
    var inv = mc().player.getInventory();
    Slot srcSlot = m.getSlot(clickedSlot);
    ItemStack moving = srcSlot.getItem();
    if (moving.isEmpty()) return false;
    boolean srcIsPlayer = PlayerSlots.isPlayer(srcSlot, inv);
    for (int i = 0; i < m.slots.size(); i++) {
      Slot cand = m.getSlot(i);
      if (PlayerSlots.isPlayer(cand, inv) == srcIsPlayer || isResultSlotObj(cand)) continue;
      if (!cand.mayPlace(moving)) continue;
      ItemStack existing = cand.getItem();
      int limit = cand.getMaxStackSize(moving);
      if (existing.isEmpty() && limit > 0) return true;
      if (NeoItemCompat.isSameItemSameTags(existing, moving) && existing.getCount() < limit) {
        return true;
      }
    }
    return false;
  }

  private static int findHotbarMenuSlot(AbstractContainerMenu m, int hotbarIndex) {
    var inv = mc().player.getInventory();
    for (int i = 0; i < m.slots.size(); i++) {
      Slot s = m.getSlot(i);
      if (PlayerSlots.isPlayer(s, inv) && PlayerSlots.slotIndex(s, inv) == hotbarIndex) return i;
    }
    return -1;
  }

  @Override
  void tick() {
    if (!issued) {
      // ALWAYS validate original view identity/state/layout BEFORE any preSync or autoStow writes.
      validateOriginalViewNonSync();
      var curMenu = mc().player == null ? null : mc().player.containerMenu;
      if (curMenu == null) {
        finishResult("失败：当前没有打开的容器菜单。");
        return;
      }
      if (!MenuContext.synchronizedNow()) {
        if (MenuRefresh.supported() && curMenu.getCarried().isEmpty() && preSyncTicks < 25) {
          if (!preSyncRequested) {
            if (slot >= 0 && slot < curMenu.slots.size()) {
              preSyncTargetBefore = curMenu.getSlot(slot).getItem().copy();
              preSyncCapturedTarget = true;
            }
            preSyncBindGen = MenuContext.bindGeneration();
            if (MenuRefresh.request()) preSyncRequested = true;
          }
          preSyncTicks++;
          Actions.status = "GUI槽位操作 · 等待菜单短重同步";
          return;
        }
      } else if (preSyncRequested) {
        preSyncRequested = false;
        if (MenuContext.bindGeneration() != preSyncBindGen) {
          finishResult("失败：[MENU_CHANGED] 等待重同步期间菜单已切换，未执行任何点击。");
          return;
        }
        if (!stow
            && preSyncCapturedTarget
            && curMenu.getCarried().isEmpty()
            && slot >= 0
            && slot < curMenu.slots.size()
            && !StackSyncMatcher.syncStable(preSyncTargetBefore, curMenu.getSlot(slot).getItem())) {
          finishResult("失败：[SLOT_CHANGED] 等待重同步期间目标槽位已变化，未执行点击。");
          return;
        }
        if (!stow && preSyncCapturedTarget && curMenu.getCarried().isEmpty()) {
          view = GuiContext.observe().get("gui_view").getAsLong();
          expectedMenuId = curMenu.containerId;
          expectedMenuStateId = curMenu.getStateId();
        }
      }
      if (autoStow && !stowDone) {
        autoStowStep();
        return;
      }
      if (stow) GuiContext.observe();
      else if (menuView) {
        if (hasExplicitMenuIds) {
          MenuContext.validate(expectedMenuId, expectedMenuStateId, view, slot, false);
        } else {
          MenuContext.validateStored(view, slot);
        }
      } else {
        GuiContext.validateSlot(view, slot);
      }
      if (!MenuContext.synchronizedNow()) {
        finishResult("失败：[MENU_NOT_SYNCED] 菜单尚无稳定服务器快照，请等候再观察。");
        return;
      }
      var m = mc().player.containerMenu;
      int target = slot;
      if (stow) {
        if (m.getCarried().isEmpty()) {
          finishResult("鼠标没有持有物品。");
          return;
        }
        target = -1;
        for (int i = 0; i < m.slots.size(); i++) {
          var s = m.getSlot(i);
          if (PlayerSlots.isPlayerMainOrHotbar(s, mc().player.getInventory())
              && !s.hasItem()
              && s.mayPlace(m.getCarried())
              && s.getMaxStackSize(m.getCarried()) >= m.getCarried().getCount()) {
            target = i;
            break;
          }
        }
        if (target < 0) {
          finishResult("失败：没有可完整存放鼠标物品的空背包槽；保持界面，不丢弃。");
          return;
        }
      }
      if (target < 0 || target >= m.slots.size()) {
        finishResult("失败：槽位越界。");
        return;
      }
      if (!stow && Store.config.wirelessTerminalAdapt && type == ContainerInput.QUICK_MOVE) {
        var targetSlotObj = m.getSlot(target);
        boolean allowOverstack =
            allowsOverstackQuickMove(
                ModMenuReceipts.isSophisticatedMenuClass(m.getClass()),
                dev.mibao.companion.neo.receiptmixins.CompatMixinPlugin.sophisticatedApplied());
        if (!allowOverstack
            && !PlayerSlots.isPlayer(targetSlotObj, mc().player.getInventory())
            && targetSlotObj.getItem().getCount() > 64) {
          finish(
              "失败：[OVERSTACK_SLOT_BLOCKED] 检测到超堆(>64)容器槽，禁止 QUICK_MOVE；请改用定量 PICKUP 且勿全局禁用当前模组。");
          return;
        }
      }
      if (type == ContainerInput.SWAP) {
        var source = m.getSlot(target);
        var held = mc().player.getInventory().getItem(button);
        if (!m.getCarried().isEmpty()
            || !source.mayPickup(mc().player)
            || !held.isEmpty()
                && (!source.mayPlace(held) || held.getCount() > source.getMaxStackSize(held))) {
          finishResult("失败：当前槽不允许完整快捷栏交换");
          return;
        }
      }
      var priorStacks = m.slots.stream().map(s -> s.getItem().copy()).toList();
      priorSnaps = snapAll(m, priorStacks);
      priorCursorSnap = cursorSnap(m.getCarried().copy());
      affected = target;
      priorTarget = m.getSlot(target).getItem().copy();
      menu = m;
      screen = mc().gui.screen();
      beforeBindGen = MenuContext.bindGeneration();
      beforeContentRev = MenuContext.contentRevision();
      beforeCursorRev = MenuContext.cursorRevision();
      beforeTargetRev = MenuContext.slotRevision(target);
      beforeSlotRevs = new long[m.slots.size()];
      for (int i = 0; i < m.slots.size(); i++) beforeSlotRevs[i] = MenuContext.slotRevision(i);
      destinationHasCapacity = type == ContainerInput.QUICK_MOVE && checkDestHasCapacity(m, target);

      ContainerInput dispatchType = stow ? ContainerInput.PICKUP : type;
      boolean isCrafting = m instanceof CraftingMenu;
      boolean isResult = isResultSlotObj(m.getSlot(target));
      Actions.click(target, stow ? 0 : button, dispatchType);
      issued = true;
      if (menuView) MenuContext.consumeObservation();
      GuiContext.invalidate();
      if (shouldForceRefresh(style, dispatchType, isCrafting, isResult)) {
        refreshRequested = MenuRefresh.request();
      }
      return;
    }

    Actions.status = "GUI槽位操作 · 等待服务器核对";
    var m = mc().player.containerMenu;
    if (menu != m || screen != mc().gui.screen() || MenuContext.bindGeneration() != beforeBindGen) {
      finishResult("部分完成：点击后界面或菜单实例改变，无法继续核对，未重试。");
      return;
    }

    boolean fullFresh =
        MenuContext.contentRevision() > beforeContentRev
            && MenuContext.synchronizedNow()
            && MenuContext.coveredSlotCount() >= m.slots.size();
    boolean relevantSlotFresh =
        ticks >= 15
            && MenuContext.synchronizedNow()
            && MenuContext.coveredSlotCount() >= m.slots.size()
            && MenuContext.slotRevision(affected) > beforeTargetRev;

    if (fullFresh || relevantSlotFresh) {
      var serverSlots = MenuContext.serverSnapshotSlots();
      var serverCursor = MenuContext.serverSnapshotCursor();
      var afterSnaps = snapAll(m, serverSlots);
      var afterCursorSnap = cursorSnap(serverCursor);
      ContainerInput dispatchType = stow ? ContainerInput.PICKUP : type;
      MenuClickVerdict.Result verdict;
      if (dispatchType == ContainerInput.QUICK_MOVE) {
        var kind = classifyMenuKind(m, affected);
        verdict =
            MenuClickVerdict.classifyQuickMove(
                kind,
                affected,
                priorSnaps,
                afterSnaps,
                priorCursorSnap,
                afterCursorSnap,
                fullFresh,
                destinationHasCapacity);
      } else if (dispatchType == ContainerInput.SWAP) {
        int hbMenuSlot = findHotbarMenuSlot(m, button);
        if (hbMenuSlot >= 0 && hbMenuSlot < priorSnaps.size() && hbMenuSlot < afterSnaps.size()) {
          verdict =
              MenuClickVerdict.classifySwap(
                  affected,
                  priorSnaps.get(affected),
                  afterSnaps.get(affected),
                  priorSnaps.get(hbMenuSlot),
                  afterSnaps.get(hbMenuSlot),
                  priorCursorSnap,
                  afterCursorSnap,
                  fullFresh);
        } else {
          verdict =
              MenuClickVerdict.classifyPickup(
                  affected,
                  priorSnaps.get(affected),
                  afterSnaps.get(affected),
                  priorCursorSnap,
                  afterCursorSnap,
                  fullFresh);
        }
      } else {
        verdict =
            MenuClickVerdict.classifyPickup(
                affected,
                priorSnaps.get(affected),
                afterSnaps.get(affected),
                priorCursorSnap,
                afterCursorSnap,
                fullFresh);
      }
      // At tick 15 without a full snapshot, only accept a strictly verified positive change;
      // otherwise keep waiting for the authoritative full packet up to tick 100.
      if (fullFresh || verdict.status() == MenuClickVerdict.Status.VERIFIED) {
        if (verdict.status() == MenuClickVerdict.Status.VERIFIED
            && MenuContext.source() != null
            && MenuContext.synchronizedNow()) {
          try {
            WorldSense.rememberInventory(MenuContext.source());
          } catch (RuntimeException ignored) {
          }
        }
        String hint =
            verdict.status() == MenuClickVerdict.Status.NO_EFFECT
                    && dispatchType == ContainerInput.QUICK_MOVE
                ? AdapterHint.sentence(MenuContext.adapterFamily())
                : "";
        finishResult(verdict.summary() + hint);
        return;
      }
    }

    ++ticks;
    if (ExecutionStyle.needsRefresh(style, refreshRequested, ticks, false)
        || shouldRetryRefresh(
            ticks,
            m instanceof CraftingMenu || m instanceof InventoryMenu,
            MenuContext.synchronizedNow())) {
      refreshRequested = MenuRefresh.request() || refreshRequested;
    }
    if (ticks > 100) {
      String menuName = menu == null ? "null" : menu.getClass().getSimpleName();
      finishResult(
          "部分完成：[MENU_SYNC_TIMEOUT] [UNVERIFIED] 点击已发送，但100刻内未取得完整一致的服务器快照；实际转移量未知，不重发"
              + "（menu="
              + menuName
              + ", resync="
              + MenuRefresh.mode()
              + ", sync="
              + MenuContext.syncStatus()
              + ", mismatch="
              + MenuContext.diagnoseSync()
              + "）；保留界面，请核对后再操作。");
    }
  }

  /**
   * click_slot / gui_slot autoStow: stow the held cursor into a non-target player inventory slot,
   * confirm via full snapshot or fresh slot+cursor evidence, then re-observe the same menu.
   */
  private void autoStowStep() {
    var m = mc().player.containerMenu;
    var carried = m.getCarried();
    if (!stowIssued) {
      if (carried.isEmpty()) {
        if (Store.config.wirelessTerminalAdapt
            && !PlayerEvidence.cursorConfirmed()
            && !MenuContext.synchronizedNow()
            && !(m instanceof InventoryMenu)) {
          finish(
              "部分完成：[CURSOR_UNVERIFIED] 客户端光标为空但服务器尚未确认，请先 resync_inventory，不要盲目 stow_cursor。");
          return;
        }
        stowDone = true;
        return;
      }
      if (!MenuContext.synchronizedNow()) {
        finish("失败：[MENU_UNCONFIRMED] 菜单尚无稳定服务器快照，请等候再观察。");
        return;
      }
      Set<Integer> excluded = new HashSet<>();
      excluded.add(slot);
      if (type == ContainerInput.SWAP) {
        int hb = findHotbarMenuSlot(m, button);
        if (hb >= 0) excluded.add(hb);
      }
      stowTarget = stowPlan(m, carried, excluded).slot();
      if (stowTarget < 0) {
        finish("失败：" + StowLadder.receipt(StowLadder.report(0, false, false, StowLadder.BLOCKED, ""), -1));
        return;
      }
      stowBeforeBindGen = MenuContext.bindGeneration();
      stowBeforeContentRev = MenuContext.contentRevision();
      stowBeforeCursorRev = MenuContext.cursorRevision();
      stowBeforeTargetRev = MenuContext.slotRevision(slot);
      stowTargetPre = (slot >= 0 && slot < m.slots.size()) ? m.getSlot(slot).getItem().copy() : ItemStack.EMPTY;
      menu = m;
      screen = mc().gui.screen();
      Actions.status = "GUI槽位操作 · 自动收回鼠标物品";
      Actions.click(stowTarget, 0, ContainerInput.PICKUP);
      stowIssued = true;
      MenuRefresh.request();
      return;
    }
    if (menu != m || screen != mc().gui.screen() || MenuContext.bindGeneration() != stowBeforeBindGen) {
      finish("部分完成：自动收回鼠标物品期间界面或菜单实例变化，已停止，未执行目标点击。");
      return;
    }
    boolean fullFresh =
        MenuContext.contentRevision() > stowBeforeContentRev && MenuContext.synchronizedNow();
    boolean cursorClearedFresh =
        MenuContext.cursorRevision() > stowBeforeCursorRev
            && MenuContext.synchronizedNow()
            && MenuContext.serverSnapshotCursor().isEmpty();
    if ((fullFresh || cursorClearedFresh) && m.getCarried().isEmpty()) {
      if (slot >= 0
          && slot < m.slots.size()
          && !StackSyncMatcher.syncStable(stowTargetPre, m.getSlot(slot).getItem())) {
        finish("部分完成：自动收回鼠标后目标槽位已发生变化，已取消后续点击，请重新观察。");
        return;
      }
      stowNote = "已自动收回鼠标物品到玩家槽位 " + stowTarget + "；";
      view = GuiContext.observe().get("gui_view").getAsLong();
      expectedMenuId = m.containerId;
      expectedMenuStateId = m.getStateId();
      stowDone = true;
      return;
    }
    ++ticks;
    if (ticks > 80)
      finish("部分完成：自动收回鼠标物品已发送但未取得服务器一致快照，未继续点击；请重新inspect_menu后重试。");
  }

  private void finishResult(String text) {
    finish(stowNote + text);
  }

  static int stowTargetSlot(AbstractContainerMenu menu, ItemStack carried) {
    return stowPlan(menu, carried, Set.of()).slot();
  }

  static StowLadder.Option stowPlan(AbstractContainerMenu menu, ItemStack carried) {
    return stowPlan(menu, carried, Set.of());
  }

  static StowLadder.Option stowPlan(
      AbstractContainerMenu menu, ItemStack carried, Set<Integer> excludedSlots) {
    var options = stowOptions(menu, carried, excludedSlots);
    var whole = StowLadder.choose(options, carried.getCount(), false);
    return whole.slot() >= 0 ? whole : StowLadder.bestEffort(options, false);
  }

  static List<StowLadder.Option> stowOptions(AbstractContainerMenu menu, ItemStack carried) {
    return stowOptions(menu, carried, Set.of());
  }

  static List<StowLadder.Option> stowOptions(
      AbstractContainerMenu menu, ItemStack carried, Set<Integer> excludedSlots) {
    var inventory = Minecraft.getInstance().player.getInventory();
    var merges = new ArrayList<StowLadder.Option>();
    var empties = new ArrayList<StowLadder.Option>();
    for (int i = 0; i < menu.slots.size(); i++) {
      if (excludedSlots != null && excludedSlots.contains(i)) continue;
      var s = menu.getSlot(i);
      if (!PlayerSlots.isPlayerMainOrHotbar(s, inventory)
          || !s.mayPlace(carried)) continue;
      ItemStack existing = s.getItem();
      if (existing.isEmpty()) {
        empties.add(new StowLadder.Option(StowLadder.EMPTY_SLOT, i, s.getMaxStackSize(carried)));
      } else if (NeoItemCompat.isSameItemSameTags(existing, carried)) {
        int room = s.getMaxStackSize(carried) - existing.getCount();
        if (room > 0) merges.add(new StowLadder.Option(StowLadder.MERGE, i, room));
      }
    }
    merges.addAll(empties);
    return merges;
  }

  @Override
  String interrupted() {
    return "GUI操作已停止；已发出的点击可能生效，界面与鼠标物品保留，请核对。";
  }
}
