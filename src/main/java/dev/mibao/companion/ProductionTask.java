package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.crafting.*;

/** Child tools retain their own permissions; fixed-area incremental search, finite recipe plan. */
public final class ProductionTask {
  public record Output(
      long epoch, String mode, String input, String item, int quantity, String id) {}

  public static Output lastOutput;
  private int verifiedOutput;
  private final boolean reserveSupplies;

  private final ActionContext context = ActionContext.capture();
  private final long deadline = System.currentTimeMillis() + 1_500_000L;
  private final String mode, item;
  private final int count;
  private final Consumer<String> done;
  private final BlockPos center = mc().player.blockPosition();
  private BlockPos table, furnace;
  private int scan, phase, batches;
  private long childSequence;
  private boolean pending, finished, planned, sourceTried;
  private int supplies, stationRepairs, stationChanges;
  private BlockPos supplyBox;
  private final String supplySource;
  private final Deque<Map.Entry<String, Integer>> suppliesNeeded = new ArrayDeque<>();
  private final Deque<CraftingRecipe> queue = new ArrayDeque<>();
  private final TaskCard card = new TaskCard();
  private final Map<String, CraftingRecipe> recipes = new HashMap<>();
  private AbstractCookingRecipe smelting;
  private JsonObject smeltReceipt;
  private CookingStation cooking = CookingStation.named("furnace");

  public ProductionTask cookingStation(String station) {
    cooking = CookingStation.named(station);
    return this;
  }

  static int applyCraftOutcome(
      Deque<CraftingRecipe> queue,
      String expectedRecipeId,
      String targetItemId,
      CraftBatchJob.CraftOutcome outcome,
      java.util.function.IntConsumer addBatches,
      java.util.function.IntConsumer addVerifiedOutput) {
    if (queue == null || outcome == null) return 0;
    List<String> ids = new ArrayList<>();
    for (var recipe : queue) ids.add(recipe.getId().toString());
    int popped =
        CraftBatchPolicy.applyCraftOutcome(
            ids,
            expectedRecipeId,
            targetItemId,
            toPolicyOutcome(outcome),
            addBatches,
            addVerifiedOutput);
    for (int i = 0; i < popped && !queue.isEmpty(); i++) queue.removeFirst();
    return popped;
  }

  private static CraftBatchPolicy.CraftOutcome toPolicyOutcome(CraftBatchJob.CraftOutcome o) {
    return new CraftBatchPolicy.CraftOutcome(
        o.success(),
        o.statusCode(),
        o.message(),
        o.requestedBatches(),
        o.confirmedBatches(),
        o.consumed(),
        o.produced(),
        o.surplus(),
        o.gridEmpty(),
        o.cursorEmpty(),
        o.clicks(),
        o.syncs());
  }

  static int coalesceHeadCount(
      Deque<CraftingRecipe> queue,
      boolean multiBatchEnabled,
      int maxRepeats) {
    if (queue == null) return 0;
    List<String> ids = new ArrayList<>();
    for (var recipe : queue) ids.add(recipe.getId().toString());
    return CraftBatchPolicy.coalesceHeadCount(ids, multiBatchEnabled, maxRepeats);
  }

  private CraftBatchJob.CraftOutcome lastCraftOutcome;
  private boolean lastCraftSettled;

  private void settleCraftOutcome(String expectedRecipeId, CraftBatchJob.CraftOutcome outcome) {
    if (lastCraftSettled || outcome == null) return;
    lastCraftSettled = true;
    int applied =
        applyCraftOutcome(
            queue,
            expectedRecipeId,
            item,
            outcome,
            n -> batches += n,
            n -> verifiedOutput += n);
    if (applied > 0) {
      card.current = batches;
      card.progress = "已确认制作 " + batches + " / " + card.target + " 批";
    }
  }

  private SupplyWait materialWait;
  private Map<String, Integer> failedStock;
  private long nextMaterialCheck;
  private boolean knownStationsChecked;

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public ProductionTask(String mode, String item, int count, Consumer<String> done) {
    this(mode, item, count, Store.data.productionSource, done);
  }

  public ProductionTask(String mode, String item, int count, String source, Consumer<String> done) {
    this(mode, item, count, source, false, done);
  }

  public ProductionTask(
      String mode,
      String item,
      int count,
      String source,
      boolean reserveSupplies,
      Consumer<String> done) {
    this.reserveSupplies = reserveSupplies;
    lastOutput = null;
    this.supplySource = source == null ? "" : Rules.clean(source.trim(), 128);
    this.mode = mode;
    this.item = item;
    this.count = count;
    this.done = done;
    card.kind = "production";
    card.progress = "准备生产，尚未确认产物";
    card.title = "生产 · " + mode;
    card.item = item;
    card.target = count;
    RestockTask.latest = card;
  }

