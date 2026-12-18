package dev.mibao.companion;

import java.util.*;

/**
 * Pure vanilla container gesture compiler and exact slot-level simulator. Zero {@code
 * net.minecraft.*} dependencies and never dispatches clicks directly.
 */
public final class GridFillPlanner {
  public static final int MAX_TARGETS = 64;
  private static final int MAX_PLAN_STEPS = 128;
  private static final int MAX_PLAN_CLICKS = 1024;

  public record SlotState(
      int slot,
      String fingerprint,
      int count,
      int maxStack,
      int slotLimit,
      boolean draggable,
      boolean visible,
      boolean allowPickup,
      boolean allowPlace,
      boolean protectedSlot) {
    public int effectiveCap() {
      return Math.max(0, Math.min(maxStack, slotLimit));
    }

    public boolean writableTarget() {
      return visible && allowPlace && !protectedSlot && effectiveCap() > 0;
    }
  }

  public record ClickStep(int slot, int button, String type) {}

  public record ClickGroup(
      String kind,
      List<ClickStep> clicks,
      Map<Integer, Integer> expectedAfter,
      boolean requiresEmptyCursorAfter) {}

  public record Plan(
      boolean feasible,
      String errorCode,
      String errorDetail,
      List<ClickGroup> groups,
      int totalClicks,
      Map<Integer, Integer> finalCounts,
      boolean usedDrag) {}

  public record SimulationResult(
      boolean valid,
      String error,
      Map<Integer, Integer> finalCounts,
      Map<Integer, String> finalFingerprints,
      int cursorCount,
      String cursorFingerprint) {}

  private GridFillPlanner() {}

  public static Plan planOneEach(
      Map<Integer, SlotState> slots, int source, List<Integer> targets, boolean allowDrag) {
    if (targets == null || targets.isEmpty() || targets.size() > MAX_TARGETS) {
      return reject("[GESTURE_TARGETS]", "需1..64个目标槽位");
    }
    SlotState src = slots == null ? null : slots.get(source);
    if (src == null
        || src.count() < targets.size()
        || src.fingerprint().isEmpty()
        || !src.visible()
        || !src.allowPickup()
        || src.protectedSlot()) {
      return reject("[GESTURE_SOURCE]", "源槽可见、可取出且物品数量不足或受保护");
    }
    if (src.count() > targets.size() && !src.allowPlace()) {
      return reject("[GESTURE_SOURCE]", "源槽剩余物品无法安全归还");
    }
    Set<Integer> unique = new LinkedHashSet<>();
    Map<Integer, Integer> desired = new LinkedHashMap<>();
    for (Integer t : targets) {
      if (t == null || t == source || !unique.add(t)) {
        return reject("[GESTURE_TARGETS]", "目标槽不得重复或包含源槽");
      }
      SlotState st = slots.get(t);
      if (st == null || !st.writableTarget()) {
        return reject("[GESTURE_SLOT_BLOCKED]", "目标槽 " + t + " 不可见、不可放入或受保护");
      }
      if (st.count() > 0 && !src.fingerprint().equals(st.fingerprint())) {
        return reject("[GESTURE_FINGERPRINT_MISMATCH]", "目标槽 " + t + " 已有不同物品");
      }
      if (st.count() + 1 > st.effectiveCap()) {
        return reject("[GESTURE_CAPACITY]", "目标槽 " + t + " 无法再放入 1 件源物品");
      }
      desired.put(t, st.count() + 1);
    }

    var steps = new ArrayList<ClickStep>();
    boolean dragUsed =
        allowDrag
            && targets.size() > 1
            && targets.stream().allMatch(t -> slots.get(t).draggable());
    steps.add(new ClickStep(source, 0, "PICKUP"));
    if (dragUsed) {
      steps.add(new ClickStep(-999, 4, "QUICK_CRAFT"));
      for (int t : targets) steps.add(new ClickStep(t, 5, "QUICK_CRAFT"));
      steps.add(new ClickStep(-999, 6, "QUICK_CRAFT"));
    } else {
      for (int t : targets) steps.add(new ClickStep(t, 1, "PICKUP"));
    }
    int rem = src.count() - targets.size();
    if (rem > 0) steps.add(new ClickStep(source, 0, "PICKUP"));

    Map<Integer, Integer> expected = new LinkedHashMap<>();
    expected.put(source, rem);
    expected.putAll(desired);
    var group =
        new ClickGroup(dragUsed ? "RIGHT_DRAG_ONE_EACH" : "ONE_EACH", List.copyOf(steps), Map.copyOf(expected), true);
    return verifiedPlan(slots, List.of(group), expected, dragUsed);
  }

