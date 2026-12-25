package dev.mibao.companion;

import com.google.gson.*;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

/** Acquires and verifies ordinary materials for the blocks still missing at a blueprint anchor. */
final class BlueprintPrepareJob extends Actions.Job {
  private static final String CHECKPOINT = "blueprint_prepare";
  private static final int MAX_WRITES = 160;

  private final JsonObject args;
  private final String name;
  private final BlueprintLibrary.LoadedBlueprint blueprint;
  private final BlockPos anchor, table, furnace;
  private final String fuel;
  private final List<BlockPos> sources;
  private final Terminal terminal;
  private final Map<BlockPos, Source> observed = new LinkedHashMap<>();
  private final Set<BlockPos> scanned = new HashSet<>();
  private final Map<String, Integer> fetched = new TreeMap<>();
  private List<RecipePlanner.Recipe> recipes;
  private Map<String, Integer> goals;
  private Map<String, Integer> unresolvedPlan = Map.of();
  private BlockPos ownedMenu;
  private boolean ownsInventory;
  private boolean useNetwork, networkExhausted;
  private int nextSource, writes, crafted;
  private int fuelRemaining, smelted;
  private AbstractContainerMenu confirmedFurnaceMenu;
  private int confirmedRemainingFuel;
  private JsonObject pending;
  private JsonObject networkPending;
  private static BlueprintPrepareJob attaching;
  private java.util.function.Predicate<ContainerJob> fetchAttachment;
  private Consumer<CraftBatchJob> craftAttachment;
  private Consumer<SmeltJob> smeltAttachment;

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  private record Source(BlockPos partner, Map<String, Integer> stock) {}
  private record Smelting(String input, String output, BlueprintSmeltBudget.Batch batch) {}
  private record Terminal(BlockPos pos, String kind) {
    String tool() {
      return kind.equals("ae2") ? "ae_fetch" : "rs_fetch";
    }

    String adapter() {
      return kind.equals("ae2") ? "AE" : "RS";
    }
  }

  BlueprintPrepareJob(JsonObject a, Consumer<String> done) throws IOException {
    super(done);
    String error = BlueprintPrepareArgs.validate(a);
    if (!error.isEmpty()) throw new IllegalArgumentException(error);
    args = a.deepCopy();
    name = args.get("name").getAsString();
    blueprint = BlueprintLibrary.loadWithMeta(name, Agent.number(args, "rotation", 0),
        Agent.str(args, "mirror", "none"));
    BlueprintOperations.checkHash(Agent.str(args, "expected_sha256", ""), blueprint.sha256());
    anchor = position(args);
    var localSources = new ArrayList<BlockPos>();
    Terminal selectedTerminal = null;
    if (args.has("sources")) {
      for (var element : args.getAsJsonArray("sources")) {
        var reference = element.getAsJsonObject();
        String kind = BlueprintPrepareArgs.kind(reference);
        BlockPos pos = position(reference);
        if (kind.equals("chest")) localSources.add(pos);
        else selectedTerminal = new Terminal(pos, kind);
      }
    }
    sources = List.copyOf(localSources);
    terminal = selectedTerminal;
    table = args.has("table") ? position(args.getAsJsonObject("table")) : null;
    furnace = args.has("furnace") ? position(args.getAsJsonObject("furnace")) : null;
    fuel = Agent.str(args, "fuel", "");
    fuelRemaining = Agent.number(args, "max_fuel", 0);
    var records = Store.data.checkpoints;
    if (records != null) {
      var record = records.get(dimension + "|" + CHECKPOINT);
      if (record != null && record.has("uncertain") && record.get("uncertain").getAsBoolean())
        pending = record.deepCopy();
    }
    goals = pending == null && !args.has("reconcile") ? remaining() : Map.of();
  }

  private static int integer(JsonObject a, String key) {
    if (!a.has(key) || !a.get(key).isJsonPrimitive() || !a.getAsJsonPrimitive(key).isNumber())
      throw new IllegalArgumentException(key + " 必须是整数");
    return a.getAsJsonPrimitive(key).getAsBigDecimal().intValueExact();
  }

  private static BlockPos position(JsonObject a) {
    return new BlockPos(integer(a, "x"), integer(a, "y"), integer(a, "z"));
  }

  private static JsonObject coordinates(BlockPos p) {
    var a = new JsonObject();
    a.addProperty("x", p.getX());
    a.addProperty("y", p.getY());
    a.addProperty("z", p.getZ());
    return a;
  }

  private Map<String, Integer> remaining() {
    return BlueprintBuildJob.previewRemainingMaterials(
        blueprint.spec(), anchor.getX(), anchor.getY(), anchor.getZ(),
        Agent.number(args, "y_min", Integer.MIN_VALUE),
        Agent.number(args, "y_max", Integer.MAX_VALUE));
  }

  @Override
  void tick() {
    try {
      step();
    } catch (IllegalArgumentException | IllegalStateException failure) {
      end(pending == null ? "blocked" : "pending", failure.getMessage());
    }
  }

