package dev.mibao.companion;

import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.RecipeHolder;

/**
 * Validated single- or coalesced multi-batch vanilla crafting executor: GridFillPlanner placement,
 * per-group server sync, QUICK_MOVE with single authoritative PICKUP cursor-stacking fallback, and
 * exact partial-batch conservation accounting.
 */
public final class CraftBatchJob extends Actions.Job {
  public record BatchContext(
      String recipeId,
      List<String> pinnedIngredients,
      int requestedBatches,
      boolean allowCursorStacking,
      Map<String, Integer> reservedCounts) {
    public BatchContext(
        String recipeId,
        List<String> pinnedIngredients,
        int requestedBatches,
        boolean allowCursorStacking) {
      this(recipeId, pinnedIngredients, requestedBatches, allowCursorStacking, Map.of());
    }
  }

  public record CraftOutcome(
      boolean success,
      String statusCode,
      String message,
      int requestedBatches,
      int confirmedBatches,
      Map<String, Integer> consumed,
      Map<String, Integer> produced,
      Map<String, Integer> surplus,
      boolean gridEmpty,
      boolean cursorEmpty,
      int clicks,
      int syncs) {
    int producedCountFor(String itemIdOrFp) {
      if (itemIdOrFp == null || itemIdOrFp.isEmpty() || produced == null) return 0;
      if (produced.containsKey(itemIdOrFp)) return produced.get(itemIdOrFp);
      int total = 0;
      for (var e : produced.entrySet()) {
        if (e.getKey().equals(itemIdOrFp) || e.getKey().startsWith(itemIdOrFp + "#")) {
          total += e.getValue();
        }
      }
      return total;
    }
  }

  public record ExtractionDecision(String strategy, boolean allowFallback, String reason) {}

  public record CoalescedPlan(
      int plannedBatches,
      Map<String, Integer> perBatchInputs,
      List<GridFillPlanner.ClickGroup> clickGroups,
      boolean usedDrag,
      String rejectReason) {}

  private final Identifier recipeId;
  private final CraftingRecipe recipe;
  private final int requestedBatches;
  private final boolean allowCursorStacking;
  private final Map<String, Integer> reservedCounts;
  private final Consumer<CraftOutcome> outcomeDone;
  private Object menu;
  private Object screen;
  private int phase, wait;
  private long revision;
  private Map<String, Integer> before, rebasedBefore, filled, expectedFull;
  private ItemStack output;
  private String outputFp = "";
  private Map<String, Integer> perBatchInputs = Map.of();
  private final Map<Integer, String> cellToFingerprint = new LinkedHashMap<>();
  private final Set<String> involved = new HashSet<>();
  private List<GridFillPlanner.ClickGroup> clickGroups = List.of();
  private int groupIdx, clickIdx;
  private boolean waitingPlacementSync;
  private final Map<Integer, ItemStack> originalSources = new LinkedHashMap<>();
  private final Map<Integer, ItemStack> previous = new HashMap<>();
  private ItemStack previousCursor = ItemStack.EMPTY;
  private Runnable firstWrite;
  private boolean usingDrag;
  private boolean dragFallbackUsed;
  private boolean extractionFallbackUsed;
  private int pickupRemaining, cursorChunkPicked, pickupWaitTicks, stowRetries;
  private boolean waitingStowSync;
  private boolean waitingPickupSync;
  private int plannedBatches = 1;
  private int totalClicks, totalSyncs;
  private String supplyNote = "";
  private final long startedNs = System.nanoTime();
  private final String telemetryOp = UUID.randomUUID().toString();

  private static String hintRecipe;
  private static List<String> hintIds;
  private static int hintRepeats = 1;
  private static Consumer<CraftOutcome> hintOutcomeListener;
  private static long hintEpoch;
  /** Planner-pinned item id per non-empty ingredient, or null for the free allocation. */
  private final List<String> preferred;

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public static boolean outputAllowed(ItemStack s) {
    if (s.isEmpty()) return false;
    var tag = NeoItemCompat.tagOf(s);
    Set<String> keys = tag == null ? Set.of() : tag.keySet();
    if (keys.equals(Set.of("minecraft:damage"))) keys = Set.of("Damage");
    return ProductionProof.safeOutputTag(
        NeoItemCompat.hasTag(s),
        s.isDamageableItem(),
        s.getDamageValue(),
        keys);
  }

  /**
   * Pins the material variants (item id per non-empty ingredient, recipe order) for the next
   * craft_batch of {@code recipeId}; null clears the hint.
   */
  static void prefer(String recipeId, List<String> itemIds) {
    preferBatch(recipeId, itemIds, 1, null);
  }

  static void preferBatch(
      String recipeId,
      List<String> itemIds,
      int repeats,
      Consumer<CraftOutcome> outcomeListener) {
    if (recipeId == null) {
      hintRecipe = null;
      hintIds = null;
      hintRepeats = 1;
      hintOutcomeListener = null;
      return;
    }
    hintRecipe = recipeId;
    hintIds = itemIds == null ? null : List.copyOf(itemIds);
    hintRepeats = Math.max(1, Math.min(64, repeats));
    hintOutcomeListener = outcomeListener;
    hintEpoch = Agent.epoch;
  }

  public CraftBatchJob(RecipeHolder<CraftingRecipe> holder, Consumer<String> done) {
    this(holder, null, done, null);
  }

