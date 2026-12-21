package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mibao.companion.neo.identity.ItemIdentity;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.world.inventory.BrewingStandMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.Potions;

/** Bounded two-stage vanilla brewing. Each menu write waits for authoritative sync. */
final class BrewJob extends Actions.Job {
  private record Click(int slot, int button, ContainerInput type) {}
  private record BrewStage(Holder<Potion> before, Item ingredient, Holder<Potion> after) {}

  private record Recipe(String name, Holder<Potion> result, List<BrewStage> stages) {}

  record OutputGroup(int count, boolean identityVerified, String itemFingerprint) {}

  record OutputSummary(List<OutputGroup> groups) {
    static final OutputSummary EMPTY = new OutputSummary(List.of());

    boolean heterogeneousOutputs() {
      return groups.size() > 1;
    }

    Optional<String> singleVerifiedFingerprint() {
      if (groups.size() != 1) return Optional.empty();
      OutputGroup only = groups.get(0);
      if (!only.identityVerified()
          || only.itemFingerprint() == null
          || only.itemFingerprint().isEmpty()) {
        return Optional.empty();
      }
      return Optional.of(only.itemFingerprint());
    }

    void applyTo(JsonObject out) {
      if (groups.isEmpty()) return;
      JsonArray arr = new JsonArray();
      for (OutputGroup group : groups) {
        JsonObject g = new JsonObject();
        g.addProperty("count", group.count());
        g.addProperty("identity_verified", group.identityVerified());
        if (group.identityVerified() && group.itemFingerprint() != null) {
          g.addProperty("item_fingerprint", group.itemFingerprint());
        }
        arr.add(g);
      }
      out.add("output_groups", arr);
      if (heterogeneousOutputs()) {
        out.addProperty("heterogeneous_outputs", true);
      }
      singleVerifiedFingerprint().ifPresent(fp -> out.addProperty("item_fingerprint", fp));
    }
  }

  private static final class GroupAccumulator {
    final ItemStack sample;
    final String strictKey;
    final String fingerprint;
    final boolean identityVerified;
    int count;

    GroupAccumulator(
        ItemStack sample, String strictKey, String fingerprint, boolean identityVerified, int count) {
      this.sample = sample;
      this.strictKey = strictKey;
      this.fingerprint = fingerprint;
      this.identityVerified = identityVerified;
      this.count = count;
    }
  }

  private final Recipe recipe;
  private final int count;
  private final JsonObject location;
  private final boolean waterSourceGiven;
  private final int waterX, waterY, waterZ;
  private boolean prefillChecked, prefillRunning;
  private int fillRemaining;
  private final ArrayDeque<Click> clicks = new ArrayDeque<>();
  private BrewingStandMenu menu;
  private Object screen;
  private long revision;
  private long activeElapsedMs;
  private long activeNoProgressMs;
  private long lastTickWallMs;
  private int lastBrewTicks = -1;
  private List<ItemStack> expected;
  private ItemStack expectedCursor;
  private boolean opening, prepared, fuelNeeded;
  private int stage, wait, received, beforeOutput;
  private boolean ingredientQueued;
  private ItemStack[] beforeSlots = new ItemStack[0];
  private OutputSummary outputSummary = OutputSummary.EMPTY;

  BrewJob(JsonObject args, Consumer<String> done) {
    super(done);
    var plan = BrewRecipePlan.of(Agent.str(args, "recipe", "fire_resistance"));
    recipe =
        new Recipe(
            plan.name(),
            resolvePotion(plan.result()),
            plan.stages().stream()
                .map(
                    stage ->
                        new BrewStage(
                            resolvePotion(stage.before()),
                            resolveItem(stage.ingredient()),
                            resolvePotion(stage.after())))
                .toList());
    count = SkillCatalog.bounded(args, "count", 3, 1, 3);
    location = new JsonObject();
    if (args.has("place")) location.add("place", args.get("place").deepCopy());
    else if (args.has("x") || args.has("y") || args.has("z")) {
      for (String key : List.of("x", "y", "z")) {
        if (!args.has(key)) throw new IllegalArgumentException("[INVALID_ARGUMENT] 需要完整酿造台坐标");
        location.add(key, args.get(key).deepCopy());
      }
    }
    String sourceText = Agent.str(args, "water_source", "").trim();
    waterSourceGiven = !sourceText.isEmpty();
    int parsedX = 0, parsedY = 0, parsedZ = 0;
    if (waterSourceGiven) {
      var match =
          java.util.regex.Pattern.compile("^\\s*(-?\\d+)\\s*[, ]\\s*(-?\\d+)\\s*[, ]\\s*(-?\\d+)\\s*$")
              .matcher(sourceText);
      if (!match.matches()) {
        throw new IllegalArgumentException("[INVALID_ARGUMENT] water_source 需为 x,y,z 坐标");
      }
      parsedX = Integer.parseInt(match.group(1));
      parsedY = Integer.parseInt(match.group(2));
      parsedZ = Integer.parseInt(match.group(3));
    }
    waterX = parsedX;
    waterY = parsedY;
    waterZ = parsedZ;
  }