  public static Plan planEven(
      Map<Integer, SlotState> slots, int source, List<Integer> targets, boolean allowDrag) {
    if (!allowDrag) {
      return reject("[GESTURE_DRAG_DISABLED]", "均分模式需要开启左键拖拽均分或明确每格目标数量");
    }
    if (targets == null || targets.size() < 2 || targets.size() > MAX_TARGETS) {
      return reject("[GESTURE_TARGETS]", "均分模式需2..64个目标槽位");
    }
    SlotState src = slots == null ? null : slots.get(source);
    if (src == null
        || src.count() < targets.size()
        || src.fingerprint().isEmpty()
        || !src.visible()
        || !src.allowPickup()
        || src.protectedSlot()) {
      return reject("[GESTURE_SOURCE]", "源槽不可用或数量不足以每格分到至少 1 件");
    }
    int per = src.count() / targets.size();
    int rem = src.count() % targets.size();
    if (rem > 0 && !src.allowPlace()) {
      return reject("[GESTURE_SOURCE]", "均分余数无法归还源槽");
    }
    Set<Integer> unique = new LinkedHashSet<>();
    Map<Integer, Integer> expected = new LinkedHashMap<>();
    int capRef = -1;
    for (Integer t : targets) {
      if (t == null || t == source || !unique.add(t)) {
        return reject("[GESTURE_TARGETS]", "目标槽不得重复或包含源槽");
      }
      SlotState st = slots.get(t);
      if (st == null || !st.writableTarget() || !st.draggable()) {
        return reject("[GESTURE_SLOT_BLOCKED]", "目标槽 " + t + " 不支持拖拽均分");
      }
      if (st.count() > 0 && !src.fingerprint().equals(st.fingerprint())) {
        return reject("[GESTURE_FINGERPRINT_MISMATCH]", "目标槽 " + t + " 已有不同物品");
      }
      int cap = Math.min(src.effectiveCap(), st.effectiveCap());
      if (capRef < 0) capRef = cap;
      else if (cap != capRef) {
        return reject("[GESTURE_UNEQUAL_CAPACITY]", "均分目标槽容量不一致");
      }
      if (st.count() + per > cap) {
        return reject("[GESTURE_CAPACITY]", "目标槽 " + t + " 容量不足以均分 +" + per);
      }
      expected.put(t, st.count() + per);
    }

    var steps = new ArrayList<ClickStep>();
    steps.add(new ClickStep(source, 0, "PICKUP"));
    steps.add(new ClickStep(-999, 0, "QUICK_CRAFT"));
    for (int t : targets) steps.add(new ClickStep(t, 1, "QUICK_CRAFT"));
    steps.add(new ClickStep(-999, 2, "QUICK_CRAFT"));
    if (rem > 0) steps.add(new ClickStep(source, 0, "PICKUP"));

    Map<Integer, Integer> groupExpected = new LinkedHashMap<>();
    groupExpected.put(source, rem);
    groupExpected.putAll(expected);
    var group =
        new ClickGroup("LEFT_DRAG_EVEN", List.copyOf(steps), Map.copyOf(groupExpected), true);
    return verifiedPlan(slots, List.of(group), expected, true);
  }

