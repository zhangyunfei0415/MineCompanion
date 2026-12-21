package dev.mibao.companion;

import java.lang.ref.WeakReference;
import java.util.*;
import net.minecraft.client.ClientRecipeBook;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.item.crafting.display.*;
import net.minecraft.world.level.Level;

/**
 * Shared read-only adapter for planning and preflight. Requests still go through normal recipe
 * tools.
 */
public final class ClientRecipes {
  private static final Object FALLBACK_LOCK = new Object();
  private static volatile RecipeMap cachedMap = RecipeMap.EMPTY;
  private static volatile long generation = 0L;
  private static volatile RecipeMap fallbackMap = RecipeMap.EMPTY;
  private static volatile boolean fallbackActive = false;
  private static WeakReference<Level> fallbackLevelRef = new WeakReference<>(null);
  private static WeakReference<Object> fallbackPlayerRef = new WeakReference<>(null);
  private static WeakReference<List<RecipeCollection>> fallbackCollectionsRef =
      new WeakReference<>(null);
  private static long fallbackSignature = Long.MIN_VALUE;

  public static void onRecipesReceived(RecipeMap map) {
    cachedMap = map == null ? RecipeMap.EMPTY : map;
    resetFallbackCache();
    generation++;
  }

  public static void clear() {
    cachedMap = RecipeMap.EMPTY;
    resetFallbackCache();
    generation++;
  }

  private static void resetFallbackCache() {
    synchronized (FALLBACK_LOCK) {
      fallbackMap = RecipeMap.EMPTY;
      fallbackActive = false;
      fallbackLevelRef = new WeakReference<>(null);
      fallbackPlayerRef = new WeakReference<>(null);
      fallbackCollectionsRef = new WeakReference<>(null);
      fallbackSignature = Long.MIN_VALUE;
    }
  }

  public static long generation() {
    return generation;
  }

  public static boolean usingRecipeBookFallback() {
    RecipeMap map = cachedMap;
    return (map == null || map.values().isEmpty()) && fallbackActive;
  }

  public static RecipeMap currentMap() {
    RecipeMap map = cachedMap;
    if (map != null && !map.values().isEmpty()) return map;
    return recipeBookFallbackMap();
  }

  private static RecipeMap recipeBookFallbackMap() {
    Minecraft mc;
    try {
      mc = Minecraft.getInstance();
    } catch (Throwable ignored) {
      return RecipeMap.EMPTY;
    }
    if (mc == null || mc.player == null || mc.level == null) return RecipeMap.EMPTY;
    ClientRecipeBook book;
    List<RecipeCollection> collections;
    try {
      book = mc.player.getRecipeBook();
      collections = book == null ? List.of() : book.getCollections();
    } catch (Throwable ignored) {
      return RecipeMap.EMPTY;
    }
    if (collections == null || collections.isEmpty()) return RecipeMap.EMPTY;

    synchronized (FALLBACK_LOCK) {
      if (fallbackActive
          && fallbackLevelRef.get() == mc.level
          && fallbackPlayerRef.get() == mc.player
          && fallbackCollectionsRef.get() == collections) {
        return fallbackMap;
      }
      long sig = recipeBookSignature(mc.level, mc.player, collections);
      if (fallbackActive && sig == fallbackSignature) {
        fallbackLevelRef = new WeakReference<>(mc.level);
        fallbackPlayerRef = new WeakReference<>(mc.player);
        fallbackCollectionsRef = new WeakReference<>(collections);
        return fallbackMap;
      }
      RecipeMap synthesized =
          synthesizeFromRecipeBook(
              collections, SlotDisplayContext.fromLevel(mc.level), mc.level.registryAccess());
      fallbackMap = synthesized;
      fallbackActive = !synthesized.values().isEmpty();
      fallbackLevelRef = new WeakReference<>(mc.level);
      fallbackPlayerRef = new WeakReference<>(mc.player);
      fallbackCollectionsRef = new WeakReference<>(collections);
      fallbackSignature = sig;
      if (fallbackActive) generation++;
      return synthesized;
    }
  }