  private void step() {
    if (++ticks > 3600 || writes >= MAX_WRITES) {
      end("blocked", "达到本次备料的执行预算");
      return;
    }
    if (pending != null || args.has("reconcile")) {
      reconcile();
      return;
    }
    var player = mc().player;
    if (!player.containerMenu.getCarried().isEmpty()) {
      end("blocked", "鼠标当前有物品，请确认现场");
      return;
    }
    boolean inventoryOpen = ownsInventory && player.containerMenu.getClass() == InventoryMenu.class
        && mc().gui.screen() instanceof net.minecraft.client.gui.screens.inventory.InventoryScreen;
    boolean tableOpen = table != null && table.equals(ownedMenu) && MenuContext.matches(table)
        && player.containerMenu.getClass() == CraftingMenu.class;
    boolean terminalOpen = terminal != null && terminal.pos().equals(ownedMenu)
        && MenuContext.matches(terminal.pos()) && terminalAvailable();
    boolean furnaceOpen = furnace != null && furnace.equals(ownedMenu) && MenuContext.matches(furnace)
        && player.containerMenu.getClass() == FurnaceMenu.class;
    if (mc().gui.screen() != null && !inventoryOpen && !tableOpen && !terminalOpen && !furnaceOpen) {
      end("blocked", "现有界面由玩家持有，请先退出");
      return;
    }
    goals = remaining();
    Map<String, Integer> bag = bag();
    if (gaps(goals, bag).isEmpty()) {
      unresolvedPlan = Map.of();
      if (inventoryOpen || tableOpen || terminalOpen || furnaceOpen) close();
      else end("prepared", "现场剩余材料已由普通背包库存覆盖");
      return;
    }

    if (recipes == null) recipes = ClientRecipes.crafting().plans().stream()
        .filter(recipe -> !LogisticsRuntime.protectedId(recipe.output()))
        .map(BlueprintPrepareJob::excludeProtectedIngredients)
        .filter(recipe -> recipe.ingredients().stream().noneMatch(Set::isEmpty))
        .toList();
    boolean tableUsable = table != null && mc().level.hasChunkAt(table)
        && mc().level.getBlockState(table).is(Blocks.CRAFTING_TABLE);
    Map<String, Integer> networkStock = terminalOpen ? terminalStock() : Map.of();
    var stock = MaterialSupplyPlanner.stock(bag,
        observed.values().stream().map(BlueprintPrepareJob::usableQuote).toList(),
        terminalOpen ? networkStock : null);
    var plan = MaterialSupplyPlanner.plan(goals, stock, recipes, tableUsable);
    unresolvedPlan = plan.missing();
    if (!useNetwork && !plan.missing().isEmpty() && nextSource < sources.size()) {
      if (inventoryOpen || tableOpen || furnaceOpen) {
        close();
        return;
      }
      observeNext();
      return;
    }

    var required = gaps(plan.requiredStock(), bag);
    if (!required.isEmpty()) {
      if (terminalOpen) {
        var need = required.entrySet().iterator().next();
        int count = Math.min(16, Math.min(need.getValue(), networkStock.getOrDefault(need.getKey(), 0)));
        if (count > 0) fetchTerminal(need.getKey(), count);
        else end("blocked", "网络端未能确认所需现货");
        return;
      }
      if (inventoryOpen || tableOpen || furnaceOpen) {
        close();
        return;
      }
      if (fetchPhysical(required)) return;
      end("blocked", "授权来源未观察到计划需要的现货");
      return;
    }
    if (plan.batches().isEmpty()) {
      if (terminalOpen) {
        networkExhausted = true;
        useNetwork = false;
        close();
        return;
      }
      if (inventoryOpen || tableOpen) {
        close();
        return;
      }
      var smelting = smelting(bag, tableUsable);
      if (smelting != null) {
        if (furnaceOpen) smelt(smelting);
        else openFurnace(ignored -> {});
        return;
      }
      if (!useNetwork && furnace != null && !observed.isEmpty()) {
        var fromBoxes = smelting(stock, tableUsable);
        if (fromBoxes != null) {
          var forFurnace = Map.of(
              fromBoxes.input(), fromBoxes.batch().input() + goals.getOrDefault(fromBoxes.input(), 0),
              fuel, fromBoxes.batch().fuel() + goals.getOrDefault(fuel, 0));
          if (furnaceOpen) {
            close();
            return;
          }
          if (fetchPhysical(gaps(forFurnace, bag))) return;
        }
      }
      if (terminal != null && !networkExhausted) {
        if (furnaceOpen) {
          close();
          return;
        }
        useNetwork = true;
        openTerminal();
        return;
      }
      end("blocked", plan.searchLimited() ? "普通配方搜索达到上限"
          : "授权库存和已验证的普通配方无法补齐。请查看持有缺口与工作台状态");
      return;
    }
    RecipePlanner.Batch batch = plan.batches().get(0);
    if (terminalOpen || furnaceOpen) {
      close();
      return;
    }
    if (!inventoryOpen && !tableOpen) {
      if (batch.usesTable()) openTable();
      else openInventory();
      return;
    }
    if (batch.usesTable() && !tableOpen) {
      close();
      return;
    }
    craft(batch, countConsecutiveBatches(plan.batches(), batch, Store.config.multiBatchCrafting));
  }

  static boolean sameStorage(BlockPos pos, BlockPos expectedPartner) {
    try {
      return partner(pos).equals(expectedPartner);
    } catch (IllegalArgumentException changed) {
      return false;
    }
  }

