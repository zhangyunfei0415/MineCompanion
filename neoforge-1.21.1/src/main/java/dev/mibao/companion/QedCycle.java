package dev.mibao.companion;

import static dev.mibao.companion.QedStationContract.*;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.Recipe;

/** Single ordered transaction. The parent persists intent before tick() may send any click. */
final class QedCycle {
  private final BlockPos station;
  private final AbstractContainerMenu menu;
  private final Report layout;
  private final List<String> keys;
  private final JsonObject spec;
  private final int before;
  private final long started = System.nanoTime();
  private int loaded, phase, source, sourceCount, syncWait;
  private long revision = -1;
  private ItemStack expected = ItemStack.EMPTY;
  private final List<ItemStack> placed = new ArrayList<>();

  static boolean log(String id) {
    var key = net.minecraft.resources.ResourceLocation.tryParse(id);
    return key != null && BuiltInRegistries.ITEM.containsKey(key)
        && new ItemStack(BuiltInRegistries.ITEM.get(key)).is(ItemTags.LOGS);
  }

  @SuppressWarnings("unchecked")
  private static Recipe<CraftingInput> recipe() {
    var holder = Minecraft.getInstance().level.getRecipeManager()
        .byKey(NeoItemCompat.rl("excessive_utilities:qed/magnum_torch")).orElse(null);
    if (holder == null || !holder.value().getClass().getName()
        .equals("dev.aaronhowser.mods.excessive_utilities.recipe.machine.QedRecipe"))
      throw new IllegalStateException("[STATION_UNSUPPORTED] 未同步 QED 巨型火把配方");
    return (Recipe<CraftingInput>) holder.value();
  }

  static void checkRecipe() {
    var mc = Minecraft.getInstance();
    var result = recipe().getResultItem(mc.level.registryAccess());
    if (!torch(result)) throw new IllegalStateException("[RECIPE_DRIFT] QED 输出改变");
  }

  private static boolean torch(ItemStack stack) {
    return stack.getCount() == 1 && Actions.match(stack, TORCH) && !NeoItemCompat.hasTag(stack);
  }

  QedCycle(BlockPos station, List<String> keys, JsonObject spec) {
    var mc = Minecraft.getInstance();
    this.station = station;
    this.spec = spec.deepCopy();
    this.keys = List.copyOf(keys);
    menu = mc.player.containerMenu;
    if (!isKnownMenu(menu.getClass().getName()) || !MenuContext.matches(station)
        || !MenuContext.synchronizedNow() || !MenuContext.receivedFullContent()
        || !MenuRefresh.supported() || !menu.getCarried().isEmpty() || !Agent.allowsStationWrite(spec))
      throw new IllegalStateException("[LAYOUT_UNVERIFIED] QED 菜单、光标或权限未确认");
    var slots = new ArrayList<SlotInfo>();
    for (int i = 0; i < menu.slots.size(); i++) {
      var s = menu.getSlot(i);
      if (PlayerSlots.isPlayer(s, mc.player.getInventory())) continue;
      if (s.hasItem() || !s.isActive()) throw new IllegalStateException("[QED_OCCUPIED] 工位有在途物料或不可用");
      slots.add(new SlotInfo(i, s.getContainerSlot()));
    }
    layout = inspect(slots);
    if (!layout.layoutValid()) throw new IllegalStateException("[LAYOUT_UNVERIFIED] " + layout.error());
    if (data("getProgress") != 0 || data("getMaxProgress") < 0 || data("getAmountNearbyCrystals") <= 0)
      throw new IllegalStateException("[QED_NOT_READY] 进度未知、忙碌或无水晶");
    var samples = new ArrayList<ItemStack>();
    var reserved = new HashMap<Integer, Integer>();
    for (int i = 0; i < 9; i++) {
      int from = find(keys.get(i), reserved);
      var sample = menu.getSlot(from).getItem().copyWithCount(1);
      var target = menu.getSlot(layout.inputs().get(i).menuIndex());
      if (!target.mayPlace(sample) || target.getMaxStackSize(sample) < 1
          || target.container != menu.getSlot(layout.outputSlot()).container)
        throw new IllegalStateException("[LAYOUT_UNVERIFIED] 不可放入或容器归属不同");
      reserved.merge(from, 1, Integer::sum);
      samples.add(sample);
    }
    var input = CraftingInput.of(3, 3, samples);
    var recipe = recipe();
    if (!recipe.matches(input, mc.level) || !torch(recipe.assemble(input, mc.level.registryAccess())))
      throw new IllegalStateException("[RECIPE_DRIFT] 当前 QED 配方不匹配");
    before = bagCount();
  }

