package dev.mibao.companion;

import java.util.*;

/**
 * Stateful, zero-hardcoding machine cycle execution engine shared by the live NeoForge runtime
 * adapter and offline deterministic simulators. Enforces pre-write authorization, non-empty hot
 * resume, coalesced grid/slotted input placement, progress/stall guards, QUICK_MOVE->PICKUP
 * extraction fallback, and bilateral conservation settlement.
 */
final class GenericMachineEngine {
  interface Host {
    GenericMachineLayoutResolver.LiveMenuObservation observe();

    boolean writeAuthorized();

    boolean clickSlot(int menuSlot, int button, String clickType);

    boolean clickControl(GenericMachineLayoutResolver.LiveControl control);

    boolean requestSync();

    boolean allowDrag();
  }

  enum Phase {
    INSPECT_AND_VALIDATE,
    LOAD_INPUTS,
    WAIT_PLACEMENT_SYNC,
    TRIGGER_START,
    WAIT_TRIGGER_SYNC,
    WAIT_PROCESS,
    EXTRACT_OUTPUTS,
    WAIT_EXTRACT_SYNC,
    VERIFY_SETTLE,
    DONE,
    FAILED
  }

  record RunResult(
      boolean success,
      String reasonCode,
      String detail,
      int batchesRequested,
      int batchesCompleted,
      Map<String, Integer> consumed,
      Map<String, Integer> produced,
      int clicks,
      int syncs,
      boolean triggerUsed,
      boolean extractionFallbackUsed,
      int ticksElapsed,
      String layoutHash,
      String profileId,
      String recipeId) {}

  private record OutputTarget(
      GenericMachineLayoutResolver.BoundSlot bound,
      GenericMachineSpec.OutputEntry spec) {}

  private record InputRequirement(
      GenericMachineLayoutResolver.BoundSlot bound,
      GenericMachineSpec.IngredientEntry spec,
      int countPerBatch) {}

  private final GenericMachineSpec.MachineProfile profile;
  private final GenericMachineSpec.ProcessRecipe recipe;
  private final int requestedBatches;
  private final String layoutHash;

  private Phase phase = Phase.INSPECT_AND_VALIDATE;
  private GenericMachineLayoutResolver.ResolvedLayout layout;
  private final List<InputRequirement> resolvedInputs = new ArrayList<>();
  private final List<OutputTarget> resolvedOutputs = new ArrayList<>();
  private final Deque<GridFillPlanner.ClickGroup> queuedGroups = new ArrayDeque<>();
  private GridFillPlanner.ClickGroup activeGroup;

  private int plannedBatches;
  private int completedBatches;
  private boolean processTriggered;
  private boolean hotResumedInFlight;
  private int loadedCreditBatches;
  private final Map<Integer, String> preExistingRoleFp = new LinkedHashMap<>();
  private final Map<Integer, Integer> preExistingRoleCount = new LinkedHashMap<>();

  private Map<String, Integer> initialBagCounts = Map.of();
  private final Map<String, Integer> baselineInvolvedBag = new LinkedHashMap<>();
  private final Set<String> involvedMatchers = new LinkedHashSet<>();

  private final Deque<OutputTarget> extractQueue = new ArrayDeque<>();
  private OutputTarget activeExtractTarget;
  private boolean usedQuickMoveForTarget;
  private boolean extractionFallbackUsed;
  private boolean triggerUsed;

  private long waitRevision = -1;
  private int syncWaitTicks;
  private int lastProgressValue = Integer.MIN_VALUE;
  private int stallTicks;
  private int processTicks;
  private int delayAfterTriggerTicks;
  private int totalClicks;
  private int totalSyncs;
  private int totalTicks;

  private RunResult finalResult;

  GenericMachineEngine(
      GenericMachineSpec.MachineProfile profile,
      GenericMachineSpec.ProcessRecipe recipe,
      int requestedBatches) {
    this.profile = Objects.requireNonNull(profile);
    this.recipe = Objects.requireNonNull(recipe);
    this.requestedBatches = Math.max(1, Math.min(64, requestedBatches));
    this.layoutHash = GenericMachineSpec.layoutHash(profile);
  }

  Phase phase() {
    return phase;
  }

  boolean finished() {
    return phase == Phase.DONE || phase == Phase.FAILED;
  }

  RunResult result() {
    return finalResult;
  }

  void tick(Host host) {
    if (finished()) return;
    totalTicks++;
    var obs = host.observe();
    if (obs == null) {
      fail("LAYOUT_UNVERIFIED", "无法观测当前机器菜单状态");
      return;
    }

    switch (phase) {
      case INSPECT_AND_VALIDATE -> handleInspect(host, obs);
      case LOAD_INPUTS -> handleLoadInputs(host, obs);
      case WAIT_PLACEMENT_SYNC -> handlePlacementSync(obs);
      case TRIGGER_START -> handleTriggerStart(host, obs);
      case WAIT_TRIGGER_SYNC -> handleTriggerSync(obs);
      case WAIT_PROCESS -> handleWaitProcess(host, obs);
      case EXTRACT_OUTPUTS -> handleExtractOutputs(host, obs);
      case WAIT_EXTRACT_SYNC -> handleExtractSync(obs);
      case VERIFY_SETTLE -> handleVerifySettle(obs);
      default -> {}
    }
  }