  public boolean finished() {
    return finished;
  }

  public void cancel() {
    if (finished) return;
    finished = true;
    checkpoint("cancelled", pending);
    card.outcome = "cancelled";
    card.phase = "生产已停止";
    card.problem = "已确认制作批次 " + batches + "；合成栏、炉内及未核实步骤请重新观察";
    card.ended = System.currentTimeMillis();
    Companion.notifyUser(card.problem);
  }

  public void fail(String why) {
    if (mode.equals("smelt") && why.startsWith("{")) {
      var detail = com.google.gson.JsonParser.parseString(why).getAsJsonObject();
      end("部分完成：生产停止；" + Agent.str(detail, "detail", "请核对熔炼证据"));
      return;
    }
    end("部分完成：生产停止；已确认制作 " + batches + " 批。" + why);
  }

  public JsonObject recoveryEvidence() {
    if (Actions.job instanceof SmeltJob job && job.belongsTo(this)) return job.recoveryEvidence();
    if (smeltReceipt != null) return smeltReceipt.deepCopy();
    var r = new JsonObject();
    r.add("recovered_items", new JsonObject());
    r.addProperty("recovery_target", "unknown");
    r.addProperty("recovery_verified", false);
    r.addProperty("detail", "尚无本次熔炼同步回执；未观察的炉内库存未知，先核对背包、鼠标及目标炉");
    return r;
  }

  private boolean requestFuelSupply() {
    if (sourceTried || supplySource.isBlank()) return false;
    sourceTried = true;
    try {
      var target = new JsonObject();
      target.addProperty("place", supplySource);
      supplyBox = Actions.target(target);
      if (!mc().level.hasChunkAt(supplyBox)
          || !Rules.standardStorage(
              BuiltInRegistries.BLOCK
                  .getKey(mc().level.getBlockState(supplyBox).getBlock())
                  .toString())) throw new IllegalArgumentException("补料箱未加载或实际已非普通仓库");
      var open = new JsonObject();
      open.addProperty("x", supplyBox.getX());
      open.addProperty("y", supplyBox.getY());
      open.addProperty("z", supplyBox.getZ());
      child(
          "close_screen",
          new JsonObject(),
          () ->
              child(
                  "open_container",
                  open,
                  () -> {
                    if (!MenuContext.matches(supplyBox)
                        || !MenuContext.synchronizedNow()
                        || !MenuContext.kind().equals("storage"))
                      throw new IllegalArgumentException("燃料补料箱未取得同步内容，未投料");
                    Map<String, Integer> owned = stock(),
                        combined = new HashMap<>(owned),
                        durations = new HashMap<>();
                    for (var slot : mc().player.containerMenu.slots) {
                      var stack = slot.getItem();
                      int duration = SmeltJob.burnTime(stack, cooking);
                      if (duration <= 0) continue;
                      String id = key(stack);
                      durations.put(id, duration);
                      if (!PlayerSlots.isPlayer(slot, mc().player.getInventory()))
                        combined.merge(id, stack.getCount(), Integer::sum);
                    }
                    String existing =
                        smeltReceipt.get("fuel_in_furnace").getAsInt() > 0
                            ? smeltReceipt.get("fuel_id").getAsString()
                            : "";
                    if (!existing.isBlank())
                      durations.put(existing, smeltReceipt.get("fuel_ticks_per_item").getAsInt());
                    var plan =
                        SmeltFuelPlan.choose(
                            count * smelting.getCookingTime(),
                            existing,
                            smeltReceipt.get("fuel_in_furnace").getAsInt(),
                            combined,
                            durations,
                            item,
                            count);
                    if (plan.missing() > 0)
                      throw new IllegalArgumentException(
                          "补料箱与背包合计燃料仍不足，缺" + plan.fuel() + "×" + plan.missing());
                    int needed =
                        Math.max(
                            0,
                            plan.toAdd()
                                - Math.max(
                                    0,
                                    owned.getOrDefault(plan.fuel(), 0)
                                        - (plan.fuel().equals(item) ? count : 0)));
                    if (needed > 0) suppliesNeeded.add(Map.entry(plan.fuel(), needed));
                    WorkLedger.add("preparation", "补料箱燃料已实际打开核对，计划取" + plan.fuel() + "×" + needed);
                  }));
      return true;
    } catch (RuntimeException e) {
      smeltReceipt.addProperty("supply_problem", Rules.clean(e.getMessage(), 160));
      return false;
    }
  }