  private static long recipeBookSignature(
      Level level, Object player, List<RecipeCollection> collections) {
    long h = 1125899906842597L;
    h = 31L * h + System.identityHashCode(level);
    h = 31L * h + System.identityHashCode(player);
    h = 31L * h + collections.size();
    int total = 0;
    for (RecipeCollection col : collections) {
      if (col == null) continue;
      List<RecipeDisplayEntry> entries = col.getRecipes();
      if (entries == null) continue;
      for (RecipeDisplayEntry entry : entries) {
        if (entry == null || entry.id() == null) continue;
        h = 31L * h + entry.id().index();
        total++;
      }
    }
    h = 31L * h + total;
    return h;
  }

  public static RecipeMap synthesizeFromRecipeBook(
      Collection<RecipeCollection> collections, Level level) {
    if (collections == null || collections.isEmpty() || level == null) return RecipeMap.EMPTY;
    return synthesizeFromRecipeBook(
        collections, SlotDisplayContext.fromLevel(level), level.registryAccess());
  }

  public static RecipeMap synthesizeFromRecipeBook(
      Collection<RecipeCollection> collections,
      ContextMap ctx,
      HolderLookup.Provider registries) {
    if (collections == null || collections.isEmpty() || ctx == null) return RecipeMap.EMPTY;
    Map<ResourceKey<Recipe<?>>, RecipeHolder<?>> holders = new LinkedHashMap<>();
    for (RecipeCollection col : collections) {
      if (col == null) continue;
      List<RecipeDisplayEntry> entries = col.getRecipes();
      if (entries == null) continue;
      for (RecipeDisplayEntry entry : entries) {
        if (entry == null || entry.id() == null || entry.display() == null) continue;
        try {
          RecipeHolder<?> holder = synthesizeEntry(entry, ctx, registries);
          if (holder != null) holders.putIfAbsent(holder.id(), holder);
        } catch (RuntimeException ignored) {
          // Skip malformed display entries without breaking the rest of the fallback recipe map.
        }
      }
    }
    return holders.isEmpty() ? RecipeMap.EMPTY : RecipeMap.create(holders.values());
  }