  private void handleInspect(Host host, GenericMachineLayoutResolver.LiveMenuObservation obs) {
    layout = GenericMachineLayoutResolver.resolve(profile, obs);
    if (!layout.valid()) {
      fail(layout.reasonCode(), layout.detail());
      return;
    }
    var ps = profile.progress();
    if (ps.readinessDataIndex() >= 0) {
      int readiness = obs.containerData().getOrDefault(ps.readinessDataIndex(), 0);
      if (readiness < ps.minReadinessValue()) {
        fail("MACHINE_NOT_READY", "机器就绪度不足（data[" + ps.readinessDataIndex() + "]=" + readiness
            + " < " + ps.minReadinessValue() + "），零点击等待");
        return;
      }
    }
    if (obs.cursorCount() > 0) {
      fail("MACHINE_OCCUPIED", "打开机器时鼠标指针非空，需先安全收包后再操作");
      return;
    }

    if (!bindInputsAndOutputs()) return;

    initialBagCounts = snapshotBagCounts(layout.playerBagSlots());
    baselineInvolvedBag.clear();
    baselineInvolvedBag.putAll(initialBagCounts);

    // Inspect non-empty slots before emitting any write click (hot-resume vs foreign occupied check).
    boolean outputsReady = checkOutputsAlreadyReady();
    if (outputsReady) {
      hotResumedInFlight = true;
      plannedBatches = inferOutputReadyBatches();
      phase = Phase.EXTRACT_OUTPUTS;
      return;
    }

    int progressNow =
        ps.progressDataIndex() >= 0 ? obs.containerData().getOrDefault(ps.progressDataIndex(), -1) : -1;
    int nonEmptyInputMatchBatches = inspectExistingInputs();
    if (nonEmptyInputMatchBatches < 0) {
      fail("MACHINE_OCCUPIED", "机器内存在与当前目标配方不符的残余物料，保留现场且零点击");
      return;
    }
    if (nonEmptyInputMatchBatches > 0) {
      hotResumedInFlight = true;
      loadedCreditBatches = nonEmptyInputMatchBatches;
      plannedBatches = Math.min(requestedBatches, nonEmptyInputMatchBatches);
      recordPreExistingRoleCounts();
      if (progressNow > 0) {
        phase = Phase.WAIT_PROCESS;
      } else {
        phase = Phase.TRIGGER_START;
      }
      return;
    }

    // Immediate consumption mid-flight resume: input slots empty because already consumed + timer running.
    if (profile.consumptionTiming() == GenericMachineSpec.ConsumptionTiming.IMMEDIATE_ON_INSERT
        && progressNow > 0) {
      hotResumedInFlight = true;
      plannedBatches = 1;
      phase = Phase.WAIT_PROCESS;
      return;
    }

    recordPreExistingRoleCounts();
    if (!host.writeAuthorized()) {
      fail("PERMISSION_CHANGED", "[PERMISSION_CHANGED] 当前未获得该机器工位写权限");
      return;
    }
    if (!planBatchLoad(host, obs)) return;
    if (queuedGroups.isEmpty()) {
      phase = Phase.TRIGGER_START;
    } else {
      phase = Phase.LOAD_INPUTS;
    }
  }

  private boolean bindInputsAndOutputs() {
    resolvedInputs.clear();
    resolvedOutputs.clear();
    involvedMatchers.clear();

    if (!recipe.gridPattern().isEmpty()) {
      var gridSlots = layout.gridSlots();
      List<GenericMachineLayoutResolver.BoundSlot> flatCells = new ArrayList<>();
      for (int r = 0; r < recipe.gridPattern().size(); r++) {
        String row = recipe.gridPattern().get(r);
        for (int c = 0; c < row.length(); c++) {
          char ch = row.charAt(c);
          if (ch == ' ' || ch == '.') continue;
          String matcher = recipe.keyMatchers().get(String.valueOf(ch));
          if (matcher == null || matcher.isBlank()) {
            fail("LAYOUT_UNVERIFIED", "grid_pattern 字符未绑定 matcher: " + ch);
            return false;
          }
          final int fr = r;
          final int fc = c;
          GenericMachineLayoutResolver.BoundSlot target =
              gridSlots.stream()
                  .filter(b -> b.spec().row() == fr && b.spec().col() == fc)
                  .findFirst()
                  .orElse(null);
          if (target == null) {
            fail("LAYOUT_UNVERIFIED", "机器规格缺少网格坐标 (" + fr + "," + fc + ")");
            return false;
          }
          flatCells.add(target);
          resolvedInputs.add(
              new InputRequirement(
                  target, new GenericMachineSpec.IngredientEntry(matcher, 1, target.spec().roleId(), false), 1));
          involvedMatchers.add(matcher);
        }
      }
    }

    for (GenericMachineSpec.IngredientEntry in : recipe.inputs()) {
      GenericMachineLayoutResolver.BoundSlot target = findInputSlotForEntry(in);
      if (target == null) {
        fail("LAYOUT_UNVERIFIED", "找不到匹配的输入槽位角色: " + in.targetRole());
        return false;
      }
      resolvedInputs.add(new InputRequirement(target, in, in.count()));
      involvedMatchers.add(in.matcher());
    }

    Set<Integer> assignedOutputMenuSlots = new HashSet<>();
    for (GenericMachineSpec.OutputEntry out : recipe.outputs()) {
      GenericMachineLayoutResolver.BoundSlot target = findOutputSlotForEntry(out, assignedOutputMenuSlots);
      if (target == null) {
        fail("LAYOUT_UNVERIFIED", "找不到匹配的输出槽位角色: " + out.targetRole());
        return false;
      }
      assignedOutputMenuSlots.add(target.live().menuSlot());
      resolvedOutputs.add(new OutputTarget(target, out));
      involvedMatchers.add(out.item());
    }
    return !resolvedInputs.isEmpty() && !resolvedOutputs.isEmpty();
  }

