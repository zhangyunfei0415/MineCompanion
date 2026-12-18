package dev.mibao.companion;

import java.util.*;

/**
 * Multi-level crafting dependency DAG expander with cycle detection, cross-layer surplus carryover,
 * overflow-safe arithmetic, and scope/reload-isolated verified recipe sample cache. Zero {@code
 * net.minecraft.*} dependencies.
 */
public final class RecipeDagPlanner {
  public record SampleKey(String scope, long reloadGeneration, String recipeId, String outputFp) {}

  public record SampleResult(
      boolean verified,
      int expectedYield,
      int observedYield,
      Map<String, Integer> observedConsumed,
      Map<String, Integer> observedByproducts,
      String detail) {}

  public record DagStep(
      String recipeId, String outputItem, int batches, int producedTotal, boolean needsTable) {}

  public record DagResult(
      boolean feasible,
      boolean partial,
      List<DagStep> steps,
      Map<String, Integer> rawDeficits,
      Map<String, Integer> remainingSurplus,
      List<String> cycleRejectedRecipes,
      boolean conflictNeedsSample,
      String conflictOutputItem,
      String conflictRecipeId) {}

  public static final class EffectiveRecipeCache {
    private final Map<SampleKey, SampleResult> samples = new LinkedHashMap<>();

    public synchronized Optional<SampleResult> get(
        String scope, long reloadGeneration, String recipeId, String outputFp) {
      return Optional.ofNullable(
          samples.get(new SampleKey(nonNull(scope), reloadGeneration, nonNull(recipeId), nonNull(outputFp))));
    }

    public synchronized void recordSample(
        String scope,
        long reloadGeneration,
        String recipeId,
        String outputFp,
        SampleResult result) {
      if (scope == null || recipeId == null || outputFp == null || result == null) return;
      var key = new SampleKey(scope, reloadGeneration, recipeId, outputFp);
      // Invalidate any stale entries from older generations for this scope or recipe mismatch.
      samples.entrySet().removeIf(
          e ->
              e.getKey().scope().equals(scope) && e.getKey().reloadGeneration() != reloadGeneration);
      if (!result.verified()) {
        samples.remove(key);
        return;
      }
      if (samples.size() >= 256) samples.remove(samples.keySet().iterator().next());
      samples.put(key, result);
    }

    public synchronized boolean isInvalidatedOnMismatch(
        String scope, long reloadGeneration, String recipeId, String outputFp, int observedYield) {
      var prev = get(scope, reloadGeneration, recipeId, outputFp);
      if (prev.isPresent() && prev.get().observedYield() != observedYield) {
        samples.remove(new SampleKey(nonNull(scope), reloadGeneration, nonNull(recipeId), nonNull(outputFp)));
        return true;
      }
      return false;
    }

    public synchronized void invalidateScope(String scope) {
      samples.entrySet().removeIf(e -> e.getKey().scope().equals(nonNull(scope)));
    }

    public synchronized void clear() {
      samples.clear();
    }

    private static String nonNull(String s) {
      return s == null ? "" : s;
    }
  }

  private RecipeDagPlanner() {}

  public static DagResult expandTargets(
      Map<String, Integer> targets,
      Map<String, Integer> initialStock,
      List<RecipePlanner.Recipe> recipes,
      boolean tableAvailable,
      boolean roundUpWholeBatches,
      EffectiveRecipeCache sampleCache,
      String scope,
      long reloadGeneration) {
    if (targets == null || targets.isEmpty()) {
      return new DagResult(
          true, false, List.of(), Map.of(), Map.copyOf(initialStock == null ? Map.of() : initialStock), List.of(), false, "", "");
    }
    Map<String, List<RecipePlanner.Recipe>> byOutput = new LinkedHashMap<>();
    if (recipes != null) {
      for (var r : recipes) {
        if (!tableAvailable && r.table()) continue;
        if (r.amount() <= 0 || r.output() == null || r.output().isEmpty()) continue;
        byOutput.computeIfAbsent(r.output(), k -> new ArrayList<>()).add(r);
      }
    }
    for (var list : byOutput.values()) {
      list.sort(Comparator.comparing(RecipePlanner.Recipe::id));
    }

    Map<String, Integer> pool = new LinkedHashMap<>();
    if (initialStock != null) {
      initialStock.forEach((k, v) -> {
        if (k != null && v != null && v > 0) pool.put(k, v);
      });
    }
    List<DagStep> orderedSteps = new ArrayList<>();
    Map<String, Integer> missing = new TreeMap<>();
    List<String> cycles = new ArrayList<>();
    Set<String> visiting = new LinkedHashSet<>();

    String conflictOutput = "";
    String conflictRecipe = "";
    boolean needsSample = false;

    for (var targetEntry : new TreeMap<>(targets).entrySet()) {
      String item = targetEntry.getKey();
      int req = Math.max(0, targetEntry.getValue());
      if (req == 0) continue;
      int fulfilled =
          fulfill(
              item,
              req,
              pool,
              byOutput,
              roundUpWholeBatches,
              visiting,
              orderedSteps,
              missing,
              cycles);
      if (fulfilled < req) {
        int shortBy = req - fulfilled;
        if (!byOutput.containsKey(item)) {
          missing.merge(item, shortBy, Math::addExact);
        }
      }
    }

    // Detect multi-recipe ambiguity requiring sample verification against live server outcome.
    for (var step : orderedSteps) {
      var alts = byOutput.get(step.outputItem());
      if (alts != null && alts.size() > 1) {
        boolean verified =
            sampleCache != null
                && sampleCache
                    .get(scope, reloadGeneration, step.recipeId(), step.outputItem())
                    .map(SampleResult::verified)
                    .orElse(false);
        if (!verified) {
          needsSample = true;
          conflictOutput = step.outputItem();
          conflictRecipe = step.recipeId();
          break;
        }
      }
    }

    boolean feasible = missing.isEmpty();
    return new DagResult(
        feasible,
        !feasible && !orderedSteps.isEmpty(),
        coalesceSteps(orderedSteps),
        Map.copyOf(missing),
        Map.copyOf(pool),
        List.copyOf(cycles),
        needsSample,
        conflictOutput,
        conflictRecipe);
  }