  private static boolean waterBottle(ItemStack stack) {
    return stack.is(Items.POTION)
        && NeoItemCompat.potionContents(stack).customEffects().isEmpty()
        && NeoItemCompat.hasPotion(stack, Potions.WATER);
  }

  private static int countWaterBottles(Minecraft mc) {
    int n = 0;
    for (var stack : mc.player.getInventory().getNonEquipmentItems()) if (waterBottle(stack)) n += stack.getCount();
    return n;
  }

  private static int countEmptyBottles(Minecraft mc) {
    int n = 0;
    for (var stack : mc.player.getInventory().getNonEquipmentItems()) if (stack.is(Items.GLASS_BOTTLE)) n += stack.getCount();
    return n;
  }

  private static int countEmptyBottleStacks(Minecraft mc) {
    int s = 0;
    for (var stack : mc.player.getInventory().getNonEquipmentItems()) if (stack.is(Items.GLASS_BOTTLE)) s++;
    return s;
  }

  private static int countFreeMainSlots(Minecraft mc) {
    int free = 0;
    for (var stack : mc.player.getInventory().getNonEquipmentItems()) if (stack.isEmpty()) free++;
    return free;
  }

  private static boolean isWaterSource(Minecraft mc, int x, int y, int z) {
    if (mc.level == null) return false;
    var pos = new BlockPos(x, y, z);
    if (!mc.level.hasChunkAt(pos)) return false;
    var state = mc.level.getBlockState(pos);
    if (state.is(Blocks.WATER_CAULDRON)) return true;
    return state.is(Blocks.WATER) && state.getFluidState().is(FluidTags.WATER) && state.getFluidState().isSource();
  }

  private static boolean isWaterCauldron(Minecraft mc, int x, int y, int z) {
    var pos = new BlockPos(x, y, z);
    return mc.level != null
        && mc.level.hasChunkAt(pos)
        && mc.level.getBlockState(pos).is(Blocks.WATER_CAULDRON);
  }

  static int waterCauldronLevel(Minecraft mc, int x, int y, int z) {
    var pos = new BlockPos(x, y, z);
    if (mc.level == null || !mc.level.hasChunkAt(pos)) return 0;
    var state = mc.level.getBlockState(pos);
    return state.is(Blocks.WATER_CAULDRON)
        ? state.getValue(net.minecraft.world.level.block.LayeredCauldronBlock.LEVEL)
        : 0;
  }