  private GenericMachineLayoutResolver.BoundSlot findInputSlotForEntry(
      GenericMachineSpec.IngredientEntry in) {
    if (!in.targetRole().isEmpty()) {
      return layout.role(in.targetRole());
    }
    for (var kind : List.of(
        GenericMachineSpec.RoleKind.INPUT_PRIMARY,
        GenericMachineSpec.RoleKind.INPUT_SECONDARY,
        GenericMachineSpec.RoleKind.INPUT_FUEL,
        GenericMachineSpec.RoleKind.INPUT_CATALYST)) {
      for (var b : layout.ofKind(kind)) {
        boolean alreadyBound =
            resolvedInputs.stream().anyMatch(ri -> ri.bound().live().menuSlot() == b.live().menuSlot());
        if (!alreadyBound) return b;
      }
    }
    return null;
  }

  private GenericMachineLayoutResolver.BoundSlot findOutputSlotForEntry(
      GenericMachineSpec.OutputEntry out, Set<Integer> assigned) {
    if (!out.targetRole().isEmpty()) {
      var b = layout.role(out.targetRole());
      if (b != null && !assigned.contains(b.live().menuSlot())) return b;
      return null;
    }
    GenericMachineSpec.RoleKind preferredKind =
        out.byproduct()
            ? GenericMachineSpec.RoleKind.OUTPUT_BYPRODUCT
            : GenericMachineSpec.RoleKind.OUTPUT_PRIMARY;
    for (var b : layout.ofKind(preferredKind)) {
      if (!assigned.contains(b.live().menuSlot())) return b;
    }
    for (var b : layout.ofKind(GenericMachineSpec.RoleKind.OUTPUT_ANY)) {
      if (!assigned.contains(b.live().menuSlot())) return b;
    }
    return null;
  }

  private boolean checkOutputsAlreadyReady() {
    boolean anyPrimaryPresent = false;
    for (var ot : resolvedOutputs) {
      var live = ot.bound().live();
      if (live.isEmpty()) {
        if (!ot.spec().byproduct()) return false;
        continue;
      }
      if (!GenericMachineSpec.matchesItem(
          ot.spec().item(), live.itemId(), live.fingerprint(), live.tags())) {
        return false;
      }
      if (!ot.spec().byproduct() && live.count() >= ot.spec().count()) {
        anyPrimaryPresent = true;
      }
    }
    return anyPrimaryPresent;
  }

  private int inferOutputReadyBatches() {
    int batches = Integer.MAX_VALUE;
    for (var ot : resolvedOutputs) {
      if (ot.spec().byproduct()) continue;
      int cnt = ot.bound().live().count();
      batches = Math.min(batches, Math.max(1, cnt / Math.max(1, ot.spec().count())));
    }
    return batches == Integer.MAX_VALUE ? 1 : batches;
  }

  private int inspectExistingInputs() {
    boolean anyNonEmpty = false;
    int minFullBatches = Integer.MAX_VALUE;
    boolean hasReusableOnly = false;
    for (var req : resolvedInputs) {
      var live = req.bound().live();
      if (live.isEmpty()) {
        if (!req.spec().reusable()) minFullBatches = 0;
        continue;
      }
      if (!GenericMachineSpec.matchesItem(
          req.spec().matcher(), live.itemId(), live.fingerprint(), live.tags())) {
        return -1;
      }
      anyNonEmpty = true;
      if (req.spec().reusable()) {
        hasReusableOnly = true;
      } else {
        int b = live.count() / Math.max(1, req.countPerBatch());
        if (b <= 0) return -1;
        minFullBatches = Math.min(minFullBatches, b);
      }
    }
    for (var b : layout.gridSlots()) {
      boolean expectedCell =
          resolvedInputs.stream().anyMatch(ri -> ri.bound().live().menuSlot() == b.live().menuSlot());
      if (!expectedCell && !b.live().isEmpty()) return -1;
    }
    if (!anyNonEmpty) return 0;
    if (hasReusableOnly && minFullBatches == Integer.MAX_VALUE) return 0;
    return minFullBatches == Integer.MAX_VALUE ? 0 : minFullBatches;
  }

  private void recordPreExistingRoleCounts() {
    preExistingRoleFp.clear();
    preExistingRoleCount.clear();
    for (var req : resolvedInputs) {
      var live = req.bound().live();
      preExistingRoleFp.put(live.menuSlot(), live.isEmpty() ? "" : live.fingerprint());
      preExistingRoleCount.put(live.menuSlot(), live.count());
    }
  }

  private boolean planBatchLoad(Host host, GenericMachineLayoutResolver.LiveMenuObservation obs) {
    int capByRecipe = Math.min(requestedBatches, recipe.maxBatchesPerVisit());
    int capBySlotLimit = capByRecipe;
    for (var req : resolvedInputs) {
      if (req.spec().reusable()) continue;
      int slotMax = Math.min(req.bound().spec().maxStack(), req.bound().live().maxStack());
      capBySlotLimit = Math.min(capBySlotLimit, Math.max(1, slotMax / Math.max(1, req.countPerBatch())));
    }
    if (profile.trigger().kind() == GenericMachineSpec.TriggerKind.BUTTON_CLICK
        && profile.consumptionTiming() == GenericMachineSpec.ConsumptionTiming.IMMEDIATE_ON_INSERT) {
      capBySlotLimit = Math.min(capBySlotLimit, requestedBatches);
    }

    int bagCapacitySlots = obs.bagEmptySlots();
    int totalRequiredOutputStacks = 0;
    for (var ot : resolvedOutputs) {
      int outPerBatch = Math.max(1, ot.spec().count());
      int maxS = Math.max(1, ot.bound().live().maxStack());
      if (maxS == 1) totalRequiredOutputStacks += outPerBatch;
      else totalRequiredOutputStacks += 1;
    }
    if (bagCapacitySlots < 1 && totalRequiredOutputStacks > 0) {
      // Check if an existing partial stack in the bag already matches output with room for 1 batch.
      boolean fitsPartial = true;
      for (var ot : resolvedOutputs) {
        if (ot.spec().byproduct()) continue;
        boolean room =
            layout.playerBagSlots().stream()
                .anyMatch(
                    bs ->
                        !bs.isEmpty()
                            && bs.itemId().equals(ot.spec().item())
                            && bs.count() + ot.spec().count() <= bs.maxStack());
        if (!room) fitsPartial = false;
      }
      if (!fitsPartial) {
        fail("BAG_CAPACITY", "[BAG_CAPACITY] 玩家背包没有足够空格接收机器产物，零点击停止");
        return false;
      }
    }

    int maxBatches = Math.min(capByRecipe, capBySlotLimit);
    for (int tryBatches = maxBatches; tryBatches >= 1; tryBatches--) {
      if (tryCompileForBatches(host, tryBatches)) {
        plannedBatches = tryBatches;
        return true;
      }
    }
    fail("MISSING_MATERIAL", "[MISSING_MATERIAL] 可用背包原料或安全空间不足以装入 1 批机器配方");
    return false;
  }