  public CraftBatchJob(
      RecipeHolder<CraftingRecipe> holder,
      BatchContext context,
      Consumer<String> done,
      Consumer<CraftOutcome> outcomeDone) {
    super(done);
    this.recipeId = holder.id().identifier();
    this.recipe = holder.value();
    boolean hintMatches = hintEpoch == Agent.epoch && recipeId.toString().equals(hintRecipe);
    if (context != null && context.pinnedIngredients() != null) {
      this.preferred = List.copyOf(context.pinnedIngredients());
    } else {
      this.preferred = hintMatches && hintIds != null ? hintIds : null;
    }
    int repeats =
        context != null
            ? Math.max(1, Math.min(64, context.requestedBatches()))
            : (hintMatches ? hintRepeats : 1);
    this.requestedBatches = repeats;
    this.allowCursorStacking = context == null || context.allowCursorStacking();
    this.reservedCounts =
        context != null && context.reservedCounts() != null
            ? Map.copyOf(context.reservedCounts())
            : Map.of();
    this.outcomeDone = outcomeDone != null ? outcomeDone : (hintMatches ? hintOutcomeListener : null);
    hintRecipe = null;
    hintIds = null;
    hintRepeats = 1;
    hintOutcomeListener = null;

    if (!RecipeKnowledge.ordinary(recipe))
      throw new IllegalArgumentException("仅支持普通原版/模组合成配方（新工具仅允许默认Damage:0标签）；特殊机器需独立适配");
    for (var ing : ClientRecipes.nonEmptyIngredients(recipe))
      for (var s : ClientRecipes.ingredientStacks(ing))
        if (NeoItemCompat.hasTag(s) || ClientRecipes.hasCraftingRemainder(s))
          throw new IllegalArgumentException("暂不处理带NBT或返回桶等容器的配方");
  }

  static ExtractionDecision decideExtractionAfterQuickMove(
      boolean hasFreshReceipt,
      boolean cursorEmpty,
      boolean gridUnchangedAtPlannedCount,
      boolean outputStillMatches,
      boolean inventoryUnchangedFromFilled,
      boolean fallbackAlreadyUsed) {
    if (hasFreshReceipt
        && cursorEmpty
        && gridUnchangedAtPlannedCount
        && outputStillMatches
        && inventoryUnchangedFromFilled
        && !fallbackAlreadyUsed) {
      return new ExtractionDecision(
          "PICKUP_CURSOR_STACK", true, "服务器确认QUICK_MOVE未生效，切换为PICKUP叠取一次");
    }
    if (!hasFreshReceipt) {
      return new ExtractionDecision("HALT", false, "未取得本次动作之后的新鲜服务器回执，禁止切换或重取");
    }
    return new ExtractionDecision("HALT", false, "存在部分或非预期变动，保留现场核对");
  }

  static boolean shouldFallbackFromDrag(
      boolean usingDrag,
      boolean dragFallbackUsed,
      boolean isCraftingMenu,
      boolean outputEmpty,
      boolean gridEmpty,
      boolean bagUnchanged,
      boolean sourcesUnchanged) {
    return usingDrag
        && !dragFallbackUsed
        && isCraftingMenu
        && outputEmpty
        && gridEmpty
        && bagUnchanged
        && sourcesUnchanged;
  }

  int plannedBatches() {
    return plannedBatches;
  }

  static CoalescedPlan planGridBatches(
      int requestedBatches,
      boolean multiBatchEnabled,
      boolean allowDrag,
      int outputPerBatch,
      int outputMaxStack,
      List<InventoryCapacityPlanner.BagSlot> bagSlots,
      Map<Integer, GridFillPlanner.SlotState> slotStates,
      Map<Integer, String> cellToFp,
      Map<String, Integer> perBatchInputs,
      List<Integer> authorizedBagSlots,
      String outputFp) {
    int cap = Math.max(1, requestedBatches);
    if (!multiBatchEnabled || outputMaxStack <= 1) cap = 1;

    Map<String, Integer> bagUsable = new LinkedHashMap<>();
    if (bagSlots != null) {
      for (var bs : bagSlots) {
        if (!bs.protectedSlot() && bs.count() > 0 && bs.fingerprint() != null && !bs.fingerprint().isEmpty()) {
          int usable = Math.max(0, bs.count() - bs.reservedCount());
          bagUsable.merge(bs.fingerprint(), usable, Integer::sum);
        }
      }
    }
    if (perBatchInputs != null) {
      for (var e : perBatchInputs.entrySet()) {
        int avail = bagUsable.getOrDefault(e.getKey(), 0);
        int need = Math.max(1, e.getValue());
        cap = Math.min(cap, avail / need);
      }
    }
    for (int cell : cellToFp.keySet()) {
      var st = slotStates.get(cell);
      if (st == null || !st.writableTarget()) {
        return new CoalescedPlan(0, perBatchInputs, List.of(), false, "[CRAFT_GRID_BLOCKED] 合成格不可写入");
      }
      cap = Math.min(cap, st.effectiveCap());
    }
    if (cap >= 1 && bagSlots != null && !bagSlots.isEmpty()) {
      int bagCap =
          InventoryCapacityPlanner.maxCraftOutputBatches(
              bagSlots,
              perBatchInputs,
              new InventoryCapacityPlanner.ItemSpec(outputFp, outputPerBatch, Math.max(1, outputMaxStack)),
              cap);
      if (bagCap <= 0) {
        return new CoalescedPlan(
            0,
            perBatchInputs,
            List.of(),
            false,
            "[CRAFT_BAG_CAPACITY] 背包没有可安全容纳成品的空间；先整理或暂存，绝不丢地");
      }
      cap = Math.min(cap, bagCap);
    }
    if (cap < 1) {
      return new CoalescedPlan(0, perBatchInputs, List.of(), false, "[CRAFT_MATERIALS] 可用普通材料或背包空间不足");
    }

    Map<String, List<Integer>> fpCells = new LinkedHashMap<>();
    for (var e : cellToFp.entrySet()) {
      fpCells.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
    }

    for (int tryBatches = cap; tryBatches >= 1; tryBatches--) {
      Map<Integer, GridFillPlanner.SlotState> working = new LinkedHashMap<>(slotStates);
      List<GridFillPlanner.ClickGroup> allGroups = new ArrayList<>();
      boolean anyDrag = false;
      boolean ok = true;
      for (var entry : fpCells.entrySet()) {
        String fp = entry.getKey();
        List<Integer> targetCells = entry.getValue();
        List<Integer> matchingSources = new ArrayList<>();
        for (int s : authorizedBagSlots) {
          var st = working.get(s);
          if (st != null && st.count() > 0 && fp.equals(st.fingerprint()) && st.allowPickup() && !st.protectedSlot()) {
            matchingSources.add(s);
          }
        }
        Map<Integer, Integer> targets = new LinkedHashMap<>();
        for (int cell : targetCells) targets.put(cell, tryBatches);
        GridFillPlanner.Plan p = GridFillPlanner.planExact(working, matchingSources, targets, fp, allowDrag);
        if (!p.feasible()) {
          ok = false;
          break;
        }
        allGroups.addAll(p.groups());
        anyDrag |= p.usedDrag();
        for (var upd : p.finalCounts().entrySet()) {
          var old = working.get(upd.getKey());
          // The simulator returns every slot, including untouched ingredients of other types.
          if (old != null && old.count() != upd.getValue()) {
            int c = upd.getValue();
            working.put(
                upd.getKey(),
                new GridFillPlanner.SlotState(
                    old.slot(),
                    c == 0 ? "" : fp,
                    c,
                    old.maxStack(),
                    old.slotLimit(),
                    old.draggable(),
                    old.visible(),
                    old.allowPickup(),
                    old.allowPlace(),
                    old.protectedSlot()));
          }
        }
      }
      if (ok && !allGroups.isEmpty()) {
        return new CoalescedPlan(tryBatches, perBatchInputs, List.copyOf(allGroups), anyDrag, "");
      }
    }
    return new CoalescedPlan(0, perBatchInputs, List.of(), false, "[CRAFT_PLAN_FAILED] 无法生成安全的精准摆料方案");
  }