  private static BlockPos partner(BlockPos pos) {
    var level = mc().level;
    if (!level.hasChunkAt(pos))
      throw new IllegalArgumentException("授权容器区块未加载 " + pos.toShortString());
    var state = level.getBlockState(pos);
    if (state.is(Blocks.BARREL)) return pos;
    if (!state.is(Blocks.CHEST) && !state.is(Blocks.TRAPPED_CHEST))
      throw new IllegalArgumentException("仅支持显式授权的原版箱子、陷阱箱和木桶 "
          + pos.toShortString());
    var type = state.getValue(ChestBlock.TYPE);
    if (type == ChestType.SINGLE) return pos;
    var other = pos.relative(ChestBlock.getConnectedDirection(state));
    if (!level.hasChunkAt(other))
      throw new IllegalArgumentException("双箱另一侧区块未加载 " + other.toShortString());
    var otherState = level.getBlockState(other);
    if (!otherState.is(state.getBlock()) || otherState.getValue(ChestBlock.TYPE) == ChestType.SINGLE
        || otherState.getValue(ChestBlock.TYPE) == type
        || otherState.getValue(ChestBlock.FACING) != state.getValue(ChestBlock.FACING)
        || !other.relative(ChestBlock.getConnectedDirection(otherState)).equals(pos))
      throw new IllegalArgumentException("双箱连接无法确认 " + pos.toShortString());
    return other;
  }

  private void observeNext() {
    var pos = sources.get(nextSource++);
    if (scanned.contains(pos)) return;
    BlockPos partner = partner(pos);
    writeChild("open_container", coordinates(pos), () -> {}, result -> {
      if (MenuContext.matches(pos)) ownedMenu = pos;
      if (!observe(pos, partner)) {
        end("blocked", "授权容器没有可核验的原版库存 " + pos.toShortString() + " · " + result);
        return;
      }
      close();
    });
  }

  private boolean observe(BlockPos pos, BlockPos expectedPartner) {
    if (!MenuContext.matches(pos)
        || mc().player.containerMenu.getClass() != ChestMenu.class
        || !MenuContext.synchronizedNow()
        || !mc().player.containerMenu.getCarried().isEmpty()) return false;
    ownedMenu = pos;
    var menu = (ChestMenu) mc().player.containerMenu;
    if (!sameStorage(pos, expectedPartner)
        || menu.getRowCount() != (pos.equals(expectedPartner) ? 3 : 6)) return false;
    Map<String, Integer> stock = new TreeMap<>();
    for (int i = 0; i < menu.getRowCount() * 9; i++) {
      var slot = menu.getSlot(i);
      if (PlayerSlots.isPlayer(slot, mc().player.getInventory()) || !slot.mayPickup(mc().player)) return false;
      addPlain(stock, slot.getItem());
    }
    scanned.add(pos);
    scanned.add(expectedPartner);
    observed.put(pos, new Source(expectedPartner, stock));
    return true;
  }

  private void fetch(BlockPos pos, Source source, String item, int count) {
    if (!partner(pos).equals(source.partner())) {
      end("blocked", "授权容器连接已变化，请重新观察 " + pos.toShortString());
      return;
    }
    var a = coordinates(pos);
    a.addProperty("item", LogisticsRuntime.filter(item));
    a.addProperty("count", count);
    var operation = detail("fetch");
    operation.add("source", coordinates(pos));
    operation.addProperty("item", item);
    operation.addProperty("requested", count);

    writes++;
    java.util.function.Predicate<ContainerJob> binding = transfer -> {
      String fingerprint = LogisticsRuntime.filter(item);
      if (!transfer.blueprintStepMatches(pos, fingerprint, count)) return false;
      transfer.blueprintSource(source.partner(), (before, held) -> {
        if (LogisticsRuntime.protectedId(item))
          throw new IllegalArgumentException("目标物料刚被保护，未点击容器");
        operation.addProperty("source_before", before.getOrDefault(fingerprint, 0));
        operation.addProperty("held_before", held.getOrDefault(fingerprint, 0));
        operation.add("source_partner", coordinates(source.partner()));
        begin(operation);
      });
      return true;
    };
    writeChild("fetch", a, () -> {
      if (!sameStorage(pos, source.partner()))
        throw new IllegalArgumentException("授权原版容器连接改变，未发取料");
      attaching = this;
      fetchAttachment = binding;
    }, result -> {
      clearAttachment();
      if (pending == null) {
        if (result.startsWith("未转移：源库存缺货")) {
          source.stock().remove(item);
        } else {
          end("blocked", result);
        }
        return;
      }
      var receipt = parse(result);
      if (receipt == null || !receipt.has("verified") || !receipt.get("verified").getAsBoolean()) {
        end("pending", result);
        return;
      }
      int actual = receipt.get("actual").getAsInt();
      settle();
      source.stock().compute(item, (id, previous) -> Math.max(0, previous - actual));
      fetched.merge(item, actual, Integer::sum);
      if (actual < count) {
        // A verified partial receipt settles the old write. Discard the stale offer
        // so the next plan uses the actual bag and looks only at other authorized offers.
        source.stock().remove(item);
      }
    });
  }

  private boolean fetchPhysical(Map<String, Integer> needed) {
    for (var entry : observed.entrySet()) {
      for (var need : needed.entrySet()) {
        if (LogisticsRuntime.protectedId(need.getKey())) continue;
        int available = entry.getValue().stock().getOrDefault(need.getKey(), 0);
        if (available == 0) continue;
        fetch(entry.getKey(), entry.getValue(), need.getKey(),
            Math.min(256, Math.min(available, need.getValue())));
        return true;
      }
    }
    return false;
  }