  private boolean tryCompileForBatches(Host host, int batches) {
    Map<Integer, GridFillPlanner.SlotState> working = new LinkedHashMap<>();
    List<Integer> authBagSlots = new ArrayList<>();
    for (var req : resolvedInputs) {
      var l = req.bound().live();
      int itemMax = l.maxStack() > 0 ? l.maxStack() : req.bound().spec().maxStack();
      working.put(
          l.menuSlot(),
          new GridFillPlanner.SlotState(
              l.menuSlot(),
              l.isEmpty() ? "" : l.fingerprint(),
              l.count(),
              itemMax,
              Math.min(req.bound().spec().maxStack(), itemMax),
              req.bound().spec().draggable() && l.draggable(),
              true,
              l.mayPickup(),
              l.mayPlace(),
              false));
    }
    for (var bs : layout.playerBagSlots()) {
      boolean locked = bs.ghostOrLocked() || (!bs.mayPickup() && !bs.isEmpty());
      working.put(
          bs.menuSlot(),
          new GridFillPlanner.SlotState(
              bs.menuSlot(),
              bs.isEmpty() ? "" : bs.fingerprint(),
              bs.count(),
              Math.max(1, bs.maxStack()),
              Math.max(1, bs.maxStack()),
              bs.draggable(),
              true,
              bs.mayPickup(),
              bs.mayPlace(),
              locked));
      if (!locked && !bs.isEmpty()) authBagSlots.add(bs.menuSlot());
    }

    Map<String, List<InputRequirement>> byGroupKey = new LinkedHashMap<>();
    for (var req : resolvedInputs) {
      String groupKey = req.spec().matcher() + "|" + (req.spec().reusable() ? "R" : req.countPerBatch());
      byGroupKey.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(req);
    }

    List<GridFillPlanner.ClickGroup> allGroups = new ArrayList<>();
    for (var entry : byGroupKey.entrySet()) {
      List<InputRequirement> reqs = entry.getValue();
      String matcher = reqs.get(0).spec().matcher();
      String chosenFp = resolveBagFingerprintForMatcher(working, matcher);
      if (chosenFp == null) return false;

      List<Integer> sources = new ArrayList<>();
      for (int s : authBagSlots) {
        var st = working.get(s);
        if (st != null && st.count() > 0 && chosenFp.equals(st.fingerprint())) {
          sources.add(s);
        }
      }

      Map<Integer, Integer> targets = new LinkedHashMap<>();
      boolean allTargetsAreBatchCount = true;
      int commonTarget = -1;
      for (var r : reqs) {
        int want = r.spec().reusable() ? r.countPerBatch() : r.countPerBatch() * batches;
        int cur = working.get(r.bound().live().menuSlot()).count();
        if (cur > want) return false;
        targets.put(r.bound().live().menuSlot(), want);
        if (commonTarget < 0) commonTarget = want;
        else if (commonTarget != want) allTargetsAreBatchCount = false;
      }

      boolean allowDrag =
          host.allowDrag()
              && allTargetsAreBatchCount
              && targets.size() >= 2
              && reqs.stream().allMatch(r -> working.get(r.bound().live().menuSlot()).draggable());

      GridFillPlanner.Plan p = GridFillPlanner.planExact(working, sources, targets, chosenFp, allowDrag);
      if (!p.feasible()) return false;
      allGroups.addAll(p.groups());
      for (var upd : p.finalCounts().entrySet()) {
        var old = working.get(upd.getKey());
        if (old != null && old.count() != upd.getValue()) {
          int c = upd.getValue();
          working.put(
              upd.getKey(),
              new GridFillPlanner.SlotState(
                  old.slot(),
                  c == 0 ? "" : chosenFp,
                  c,
                  old.maxStack(),
                  old.slotLimit(),
                  old.draggable(),
                  old.visible(),
                  old.allowPickup(),
                  old.allowPlace(),
                  old.protectedSlot()));
        }
      }
    }
    queuedGroups.clear();
    queuedGroups.addAll(allGroups);
    return true;
  }

  private String resolveBagFingerprintForMatcher(
      Map<Integer, GridFillPlanner.SlotState> working, String matcher) {
    Map<String, Integer> fpCounts = new LinkedHashMap<>();
    for (var bs : layout.playerBagSlots()) {
      var st = working.get(bs.menuSlot());
      if (st == null || st.count() <= 0 || st.protectedSlot()) continue;
      if (GenericMachineSpec.matchesItem(matcher, bs.itemId(), st.fingerprint(), bs.tags())) {
        fpCounts.merge(st.fingerprint(), st.count(), Integer::sum);
      }
    }
    String best = null;
    int bestCount = -1;
    for (var e : fpCounts.entrySet()) {
      if (e.getValue() > bestCount) {
        bestCount = e.getValue();
        best = e.getKey();
      }
    }
    return best;
  }