  private static boolean plain(net.minecraft.world.item.ItemStack s, String id) {
    return !s.isEmpty()
        && !s.hasTag()
        && BuiltInRegistries.ITEM.getKey(s.getItem()).toString().equals(id);
  }

  private boolean carrying(String id) {
    for (int i = 0; i < 36; i++)
      if (plain(mc().player.getInventory().getItem(i), id)
          && (!reserveSupplies || LogisticsRuntime.usable(id, LogisticsRuntime.count(id)) > 0))
        return true;
    return false;
  }

  private List<RecipePlanner.Recipe> recipeData;
  private RecipePlanner cachedPlanner;

  private RecipePlanner planner() {
    if (cachedPlanner != null) return cachedPlanner;
    var library = ClientRecipes.crafting();
    recipes.putAll(library.recipes());
    recipeData = library.plans();
    cachedPlanner = new RecipePlanner(recipeData);
    return cachedPlanner;
  }

  private static String key(net.minecraft.world.item.ItemStack s) {
    return BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
  }

  private Map<String, Integer> plainStock() {
    Map<String, Integer> stock = new HashMap<>();
    for (int i = 0; i < 36; i++) {
      var s = mc().player.getInventory().getItem(i);
      if (!s.isEmpty() && !s.hasTag()) stock.merge(key(s), s.getCount(), Integer::sum);
    }
    return stock;
  }

  private Map<String, Integer> taggedStock() {
    Map<String, Integer> stock = new HashMap<>();
    for (int i = 0; i < 36; i++) {
      var s = mc().player.getInventory().getItem(i);
      if (!s.isEmpty() && s.hasTag()) stock.merge(key(s), s.getCount(), Integer::sum);
    }
    return stock;
  }

  private Map<String, Integer> stock() {
    Map<String, Integer> stock = plainStock();
    if (reserveSupplies) stock.replaceAll((id, n) -> LogisticsRuntime.usable(id, n));
    return stock;
  }

  /** Base materials the whole recipe tree consumes, preferring canonical recipes matching {@code goal}. */
  private Map<String, Integer> needs(String goal, int amount) {
    planner();
    Map<String, Integer> direct = planner().diagnoseDirectNeeds(goal, amount, plainStock());
    if (!direct.isEmpty()) return direct;
    Map<String, Integer> infinite = new HashMap<>();
    for (var r : recipeData) {
      infinite.putIfAbsent(r.output(), 4096);
      for (var set : r.ingredients()) for (String id : set) infinite.putIfAbsent(id, 4096);
    }
    try {
      return planner().plan(goal, amount, infinite, true).consumedStock();
    } catch (RuntimeException e) {
      return Map.of();
    }
  }

  private String diagnosisText(String reason, String note) {
    return diagnosisText(reason, note, needs(item, count));
  }

  private String diagnosisText(String reason, String note, Map<String, Integer> need) {
    var receipt = ProductionDiagnosis.diagnose(reason, need, plainStock(), stock(), taggedStock());
    return receipt.text() + (note.isBlank() ? "" : "；" + note);
  }

  private String materialTimeout() {
    var receipt =
        ProductionDiagnosis.diagnose("", needs(item, count), plainStock(), stock(), taggedStock());
    String why =
        switch (receipt.reason()) {
          case ProductionDiagnosis.RESERVED -> "制作前等待材料30秒仍不足：材料被物流预留占用，当前可用不足；解除预留或提供可用材料后重试";
          case ProductionDiagnosis.NBT_EXCLUDED -> "制作前等待材料30秒仍不足：同名物品带NBT，不计作普通材料；提供无NBT材料或改用工作台";
          default -> "制作前等待材料30秒仍不足；当前步骤未投料";
        };
    return why + "；" + receipt.text();
  }

  private boolean tooLargeFor2x2() {
    planner();
    if (table != null || carrying("minecraft:crafting_table")) return false;
    boolean any = false;
    for (var r : recipeData)
      if (r.output().equals(item)) {
        any = true;
        if (!r.table()) return false;
      }
    return any;
  }

  private void plan(String goal, int amount) {
    if (planner() != null && recipeData.stream().noneMatch(r -> r.output().equals(goal)))
      throw new IllegalArgumentException(
          "[CRAFT_RECIPE_UNSUPPORTED] 客户端没有受支持的普通配方："
              + goal
              + "；先查lookup_client_recipes/recipe_details，不等待虚假的缺料");
    if (reserveSupplies && LogisticsRuntime.protectedId(goal))
      throw new IllegalArgumentException("生产目标或工作站已固定保护：" + goal);
    var p = planner().plan(goal, amount, stock(), table != null);
    for (String id : p.batches()) queue.add(recipes.get(id));
    card.target = batches + queue.size();
    card.current = batches;
    card.progress = "已确认制作 " + batches + " / " + card.target + " 批";
    card.next = "原料与工作站按整份配方准备，不自动采矿";
  }