  static CraftOutcome evaluateOutcome(
      int plannedBatches,
      Map<String, Integer> perBatchInputs,
      String outputFp,
      int outputPerBatch,
      Map<String, Integer> beforeBag,
      Map<String, Integer> actualBag,
      Map<Integer, Integer> remainingActiveCells,
      int totalActiveCells,
      boolean cursorEmpty,
      int clicks,
      int syncs,
      boolean fallbackUsed,
      String note) {
    return evaluateOutcome(
        plannedBatches,
        plannedBatches,
        perBatchInputs,
        outputFp,
        outputPerBatch,
        beforeBag,
        actualBag,
        remainingActiveCells,
        totalActiveCells,
        cursorEmpty,
        clicks,
        syncs,
        fallbackUsed,
        note);
  }

  static CraftOutcome evaluateOutcome(
      int requestedBatches,
      int plannedBatches,
      Map<String, Integer> perBatchInputs,
      String outputFp,
      int outputPerBatch,
      Map<String, Integer> beforeBag,
      Map<String, Integer> actualBag,
      Map<Integer, Integer> remainingActiveCells,
      int totalActiveCells,
      boolean cursorEmpty,
      int clicks,
      int syncs,
      boolean fallbackUsed,
      String note) {
    Set<String> involved = new HashSet<>(perBatchInputs.keySet());
    involved.add(outputFp);

    boolean allGridEmpty =
        remainingActiveCells.size() == totalActiveCells
            && remainingActiveCells.values().stream().allMatch(c -> c == 0);
    if (cursorEmpty && allGridEmpty) {
      Map<String, Integer> totalConsumed = new LinkedHashMap<>();
      perBatchInputs.forEach((k, v) -> totalConsumed.put(k, Math.multiplyExact(v, plannedBatches)));
      int producedTotal = Math.multiplyExact(plannedBatches, outputPerBatch);
      Map<String, Integer> surplus = computeSurplus(beforeBag, actualBag, totalConsumed, outputFp);
      try {
        var expected = ProductionProof.crafted(beforeBag, totalConsumed, outputFp, producedTotal);
        if (InventoryTolerance.confirms(expected, actualBag, involved)) {
          String msg =
              "成功：批量制作并核实 "
                  + plannedBatches
                  + " 批（总产出 ×"
                  + producedTotal
                  + "，点击="
                  + clicks
                  + "，同步="
                  + syncs
                  + "）；"
                  + (fallbackUsed ? "已降级恢复路径；" : "")
                  + note
                  + "相关材料与产物增量经服务器同步核对。";
          return new CraftOutcome(
              true,
              "VERIFIED",
              msg,
              requestedBatches,
              plannedBatches,
              Map.copyOf(totalConsumed),
              Map.of(outputFp, producedTotal),
              Map.copyOf(surplus),
              true,
              true,
              clicks,
              syncs);
        }
      } catch (IllegalArgumentException ignored) {
      }
    }

    int confirmed = 0;
    if (cursorEmpty && remainingActiveCells.size() == totalActiveCells) {
      for (int k = plannedBatches - 1; k >= 1; k--) {
        int expectedRemainingInCell = plannedBatches - k;
        boolean cellsMatch =
            remainingActiveCells.values().stream().allMatch(c -> c == expectedRemainingInCell);
        if (!cellsMatch) continue;
        int outDelta = actualBag.getOrDefault(outputFp, 0) - beforeBag.getOrDefault(outputFp, 0);
        if (outDelta != Math.multiplyExact(k, outputPerBatch)) continue;
        boolean inputsMatch = true;
        for (var e : perBatchInputs.entrySet()) {
          int expectedBagDrop = Math.multiplyExact(plannedBatches, e.getValue());
          int actualBagDrop = beforeBag.getOrDefault(e.getKey(), 0) - actualBag.getOrDefault(e.getKey(), 0);
          if (actualBagDrop != expectedBagDrop) {
            inputsMatch = false;
            break;
          }
        }
        if (inputsMatch) {
          confirmed = k;
          break;
        }
      }
    }

    Map<String, Integer> confirmedConsumed = new LinkedHashMap<>();
    Map<String, Integer> confirmedProduced = new LinkedHashMap<>();
    if (confirmed > 0) {
      final int doneBatches = confirmed;
      perBatchInputs.forEach((k, v) -> confirmedConsumed.put(k, Math.multiplyExact(v, doneBatches)));
      confirmedProduced.put(outputFp, Math.multiplyExact(doneBatches, outputPerBatch));
    }
    Map<String, Integer> surplus = computeSurplus(beforeBag, actualBag, confirmedConsumed, outputFp);
    String code = confirmed > 0 ? "PARTIAL" : "UNCONFIRMED";
    String msg =
        "部分完成：仅核实完成 "
            + confirmed
            + " / "
            + plannedBatches
            + " 批（clicks="
            + clicks
            + ", syncs="
            + syncs
            + "）；"
            + (cursorEmpty ? "" : "鼠标仍有物品，")
            + "保留界面，不重复制作。";
    return new CraftOutcome(
        false,
        code,
        msg,
        requestedBatches,
        confirmed,
        Map.copyOf(confirmedConsumed),
        Map.copyOf(confirmedProduced),
        Map.copyOf(surplus),
        allGridEmpty,
        cursorEmpty,
        clicks,
        syncs);
  }