  private static RecipeHolder<?> synthesizeEntry(
      RecipeDisplayEntry entry, ContextMap ctx, HolderLookup.Provider registries) {
    RecipeDisplay disp = entry.display();
    int displayIndex = entry.id().index();
    if (disp instanceof ShapedCraftingRecipeDisplay shaped) {
      int width = shaped.width();
      int height = shaped.height();
      List<SlotDisplay> slotDisplays = shaped.ingredients();
      if (width < 1 || width > 3 || height < 1 || height > 3) return null;
      if (slotDisplays == null || slotDisplays.size() != width * height) return null;
      ItemStackTemplate result = resolveResultTemplate(shaped.result(), ctx);
      if (result == null) return null;
      List<Optional<Ingredient>> patternIngs = new ArrayList<>(slotDisplays.size());
      int nonEmpty = 0;
      for (SlotDisplay sd : slotDisplays) {
        if (sd == null || sd instanceof SlotDisplay.Empty) {
          patternIngs.add(Optional.empty());
        } else {
          Optional<Ingredient> ing = slotToIngredient(sd, ctx, registries);
          if (ing.isEmpty()) return null;
          patternIngs.add(ing);
          nonEmpty++;
        }
      }
      if (nonEmpty == 0) return null;
      ShapedRecipePattern pattern =
          new ShapedRecipePattern(width, height, patternIngs, Optional.empty());
      ShapedRecipe recipe =
          new ShapedRecipe(
              new Recipe.CommonInfo(true),
              new CraftingRecipe.CraftingBookInfo(mapCraftingCategory(entry.category()), ""),
              pattern,
              result);
      return new RecipeHolder<>(syntheticKey("shaped", displayIndex, result), recipe);
    }
    if (disp instanceof ShapelessCraftingRecipeDisplay shapeless) {
      ItemStackTemplate result = resolveResultTemplate(shapeless.result(), ctx);
      if (result == null) return null;
      List<Ingredient> ings = null;
      Optional<List<Ingredient>> reqs = entry.craftingRequirements();
      if (reqs != null && reqs.isPresent()) {
        List<Ingredient> reqList = reqs.get();
        if (reqList != null
            && !reqList.isEmpty()
            && reqList.size() <= 9
            && reqList.stream().allMatch(i -> i != null && !i.isEmpty())) {
          ings = List.copyOf(reqList);
        }
      }
      if (ings == null) {
        List<SlotDisplay> slotDisplays = shapeless.ingredients();
        if (slotDisplays == null || slotDisplays.isEmpty()) return null;
        List<Ingredient> resolved = new ArrayList<>(slotDisplays.size());
        for (SlotDisplay sd : slotDisplays) {
          if (sd == null || sd instanceof SlotDisplay.Empty) continue;
          Optional<Ingredient> ing = slotToIngredient(sd, ctx, registries);
          if (ing.isEmpty()) return null;
          resolved.add(ing.get());
        }
        ings = resolved;
      }
      if (ings.isEmpty() || ings.size() > 9) return null;
      ShapelessRecipe recipe =
          new ShapelessRecipe(
              new Recipe.CommonInfo(true),
              new CraftingRecipe.CraftingBookInfo(mapCraftingCategory(entry.category()), ""),
              result,
              ings);
      return new RecipeHolder<>(syntheticKey("shapeless", displayIndex, result), recipe);
    }
    if (disp instanceof FurnaceRecipeDisplay furnace) {
      ItemStackTemplate result = resolveResultTemplate(furnace.result(), ctx);
      if (result == null) return null;
      ItemStack station =
          furnace.craftingStation() == null
              ? ItemStack.EMPTY
              : furnace.craftingStation().resolveForFirstStack(ctx);
      if (station.is(Items.CAMPFIRE) || station.is(Items.SOUL_CAMPFIRE)) return null;
      Optional<Ingredient> inputOpt = Optional.empty();
      Optional<List<Ingredient>> reqs = entry.craftingRequirements();
      if (reqs != null && reqs.isPresent()) {
        List<Ingredient> reqList = reqs.get();
        if (reqList != null
            && reqList.size() == 1
            && reqList.get(0) != null
            && !reqList.get(0).isEmpty()) {
          inputOpt = Optional.of(reqList.get(0));
        }
      }
      if (inputOpt.isEmpty()) {
        inputOpt = slotToIngredient(furnace.ingredient(), ctx, registries);
      }
      if (inputOpt.isEmpty()) return null;
      float xp = Math.max(0.0f, furnace.experience());
      Recipe.CommonInfo common = new Recipe.CommonInfo(true);
      AbstractCookingRecipe.CookingBookInfo bookInfo =
          new AbstractCookingRecipe.CookingBookInfo(mapCookingCategory(entry.category()), "");
      if (station.is(Items.BLAST_FURNACE)) {
        int dur = furnace.duration() > 0 ? furnace.duration() : 100;
        return new RecipeHolder<>(
            syntheticKey("blasting", displayIndex, result),
            new BlastingRecipe(common, bookInfo, inputOpt.get(), result, xp, dur));
      }
      if (station.is(Items.SMOKER)) {
        int dur = furnace.duration() > 0 ? furnace.duration() : 100;
        return new RecipeHolder<>(
            syntheticKey("smoking", displayIndex, result),
            new SmokingRecipe(common, bookInfo, inputOpt.get(), result, xp, dur));
      }
      int dur = furnace.duration() > 0 ? furnace.duration() : 200;
      return new RecipeHolder<>(
          syntheticKey("smelting", displayIndex, result),
          new SmeltingRecipe(common, bookInfo, inputOpt.get(), result, xp, dur));
    }
    return null;
  }