  private void openTable() {
    writeChild("open_container", coordinates(table), () -> {}, result -> {
      if (MenuContext.matches(table)) ownedMenu = table;
      if (mc().player.containerMenu.getClass() != CraftingMenu.class
          || !MenuContext.matches(table) || !MenuContext.synchronizedNow()) {
        end("blocked", "工作台菜单未确认 · " + result);
        return;
      }
      ownedMenu = table;
    });
  }

  private Smelting smelting(Map<String, Integer> held, boolean tableUsable) {
    if (furnace == null || LogisticsRuntime.protectedId(fuel)) return null;
    var fuelId = net.minecraft.resources.Identifier.tryParse(fuel);
    if (fuelId == null || !BuiltInRegistries.ITEM.containsKey(fuelId)) return null;
    var fuelItem = new ItemStack(BuiltInRegistries.ITEM.getValue(fuelId));
    if (!SmeltJob.ordinaryFuel(fuelItem)) return null;
    var station = CookingStation.named("furnace");
    int fuelTicks = SmeltJob.burnTime(fuelItem, station);
    int alreadyInFurnace = ownedFurnaceFuel();
    int freshFuel = Math.min(fuelRemaining,
        Math.max(0, held.getOrDefault(fuel, 0) - goals.getOrDefault(fuel, 0)));
    int fuelAvailable = freshFuel + alreadyInFurnace;
    if (fuelAvailable == 0 || fuelTicks == 0) return null;
    MaterialSupplyPlanner.Plan baseline = null;
    Set<String> intermediateClosure = relevantIntermediates(goals, recipes, tableUsable);
    int checkedIntermediates = 0;
    for (var input : held.entrySet()) {
      if (input.getKey().equals(fuel)) continue;
      int free = input.getValue() - goals.getOrDefault(input.getKey(), 0);
      if (free <= 0) continue;
      try {
        var recipe = station.recipe(input.getKey());
        var output = ClientRecipes.resultOf(recipe, mc().level);
        if (output.isEmpty() || !plain(output)) continue;
        String product = BuiltInRegistries.ITEM.getKey(output.getItem()).toString();
        if (product.equals(fuel) || LogisticsRuntime.protectedId(product)) continue;
        int directMissing = Math.max(0, goals.getOrDefault(product, 0) - held.getOrDefault(product, 0));
        int intermediateMissing = 0;
        if (checkedIntermediates < 32 && intermediateClosure.contains(product)) {
          checkedIntermediates++;
          if (baseline == null) baseline = MaterialSupplyPlanner.plan(goals, held, recipes, tableUsable);
          var maximum = BlueprintSmeltBudget.batch(Integer.MAX_VALUE, free, fuelAvailable,
              recipe.cookingTime(), fuelTicks, output.getCount(), output.getMaxStackSize());
          Map<String, Integer> available = new HashMap<>(held);
          available.merge(fuel, alreadyInFurnace, Integer::sum);
          intermediateMissing = MaterialSupplyPlanner.smeltProductNeeded(goals, available, recipes, tableUsable,
              baseline, input.getKey(), fuel, product, maximum);
        }
        int missing = Math.max(directMissing, intermediateMissing);
        var batch = BlueprintSmeltBudget.batch(missing, free, fuelAvailable, recipe.cookingTime(),
            fuelTicks, output.getCount(), output.getMaxStackSize());
        if (batch.input() > 0) return new Smelting(input.getKey(), product, new BlueprintSmeltBudget.Batch(
            batch.input(), Math.max(0, batch.fuel() - alreadyInFurnace), batch.output()));
      } catch (IllegalArgumentException unavailable) {
        // This held item has no supported recipe.
      }
    }
    return null;
  }

  private static Set<String> relevantIntermediates(
      Map<String, Integer> goals, List<RecipePlanner.Recipe> recipes, boolean tableUsable) {
    if (goals == null || goals.isEmpty() || recipes == null || recipes.isEmpty()) return Set.of();
    var needed = new LinkedHashSet<>(goals.keySet());
    var queue = new ArrayDeque<>(goals.keySet());
    while (!queue.isEmpty() && needed.size() < 256) {
      String target = queue.poll();
      for (var recipe : recipes) {
        if (!tableUsable && recipe.table()) continue;
        if (!target.equals(recipe.output())) continue;
        for (var options : recipe.ingredients()) {
          for (String ing : options) {
            if (needed.add(ing)) queue.add(ing);
          }
        }
      }
    }
    return needed;
  }

  private int ownedFurnaceFuel() {
    if (confirmedFurnaceMenu == null || mc().player.containerMenu != confirmedFurnaceMenu
        || !MenuContext.matches(furnace) || !MenuContext.synchronizedNow()) return 0;
    var stack = confirmedFurnaceMenu.getSlot(1).getItem();
    return !stack.isEmpty() && stack.getCount() <= confirmedRemainingFuel && plain(stack)
        && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(fuel) ? stack.getCount() : 0;
  }

