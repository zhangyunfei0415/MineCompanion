package dev.mibao.companion;

import java.util.*;

/**
 * Bounded inventory simulation; produces ordinary client crafting requests, never items. Upgrades
 * planning to forward-state Dijkstra over target closure and variant matching with MRV + memo.
 */
public final class RecipePlanner {
  public static final String TABLE_ITEM = "minecraft:crafting_table";

  public record Recipe(
      String id, String output, int amount, List<Set<String>> ingredients, boolean table) {}

  public record Plan(
      List<String> batches,
      Map<String, Integer> remaining,
      boolean needsTable,
      Map<String, Integer> consumedStock) {}

  public enum Objective {
    FEWEST_BATCHES,
    LEAST_INITIAL_STOCK
  }

  public enum Status {
    OPTIMAL,
    FEASIBLE_LIMIT,
    IMPOSSIBLE,
    SEARCH_LIMIT
  }

  public record Limits(int maxStates, int maxBatches, long maxMillis) {
    public Limits {
      if (maxStates < 1 || maxBatches < 1 || maxMillis < 1L) {
        throw new IllegalArgumentException("Limits must be positive");
      }
    }

    public Limits(int maxStates, int maxBatches) {
      this(maxStates, maxBatches, 2_000L);
    }

    public static Limits defaults() {
      return new Limits(4096, 128, 2_000L);
    }
  }

  public record Batch(String recipeId, List<String> ingredients, boolean usesTable) {}

  public record Use(String item, int fromInitial, int fromCrafted) {
    public int total() {
      return fromInitial + fromCrafted;
    }
  }

  public record DetailedPlan(
      List<String> batches,
      List<Batch> steps,
      Map<String, Integer> remaining,
      boolean needsTable,
      Map<String, Integer> consumedStock,
      Map<String, Use> uses,
      int totalInitialConsumed) {}

  public record SearchResult(Status status, Optional<DetailedPlan> plan, int expandedStates) {}

  public enum PickStatus {
    FEASIBLE,
    INFEASIBLE,
    UNKNOWN_RECIPE,
    SEARCH_LIMIT
  }

  public record PickResult(PickStatus status, List<String> picks, int statesExplored) {}

  private static final class IndexedRecipe {
    final int index;
    final String id;
    final String output;
    final int amount;
    final boolean table;
    final List<Set<String>> ingredients;
    final List<List<String>> sortedSlots;
    final List<List<String>> uniqueGroups;
    final int uniqueGroupCount;

    IndexedRecipe(int index, Recipe r) {
      this.index = index;
      this.id = r.id();
      this.output = r.output();
      this.amount = r.amount();
      this.table = r.table();
      this.ingredients = r.ingredients();
      var slots = new ArrayList<List<String>>(r.ingredients().size());
      var seen = new LinkedHashMap<String, List<String>>();
      for (var set : r.ingredients()) {
        var list = new ArrayList<>(set);
        Collections.sort(list);
        var immutable = List.copyOf(list);
        slots.add(immutable);
        seen.putIfAbsent(immutable.toString(), immutable);
      }
      this.sortedSlots = List.copyOf(slots);
      this.uniqueGroups = List.copyOf(seen.values());
      this.uniqueGroupCount = this.uniqueGroups.size();
    }
  }

  private record SlotRef(int recipeIdx, int slotIdx) {}

  private record ForwardReachable(boolean[] recipeReachable, Set<String> reachableItems) {}

  private final List<IndexedRecipe> recipes;
  private final Map<String, IndexedRecipe> byId;
  private final Map<String, List<IndexedRecipe>> byOutput;
  private final Map<String, List<SlotRef>> byIngredient;
  private final List<Integer> zeroSlotRecipes;

  public RecipePlanner(List<Recipe> recipes) {
    var sorted = recipes.stream().sorted(Comparator.comparing(Recipe::id)).toList();
    var indexed = new ArrayList<IndexedRecipe>(sorted.size());
    var idMap = new HashMap<String, IndexedRecipe>();
    var outMap = new HashMap<String, List<IndexedRecipe>>();
    var ingMap = new HashMap<String, List<SlotRef>>();
    var zeroSlots = new ArrayList<Integer>();
    for (int i = 0; i < sorted.size(); i++) {
      var ir = new IndexedRecipe(i, sorted.get(i));
      indexed.add(ir);
      idMap.putIfAbsent(ir.id, ir);
      outMap.computeIfAbsent(ir.output, k -> new ArrayList<>()).add(ir);
      if (ir.uniqueGroupCount == 0) {
        zeroSlots.add(i);
      } else {
        for (int g = 0; g < ir.uniqueGroupCount; g++) {
          for (String ing : ir.uniqueGroups.get(g)) {
            ingMap.computeIfAbsent(ing, k -> new ArrayList<>()).add(new SlotRef(i, g));
          }
        }
      }
    }
    this.recipes = List.copyOf(indexed);
    this.byId = Map.copyOf(idMap);
    this.byOutput = Map.copyOf(outMap);
    this.byIngredient = Map.copyOf(ingMap);
    this.zeroSlotRecipes = List.copyOf(zeroSlots);
  }

  private static String namespaceOf(String id) {
    if (id == null) return "";
    int colon = id.indexOf(':');
    return colon > 0 ? id.substring(0, colon) : "minecraft";
  }

  /**
   * Picks the most canonical direct recipe producing {@code goal} for missing-material diagnosis,
   * strictly matching {@code output == goal} and preferring vanilla/same-namespace recipes and
   * standard ingredients over modded salvage recipes (e.g. {@code reliquary:witch_hat -> stick}).
   */
  public Map<String, Integer> diagnoseDirectNeeds(
      String goal, int amount, Map<String, Integer> currentStock) {
    if (goal == null || goal.isBlank() || amount < 1) return Map.of();
    var list = byOutput.get(goal);
    if (list == null || list.isEmpty()) return Map.of();
    Map<String, Integer> stockSafe = currentStock == null ? Map.of() : currentStock;
    String goalNs = namespaceOf(goal);

    IndexedRecipe best = null;
    int bestSameNs = Integer.MAX_VALUE;
    int bestIngPenalty = Integer.MAX_VALUE;
    int bestStockOverlap = Integer.MIN_VALUE;
    int bestBatches = Integer.MAX_VALUE;
    int bestSlots = Integer.MAX_VALUE;
    for (var r : list) {
      if (r.amount < 1 || !goal.equals(r.output)) continue;
      if (isCyclePrunedRecipe(r.id, goal, r.sortedSlots, stockSafe)) continue;
      int sameNs = namespaceOf(r.id).equals(goalNs) ? 0 : 1;
      int ingPenalty = 0;
      int stockOverlap = 0;
      for (var opts : r.sortedSlots) {
        if (opts.isEmpty()) continue;
        boolean hasVanillaOrSameNs = false;
        boolean hasStock = false;
        for (String opt : opts) {
          String ns = namespaceOf(opt);
          if ("minecraft".equals(ns) || goalNs.equals(ns)) hasVanillaOrSameNs = true;
          if (stockSafe.getOrDefault(opt, 0) > 0) hasStock = true;
        }
        if (!hasVanillaOrSameNs) ingPenalty++;
        if (hasStock) stockOverlap++;
      }
      int batches = (amount + r.amount - 1) / r.amount;
      int slots = r.sortedSlots.size();
      boolean better =
          best == null
              || sameNs < bestSameNs
              || (sameNs == bestSameNs && ingPenalty < bestIngPenalty)
              || (sameNs == bestSameNs
                  && ingPenalty == bestIngPenalty
                  && stockOverlap > bestStockOverlap)
              || (sameNs == bestSameNs
                  && ingPenalty == bestIngPenalty
                  && stockOverlap == bestStockOverlap
                  && batches < bestBatches)
              || (sameNs == bestSameNs
                  && ingPenalty == bestIngPenalty
                  && stockOverlap == bestStockOverlap
                  && batches == bestBatches
                  && slots < bestSlots)
              || (sameNs == bestSameNs
                  && ingPenalty == bestIngPenalty
                  && stockOverlap == bestStockOverlap
                  && batches == bestBatches
                  && slots == bestSlots
                  && r.id.compareTo(best.id) < 0);
      if (better) {
        best = r;
        bestSameNs = sameNs;
        bestIngPenalty = ingPenalty;
        bestStockOverlap = stockOverlap;
        bestBatches = batches;
        bestSlots = slots;
      }
    }
    if (best == null) return Map.of();
    Map<String, Integer> needs = new LinkedHashMap<>();
    for (var opts : best.sortedSlots) {
      if (opts.isEmpty()) continue;
      String pick = null;
      int pickRank = Integer.MAX_VALUE;
      for (String opt : opts) {
        int rank =
            (stockSafe.getOrDefault(opt, 0) > 0 ? 0 : 4)
                + ("minecraft".equals(namespaceOf(opt))
                    ? 0
                    : (goalNs.equals(namespaceOf(opt)) ? 1 : 2));
        if (pick == null || rank < pickRank || (rank == pickRank && opt.compareTo(pick) < 0)) {
          pick = opt;
          pickRank = rank;
        }
      }
      if (pick != null) needs.merge(pick, bestBatches, Integer::sum);
    }
    return Map.copyOf(needs);
  }