  private static Map<String, Integer> computeSurplus(
      Map<String, Integer> beforeBag,
      Map<String, Integer> actualBag,
      Map<String, Integer> consumed,
      String outputFp) {
    Map<String, Integer> surplus = new LinkedHashMap<>();
    if (actualBag == null) return surplus;
    for (var entry : actualBag.entrySet()) {
      String fp = entry.getKey();
      if (fp == null || fp.equals(outputFp)) continue;
      int before = beforeBag == null ? 0 : beforeBag.getOrDefault(fp, 0);
      int used = consumed == null ? 0 : consumed.getOrDefault(fp, 0);
      int expected = Math.max(0, before - used);
      int extra = entry.getValue() - expected;
      if (extra > 0) surplus.put(fp, extra);
    }
    return surplus;
  }

  static Map<String, Integer> inventory() {
    var mc = mc();
    if (mc.player == null || mc.player.containerMenu == null) return Map.of();
    var m = mc.player.containerMenu;
    Map<String, Integer> out = new HashMap<>();
    for (var s : m.slots) {
      if (PlayerSlots.isPlayerMainOrHotbar(s, mc.player.getInventory())
          && !s.getItem().isEmpty()) {
        out.merge(WorldSense.fingerprint(s.getItem()), s.getItem().getCount(), Integer::sum);
      }
    }
    return out;
  }

  CraftBatchJob beforeFirstWrite(Runnable hook) {
    if (phase != 0) throw new IllegalStateException("craft batch already started");
    firstWrite = Objects.requireNonNull(hook);
    return this;
  }

  boolean hasPinnedPlan(String recipeId, List<String> ingredients) {
    return phase == 0
        && preferred != null
        && preferred.equals(ingredients)
        && this.recipeId.toString().equals(recipeId)
        && preferred.size() == ClientRecipes.nonEmptyIngredients(recipe).size();
  }

  private CoalescedPlan compileMenuPlan(AbstractContainerMenu m, boolean allowDrag) {
    Map<Integer, GridFillPlanner.SlotState> states = new LinkedHashMap<>();
    List<InventoryCapacityPlanner.BagSlot> bagSlots = new ArrayList<>();
    List<Integer> authSlots = new ArrayList<>();
    Map<String, Integer> maxStackByFp = new HashMap<>();
    for (int n = 0; n < m.slots.size(); n++) {
      var slot = m.getSlot(n);
      if (!playerMainSlot(slot)) continue;
      var st = slot.getItem();
      if (!st.isEmpty()) {
        maxStackByFp.merge(WorldSense.fingerprint(st), Math.max(1, st.getMaxStackSize()), Math::min);
      }
    }
    for (int i = 1; i <= end(); i++) {
      var s = m.getSlot(i);
      var st = s.getItem();
      boolean blocked = !s.mayPlace(ItemStack.EMPTY) && s instanceof ResultSlot;
      String targetFp = cellToFingerprint.get(i);
      int itemCap = targetFp != null ? maxStackByFp.getOrDefault(targetFp, 64) : 64;
      if (!st.isEmpty()) itemCap = Math.min(itemCap, Math.max(1, st.getMaxStackSize()));
      states.put(
          i,
          new GridFillPlanner.SlotState(
              i,
              st.isEmpty() ? "" : WorldSense.fingerprint(st),
              st.getCount(),
              itemCap,
              Math.min(s.getMaxStackSize(), itemCap),
              m.canDragTo(s),
              true,
              s.mayPickup(mc().player),
              true,
              blocked));
    }
    Map<String, Integer> remainingReserveByFp = new HashMap<>();
    for (int n = 0; n < m.slots.size(); n++) {
      var slot = m.getSlot(n);
      if (!playerMainSlot(slot)) continue;
      var st = slot.getItem();
      String fp = st.isEmpty() ? "" : WorldSense.fingerprint(st);
      boolean protectedSlot = !st.isEmpty() && (NeoItemCompat.hasTag(st) || LogisticsRuntime.protectedItem(st));
      int slotReserve = 0;
      if (!fp.isEmpty()) {
        int remRes =
            remainingReserveByFp.computeIfAbsent(
                fp,
                k ->
                    reservedCounts.getOrDefault(k, 0)
                        + ((Agent.routine instanceof LogisticsTask) ? LogisticsRuntime.reserve(k) : 0));
        slotReserve = Math.min(st.getCount(), Math.max(0, remRes));
        remainingReserveByFp.put(fp, Math.max(0, remRes - slotReserve));
      }
      bagSlots.add(
          new InventoryCapacityPlanner.BagSlot(
              n, fp, st.getCount(), Math.max(1, st.getMaxStackSize()), protectedSlot, slotReserve));
      if (slot.mayPickup(mc().player) && slot.mayPlace(st) && !protectedSlot) {
        authSlots.add(n);
        if (!st.isEmpty()) originalSources.putIfAbsent(n, st.copy());
      }
      states.put(
          n,
          new GridFillPlanner.SlotState(
              n,
              fp,
              st.getCount(),
              Math.max(1, st.getMaxStackSize()),
              slot.getMaxStackSize(),
              m.canDragTo(slot),
              true,
              slot.mayPickup(mc().player),
              slot.mayPlace(st),
              protectedSlot));
    }
    return planGridBatches(
        requestedBatches,
        Store.config.multiBatchCrafting,
        allowDrag,
        output.getCount(),
        output.getMaxStackSize(),
        bagSlots,
        states,
        cellToFingerprint,
        perBatchInputs,
        authSlots,
        outputFp);
  }

  private void queuePlacementGroups(List<GridFillPlanner.ClickGroup> groups, boolean dragUsed, AbstractContainerMenu m) {
    clickGroups = groups;
    groupIdx = 0;
    clickIdx = 0;
    waitingPlacementSync = false;
    usingDrag = dragUsed;
    snapshotPlacement(m);
    phase = 4;
  }