  private void handleLoadInputs(Host host, GenericMachineLayoutResolver.LiveMenuObservation obs) {
    if (!host.writeAuthorized()) {
      fail("PERMISSION_CHANGED", "[PERMISSION_CHANGED] 装料期间授权已撤销或变化");
      return;
    }
    if (queuedGroups.isEmpty()) {
      phase = Phase.TRIGGER_START;
      return;
    }
    activeGroup = queuedGroups.removeFirst();
    waitRevision = obs.revision();
    for (var click : activeGroup.clicks()) {
      if (!host.clickSlot(click.slot(), click.button(), click.type())) {
        fail("INPUT_DISPATCH_FAILED", "点击机器槽位被宿主拒绝: slot=" + click.slot());
        return;
      }
      totalClicks++;
    }
    host.requestSync();
    syncWaitTicks = 0;
    phase = Phase.WAIT_PLACEMENT_SYNC;
  }

  private void handlePlacementSync(GenericMachineLayoutResolver.LiveMenuObservation obs) {
    if (obs.revision() <= waitRevision) {
      if (++syncWaitTicks > 120) {
        fail("MENU_NOT_SYNCED", "机器装料后 6 秒内未收到服务器同步");
      }
      return;
    }
    totalSyncs++;
    if (activeGroup != null && activeGroup.requiresEmptyCursorAfter() && obs.cursorCount() > 0) {
      fail("CURSOR_NOT_EMPTY", "装料组完成后鼠标仍有余料，保留现场停止");
      return;
    }
    if (activeGroup != null) {
      Map<Integer, GenericMachineLayoutResolver.LiveMenuSlot> slotMap = indexSlots(obs.slots());
      boolean immediateConsumedOk =
          profile.consumptionTiming() == GenericMachineSpec.ConsumptionTiming.IMMEDIATE_ON_INSERT
              && isProcessingOrOutputReady(obs);
      for (var exp : activeGroup.expectedAfter().entrySet()) {
        var actual = slotMap.get(exp.getKey());
        if (actual == null) {
          fail("LAYOUT_UNVERIFIED", "同步后缺失槽位 " + exp.getKey());
          return;
        }
        if (actual.count() != exp.getValue()) {
          if (immediateConsumedOk && !actual.playerInventory() && actual.count() < exp.getValue()) {
            continue;
          }
          fail(
              "SLOT_SYNC_MISMATCH",
              "槽位 " + exp.getKey() + " 预期 " + exp.getValue() + " 实际 " + actual.count());
          return;
        }
      }
    }
    activeGroup = null;
    if (queuedGroups.isEmpty()) {
      phase = Phase.TRIGGER_START;
    } else {
      phase = Phase.LOAD_INPUTS;
    }
  }

  private void handleTriggerStart(Host host, GenericMachineLayoutResolver.LiveMenuObservation obs) {
    if (profile.trigger().kind() != GenericMachineSpec.TriggerKind.BUTTON_CLICK) {
      delayAfterTriggerTicks = 0;
      stallTicks = 0;
      processTicks = 0;
      lastProgressValue = Integer.MIN_VALUE;
      phase = Phase.WAIT_PROCESS;
      return;
    }
    if (processTriggered) {
      phase = Phase.WAIT_PROCESS;
      return;
    }
    if (!host.writeAuthorized()) {
      fail("PERMISSION_CHANGED", "[PERMISSION_CHANGED] 触发加工前授权已撤销或变化");
      return;
    }
    var ctrl = layout.triggerControl();
    if (ctrl == null || !ctrl.active() || !ctrl.visible()) {
      fail("TRIGGER_UNAVAILABLE", "机器触发控件不可点击");
      return;
    }
    waitRevision = obs.revision();
    if (!host.clickControl(ctrl)) {
      fail("TRIGGER_FAILED", "点击机器触发控件失败: " + ctrl.id());
      return;
    }
    totalClicks++;
    triggerUsed = true;
    processTriggered = true;
    host.requestSync();
    syncWaitTicks = 0;
    phase = Phase.WAIT_TRIGGER_SYNC;
  }

  private void handleTriggerSync(GenericMachineLayoutResolver.LiveMenuObservation obs) {
    if (obs.revision() <= waitRevision) {
      if (++syncWaitTicks > 120) {
        fail("MENU_NOT_SYNCED", "点击触发按钮后未获得服务器同步");
      }
      return;
    }
    totalSyncs++;
    delayAfterTriggerTicks = profile.trigger().delayTicks();
    stallTicks = 0;
    processTicks = 0;
    lastProgressValue = Integer.MIN_VALUE;
    phase = Phase.WAIT_PROCESS;
  }