  public static Plan planExact(
      Map<Integer, SlotState> slots,
      List<Integer> allowedSources,
      Map<Integer, Integer> targetFinalCounts,
      String fingerprint,
      boolean allowDrag) {
    if (slots == null || targetFinalCounts == null || targetFinalCounts.isEmpty()) {
      return reject("[GESTURE_TARGETS]", "目标槽映射为空");
    }
    if (targetFinalCounts.size() > MAX_TARGETS) {
      return reject("[GESTURE_TARGETS]", "单次精准摆料目标槽不得超过 64 个");
    }
    if (fingerprint == null || fingerprint.isEmpty()) {
      return reject("[GESTURE_SOURCE]", "缺少源物品完整指纹");
    }
    Set<Integer> sourceSet = new LinkedHashSet<>();
    if (allowedSources != null) {
      for (Integer s : allowedSources) {
        if (s != null && s >= 0) sourceSet.add(s);
      }
    }
    if (sourceSet.isEmpty()) {
      return reject("[GESTURE_SOURCE]", "未指定允许使用的源槽");
    }

    Map<Integer, Integer> curCount = new LinkedHashMap<>();
    Map<Integer, Integer> remNeed = new LinkedHashMap<>();
    long totalNeed = 0L;
    for (var e : targetFinalCounts.entrySet()) {
      int t = e.getKey();
      Integer desiredObj = e.getValue();
      if (desiredObj == null || desiredObj < 0) {
        return reject("[INVALID_ARGUMENT]", "目标槽 " + t + " 数量须 >= 0");
      }
      if (sourceSet.contains(t)) {
        return reject("[GESTURE_TARGETS]", "目标槽不得包含源槽 " + t);
      }
      SlotState st = slots.get(t);
      if (st == null || !st.writableTarget()) {
        return reject("[GESTURE_SLOT_BLOCKED]", "目标槽 " + t + " 不可见、不可放入或受保护");
      }
      if (st.count() > 0 && !fingerprint.equals(st.fingerprint())) {
        return reject("[GESTURE_FINGERPRINT_MISMATCH]", "目标槽 " + t + " 存在不同物品指纹");
      }
      int desired = desiredObj;
      if (desired > st.effectiveCap()) {
        return reject("[GESTURE_CAPACITY]", "目标槽 " + t + " 目标数量超过槽位容量上限 " + st.effectiveCap());
      }
      if (st.count() > desired) {
        return reject("[GESTURE_OVER_TARGET]", "目标槽 " + t + " 现有数量 " + st.count() + " 已超过目标 " + desired);
      }
      curCount.put(t, st.count());
      int need = desired - st.count();
      if (need > 0) {
        remNeed.put(t, need);
        totalNeed += need;
      }
    }
    if (totalNeed == 0L) {
      return new Plan(true, "", "", List.of(), 0, Map.copyOf(curCount), false);
    }

    Map<Integer, Integer> srcAvail = new LinkedHashMap<>();
    long totalAvail = 0L;
    for (int s : sourceSet) {
      SlotState st = slots.get(s);
      if (st == null || !st.visible() || !st.allowPickup() || st.protectedSlot()) {
        return reject("[GESTURE_SOURCE]", "源槽 " + s + " 不可取出或受保护");
      }
      if (st.count() > 0 && !fingerprint.equals(st.fingerprint())) {
        return reject("[GESTURE_FINGERPRINT_MISMATCH]", "源槽 " + s + " 物品指纹不匹配");
      }
      if (st.count() > 0) {
        srcAvail.put(s, st.count());
        totalAvail += st.count();
      }
    }
    if (totalAvail < totalNeed) {
      return reject("[GESTURE_INSUFFICIENT]", "已获准源槽数量 " + totalAvail + " 小于所需增量 " + totalNeed);
    }

    var groups = new ArrayList<ClickGroup>();
    boolean usedDrag = false;
    int totalClicks = 0;

    for (int stepGuard = 0; stepGuard < MAX_PLAN_STEPS && sumValues(remNeed) > 0; stepGuard++) {
      ClickGroup best = selectBestGroup(slots, srcAvail, curCount, remNeed, allowDrag);
      if (best == null || totalClicks + best.clicks().size() > MAX_PLAN_CLICKS) {
        return reject("[GESTURE_PLAN_LIMIT]", "无法在安全点击预算内构造精确原版摆料方案");
      }
      groups.add(best);
      totalClicks += best.clicks().size();
      if (best.kind().contains("DRAG")) usedDrag = true;
      for (var upd : best.expectedAfter().entrySet()) {
        int slot = upd.getKey();
        int nextCount = upd.getValue();
        if (srcAvail.containsKey(slot)) {
          srcAvail.put(slot, nextCount);
        } else if (curCount.containsKey(slot)) {
          int old = curCount.get(slot);
          int delta = nextCount - old;
          curCount.put(slot, nextCount);
          int left = remNeed.getOrDefault(slot, 0) - delta;
          if (left <= 0) remNeed.remove(slot);
          else remNeed.put(slot, left);
        }
      }
    }

    if (sumValues(remNeed) > 0) {
      return reject("[GESTURE_PLAN_INCOMPLETE]", "摆料方案未覆盖全部目标差额");
    }
    return verifiedPlan(slots, List.copyOf(groups), Map.copyOf(curCount), usedDrag);
  }