  /**
   * Optional preflight when the caller supplies water_source: count existing bottles, fill only the
   * missing amount from that explicitly loaded source, and verify bottle and cauldron changes.
   */
  private boolean prepareWater(Minecraft mc) {
    if (!waterSourceGiven) return true;
    if (!prefillChecked) {
      prefillChecked = true;
      boolean validSource = isWaterSource(mc, waterX, waterY, waterZ);
      int sourceCapacity =
          !validSource
              ? 0
              : isWaterCauldron(mc, waterX, waterY, waterZ)
                  ? waterCauldronLevel(mc, waterX, waterY, waterZ)
                  : Integer.MAX_VALUE;
      var decision =
          BottleFillPolicy.plan(
              count,
              countWaterBottles(mc),
              countEmptyBottles(mc),
              countEmptyBottleStacks(mc),
              countFreeMainSlots(mc),
              true,
              validSource,
              true,
              sourceCapacity);
      if (!decision.ready()) {
        finishResult(decision.code(), decision.detail());
        return false;
      }
      fillRemaining = decision.fillCount();
      prefillRunning = decision.needsFill();
    }
    if (!prefillRunning) return true;
    if (mc.gui.screen() != null) {
      finishResult("SCREEN_BLOCKING", "自动装瓶前请关闭当前界面");
      return false;
    }
    if (!isWaterSource(mc, waterX, waterY, waterZ)) {
      finishResult("WATER_SOURCE_EMPTY", "指定水源已不可用，停止装瓶且不重复取瓶");
      return false;
    }
    int beforeWater = countWaterBottles(mc);
    int beforeEmpty = countEmptyBottles(mc);
    BlockPos sourcePos = new BlockPos(waterX, waterY, waterZ);
    boolean cauldron =
        mc.level != null
            && mc.level.hasChunkAt(sourcePos)
            && mc.level.getBlockState(sourcePos).is(Blocks.WATER_CAULDRON);
    int beforeLevel = cauldron ? waterCauldronLevel(mc, waterX, waterY, waterZ) : -1;
    var useArgs = new JsonObject();
    useArgs.addProperty("item", "minecraft:glass_bottle");
    useArgs.addProperty("x", waterX);
    useArgs.addProperty("y", waterY);
    useArgs.addProperty("z", waterZ);
    useArgs.addProperty("face", "any");
    useArgs.addProperty("max_radius", 3);
    child(
        "use_item_on_block",
        useArgs,
        r -> {
          if (Rules.actionFailed(r)) {
            finishResult("WATER_FILL_FAILED", r);
            return;
          }
          int afterWater = countWaterBottles(mc);
          int afterEmpty = countEmptyBottles(mc);
          if (afterWater != beforeWater + 1 || afterEmpty != beforeEmpty - 1) {
            finishResult(
                "WATER_FILL_UNCONFIRMED",
                "装瓶后水瓶/空瓶数量未按预期变化；停止且不重复取瓶");
            return;
          }
          if (cauldron) {
            int afterLevel = waterCauldronLevel(mc, waterX, waterY, waterZ);
            if (beforeLevel <= 0 || afterLevel != beforeLevel - 1) {
              finishResult(
                  "WATER_LEVEL_UNCONFIRMED",
                  "装瓶后炼药锅水位未按 1 格下降；保留现场且不继续取瓶");
              return;
            }
          } else if (!isWaterSource(mc, waterX, waterY, waterZ)) {
            finishResult("WATER_SOURCE_CHANGED", "装瓶后水源方块状态改变；保留现场且不继续取瓶");
            return;
          }
          fillRemaining--;
          if (fillRemaining <= 0) prefillRunning = false;
        });
    return false;
  }

  static String bottleKey(String kind) {
    String id = "water".equals(kind) ? "minecraft:water" : BrewRecipePlan.of(kind).result();
    var registries = NeoItemCompat.liveRegistryAccess();
    if (registries.isEmpty()) {
      return "minecraft:potion#offline:" + id;
    }
    var stack = new ItemStack(Items.POTION);
    stack.set(net.minecraft.core.component.DataComponents.POTION_CONTENTS, new net.minecraft.world.item.alchemy.PotionContents(resolvePotion(id)));
    String key = WorldSense.fingerprint(stack, registries.get());
    if (!key.startsWith("minecraft:potion#sha256:"))
      throw new IllegalArgumentException("[IDENTITY_UNAVAILABLE] 无法校验药水指纹");
    return key;
  }

  private static Holder<Potion> resolvePotion(String id) {
    return switch (id) {
      case "minecraft:water" -> Potions.WATER;
      case "minecraft:awkward" -> Potions.AWKWARD;
      case "minecraft:fire_resistance" -> Potions.FIRE_RESISTANCE;
      case "minecraft:healing" -> Potions.HEALING;
      case "minecraft:strong_healing" -> Potions.STRONG_HEALING;
      case "minecraft:regeneration" -> Potions.REGENERATION;
      case "minecraft:strong_regeneration" -> Potions.STRONG_REGENERATION;
      default -> throw new IllegalArgumentException("[INVALID_ARGUMENT] 未支持药水 " + id);
    };
  }