  private void tryCraftPlan() {
    long now = System.currentTimeMillis();
    if (materialWait != null) {
      if (now < nextMaterialCheck) return;
      nextMaterialCheck = now + 500;
      var current = stock();
      if (current.equals(failedStock)) {
        if (materialWait.check(now, false) == SupplyWait.State.EXPIRED) {
          fail(materialTimeout());
          return;
        }
        card.phase = "等待临时制作补给";
        Agent.state = card.phase;
        return;
      }
      WorkLedger.inventoryChange(failedStock, current);
      failedStock = current;
    }
    try {
      plan(item, count);
      planned = true;
      materialWait = null;
      failedStock = null;
    } catch (IllegalArgumentException failure) {
      if (failure.getMessage().contains("CRAFT_RECIPE_UNSUPPORTED")) {
        fail(
            diagnosisText(
                ProductionDiagnosis.NO_RECIPE, "先查lookup_client_recipes/recipe_details，不等待虚假的缺料"));
        return;
      }
      if (failure.getMessage().contains("制作数量") || failure.getMessage().contains("4096步"))
        throw failure;
      if (tooLargeFor2x2()) {
        fail(
            diagnosisText(
                ProductionDiagnosis.RECIPE_TOO_LARGE,
                "目标配方需要3×3工作台，当前只有2×2合成格且附近没有可用工作台；先放置或靠近工作台，不等待30秒",
                Map.of()));
        return;
      }
      if (bagFullForNewOutput(currentPlainBagSlots(), item)) {
        fail(
            "[BAG_FULL] 背包已满（36/36 且无法合并目标产物 "
                + item
                + "），当前也缺少可用材料，未打开合成界面；请先整理背包或存入容器。");
        return;
      }
      if (supplySource.isBlank() && !sourceTried && batches == 0 && queue.isEmpty()) {
        if (materialWait == null) {
          materialWait = new SupplyWait(30);
          failedStock = Map.copyOf(stock());
          checkpoint("waiting_materials", false);
        }
        if (materialWait.check(now, false) == SupplyWait.State.EXPIRED) {
          fail(materialTimeout());
          return;
        }
        card.phase = "等待临时制作补给";
        card.next = Rules.clean(failure.getMessage(), 180) + "；玩家提供材料后重新规划";
        Agent.state = card.phase;
        nextMaterialCheck = now + 500;
        return;
      }
      if (sourceTried || supplySource.isBlank()) throw failure;
      sourceTried = true;
      JsonObject a = new JsonObject();
      a.addProperty("place", supplySource);
      supplyBox = Actions.target(a);
      if (!mc().level.hasChunkAt(supplyBox)
          || !Rules.standardStorage(
              BuiltInRegistries.BLOCK
                  .getKey(mc().level.getBlockState(supplyBox).getBlock())
                  .toString()))
        throw new IllegalArgumentException("生产补料来源不是已加载的普通仓库；" + failure.getMessage());
      JsonObject open = new JsonObject();
      open.addProperty("x", supplyBox.getX());
      open.addProperty("y", supplyBox.getY());
      open.addProperty("z", supplyBox.getZ());
      child(
          "open_container",
          open,
          () -> {
            if (!MenuContext.matches(supplyBox)
                || !MenuContext.synchronizedNow()
                || !MenuContext.kind().equals("storage"))
              throw new IllegalArgumentException("补料源菜单未同步或用途未知");
            Map<String, Integer> owned = stock(), combined = new HashMap<>(owned);
            for (var slot : mc().player.containerMenu.slots) {
              var s = slot.getItem();
              if (!PlayerSlots.isPlayer(slot, mc().player.getInventory())
                  && !s.isEmpty()
                  && !NeoItemCompat.hasTag(s))
                combined.merge(
                    BuiltInRegistries.ITEM.getKey(s.getItem()).toString(),
                    s.getCount(),
                    Integer::sum);
            }
            var virtual = planner().plan(item, count, combined, table != null);
            virtual
                .consumedStock()
                .forEach(
                    (id, n) -> {
                      int shortage = Math.max(0, n - owned.getOrDefault(id, 0));
                      if (shortage > 0) suppliesNeeded.add(Map.entry(id, shortage));
                    });
            if (suppliesNeeded.isEmpty()) throw new IllegalArgumentException("来源未提供可用缺料，停止而不反复取货");
            card.next = "从指定来源核实取料，再按真实背包重新规划";
          });
    }
  }