  public Plan plan(String item, int additional, Map<String, Integer> stock, boolean table) {
    if (additional < 1 || additional > 64) {
      throw new IllegalArgumentException("制作数量须为1..64");
    }
    var res =
        planDetailed(item, additional, stock, table, Objective.FEWEST_BATCHES, Limits.defaults());
    if (res.status() == Status.SEARCH_LIMIT) {
      throw new IllegalArgumentException("配方搜索达到4096步上限，请拆成小任务");
    }
    if (res.plan().isEmpty()) {
      throw new IllegalArgumentException(
          "现有普通材料无法完成整份计划（含工作台、工具和中间材料）；可设置本世界生产补料来源，否则提供材料后重新下令；不自动采矿");
    }
    var d = res.plan().get();
    return new Plan(d.batches(), d.remaining(), d.needsTable(), d.consumedStock());
  }

  public SearchResult planDetailed(
      String target,
      int additional,
      Map<String, Integer> stock,
      boolean initialTable,
      Objective objective,
      Limits limits) {
    if (target == null || stock == null || objective == null || limits == null) {
      throw new IllegalArgumentException("Null planner argument");
    }
    if (additional < 1 || additional > 64) {
      throw new IllegalArgumentException("制作数量须为1..64");
    }

    long deadlineNanos =
        System.nanoTime() + Math.max(50L, limits.maxMillis()) * 1_000_000L;

    // Fast path: prefer direct vanilla / single-recipe plans satisfiable from current stock
    // (including activating a crafting table already present in stock).
    if (objective == Objective.FEWEST_BATCHES) {
      Optional<DetailedPlan> direct =
          tryDirectSingleRecipe(target, additional, stock, initialTable, objective, limits);
      if (direct.isPresent()) {
        return new SearchResult(Status.OPTIMAL, direct, 1);
      }
    }

    ForwardReachable forward = computeForwardReachable(stock, initialTable, deadlineNanos);
    if (forward == null) {
      return new SearchResult(Status.SEARCH_LIMIT, Optional.empty(), 0);
    }
    if (!forward.reachableItems().contains(target)) {
      return new SearchResult(Status.IMPOSSIBLE, Optional.empty(), 0);
    }

    Optional<DetailedPlan> fastFallback =
        tryGoalDirectedPlan(target, additional, stock, initialTable, forward, limits, deadlineNanos);

    Closure closure = buildClosure(target, stock, initialTable, forward, deadlineNanos);
    if (closure == null) {
      if (fastFallback.isPresent()) {
        return new SearchResult(Status.FEASIBLE_LIMIT, fastFallback, 1);
      }
      return new SearchResult(Status.SEARCH_LIMIT, Optional.empty(), 0);
    }
    if (closure.targetIndex < 0 || closure.candidateRecipes.isEmpty()) {
      if (fastFallback.isPresent()) {
        return new SearchResult(Status.FEASIBLE_LIMIT, fastFallback, 1);
      }
      return new SearchResult(Status.IMPOSSIBLE, Optional.empty(), 0);
    }

    int nItems = closure.items.length;
    int[] startStock = new int[nItems];
    int[] startInit = new int[nItems];
    for (int i = 0; i < nItems; i++) {
      int q = Math.max(0, stock.getOrDefault(closure.items[i], 0));
      startStock[i] = q;
      startInit[i] = q;
    }
    int goalStock = startStock[closure.targetIndex] + additional;

    var startNode =
        new SearchNode(
            0,
            startStock,
            startInit,
            initialTable,
            false,
            0,
            0,
            -1,
            null,
            null,
            false);
    var nodes = new ArrayList<SearchNode>();
    nodes.add(startNode);
    var bestCost = new HashMap<StateKey, long[]>();
    bestCost.put(startNode.key(), new long[] {0L, 0L});

    var pq =
        new PriorityQueue<Integer>(
            Comparator.<Integer>comparingLong(idx -> primaryCost(nodes.get(idx), objective))
                .thenComparingLong(idx -> secondaryCost(nodes.get(idx), objective))
                .thenComparingInt(idx -> nodes.get(idx).batches)
                .thenComparingInt(idx -> idx));
    pq.add(0);

    SearchNode incumbent = null;
    int expanded = 0;
    int[] workBudget = {Math.max(4096, limits.maxStates() * 8)};
    boolean[] truncated = {false};

    while (!pq.isEmpty()) {
      int curIdx = pq.poll();
      SearchNode cur = nodes.get(curIdx);
      long[] recorded = bestCost.get(cur.key());
      if (recorded != null
          && compareCost(
                  cur.batches, cur.initConsumed, (int) recorded[0], (int) recorded[1], objective)
              > 0) {
        continue;
      }

      if (cur.stock[closure.targetIndex] >= goalStock) {
        return new SearchResult(
            Status.OPTIMAL,
            Optional.of(replayPlan(cur, nodes, closure, stock)),
            expanded);
      }
      if (expanded >= limits.maxStates()
          || workBudget[0] <= 0
          || ((expanded & 63) == 0 && System.nanoTime() >= deadlineNanos)) {
        return finishWithFallback(incumbent, fastFallback, nodes, closure, stock, objective, expanded);
      }
      expanded++;

      if (objective == Objective.FEWEST_BATCHES
          && fastFallback.isPresent()
          && cur.batches >= fastFallback.get().batches().size()) {
        continue;
      }

      // Transition 1: activate crafting table if needed and available.
      if (!cur.tableActive && closure.tableIndex >= 0 && cur.stock[closure.tableIndex] > 0) {
        int[] ns = cur.stock.clone();
        int[] ni = cur.initLeft.clone();
        int craftedTables = ns[closure.tableIndex] - ni[closure.tableIndex];
        int fromInit = craftedTables > 0 ? 0 : (ni[closure.tableIndex] > 0 ? 1 : 0);
        ni[closure.tableIndex] -= fromInit;
        ns[closure.tableIndex] -= 1;
        int newInitConsumed = cur.initConsumed + fromInit;
        var next =
            new SearchNode(
                nodes.size(),
                ns,
                ni,
                true,
                true,
                cur.batches,
                newInitConsumed,
                curIdx,
                null,
                null,
                true);
        incumbent = enqueueIfImproved(next, nodes, bestCost, pq, closure, goalStock, objective, incumbent);
      }

      if (cur.batches >= limits.maxBatches()) {
        truncated[0] = true;
        continue;
      }

      // Transition 2: execute one crafting batch from relevant recipes.
      for (int[] recData : closure.recipeSlotOptions) {
        if (workBudget[0] <= 0) {
          truncated[0] = true;
          break;
        }
        int rIdx = recData[0];
        IndexedRecipe r = recipes.get(rIdx);
        if (r.table && !cur.tableActive) continue;
        int outIdx = closure.itemToIndex.get(r.output);
        if (r.output.equals(target) && cur.stock[outIdx] >= goalStock) continue;

        List<int[]> assignments =
            findDistinctAssignments(closure, rIdx, cur.stock, workBudget, truncated);
        for (int[] chosenItems : assignments) {
          int[] ns = cur.stock.clone();
          int[] ni = cur.initLeft.clone();
          int extraInit = 0;
          boolean valid = true;
          for (int itemIdx : chosenItems) {
            if (ns[itemIdx] <= 0) {
              valid = false;
              break;
            }
            int craftedAvail = ns[itemIdx] - ni[itemIdx];
            if (craftedAvail <= 0 && ni[itemIdx] > 0) {
              ni[itemIdx]--;
              extraInit++;
            }
            ns[itemIdx]--;
          }
          if (!valid) continue;
          ns[outIdx] += r.amount;

          // Cap irrelevant intermediate over-stock so cyclic surplus cannot inflate indefinitely.
          if (ns[outIdx] > 128 && outIdx != closure.targetIndex) {
            truncated[0] = true;
            continue;
          }

          int newBatches = cur.batches + 1;
          int newInitConsumed = cur.initConsumed + extraInit;
          var next =
              new SearchNode(
                  nodes.size(),
                  ns,
                  ni,
                  cur.tableActive,
                  cur.needsTable,
                  newBatches,
                  newInitConsumed,
                  curIdx,
                  r,
                  chosenItems,
                  false);
          incumbent =
              enqueueIfImproved(next, nodes, bestCost, pq, closure, goalStock, objective, incumbent);
        }
      }
      if (workBudget[0] <= 0) {
        return finishWithFallback(incumbent, fastFallback, nodes, closure, stock, objective, expanded);
      }
    }

    if (incumbent != null) {
      return new SearchResult(
          Status.OPTIMAL, Optional.of(replayPlan(incumbent, nodes, closure, stock)), expanded);
    }
    if (fastFallback.isPresent()) {
      return new SearchResult(Status.FEASIBLE_LIMIT, fastFallback, expanded);
    }
    return new SearchResult(
        truncated[0] ? Status.SEARCH_LIMIT : Status.IMPOSSIBLE, Optional.empty(), expanded);
  }