  private int data(String name) {
    return Objects.requireNonNullElse(Actions.reflectedInt(menu, name), -1);
  }

  private int find(String key, Map<Integer, Integer> reserved) {
    var player = Minecraft.getInstance().player;
    for (int i = 0; i < menu.slots.size(); i++) {
      var slot = menu.getSlot(i);
      var stack = slot.getItem();
      if (PlayerSlots.isPlayer(slot, player.getInventory()) && slot.isActive() && slot.mayPickup(player)
          && stack.getCount() > reserved.getOrDefault(i, 0) && Actions.match(stack, key)
          && (key.contains("#sha256:") || !NeoItemCompat.hasTag(stack))
          && !LogisticsRuntime.protectedItem(stack)
          && !LogisticsRuntime.protectedId(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()))
        return i;
    }
    throw new IllegalStateException("[MISSING_INGREDIENT] " + key);
  }

  private int bagCount() {
    return menu.slots.stream().filter(s -> PlayerSlots.isPlayer(s, Minecraft.getInstance().player.getInventory()))
        .map(s -> s.getItem()).filter(s -> Actions.match(s, TORCH) && !NeoItemCompat.hasTag(s))
        .mapToInt(ItemStack::getCount).sum();
  }

  private void click(int index, int button, ClickType type) {
    if (!Agent.allowsStationWrite(spec)) throw new IllegalStateException("[PERMISSION_CHANGED]");
    revision = MenuContext.revision();
    Actions.click(index, button, type);
    GuiContext.invalidate();
    if (!MenuRefresh.request()) throw new IllegalStateException("[SYNC_UNAVAILABLE]");
  }

  private void require(boolean ok) {
    if (!ok) throw new IllegalStateException("[QED_STATE_CHANGED] 保留现场，禁止重复投料");
  }

  boolean tick() {
    var mc = Minecraft.getInstance();
    require(mc.screen != null && mc.player.containerMenu == menu && MenuContext.matches(station)
        && System.nanoTime() - started < 120_000_000_000L);
    if (!MenuContext.synchronizedNow() || MenuContext.revision() <= revision) {
      require(++syncWait < 160);
      return false;
    }
    syncWait = 0;
    var out = menu.getSlot(layout.outputSlot());
    var cursor = menu.getCarried();
    int remaining = 0;
    for (int i = 0; i < 9; i++) {
      var current = menu.getSlot(layout.inputs().get(i).menuIndex()).getItem();
      if (!current.isEmpty()) {
        require(i < loaded && ItemStack.matches(placed.get(i), current));
        remaining++;
      } else if (loaded < 9) require(i >= loaded);
    }
    if (phase == 3) {
      require(verified(loaded, remaining, out.getItem().getCount(), bagCount() - before,
          cursor.isEmpty(), true));
      return true;
    }
    if (loaded < 9) require(!out.hasItem() && data("getProgress") == 0 && data("getAmountNearbyCrystals") > 0);
    if (phase == 1) {
      require(ItemStack.matches(cursor, expected) && !menu.getSlot(source).hasItem());
      var target = layout.inputs().get(loaded).menuIndex();
      require(menu.getSlot(target).mayPlace(cursor));
      placed.add(cursor.copyWithCount(1));
      click(target, 1, ClickType.PICKUP);
      loaded++;
      phase = 2;
    } else if (phase == 2) {
      require(!menu.getSlot(source).hasItem());
      if (sourceCount > 1) {
        require(ItemStack.matches(cursor, expected.copyWithCount(sourceCount - 1)));
        click(source, 0, ClickType.PICKUP);
      } else require(cursor.isEmpty());
      phase = 0;
    } else if (loaded < 9) {
      require(cursor.isEmpty());
      source = find(keys.get(loaded), Map.of());
      expected = menu.getSlot(source).getItem().copy();
      sourceCount = expected.getCount();
      click(source, 0, ClickType.PICKUP);
      phase = 1;
    } else {
      require(cursor.isEmpty() && bagCount() == before);
      if (!out.hasItem()) {
        require(data("getAmountNearbyCrystals") > 0 && data("getProgress") >= 0);
        return false;
      }
      require(remaining == 0 && torch(out.getItem()) && out.mayPickup(mc.player));
      click(layout.outputSlot(), 0, ClickType.QUICK_MOVE);
      phase = 3;
    }
    return false;
  }
}