  private void openFurnace(Consumer<FurnaceMenu> continuation) {
    if (!mc().level.hasChunkAt(furnace) || !mc().level.getBlockState(furnace).is(Blocks.FURNACE)) {
      end(pending == null ? "blocked" : "pending", "没有观察到指定原版熔炉");
      return;
    }
    writeChild("open_container", coordinates(furnace), () -> {}, result -> {
      if (MenuContext.matches(furnace)) ownedMenu = furnace;
      if (!(mc().player.containerMenu instanceof FurnaceMenu menu) || !MenuContext.matches(furnace)
          || !MenuContext.synchronizedNow() || !menu.getCarried().isEmpty()) {
        end(pending == null ? "blocked" : "pending", "熔炉菜单未取得同步 · " + result);
        return;
      }
      continuation.accept(menu);
    });
  }

  private void smelt(Smelting smelting) {
    var batch = smelting.batch();
    var operation = detail("smelt_batch");
    operation.add("furnace", coordinates(furnace));
    operation.addProperty("item", smelting.input());
    operation.addProperty("output", smelting.output());
    operation.addProperty("output_count", batch.output());
    operation.addProperty("fuel", fuel);
    operation.addProperty("fuel_count", batch.fuel());
    var ingredients = new ArrayList<>(Collections.nCopies(batch.input(), smelting.input()));
    ingredients.addAll(Collections.nCopies(batch.fuel(), fuel));
    operation.add("picks", Store.GSON.toJsonTree(ingredients));
    for (String ingredient : new HashSet<>(ingredients))
      MaterialTransferOperation.requireSourceClear(dimension, LogisticsRuntime.filter(ingredient));
    MaterialTransferOperation.requireSourceClear(dimension, LogisticsRuntime.filter(smelting.output()));
    var a = new JsonObject();
    a.addProperty("item", smelting.input());
    a.addProperty("count", batch.input());
    var menu = mc().player.containerMenu;
    writes++;
    writeChild("smelt_batch", a, () -> {
      if (mc().player.containerMenu != menu || !MenuContext.matches(furnace))
        throw new IllegalArgumentException("备料熔炉在派发前改变");
      attaching = this;
      smeltAttachment = child -> {
        boolean matches = child.blueprintBatch(smelting.input(), batch.input(), furnace,
            smelting.output(), batch.output(), fuel, batch.fuel(), menu == confirmedFurnaceMenu,
            confirmedRemainingFuel,
            fuelUsed -> {
              var current = bag();
              if (fuelUsed > batch.fuel()
                  || current.getOrDefault(smelting.input(), 0)
                      - goals.getOrDefault(smelting.input(), 0) < batch.input()
                  || current.getOrDefault(fuel, 0) - goals.getOrDefault(fuel, 0) < fuelUsed)
                throw new IllegalArgumentException("熔炼原料、燃料或保留数量在投料前改变");
              operation.add("held_before", Store.GSON.toJsonTree(plainBag()));
              begin(operation);
            }, result -> {
              if (pending == operation && result.has("evidence")
                  && result.get("evidence").isJsonObject()) {
                var ev = result.getAsJsonObject("evidence").deepCopy();
                if (result.has("business_success") && result.get("business_success").isJsonPrimitive()) {
                  ev.addProperty("business_success", result.get("business_success").getAsBoolean());
                }
                pending.add("original_furnace_evidence", ev);
                RecoveryLedger.put(CHECKPOINT, "transfer_started", true, pending, dimension);
              }
            });
        if (!matches) child.finish("失败：备料与真实熔炉配方不一致，未投料");
      };
    }, result -> {
      clearAttachment();
      var receipt = parse(result);
      if (pending == null) {
        end("blocked", result);
        return;
      }
      int fuelAdded = receipt == null ? -1 : Agent.number(receipt, "fuel_to_add", -1);
      if (receipt == null || !receipt.has("business_success")
          || !receipt.get("business_success").getAsBoolean()
          || !fuel.equals(Agent.str(receipt, "fuel_id", ""))
          || fuelAdded < 0 || fuelAdded > batch.fuel()
          || Agent.number(receipt.getAsJsonObject("evidence"), "output_taken_confirmed", 0)
              != batch.output()) {
        end("pending", result);
        return;
      }
      settle();
      fuelRemaining -= fuelAdded;
      smelted += batch.output();
      confirmedFurnaceMenu = menu;
      confirmedRemainingFuel = menu.getSlot(1).getItem().getCount();
    });
  }

  private boolean terminalAvailable() {
    return terminal.kind().equals("ae2") ? AeTerminalBridge.available() : RsTerminalBridge.available();
  }

  private void openTerminal() {
    String namespace = terminal.kind().equals("ae2") ? "ae2" : "refinedstorage";
    var pos = terminal.pos();
    if (!mc().level.hasChunkAt(pos)
        || !BuiltInRegistries.BLOCK.getKey(mc().level.getBlockState(pos).getBlock())
            .getNamespace().equals(namespace)) {
      end("blocked", "指定终端在当前现场不可用或缺少对应模组 " + pos.toShortString());
      return;
    }
    writeChild("open_container", coordinates(pos), () -> {}, result -> {
      if (MenuContext.matches(pos)) ownedMenu = pos;
      if (!MenuContext.matches(pos) || !terminalAvailable() || !MenuContext.synchronizedNow()
          || !mc().player.containerMenu.getCarried().isEmpty()) {
        end("blocked", "指定网络终端未取得可核验的客户端菜单 · " + result);
        return;
      }
      ownedMenu = pos;
    });
  }

  private Map<String, Integer> terminalStock() {
    Map<String, Integer> stock = new TreeMap<>();
    if (terminal.kind().equals("ae2")) {
      for (var entry : AeTerminalBridge.entries()) addTerminalItem(stock, entry.stack(), entry.stored());
    } else {
      for (var entry : RsTerminalBridge.entries()) addTerminalItem(stock, entry.stack(), entry.stored());
    }
    return stock;
  }