  private static SearchResult finishWithFallback(
      SearchNode incumbent,
      Optional<DetailedPlan> fastFallback,
      List<SearchNode> nodes,
      Closure closure,
      Map<String, Integer> stock,
      Objective objective,
      int expanded) {
    if (incumbent != null) {
      DetailedPlan incPlan = replayPlan(incumbent, nodes, closure, stock);
      if (fastFallback.isPresent()
          && compareCost(
                  fastFallback.get().batches().size(),
                  fastFallback.get().totalInitialConsumed(),
                  incPlan.batches().size(),
                  incPlan.totalInitialConsumed(),
                  objective)
              < 0) {
        return new SearchResult(Status.FEASIBLE_LIMIT, fastFallback, expanded);
      }
      return new SearchResult(Status.FEASIBLE_LIMIT, Optional.of(incPlan), expanded);
    }
    if (fastFallback.isPresent()) {
      return new SearchResult(Status.FEASIBLE_LIMIT, fastFallback, expanded);
    }
    return new SearchResult(Status.SEARCH_LIMIT, Optional.empty(), expanded);
  }

  /**
   * Ingredient item ids (non-empty ingredients, recipe order) for the first of {@code batches}
   * (recipe ids in execution order) that keep every later batch craftable from {@code stock} plus
   * earlier outputs. Empty list: the remaining batches are not feasible. Null: unknown recipe or
   * the bounded search could not decide.
   */
  public List<String> firstBatchPicks(List<String> batches, Map<String, Integer> stock) {
    PickResult res = firstBatchPicksDetailed(batches, stock);
    return switch (res.status()) {
      case FEASIBLE -> res.picks();
      case INFEASIBLE -> List.of();
      case UNKNOWN_RECIPE, SEARCH_LIMIT -> null;
    };
  }

  public PickResult firstBatchPicksDetailed(List<String> batches, Map<String, Integer> stock) {
    if (batches == null || batches.isEmpty() || stock == null) {
      return new PickResult(PickStatus.UNKNOWN_RECIPE, List.of(), 0);
    }
    var planRecipes = new IndexedRecipe[batches.size()];
    for (int i = 0; i < batches.size(); i++) {
      var r = byId.get(batches.get(i));
      if (r == null) return new PickResult(PickStatus.UNKNOWN_RECIPE, List.of(), 0);
      planRecipes[i] = r;
    }

    // Build compact item universe for these batches + stock.
    var items = new ArrayList<String>();
    var idxMap = new HashMap<String, Integer>();
    for (var r : planRecipes) {
      idxMap.computeIfAbsent(
          r.output,
          k -> {
            items.add(k);
            return items.size() - 1;
          });
      for (var opts : r.sortedSlots) {
        for (String s : opts) {
          idxMap.computeIfAbsent(
              s,
              k -> {
                items.add(k);
                return items.size() - 1;
              });
        }
      }
    }
    int[] curStock = new int[items.size()];
    for (int i = 0; i < items.size(); i++) {
      curStock[i] = Math.max(0, stock.getOrDefault(items.get(i), 0));
    }

    int[][][] slotOptions = new int[planRecipes.length][][];
    for (int b = 0; b < planRecipes.length; b++) {
      var r = planRecipes[b];
      slotOptions[b] = new int[r.sortedSlots.size()][];
      for (int s = 0; s < r.sortedSlots.size(); s++) {
        var opts = r.sortedSlots.get(s);
        slotOptions[b][s] = new int[opts.size()];
        for (int k = 0; k < opts.size(); k++) {
          slotOptions[b][s][k] = idxMap.get(opts.get(k));
        }
      }
    }

    int[] outIdx = new int[planRecipes.length];
    int[] outAmt = new int[planRecipes.length];
    for (int b = 0; b < planRecipes.length; b++) {
      outIdx[b] = idxMap.get(planRecipes[b].output);
      outAmt[b] = planRecipes[b].amount;
    }

    int[] firstBatchSlots = new int[slotOptions[0].length];
    Arrays.fill(firstBatchSlots, -1);
    var solver =
        new PickSolver(
            slotOptions, outIdx, outAmt, curStock, firstBatchSlots, 4096);
    try {
      boolean ok = solver.solveBatch(0);
      if (!ok) return new PickResult(PickStatus.INFEASIBLE, List.of(), solver.states);
      var picks = new ArrayList<String>(firstBatchSlots.length);
      for (int itemId : firstBatchSlots) picks.add(items.get(itemId));
      return new PickResult(PickStatus.FEASIBLE, List.copyOf(picks), solver.states);
    } catch (BudgetException e) {
      return new PickResult(PickStatus.SEARCH_LIMIT, List.of(), solver.states);
    }
  }

  private static final class BudgetException extends RuntimeException {}

  private static final class PickSolver {
    final int[][][] slotOptions;
    final int[] outIdx;
    final int[] outAmt;
    final int[] stock;
    final int[] firstBatchPicks;
    final int budget;
    final Set<FailedKey> failedStates = new HashSet<>();
    int states;

    PickSolver(
        int[][][] slotOptions,
        int[] outIdx,
        int[] outAmt,
        int[] stock,
        int[] firstBatchPicks,
        int budget) {
      this.slotOptions = slotOptions;
      this.outIdx = outIdx;
      this.outAmt = outAmt;
      this.stock = stock;
      this.firstBatchPicks = firstBatchPicks;
      this.budget = budget;
    }