  private static int fulfill(
      String item,
      int need,
      Map<String, Integer> pool,
      Map<String, List<RecipePlanner.Recipe>> byOutput,
      boolean roundUpWholeBatches,
      Set<String> visiting,
      List<DagStep> steps,
      Map<String, Integer> missing,
      List<String> cycles) {
    if (need <= 0) return 0;
    int takenFromPool = Math.min(need, Math.max(0, pool.getOrDefault(item, 0)));
    if (takenFromPool > 0) {
      pool.put(item, pool.get(item) - takenFromPool);
    }
    int remaining = need - takenFromPool;
    if (remaining == 0) return need;

    var candidates = byOutput.get(item);
    if (candidates == null || candidates.isEmpty()) {
      return takenFromPool;
    }
    if (!visiting.add(item)) {
      cycles.add(item);
      return takenFromPool;
    }

    try {
      Map<String, Integer> fallbackMissing = null;
      for (var recipe : candidates) {
        int outPerBatch = recipe.amount();
        int batchesNeeded = (remaining + outPerBatch - 1) / outPerBatch;
        if (!roundUpWholeBatches && remaining % outPerBatch != 0) {
          batchesNeeded = remaining / outPerBatch;
        }
        if (batchesNeeded <= 0) continue;

        // Try crafting up to batchesNeeded atomically on a snapshot of pool + steps.
        Map<String, Integer> trialPool = new LinkedHashMap<>(pool);
        List<DagStep> trialSteps = new ArrayList<>();
        Map<String, Integer> trialMissing = new TreeMap<>();
        int maxDoable = 0;
        for (int b = 1; b <= batchesNeeded; b++) {
          Map<String, Integer> oneBatchPool = new LinkedHashMap<>(trialPool);
          List<DagStep> oneBatchSteps = new ArrayList<>();
          Map<String, Integer> oneBatchMiss = new TreeMap<>();
          if (craftSingleBatch(
              recipe, oneBatchPool, byOutput, roundUpWholeBatches, visiting, oneBatchSteps, oneBatchMiss, cycles)) {
            trialPool = oneBatchPool;
            trialSteps.addAll(oneBatchSteps);
            maxDoable++;
          } else {
            oneBatchMiss.forEach((k, v) -> trialMissing.merge(k, v, Math::addExact));
            break;
          }
        }
        if (maxDoable > 0) {
          int produced = Math.multiplyExact(maxDoable, outPerBatch);
          int deliverNow = Math.min(remaining, produced);
          int surplus = produced - deliverNow;
          pool.clear();
          pool.putAll(trialPool);
          if (surplus > 0) pool.merge(item, surplus, Math::addExact);
          steps.addAll(trialSteps);
          steps.add(new DagStep(recipe.id(), recipe.output(), maxDoable, produced, recipe.table()));
          return takenFromPool + deliverNow;
        } else if (fallbackMissing == null && !trialMissing.isEmpty()) {
          // Record the first failed route's gap while continuing to try alternative recipes.
          fallbackMissing = trialMissing;
        }
      }
      if (fallbackMissing != null) {
        fallbackMissing.forEach((k, v) -> missing.merge(k, v, Math::addExact));
      }
      return takenFromPool;
    } finally {
      visiting.remove(item);
    }
  }