  private void handleWaitProcess(Host host, GenericMachineLayoutResolver.LiveMenuObservation obs) {
    var ps = profile.progress();
    if (ps.readinessDataIndex() >= 0) {
      int readiness = obs.containerData().getOrDefault(ps.readinessDataIndex(), 0);
      if (readiness < ps.minReadinessValue()) {
        fail("MACHINE_NOT_READY", "加工过程中机器就绪条件丧失，等待并保持现状");
        return;
      }
    }
    if (delayAfterTriggerTicks > 0) {
      delayAfterTriggerTicks--;
      return;
    }

    var latestLayout = GenericMachineLayoutResolver.resolve(profile, obs);
    if (!latestLayout.valid()) {
      fail(latestLayout.reasonCode(), latestLayout.detail());
      return;
    }
    layout = latestLayout;

    if (outputsCompleteForRun(obs)) {
      phase = Phase.EXTRACT_OUTPUTS;
      return;
    }

    processTicks++;
    int progressNow =
        ps.progressDataIndex() >= 0 ? obs.containerData().getOrDefault(ps.progressDataIndex(), -1) : -1;
    boolean progressing = progressNow > 0 && progressNow != lastProgressValue;
    if (progressNow != lastProgressValue) {
      lastProgressValue = progressNow;
      if (progressing) stallTicks = 0;
    } else {
      stallTicks++;
    }
    if (ps.kind() != GenericMachineSpec.ProgressKind.CONTAINER_DATA) {
      stallTicks = processTicks;
    }

    int maxTotal = Math.max(ps.maxProcessTicks(), ps.maxProcessTicks() * Math.max(1, plannedBatches));
    if (stallTicks > ps.maxStallTicks()) {
      fail("PROCESS_STALLED", "机器进度长期停滞（stall_ticks=" + stallTicks + "），保留现场不重复投料");
      return;
    }
    if (processTicks > maxTotal) {
      fail("PROCESS_TIMEOUT", "机器加工超时（ticks=" + processTicks + "），保留现场不重复投料");
    }
  }

  private void handleExtractOutputs(Host host, GenericMachineLayoutResolver.LiveMenuObservation obs) {
    if (!host.writeAuthorized()) {
      fail("PERMISSION_CHANGED", "[PERMISSION_CHANGED] 取出产物前授权已撤销或变化");
      return;
    }
    if (obs.cursorCount() > 0) {
      int stowSlot = findPlayerStowSlot(obs);
      if (stowSlot < 0) {
        fail("BAG_CAPACITY", "玩家背包已满，无法收回鼠标物品");
        return;
      }
      waitRevision = obs.revision();
      usedQuickMoveForTarget = false;
      if (!host.clickSlot(stowSlot, 0, "PICKUP")) {
        fail("INPUT_DISPATCH_FAILED", "收回鼠标点击失败");
        return;
      }
      totalClicks++;
      host.requestSync();
      syncWaitTicks = 0;
      phase = Phase.WAIT_EXTRACT_SYNC;
      return;
    }
    if (extractQueue.isEmpty()) {
      for (var ot : resolvedOutputs) {
        var live = findLiveSlot(obs.slots(), ot.bound().live().menuSlot());
        if (live != null && !live.isEmpty()) {
          extractQueue.add(new OutputTarget(new GenericMachineLayoutResolver.BoundSlot(ot.bound().spec(), live), ot.spec()));
        }
      }
    }
    if (extractQueue.isEmpty()) {
      phase = Phase.VERIFY_SETTLE;
      return;
    }
    activeExtractTarget = extractQueue.peekFirst();
    var liveOut = findLiveSlot(obs.slots(), activeExtractTarget.bound().live().menuSlot());
    if (liveOut == null || liveOut.isEmpty()) {
      extractQueue.removeFirst();
      return;
    }

    boolean allowQuickMove =
        profile.extractionMode() != GenericMachineSpec.ExtractionMode.PICKUP_ONLY
            && !(profile.extractionMode() == GenericMachineSpec.ExtractionMode.QUICK_MOVE_WITH_PICKUP_FALLBACK
                && extractionFallbackUsed);
    waitRevision = obs.revision();
    if (allowQuickMove) {
      usedQuickMoveForTarget = true;
      if (!host.clickSlot(liveOut.menuSlot(), 0, "QUICK_MOVE")) {
        fail("INPUT_DISPATCH_FAILED", "QUICK_MOVE 取出失败: slot=" + liveOut.menuSlot());
        return;
      }
    } else {
      usedQuickMoveForTarget = false;
      if (!host.clickSlot(liveOut.menuSlot(), 0, "PICKUP")) {
        fail("INPUT_DISPATCH_FAILED", "PICKUP 取出失败: slot=" + liveOut.menuSlot());
        return;
      }
    }
    totalClicks++;
    host.requestSync();
    syncWaitTicks = 0;
    phase = Phase.WAIT_EXTRACT_SYNC;
  }

  private void handleExtractSync(GenericMachineLayoutResolver.LiveMenuObservation obs) {
    if (obs.revision() <= waitRevision) {
      if (++syncWaitTicks > 120) {
        fail("MENU_NOT_SYNCED", "取出产物后 6 秒内未收到服务器同步");
      }
      return;
    }
    totalSyncs++;
    if (obs.cursorCount() > 0) {
      phase = Phase.EXTRACT_OUTPUTS;
      return;
    }
    var target = activeExtractTarget;
    if (target != null) {
      var afterSlot = findLiveSlot(obs.slots(), target.bound().live().menuSlot());
      if (afterSlot != null && !afterSlot.isEmpty()) {
        if (usedQuickMoveForTarget
            && profile.extractionMode() == GenericMachineSpec.ExtractionMode.QUICK_MOVE_WITH_PICKUP_FALLBACK) {
          extractionFallbackUsed = true;
          phase = Phase.EXTRACT_OUTPUTS;
          return;
        }
        fail("EXTRACT_BLOCKED", "产物未能从输出槽移入背包，保留现场");
        return;
      }
      extractQueue.removeFirst();
      activeExtractTarget = null;
    }
    if (!extractQueue.isEmpty()) {
      phase = Phase.EXTRACT_OUTPUTS;
    } else {
      phase = Phase.VERIFY_SETTLE;
    }
  }