  private void snapshotPlacement(AbstractContainerMenu menu) {
    previousCursor = menu.getCarried().copy();
    previous.clear();
    for (int i = 1; i <= end(); i++) previous.put(i, menu.getSlot(i).getItem().copy());
    for (int slot : originalSources.keySet()) previous.put(slot, menu.getSlot(slot).getItem().copy());
  }

  private boolean placementUnchanged(AbstractContainerMenu menu) {
    if (!ItemStack.matches(previousCursor, menu.getCarried())) return false;
    return previous.entrySet().stream()
        .allMatch(e -> ItemStack.matches(e.getValue(), menu.getSlot(e.getKey()).getItem()));
  }

  static TransientCraftingContainer detachedGrid(int width) {
    var testMenu =
        new AbstractContainerMenu(null, -1) {
          public ItemStack quickMoveStack(net.minecraft.world.entity.player.Player p, int i) {
            return ItemStack.EMPTY;
          }

          public boolean stillValid(net.minecraft.world.entity.player.Player p) {
            return false;
          }
        };
    return new TransientCraftingContainer(testMenu, width, width);
  }

  private int end() {
    return mc().player.containerMenu instanceof CraftingMenu ? 9 : 4;
  }

  private boolean emptyGrid() {
    for (int i = 1; i <= end(); i++)
      if (mc().player.containerMenu.getSlot(i).hasItem()) return false;
    return true;
  }

  private boolean gridMatchesPlannedCount(AbstractContainerMenu m, int count) {
    for (int i = 1; i <= end(); i++) {
      var st = m.getSlot(i).getItem();
      String expectedFp = cellToFingerprint.get(i);
      if (expectedFp == null) {
        if (!st.isEmpty()) return false;
      } else {
        if (st.getCount() != count || !expectedFp.equals(WorldSense.fingerprint(st))) return false;
      }
    }
    return true;
  }

  private Map<Integer, Integer> remainingGridCounts(AbstractContainerMenu m) {
    Map<Integer, Integer> rem = new LinkedHashMap<>();
    for (int cell : cellToFingerprint.keySet()) {
      rem.put(cell, m.getSlot(cell).getItem().getCount());
    }
    return rem;
  }

  private boolean playerMainSlot(Slot slot) {
    return PlayerSlots.isPlayerMainOrHotbar(slot, mc().player.getInventory());
  }

  private void refresh() {
    revision = MenuContext.revision();
    wait = 0;
    if (!MenuRefresh.request()) throw new IllegalArgumentException("菜单不支持普通同步");
  }