  public void tick() {
    if (finished || pending) return;
    if (!context.current()) {
      cancel();
      return;
    }
    if (System.currentTimeMillis() > deadline
        || SurvivalPolicy.blocked(
            mc().player.getHealth(),
            SurvivalPolicy.critical(mc().player.getMaxHealth()),
            Store.config.testIgnoreLowHealth)
        || mc().player.getFoodData().getFoodLevel() < 4) {
      fail("超过25分钟或生命/饥饿不足；保留现场");
      return;
    }
    if (scan < 2023) {
      long until = System.nanoTime() + 2_000_000;
      for (int n = 0; scan < 2023 && n < 256 && System.nanoTime() < until; n++, scan++) {
        int j = scan;
        BlockPos p = center.offset(j % 17 - 8, (j / 289) % 7 - 3, (j / 17) % 17 - 8);
        if (!mc().level.hasChunkAt(p)) continue;
        var block = mc().level.getBlockState(p).getBlock();
        if (block == net.minecraft.world.level.block.Blocks.CRAFTING_TABLE
            && (table == null || p.distSqr(center) < table.distSqr(center))) table = p;
        if (block == cooking.block()
            && (furnace == null || p.distSqr(center) < furnace.distSqr(center))) furnace = p;
      }
      card.phase = "分帧寻找附近工作台/熔炉";
      return;
    }
    if (!knownStationsChecked) {
      knownStationsChecked = true;
      findKnownStations();
      return;
    }
    if (!suppliesNeeded.isEmpty()) {
      if (mc().screen != null) {
        close();
        return;
      }
      if (++supplies > 16) {
        fail("补料达到16次操作上限");
        return;
      }
      var next = suppliesNeeded.removeFirst();
      int amount = Math.min(64, next.getValue());
      if (next.getValue() > amount)
        suppliesNeeded.addFirst(Map.entry(next.getKey(), next.getValue() - amount));
      JsonObject a = new JsonObject();
      a.addProperty("place", supplySource);
      a.addProperty(
          "item", reserveSupplies ? LogisticsRuntime.filter(next.getKey()) : next.getKey());
      a.addProperty("count", amount);
      Actions.lastTransfer = null;
      child(
          "fetch",
          a,
          () -> {
            var receipt = Actions.lastTransfer;
            if (receipt == null
                || receipt.epoch() != context.epoch()
                || receipt.deposit()
                || receipt.moved() != amount) throw new IllegalArgumentException("补料未完整核实，不重放取货");
            WorkLedger.add(
                "preparation", "从指定来源取到 " + amount + " 个 " + next.getKey() + "，准备后重新核对配方");
          });
      return;
    }
    if (!planned) {
      if (mode.equals("craft")) {
        if (mc().screen != null) {
          close();
          return;
        }
        tryCraftPlan();
        return;
      } else {
        if (mode.equals("smelt")) {
          smelting = cooking.recipe(item);
          if (smelting == null) {
            fail(
                diagnosisText(
                    ProductionDiagnosis.NO_RECIPE,
                    "没有普通原版熔炼配方：" + item + "；先查lookup_client_recipes/recipe_details，不等待虚假的缺料",
                    Map.of(item, Math.max(1, count))));
            return;
          }
          card.item =
              BuiltInRegistries.ITEM
                  .getKey(smelting.getResultItem(mc().level.registryAccess()).getItem())
                  .toString();
        }
        if (furnace == null && !carrying(cooking.id())) plan(cooking.id(), 1);
        if (mode.equals("workshop")
            && table == null
            && !carrying("minecraft:crafting_table")
            && queue.isEmpty()) plan("minecraft:crafting_table", 1);
      }
      planned = true;
      return;
    }
    if (!queue.isEmpty()) {
      var r = queue.peekFirst();
      // Re-check the remaining batches against the current inventory and pin this batch's material
      // variants, so a flexible ingredient cannot consume what a later batch specifically needs.
      List<String> remainingIds = new ArrayList<>();
      for (var queued : queue) remainingIds.add(queued.getId().toString());
      var picks = planner().firstBatchPicks(remainingIds, stock());
      if (picks != null && picks.isEmpty()) {
        fail(
            "[CRAFT_MATERIALS] 剩余 "
                + queue.size()
                + " 批在当前普通背包下已无法全部完成（材料变体不足），本批未摆料；请补充材料后重新下令");
        return;
      }
      if (!hasRoomForHeadBatch(r, picks)) return;
      boolean needsTable = !r.canCraftInDimensions(2, 2);
      if (needsTable && !station(true)) return;
      if (!needsTable
          && !(mc().player.containerMenu instanceof InventoryMenu)
          && !(mc().player.containerMenu instanceof CraftingMenu)) {
        close();
        return;
      }
      if (mc().screen == null) {
        child("open_inventory", new JsonObject(), null);
        return;
      }
      if (!(mc().player.containerMenu instanceof InventoryMenu)
          && !(mc().player.containerMenu instanceof CraftingMenu)) {
        fail("当前菜单不支持合成");
        return;
      }

      int repeats = coalesceHeadCount(queue, Store.config.multiBatchCrafting, 64);
      final long expectedChild = childSequence + 1;
      CraftBatchJob.preferBatch(
          r.getId().toString(),
          picks,
          repeats,
          outcome -> {
            if (finished || !pending || expectedChild != childSequence || !context.current()) return;
            lastCraftOutcome = outcome;
            lastCraftSettled = false;
            settleCraftOutcome(r.getId().toString(), outcome);
          });
      lastCraftOutcome = null;
      lastCraftSettled = false;
      JsonObject a = new JsonObject();
      a.addProperty("recipe", r.getId().toString());
      if (repeats > 1) a.addProperty("repeats", repeats);
      child(
          "craft_batch",
          a,
          () -> {
            if (!lastCraftSettled) {
              var out =
                  lastCraftOutcome != null
                      ? lastCraftOutcome
                      : new CraftBatchJob.CraftOutcome(
                          true,
                          "VERIFIED",
                          "",
                          1,
                          1,
                          Map.of(),
                          Map.of(
                              BuiltInRegistries.ITEM
                                  .getKey(r.getResultItem(mc().level.registryAccess()).getItem())
                                  .toString(),
                              CraftBatchJob.outputAllowed(
                                      r.getResultItem(mc().level.registryAccess()))
                                  ? r.getResultItem(mc().level.registryAccess()).getCount()
                                  : 0),
                          Map.of(),
                          true,
                          true,
                          0,
                          0);
              settleCraftOutcome(r.getId().toString(), out);
            }
          });
      return;
    }
    if (mode.equals("craft")) {
      if (mc().screen != null) {
        close();
        return;
      }
      end("成功：制作计划完成，已逐批核对 " + batches + " 批；目标为新增 " + item + " ×" + count + "（配方批量可能多产），已正常退出界面。");
      return;
    }
    if (mode.equals("workshop")) {
      if (!station(true)) return;
      if (mc().screen != null) {
        close();
        return;
      }
      if (!station(false)) return;
      if (mc().screen != null) {
        close();
        return;
      }
      card.progress = "工作台与熔炉已确认";
      end("成功：附近工作台和普通熔炉均已找到或放置并核验；界面已退出，未额外消耗原料进行测试。");
      return;
    }
    if (phase == 0) {
      if (!station(false)) return;
      JsonObject a = new JsonObject();
      a.addProperty("item", item);
      a.addProperty("count", count);
      child(
          "smelt_batch",
          a,
          () -> {
            verifiedOutput = count * smelting.getResultItem(mc().level.registryAccess()).getCount();
            phase = 1;
          });
      return;
    }
    if (mc().screen != null) {
      close();
      return;
    }
    end("成功：熔炼与取出数量均已核实，已正常退出熔炉界面。");
  }