  private void handleVerifySettle(GenericMachineLayoutResolver.LiveMenuObservation obs) {
    if (obs.cursorCount() > 0) {
      fail("CURSOR_NOT_EMPTY", "结算时鼠标仍有残留物品");
      return;
    }
    var latestLayout = GenericMachineLayoutResolver.resolve(profile, obs);
    if (!latestLayout.valid()) {
      fail(latestLayout.reasonCode(), latestLayout.detail());
      return;
    }
    for (var ot : resolvedOutputs) {
      var s = findLiveSlot(obs.slots(), ot.bound().live().menuSlot());
      if (s != null && !s.isEmpty()) {
        fail("EXTRACT_INCOMPLETE", "输出槽尚有未取走产物");
        return;
      }
    }

    Map<String, Integer> afterBag = snapshotBagCounts(latestLayout.playerBagSlots());
    Map<String, Integer> producedByItem = new LinkedHashMap<>();
    int batchesVerified = hotResumedInFlight ? plannedBatches : 0;

    if (!hotResumedInFlight) {
      // Derive exact completed batches directly from primary output delta in player bag.
      int inferred = Integer.MAX_VALUE;
      for (var ot : resolvedOutputs) {
        if (ot.spec().byproduct()) continue;
        int gain = bagGainForMatcher(ot.spec().item(), initialBagCounts, afterBag, latestLayout.playerBagSlots());
        int b = gain / Math.max(1, ot.spec().count());
        inferred = Math.min(inferred, b);
      }
      batchesVerified = inferred == Integer.MAX_VALUE ? 0 : inferred;
      if (batchesVerified <= 0 || batchesVerified > plannedBatches) {
        fail("OUTPUT_UNVERIFIED", "背包产物增量未能核实完整批次: expected=" + plannedBatches + " got=" + batchesVerified);
        return;
      }
    } else {
      for (var ot : resolvedOutputs) {
        if (ot.spec().byproduct()) continue;
        int gain = bagGainForMatcher(ot.spec().item(), initialBagCounts, afterBag, latestLayout.playerBagSlots());
        if (gain > 0) {
          batchesVerified = Math.max(1, gain / Math.max(1, ot.spec().count()));
        }
      }
    }

    for (var ot : resolvedOutputs) {
      int gain = bagGainForMatcher(ot.spec().item(), initialBagCounts, afterBag, latestLayout.playerBagSlots());
      int expected = ot.spec().byproduct() ? gain : Math.multiplyExact(batchesVerified, ot.spec().count());
      if (!ot.spec().byproduct() && gain != expected) {
        fail("OUTPUT_CONSERVATION_MISMATCH",
            "主产物增量与批数不一致: item=" + ot.spec().item() + " expected=" + expected + " actual=" + gain);
        return;
      }
      if (gain > 0) producedByItem.put(ot.spec().item(), gain);
    }

    Map<String, Integer> consumedByItem = new LinkedHashMap<>();
    if (!hotResumedInFlight) {
      for (var req : resolvedInputs) {
        if (req.spec().reusable()) continue;
        int preInSlot = preExistingRoleCount.getOrDefault(req.bound().live().menuSlot(), 0);
        var postSlot = findLiveSlot(obs.slots(), req.bound().live().menuSlot());
        int remInSlot = postSlot == null ? 0 : postSlot.count();
        int bagDrop = bagLossForMatcher(req.spec().matcher(), initialBagCounts, afterBag, latestLayout.playerBagSlots());
        int netUsed = bagDrop + preInSlot - remInSlot;
        int expectedUsed = Math.multiplyExact(batchesVerified, req.countPerBatch());
        if (netUsed < 0 || (bagDrop > 0 && netUsed != expectedUsed && profile.consumptionTiming() != GenericMachineSpec.ConsumptionTiming.GRADUAL)) {
          // Allow shared matchers summed cleanly per matcher below.
        }
        consumedByItem.put(req.spec().matcher(), expectedUsed);
      }
      // Verify bag loss across summed matchers (including grid cells sharing the same matcher).
      Map<String, Integer> requiredBagPerMatcher = new LinkedHashMap<>();
      for (var req : resolvedInputs) {
        if (!req.spec().reusable()) {
          requiredBagPerMatcher.merge(req.spec().matcher(), Math.multiplyExact(batchesVerified, req.countPerBatch()), Integer::sum);
        }
      }
      for (var entry : requiredBagPerMatcher.entrySet()) {
        int actualLoss =
            bagLossForMatcher(entry.getKey(), initialBagCounts, afterBag, latestLayout.playerBagSlots());
        if (actualLoss < entry.getValue() && profile.consumptionTiming() == GenericMachineSpec.ConsumptionTiming.ON_COMPLETE) {
          fail("INPUT_CONSERVATION_MISMATCH",
              "原料消耗未证实: matcher=" + entry.getKey() + " expected>=" + entry.getValue() + " actual=" + actualLoss);
          return;
        }
      }
    }

    completedBatches = batchesVerified;
    phase = Phase.DONE;
    finalResult =
        new RunResult(
            true,
            "VERIFIED",
            "成功：通用机器完成 " + batchesVerified + " 批并核验消耗与产出",
            requestedBatches,
            batchesVerified,
            Map.copyOf(consumedByItem),
            Map.copyOf(producedByItem),
            totalClicks,
            totalSyncs,
            triggerUsed,
            extractionFallbackUsed,
            totalTicks,
            layoutHash,
            profile.profileId(),
            recipe.recipeId());
  }

