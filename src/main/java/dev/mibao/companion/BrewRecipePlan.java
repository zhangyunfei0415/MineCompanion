package dev.mibao.companion;

import java.util.List;

/**
 * Pure stage order for supported vanilla brewing recipes. Item and potion ids are data only; the
 * executor resolves them against the running platform registry and checks authoritative potions.
 */
final class BrewRecipePlan {
  record Stage(String before, String ingredient, String after) {}

  record Recipe(String name, String result, List<Stage> stages) {}

  private static final String WATER = "minecraft:water";
  private static final String AWKWARD = "minecraft:awkward";
  private static final String NETHER_WART = "minecraft:nether_wart";
  private static final String GLISTERING_MELON = "minecraft:glistering_melon_slice";
  private static final String GHAST_TEAR = "minecraft:ghast_tear";
  private static final String GLOWSTONE_DUST = "minecraft:glowstone_dust";
  private static final String MAGMA_CREAM = "minecraft:magma_cream";

  private BrewRecipePlan() {}

  static int nextBatch(int needed, int held, int available) {
    return (int) Math.min(3, Math.max(0L, (long) needed - Math.max(0, held) - Math.max(0, available)));
  }

  static String offlineBottleKey(String kind) {
    String id = "water".equals(kind) ? "minecraft:water" : of(kind).result();
    return "minecraft:potion#offline:" + id;
  }

  static com.google.gson.JsonObject estimate(String recipe, int bottles) {
    var stages = of(recipe).stages();
    int batches = (bottles + 2) / 3;
    var out = new com.google.gson.JsonObject();
    out.addProperty("recipe", recipe);
    out.addProperty("bottles", bottles);
    out.addProperty("batches", batches);
    out.addProperty("tail", batches == 0 ? 0 : bottles - (batches - 1) * 3);
    out.addProperty("fuel_steps", Math.multiplyExact(batches, stages.size()));
    var ingredients = new com.google.gson.JsonObject();
    for (var stage : stages) ingredients.addProperty(stage.ingredient(), batches);
    out.add("ingredients", ingredients);
    return out;
  }

  static Recipe of(String recipe) {
    return switch (recipe == null ? "" : recipe) {
      case "fire_resistance" -> new Recipe(
          "fire_resistance",
          "minecraft:fire_resistance",
          List.of(
              new Stage(WATER, NETHER_WART, AWKWARD),
              new Stage(AWKWARD, MAGMA_CREAM, "minecraft:fire_resistance")));
      case "healing" -> new Recipe(
          "healing",
          "minecraft:healing",
          List.of(
              new Stage(WATER, NETHER_WART, AWKWARD),
              new Stage(AWKWARD, GLISTERING_MELON, "minecraft:healing")));
      case "strong_healing" -> new Recipe(
          "strong_healing",
          "minecraft:strong_healing",
          List.of(
              new Stage(WATER, NETHER_WART, AWKWARD),
              new Stage(AWKWARD, GLISTERING_MELON, "minecraft:healing"),
              new Stage("minecraft:healing", GLOWSTONE_DUST, "minecraft:strong_healing")));
      case "regeneration" -> new Recipe(
          "regeneration",
          "minecraft:regeneration",
          List.of(
              new Stage(WATER, NETHER_WART, AWKWARD),
              new Stage(AWKWARD, GHAST_TEAR, "minecraft:regeneration")));
      case "strong_regeneration" -> new Recipe(
          "strong_regeneration",
          "minecraft:strong_regeneration",
          List.of(
              new Stage(WATER, NETHER_WART, AWKWARD),
              new Stage(AWKWARD, GHAST_TEAR, "minecraft:regeneration"),
              new Stage("minecraft:regeneration", GLOWSTONE_DUST, "minecraft:strong_regeneration")));
      default -> throw new IllegalArgumentException(
          "[INVALID_ARGUMENT] recipe=fire_resistance/healing/regeneration/strong_healing/strong_regeneration");
    };
  }
}