  @Override
  void tick() {
    var m = mc().player.containerMenu;
    Actions.status = "制作 · " + recipeId + " · x" + plannedBatches + " · " + phase;
    if (phase == 0) {
      if (!(mc().gui.screen()
              instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?> container)
          || container.getMenu() != m
          || (m.getClass() != InventoryMenu.class && m.getClass() != CraftingMenu.class)) {
        finishWithOutcome(
            new CraftOutcome(
                false,
                "INVALID_MENU",
                "失败：不是已打开的原版玩家/工作台菜单",
                requestedBatches,
                0,
                Map.of(),
                Map.of(),
                Map.of(),
                false,
                true,
                0,
                0));
        return;
      }
      menu = m;
      screen = mc().gui.screen();
      refresh();
      phase = 1;
      return;
    }
    if (menu != m || screen != mc().gui.screen()) {
      finishWithOutcome(buildCurrentOutcome("部分完成：制作菜单改变，保留现场并停止"));
      return;
    }
    if (phase == 4) {
      if (waitingPlacementSync) {
        if (MenuContext.revision() > revision && MenuContext.synchronizedNow()) {
          totalSyncs++;
          var finishedGroup = clickGroups.get(groupIdx);
          boolean groupOk = !finishedGroup.requiresEmptyCursorAfter() || m.getCarried().isEmpty();
          if (groupOk) {
            for (var e : finishedGroup.expectedAfter().entrySet()) {
              var actual = m.getSlot(e.getKey()).getItem();
              int expCount = e.getValue();
              if (actual.getCount() != expCount) {
                groupOk = false;
                break;
              }
              if (expCount > 0 && cellToFingerprint.containsKey(e.getKey())) {
                if (!cellToFingerprint.get(e.getKey()).equals(WorldSense.fingerprint(actual))) {
                  groupOk = false;
                  break;
                }
              }
            }
          }
          if (!groupOk) {
            if (groupIdx == 0
                && shouldFallbackFromDrag(
                    usingDrag,
                    dragFallbackUsed,
                    m.getClass() == CraftingMenu.class,
                    m.getSlot(0).getItem().isEmpty(),
                    emptyGrid(),
                    before.equals(inventory()),
                    originalSources.entrySet().stream()
                        .allMatch(e -> ItemStack.matches(e.getValue(), m.getSlot(e.getKey()).getItem())))) {
              dragFallbackUsed = true;
              CoalescedPlan noDrag = compileMenuPlan(m, false);
              if (noDrag.plannedBatches() >= 1 && !noDrag.clickGroups().isEmpty()) {
                plannedBatches = noDrag.plannedBatches();
                queuePlacementGroups(noDrag.clickGroups(), false, m);
                return;
              }
            }
            finishWithOutcome(buildCurrentOutcome("部分完成：[CRAFT_CHANGED] 摆料组同步与预期不符，保留现场"));
            return;
          }
          groupIdx++;
          if (groupIdx >= clickGroups.size()) {
            refresh();
            phase = 2;
            return;
          }
          clickIdx = 0;
          waitingPlacementSync = false;
          snapshotPlacement(m);
          return;
        }
        if (!MenuContext.synchronizedNow() && (wait == 6 || wait == 25 || wait == 60)) {
          MenuRefresh.request();
        }
        if (++wait > 120) {
          finishWithOutcome(buildCurrentOutcome("部分完成：摆料组6秒内未获得完整稳定同步，停止且不重放"));
        }
        return;
      }
      if (groupIdx < clickGroups.size()) {
        var group = clickGroups.get(groupIdx);
        if (!placementUnchanged(m)) {
          finishWithOutcome(buildCurrentOutcome("部分完成：[CRAFT_CHANGED] 摆料期间鼠标、材料或网格改变，保留现场"));
          return;
        }
        if (firstWrite != null) {
          var hook = firstWrite;
          firstWrite = null;
          hook.run();
        }
        // Dispatch the full ClickGroup atomically so server packets cannot mid-abort cursor return.
        for (var click : group.clicks()) {
          Actions.click(click.slot(), click.button(), ContainerInput.valueOf(click.type()));
          totalClicks++;
        }
        clickIdx = group.clicks().size();
        GuiContext.invalidate();
        refresh();
        waitingPlacementSync = true;
        return;
      }
      refresh();
      phase = 2;
      return;
    }
    if (phase == 5) {
      if (waitingStowSync) {
        if (MenuContext.revision() > revision && MenuContext.synchronizedNow()) {
          totalSyncs++;
          if (!m.getCarried().isEmpty()) {
            if (stowRetries < 4 && MenuClickJob.stowPlan(m, m.getCarried()).slot() >= 0) {
              stowRetries++;
              waitingStowSync = false;
              return;
            }
            finishWithOutcome(buildCurrentOutcome("部分完成：收回产物后鼠标仍非空，保留现场"));
            return;
          }
          waitingStowSync = false;
          cursorChunkPicked = 0;
          stowRetries = 0;
          pickupWaitTicks = 0;
          if (pickupRemaining <= 0) {
            finishWithOutcome(
                evaluateOutcome(
                    requestedBatches,
                    plannedBatches,
                    perBatchInputs,
                    outputFp,
                    output.getCount(),
                    rebasedBefore,
                    inventory(),
                    remainingGridCounts(m),
                    cellToFingerprint.size(),
                    true,
                    totalClicks,
                    totalSyncs,
                    extractionFallbackUsed,
                    supplyNote));
          }
          return;
        }
        if (++wait > 120) {
          finishWithOutcome(buildCurrentOutcome("部分完成：收回产物6秒内未获得完整稳定同步，保留现场"));
        }
        return;
      }
      if (waitingPickupSync) {
        if (MenuContext.revision() > revision && MenuContext.synchronizedNow()) {
          totalSyncs++;
          waitingPickupSync = false;
          wait = 0;
        } else if (++wait > 120) {
          finishWithOutcome(buildCurrentOutcome("部分完成：PICKUP叠取未在6秒内同步，保留现场"));
          return;
        } else {
          return;
        }
      }
      int maxOnCursor = Math.max(1, output.getMaxStackSize() / Math.max(1, output.getCount()));
      var carried = m.getCarried();
      boolean canStackMore =
          pickupRemaining > 0
              && cursorChunkPicked < maxOnCursor
              && m.getSlot(0).hasItem()
              && ItemStack.matches(output, m.getSlot(0).getItem())
              && (carried.isEmpty()
                  || (ItemStack.isSameItemSameComponents(carried, output)
                      && carried.getCount() + output.getCount() <= output.getMaxStackSize()));
      if (canStackMore) {
        Actions.click(0, 0, ContainerInput.PICKUP);
        totalClicks++;
        pickupRemaining--;
        cursorChunkPicked++;
        pickupWaitTicks = 0;
        GuiContext.invalidate();
        refresh();
        waitingPickupSync = true;
        return;
      }
      if (pickupRemaining > 0 && cursorChunkPicked < maxOnCursor && !m.getSlot(0).hasItem() && pickupWaitTicks < 20) {
        pickupWaitTicks++;
        if (pickupWaitTicks == 4) MenuRefresh.request();
        return;
      }
      if (!carried.isEmpty()) {
        int stowSlot = MenuClickJob.stowPlan(m, carried).slot();
        if (stowSlot < 0) {
          finishWithOutcome(buildCurrentOutcome("部分完成：[BAG_CAPACITY] 背包无可用空格存放产物，保留鼠标现场"));
          return;
        }
        Actions.click(stowSlot, 0, ContainerInput.PICKUP);
        totalClicks++;
        GuiContext.invalidate();
        refresh();
        waitingStowSync = true;
        return;
      }
      finishWithOutcome(buildCurrentOutcome("部分完成：PICKUP取出提前停止，保留现场"));
      return;
    }

    if (MenuContext.revision() <= revision || !MenuContext.synchronizedNow()) {
      if (++wait > 120) {
        finishWithOutcome(buildCurrentOutcome("部分完成：[MENU_SYNC_TIMEOUT] 制作菜单6秒内未获得完整稳定同步，停止且不重复点击"));
      }
      return;
    }
    totalSyncs++;
    if (!m.getCarried().isEmpty()) {
      finishWithOutcome(buildCurrentOutcome("部分完成：鼠标物品改变，保留界面"));
      return;
    }
    if (phase == 1) {
      if (!emptyGrid() || m.getSlot(0).hasItem()) {
        finishWithOutcome(simpleFailure("FAILED", "失败：合成栏或输出槽已有物品，请先核对"));
        return;
      }
      for (var slot : m.slots)
        if (playerMainSlot(slot) && NeoItemCompat.hasTag(slot.getItem()))
          for (var ingredient : ClientRecipes.nonEmptyIngredients(recipe))
            if (ingredient.test(slot.getItem())) {
              finishWithOutcome(simpleFailure("FAILED", "失败：配方可能使用带NBT物品，请先人工隔离这些变体"));
              return;
            }
      var gridIngs = ClientRecipes.gridIngredients(recipe);
      int nonEmpty = 0;
      for (var opt : gridIngs) if (opt.isPresent() && !opt.get().isEmpty()) nonEmpty++;
      List<String> pinned = preferred != null && preferred.size() == nonEmpty ? preferred : null;
      try {
        LogisticsRuntime.requireCraftMaterials(recipe);
        before = inventory();
        rebasedBefore = before;
        output = ClientRecipes.resultOf(recipe, mc().level).copy();
        outputFp = WorldSense.fingerprint(output);
        involved.add(outputFp);
        for (var slot : m.slots)
          if (playerMainSlot(slot) && !slot.getItem().isEmpty())
            for (var ingredient : ClientRecipes.nonEmptyIngredients(recipe))
              if (ingredient.test(slot.getItem())) involved.add(WorldSense.fingerprint(slot.getItem()));

        int width = m instanceof CraftingMenu ? 3 : 2;
        var counts = new LinkedHashMap<Integer, Integer>();
        var remainingReserve = new HashMap<String, Integer>();
        var choices = new ArrayList<List<Integer>>();
        var ingredients = new ArrayList<Integer>();
        for (int n = 0; n < m.slots.size(); n++) {
          var slot = m.getSlot(n);
          var stack = slot.getItem();
          if (!playerMainSlot(slot)
              || !slot.mayPickup(mc().player)
              || !slot.mayPlace(stack)
              || NeoItemCompat.hasTag(stack)
              || LogisticsRuntime.protectedItem(stack)
              || stack.isEmpty()) continue;
          String fp = WorldSense.fingerprint(stack);
          int res =
              remainingReserve.computeIfAbsent(
                  fp,
                  k ->
                      reservedCounts.getOrDefault(k, 0)
                          + ((Agent.routine instanceof LogisticsTask) ? LogisticsRuntime.reserve(k) : 0));
          int usedRes = Math.min(stack.getCount(), Math.max(0, res));
          remainingReserve.put(fp, Math.max(0, res - usedRes));
          int usable = Math.max(0, stack.getCount() - usedRes);
          if (usable > 0) counts.put(n, usable);
        }
        for (int i = 0; i < gridIngs.size(); i++) {
          var opt = gridIngs.get(i);
          if (opt.isEmpty() || opt.get().isEmpty()) continue;
          var ingredient = opt.get();
          String want = pinned == null ? null : pinned.get(ingredients.size());
          ingredients.add(i);
          var candidates = new ArrayList<Integer>();
          for (int n : counts.keySet()) {
            var stack = m.getSlot(n).getItem();
            if (ingredient.test(stack)
                && (want == null
                    || BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(want))) {
              candidates.add(n);
            }
          }
          choices.add(candidates);
        }
        var selected = CraftAllocation.choose(choices, counts);
        List<Integer> cells = null;
        for (int shapeWidth = 1; shapeWidth <= width; shapeWidth++) {
          var grid = detachedGrid(width);
          var candidate = new ArrayList<Integer>();
          boolean fits = true;
          for (int i = 0; i < selected.size(); i++) {
            int cell = CraftAllocation.cell(ingredients.get(i), shapeWidth, width);
            if (cell > end()) {
              fits = false;
              break;
            }
            var value = m.getSlot(selected.get(i)).getItem().copy();
            value.setCount(1);
            grid.setItem(cell - 1, value);
            candidate.add(cell);
          }
          var craftInput = grid.asCraftInput();
          if (fits
              && recipe.matches(craftInput, mc().level)
              && ItemStack.matches(recipe.assemble(craftInput), output)) {
            cells = candidate;
            break;
          }
        }
        if (cells == null)
          throw new IllegalArgumentException("[CRAFT_LAYOUT_UNSUPPORTED] 当前配方无法在普通合成栏验证布局，未摆料；请查配方条件");

        Map<String, Integer> inputsMap = new LinkedHashMap<>();
        cellToFingerprint.clear();
        for (int i = 0; i < selected.size(); i++) {
          String fp = WorldSense.fingerprint(m.getSlot(selected.get(i)).getItem());
          cellToFingerprint.put(cells.get(i), fp);
          inputsMap.merge(fp, 1, Integer::sum);
        }
        perBatchInputs = Map.copyOf(inputsMap);
        CoalescedPlan coalesced = compileMenuPlan(m, Store.config.craftGestures);
        if (coalesced.plannedBatches() < 1 || coalesced.clickGroups().isEmpty()) {
          throw new IllegalArgumentException(
              coalesced.rejectReason().isEmpty() ? "[CRAFT_MATERIALS] 无法规划本批合成摆料" : coalesced.rejectReason());
        }
        plannedBatches = coalesced.plannedBatches();
        queuePlacementGroups(coalesced.clickGroups(), coalesced.usedDrag(), m);
        return;
      } catch (IllegalArgumentException preflightFail) {
        String rawMsg = Rules.clean(preflightFail.getMessage(), 180);
        if (rawMsg.contains("[CRAFT_BAG_CAPACITY]") && !rawMsg.contains("[BAG_FULL]")) {
          rawMsg = "[BAG_FULL] " + rawMsg;
        }
        String formatted =
            (rawMsg.startsWith("失败") || rawMsg.startsWith("部分完成")) ? rawMsg : "失败：" + rawMsg;
        finishWithOutcome(simpleFailure("FAILED", formatted));
        return;
      }
    }
    if (phase == 2) {
      var actual = m.getSlot(0).getItem();
      if (!ItemStack.matches(output, actual)) {
        if (usingDrag
            && !dragFallbackUsed
            && m.getClass() == CraftingMenu.class
            && actual.isEmpty()
            && emptyGrid()
            && before.equals(inventory())
            && originalSources.entrySet().stream()
                .allMatch(e -> ItemStack.matches(e.getValue(), m.getSlot(e.getKey()).getItem()))) {
          dragFallbackUsed = true;
          CoalescedPlan noDrag = compileMenuPlan(m, false);
          if (noDrag.plannedBatches() >= 1 && !noDrag.clickGroups().isEmpty()) {
            plannedBatches = noDrag.plannedBatches();
            queuePlacementGroups(noDrag.clickGroups(), false, m);
            return;
          }
        }
        finishWithOutcome(
            simpleFailure("RESULT_MISMATCH", "失败：[CRAFT_RESULT_MISMATCH] 摆料后服务器产物不匹配；保留合成栏，不报材料不足"));
        return;
      }
      for (int i = 1; i <= end(); i++) {
        var s = m.getSlot(i).getItem();
        String expectedFp = cellToFingerprint.get(i);
        if (expectedFp == null) {
          if (!s.isEmpty()) {
            finishWithOutcome(buildCurrentOutcome("部分完成：[CRAFT_GRID_MISMATCH] 合成格出现多余物品，保留现场"));
            return;
          }
        } else if (NeoItemCompat.hasTag(s)
            || s.getCount() != plannedBatches
            || !expectedFp.equals(WorldSense.fingerprint(s))) {
          finishWithOutcome(buildCurrentOutcome("部分完成：[CRAFT_GRID_MISMATCH] 服务器网格与计划批量不匹配，保留现场"));
          return;
        }
      }
      if (!m.getSlot(0).mayPickup(mc().player)) {
        finishWithOutcome(simpleFailure("OUTPUT_UNAVAILABLE", "部分完成：[CRAFT_OUTPUT_UNAVAILABLE] 当前输出槽禁止取出，保留现场"));
        return;
      }
      Map<String, Integer> placedTotal = new LinkedHashMap<>();
      perBatchInputs.forEach((k, v) -> placedTotal.put(k, Math.multiplyExact(v, plannedBatches)));
      filled = new HashMap<>(inventory());
      placedTotal.forEach((k, v) -> filled.merge(k, v, Integer::sum));
      if (!InventoryTolerance.confirms(before, filled, involved)) {
        if (!InventoryTolerance.onlyGains(before, filled)) {
          finishWithOutcome(
              simpleFailure(
                  "FILLED_NOT_TAKEN",
                  "部分完成：[CRAFT_FILLED_NOT_TAKEN] 合成栏已填、结果可用，但相关材料出现减少/未知变化；请inspect_gui核对，不能重复合成"));
          return;
        }
        rebasedBefore = new HashMap<>(filled);
        supplyNote = "摆料期间有外来补给增量，已重新建立取出前基线，未计作生产；";
      }
      WorkLedger.inventoryChange(before, filled);
      expectedFull =
          ProductionProof.crafted(
              rebasedBefore,
              placedTotal,
              outputFp,
              Math.multiplyExact(plannedBatches, output.getCount()));

      boolean preferQuickMove =
          !extractionFallbackUsed && (plannedBatches == 1 || output.getMaxStackSize() > 1);
      if (preferQuickMove) {
        Actions.click(0, 0, ContainerInput.QUICK_MOVE);
        totalClicks++;
        GuiContext.invalidate();
        refresh();
        phase = 3;
      } else {
        pickupRemaining = plannedBatches;
        cursorChunkPicked = 0;
        waitingStowSync = false;
        phase = 5;
      }
      return;
    }

    var outcome =
        evaluateOutcome(
            requestedBatches,
            plannedBatches,
            perBatchInputs,
            outputFp,
            output.getCount(),
            rebasedBefore,
            inventory(),
            remainingGridCounts(m),
            cellToFingerprint.size(),
            m.getCarried().isEmpty(),
            totalClicks,
            totalSyncs,
            extractionFallbackUsed || dragFallbackUsed,
            supplyNote);
    if (outcome.success()) {
      finishWithOutcome(outcome);
      return;
    }
    var decision =
        decideExtractionAfterQuickMove(
            true,
            m.getCarried().isEmpty(),
            gridMatchesPlannedCount(m, plannedBatches),
            ItemStack.matches(output, m.getSlot(0).getItem()),
            InventoryTolerance.confirms(expectedBeforeQuickMove(), inventory(), involved),
            extractionFallbackUsed);
    if (decision.allowFallback()) {
      extractionFallbackUsed = true;
      pickupRemaining = plannedBatches;
      cursorChunkPicked = 0;
      waitingStowSync = false;
      supplyNote += "QUICK_MOVE无效果已降级为PICKUP叠取；";
      phase = 5;
      return;
    }
    finishWithOutcome(outcome);
  }