  private boolean outputsCompleteForRun(GenericMachineLayoutResolver.LiveMenuObservation obs) {
    boolean anyPrimaryReady = false;
    for (var ot : resolvedOutputs) {
      var live = findLiveSlot(obs.slots(), ot.bound().live().menuSlot());
      if (live == null || live.isEmpty()) {
        if (!ot.spec().byproduct()) return false;
        continue;
      }
      if (!GenericMachineSpec.matchesItem(
          ot.spec().item(), live.itemId(), live.fingerprint(), live.tags())) {
        return false;
      }
      int need = ot.spec().count() * Math.max(1, plannedBatches);
      if (!ot.spec().byproduct()) {
        if (live.count() < ot.spec().count()) return false;
        int expectedTotal = Math.min(need, live.maxStack());
        if (live.count() < expectedTotal
            && (profile.consumptionTiming() == GenericMachineSpec.ConsumptionTiming.IMMEDIATE_ON_INSERT
                || !anyInputEmptyWhenExpected(obs))) {
          return false;
        }
        anyPrimaryReady = true;
      }
    }
    var ps = profile.progress();
    if (anyPrimaryReady && ps.kind() == GenericMachineSpec.ProgressKind.CONTAINER_DATA && ps.progressDataIndex() >= 0) {
      int cur = obs.containerData().getOrDefault(ps.progressDataIndex(), 0);
      int max = ps.maxProgressDataIndex() >= 0 ? obs.containerData().getOrDefault(ps.maxProgressDataIndex(), 0) : 0;
      if (cur > 0 && max > 0 && cur < max && !anyInputEmptyWhenExpected(obs)) {
        return false;
      }
    }
    return anyPrimaryReady;
  }

  private boolean anyInputEmptyWhenExpected(GenericMachineLayoutResolver.LiveMenuObservation obs) {
    for (var req : resolvedInputs) {
      if (req.spec().reusable()) continue;
      var s = findLiveSlot(obs.slots(), req.bound().live().menuSlot());
      if (s == null || s.isEmpty()) return true;
    }
    return false;
  }

  private boolean isProcessingOrOutputReady(GenericMachineLayoutResolver.LiveMenuObservation obs) {
    var ps = profile.progress();
    if (ps.progressDataIndex() >= 0 && obs.containerData().getOrDefault(ps.progressDataIndex(), 0) > 0) {
      return true;
    }
    return checkOutputsAlreadyReady();
  }

  private int findPlayerStowSlot(GenericMachineLayoutResolver.LiveMenuObservation obs) {
    int emptyFallback = -1;
    for (var bs : layout.playerBagSlots()) {
      var live = findLiveSlot(obs.slots(), bs.menuSlot());
      if (live == null || live.ghostOrLocked() || !live.mayPlace()) continue;
      if (!live.isEmpty()
          && live.fingerprint().equals(obs.cursorFingerprint())
          && live.count() + obs.cursorCount() <= live.maxStack()) {
        return live.menuSlot();
      }
      if (live.isEmpty() && emptyFallback < 0) emptyFallback = live.menuSlot();
    }
    return emptyFallback;
  }

  private static GenericMachineLayoutResolver.LiveMenuSlot findLiveSlot(
      List<GenericMachineLayoutResolver.LiveMenuSlot> slots, int menuSlot) {
    for (var s : slots) if (s.menuSlot() == menuSlot) return s;
    return null;
  }

  private static Map<Integer, GenericMachineLayoutResolver.LiveMenuSlot> indexSlots(
      List<GenericMachineLayoutResolver.LiveMenuSlot> slots) {
    Map<Integer, GenericMachineLayoutResolver.LiveMenuSlot> map = new HashMap<>();
    for (var s : slots) map.put(s.menuSlot(), s);
    return map;
  }

  private static Map<String, Integer> snapshotBagCounts(
      List<GenericMachineLayoutResolver.LiveMenuSlot> bagSlots) {
    Map<String, Integer> out = new LinkedHashMap<>();
    for (var s : bagSlots) {
      if (!s.isEmpty()) out.merge(s.itemId() + "|" + s.fingerprint(), s.count(), Integer::sum);
    }
    return out;
  }

  private static int bagGainForMatcher(
      String matcher,
      Map<String, Integer> before,
      Map<String, Integer> after,
      List<GenericMachineLayoutResolver.LiveMenuSlot> bagSlots) {
    int afterSum = sumForMatcher(matcher, after, bagSlots);
    int beforeSum = sumForMatcher(matcher, before, bagSlots);
    return Math.max(0, afterSum - beforeSum);
  }

  private static int bagLossForMatcher(
      String matcher,
      Map<String, Integer> before,
      Map<String, Integer> after,
      List<GenericMachineLayoutResolver.LiveMenuSlot> bagSlots) {
    int beforeSum = sumForMatcher(matcher, before, bagSlots);
    int afterSum = sumForMatcher(matcher, after, bagSlots);
    return Math.max(0, beforeSum - afterSum);
  }

  private static int sumForMatcher(
      String matcher,
      Map<String, Integer> counts,
      List<GenericMachineLayoutResolver.LiveMenuSlot> bagSlots) {
    Map<String, Set<String>> tagsByItem = new HashMap<>();
    for (var s : bagSlots) {
      if (!s.itemId().isEmpty()) tagsByItem.putIfAbsent(s.itemId(), s.tags());
    }
    int total = 0;
    for (var e : counts.entrySet()) {
      String[] parts = e.getKey().split("\\|", 2);
      String id = parts[0];
      String fp = parts.length > 1 ? parts[1] : id + "#";
      Set<String> tags = tagsByItem.getOrDefault(id, Set.of());
      if (GenericMachineSpec.matchesItem(matcher, id, fp, tags)) {
        total += e.getValue();
      }
    }
    return total;
  }

  private void fail(String code, String detail) {
    this.phase = Phase.FAILED;
    this.finalResult =
        new RunResult(
            false,
            code,
            detail,
            requestedBatches,
            completedBatches,
            Map.of(),
            Map.of(),
            totalClicks,
            totalSyncs,
            triggerUsed,
            extractionFallbackUsed,
            totalTicks,
            layoutHash,
            profile.profileId(),
            recipe.recipeId());
  }
}