  private static boolean craftSingleBatch(
      RecipePlanner.Recipe recipe,
      Map<String, Integer> pool,
      Map<String, List<RecipePlanner.Recipe>> byOutput,
      boolean roundUpWholeBatches,
      Set<String> visiting,
      List<DagStep> steps,
      Map<String, Integer> missing,
      List<String> cycles) {
    for (var options : recipe.ingredients()) {
      if (options == null || options.isEmpty()) continue;
      List<String> sorted = new ArrayList<>(options);
      Collections.sort(sorted);
      boolean satisfied = false;
      String firstChoice = sorted.get(0);
      // Prefer already-in-pool items first to reuse intermediate surpluses before crafting more!
      for (String opt : sorted) {
        if (pool.getOrDefault(opt, 0) > 0) {
          pool.put(opt, pool.get(opt) - 1);
          satisfied = true;
          break;
        }
      }
      if (!satisfied) {
        for (String opt : sorted) {
          Map<String, Integer> subMissing = new TreeMap<>();
          int got =
              fulfill(opt, 1, pool, byOutput, roundUpWholeBatches, visiting, steps, subMissing, cycles);
          if (got >= 1) {
            satisfied = true;
            break;
          }
        }
      }
      if (!satisfied) {
        missing.merge(firstChoice, 1, Math::addExact);
        return false;
      }
    }
    return true;
  }

  /**
   * Computes which ingredients (and counts) must still be fetched from observed sources into the
   * player bag before executing up to 64 batches of {@code step}.
   */
  public static Map<String, Integer> missingBagIngredientsForStep(
      DagStep step,
      List<RecipePlanner.Recipe> recipes,
      Map<String, Integer> bagStock,
      Map<String, Integer> sourceStock) {
    if (step == null || step.batches() <= 0 || recipes == null) return Map.of();
    RecipePlanner.Recipe recipe = null;
    for (var r : recipes) {
      if (r != null && step.recipeId().equals(r.id())) {
        recipe = r;
        break;
      }
    }
    if (recipe == null) return Map.of();

    Map<String, Integer> bagCopy = new LinkedHashMap<>();
    if (bagStock != null) {
      bagStock.forEach((k, v) -> {
        if (k != null && v != null && v > 0) bagCopy.put(k, v);
      });
    }
    Map<String, Integer> srcCopy = new LinkedHashMap<>();
    if (sourceStock != null) {
      sourceStock.forEach((k, v) -> {
        if (k != null && v != null && v > 0) srcCopy.put(k, v);
      });
    }
    Map<String, Integer> neededFromSources = new TreeMap<>();
    int targetBatches = Math.min(64, step.batches());
    for (int b = 0; b < targetBatches; b++) {
      Map<String, Integer> batchBag = new LinkedHashMap<>(bagCopy);
      Map<String, Integer> batchSrc = new LinkedHashMap<>(srcCopy);
      Map<String, Integer> batchFetch = new TreeMap<>();
      boolean batchSatisfied = true;
      for (var options : recipe.ingredients()) {
        if (options == null || options.isEmpty()) continue;
        List<String> sorted = new ArrayList<>(options);
        Collections.sort(sorted);
        String chosen = null;
        boolean fromBag = false;
        for (String opt : sorted) {
          if (batchBag.getOrDefault(opt, 0) > 0) {
            chosen = opt;
            fromBag = true;
            break;
          }
        }
        if (chosen == null) {
          for (String opt : sorted) {
            if (batchSrc.getOrDefault(opt, 0) > 0) {
              chosen = opt;
              break;
            }
          }
        }
        if (chosen == null) {
          batchSatisfied = false;
          break;
        }
        if (fromBag) {
          batchBag.put(chosen, batchBag.get(chosen) - 1);
        } else {
          batchSrc.put(chosen, batchSrc.get(chosen) - 1);
          batchFetch.merge(chosen, 1, Math::addExact);
        }
      }
      if (!batchSatisfied) {
        break;
      }
      bagCopy.clear();
      bagCopy.putAll(batchBag);
      srcCopy.clear();
      srcCopy.putAll(batchSrc);
      batchFetch.forEach((k, v) -> neededFromSources.merge(k, v, Math::addExact));
    }
    return Map.copyOf(neededFromSources);
  }

  private static List<DagStep> coalesceSteps(List<DagStep> raw) {
    if (raw.isEmpty()) return List.of();
    List<DagStep> merged = new ArrayList<>();
    for (DagStep s : raw) {
      if (!merged.isEmpty()) {
        DagStep last = merged.get(merged.size() - 1);
        if (last.recipeId().equals(s.recipeId()) && last.needsTable() == s.needsTable()) {
          merged.set(
              merged.size() - 1,
              new DagStep(
                  s.recipeId(),
                  s.outputItem(),
                  Math.addExact(last.batches(), s.batches()),
                  Math.addExact(last.producedTotal(), s.producedTotal()),
                  s.needsTable()));
          continue;
        }
      }
      merged.add(s);
    }
    return List.copyOf(merged);
  }
}