  private static ClickGroup selectBestGroup(
      Map<Integer, SlotState> slots,
      Map<Integer, Integer> srcAvail,
      Map<Integer, Integer> curCount,
      Map<Integer, Integer> remNeed,
      boolean allowDrag) {
    ClickGroup best = null;
    double bestScore = -1.0;
    boolean uniformGrid = allowDrag && remNeed.size() > 1
        && remNeed.values().stream().distinct().count() == 1
        && remNeed.keySet().stream().allMatch(t -> slots.get(t).draggable());

    for (var sEntry : srcAvail.entrySet()) {
      int s = sEntry.getKey();
      int avail = sEntry.getValue();
      if (avail <= 0) continue;
      SlotState srcState = slots.get(s);
      boolean canReturn = srcState.allowPlace();
      int half = (avail + 1) / 2;

      // Candidate 1: Single-click exact dump or half-stack exact hit (2 clicks).
      for (var tEntry : remNeed.entrySet()) {
        int t = tEntry.getKey();
        int need = tEntry.getValue();
        if (need <= 0) continue;
        if (avail <= need) {
          ClickGroup g = singleTargetGroup("WHOLE_MOVE", s, t, 0, 0, avail, curCount);
          double score = avail / 2.0 + 0.01;
          if (score > bestScore) {
            bestScore = score;
            best = g;
          }
        }
        if (half == need && (avail - half == 0 || canReturn)) {
          ClickGroup g = singleTargetGroup("HALF_MOVE", s, t, 1, avail - half, half, curCount);
          double score = half / 2.0 + 0.01;
          if (score > bestScore) {
            bestScore = score;
            best = g;
          }
        }
      }

      // Candidate 2: Left-drag even distribution across subset of m draggable targets.
      if (allowDrag) {
        List<Integer> draggableTargets = new ArrayList<>();
        for (var e : remNeed.entrySet()) {
          if (e.getValue() > 0 && slots.get(e.getKey()).draggable()) draggableTargets.add(e.getKey());
        }
        draggableTargets.sort(
            Comparator.<Integer>comparingInt(t -> remNeed.getOrDefault(t, 0)).reversed()
                .thenComparingInt(t -> t));

        dragCandidates:
        for (boolean useHalf : new boolean[] {false, true}) {
          int pick = useHalf ? half : avail;
          if (useHalf && avail <= 1) continue;
          int leftInSource = avail - pick;
          for (int m = Math.min(draggableTargets.size(), pick); m >= 2; m--) {
            int minNeed = Integer.MAX_VALUE;
            for (int i = 0; i < m; i++) {
              minNeed = Math.min(minNeed, remNeed.get(draggableTargets.get(i)));
            }
            int per = pick / m;
            if (per < 1 || per > minNeed) continue;
            int placed = m * per;
            int remCursor = pick - placed;
            if (remCursor > 0 && (!canReturn || leftInSource + remCursor > srcState.effectiveCap())) {
              continue;
            }
            int clickCount = 1 + 1 + m + 1 + (remCursor > 0 ? 1 : 0);
            double score = placed / (double) clickCount;
            if (score > bestScore) {
              bestScore = score;
              List<ClickStep> clicks = new ArrayList<>(clickCount);
              clicks.add(new ClickStep(s, useHalf ? 1 : 0, "PICKUP"));
              clicks.add(new ClickStep(-999, 0, "QUICK_CRAFT"));
              Map<Integer, Integer> after = new LinkedHashMap<>();
              after.put(s, leftInSource + remCursor);
              for (int i = 0; i < m; i++) {
                int t = draggableTargets.get(i);
                clicks.add(new ClickStep(t, 1, "QUICK_CRAFT"));
                after.put(t, curCount.get(t) + per);
              }
              clicks.add(new ClickStep(-999, 2, "QUICK_CRAFT"));
              if (remCursor > 0) clicks.add(new ClickStep(s, 0, "PICKUP"));
              best =
                  new ClickGroup(
                      useHalf ? "HALF_LEFT_DRAG_EVEN" : "LEFT_DRAG_EVEN",
                      List.copyOf(clicks),
                      Map.copyOf(after),
                      true);
            }
            // A narrower drag may look cheaper for one stack but leave many uneven tails.
            // Keep this full-grid candidate when matching stacks can finish the grid exactly.
            if (!useHalf && uniformGrid && m == remNeed.size() && minNeed % per == 0
                && srcAvail.entrySet().stream()
                    .filter(e -> e.getValue() == avail && (remCursor == 0 || slots.get(e.getKey()).allowPlace()))
                    .count() >= minNeed / per) {
              break dragCandidates;
            }
          }
        }
      }

      // Candidate 3: Deterministic single-pickup right-click distribution (handles non-drag and tails).
      if (avail > 0) {
        ClickGroup rc = buildRightClickBatch(s, avail, canReturn, curCount, remNeed, 12);
        if (rc != null) {
          int placed = 0;
          for (var e : rc.expectedAfter().entrySet()) {
            if (e.getKey() != s) placed += (e.getValue() - curCount.get(e.getKey()));
          }
          double score = placed / (double) rc.clicks().size();
          if (score > bestScore) {
            bestScore = score;
            best = rc;
          }
        }
      }
    }
    return best;
  }