    boolean solveBatch(int batch) {
      if (++states > budget) throw new BudgetException();
      if (batch == slotOptions.length) return true;
      var key = new FailedKey(batch, stock.clone());
      if (failedStates.contains(key)) return false;

      int slotCount = slotOptions[batch].length;
      int[] assigned = new int[slotCount];
      Arrays.fill(assigned, -1);
      boolean ok = assignSlotMrv(batch, assigned, 0);
      if (!ok) {
        failedStates.add(key);
      }
      return ok;
    }

    private boolean assignSlotMrv(int batch, int[] assigned, int filled) {
      if (++states > budget) throw new BudgetException();
      int[][] slots = slotOptions[batch];
      if (filled == slots.length) {
        if (batch == 0) {
          System.arraycopy(assigned, 0, firstBatchPicks, 0, assigned.length);
        }
        stock[outIdx[batch]] += outAmt[batch];
        boolean ok = solveBatch(batch + 1);
        stock[outIdx[batch]] -= outAmt[batch];
        return ok;
      }

      // Pick unassigned slot with fewest currently in-stock candidates (MRV).
      int bestSlot = -1;
      int bestAvail = Integer.MAX_VALUE;
      for (int s = 0; s < slots.length; s++) {
        if (assigned[s] != -1) continue;
        int avail = 0;
        for (int opt : slots[s]) {
          if (stock[opt] > 0) avail++;
        }
        if (avail == 0) return false;
        if (avail < bestAvail) {
          bestAvail = avail;
          bestSlot = s;
          if (avail == 1) break;
        }
      }

      // Symmetry breaking: enforce non-decreasing item index across identical unassigned/assigned slots.
      int minOpt = -1;
      int maxOpt = Integer.MAX_VALUE;
      for (int s = 0; s < slots.length; s++) {
        if (assigned[s] == -1 || !Arrays.equals(slots[s], slots[bestSlot])) continue;
        if (s < bestSlot) minOpt = Math.max(minOpt, assigned[s]);
        else if (s > bestSlot) maxOpt = Math.min(maxOpt, assigned[s]);
      }

      for (int opt : slots[bestSlot]) {
        if (opt < minOpt || opt > maxOpt || stock[opt] <= 0) continue;
        stock[opt]--;
        assigned[bestSlot] = opt;
        if (assignSlotMrv(batch, assigned, filled + 1)) return true;
        assigned[bestSlot] = -1;
        stock[opt]++;
      }
      return false;
    }
  }

  private record FailedKey(int batch, int[] stock) {
    @Override
    public boolean equals(Object o) {
      return o instanceof FailedKey k && batch == k.batch && Arrays.equals(stock, k.stock);
    }

    @Override
    public int hashCode() {
      return 31 * batch + Arrays.hashCode(stock);
    }
  }

  private record StateKey(int[] stock, int[] initLeft, boolean tableActive) {
    @Override
    public boolean equals(Object o) {
      return o instanceof StateKey k
          && tableActive == k.tableActive
          && Arrays.equals(stock, k.stock)
          && Arrays.equals(initLeft, k.initLeft);
    }

    @Override
    public int hashCode() {
      int h = Boolean.hashCode(tableActive);
      h = 31 * h + Arrays.hashCode(stock);
      h = 31 * h + Arrays.hashCode(initLeft);
      return h;
    }
  }

  private record SearchNode(
      int index,
      int[] stock,
      int[] initLeft,
      boolean tableActive,
      boolean needsTable,
      int batches,
      int initConsumed,
      int parentIdx,
      IndexedRecipe recipe,
      int[] chosenItems,
      boolean activatedTable) {
    StateKey key() {
      return new StateKey(stock, initLeft, tableActive);
    }
  }

  private static final class Closure {
    final String[] items;
    final Map<String, Integer> itemToIndex;
    final int targetIndex;
    final int tableIndex;
    final List<Integer> candidateRecipes;
    final int[][] recipeSlotOptions; // [candidatePos] -> [rIdx], per-recipe options in slotItemIds
    final int[][][] slotItemIds;

    Closure(
        String[] items,
        Map<String, Integer> itemToIndex,
        int targetIndex,
        int tableIndex,
        List<Integer> candidateRecipes,
        int[][] recipeSlotOptions,
        int[][][] slotItemIds) {
      this.items = items;
      this.itemToIndex = itemToIndex;
      this.targetIndex = targetIndex;
      this.tableIndex = tableIndex;
      this.candidateRecipes = candidateRecipes;
      this.recipeSlotOptions = recipeSlotOptions;
      this.slotItemIds = slotItemIds;
    }
  }

  static boolean isCyclePrunedRecipe(
      String recipeId, String target, List<List<String>> sortedSlots, Map<String, Integer> stock) {
    if (recipeId == null || recipeId.isEmpty()) return false;
    String lower = recipeId.toLowerCase(Locale.ROOT);
    int colon = lower.indexOf(':');
    String ns = colon >= 0 ? lower.substring(0, colon) : "";
    boolean cyclicFamily =
        (ns.equals("allthecompressed") && lower.contains("decompress"))
            || ns.equals("compressium")
            || ns.equals("compactblocks")
            || (ns.equals("utilitarian")
                && (lower.endsWith("_to_block") || lower.contains("uncompress")));
    if (!cyclicFamily) return false;
    if (target != null && !ns.isEmpty() && target.startsWith(ns + ":")) return false;
    for (var opts : sortedSlots) {
      for (String ing : opts) {
        if (!ing.startsWith("minecraft:") && stock.getOrDefault(ing, 0) > 0) return false;
      }
    }
    return true;
  }

  private ForwardReachable computeForwardReachable(
      Map<String, Integer> stock, boolean initialTable, long deadlineNanos) {
    boolean[] recipeReachable = new boolean[recipes.size()];
    Set<String> reachableItems = new HashSet<>();
    ArrayDeque<String> queue = new ArrayDeque<>();
    Map<Integer, boolean[]> slotSat = new HashMap<>();
    Map<Integer, Integer> remainingSlots = new HashMap<>();
    List<Integer> pendingTableRecipes = new ArrayList<>();
    boolean tableAvailable = initialTable || stock.getOrDefault(TABLE_ITEM, 0) > 0;

    for (int rIdx : zeroSlotRecipes) {
      IndexedRecipe r = recipes.get(rIdx);
      if (r.amount < 1) continue;
      if (!r.table || tableAvailable) {
        recipeReachable[rIdx] = true;
        if (reachableItems.add(r.output)) queue.add(r.output);
        if (r.output.equals(TABLE_ITEM)) tableAvailable = true;
      } else {
        pendingTableRecipes.add(rIdx);
      }
    }

    for (var e : stock.entrySet()) {
      if (e.getValue() != null && e.getValue() > 0 && reachableItems.add(e.getKey())) {
        queue.add(e.getKey());
      }
    }

    int ops = 0;
    while (!queue.isEmpty()) {
      if ((++ops & 255) == 0 && System.nanoTime() >= deadlineNanos) return null;
      String item = queue.removeFirst();
      var refs = byIngredient.get(item);
      if (refs == null) continue;
      for (SlotRef ref : refs) {
        int rIdx = ref.recipeIdx();
        if (recipeReachable[rIdx]) continue;
        IndexedRecipe r = recipes.get(rIdx);
        if (r.amount < 1) continue;
        boolean[] sat =
            slotSat.computeIfAbsent(rIdx, k -> new boolean[recipes.get(k).uniqueGroupCount]);
        if (sat[ref.slotIdx()]) continue;
        sat[ref.slotIdx()] = true;
        int left = remainingSlots.getOrDefault(rIdx, r.uniqueGroupCount) - 1;
        remainingSlots.put(rIdx, left);
        if (left == 0) {
          if (!r.table || tableAvailable) {
            recipeReachable[rIdx] = true;
            if (reachableItems.add(r.output)) queue.add(r.output);
            if (r.output.equals(TABLE_ITEM) && !tableAvailable) {
              tableAvailable = true;
              for (int pendingIdx : pendingTableRecipes) {
                if (recipeReachable[pendingIdx]) continue;
                recipeReachable[pendingIdx] = true;
                IndexedRecipe pr = recipes.get(pendingIdx);
                if (reachableItems.add(pr.output)) queue.add(pr.output);
              }
              pendingTableRecipes.clear();
            }
          } else {
            pendingTableRecipes.add(rIdx);
          }
        }
      }
    }
    return new ForwardReachable(recipeReachable, reachableItems);
  }