  private static Item resolveItem(String id) {
    return switch (id) {
      case "minecraft:nether_wart" -> Items.NETHER_WART;
      case "minecraft:magma_cream" -> Items.MAGMA_CREAM;
      case "minecraft:glistering_melon_slice" -> Items.GLISTERING_MELON_SLICE;
      case "minecraft:ghast_tear" -> Items.GHAST_TEAR;
      case "minecraft:glowstone_dust" -> Items.GLOWSTONE_DUST;
      default -> throw new IllegalArgumentException("[INVALID_ARGUMENT] 未支持配料 " + id);
    };
  }

  @Override void tick() {
    var mc = Minecraft.getInstance();
    Actions.status = "酿造 · " + recipe.name() + " · " + received + "/" + count;
    long now = System.currentTimeMillis();
    if (lastTickWallMs > 0 && now > lastTickWallMs) {
      long delta = Math.min(250L, now - lastTickWallMs);
      activeElapsedMs += delta;
      activeNoProgressMs += delta;
    }
    lastTickWallMs = now;
    if (activeElapsedMs > 300_000L) {
      finishResult("TIME_BUDGET", "多阶段酿造超过总活跃时限，保留酿造台与背包现场");
      return;
    }
    if (activeNoProgressMs > 75_000L) {
      finishResult("NO_PROGRESS", "酿造进度长期无权威变化，保留现场且不重复投料");
      return;
    }
    if (menu == null && !prepareWater(mc)) return;
    if (menu == null) {
      if (mc.player.containerMenu instanceof BrewingStandMenu stand && mc.gui.screen() != null) {
        if (location.size() > 0 && !MenuContext.matches(Actions.target(location))) {
          finishResult("SCREEN_BLOCKING", "当前菜单来源与指定酿造台不一致或无法核实");
          return;
        }
        menu = stand;
        screen = mc.gui.screen();
        refresh();
      } else if (location.size() > 0 && mc.gui.screen() == null && !opening) {
        opening = true;
        var target = Actions.target(location);
        if (!mc.level.hasChunkAt(target)
            || !mc.level.getBlockState(target).is(net.minecraft.world.level.block.Blocks.BREWING_STAND)) {
          finishResult("WRONG_STATION", "目标不是已加载的原版酿造台");
          return;
        }
        child("open_container", location, r -> {
          if (Rules.actionFailed(r)) finishResult("WRONG_STATION", r);
        });
      } else finishResult(mc.gui.screen() == null ? "NO_STATION" : "SCREEN_BLOCKING",
          "请打开原版酿造台或指定已加载的酿造台位置");
      return;
    }
    if (mc.player.containerMenu != menu || mc.gui.screen() != screen) {
      finishResult("STALE_VIEW", "酿造界面已经改变");
      return;
    }
    if (MenuContext.revision() <= revision || !MenuContext.synchronizedNow()) {
      if (++wait > 160) finishResult("MENU_NOT_SYNCED", "酿造菜单未取得服务器同步");
      return;
    }
    if (expected != null) {
      if (!ItemStack.matches(expectedCursor, menu.getCarried())
          || !matchesExpected()) {
        finishResult("MENU_NOT_SYNCED", "服务器背包与计划点击不一致，请核对当前酿造台");
        return;
      }
      expected = null;
    }
    if (menu.getBrewingTicks() != lastBrewTicks) {
      lastBrewTicks = menu.getBrewingTicks();
      activeNoProgressMs = 0L;
    }
    if (!clicks.isEmpty()) {
      click(clicks.removeFirst());
      return;
    }
    if (!prepared) {
      if (!menu.getCarried().isEmpty()
          || (menu.getSlot(4).hasItem() && !menu.getSlot(4).getItem().is(Items.BLAZE_POWDER))) {
        finishResult("BREW_STAND_OCCUPIED", "酿造台鼠标非空或燃料槽存在非烈焰粉物品");
        return;
      }
      boolean slots0to2Empty = menu.slots.subList(0, 3).stream().noneMatch(s -> s.hasItem());
      if (slots0to2Empty && !menu.getSlot(3).hasItem() && menu.getBrewingTicks() <= 0) {
        fuelNeeded = menu.getFuel() < recipe.stages().size();
        var water = menu.slots.subList(5, menu.slots.size()).stream()
            .filter(
                s ->
                    s.mayPickup(mc.player)
                        && potion(s.getItem(), Potions.WATER)
                        && !LogisticsRuntime.protectedItem(s.getItem()))
            .limit(count).toList();
        java.util.Map<Item, Integer> needed = new java.util.LinkedHashMap<>();
        for (var brewStage : recipe.stages()) {
          needed.merge(brewStage.ingredient(), 1, Integer::sum);
        }
        if (fuelNeeded) needed.merge(Items.BLAZE_POWDER, 1, Integer::sum);
        boolean missing = water.size() < count;
        for (var need : needed.entrySet()) {
          if (ingredientCount(need.getKey()) < need.getValue()) missing = true;
        }
        if (missing) {
          finishResult(
              "MISSING_MATERIAL",
              "需要 " + count + " 个水瓶、按阶段的下界疣与配方材料，及不足时的烈焰粉");
          return;
        }
        for (int i = 0; i < count; i++) {
          clicks.add(new Click(water.get(i).index, 0, ContainerInput.PICKUP));
          clicks.add(new Click(i, 0, ContainerInput.PICKUP));
        }
        prepared = true;
        activeNoProgressMs = 0L;
        return;
      }
      boolean extraBottleSlotsEmpty = true;
      for (int i = count; i < 3; i++) {
        if (menu.getSlot(i).hasItem()) extraBottleSlotsEmpty = false;
      }
      if (extraBottleSlotsEmpty && !menu.getSlot(3).hasItem() && menu.getBrewingTicks() <= 0
          && menu.slots.subList(0, count).stream().allMatch(s -> potion(s.getItem(), recipe.result()))) {
        prepared = true;
        stage = 1 + recipe.stages().size();
        activeNoProgressMs = 0L;
        return;
      }
      int resumeStageIdx = -1;
      if (extraBottleSlotsEmpty) {
        for (int idx = 0; idx < recipe.stages().size(); idx++) {
          var bs = recipe.stages().get(idx);
          boolean matchBottles =
              menu.slots.subList(0, count).stream().allMatch(s -> potion(s.getItem(), bs.before()));
          boolean ingOk =
              !menu.getSlot(3).hasItem() || menu.getSlot(3).getItem().is(bs.ingredient());
          if (matchBottles && ingOk) {
            resumeStageIdx = idx;
            break;
          }
        }
      }
      if (resumeStageIdx < 0) {
        finishResult("BREW_STAND_OCCUPIED", "酿造台当前状态与目标半成品不匹配，需要清理或人工核对");
        return;
      }
      int remStages = recipe.stages().size() - resumeStageIdx;
      fuelNeeded = menu.getFuel() < remStages;
      boolean queuedNow = menu.getSlot(3).hasItem();
      java.util.Map<Item, Integer> needed = new java.util.LinkedHashMap<>();
      for (int idx = resumeStageIdx + (queuedNow ? 1 : 0); idx < recipe.stages().size(); idx++) {
        needed.merge(recipe.stages().get(idx).ingredient(), 1, Integer::sum);
      }
      if (fuelNeeded) needed.merge(Items.BLAZE_POWDER, 1, Integer::sum);
      for (var need : needed.entrySet()) {
        if (ingredientCount(need.getKey()) < need.getValue()) {
          finishResult("MISSING_MATERIAL", "半锅续作缺少剩余阶段材料或烈焰粉");
          return;
        }
      }
      if (fuelNeeded) {
        enqueueOne(source(Items.BLAZE_POWDER), 4);
      }
      prepared = true;
      stage = 1 + resumeStageIdx;
      ingredientQueued = queuedNow;
      activeNoProgressMs = 0L;
      return;
    }
    if (stage == 0) {
      if (fuelNeeded && menu.getFuel() < recipe.stages().size()) enqueueOne(source(Items.BLAZE_POWDER), 4);
      stage = 1;
      activeNoProgressMs = 0L;
      return;
    }
    int ingredientStage = stage - 1;
    if (ingredientStage < recipe.stages().size()) {
      var expected = recipe.stages().get(ingredientStage);
      if (!ingredientQueued) {
        if (!readyPotions(expected.before())) return;
        int source = source(expected.ingredient());
        if (source < 0) {
          finishResult("MISSING_MATERIAL", "阶段 " + (ingredientStage + 1) + " 缺少材料");
          return;
        }
        enqueueOne(source, 3);
        ingredientQueued = true;
        activeNoProgressMs = 0L;
        return;
      }
      if (!readyPotions(expected.after())) return;
      stage++;
      ingredientQueued = false;
      activeNoProgressMs = 0L;
      return;
    }
    if (stage == 1 + recipe.stages().size()) {
      beforeOutput = inventoryPotions(recipe.result());
      beforeSlots = new ItemStack[menu.slots.size()];
      for (int i = 0; i < beforeSlots.length; i++) {
        beforeSlots[i] = i >= 5 ? menu.getSlot(i).getItem().copy() : ItemStack.EMPTY;
      }
      outputSummary = OutputSummary.EMPTY;
      for (int i = 0; i < count; i++) {
        clicks.add(new Click(i, 0, ContainerInput.QUICK_MOVE));
      }
      stage++;
      activeNoProgressMs = 0L;
      return;
    }
    received = Math.max(0, inventoryPotions(recipe.result()) - beforeOutput);
    ItemStack[] afterSlots = new ItemStack[menu.slots.size()];
    for (int i = 0; i < afterSlots.length; i++) {
      afterSlots[i] = i >= 5 ? menu.getSlot(i).getItem() : ItemStack.EMPTY;
    }
    outputSummary =
        summarizeAddedOutputs(
            beforeSlots,
            afterSlots,
            5,
            NeoItemCompat.liveRegistryAccess().orElse(null),
            st -> potion(st, recipe.result()));
    if (received != count || menu.slots.subList(0, count).stream().anyMatch(s -> s.hasItem())) {
      finishResult("NO_CAPACITY", "取出数量不齐，请核对酿造台与背包空间");
      return;
    }
    if (InventorySession.canClose()) mc.player.closeContainer();
    finishResult("NONE", "实际药水已入包");
  }