  private static ClickGroup singleTargetGroup(
      String kind,
      int s,
      int t,
      int srcButton,
      int srcAfter,
      int deltaTarget,
      Map<Integer, Integer> curCount) {
    Map<Integer, Integer> after = new LinkedHashMap<>();
    after.put(s, srcAfter);
    after.put(t, curCount.get(t) + deltaTarget);
    return new ClickGroup(
        kind,
        List.of(new ClickStep(s, srcButton, "PICKUP"), new ClickStep(t, 0, "PICKUP")),
        Map.copyOf(after),
        true);
  }

  private static ClickGroup buildRightClickBatch(
      int s,
      int avail,
      boolean canReturn,
      Map<Integer, Integer> curCount,
      Map<Integer, Integer> remNeed,
      int maxPlacementClicks) {
    int carried = avail;
    int budget = maxPlacementClicks;
    List<ClickStep> steps = new ArrayList<>();
    steps.add(new ClickStep(s, 0, "PICKUP"));
    Map<Integer, Integer> after = new LinkedHashMap<>();
    int totalPlaced = 0;

    List<Integer> ordered = new ArrayList<>(remNeed.keySet());
    ordered.sort(Comparator.comparingInt(t -> t));
    for (int t : ordered) {
      if (carried == 0 || budget == 0) break;
      int need = remNeed.getOrDefault(t, 0);
      if (need <= 0) continue;
      if (carried <= need) {
        // Whole remaining cursor drops directly into t in 1 left click!
        steps.add(new ClickStep(t, 0, "PICKUP"));
        after.put(t, curCount.get(t) + carried);
        totalPlaced += carried;
        carried = 0;
        break;
      }
      int put = Math.min(need, Math.min(carried, budget));
      if (!canReturn && totalNeedExcept(remNeed, t) < carried - put) {
        // Without a returnable source, consume all carried items cleanly across subsequent slots.
        put = Math.min(need, carried);
      }
      for (int i = 0; i < put; i++) {
        steps.add(new ClickStep(t, 1, "PICKUP"));
      }
      after.put(t, curCount.get(t) + put);
      totalPlaced += put;
      carried -= put;
      budget -= put;
    }
    if (totalPlaced <= 0) return null;
    if (carried > 0) {
      if (!canReturn) return null;
      steps.add(new ClickStep(s, 0, "PICKUP"));
    }
    after.put(s, carried);
    return new ClickGroup("RIGHT_CLICK_FILL", List.copyOf(steps), Map.copyOf(after), true);
  }