  private static void addTerminalItem(Map<String, Integer> stock, ItemStack stack, long amount) {
    if (!stack.isEmpty() && plain(stack) && amount > 0) {
      String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
      if (!LogisticsRuntime.protectedId(id))
        stock.merge(id, (int) Math.min(amount, 4096), Math::max);
    }
  }

  private void fetchTerminal(String item, int count) {
    String fingerprint = LogisticsRuntime.filter(item);
    var operation = new MaterialTransferOperation(
        dimension, fingerprint, terminal.adapter(), terminal.pos(), false);
    var a = new JsonObject();
    a.addProperty("item", fingerprint);
    a.addProperty("count", count);
    if (operation.pending() != null) {
      networkPending = operation.pending().deepCopy();
      end("pending", "指定物料已有终端取料待核实、请核对原操作");
      return;
    }
    writes++;
    var menu = mc().player.containerMenu;
    writeChild(terminal.tool(), a, () -> {
      if (mc().player.containerMenu != menu || !MenuContext.matches(terminal.pos())
          || !terminalAvailable() || !MenuContext.synchronizedNow())
        throw new IllegalArgumentException("指定终端菜单在派发前改变");
    }, result -> {
      if (result != null && result.startsWith("{")) {
        var tr = parse(result);
        if (tr != null && tr.has("source_verified_total")) {
          int verified = tr.get("source_verified_total").getAsInt();
          if (verified > 0) fetched.merge(item, verified, Integer::sum);
          if (tr.has("action_lock_released") && tr.get("action_lock_released").getAsBoolean()) {
            end("partial", result);
            return;
          }
        }
      }
      var record = operation.pending();
      if (record != null) {
        networkPending = record.deepCopy();
        if (operation.canReconcile(record))
          fetched.merge(item, record.get("confirmed_count").getAsInt(), Integer::sum);
        end("pending", result);
        return;
      }
      if (result.startsWith("成功")) fetched.merge(item, count, Integer::sum);
      else end("blocked", result);
    });
  }

  private void openInventory() {
    writeChild("open_inventory", new JsonObject(), () -> {}, result -> {
      if (!result.startsWith("成功")) end("blocked", result);
      else ownsInventory = true;
    });
  }

  private void craft(RecipePlanner.Batch batch, int coalesced) {
    for (String ingredient : new HashSet<>(batch.ingredients()))
      MaterialTransferOperation.requireSourceClear(dimension, LogisticsRuntime.filter(ingredient));
    var operation = detail("craft_batch");
    operation.addProperty("recipe", batch.recipeId());
    operation.add("picks", Store.GSON.toJsonTree(batch.ingredients()));
    var recipe = recipes.stream().filter(value -> value.id().equals(batch.recipeId()))
        .findFirst().orElseThrow();
    MaterialTransferOperation.requireSourceClear(dimension, LogisticsRuntime.filter(recipe.output()));
    operation.addProperty("output", recipe.output());
    operation.addProperty("output_count", recipe.amount());

    var a = new JsonObject();
    a.addProperty("recipe", batch.recipeId());
    if (coalesced > 1) a.addProperty("repeats", coalesced);
    operation.addProperty("batches_requested", coalesced);
    final CraftBatchJob.CraftOutcome[] latestOutcome = new CraftBatchJob.CraftOutcome[1];
    var menu = mc().player.containerMenu;
    Consumer<CraftBatchJob> binding = craft -> {
      if (!craft.hasPinnedPlan(batch.recipeId(), batch.ingredients())) {
        craft.finish("失败：备料合成步与预留的原料变体不一致，拒绝发送");
        return;
      }
      craft.beforeFirstWrite(() -> {
        int actualBatches = Math.max(1, craft.plannedBatches());
        Map<String, Integer> wanted = new TreeMap<>();
        for (String item : batch.ingredients()) wanted.merge(item, actualBatches, Integer::sum);
        if (!gaps(wanted, bag()).isEmpty())
          throw new IllegalArgumentException("备料合成时背包原料或预留已经改变，未发送本批");
        if (mc().player.containerMenu instanceof CraftingMenu
            && (table == null || !MenuContext.matches(table)
                || !mc().level.hasChunkAt(table)
                || !mc().level.getBlockState(table).is(Blocks.CRAFTING_TABLE)))
          throw new IllegalArgumentException("授权工作台发生变化，未发送本批");
        operation.add("held_before", Store.GSON.toJsonTree(plainBag()));
        begin(operation);
      });
    };
    writes++;
    writeChild("craft_batch", a, () -> {
      if (mc().player.containerMenu != menu || mc().gui.screen() == null)
        throw new IllegalArgumentException("合成菜单在派发前改变");
      CraftBatchJob.preferBatch(
          batch.recipeId(),
          batch.ingredients(),
          coalesced,
          outcome -> latestOutcome[0] = outcome);
      attaching = this;
      craftAttachment = binding;
    }, result -> {
      clearAttachment();
      if (pending == null) {
        end("blocked", result);
        return;
      }
      var outcome = latestOutcome[0];
      if (outcome != null && outcome.confirmedBatches() > 0) {
        crafted += outcome.confirmedBatches();
        pending.addProperty("confirmed_batches", outcome.confirmedBatches());
      }
      if (outcome != null ? !outcome.success() : !result.startsWith("成功")) {
        end("pending", result);
        return;
      }
      if (outcome == null) crafted++;
      settle();
    });
  }