  private void enqueueOne(int source, int target) {
    if (source < 0 || menu.getSlot(target).hasItem() || !menu.getCarried().isEmpty()) {
      finishResult("MISSING_MATERIAL", "材料、目标槽或鼠标状态已改变");
      return;
    }
    clicks.add(new Click(source, 0, ContainerInput.PICKUP));
    clicks.add(new Click(target, 1, ContainerInput.PICKUP));
    if (menu.getSlot(source).getItem().getCount() > 1)
      clicks.add(new Click(source, 0, ContainerInput.PICKUP));
  }

  private boolean readyPotions(Holder<Potion> result) {
    return !menu.getSlot(3).hasItem() && menu.slots.subList(0, count).stream()
        .allMatch(s -> potion(s.getItem(), result));
  }

  private void click(Click click) {
    activeNoProgressMs = 0L;
    Actions.click(click.slot(), click.button(), click.type());
    // Fuel consumption may be synchronized along with the first fuel insertion.
    expected = menu.slots.stream().map(s -> s.getItem().copy()).toList();
    expectedCursor = menu.getCarried().copy();
    GuiContext.invalidate();
    refresh();
  }

  private boolean matchesExpected() {
    for (int i = 0; i < expected.size(); i++) {
      var actual = menu.getSlot(i).getItem();
      var wanted = expected.get(i);
      if (i == 4 && wanted.is(Items.BLAZE_POWDER) && actual.isEmpty() && menu.getFuel() > 0)
        continue;
      if (!ItemStack.matches(actual, wanted)) return false;
    }
    return true;
  }