  private static int totalNeedExcept(Map<Integer, Integer> remNeed, int skip) {
    int sum = 0;
    for (var e : remNeed.entrySet()) if (e.getKey() != skip) sum += e.getValue();
    return sum;
  }

  private static int sumValues(Map<Integer, Integer> m) {
    int sum = 0;
    for (int v : m.values()) sum += v;
    return sum;
  }

  private static Plan verifiedPlan(
      Map<Integer, SlotState> initial,
      List<ClickGroup> groups,
      Map<Integer, Integer> expectedFinalTargets,
      boolean usedDrag) {
    SimulationResult sim = simulate(initial, groups);
    if (!sim.valid()) {
      return reject("[GESTURE_SIMULATION_FAILED]", sim.error());
    }
    if (sim.cursorCount() != 0) {
      return reject("[GESTURE_SIMULATION_FAILED]", "手势结束时模拟光标仍非空");
    }
    for (var e : expectedFinalTargets.entrySet()) {
      if (!Objects.equals(sim.finalCounts().get(e.getKey()), e.getValue())) {
        return reject("[GESTURE_SIMULATION_FAILED]", "槽位 " + e.getKey() + " 模拟终态与计划不符");
      }
    }
    int clicks = 0;
    for (var g : groups) clicks += g.clicks().size();
    return new Plan(true, "", "", groups, clicks, sim.finalCounts(), usedDrag);
  }