  private boolean station(boolean crafting) {
    BlockPos pos = crafting ? table : furnace;
    String id = crafting ? "minecraft:crafting_table" : cooking.id();
    Class<?> kind = crafting ? CraftingMenu.class : cooking.menu();
    if (pos != null && !mc().level.hasChunkAt(pos))
      throw new IllegalArgumentException("已选工作站区块未加载，仍未知，不复制放置新站点");
    if (pos != null
        && !BuiltInRegistries.BLOCK
            .getKey(mc().level.getBlockState(pos).getBlock())
            .toString()
            .equals(id)) {
      if (++stationChanges > 2) throw new IllegalArgumentException("工作站连续变化两次，停止恢复");
      WorldSense.record(pos, mc().level.getBlockState(pos));
      if (crafting) table = null;
      else furnace = null;
      pos = null;
    }
    if (pos == null && !carrying(id)) {
      if (++stationRepairs > 2) throw new IllegalArgumentException("准备工作站达到两次恢复预算");
      var remaining = new ArrayDeque<>(queue);
      queue.clear();
      plan(id, 1);
      queue.addAll(remaining);
      card.target = batches + queue.size();
      return false;
    }
    if (pos == null) {
      if (mc().screen != null) {
        close();
        return false;
      }
      if (!carrying(id)) throw new IllegalArgumentException("缺少工作站 " + id + "，附近已加载区域未找到；请提供材料/物品");
      JsonObject a = new JsonObject();
      a.addProperty("item", id);
      child(
          "place_block",
          a,
          () -> {
            if (crafting) table = PlaceJob.lastPlaced;
            else furnace = PlaceJob.lastPlaced;
          });
      return false;
    }
    if (mode.equals("workshop") && queue.isEmpty()) return true;
    if (mc().player.containerMenu.getClass() == kind && MenuContext.matches(pos)) return true;
    if (mc().screen != null) {
      close();
      return false;
    }
    JsonObject a = new JsonObject();
    a.addProperty("x", pos.getX());
    a.addProperty("y", pos.getY());
    a.addProperty("z", pos.getZ());
    child("open_container", a, null);
    return false;
  }