  private int ingredientCount(Item item) {
    var mc = Minecraft.getInstance();
    int total = 0;
    for (int i = 5; i < menu.slots.size(); i++) {
      var slot = menu.getSlot(i);
      var stack = slot.getItem();
      if (slot.mayPickup(mc.player)
          && !LogisticsRuntime.protectedItem(stack)
          && stack.is(item)
          && !NeoItemCompat.hasTag(stack)) {
        total += stack.getCount();
      }
    }
    return total;
  }

  private int source(Item item) {
    var mc = Minecraft.getInstance();
    for (int i = 5; i < menu.slots.size(); i++) {
      var slot = menu.getSlot(i);
      var stack = slot.getItem();
      if (slot.mayPickup(mc.player)
          && !LogisticsRuntime.protectedItem(stack)
          && stack.is(item)
          && !NeoItemCompat.hasTag(stack)) {
        return i;
      }
    }
    return -1;
  }

  private int inventoryPotions(Holder<Potion> result) {
    return menu.slots.subList(5, menu.slots.size()).stream().map(s -> s.getItem())
        .filter(s -> potion(s, result)).mapToInt(ItemStack::getCount).sum();
  }

  private static boolean potion(ItemStack stack, Holder<Potion> potion) {
    return stack.is(Items.POTION)
        && NeoItemCompat.potionContents(stack).customEffects().isEmpty()
        && NeoItemCompat.hasPotion(stack, potion);
  }