  static int countConsecutiveBatches(
      List<RecipePlanner.Batch> batches, RecipePlanner.Batch head, boolean multiBatchEnabled) {
    if (!multiBatchEnabled || batches == null || batches.isEmpty() || head == null) return 1;
    int count = 0;
    for (var b : batches) {
      if (b.recipeId().equals(head.recipeId())
          && b.usesTable() == head.usesTable()
          && b.ingredients().equals(head.ingredients())
          && count < 64) {
        count++;
      } else {
        break;
      }
    }
    return Math.max(1, count);
  }

  private void writeChild(String tool, JsonObject a, Runnable beforeDispatch,
      Consumer<String> continuation) {
    if (Actions.job != this) return;
    Actions.job = null;
    Agent.execute(tool, a, result -> {
      if (!current() || !Agent.enabled) return;
      if (Actions.job != null) {
        clearAttachment();
        done.accept("失败：备料步骤等待期间控制权已转移，重新观察原操作和背包");
        return;
      }
      Actions.job = this;
      continuation.accept(result);
    }, () -> {
      if (!current() || !Agent.enabled || Agent.paused || Cooperation.yielding()
          || Actions.job != null)
        throw new IllegalArgumentException("备料子步骤已失去执行上下文");
      requireCurrentPermission(tool);
      beforeDispatch.run();
    });
  }

  private static void requireCurrentPermission(String tool) {
    var config = Store.config;
    if (config.fullGameControl || !"LIMITED".equals(config.permission)) return;
    boolean container = switch (tool) {
      case "open_container", "fetch", "ae_fetch", "rs_fetch", "smelt_batch" -> true;
      case "craft_batch" -> mc().player.containerMenu instanceof CraftingMenu;
      default -> false;
    };
    if (!config.allowGui || container && !config.allowContainers)
      throw new IllegalArgumentException(
          "[PERMISSION_REQUIRED] 备料子步骤的 GUI 或容器授权已撤销");
  }

  static void attachFetch(Actions.Job job) {
    var parent = attaching;
    if (parent != null && parent.current() && parent.fetchAttachment != null
        && job instanceof ContainerJob transfer && parent.fetchAttachment.test(transfer)) {
      parent.clearAttachment();
    }
  }

  static void attachCraft(Actions.Job job) {
    var parent = attaching;
    if (parent != null && parent.current() && parent.craftAttachment != null
        && job instanceof CraftBatchJob craft) {
      var attachment = parent.craftAttachment;
      parent.clearAttachment();
      attachment.accept(craft);
    }
  }

  static void attachSmelt(Actions.Job job) {
    var parent = attaching;
    if (parent != null && parent.current() && parent.smeltAttachment != null
        && job instanceof SmeltJob smelt) {
      var attachment = parent.smeltAttachment;
      parent.clearAttachment();
      attachment.accept(smelt);
    }
  }

  static void requireSmeltClear(String dimension, BlockPos location, String input) {
    var records = Store.data.checkpoints;
    if (records == null) return;
    var record = records.get(dimension + "|" + CHECKPOINT);
    if (record == null || !record.has("uncertain") || !record.get("uncertain").getAsBoolean()
        || !Agent.str(record, "step", "").equals("smelt_batch")) return;
    if (input.equals(Agent.str(record, "item", ""))
        || location != null && record.has("furnace")
            && location.equals(position(record.getAsJsonObject("furnace"))))
      throw new IllegalArgumentException("旧备料熔炼待核实，不能再投料。原操作 "
          + Agent.str(record, "operation", ""));
  }

  private boolean current() {
    return Agent.epoch == epoch && mc().level == world && scope.equals(Store.scope());
  }

  private void clearAttachment() {
    if (attaching == this) attaching = null;
    fetchAttachment = null;
    craftAttachment = null;
    smeltAttachment = null;
  }

  private void close() {
    closeOwned(result -> {
      if (mc().gui.screen() != null) finishReport("blocked", result);
      else {
        ownedMenu = null;
        ownsInventory = false;
      }
    });
  }

  private void closeOwned(Consumer<String> continuation) {
    var menu = mc().player.containerMenu;
    var screen = mc().gui.screen();
    if (screen == null) {
      continuation.accept("当前界面已退出");
      return;
    }
    writeChild("close_screen", new JsonObject(), () -> {
      if (mc().gui.screen() != screen || mc().player.containerMenu != menu
          || !menu.getCarried().isEmpty())
        throw new IllegalArgumentException("待退出的备料界面或鼠标内容已改变");
    }, continuation);
  }

  private static JsonObject parse(String result) {
    try {
      return JsonParser.parseString(result).getAsJsonObject();
    } catch (RuntimeException invalid) {
      return null;
    }
  }