  private static ResourceKey<Recipe<?>> syntheticKey(
      String kind, int displayIndex, ItemStackTemplate result) {
    String itemPath = BuiltInRegistries.ITEM.getKey(result.item().value()).getPath();
    String safePath = sanitizePath(itemPath);
    String path = "recipe_book/" + kind + "_" + Math.max(0, displayIndex) + "_" + safePath;
    return ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("minecraft", path));
  }

  private static String sanitizePath(String raw) {
    if (raw == null || raw.isEmpty()) return "unknown";
    StringBuilder sb = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if ((c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '.'
          || c == '_'
          || c == '-') {
        sb.append(c);
      } else {
        sb.append('_');
      }
    }
    return sb.isEmpty() ? "unknown" : sb.toString();
  }

  private static ItemStackTemplate resolveResultTemplate(SlotDisplay sd, ContextMap ctx) {
    if (sd == null || sd instanceof SlotDisplay.Empty) return null;
    if (sd instanceof SlotDisplay.ItemStackSlotDisplay issd) {
      ItemStackTemplate tpl = issd.stack();
      return tpl.create().isEmpty() ? null : tpl;
    }
    if (sd instanceof SlotDisplay.ItemSlotDisplay isd) {
      return isd.item().value() == Items.AIR ? null : new ItemStackTemplate(isd.item());
    }
    ItemStack first = sd.resolveForFirstStack(ctx);
    return first.isEmpty() ? null : ItemStackTemplate.fromNonEmptyStack(first);
  }

  private static Optional<Ingredient> slotToIngredient(
      SlotDisplay sd, ContextMap ctx, HolderLookup.Provider registries) {
    if (sd == null || sd instanceof SlotDisplay.Empty) return Optional.empty();
    if (sd instanceof SlotDisplay.ItemSlotDisplay isd) {
      Item item = isd.item().value();
      return item == Items.AIR ? Optional.empty() : Optional.of(Ingredient.of(item));
    }
    if (sd instanceof SlotDisplay.ItemStackSlotDisplay issd) {
      Item item = issd.stack().item().value();
      return item == Items.AIR ? Optional.empty() : Optional.of(Ingredient.of(item));
    }
    if (sd instanceof SlotDisplay.TagSlotDisplay tsd && registries != null) {
      var namedOpt = registries.lookup(Registries.ITEM).flatMap(l -> l.get(tsd.tag()));
      if (namedOpt.isPresent() && namedOpt.get().size() > 0) {
        return Optional.of(Ingredient.of(namedOpt.get()));
      }
    }
    List<ItemStack> stacks = sd.resolveForStacks(ctx);
    if (stacks == null || stacks.isEmpty()) return Optional.empty();
    Set<Item> items = new LinkedHashSet<>();
    for (ItemStack s : stacks) {
      if (s == null || s.isEmpty() || s.getItem() == Items.AIR) continue;
      items.add(s.getItem());
      if (items.size() >= 256) break;
    }
    return items.isEmpty() ? Optional.empty() : Optional.of(Ingredient.of(items.stream()));
  }

  private static CraftingBookCategory mapCraftingCategory(RecipeBookCategory cat) {
    if (cat == RecipeBookCategories.CRAFTING_EQUIPMENT) return CraftingBookCategory.EQUIPMENT;
    if (cat == RecipeBookCategories.CRAFTING_REDSTONE) return CraftingBookCategory.REDSTONE;
    return CraftingBookCategory.MISC;
  }

  private static CookingBookCategory mapCookingCategory(RecipeBookCategory cat) {
    if (cat == RecipeBookCategories.FURNACE_FOOD || cat == RecipeBookCategories.SMOKER_FOOD) {
      return CookingBookCategory.FOOD;
    }
    if (cat == RecipeBookCategories.FURNACE_BLOCKS
        || cat == RecipeBookCategories.BLAST_FURNACE_BLOCKS) {
      return CookingBookCategory.BLOCKS;
    }
    return CookingBookCategory.MISC;
  }

  public static <I extends RecipeInput, T extends Recipe<I>> Collection<RecipeHolder<T>> allFor(
      RecipeType<T> type) {
    return currentMap().byType(type);
  }

  public static Collection<RecipeHolder<?>> all() {
    return currentMap().values();
  }

  public static Optional<RecipeHolder<?>> byId(String id) {
    var rl = NeoItemCompat.rl(id);
    if (rl == null) return Optional.empty();
    ResourceKey<Recipe<?>> key = ResourceKey.create(Registries.RECIPE, rl);
    return Optional.ofNullable(currentMap().byKey(key));
  }

  public static ItemStack resultOf(Recipe<?> r, Level level) {
    if (r == null || level == null) return ItemStack.EMPTY;
    return resultOf(r, SlotDisplayContext.fromLevel(level));
  }

  public static ItemStack resultOf(Recipe<?> r, ContextMap ctx) {
    if (r == null || ctx == null) return ItemStack.EMPTY;
    if (r instanceof ShapelessRecipe sl) return sl.result().create();
    for (var disp : r.display()) {
      SlotDisplay res = null;
      if (disp instanceof ShapedCraftingRecipeDisplay s) res = s.result();
      else if (disp instanceof ShapelessCraftingRecipeDisplay s) res = s.result();
      else if (disp instanceof FurnaceRecipeDisplay f) res = f.result();
      else if (disp instanceof StonecutterRecipeDisplay st) res = st.result();
      if (res != null) {
        ItemStack stack = res.resolveForFirstStack(ctx);
        if (!stack.isEmpty()) return stack;
      }
    }
    return ItemStack.EMPTY;
  }

  public static List<Optional<Ingredient>> gridIngredients(CraftingRecipe r) {
    if (r instanceof ShapedRecipe shaped) return shaped.getIngredients();
    List<Optional<Ingredient>> out = new ArrayList<>();
    for (var ing : r.placementInfo().ingredients()) out.add(Optional.of(ing));
    return out;
  }

  public static List<Ingredient> nonEmptyIngredients(Recipe<?> r) {
    if (r == null) return List.of();
    return r.placementInfo().ingredients();
  }

  public static List<ItemStack> ingredientStacks(Ingredient ing) {
    if (ing == null || ing.isEmpty()) return List.of();
    return ing.items().map(h -> new ItemStack(h.value())).toList();
  }

  public static boolean canCraftIn2x2(CraftingRecipe r) {
    if (r instanceof ShapedRecipe shaped) return shaped.getWidth() <= 2 && shaped.getHeight() <= 2;
    return r.placementInfo().ingredients().size() <= 4;
  }

  public static boolean hasCraftingRemainder(ItemStack s) {
    return s != null && !s.isEmpty() && s.getItem().getCraftingRemainder() != null;
  }

  public record Library(
      Map<String, RecipeHolder<CraftingRecipe>> recipes, List<RecipePlanner.Recipe> plans) {}

  public static Library crafting() {
    var mc = Minecraft.getInstance();
    var recipes = new HashMap<String, RecipeHolder<CraftingRecipe>>();
    var all = new ArrayList<RecipePlanner.Recipe>();
    if (mc.level == null) return new Library(Map.of(), List.of());
    for (var holder : allFor(RecipeType.CRAFTING)) {
      var r = holder.value();
      if (!RecipeKnowledge.ordinary(r)) continue;
      var out = resultOf(r, mc.level);
      if (!CraftBatchJob.outputAllowed(out)) continue;
      List<Set<String>> ingredients = new ArrayList<>();
      boolean safe = true;
      for (var ing : nonEmptyIngredients(r))
        if (!ing.isEmpty()) {
          Set<String> ids = new TreeSet<>();
          for (var s : ingredientStacks(ing)) {
            if (NeoItemCompat.hasTag(s) || hasCraftingRemainder(s)) {
              safe = false;
              break;
            }
            ids.add(BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
          }
          if (ids.isEmpty() || ids.size() > 128) safe = false;
          ingredients.add(ids);
        }
      if (!safe) continue;
      String id = holder.id().identifier().toString();
      recipes.put(id, holder);
      all.add(
          new RecipePlanner.Recipe(
              id,
              BuiltInRegistries.ITEM.getKey(out.getItem()).toString(),
              out.getCount(),
              ingredients,
              !canCraftIn2x2(r)));
    }
    return new Library(Map.copyOf(recipes), List.copyOf(all));
  }
}