  private void close() {
    child("close_screen", new JsonObject(), null);
  }

  private void findKnownStations() {
    for (String category : List.of("crafting", "furnace"))
      for (var point :
          Store.data.world.query(
              context.dimension(), center.getX(), center.getY(), center.getZ(), "", category, 64, 24)) {
        var pos = new BlockPos(point.x, point.y, point.z);
        if (!mc().level.hasChunkAt(pos)) continue;
        var state = mc().level.getBlockState(pos);
        if (state.is(net.minecraft.world.level.block.Blocks.CRAFTING_TABLE)
            && (table == null || pos.distSqr(center) < table.distSqr(center))) table = pos;
        if (state.is(cooking.block())
            && (furnace == null || pos.distSqr(center) < furnace.distSqr(center))) furnace = pos;
      }
  }

  private void checkpoint(String phase, boolean uncertain) {
    if (!context.scope().equals(Store.scope())) return;
    JsonObject d = new JsonObject();
    d.addProperty("mode", mode);
    d.addProperty("item", item);
    d.addProperty("requested", count);
    d.addProperty("confirmed_batches", batches);
    d.addProperty("remaining_batches", queue.size());
    if (mode.equals("smelt")) d.add("recovery", recoveryEvidence());
    RecoveryLedger.put("production", phase, uncertain, d, context.dimension());
  }

  static boolean bagFullForNewOutput(
      List<InventoryCapacityPlanner.BagSlot> bagSlots, String outputItemId) {
    if (bagSlots == null || bagSlots.isEmpty()) return false;
    for (var slot : bagSlots) {
      if (slot == null || slot.count() <= 0 || slot.fingerprint() == null || slot.fingerprint().isEmpty()) {
        return false;
      }
      if (!slot.protectedSlot() && slot.count() < Math.max(1, slot.maxStack())) {
        String baseId = slot.fingerprint().split("#", 2)[0];
        if (baseId.equals(outputItemId)) return false;
      }
    }
    return true;
  }

  private List<InventoryCapacityPlanner.BagSlot> currentPlainBagSlots() {
    List<InventoryCapacityPlanner.BagSlot> bagSlots = new ArrayList<>(36);
    for (int i = 0; i < 36; i++) {
      var st = mc().player.getInventory().getItem(i);
      String fp = st.isEmpty() ? "" : WorldSense.fingerprint(st);
      boolean protectedSlot =
          !st.isEmpty() && (NeoItemCompat.hasTag(st) || LogisticsRuntime.protectedItem(st));
      bagSlots.add(
          new InventoryCapacityPlanner.BagSlot(
              i, fp, st.getCount(), Math.max(1, st.getMaxStackSize()), protectedSlot, 0));
    }
    return bagSlots;
  }

  static boolean precheckBatchBagCapacity(
      List<InventoryCapacityPlanner.BagSlot> bagSlots,
      Map<String, Integer> perBatchInputs,
      InventoryCapacityPlanner.ItemSpec output) {
    return InventoryCapacityPlanner.maxCraftOutputBatches(bagSlots, perBatchInputs, output, 1) >= 1;
  }