  private static boolean isRedundantSameTagConversion(
      IndexedRecipe r, Set<String> parentOpts, Set<String> reachableItems) {
    if (parentOpts == null || parentOpts.size() <= 1) return false;
    if (r.sortedSlots.size() != 1 || r.amount > 1) return false;
    for (String ing : r.sortedSlots.get(0)) {
      if (reachableItems.contains(ing) && parentOpts.contains(ing)) {
        return true;
      }
    }
    return false;
  }

  private static int comparePreferredOption(String a, String b, Map<String, Integer> avail) {
    int cmpStock = Integer.compare(avail.getOrDefault(b, 0), avail.getOrDefault(a, 0));
    if (cmpStock != 0) return cmpStock;
    int cmpNs = Integer.compare(a.startsWith("minecraft:") ? 0 : 1, b.startsWith("minecraft:") ? 0 : 1);
    if (cmpNs != 0) return cmpNs;
    return a.compareTo(b);
  }

  private Optional<DetailedPlan> tryDirectSingleRecipe(
      String target,
      int additional,
      Map<String, Integer> stock,
      boolean initialTable,
      Objective objective,
      Limits limits) {
    var list = byOutput.get(target);
    if (list == null || list.isEmpty()) return Optional.empty();
    boolean hasStockTable = stock.getOrDefault(TABLE_ITEM, 0) > 0;
    var candidates = new ArrayList<>(list);
    candidates.sort(
        Comparator.comparingInt((IndexedRecipe r) -> r.id.startsWith("minecraft:") ? 0 : 1)
            .thenComparingInt(r -> r.table ? 1 : 0)
            .thenComparingInt(r -> r.sortedSlots.size())
            .thenComparing(r -> r.id));

    DetailedPlan best = null;
    IndexedRecipe bestRecipe = null;
    for (var r : candidates) {
      if (r.amount < 1) continue;
      if (r.table && !initialTable && !hasStockTable) continue;
      if (isCyclePrunedRecipe(r.id, target, r.sortedSlots, stock)) continue;
      int batchesNeeded = (additional + r.amount - 1) / r.amount;
      if (batchesNeeded < 1 || batchesNeeded > limits.maxBatches()) continue;
      boolean activateTableFromStock = r.table && !initialTable;
      if (batchesNeeded + (activateTableFromStock ? 1 : 0) > limits.maxStates()) continue;

      Map<String, Integer> avail = new HashMap<>(stock);
      Map<String, Integer> consumed = new HashMap<>();
      if (activateTableFromStock) {
        if (avail.getOrDefault(TABLE_ITEM, 0) < 1) continue;
        avail.put(TABLE_ITEM, avail.get(TABLE_ITEM) - 1);
        consumed.merge(TABLE_ITEM, 1, Integer::sum);
      }
      List<String> batchIds = new ArrayList<>(batchesNeeded);
      List<Batch> steps = new ArrayList<>(batchesNeeded);
      boolean ok = true;
      for (int b = 0; b < batchesNeeded && ok; b++) {
        int slotCount = r.sortedSlots.size();
        String[] picked = new String[slotCount];
        boolean[] doneSlot = new boolean[slotCount];
        for (int filled = 0; filled < slotCount; filled++) {
          int bestSlot = -1;
          int bestAvailOpts = Integer.MAX_VALUE;
          for (int s = 0; s < slotCount; s++) {
            if (doneSlot[s]) continue;
            int countOpts = 0;
            for (String ing : r.sortedSlots.get(s)) {
              if (avail.getOrDefault(ing, 0) > 0) countOpts++;
            }
            if (countOpts == 0) {
              ok = false;
              break;
            }
            if (countOpts < bestAvailOpts) {
              bestAvailOpts = countOpts;
              bestSlot = s;
              if (countOpts == 1) break;
            }
          }
          if (!ok || bestSlot < 0) break;
          String chosen = null;
          for (String ing : r.sortedSlots.get(bestSlot)) {
            if (avail.getOrDefault(ing, 0) <= 0) continue;
            if (chosen == null || comparePreferredOption(ing, chosen, avail) < 0) {
              chosen = ing;
            }
          }
          if (chosen == null) {
            ok = false;
            break;
          }
          avail.put(chosen, avail.get(chosen) - 1);
          consumed.merge(chosen, 1, Integer::sum);
          picked[bestSlot] = chosen;
          doneSlot[bestSlot] = true;
        }
        if (ok) {
          batchIds.add(r.id);
          steps.add(new Batch(r.id, List.of(picked), r.table));
        }
      }
      if (!ok) continue;
      Map<String, Integer> rem = new LinkedHashMap<>();
      for (var e : avail.entrySet())
        if (e.getValue() > 0 || stock.containsKey(e.getKey())) rem.put(e.getKey(), e.getValue());
      rem.merge(target, batchesNeeded * r.amount, Integer::sum);
      Map<String, Use> uses = new LinkedHashMap<>();
      int totalInit = 0;
      for (var e : consumed.entrySet()) {
        uses.put(e.getKey(), new Use(e.getKey(), e.getValue(), 0));
        totalInit += e.getValue();
      }
      DetailedPlan candPlan =
          new DetailedPlan(
              List.copyOf(batchIds),
              List.copyOf(steps),
              Collections.unmodifiableMap(rem),
              activateTableFromStock,
              Collections.unmodifiableMap(consumed),
              Collections.unmodifiableMap(uses),
              totalInit);
      if (best == null
          || compareCost(
                  candPlan.batches().size(),
                  candPlan.totalInitialConsumed(),
                  best.batches().size(),
                  best.totalInitialConsumed(),
                  objective)
              < 0
          || (compareCost(
                  candPlan.batches().size(),
                  candPlan.totalInitialConsumed(),
                  best.batches().size(),
                  best.totalInitialConsumed(),
                  objective)
              == 0
              && compareDirectTie(r, bestRecipe) < 0)) {
        best = candPlan;
        bestRecipe = r;
      }
    }
    return Optional.ofNullable(best);
  }

  private static int compareDirectTie(IndexedRecipe a, IndexedRecipe b) {
    int c = Integer.compare(a.id.startsWith("minecraft:") ? 0 : 1, b.id.startsWith("minecraft:") ? 0 : 1);
    if (c != 0) return c;
    c = Integer.compare(a.table ? 1 : 0, b.table ? 1 : 0);
    if (c != 0) return c;
    c = Integer.compare(a.sortedSlots.size(), b.sortedSlots.size());
    if (c != 0) return c;
    return a.id.compareTo(b.id);
  }