  public static SimulationResult simulate(
      Map<Integer, SlotState> initial, List<ClickGroup> groups) {
    if (initial == null || groups == null) {
      return new SimulationResult(false, "空模拟输入", Map.of(), Map.of(), 0, "");
    }
    Map<Integer, Integer> counts = new LinkedHashMap<>();
    Map<Integer, String> fps = new LinkedHashMap<>();
    for (var e : initial.entrySet()) {
      counts.put(e.getKey(), e.getValue().count());
      fps.put(e.getKey(), e.getValue().count() > 0 ? e.getValue().fingerprint() : "");
    }
    int cursorCount = 0;
    String cursorFp = "";

    for (var g : groups) {
      int dragMode = -1; // 0 = left even, 1 = right one-each
      List<Integer> dragSlots = new ArrayList<>();
      for (var step : g.clicks()) {
        String type = step.type();
        int slot = step.slot();
        int btn = step.button();
        if ("QUICK_CRAFT".equals(type)) {
          if (slot == -999 && (btn == 0 || btn == 4)) {
            if (cursorCount <= 0) {
              return new SimulationResult(false, "空光标不能开始拖拽", Map.of(), Map.of(), cursorCount, cursorFp);
            }
            dragMode = btn == 0 ? 0 : 1;
            dragSlots.clear();
          } else if (slot >= 0 && (btn == 1 || btn == 5)) {
            if ((dragMode == 0 && btn != 1) || (dragMode == 1 && btn != 5)) {
              return new SimulationResult(false, "拖拽按钮与模式不匹配", Map.of(), Map.of(), cursorCount, cursorFp);
            }
            SlotState st = initial.get(slot);
            if (st == null || !st.writableTarget() || !st.draggable()) {
              return new SimulationResult(false, "槽位 " + slot + " 不可拖拽放置", Map.of(), Map.of(), cursorCount, cursorFp);
            }
            int sc = counts.getOrDefault(slot, 0);
            String sfp = fps.getOrDefault(slot, "");
            if ((sc == 0 || cursorFp.equals(sfp)) && sc < st.effectiveCap() && !dragSlots.contains(slot)) {
              dragSlots.add(slot);
            }
          } else if (slot == -999 && (btn == 2 || btn == 6)) {
            if ((dragMode == 0 && btn != 2) || (dragMode == 1 && btn != 6) || dragSlots.isEmpty()) {
              return new SimulationResult(false, "无效的拖拽结束动作", Map.of(), Map.of(), cursorCount, cursorFp);
            }
            if (dragMode == 0) {
              int per = cursorCount / dragSlots.size();
              if (per > 0) {
                for (int ds : dragSlots) {
                  SlotState st = initial.get(ds);
                  int sc = counts.getOrDefault(ds, 0);
                  int add = Math.min(per, st.effectiveCap() - sc);
                  if (add > 0) {
                    counts.put(ds, sc + add);
                    fps.put(ds, cursorFp);
                    cursorCount -= add;
                  }
                }
              }
            } else {
              for (int ds : dragSlots) {
                if (cursorCount <= 0) break;
                SlotState st = initial.get(ds);
                int sc = counts.getOrDefault(ds, 0);
                if (sc < st.effectiveCap()) {
                  counts.put(ds, sc + 1);
                  fps.put(ds, cursorFp);
                  cursorCount -= 1;
                }
              }
            }
            if (cursorCount <= 0) cursorFp = "";
            dragMode = -1;
            dragSlots.clear();
          } else {
            return new SimulationResult(false, "不支持的 QUICK_CRAFT 步骤", Map.of(), Map.of(), cursorCount, cursorFp);
          }
          continue;
        }
        if (!"PICKUP".equals(type)) {
          return new SimulationResult(false, "模拟不支持点击类型 " + type, Map.of(), Map.of(), cursorCount, cursorFp);
        }
        SlotState st = initial.get(slot);
        if (st == null || !st.visible() || st.protectedSlot()) {
          return new SimulationResult(false, "槽位 " + slot + " 不存在或不可操作", Map.of(), Map.of(), cursorCount, cursorFp);
        }
        int sc = counts.getOrDefault(slot, 0);
        String sfp = fps.getOrDefault(slot, "");
        int cap = st.effectiveCap();
        if (cursorCount == 0) {
          if (sc == 0) continue;
          if (!st.allowPickup()) {
            return new SimulationResult(false, "槽位 " + slot + " 不允许取出", Map.of(), Map.of(), cursorCount, cursorFp);
          }
          int take = btn == 0 ? sc : (sc + 1) / 2;
          cursorCount = take;
          cursorFp = sfp;
          int rem = sc - take;
          counts.put(slot, rem);
          if (rem == 0) fps.put(slot, "");
        } else {
          if (sc == 0 || cursorFp.equals(sfp)) {
            if (!st.allowPlace()) {
              return new SimulationResult(false, "槽位 " + slot + " 不允许放入", Map.of(), Map.of(), cursorCount, cursorFp);
            }
            int want = btn == 0 ? cursorCount : 1;
            int add = Math.min(want, Math.max(0, cap - sc));
            if (add > 0) {
              counts.put(slot, sc + add);
              fps.put(slot, cursorFp);
              cursorCount -= add;
              if (cursorCount == 0) cursorFp = "";
            }
          } else {
            return new SimulationResult(false, "禁止跨指纹直接交换槽位 " + slot, Map.of(), Map.of(), cursorCount, cursorFp);
          }
        }
      }
      if (dragMode != -1) {
        return new SimulationResult(false, "拖拽未正常结束", Map.of(), Map.of(), cursorCount, cursorFp);
      }
      for (var exp : g.expectedAfter().entrySet()) {
        if (!Objects.equals(counts.get(exp.getKey()), exp.getValue())) {
          return new SimulationResult(
              false,
              "点击组 " + g.kind() + " 后槽位 " + exp.getKey() + " 预期 " + exp.getValue() + " 实际 " + counts.get(exp.getKey()),
              Map.of(),
              Map.of(),
              cursorCount,
              cursorFp);
        }
      }
      if (g.requiresEmptyCursorAfter() && cursorCount != 0) {
        return new SimulationResult(false, "点击组 " + g.kind() + " 结束后光标非空", Map.of(), Map.of(), cursorCount, cursorFp);
      }
    }
    return new SimulationResult(true, "", Map.copyOf(counts), Map.copyOf(fps), cursorCount, cursorFp);
  }

  private static Plan reject(String code, String detail) {
    return new Plan(false, code, detail, List.of(), 0, Map.of(), false);
  }
}
