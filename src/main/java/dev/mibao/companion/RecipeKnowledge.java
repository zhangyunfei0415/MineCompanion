package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.*;

/**
 * Client-synchronized definitions, distinct from JEI display layouts and real inventory evidence.
 */
public final class RecipeKnowledge {
  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public static boolean ordinary(CraftingRecipe r) {
    var ings = ClientRecipes.nonEmptyIngredients(r);
    if (r.isSpecial()
        || ings.isEmpty()
        || ings.size() > 9
        || !CraftBatchJob.outputAllowed(ClientRecipes.resultOf(r, mc().level))) return false;
    for (var i : ings)
      for (var s : ClientRecipes.ingredientStacks(i))
        if (NeoItemCompat.hasTag(s) || ClientRecipes.hasCraftingRemainder(s)) return false;
    return true;
  }

  public static JsonObject byId(String id) {
    if (mc().level == null || id.isBlank()) return new JsonObject();
    return ClientRecipes.byId(id)
        .map(RecipeKnowledge::describe)
        .orElseGet(JsonObject::new);
  }

  private static JsonObject item(ItemStack s) {
    var o = new JsonObject();
    o.addProperty("item", BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
    o.addProperty("count", s.getCount());
    o.addProperty("fingerprint", WorldSense.fingerprint(s));
    if (NeoItemCompat.hasTag(s)) {
      var tag = NeoItemCompat.tagOf(s);
      if (tag != null) o.addProperty("nbt", tag.toString());
      else o.addProperty("nbt_unverifiable", true);
    }
    return o;
  }

  public static JsonObject describe(RecipeHolder<?> holder) {
    var r = holder.value();
    var o = new JsonObject();
    o.addProperty("recipe_id", holder.id().identifier().toString());
    o.addProperty("type", String.valueOf(BuiltInRegistries.RECIPE_TYPE.getKey(r.getType())));
    o.addProperty("source", "client synchronized recipe definition");
    o.addProperty("knowledge_schema", 2);
    o.addProperty("world_scope", Store.scope());
    o.addProperty("recipe_generation", RecipeBridge.generation());
    o.addProperty("class", r.getClass().getName());
    o.add("output", item(ClientRecipes.resultOf(r, mc().level)));
    var groups = new JsonArray();
    for (var i : ClientRecipes.nonEmptyIngredients(r)) {
      var a = new JsonArray();
      ClientRecipes.ingredientStacks(i).stream().limit(128).forEach(s -> a.add(item(s)));
      groups.add(a);
    }
    o.add("ingredient_alternatives", groups);
    boolean supported = r instanceof CraftingRecipe c && ordinary(c);
    o.addProperty(
        "execution_adapter",
        supported ? "craft_item / craft_batch" : "observe or dedicated machine skill required");
    if (r instanceof AbstractCookingRecipe c) {
      o.addProperty("cooking_ticks", c.cookingTime());
      o.addProperty("experience", c.experience());
      o.addProperty("fuel_known", false);
    }
    o.add("kitchen_conditions", KitchenRecipeInfo.inspect(r));
    o.addProperty("custom_conditions_complete", supported || r instanceof AbstractCookingRecipe);
    return o;
  }

  public static JsonObject lookup(String item, String role, int offset, int limit) {
    if (mc().level == null) throw new IllegalArgumentException("请先进入世界");
    var id = NeoItemCompat.rl(item);
    if (!BuiltInRegistries.ITEM.containsKey(id)) throw new IllegalArgumentException("未知物品ID");
    if (!Set.of("input", "output").contains(role))
      throw new IllegalArgumentException("role为input或output");
    offset = RecipeBridge.offset(offset);
    limit = RecipeBridge.limit(limit);
    var o =
        RecipeLookupPage.page(
            ClientRecipes.all(),
            holder -> {
              var r = holder.value();
              return role.equals("output")
                  ? BuiltInRegistries.ITEM
                      .getKey(ClientRecipes.resultOf(r, mc().level).getItem())
                      .equals(id)
                  : ClientRecipes.nonEmptyIngredients(r).stream()
                      .anyMatch(
                          i ->
                              ClientRecipes.ingredientStacks(i).stream()
                                  .anyMatch(
                                      v -> BuiltInRegistries.ITEM.getKey(v.getItem()).equals(id)));
            },
            RecipeKnowledge::describe,
            offset,
            limit);
    o.addProperty(
        "source", "client recipe manager; some JEI-only recipes and custom conditions are absent");
    o.addProperty("knowledge_schema", 2);
    o.addProperty("world_scope", Store.scope());
    o.addProperty("recipe_generation", RecipeBridge.generation());
    return o;
  }

  public static JsonObject plan(String target, int count) {
    if (mc().level == null || mc().player == null) throw new IllegalArgumentException("请先进入世界");
    if (count < 1 || count > 64) throw new IllegalArgumentException("count须1..64新增产物");
    var stock = new TreeMap<String, Integer>();
    for (var s : mc().player.getInventory().getNonEquipmentItems())
      if (!s.isEmpty() && !NeoItemCompat.hasTag(s))
        stock.merge(
            BuiltInRegistries.ITEM.getKey(s.getItem()).toString(), s.getCount(), Integer::sum);
    var o = new JsonObject();
    o.addProperty("target", target);
    o.addProperty("additional", count);
    o.addProperty("source", "current ordinary inventory + synchronized crafting recipes");
    o.addProperty("executed", false);
    o.add("ordinary_stock", Store.GSON.toJsonTree(stock));
    try {
      var library = ClientRecipes.crafting();
      var p = new RecipePlanner(library.plans()).plan(target, count, stock, false);
      o.addProperty("ready", true);
      o.add("batches", Store.GSON.toJsonTree(p.batches()));
      o.add("consumed_stock", Store.GSON.toJsonTree(p.consumedStock()));
      o.addProperty("needs_workbench", p.needsTable());
      o.addProperty(
          "next",
          "craft_item executes with permissions and verifies every batch; this plan reserves no"
              + " items");
    } catch (IllegalArgumentException e) {
      o.addProperty("ready", false);
      o.addProperty("reason", e.getMessage());
      o.add("candidates", lookup(target, "output", 0, 5));
      o.addProperty(
          "next",
          "JEI lookup_recipes + recipe_details for machines, heat, tools or missing input; no"
              + " generic automatic machine execution");
    }
    return o;
  }

  private RecipeKnowledge() {}
}