  private Optional<DetailedPlan> tryGoalDirectedPlan(
      String target,
      int additional,
      Map<String, Integer> stock,
      boolean initialTable,
      ForwardReachable forward,
      Limits limits,
      long deadlineNanos) {
    final int maxDepth = 6;
    final int maxNodes = Math.min(256, limits.maxStates());
    int[] nodesUsed = {0};

    class BackSolver {
      boolean produceItem(
          String goal,
          int needed,
          Set<String> parentOpts,
          Map<String, Integer> avail,
          boolean[] tableActive,
          List<String> outBatches,
          Set<String> visiting,
          int depth) {
        if (needed <= 0) return true;
        if (depth > maxDepth || ++nodesUsed[0] > maxNodes || System.nanoTime() >= deadlineNanos) {
          return false;
        }
        if (avail.getOrDefault(goal, 0) >= needed) return true;
        if (visiting.contains(goal)) return false;
        var rawRecipes = byOutput.get(goal);
        if (rawRecipes == null || rawRecipes.isEmpty()) return false;

        List<IndexedRecipe> cands = new ArrayList<>();
        for (var r : rawRecipes) {
          if (r.amount < 1 || !forward.recipeReachable()[r.index]) continue;
          if (isCyclePrunedRecipe(r.id, target, r.sortedSlots, stock)) continue;
          if (!goal.equals(target)
              && !goal.equals(TABLE_ITEM)
              && isRedundantSameTagConversion(r, parentOpts, forward.reachableItems())) continue;
          cands.add(r);
        }
        cands.sort(
            Comparator.comparingInt((IndexedRecipe r) -> r.id.startsWith("minecraft:") ? 0 : 1)
                .thenComparingInt(r -> (r.table && !tableActive[0]) ? 1 : 0)
                .thenComparingInt(r -> r.sortedSlots.size())
                .thenComparingInt(r -> -r.amount)
                .thenComparing(r -> r.id));

        int tried = 0;
        for (var r : cands) {
          if (tried >= 8 || nodesUsed[0] > maxNodes || System.nanoTime() >= deadlineNanos) break;
          tried++;
          Map<String, Integer> snapAvail = new HashMap<>(avail);
          boolean[] snapTable = {tableActive[0]};
          List<String> snapBatches = new ArrayList<>(outBatches);
          visiting.add(goal);
          boolean ok = true;
          int deficit = needed - snapAvail.getOrDefault(goal, 0);
          int batchesNeeded = (deficit + r.amount - 1) / r.amount;
          if (snapBatches.size() + batchesNeeded > limits.maxBatches()) {
            ok = false;
          }
          for (int b = 0; b < batchesNeeded && ok; b++) {
            if (r.table && !snapTable[0]) {
              if (snapAvail.getOrDefault(TABLE_ITEM, 0) <= 0) {
                if (!produceItem(
                    TABLE_ITEM, 1, null, snapAvail, snapTable, snapBatches, visiting, depth + 1)) {
                  ok = false;
                  break;
                }
              }
              int tCount = snapAvail.getOrDefault(TABLE_ITEM, 0);
              if (tCount <= 0) {
                ok = false;
                break;
              }
              snapAvail.put(TABLE_ITEM, tCount - 1);
              snapTable[0] = true;
            }
            // Reserve/craft ingredients for one batch of r: prefer already in-stock variants first.
            List<Integer> missingSlots = new ArrayList<>();
            List<String> chosenNow = new ArrayList<>();
            for (int s = 0; s < r.sortedSlots.size(); s++) {
              String pick = null;
              for (String opt : r.sortedSlots.get(s)) {
                if (snapAvail.getOrDefault(opt, 0) <= 0) continue;
                if (pick == null || comparePreferredOption(opt, pick, snapAvail) < 0) pick = opt;
              }
              if (pick != null) {
                snapAvail.put(pick, snapAvail.get(pick) - 1);
                chosenNow.add(pick);
              } else {
                missingSlots.add(s);
              }
            }
            for (int s : missingSlots) {
              var opts = r.sortedSlots.get(s);
              var optSet = r.ingredients.get(s);
              // Re-check stock first (an earlier missing slot may have crafted extra items).
              String stocked = null;
              for (String opt : opts) {
                if (snapAvail.getOrDefault(opt, 0) <= 0) continue;
                if (stocked == null || comparePreferredOption(opt, stocked, snapAvail) < 0) {
                  stocked = opt;
                }
              }
              if (stocked != null) {
                snapAvail.put(stocked, snapAvail.get(stocked) - 1);
                continue;
              }
              List<String> subCands = new ArrayList<>();
              for (String opt : opts) {
                if (forward.reachableItems().contains(opt)
                    && byOutput.containsKey(opt)
                    && !visiting.contains(opt)) {
                  subCands.add(opt);
                }
              }
              subCands.sort((a, b2) -> {
                int na = a.startsWith("minecraft:") ? 0 : 1;
                int nb = b2.startsWith("minecraft:") ? 0 : 1;
                return na != nb ? Integer.compare(na, nb) : a.compareTo(b2);
              });
              boolean slotOk = false;
              int subTried = 0;
              for (String opt : subCands) {
                if (subTried >= 6) break;
                subTried++;
                Map<String, Integer> subAvail = new HashMap<>(snapAvail);
                boolean[] subTable = {snapTable[0]};
                List<String> subBatches = new ArrayList<>(snapBatches);
                if (produceItem(
                    opt, 1, optSet, subAvail, subTable, subBatches, visiting, depth + 1)) {
                  if (subAvail.getOrDefault(opt, 0) > 0) {
                    subAvail.put(opt, subAvail.get(opt) - 1);
                    snapAvail = subAvail;
                    snapTable[0] = subTable[0];
                    snapBatches = subBatches;
                    slotOk = true;
                    break;
                  }
                }
              }
              if (!slotOk) {
                ok = false;
                break;
              }
            }
            if (!ok) break;
            snapAvail.merge(r.output, r.amount, Integer::sum);
            snapBatches.add(r.id);
            if (snapBatches.size() > limits.maxBatches()) {
              ok = false;
              break;
            }
          }
          visiting.remove(goal);
          if (ok && snapAvail.getOrDefault(goal, 0) >= needed) {
            avail.clear();
            avail.putAll(snapAvail);
            tableActive[0] = snapTable[0];
            outBatches.clear();
            outBatches.addAll(snapBatches);
            return true;
          }
        }
        return false;
      }
    }

    Map<String, Integer> avail = new HashMap<>();
    for (var e : stock.entrySet()) {
      if (e.getValue() != null && e.getValue() > 0) avail.put(e.getKey(), e.getValue());
    }
    boolean[] tableActive = {initialTable};
    List<String> batches = new ArrayList<>();
    int goalStock = avail.getOrDefault(target, 0) + additional;
    if (!new BackSolver()
        .produceItem(target, goalStock, null, avail, tableActive, batches, new HashSet<>(), 0)) {
      return Optional.empty();
    }
    Optional<DetailedPlan> replayed =
        verifyAndReplayPlan(batches, target, additional, stock, initialTable, limits);
    if (replayed.isPresent()
        && replayed.get().batches().size() + (replayed.get().needsTable() ? 1 : 0)
            > limits.maxStates()) {
      return Optional.empty();
    }
    return replayed;
  }