  private Map<String, Integer> expectedBeforeQuickMove() {
    var actualBagBefore = new HashMap<>(rebasedBefore);
    perBatchInputs.forEach(
        (k, v) -> actualBagBefore.merge(k, -Math.multiplyExact(v, plannedBatches), Integer::sum));
    actualBagBefore.entrySet().removeIf(e -> e.getValue() <= 0);
    return actualBagBefore;
  }

  private CraftOutcome buildCurrentOutcome(String prefix) {
    var m = mc().player != null ? mc().player.containerMenu : null;
    if (rebasedBefore == null || perBatchInputs.isEmpty() || output == null || m == null) {
      return simpleFailure("PARTIAL", prefix);
    }
    var eval =
        evaluateOutcome(
            requestedBatches,
            plannedBatches,
            perBatchInputs,
            outputFp,
            output.getCount(),
            rebasedBefore,
            inventory(),
            remainingGridCounts(m),
            cellToFingerprint.size(),
            m.getCarried().isEmpty(),
            totalClicks,
            totalSyncs,
            extractionFallbackUsed || dragFallbackUsed,
            supplyNote);
    if (eval.confirmedBatches() > 0) return eval;
    return new CraftOutcome(
        false,
        eval.statusCode(),
        prefix,
        eval.requestedBatches(),
        0,
        Map.of(),
        Map.of(),
        Map.of(),
        eval.gridEmpty(),
        eval.cursorEmpty(),
        totalClicks,
        totalSyncs);
  }

  private CraftOutcome simpleFailure(String code, String msg) {
    return new CraftOutcome(
        false, code, msg, requestedBatches, 0, Map.of(), Map.of(), Map.of(), false, true, totalClicks, totalSyncs);
  }

  private void finishWithOutcome(CraftOutcome outcome) {
    long wallMs = Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
    PrepTelemetry.shared()
        .recordOp(
            Agent.task,
            "craft_batch_" + recipeId,
            Agent.task,
            telemetryOp,
            "1",
            "",
            wallMs,
            ticks,
            totalClicks,
            totalSyncs,
            0,
            0);
    if (parentJob instanceof MaterialPrepJob prep)
      prep.acceptCraftOutcome(this, recipeId.toString(), outcome);
    if (outcomeDone != null) {
      try {
        outcomeDone.accept(outcome);
      } catch (RuntimeException ignored) {
      }
    }
    finish(outcome.message());
  }

  @Override
  String interrupted() {
    return "制作已停止；已发送的配方/取出可能生效，合成栏及鼠标物品保留，请核对。";
  }
}