  private void reconcile() {
    if (pending == null) {
      end("blocked", "没有待核实的备料操作");
      return;
    }
    if (!Agent.str(args, "reconcile", "").equals(Agent.str(pending, "operation", ""))
        || !name.equals(Agent.str(pending, "blueprint", ""))
        || !blueprint.sha256().equals(Agent.str(pending, "blueprint_sha256", ""))
        || !anchor.equals(position(pending.getAsJsonObject("anchor")))) {
      end("pending", "前一笔物料写入未结清。请用原图纸、原锚点及 pending.operation 发起核验");
      return;
    }
    if (Agent.str(pending, "step", "").equals("smelt_batch")) {
      var original = pending.getAsJsonObject("original_furnace_evidence");
      int expected = pending.get("output_count").getAsInt();
      if (MaterialTransferProof.originalSmeltTake(original, expected)) {
        pending.addProperty("confirmed_output", expected);
        settle();
        smelted = expected;
        end("reconciled", "原熔炼的服务器回执已确认取出；下次备料先重查现场");
        return;
      }
    }
    end("pending", "原菜单的确认证据不足。同一坐标和当前库存不足以认领原操作，"
        + "请在工作台恢复记录核实这笔原操作；当前不计入产量或来源");
  }

  private JsonObject detail(String step) {
    var operation = new JsonObject();
    operation.addProperty("operation", UUID.randomUUID().toString());
    operation.addProperty("step", step);
    operation.addProperty("blueprint", name);
    operation.addProperty("blueprint_sha256", blueprint.sha256());
    operation.add("anchor", coordinates(anchor));
    return operation;
  }

  private void begin(JsonObject operation) {
    if (!current() || !Agent.enabled || Agent.paused || Cooperation.yielding()
        || !Companion.inputFocusPermitted())
      throw new IllegalArgumentException("备料首次写入时执行上下文已失效");
    requireCurrentPermission(operation.get("step").getAsString());
    RecoveryLedger.putBeforeWrite(CHECKPOINT, "transfer_started", operation, dimension);
    pending = operation;
  }

  private void settle() {
    RecoveryLedger.put(CHECKPOINT, "transfer_confirmed", false, pending, dimension);
    pending = null;
  }

  private void end(String status, String explanation) {
    boolean owns = (ownsInventory && mc().gui.screen() instanceof
        net.minecraft.client.gui.screens.inventory.InventoryScreen)
        || ownedMenu != null && MenuContext.matches(ownedMenu);
    if (!status.equals("pending") && owns && mc().gui.screen() != null
        && mc().player.containerMenu.getCarried().isEmpty()) {
      ownsInventory = false;
      ownedMenu = null;
      closeOwned(result -> finishReport(
          mc().gui.screen() == null ? status : "blocked",
          mc().gui.screen() == null ? explanation : explanation + "；界面未关闭：" + result));
      return;
    }
    finishReport(status, explanation);
  }

  private void finishReport(String status, String explanation) {
    var result = new JsonObject();
    result.addProperty("status", status);
    result.addProperty("business_success", status.equals("prepared") || status.equals("reconciled"));
    result.addProperty("summary", explanation);
    result.addProperty("blueprint_sha256", blueprint.sha256());
    result.addProperty("scope", "remaining_materials_only");
    result.addProperty("water_sources_to_supply", goals.getOrDefault("minecraft:water_bucket", 0));
    result.add("required", Store.GSON.toJsonTree(goals));
    result.add("held_gap", Store.GSON.toJsonTree(gaps(goals, bag())));
    result.add("unresolved_plan", Store.GSON.toJsonTree(unresolvedPlan));
    result.add("source_confirmed", Store.GSON.toJsonTree(fetched));
    result.addProperty("craft_batches_confirmed", crafted);
    result.addProperty("smelt_output_confirmed", smelted);
    if (furnace != null) result.addProperty("fuel_budget_remaining", fuelRemaining);
    result.addProperty("authorized_sources_observed", observed.size());
    if (pending != null) result.add("pending", pending.deepCopy());
    if (networkPending != null) result.add("network_pending", networkPending.deepCopy());
    finish(result.toString());
  }

  private static Map<String, Integer> gaps(Map<String, Integer> goal, Map<String, Integer> stock) {
    Map<String, Integer> out = new TreeMap<>();
    goal.forEach((item, count) -> {
      int missing = MaterialTransferProof.heldGap(count, stock.getOrDefault(item, 0));
      if (missing > 0) out.put(item, missing);
    });
    return out;
  }

  private static Map<String, Integer> bag() {
    var out = plainBag();
    out.replaceAll(LogisticsRuntime::usable);
    return out;
  }

  private static Map<String, Integer> usableQuote(Source source) {
    var stock = new HashMap<>(source.stock());
    stock.keySet().removeIf(LogisticsRuntime::protectedId);
    return stock;
  }

  private static RecipePlanner.Recipe excludeProtectedIngredients(RecipePlanner.Recipe recipe) {
    var ingredients = recipe.ingredients().stream().map(options -> {
      Set<String> allowed = new TreeSet<>(options);
      allowed.removeIf(LogisticsRuntime::protectedId);
      return allowed;
    }).toList();
    return new RecipePlanner.Recipe(
        recipe.id(), recipe.output(), recipe.amount(), ingredients, recipe.table());
  }

  private static Map<String, Integer> plainBag() {
    Map<String, Integer> out = new TreeMap<>();
    for (int i = 0; i < 36; i++) addPlain(out, mc().player.getInventory().getItem(i));
    return out;
  }

  private static void addPlain(Map<String, Integer> out, ItemStack stack) {
    if (!stack.isEmpty() && plain(stack))
      out.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), stack.getCount(), Integer::sum);
  }

  private static boolean plain(ItemStack stack) {
    return !NeoItemCompat.hasTag(stack);
  }
}