  private Optional<DetailedPlan> verifyAndReplayPlan(
      List<String> batchIds,
      String target,
      int additional,
      Map<String, Integer> initialStock,
      boolean initialTable,
      Limits limits) {
    if (batchIds.isEmpty() || batchIds.size() > limits.maxBatches()) return Optional.empty();
    var simInit = new HashMap<String, Integer>();
    for (var e : initialStock.entrySet()) {
      if (e.getValue() != null && e.getValue() > 0) simInit.put(e.getKey(), e.getValue());
    }
    var simCrafted = new HashMap<String, Integer>();
    var usedInit = new HashMap<String, Integer>();
    var usedCrafted = new HashMap<String, Integer>();
    var steps = new ArrayList<Batch>(batchIds.size());
    boolean tableActive = initialTable;
    boolean needsTable = false;

    for (String id : batchIds) {
      var r = byId.get(id);
      if (r == null || r.amount < 1) return Optional.empty();
      if (r.table && !tableActive) {
        int tableAvail =
            simInit.getOrDefault(TABLE_ITEM, 0) + simCrafted.getOrDefault(TABLE_ITEM, 0);
        if (tableAvail < 1) return Optional.empty();
        consumeTracked(TABLE_ITEM, simInit, simCrafted, usedInit, usedCrafted);
        tableActive = true;
        needsTable = true;
      }
      int slotCount = r.sortedSlots.size();
      String[] picked = new String[slotCount];
      boolean[] done = new boolean[slotCount];
      for (int filled = 0; filled < slotCount; filled++) {
        int bestSlot = -1;
        int bestAvail = Integer.MAX_VALUE;
        for (int s = 0; s < slotCount; s++) {
          if (done[s]) continue;
          int cnt = 0;
          for (String opt : r.sortedSlots.get(s)) {
            if (simInit.getOrDefault(opt, 0) + simCrafted.getOrDefault(opt, 0) > 0) cnt++;
          }
          if (cnt == 0) return Optional.empty();
          if (cnt < bestAvail) {
            bestAvail = cnt;
            bestSlot = s;
            if (cnt == 1) break;
          }
        }
        String chosen = null;
        int bestScore = Integer.MIN_VALUE;
        for (String opt : r.sortedSlots.get(bestSlot)) {
          int cAvail = simCrafted.getOrDefault(opt, 0);
          int iAvail = simInit.getOrDefault(opt, 0);
          int tot = cAvail + iAvail;
          if (tot <= 0) continue;
          int score = (cAvail > 0 ? 1_000_000 : 0) + (opt.startsWith("minecraft:") ? 100_000 : 0) + tot;
          if (chosen == null || score > bestScore || (score == bestScore && opt.compareTo(chosen) < 0)) {
            chosen = opt;
            bestScore = score;
          }
        }
        if (chosen == null) return Optional.empty();
        consumeTracked(chosen, simInit, simCrafted, usedInit, usedCrafted);
        picked[bestSlot] = chosen;
        done[bestSlot] = true;
      }
      simCrafted.merge(r.output, r.amount, Integer::sum);
      steps.add(new Batch(r.id, List.of(picked), r.table));
    }

    int finalTarget =
        simInit.getOrDefault(target, 0) + simCrafted.getOrDefault(target, 0);
    if (finalTarget < Math.max(0, initialStock.getOrDefault(target, 0)) + additional) {
      return Optional.empty();
    }
    var remaining = new HashMap<String, Integer>();
    for (var e : simInit.entrySet()) {
      if (e.getValue() > 0 || initialStock.containsKey(e.getKey())) {
        remaining.merge(e.getKey(), e.getValue(), Integer::sum);
      }
    }
    for (var e : simCrafted.entrySet()) {
      remaining.merge(e.getKey(), e.getValue(), Integer::sum);
    }
    var consumed = new HashMap<String, Integer>();
    int totalInit = 0;
    for (var e : usedInit.entrySet()) {
      if (e.getValue() > 0) {
        consumed.put(e.getKey(), e.getValue());
        totalInit += e.getValue();
      }
    }
    var uses = new HashMap<String, Use>();
    var allUsed = new HashSet<String>(usedInit.keySet());
    allUsed.addAll(usedCrafted.keySet());
    for (String item : allUsed) {
      uses.put(
          item,
          new Use(item, usedInit.getOrDefault(item, 0), usedCrafted.getOrDefault(item, 0)));
    }
    return Optional.of(
        new DetailedPlan(
            List.copyOf(batchIds),
            List.copyOf(steps),
            Map.copyOf(remaining),
            needsTable,
            Map.copyOf(consumed),
            Map.copyOf(uses),
            totalInit));
  }

  private Closure buildClosure(
      String target,
      Map<String, Integer> stock,
      boolean initialTable,
      ForwardReachable forward,
      long deadlineNanos) {
    record QueueItem(String item, Set<String> parentOpts) {}
    var visitedItems = new LinkedHashSet<String>();
    var expandedUnrestricted = new HashSet<String>();
    var expandedRestricted = new HashSet<String>();
    var relevantRecipes = new LinkedHashSet<Integer>();
    var queue = new ArrayDeque<QueueItem>();
    visitedItems.add(target);
    queue.add(new QueueItem(target, null));

    boolean addedTable = false;
    int ops = 0;
    while (!queue.isEmpty()) {
      if ((++ops & 63) == 0 && System.nanoTime() >= deadlineNanos) return null;
      QueueItem cur = queue.removeFirst();
      String out = cur.item();
      boolean unrestricted = cur.parentOpts() == null || cur.parentOpts().size() <= 1;
      if (unrestricted) {
        if (!expandedUnrestricted.add(out)) continue;
      } else {
        if (expandedUnrestricted.contains(out) || !expandedRestricted.add(out)) continue;
      }
      var list = byOutput.get(out);
      if (list == null) continue;
      for (var r : list) {
        if (r.amount < 1 || !forward.recipeReachable()[r.index]) continue;
        if (isCyclePrunedRecipe(r.id, target, r.sortedSlots, stock)) continue;
        if (!unrestricted
            && !out.equals(target)
            && !out.equals(TABLE_ITEM)
            && isRedundantSameTagConversion(r, cur.parentOpts(), forward.reachableItems())) {
          continue;
        }
        relevantRecipes.add(r.index);
        if (r.table && !initialTable && !addedTable) {
          addedTable = true;
          if (visitedItems.add(TABLE_ITEM)) queue.add(new QueueItem(TABLE_ITEM, null));
        }
        for (int s = 0; s < r.sortedSlots.size(); s++) {
          Set<String> optSet = r.ingredients.get(s);
          for (String ing : r.sortedSlots.get(s)) {
            if (!forward.reachableItems().contains(ing)) continue;
            boolean producible = byOutput.containsKey(ing);
            visitedItems.add(ing);
            if (producible) {
              if (optSet.size() <= 1 && !expandedUnrestricted.contains(ing)) {
                queue.add(new QueueItem(ing, null));
              } else if (!expandedUnrestricted.contains(ing) && !expandedRestricted.contains(ing)) {
                queue.add(new QueueItem(ing, optSet));
              }
            }
          }
        }
      }
    }

    var sortedItems = new ArrayList<>(visitedItems);
    Collections.sort(sortedItems);
    String[] items = sortedItems.toArray(String[]::new);
    var idxMap = new HashMap<String, Integer>(items.length * 2);
    for (int i = 0; i < items.length; i++) idxMap.put(items[i], i);

    var recList = new ArrayList<Integer>(relevantRecipes);
    Collections.sort(recList);
    int[][] recMeta = new int[recList.size()][1];
    int[][][] slotIds = new int[recList.size()][][];
    for (int p = 0; p < recList.size(); p++) {
      int rIdx = recList.get(p);
      recMeta[p][0] = rIdx;
      var r = recipes.get(rIdx);
      slotIds[p] = new int[r.sortedSlots.size()][];
      for (int s = 0; s < r.sortedSlots.size(); s++) {
        var filtered = new ArrayList<Integer>();
        for (String opt : r.sortedSlots.get(s)) {
          Integer id = idxMap.get(opt);
          if (id != null) filtered.add(id);
        }
        slotIds[p][s] = filtered.stream().mapToInt(Integer::intValue).toArray();
      }
    }

    int targetIdx = idxMap.getOrDefault(target, -1);
    int tableIdx = idxMap.getOrDefault(TABLE_ITEM, -1);
    return new Closure(items, idxMap, targetIdx, tableIdx, recList, recMeta, slotIds);
  }