  private void refresh() {
    revision = MenuContext.revision();
    wait = 0;
    MenuRefresh.request();
  }

  private void finishResult(String code, String detail) {
    var out = new JsonObject();
    out.addProperty("status", code.equals("NONE") ? "verified" : "partial");
    out.addProperty("business_success", code.equals("NONE"));
    out.addProperty("reason_code", code);
    out.addProperty("detail", detail);
    out.addProperty("recipe", recipe.name());
    out.addProperty("received", received);
    if (code.equals("STALE_VIEW") || code.equals("SCREEN_BLOCKING")) {
      var screenNow = Minecraft.getInstance().gui.screen();
      out.addProperty("screen", screenNow == null ? "world" : screenNow.getClass().getName());
      out.addProperty("suggested_tool", "inspect_gui");
    }
    if (received > 0) {
      outputSummary.applyTo(out);
    }
    finish(out.toString());
  }

  /** Pure helper: groups newly added inventory stacks by exact component identity. */
  static OutputSummary summarizeAddedOutputs(
      ItemStack[] beforeSlots,
      ItemStack[] afterSlots,
      int startSlot,
      HolderLookup.Provider registries) {
    return summarizeAddedOutputs(beforeSlots, afterSlots, startSlot, registries, st -> true);
  }

  static OutputSummary summarizeAddedOutputs(
      ItemStack[] beforeSlots,
      ItemStack[] afterSlots,
      int startSlot,
      HolderLookup.Provider registries,
      Predicate<ItemStack> filter) {
    if (afterSlots == null || afterSlots.length == 0) return OutputSummary.EMPTY;
    int start = Math.max(0, startSlot);
    List<GroupAccumulator> groups = new ArrayList<>();
    for (int i = start; i < afterSlots.length; i++) {
      ItemStack after = afterSlots[i];
      if (after == null || after.isEmpty() || (filter != null && !filter.test(after))) continue;
      ItemStack before =
          beforeSlots != null && i < beforeSlots.length && beforeSlots[i] != null
              ? beforeSlots[i]
              : ItemStack.EMPTY;
      int added;
      if (before.isEmpty()) {
        added = after.getCount();
      } else if (ItemStack.isSameItemSameComponents(before, after)) {
        added = Math.max(0, after.getCount() - before.getCount());
      } else {
        added = after.getCount();
      }
      if (added <= 0) continue;

      Optional<ItemIdentity.Key> strict =
          registries != null ? ItemIdentity.strict(after, registries) : Optional.empty();
      boolean verified = strict.isPresent();
      String strictKey = strict.map(ItemIdentity.Key::fingerprint).orElse(null);
      String fp = verified ? WorldSense.fingerprint(after, registries) : null;

      GroupAccumulator match = null;
      for (GroupAccumulator g : groups) {
        if (verified) {
          if (g.identityVerified
              && Objects.equals(g.strictKey, strictKey)
              && ItemStack.isSameItemSameComponents(g.sample, after)) {
            match = g;
            break;
          }
        } else if (!g.identityVerified && ItemStack.isSameItemSameComponents(g.sample, after)) {
          match = g;
          break;
        }
      }
      if (match != null) {
        match.count += added;
      } else {
        groups.add(new GroupAccumulator(after.copyWithCount(1), strictKey, fp, verified, added));
      }
    }
    if (groups.isEmpty()) return OutputSummary.EMPTY;
    List<OutputGroup> out = new ArrayList<>(groups.size());
    for (GroupAccumulator g : groups) {
      out.add(new OutputGroup(g.count, g.identityVerified, g.fingerprint));
    }
    return new OutputSummary(List.copyOf(out));
  }
}