  private boolean hasRoomForHeadBatch(CraftingRecipe r, List<String> picks) {
    var out = r.getResultItem(mc().level.registryAccess());
    if (out.isEmpty()) return true;
    String outId = BuiltInRegistries.ITEM.getKey(out.getItem()).toString();
    String outFp = WorldSense.fingerprint(out);
    List<InventoryCapacityPlanner.BagSlot> bagSlots = new ArrayList<>(36);
    Map<String, Integer> remainingReserve = new HashMap<>();
    for (int i = 0; i < 36; i++) {
      var st = mc().player.getInventory().getItem(i);
      String fp = st.isEmpty() ? "" : WorldSense.fingerprint(st);
      boolean protectedSlot =
          !st.isEmpty() && (NeoItemCompat.hasTag(st) || LogisticsRuntime.protectedItem(st));
      int slotReserve = 0;
      if (!fp.isEmpty() && reserveSupplies) {
        int rem = remainingReserve.computeIfAbsent(fp, k -> LogisticsRuntime.reserve(k));
        slotReserve = Math.min(st.getCount(), Math.max(0, rem));
        remainingReserve.put(fp, Math.max(0, rem - slotReserve));
      }
      bagSlots.add(
          new InventoryCapacityPlanner.BagSlot(
              i, fp, st.getCount(), Math.max(1, st.getMaxStackSize()), protectedSlot, slotReserve));
    }
    Map<String, Integer> perBatchInputs = new LinkedHashMap<>();
    if (picks != null && !picks.isEmpty()) {
      for (String id : picks) {
        String matchFp = id;
        for (int i = 0; i < 36; i++) {
          var st = mc().player.getInventory().getItem(i);
          if (!st.isEmpty()
              && !NeoItemCompat.hasTag(st)
              && BuiltInRegistries.ITEM.getKey(st.getItem()).toString().equals(id)) {
            matchFp = WorldSense.fingerprint(st);
            break;
          }
        }
        perBatchInputs.merge(matchFp, 1, Integer::sum);
      }
    }
    boolean fits =
        precheckBatchBagCapacity(
            bagSlots,
            perBatchInputs,
            new InventoryCapacityPlanner.ItemSpec(
                outFp, Math.max(1, out.getCount()), Math.max(1, out.getMaxStackSize())));
    if (!fits) {
      fail(
          "[BAG_FULL] 背包已满（无可用空格且无法合并目标产物 "
              + outId
              + "），未打开合成界面；请先整理背包或存入容器。");
    }
    return fits;
  }

  private void child(String tool, JsonObject a, Runnable success) {
    checkpoint(tool, true);
    pending = true;
    long child = ++childSequence;
    card.phase = ActionSummary.step(tool);
    Agent.execute(
        tool,
        a,
        r -> {
          if (finished || !pending || child != childSequence || !context.current()) return;
          pending = false;
          if (tool.equals("smelt_batch") && r.startsWith("{")) {
            smeltReceipt = com.google.gson.JsonParser.parseString(r).getAsJsonObject();
            if (Agent.str(smeltReceipt, "reason_code", "").equals("MISSING_FUEL")
                && requestFuelSupply()) {
              return;
            }
          }
          if (Rules.actionFailed(r)
              || ("craft_batch".equals(tool)
                  && lastCraftOutcome != null
                  && (!lastCraftOutcome.success() || lastCraftOutcome.confirmedBatches() <= 0))) {
            fail(r);
            return;
          }
          try {
            if (success != null) success.run();
            checkpoint(tool + "_returned", false);
          } catch (Exception e) {
            fail("前置核对失败：" + Rules.clean(e.getMessage(), 240));
          }
        });
  }

  private void end(String r) {
    if (finished) return;
    if (r.startsWith("成功") || verifiedOutput > 0) {
      String output =
          mode.equals("smelt")
              ? BuiltInRegistries.ITEM
                  .getKey(smelting.getResultItem(mc().level.registryAccess()).getItem())
                  .toString()
              : item;
      lastOutput =
          new Output(
              context.epoch(), mode, item, output, verifiedOutput, java.util.UUID.randomUUID().toString());
    }
    finished = true;
    checkpoint(r.startsWith("成功") ? "complete" : "stopped", !r.startsWith("成功"));
    card.phase = ActionSummary.describe(r);
    card.outcome = r.startsWith("成功") ? "complete" : "blocked";
    card.problem = r.startsWith("成功") ? "" : r;
    card.ended = System.currentTimeMillis();
    if (mode.equals("smelt")) {
      var receipt = recoveryEvidence();
      boolean success = r.startsWith("成功");
      receipt.addProperty("status", success ? "verified" : "partial");
      receipt.addProperty("business_success", success);
      if (success) receipt.addProperty("reason_code", "NONE");
      if (!r.startsWith("{")) receipt.addProperty("detail", r);
      receipt.addProperty("confirmed_output", verifiedOutput);
      done.accept(receipt.toString());
    } else done.accept(r);
  }
}