  private List<int[]> findDistinctAssignments(
      Closure closure, int rIdx, int[] stock, int[] workBudget, boolean[] truncated) {
    int pos = Collections.binarySearch(closure.candidateRecipes, rIdx);
    int[][] slots = closure.slotItemIds[pos];
    if (slots.length == 0) return List.of(new int[0]);
    for (int[] s : slots) {
      boolean has = false;
      for (int id : s) {
        if (stock[id] > 0) {
          has = true;
          break;
        }
      }
      if (!has) return List.of();
    }

    // Group identical slot option lists (e.g., 8 identical plank slots -> 1 group with multiplicity 8)
    // so symmetric mixtures enumerate multiset counts instead of O(K^S) slot permutations.
    record SlotGroup(int[] options, int[] slotIndices) {}
    var groupMap = new LinkedHashMap<String, List<Integer>>();
    var optsByKey = new HashMap<String, int[]>();
    for (int s = 0; s < slots.length; s++) {
      String key = Arrays.toString(slots[s]);
      optsByKey.putIfAbsent(key, slots[s]);
      groupMap.computeIfAbsent(key, k -> new ArrayList<>()).add(s);
    }
    var groups = new ArrayList<SlotGroup>(groupMap.size());
    for (var entry : groupMap.entrySet()) {
      int[] idxArr = entry.getValue().stream().mapToInt(Integer::intValue).toArray();
      int[] inStockOpts =
          Arrays.stream(optsByKey.get(entry.getKey())).filter(id -> stock[id] > 0).toArray();
      if (inStockOpts.length == 0) return List.of();
      groups.add(new SlotGroup(inStockOpts, idxArr));
    }
    // Order smallest-option groups first to prune dead branches immediately.
    groups.sort(Comparator.comparingInt(g -> g.options().length));

    var out = new ArrayList<int[]>();
    var seenMultisets = new HashSet<Long>();
    int[] cur = new int[slots.length];
    int[] used = new int[closure.items.length];
    final int maxVariantsPerBatch = 64;

    class GroupEnumerator {
      void runGroup(int gIdx) {
        if (--workBudget[0] <= 0 || out.size() >= maxVariantsPerBatch) {
          truncated[0] = true;
          return;
        }
        if (gIdx == groups.size()) {
          long hash = 1469598103934665603L;
          for (int i = 0; i < used.length; i++) {
            if (used[i] > 0) {
              hash ^= (i * 1000003L + used[i]);
              hash *= 1099511628211L;
            }
          }
          if (seenMultisets.add(hash)) {
            out.add(cur.clone());
          }
          return;
        }
        SlotGroup group = groups.get(gIdx);
        assignWithinGroup(gIdx, group.options(), group.slotIndices(), 0, 0);
      }

      void assignWithinGroup(int gIdx, int[] opts, int[] slotIndices, int optIdx, int slotOffset) {
        if (--workBudget[0] <= 0 || out.size() >= maxVariantsPerBatch) {
          truncated[0] = true;
          return;
        }
        if (slotOffset == slotIndices.length) {
          runGroup(gIdx + 1);
          return;
        }
        if (optIdx >= opts.length) return;
        int id = opts[optIdx];
        int avail = stock[id] - used[id];
        int needLeft = slotIndices.length - slotOffset;
        int maxTake = Math.min(avail, needLeft);
        // Prefer taking more of an already-available single variant first so simple mixtures converge cleanly.
        for (int take = maxTake; take >= 0; take--) {
          for (int k = 0; k < take; k++) {
            cur[slotIndices[slotOffset + k]] = id;
          }
          used[id] += take;
          assignWithinGroup(gIdx, opts, slotIndices, optIdx + 1, slotOffset + take);
          used[id] -= take;
          if (workBudget[0] <= 0 || out.size() >= maxVariantsPerBatch) return;
        }
      }
    }

    new GroupEnumerator().runGroup(0);
    return out;
  }

  private static long primaryCost(SearchNode node, Objective objective) {
    return objective == Objective.FEWEST_BATCHES ? node.batches : node.initConsumed;
  }

  private static long secondaryCost(SearchNode node, Objective objective) {
    return objective == Objective.FEWEST_BATCHES ? node.initConsumed : node.batches;
  }

  private static int compareCost(
      int b1, int i1, int b2, int i2, Objective objective) {
    if (objective == Objective.FEWEST_BATCHES) {
      int c = Integer.compare(b1, b2);
      return c != 0 ? c : Integer.compare(i1, i2);
    }
    int c = Integer.compare(i1, i2);
    return c != 0 ? c : Integer.compare(b1, b2);
  }

  private static SearchNode enqueueIfImproved(
      SearchNode next,
      List<SearchNode> nodes,
      Map<StateKey, long[]> bestCost,
      PriorityQueue<Integer> pq,
      Closure closure,
      int goalStock,
      Objective objective,
      SearchNode incumbent) {
    StateKey k = next.key();
    long[] old = bestCost.get(k);
    if (old != null
        && compareCost(next.batches, next.initConsumed, (int) old[0], (int) old[1], objective) >= 0) {
      return incumbent;
    }
    bestCost.put(k, new long[] {next.batches, next.initConsumed});
    nodes.add(next);
    pq.add(next.index);
    if (next.stock[closure.targetIndex] >= goalStock) {
      if (incumbent == null
          || compareCost(
                  next.batches, next.initConsumed, incumbent.batches, incumbent.initConsumed, objective)
              < 0) {
        return next;
      }
    }
    return incumbent;
  }

  private static DetailedPlan replayPlan(
      SearchNode goal, List<SearchNode> nodes, Closure closure, Map<String, Integer> initialStock) {
    var chain = new ArrayList<SearchNode>();
    for (int idx = goal.index; idx > 0; ) {
      SearchNode node = nodes.get(idx);
      chain.add(node);
      idx = node.parentIdx;
    }
    Collections.reverse(chain);

    var simInit = new HashMap<String, Integer>(initialStock);
    var simCrafted = new HashMap<String, Integer>();
    var usedInit = new HashMap<String, Integer>();
    var usedCrafted = new HashMap<String, Integer>();
    var batches = new ArrayList<String>();
    var steps = new ArrayList<Batch>();

    for (SearchNode step : chain) {
      if (step.activatedTable) {
        consumeTracked(TABLE_ITEM, simInit, simCrafted, usedInit, usedCrafted);
        continue;
      }
      var r = step.recipe;
      var ingList = new ArrayList<String>(step.chosenItems.length);
      for (int id : step.chosenItems) {
        String item = closure.items[id];
        ingList.add(item);
        consumeTracked(item, simInit, simCrafted, usedInit, usedCrafted);
      }
      simCrafted.merge(r.output, r.amount, Integer::sum);
      batches.add(r.id);
      steps.add(new Batch(r.id, List.copyOf(ingList), r.table));
    }

    var remaining = new HashMap<String, Integer>();
    for (var e : simInit.entrySet()) {
      if (e.getValue() > 0 || initialStock.containsKey(e.getKey())) {
        remaining.merge(e.getKey(), e.getValue(), Integer::sum);
      }
    }
    for (var e : simCrafted.entrySet()) {
      remaining.merge(e.getKey(), e.getValue(), Integer::sum);
    }

    var consumed = new HashMap<String, Integer>();
    for (var e : usedInit.entrySet()) {
      if (e.getValue() > 0) consumed.put(e.getKey(), e.getValue());
    }

    var uses = new HashMap<String, Use>();
    var allUsed = new HashSet<String>(usedInit.keySet());
    allUsed.addAll(usedCrafted.keySet());
    for (String item : allUsed) {
      uses.put(
          item,
          new Use(item, usedInit.getOrDefault(item, 0), usedCrafted.getOrDefault(item, 0)));
    }

    return new DetailedPlan(
        List.copyOf(batches),
        List.copyOf(steps),
        Map.copyOf(remaining),
        goal.needsTable,
        Map.copyOf(consumed),
        Map.copyOf(uses),
        goal.initConsumed);
  }

  private static void consumeTracked(
      String item,
      Map<String, Integer> simInit,
      Map<String, Integer> simCrafted,
      Map<String, Integer> usedInit,
      Map<String, Integer> usedCrafted) {
    int craftedAvail = simCrafted.getOrDefault(item, 0);
    int initAvail = simInit.getOrDefault(item, 0);
    if (craftedAvail > 0) {
      simCrafted.put(item, craftedAvail - 1);
      usedCrafted.merge(item, 1, Integer::sum);
    } else if (initAvail > 0) {
      simInit.put(item, initAvail - 1);
      usedInit.merge(item, 1, Integer::sum);
    }
  }
}
