package dev.mibao.companion;

import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.item.crafting.display.*;
import net.minecraft.world.level.Level;

/**
 * Shared read-only adapter for planning and preflight. Requests still go through normal recipe
 * tools.
 */
public final class ClientRecipes {
  private static volatile RecipeMap cachedMap = RecipeMap.EMPTY;
  private static volatile long generation = 0L;

  public static void onRecipesReceived(RecipeMap map) {
    cachedMap = map == null ? RecipeMap.EMPTY : map;
    generation++;
  }

  public static void clear() {
    cachedMap = RecipeMap.EMPTY;
    generation++;
  }

  public static long generation() {
    return generation;
  }

  public static RecipeMap currentMap() {
    RecipeMap map = cachedMap;
    return map == null ? RecipeMap.EMPTY : map;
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
    if (r instanceof ShapelessRecipe sl) return sl.result().create();
    var ctx = SlotDisplayContext.fromLevel(level);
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
