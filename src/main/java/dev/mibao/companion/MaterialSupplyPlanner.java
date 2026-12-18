package dev.mibao.companion;

import java.util.*;

/** Plans a group of final material targets against one shared ordinary-item stock. */
final class MaterialSupplyPlanner {
  private static final int MAX_BATCHES = 128;
  private static final int MAX_EXPANDED = 8192;

  record Plan(
      List<RecipePlanner.Batch> batches,
      Map<String, Integer> requiredStock,
      Map<String, Integer> missing,
      boolean searchLimited) {}

  /** Terminal offers can alias physical stock, so the two candidates are never pooled. */
  static Map<String, Integer> stock(Map<String, Integer> held,
      Collection<Map<String, Integer>> containers, Map<String, Integer> terminal) {
    Map<String, Integer> stock = new HashMap<>(held);
    var offers = terminal == null ? containers : List.of(terminal);
    for (var offer : offers)
      offer.forEach((item, count) -> stock.merge(item, count, Integer::sum));
    return stock;
  }

  /**
   * Uses one bounded hypothetical furnace batch to test whether its product unlocks more blueprint
   * targets. The result is the smallest useful product requirement from that ordinary recipe plan.
   */
  static int smeltProductNeeded(Map<String, Integer> goals, Map<String, Integer> held,
      List<RecipePlanner.Recipe> recipes, boolean table, Plan baseline,
      String raw, String fuel, String product, BlueprintSmeltBudget.Batch candidate) {
    if (candidate.input() <= 0 || baseline.missing().isEmpty()) return 0;
    Map<String, Integer> converted = new HashMap<>(held);
    converted.merge(raw, -candidate.input(), Integer::sum);
    converted.merge(fuel, -candidate.fuel(), Integer::sum);
    converted.merge(product, candidate.output(), Integer::sum);
    if (converted.values().stream().anyMatch(count -> count < 0)) return 0;
    var after = plan(goals, converted, recipes, table);
    int missingBefore = baseline.missing().values().stream().mapToInt(Integer::intValue).sum();
    int missingAfter = after.missing().values().stream().mapToInt(Integer::intValue).sum();
    if (missingAfter >= missingBefore) return 0;
    return Math.max(0, after.requiredStock().getOrDefault(product, 0) - held.getOrDefault(product, 0));
  }

  static Plan plan(
      Map<String, Integer> goals,
      Map<String, Integer> stock,
      List<RecipePlanner.Recipe> recipes,
      boolean table) {
    var allowed = recipes.stream().filter(recipe -> table || !recipe.table()).toList();
    var solver = new RecipePlanner(allowed);
    var ordered = new ArrayList<>(new TreeSet<>(goals.keySet()));
    var primary = planOrdered(goals, stock, allowed, solver, table, ordered, MAX_EXPANDED * 3 / 4);
    if (primary.missing().isEmpty() || ordered.size() < 2) return primary;
    // A second order can avoid spending an exact later ingredient on a flexible earlier recipe.
    // Both attempts have one combined search budget and neither mutates actual inventories.
    Collections.reverse(ordered);
    var alternative = planOrdered(goals, stock, allowed, solver, table, ordered, MAX_EXPANDED / 4);
    int primaryMissing = primary.missing().values().stream().mapToInt(Integer::intValue).sum();
    int alternativeMissing = alternative.missing().values().stream().mapToInt(Integer::intValue).sum();
    return alternativeMissing < primaryMissing ? alternative : primary;
  }

  private static Plan planOrdered(Map<String, Integer> goals, Map<String, Integer> stock,
      List<RecipePlanner.Recipe> allowed, RecipePlanner solver, boolean table,
      List<String> ordered, int remainingSearch) {
    Map<String, Integer> free = new HashMap<>(stock);
    Map<String, Integer> remaining = new TreeMap<>(goals);
    List<RecipePlanner.Batch> batches = new ArrayList<>();
    // Keep the final allocations out of the reusable stock, including pre-existing targets.
    for (String item : remaining.keySet()) {
      int keep = Math.min(remaining.get(item), free.getOrDefault(item, 0));
      free.merge(item, -keep, Integer::sum);
      remaining.merge(item, -keep, Integer::sum);
    }
    boolean limited = false;
    for (String item : ordered) {
      int need = remaining.get(item);
      while (need > 0) {
        int fromSurplus = Math.min(need, free.getOrDefault(item, 0));
        need -= fromSurplus;
        free.merge(item, -fromSurplus, Integer::sum);
        if (need == 0) break;
        if (remainingSearch < 1 || batches.size() >= MAX_BATCHES) {
          limited = true;
          break;
        }
        int chunk = Math.min(need, 64);
        RecipePlanner.DetailedPlan found = null;
        while (chunk > 0 && remainingSearch > 0) {
          var result = solver.planDetailed(
              item, chunk, free, table, RecipePlanner.Objective.FEWEST_BATCHES,
              new RecipePlanner.Limits(Math.min(4096, remainingSearch), MAX_BATCHES - batches.size()));
          remainingSearch -= Math.max(1, result.expandedStates());
          limited |= result.status() == RecipePlanner.Status.SEARCH_LIMIT
              || result.status() == RecipePlanner.Status.FEASIBLE_LIMIT;
          if (result.plan().isPresent()) {
            found = result.plan().get();
            break;
          }
          chunk /= 2;
        }
        if (found == null) break;
        if (found.steps().isEmpty()) break;
        batches.addAll(found.steps());
        free.putAll(found.remaining());
        free.merge(item, -chunk, Integer::sum);
        need -= chunk;
      }
      remaining.put(item, need);
    }
    remaining.values().removeIf(count -> count == 0);
    return new Plan(List.copyOf(batches), requiredStock(goals, remaining, batches, allowed),
        Map.copyOf(remaining), limited);
  }

  private static Map<String, Integer> requiredStock(
      Map<String, Integer> goals, Map<String, Integer> missing,
      List<RecipePlanner.Batch> batches, List<RecipePlanner.Recipe> recipes) {
    Map<String, RecipePlanner.Recipe> definitions = new HashMap<>();
    for (var recipe : recipes) definitions.put(recipe.id(), recipe);
    Map<String, Integer> balance = new HashMap<>();
    Map<String, Integer> required = new TreeMap<>();
    for (var batch : batches) {
      for (String ingredient : batch.ingredients()) {
        int left = balance.merge(ingredient, -1, Integer::sum);
        required.merge(ingredient, -left, Math::max);
      }
      var recipe = definitions.get(batch.recipeId());
      balance.merge(recipe.output(), recipe.amount(), Integer::sum);
    }
    for (var goal : goals.entrySet()) {
      String item = goal.getKey();
      int prepared = goal.getValue() - missing.getOrDefault(item, 0);
      required.merge(item, prepared - balance.getOrDefault(item, 0), Math::max);
    }
    required.values().removeIf(count -> count <= 0);
    return Map.copyOf(required);
  }
}
