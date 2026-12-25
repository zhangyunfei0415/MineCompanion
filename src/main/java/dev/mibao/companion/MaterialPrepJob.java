package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;

/**
 * Mod-local execution coordinator for {@code material_prep}: supports zero-mod {@code S0} vanilla
 * workflows (chest -> table -> delivery chest), multi-batch crafting, capacity staging, and
 * cross-restart/session durable recovery.
 */
final class MaterialPrepJob extends Actions.Job {
  private static final RecipeDagPlanner.EffectiveRecipeCache SAMPLE_CACHE =
      new RecipeDagPlanner.EffectiveRecipeCache();
  private static final long PLAN_TTL_MS = 30L * 60L * 1000L;
  private static final Map<String, MaterialPrepPlan.PlanReport> PLANNED_REPORTS =
      new LinkedHashMap<>();
  private static final Map<String, JsonObject> PLANNED_SPEC = new LinkedHashMap<>();
  private static final Map<String, Long> PLANNED_AT = new LinkedHashMap<>();
  private static final Map<String, MaterialPrepJob> ACTIVE = new ConcurrentHashMap<>();

  private final String taskId;
  private final String planId;
  private final String idempotencyKey;
  private final long generation;
  private final String worldScope;
  private final String dimensionId;
  private final MaterialPrepPlan.QuantityMode quantityMode;
  private final List<MaterialPrepPlan.PhysicalContainer> sources;
  private final List<MaterialPrepPlan.PhysicalContainer> staging;
  private final MaterialPrepPlan.PhysicalContainer destination;
  private final List<MaterialPrepPlan.LineLedger> initialLines;
  private final Set<String> excluded;
  private final Map<String, Integer> manualFinish;
  private final boolean allowCraft;
  private final boolean allowWorldChanges;
  private final Map<String, Integer> deliveredByTask = new TreeMap<>();
  private final Deque<String> containersToObserve = new ArrayDeque<>();
  private final Map<String, MaterialPrepPlan.PhysicalContainer> observedContainers =
      new LinkedHashMap<>();
  private final Map<String, Integer> stagedByTask = new TreeMap<>();
  private Set<String> activeRecipeProtectedIds = Set.of();
  private BlockPos craftingTablePos;
  private Map<String, BlockPos> stations = Map.of();
  private QedCycle qedCycle;
  private int qedSyncWait;
  private String stationSkillId = "";
  private String stationMachineId = "";
  private JsonObject machineProcessSpec;
  private GenericMachineEngine.RunResult latestMachineRun;
  private final Map<String, String> potionRecipes = new TreeMap<>();
  private boolean scannedStations;
  private int stepBudget;
  private int consecutiveFailures;
  private boolean persistedBeforeWrite;
  private boolean terminal;
  private boolean writeBlocked;
  private boolean resultDelivered;
  private int operationSeq;
  private int capacityRecoveryAttempts;
  private String pendingOperationId = "";
  private CraftBatchJob.CraftOutcome craftProof;

  void acceptCraftOutcome(CraftBatchJob childJob, String recipe, CraftBatchJob.CraftOutcome outcome) {
    if (Actions.job != childJob || childJob.parentJob != this || !awaitingChild
        || !acceptsChildResult() || craftProof != null || outcome == null) return;
    var op = OperationLedger.find(taskRecord(), pendingOperationId);
    if (op != null && "craft".equals(Agent.str(op, "kind", ""))
        && recipe.equals(Agent.str(op, "item", ""))
        && outcome.requestedBatches() == Agent.number(op, "count", 0)) craftProof = outcome;
  }
  private final long startedNs = System.nanoTime();

  private MaterialPrepJob(
      String taskId,
      String planId,
      String idempotencyKey,
      long generation,
      MaterialPrepPlan.QuantityMode quantityMode,
      List<MaterialPrepPlan.PhysicalContainer> sources,
      List<MaterialPrepPlan.PhysicalContainer> staging,
      MaterialPrepPlan.PhysicalContainer destination,
      List<MaterialPrepPlan.LineLedger> initialLines,
      Set<String> excluded,
      Map<String, Integer> manualFinish,
      boolean allowCraft,
      boolean allowWorldChanges,
      Consumer<String> done) {
    super(done);
    this.taskId = taskId;
    this.planId = planId;
    this.idempotencyKey = idempotencyKey;
    this.generation = generation;
    this.worldScope = Store.scope();
    this.dimensionId =
        Minecraft.getInstance().level == null
            ? "unknown"
            : Minecraft.getInstance().level.dimension().location().toString();
    this.quantityMode = quantityMode;
    this.sources = sources;
    this.staging = staging == null ? List.of() : staging;
    this.destination = destination;
    this.initialLines = initialLines;
    this.excluded = excluded;
    this.manualFinish = manualFinish == null ? Map.of() : Map.copyOf(manualFinish);
    this.allowCraft = allowCraft;
    this.allowWorldChanges = allowWorldChanges;
    if (destination != null) containersToObserve.add(destination.canonicalKey());
    if (sources != null) {
      for (var s : sources) {
        if (s != null && !containersToObserve.contains(s.canonicalKey())) {
          containersToObserve.add(s.canonicalKey());
        }
      }
    }
    for (var s : this.staging) {
      if (s != null && !containersToObserve.contains(s.canonicalKey())) {
        containersToObserve.add(s.canonicalKey());
      }
    }
  }

  static void clearSessionState() {
    ACTIVE.clear();
    PLANNED_REPORTS.clear();
    PLANNED_SPEC.clear();
    PLANNED_AT.clear();
    SAMPLE_CACHE.clear();
  }

  static void onCancel(Actions.Job interrupted) {
    for (var running : ACTIVE.values()) {
      if (!running.owns(interrupted) || !ACTIVE.remove(running.taskId, running)) continue;
      running.terminal = true;
      running.writeBlocked = true;
      var rec = running.taskRecord();
      if (rec != null && running.worldScope.equals(Store.scope())
          && ProductionCheckpoint.generation(rec) == running.generation) {
        rec.addProperty("status", "paused");
        rec.addProperty("updated_at", java.time.Instant.now().toString());
        Store.saveWorld();
      }
    }
  }

  @Override
  void finish(String text) {
    if (!terminal) {
      finishTask("partial", Rules.clean(text, 180));
      return;
    }
    super.finish(text);
  }

  static void linkTransfer(JsonObject record, BlockPos pos, String fp, boolean deposit) {
    if (pos == null || !(Actions.job instanceof ContainerJob)
        || !(Actions.job.parentJob instanceof MaterialPrepJob parent) || !parent.acceptsChildResult()) return;
    var op = OperationLedger.find(parent.taskRecord(), parent.pendingOperationId);
    String target = parent.dimensionId + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ();
    if (op == null || !target.equals(Agent.str(op,"target",""))) return;
    String item = Agent.str(op,"item","");
    if (!(fp.equals(item) || fp.startsWith(item + "#sha256:"))
        || !(deposit ? Set.of("deposit","stage") : Set.of("fetch")).contains(Agent.str(op,"kind",""))) return;
    record.addProperty("prep_task", parent.taskId);
    record.addProperty("prep_generation", parent.generation);
    record.addProperty("prep_op", parent.pendingOperationId);
    record.addProperty("prep_target", target);
    op.addProperty("transfer_id", Agent.str(record,"operation",""));
    op.addProperty("transfer_fp", fp);
  }

  static JsonObject cachedSpec(String planId) {
    if (planId == null || planId.isBlank()) return null;
    JsonObject spec = PLANNED_SPEC.get(planId);
    return spec == null ? null : spec.deepCopy();
  }

  static void reconcileTransfers() {
    var mc = Minecraft.getInstance();
    if (Actions.job != null || mc.level == null || Store.data == null
        || Store.data.materialPrepTasks == null || Store.data.checkpoints == null) return;
    String dim = mc.level.dimension().location().toString();
    for (var proof : Store.data.checkpoints.values()) {
      if (proof == null || !proof.has("prep_task")) continue;
      String phase = Agent.str(proof, "phase", "");
      if (!"auto_reconciled".equals(phase) && !"transfer_partial".equals(phase)) continue;
      String id = Agent.str(proof,"prep_task","");
      var task = Store.data.materialPrepTasks.get(id);
      if (task == null || ACTIVE.containsKey(id)) continue;
      var op = OperationLedger.find(task, Agent.str(proof,"prep_op",""));
      if (op == null || "verified".equals(Agent.str(op,"state",""))) continue;
      var candidate = task.deepCopy();
      if (!OperationLedger.reconcileLinked(candidate, proof, Store.scope(), dim)) continue;
      Store.data.materialPrepTasks.put(id, candidate);
      if (!Store.saveWorld()) Store.data.materialPrepTasks.put(id, task);
    }
  }

  static boolean hasActiveTask(String taskId) {
    return taskId != null && ACTIVE.containsKey(taskId);
  }

  private static JsonObject rejected(String code, String message, String taskId) {
    var out = new JsonObject();
    out.addProperty("status", "rejected");
    out.addProperty("reason_code", code);
    out.addProperty("detail", message);
    if (taskId != null && !taskId.isBlank()) out.addProperty("task_id", taskId);
    return out;
  }

  static String handleReadOnly(JsonObject args) {
    String act = MaterialPrepArgs.action(args);
    if ("list_machine_skills".equals(act)) {
      String filter = Agent.str(args, "machine_skill", "");
      int offset = Math.max(0, Agent.number(args, "offset", 0));
      int limit = Math.max(1, Math.min(50, Agent.number(args, "limit", 20)));
      var map = Store.data == null ? Map.<String, JsonObject>of() : Store.data.machineSkills;
      return MachineSkillStore.listSummaries(map, filter, offset, limit).toString();
    }
    if ("status".equals(act)) {
      String id = Agent.str(args, "task_id", Agent.str(args, "plan_id", ""));
      var map = Store.data == null ? Map.<String, JsonObject>of() : Store.data.materialPrepTasks;
      if (!id.isBlank()) {
        JsonObject rec = map.get(id);
        if (rec == null) {
          var nf = new JsonObject();
          nf.addProperty("status", "not_found");
          nf.addProperty("task_id", id);
          return nf.toString();
        }
        if (args.has("offset") || args.has("limit")) {
          return PrepTaskSummary.operationPage(
                  rec, Agent.number(args, "offset", 0), Agent.number(args, "limit", 20))
              .toString();
        }
        return PrepTaskSummary.summarize(rec, ACTIVE.containsKey(id)).toString();
      }
      int offset = Math.max(0, Agent.number(args, "offset", 0));
      int limit = Math.max(1, Math.min(20, Agent.number(args, "limit", 10)));
      var arr = new JsonArray();
      int idx = 0;
      for (var e : map.entrySet()) {
        if (idx++ < offset) continue;
        arr.add(PrepTaskSummary.summarize(e.getValue(), ACTIVE.containsKey(e.getKey())));
        if (arr.size() >= limit) break;
      }
      var out = new JsonObject();
      out.addProperty("total", map.size());
      out.add("tasks", arr);
      return out.toString();
    }
    var planned = buildPlanFromArgs(args);
    if (!planned.error().isBlank()) return planned.toJson().toString();
    PLANNED_REPORTS.put(planned.planId(), planned);
    PLANNED_SPEC.put(planned.planId(), args.deepCopy());
    PLANNED_AT.put(planned.planId(), System.currentTimeMillis());
    var preview = planned.toJson();
    if (args.has("stations")) {
      var mc = Minecraft.getInstance();
      String dim = mc.level == null ? "unknown" : mc.level.dimension().location().toString();
      Map<String, BlockPos> stationPos = stationPositions(args, dim);
      preview.add("stations", args.get("stations").deepCopy());
      preview.addProperty("station_preflight", "pending_live_inventory_and_menu_checks");
      Map<String, Integer> deficitByItem = new HashMap<>();
      for (var line : planned.lines()) deficitByItem.put(line.item(), line.netDeficit());
      Set<String> stationHandled = new HashSet<>();
      if (!args.has("allow_craft") || args.get("allow_craft").getAsBoolean()) {
        if (args.has("items")) {
          var estimates = new JsonArray();
          for (var el : args.getAsJsonArray("items")) {
            var entry = el.getAsJsonObject();
            if (entry.has("potion")) {
              String pName = entry.get("potion").getAsString();
              String pKey = BrewJob.bottleKey(pName);
              if (stationPos.containsKey("brewing_stand")) stationHandled.add(pKey);
              if (!planned.excluded().contains(pKey)) {
                estimates.add(BrewRecipePlan.estimate(pName, deficitByItem.getOrDefault(pKey, 0)));
              }
            }
          }
          preview.add("cold_brew_estimates", estimates);
        }
        if (stationPos.containsKey("qed")) {
          stationHandled.add(QedStationContract.TORCH);
          for (var line : planned.lines()) {
            if (!QedStationContract.TORCH.equals(line.item()) || line.netDeficit() <= 0) continue;
            var cold = new JsonObject();
            cold.addProperty("cycles", line.netDeficit());
            cold.addProperty("lamps", 5 * line.netDeficit());
            cold.addProperty("logs", 2 * line.netDeficit());
            if (Store.config.legacyQedFallback) {
              try {
                QedCycle.checkRecipe();
                cold.addProperty("recipe_available", true);
              } catch (RuntimeException absent) {
                cold.addProperty("recipe_available", false);
              }
            } else {
              cold.addProperty("recipe_available", true);
              cold.addProperty("execution_path", "generic_machine");
            }
            for (String name : List.of("strong_regeneration", "strong_healing"))
              cold.add(name, BrewRecipePlan.estimate(name, line.netDeficit()));
            preview.add("cold_qed_estimate", cold);
          }
        }
        if (stationPos.containsKey("machine")
            && args.has("machine_process")
            && args.get("machine_process").isJsonObject()) {
          var mp = args.getAsJsonObject("machine_process");
          if (mp.has("outputs") && mp.get("outputs").isJsonArray()) {
            for (var oe : mp.getAsJsonArray("outputs")) {
              if (oe.isJsonObject() && oe.getAsJsonObject().has("item")) {
                stationHandled.add(Agent.str(oe.getAsJsonObject(), "item", ""));
              }
            }
          }
        }
      }
      if (!stationHandled.isEmpty()) {
        JsonArray linesArr = preview.getAsJsonArray("lines");
        JsonObject blockedObj = preview.getAsJsonObject("blocked");
        JsonObject missingObj = preview.getAsJsonObject("missing");
        for (var el : linesArr) {
          var lo = el.getAsJsonObject();
          String item = Agent.str(lo, "item", "");
          if (stationHandled.contains(item) && "blocked".equals(Agent.str(lo, "status", ""))) {
            lo.addProperty("status", "pending_station");
            lo.addProperty("block_reason", "待实时站台执行（需现场库存与菜单核验）");
            lo.addProperty("missing", 0);
            if (blockedObj != null) blockedObj.remove(item);
            if (missingObj != null) missingObj.remove(item);
          }
        }
      }
    }
    return preview.toString();
  }

  static Actions.Job startOrControl(JsonObject args, Consumer<String> done) {
    String act = MaterialPrepArgs.action(args);
    String key = Agent.str(args, "task_id", Agent.str(args, "plan_id", ""));
    if ("pause".equals(act) || "stop".equals(act)) return controlTask(act, key, done);
    if ("reconcile".equals(act)) return reconcileTask(key, done);
    if ("save_machine_skill".equals(act)) {
      if (Store.data == null || Store.data.machineSkills == null) {
        done.accept(rejected("PERSISTENCE_FAILED", "机器技能存储尚未加载", key).toString());
        return null;
      }
      JsonObject mp = args.getAsJsonObject("machine_process");
      String requestedSkillId = Agent.str(args, "machine_skill", Agent.str(mp, "skill_id", ""));
      String modelName = Agent.str(mp, "author_model", Store.config.model);
      boolean portableImport =
          mp.has("portable")
              && mp.get("portable").isJsonPrimitive()
              && mp.get("portable").getAsBoolean();
      MachineSkillStore.SkillRecord rec =
          portableImport
              ? MachineSkillStore.importPortableJson(
                  Store.data.machineSkills, mp, modelName, java.time.Instant.now())
              : MachineSkillStore.saveCandidate(
                  Store.data.machineSkills,
                  requestedSkillId,
                  modelName,
                  GenericMachineSpec.parseProfile(mp.getAsJsonObject("profile")),
                  GenericMachineSpec.parseRecipe(mp.getAsJsonObject("recipe")),
                  java.time.Instant.now());
      boolean saved = Store.saveWorld();
      var out = new JsonObject();
      out.addProperty("status", saved ? "verified" : "partial");
      out.addProperty("business_success", saved);
      out.addProperty("persisted", saved);
      out.addProperty("skill_id", rec.skillId());
      out.addProperty("skill_status", rec.status().name().toLowerCase(Locale.ROOT));
      out.addProperty("layout_hash", rec.layoutHash());
      done.accept(out.toString());
      return null;
    }
    if (Store.data == null || Store.data.materialPrepTasks == null) {
      done.accept(rejected("PERSISTENCE_FAILED", "世界任务存储尚未加载，未派发任何写入", key).toString());
      return null;
    }

    JsonObject effectiveArgs = args;
    String planId = Agent.str(args, "plan_id", "");
    String idKey = Agent.str(args, "idempotency_key", "");
    if ("resume".equals(act)) {
      var saved = Store.data.materialPrepTasks.get(key);
      if (saved == null) {
        var nf = new JsonObject();
        nf.addProperty("status", "not_found");
        nf.addProperty("task_id", key);
        nf.addProperty("reason_code", "TASK_NOT_FOUND");
        nf.addProperty("detail", "未找到持久化材料交付任务 " + key);
        done.accept(nf.toString());
        return null;
      }
      if (ProductionCheckpoint.isTerminal(saved)) {
        var out = PrepTaskSummary.summarize(saved, false);
        out.addProperty("replayed", true);
        done.accept(out.toString());
        return null;
      }
      if (ACTIVE.containsKey(key)) {
        done.accept(rejected("ALREADY_RUNNING", "该任务已有执行实例，先查询或停止原实例", key).toString());
        return null;
      }
      effectiveArgs = saved.has("spec") ? saved.getAsJsonObject("spec").deepCopy() : saved.deepCopy();
      if (!idKey.isBlank() && !idKey.equals(Agent.str(saved, "idempotency_key", ""))) {
        done.accept(rejected("IDEMPOTENCY_CONFLICT", "恢复键与原任务不一致", key).toString());
        return null;
      }
      if (idKey.isBlank()) {
        idKey =
            saved.has("idempotency_key")
                ? saved.get("idempotency_key").getAsString()
                : "legacy:" + key;
      }
      planId = saved.has("plan_id") ? saved.get("plan_id").getAsString() : planId;
    } else {
      if (!planId.isBlank()) {
        Long at = PLANNED_AT.get(planId);
        JsonObject cached = PLANNED_SPEC.get(planId);
        boolean expired =
            at == null || cached == null || System.currentTimeMillis() - at > PLAN_TTL_MS;
        if (expired && !args.has("items") && !args.has("blueprint")) {
          var out = rejected("PLAN_EXPIRED", "计划已过期或不属于当前会话，请重新 plan", key);
          out.addProperty("plan_id", planId);
          done.accept(out.toString());
          return null;
        }
        if (!expired) {
          effectiveArgs = cached.deepCopy();
          for (String overrideKey : List.of(
              "allow_craft",
              "allow_world_changes",
              "stations",
              "sources",
              "staging",
              "exclude_items",
              "machine_process",
              "machine_skill")) {
            if (args.has(overrideKey) && !args.get(overrideKey).isJsonNull()) {
              effectiveArgs.add(overrideKey, args.get(overrideKey).deepCopy());
            }
          }
        }
      }
      if (idKey.isBlank() && !planId.isBlank()) idKey = "plan:" + planId;
      if (idKey.isBlank()) idKey = UUID.randomUUID().toString();
    }

    var mc = Minecraft.getInstance();
    String dim = mc.level == null ? "unknown" : mc.level.dimension().location().toString();
    var existing = ProductionCheckpoint.findByKey(Store.data.materialPrepTasks, idKey);
    if (existing != null && !"resume".equals(act)) {
      var begin =
          ProductionCheckpoint.begin(
              Store.data.materialPrepTasks,
              idKey,
              effectiveArgs,
              planId,
              "",
              Store.scope(),
              dim);
      if (!"EXISTING".equals(begin.code())) {
        done.accept(rejected(begin.code(), begin.message(), begin.taskId()).toString());
        return null;
      }
      var out = PrepTaskSummary.summarize(existing, ACTIVE.containsKey(begin.taskId()));
      out.addProperty("replayed", true);
      out.addProperty(
          "next_action", ProductionCheckpoint.isTerminal(existing) ? "none" : "resume_if_needed");
      done.accept(out.toString());
      return null;
    }

    var freshReport = buildPlanFromArgs(effectiveArgs);
    if (!freshReport.error().isBlank()) {
      done.accept(freshReport.toJson().toString());
      return null;
    }
    String expectedHash = Agent.str(args, "plan_hash", "");
    if ("resume".equals(act)) {
      var saved = Store.data.materialPrepTasks.get(key);
      if (saved.has("bound_plan_hash")) expectedHash = saved.get("bound_plan_hash").getAsString();
      if (OperationLedger.hasOpen(saved) || OperationLedger.hasUnresolved(saved)) {
        done.accept(rejected("RECONCILE_REQUIRED", "原单仍有未核实动作，先核验原工位", key).toString());
        return null;
      }
    } else if (PLANNED_REPORTS.containsKey(planId) && expectedHash.isBlank()) {
      expectedHash = PLANNED_REPORTS.get(planId).planHash();
    }
    if (!expectedHash.isBlank() && !expectedHash.equals(freshReport.planHash())) {
      var diff = freshReport.toJson();
      diff.addProperty("status", "plan_drift");
      diff.addProperty("expected_plan_hash", expectedHash);
      done.accept(diff.toString());
      return null;
    }

    var dest = resolveContainer(effectiveArgs.get("destination"), dim);
    List<MaterialPrepPlan.PhysicalContainer> srcs = resolveSources(effectiveArgs.get("sources"), dim);
    List<MaterialPrepPlan.PhysicalContainer> stageSources =
        resolveSources(effectiveArgs.get("staging"), dim);
    List<MaterialPrepPlan.LineLedger> lines = parseLines(effectiveArgs, dest);
    Set<String> excluded = parseExcluded(effectiveArgs);
    Map<String, Integer> manualFinish = parseManualFinish(effectiveArgs);
    MaterialPrepPlan.QuantityMode qMode =
        MaterialPrepPlan.QuantityMode.parse(Agent.str(effectiveArgs, "quantity_mode", "target_stock"));
    boolean craft = !effectiveArgs.has("allow_craft") || effectiveArgs.get("allow_craft").getAsBoolean();
    boolean world =
        effectiveArgs.has("allow_world_changes")
            && effectiveArgs.get("allow_world_changes").getAsBoolean();

    String taskId;
    long generation;
    boolean created;
    JsonObject previous = null;
    if ("resume".equals(act)) {
      var saved = Store.data.materialPrepTasks.get(key);
      previous = saved.deepCopy();
      if (!ProductionCheckpoint.prepareResume(saved, Store.scope(), dim)) {
        done.accept(rejected("TASK_SCOPE_MISMATCH", "该任务属于其他世界或维度，不能在此恢复", key).toString());
        return null;
      }
      taskId = key;
      generation = ProductionCheckpoint.generation(saved);
      created = false;
    } else {
      var begin =
          ProductionCheckpoint.begin(
              Store.data.materialPrepTasks,
              idKey,
              effectiveArgs,
              planId,
              freshReport.planHash(),
              Store.scope(),
              dim);
      if (!"CREATED".equals(begin.code())) {
        done.accept(rejected(begin.code(), begin.message(), begin.taskId()).toString());
        return null;
      }
      taskId = begin.taskId();
      generation = 1;
      created = true;
    }

    var job =
        new MaterialPrepJob(
            taskId,
            planId,
            idKey,
            generation,
            qMode,
            srcs,
            stageSources,
            dest,
            lines,
            excluded,
            manualFinish,
            craft,
            world,
            done);
    job.stations = stationPositions(effectiveArgs, dim);
    job.stationSkillId = Agent.str(effectiveArgs, "machine_skill", "");
    if (effectiveArgs.has("machine_process") && effectiveArgs.get("machine_process").isJsonObject()) {
      job.machineProcessSpec = effectiveArgs.getAsJsonObject("machine_process").deepCopy();
    }
    if (effectiveArgs.has("stations")) {
      for (var el : effectiveArgs.getAsJsonArray("stations")) {
        if (!el.isJsonObject()) continue;
        var st = el.getAsJsonObject();
        String kind = Agent.str(st, "kind", "");
        if ("machine".equals(kind) || "qed".equals(kind)) {
          if (job.stationSkillId.isBlank()) job.stationSkillId = Agent.str(st, "skill_id", "");
          if (job.stationMachineId.isBlank()) job.stationMachineId = Agent.str(st, "machine_id", "");
        }
      }
    }
    if (effectiveArgs.has("items")) for (var el : effectiveArgs.getAsJsonArray("items")) {
      String potion = Agent.str(el.getAsJsonObject(), "potion", "");
      if (!potion.isEmpty()) job.potionRecipes.put(BrewJob.bottleKey(potion), potion);
    }
    if ("resume".equals(act)) {
      var saved = Store.data.materialPrepTasks.get(key);
      if (saved != null && saved.has("delivered") && saved.get("delivered").isJsonObject()) {
        for (var e : saved.getAsJsonObject("delivered").entrySet()) {
          if (e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isNumber()) {
            int prior = e.getValue().getAsInt();
            if (prior > 0) job.deliveredByTask.put(e.getKey(), prior);
          }
        }
      }
    }
    if (!job.persistBeforeWrite(effectiveArgs, freshReport, created)) {
      if (previous != null) Store.data.materialPrepTasks.put(key, previous);
      var fail = rejected("PERSISTENCE_FAILED", "任务状态未能写入世界文件，零写入派发", taskId);
      done.accept(fail.toString());
      return null;
    }
    PLANNED_AT.remove(planId);
    PLANNED_SPEC.remove(planId);
    PLANNED_REPORTS.remove(planId);
    return job;
  }

  private static Actions.Job controlTask(String act, String key, Consumer<String> done) {
    var tasks = Store.data == null ? null : Store.data.materialPrepTasks;
    var rec = tasks == null || key == null ? null : tasks.get(key);
    if (rec == null) {
      var out = new JsonObject();
      out.addProperty("status", "not_found");
      out.addProperty("task_id", key == null ? "" : key);
      done.accept(out.toString());
      return null;
    }
    if (ProductionCheckpoint.isTerminal(rec)) {
      done.accept(PrepTaskSummary.summarize(rec, ACTIVE.containsKey(key)).toString());
      return null;
    }
    var prevStatus = rec.has("status") ? rec.get("status").deepCopy() : null;
    var prevUpdated = rec.has("updated_at") ? rec.get("updated_at").deepCopy() : null;
    var prevDelivered = rec.has("delivered") ? rec.get("delivered").deepCopy() : null;
    String target = "stop".equals(act) ? "stopped" : "paused";
    rec.addProperty("status", target);
    rec.addProperty("updated_at", java.time.Instant.now().toString());
    boolean activeWasRunning = false;
    var running = ACTIVE.get(key);
    if (running != null) {
      activeWasRunning = true;
      running.writeBlocked = true;
      running.terminal = true;
      ACTIVE.remove(key, running);
      Agent.clearPendingApprovalFor(running);
      if (Actions.job == running || running.owns(Actions.job)) Actions.cancel();
      rec.add("delivered", Store.GSON.toJsonTree(running.deliveredByTask));
    }
    boolean saved = Store.saveWorld();
    if (!saved) {
      if (prevStatus != null) rec.add("status", prevStatus);
      else rec.remove("status");
      if (prevUpdated != null) rec.add("updated_at", prevUpdated);
      else rec.remove("updated_at");
      if (prevDelivered != null) rec.add("delivered", prevDelivered);
      else rec.remove("delivered");
    }
    if (running != null) running.deliverControlResult(key, target);
    var out = PrepTaskSummary.summarize(rec, ACTIVE.containsKey(key));
    out.addProperty("active_job", activeWasRunning);
    out.addProperty("persisted", saved);
    out.addProperty(
        "pending_operations",
        OperationLedger.count(rec, "intent") + OperationLedger.count(rec, "sent"));
    done.accept(out.toString());
    return null;
  }

  private static Actions.Job reconcileTask(String key, Consumer<String> done) {
    if (Actions.job == null && Store.data != null && Store.data.checkpoints != null
        && Store.data.materialPrepTasks != null && Store.data.materialPrepTasks.containsKey(key)) {
      RecoveryReview.autoReconcile(Store.data.checkpoints, Store::saveWorld, java.time.Instant.now(),
          MaterialTransferOperation::observePending);
      reconcileTransfers();
    }
    var rec = Store.data == null || Store.data.materialPrepTasks == null
        ? null
        : Store.data.materialPrepTasks.get(key);
    if (rec == null) {
      var out = new JsonObject();
      out.addProperty("status", "not_found");
      out.addProperty("task_id", key == null ? "" : key);
      done.accept(out.toString());
      return null;
    }
    var out = PrepTaskSummary.summarize(rec, ACTIVE.containsKey(key));
    int inFlight = OperationLedger.count(rec, "intent") + OperationLedger.count(rec, "sent");
    int unresolved = OperationLedger.count(rec, "unresolved");
    out.addProperty("in_flight_operations", inFlight);
    out.addProperty("unresolved_operations", unresolved);
    out.addProperty("needs_player_review", unresolved > 0);
    out.addProperty(
        "next_action",
        unresolved > 0
            ? "observe_station_then_reconcile"
            : inFlight > 0 ? "observe_before_any_write" : "resume_if_needed");
    Map<String, Integer> verifiedDelivered = new TreeMap<>();
    if (rec.has("delivered") && rec.get("delivered").isJsonObject()) {
      for (var e : rec.getAsJsonObject("delivered").entrySet()) {
        if (e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isNumber()) {
          verifiedDelivered.put(e.getKey(), e.getValue().getAsInt());
        }
      }
    }
    out.add(
        "handoff_summary",
        FieldSafetyPolicy.handoffSummary(
            key,
            Agent.str(rec, "world", Store.scope()),
            Agent.str(rec, "dimension", ""),
            verifiedDelivered,
            Map.of(),
            Agent.paused,
            false,
            Agent.enabled && !Agent.paused));
    done.accept(out.toString());
    return null;
  }

  private void deliverControlResult(String key, String target) {
    if (resultDelivered) return;
    resultDelivered = true;
    var out = new JsonObject();
    out.addProperty("status", target);
    out.addProperty("task_id", key);
    out.addProperty("business_success", false);
    out.addProperty("summary", "任务已按指定 task_id 暂停或停止；未自动取消其他作业");
    out.add("delivered", Store.GSON.toJsonTree(deliveredByTask));
    done.accept(out.toString());
  }

  private static MaterialPrepPlan.PlanReport buildPlanFromArgs(JsonObject args) {
    var mc = Minecraft.getInstance();
    String dim = mc.level == null ? "unknown" : mc.level.dimension().location().toString();
    var dest = resolveContainer(args.get("destination"), dim);
    List<MaterialPrepPlan.PhysicalContainer> srcs = resolveSources(args.get("sources"), dim);
    List<MaterialPrepPlan.LineLedger> lines = parseLines(args, dest);
    Set<String> excluded = parseExcluded(args);
    Map<String, Integer> manualFinish = parseManualFinish(args);
    MaterialPrepPlan.QuantityMode qMode =
        MaterialPrepPlan.QuantityMode.parse(Agent.str(args, "quantity_mode", "target_stock"));
    boolean craft = !args.has("allow_craft") || args.get("allow_craft").getAsBoolean();
    var positions = stationPositions(args, dim);
    boolean table =
        positions.containsKey("crafting_table")
            || (mc.level != null && mc.player != null && findNearbyTable(mc.player.blockPosition()) != null);
    var library = mc.level == null ? null : ClientRecipes.crafting();
    List<RecipePlanner.Recipe> recipes = library == null ? List.of() : library.plans();
    Map<String, Integer> held = plainBag();
    String planId = Agent.str(args, "plan_id", "plan_" + UUID.randomUUID().toString().substring(0, 8));
    int rev = Math.max(1, Agent.number(args, "scope_revision", 1));
    if (dest == null) throw new IllegalArgumentException("[CONTAINER_NOT_FOUND] 必须指定目的箱");
    var occupied = new HashSet<String>();
    occupied.add(dest.canonicalKey());
    for (var src : srcs) {
      if (!occupied.add(src.canonicalKey())) throw new IllegalArgumentException("[CONTAINER_ALIAS] 来源箱与目的箱或其他来源重叠");
    }
    for (var stage : resolveSources(args.get("staging"), dim)) {
      if (!occupied.add(stage.canonicalKey())) throw new IllegalArgumentException("[CONTAINER_ALIAS] 暂存箱与其他容器重叠");
    }
    var binding = new JsonObject();
    binding.addProperty("spec", ProductionCheckpoint.requestFingerprint(args));
    binding.addProperty("dim", dim);
    for (var station : positions.values()) {
      if (!occupied.add(dim + "|" + station.getX() + "," + station.getY() + "," + station.getZ()))
        throw new IllegalArgumentException("[STATION_ALIAS] 工位不能与其他工位或容器共用坐标");
    }
    positions.forEach((kind, pos) -> binding.addProperty(kind, pos.toShortString()));
    binding.add("sources", Store.GSON.toJsonTree(srcs.stream().map(MaterialPrepPlan.PhysicalContainer::canonicalKey).toList()));
    binding.add("staging", Store.GSON.toJsonTree(resolveSources(args.get("staging"), dim).stream()
        .map(MaterialPrepPlan.PhysicalContainer::canonicalKey).toList()));
    return MaterialPrepPlan.build(
        planId,
        qMode,
        rev,
        lines,
        excluded,
        manualFinish,
        srcs,
        dest,
        held,
        Map.of(),
        recipes,
        table,
        craft,
        SAMPLE_CACHE,
        Store.scope(),
        RecipeBridge.generation()).bind(CanonicalJson.serialize(binding));
  }

  private boolean persistBeforeWrite(
      JsonObject spec, MaterialPrepPlan.PlanReport report, boolean created) {
    if (Store.data == null || Store.data.materialPrepTasks == null) return false;
    var rec = Store.data.materialPrepTasks.get(taskId);
    if (rec == null) return false;
    rec.addProperty("schema_version", ProductionCheckpoint.SCHEMA_VERSION);
    rec.addProperty("task_id", taskId);
    rec.addProperty("plan_id", planId);
    rec.addProperty("plan_hash", report.planHash());
    rec.addProperty("bound_plan_hash", report.planHash());
    rec.addProperty("idempotency_key", idempotencyKey);
    rec.addProperty("status", "running");
    rec.addProperty("generation", generation);
    rec.addProperty("world", worldScope);
    rec.addProperty("dimension", dimensionId);
    rec.addProperty("updated_at", java.time.Instant.now().toString());
    rec.add("delivered", Store.GSON.toJsonTree(deliveredByTask));
    rec.add("report", report.toJson());
    rec.add("spec", spec.deepCopy());
    if (!rec.has("operations")) rec.add("operations", new JsonArray());
    if (!Store.saveWorld()) {
      if (created) Store.data.materialPrepTasks.remove(taskId);
      return false;
    }
    persistedBeforeWrite = true;
    ACTIVE.put(taskId, this);
    return true;
  }

  private JsonObject taskRecord() {
    return Store.data == null || Store.data.materialPrepTasks == null
        ? null
        : Store.data.materialPrepTasks.get(taskId);
  }

  @Override
  boolean acceptsChildResult() {
    if (terminal || ACTIVE.get(taskId) != this) return false;
    var rec = taskRecord();
    return rec != null && ProductionCheckpoint.generation(rec) == generation;
  }

  private boolean beginOperation(String kind, String item, int count, String target) {
    var rec = taskRecord();
    if (rec == null || terminal) return false;
    if (OperationLedger.hasUnresolved(rec) || OperationLedger.hasOpen(rec)
        || Store.data.materialPrepTasks.values().stream().anyMatch(other ->
            other != rec && OperationLedger.conflicts(other, worldScope, dimensionId, item, target))) {
      writeBlocked = true;
      finishTask("blocked", "[RECONCILE_REQUIRED] 存在未决或未结操作，先读证据，不派发新写入");
      return false;
    }
    var op =
        OperationLedger.reserve(
            rec,
            generation,
            ++operationSeq,
            kind,
            item,
            count,
            target,
            worldScope,
            dimensionId);
    if (op == null) {
      writeBlocked = true;
      finishTask("blocked", "[OP_IN_FLIGHT] 同一写入已登记或达到账本上限，禁止重复派发");
      return false;
    }
    String opId = op.get("op_id").getAsString();
    if (!Store.saveWorld()) {
      OperationLedger.remove(rec, opId);
      writeBlocked = true;
      finishTask("failed", "[PERSISTENCE_FAILED] 写前登记未落盘，零派发");
      return false;
    }
    pendingOperationId = opId;
    OperationLedger.markDispatched(rec, opId);
    return true;
  }

  private boolean matchesReceipt(TransferReceipt receipt) {
    JsonObject op = OperationLedger.find(taskRecord(), pendingOperationId);
    return op != null && receipt != null && receipt.epoch() == epoch
        && receipt.item().equals(Agent.str(op, "item", ""))
        && receipt.moved() > 0 && receipt.moved() <= Agent.number(op, "count", 0)
        && receipt.object().equals(Agent.str(op, "target", "").replace('|','@'));
  }

  static boolean isZeroWriteRejection(String result) {
    if (result == null || result.isBlank()) return false;
    if (result.startsWith("{")) {
      try {
        var o = JsonParser.parseString(result).getAsJsonObject();
        String status = Agent.str(o, "status", "");
        String reason = Agent.str(o, "reason_code", "");
        int rec = Agent.number(o, "received", 0);
        if ("rejected".equals(status)) return true;
        if (rec == 0
            && Set.of(
                    "MISSING_WATER",
                    "FILL_NOT_AUTHORIZED",
                    "WATER_SOURCE_INVALID",
                    "MISSING_EMPTY_BOTTLE",
                    "NO_BAG_SPACE_FOR_WATER_BOTTLES",
                    "WATER_SOURCE_INSUFFICIENT",
                    "WRONG_STATION",
                    "NO_STATION",
                    "SCREEN_BLOCKING",
                    "BREW_STAND_OCCUPIED",
                    "MISSING_MATERIAL")
                .contains(reason)) {
          return true;
        }
      } catch (RuntimeException ignored) {
      }
    }
    return result.contains("[PERMISSION_REQUIRED]")
        || result.contains("[INPUT_FOCUS]")
        || result.contains("[THREAT_ACTIVE]")
        || result.contains("[RECOVERY_REQUIRED]")
        || result.contains("[BUSY]")
        || result.contains("操作审批被拒绝")
        || result.contains("[APPROVAL_")
        || result.contains("[LOCAL_TEXT_ACTIVE]")
        || result.contains("[MENTION_EXPIRED]")
        || result.contains("[PERMISSION_DENIED]")
        || result.contains("[DRIVER_MISMATCH]")
        || result.contains("[WORK_CLAIM_SUPERSEDED]")
        || result.contains("[WORK_PENDING_VERIFICATION]")
        || result.contains("[TRANSFER_NOT_STARTED]")
        || result.contains("[CRAFT_BAG_CAPACITY]")
        || result.contains("WATER_SOURCE_INSUFFICIENT")
        || result.contains("NO_BAG_SPACE_FOR_WATER_BOTTLES")
        || result.contains("MISSING_WATER")
        || result.contains("FILL_NOT_AUTHORIZED")
        || result.contains("WATER_SOURCE_INVALID")
        || result.contains("MISSING_EMPTY_BOTTLE")
        || result.contains("MISSING_MATERIAL")
        || result.contains("INVALID_MENU")
        || result.contains("BREW_STAND_OCCUPIED")
        || result.contains("[CRAFT_LAYOUT_UNSUPPORTED]")
        || result.contains("尚未使用物品")
        || result.contains("未发送")
        || result.contains("no interaction sent")
        || result.contains("[LAYOUT_UNVERIFIED]")
        || result.contains("[MACHINE_NOT_READY]")
        || result.contains("[MACHINE_OCCUPIED]")
        || result.contains("AI 没有控制权");
  }

  private void cancelOperation(String evidence) {
    if (pendingOperationId.isEmpty()) return;
    String opId = pendingOperationId;
    pendingOperationId = "";
    var rec = taskRecord();
    if (rec == null) return;
    JsonObject beforeSettle = OperationLedger.snapshot(rec, opId);
    if (!OperationLedger.settle(
        rec,
        taskId,
        generation,
        worldScope,
        dimensionId,
        opId,
        "cancelled",
        0,
        0,
        evidence)) {
      writeBlocked = true;
      finishTask("blocked", "[RECONCILE_REQUIRED] 过期或不匹配的操作回执");
      return;
    }
    if (!Store.saveWorld()) {
      OperationLedger.restore(rec, opId, beforeSettle);
      writeBlocked = true;
      finishTask("blocked", "[PERSISTENCE_FAILED] 取消回执未能保存，已回滚内存并停止");
    }
  }

  private void settleOperation(boolean success, int observed, int verified, String evidence) {
    if (pendingOperationId.isEmpty()) return;
    String opId = pendingOperationId;
    pendingOperationId = "";
    var rec = taskRecord();
    if (rec == null) return;
    String state = success ? (verified > 0 ? "verified" : "observed") : "unresolved";
    JsonObject beforeSettle = OperationLedger.snapshot(rec, opId);
    if (!OperationLedger.settle(
        rec,
        taskId,
        generation,
        worldScope,
        dimensionId,
        opId,
        state,
        observed,
        verified,
        evidence)) {
      writeBlocked = true;
      finishTask("blocked", "[RECONCILE_REQUIRED] 过期或不匹配的操作回执");
      return;
    }
    if (success && verified > 0) stepBudget = 0;
    // Commit the cumulative delivered count and the receipt in the same world snapshot.
    var prior = rec.get("delivered");
    rec.add("delivered", OperationLedger.confirmedDeliveries(rec));
    if (!Store.saveWorld()) {
      rec.add("delivered", prior);
      OperationLedger.restore(rec, opId, beforeSettle);
      writeBlocked = true;
      finishTask("blocked", "[PERSISTENCE_FAILED] 操作回执未能保存，已回滚内存到派发态并停止后续写入");
      return;
    }
    rec.getAsJsonObject("delivered").entrySet().forEach(e ->
        deliveredByTask.put(e.getKey(), e.getValue().getAsInt()));
  }

  private List<InventoryCapacityPlanner.BagSlot> bagSlots() {
    var mc = Minecraft.getInstance();
    List<InventoryCapacityPlanner.BagSlot> slots = new ArrayList<>();
    if (mc.player == null) return slots;
    for (int i = 0; i < 36; i++) {
      var st = mc.player.getInventory().getItem(i);
      boolean protectedSlot =
          !st.isEmpty() && (st.hasTag() || LogisticsRuntime.protectedItem(st));
      slots.add(
          new InventoryCapacityPlanner.BagSlot(
              i,
              st.isEmpty() ? "" : WorldSense.fingerprint(st),
              st.getCount(),
              Math.max(1, st.getMaxStackSize()),
              protectedSlot,
              0));
    }
    return slots;
  }

  private static int itemMaxStack(String itemId) {
    if (itemId.startsWith("minecraft:potion#")) return 1;
    try {
      var rl = net.minecraft.resources.ResourceLocation.tryParse(itemId);
      if (rl == null) return 64;
      return Math.max(
          1, new ItemStack(net.minecraft.core.registries.BuiltInRegistries.ITEM.get(rl)).getMaxStackSize());
    } catch (RuntimeException unknownItem) {
      return 64;
    }
  }

  private List<String> observedStagingKeys() {
    List<String> keys = new ArrayList<>();
    for (var s : staging) {
      if (s != null && observedContainers.containsKey(s.canonicalKey())) keys.add(s.canonicalKey());
    }
    return keys;
  }

  /**
   * Ensures a fetch has a destination slot. It can compact the inventory or stage one owned stack
   * into an explicitly authorized container, but never drops items or invents storage.
   */
  private boolean ensureRoomFor(String itemId, int count) {
    if (count <= 0) return true;
    var slots = bagSlots();
    int maxStack = itemMaxStack(itemId);
    int existingRoom = 0;
    for (var s : slots) {
      if (s.protectedSlot() || s.count() == 0 || s.fingerprint() == null) continue;
      if (s.fingerprint().equals(itemId) || s.fingerprint().startsWith(itemId + "#")) {
        existingRoom += Math.max(0, Math.min(maxStack, s.maxStack()) - s.count());
      }
    }
    int requiredSlots = (Math.max(0, count - existingRoom) + maxStack - 1) / maxStack;
    if (requiredSlots <= 0) {
      capacityRecoveryAttempts = 0;
      return true;
    }
    return recoverCapacity(slots, requiredSlots, java.util.Set.of(itemId));
  }

  /**
   * Checks the peak occupancy of one crafting batch, including consumed inputs and stack merging,
   * and starts the same bounded compaction/staging recovery when the bag cannot safely hold output.
   * If an ingredient candidate cannot be resolved from the bag, the normal recipe planner decides.
   */
  private boolean ensureRoomForCraft(
      RecipeDagPlanner.DagStep step, List<RecipePlanner.Recipe> recipes) {
    if (step == null || recipes == null || recipes.isEmpty()) return true;
    RecipePlanner.Recipe found = null;
    for (var recipe : recipes) {
      if (recipe != null && step.recipeId().equals(recipe.id())) {
        found = recipe;
        break;
      }
    }
    if (found == null || found.ingredients() == null || found.ingredients().isEmpty()) return true;
    var slots = bagSlots();
    java.util.Set<String> protectedItemIds = new java.util.HashSet<>();
    for (var candidates : found.ingredients()) {
      if (candidates != null) protectedItemIds.addAll(candidates);
    }
    Map<String, Integer> remaining = new LinkedHashMap<>();
    for (var s : slots) {
      if (!s.protectedSlot()
          && s.count() > 0
          && s.fingerprint() != null
          && !s.fingerprint().isEmpty()) {
        remaining.merge(s.fingerprint(), s.count(), Integer::sum);
      }
    }
    Map<String, Integer> removals = new LinkedHashMap<>();
    for (var candidates : found.ingredients()) {
      if (candidates == null || candidates.isEmpty()) continue;
      String picked = null;
      for (var entry : remaining.entrySet()) {
        if (entry.getValue() <= 0) continue;
        String itemId = entry.getKey().split("#", 2)[0];
        if (candidates.contains(itemId)) {
          picked = entry.getKey();
          break;
        }
      }
      if (picked == null) return true;
      remaining.merge(picked, -1, Integer::sum);
      removals.merge(picked, 1, Integer::sum);
    }
    String outId = step.outputItem() == null ? "" : step.outputItem();
    int hash = outId.indexOf('#');
    if (hash >= 0) outId = outId.substring(0, hash);
    if (outId.isEmpty()) return true;
    String outFp = outId;
    int maxStack = 64;
    int perBatch = Math.max(1, found.amount());
    try {
      var rl = net.minecraft.resources.ResourceLocation.tryParse(outId);
      if (rl != null) {
        var output = new ItemStack(net.minecraft.core.registries.BuiltInRegistries.ITEM.get(rl));
        outFp = WorldSense.fingerprint(output);
        maxStack = Math.max(1, output.getMaxStackSize());
      }
    } catch (RuntimeException unknownOutput) {
      return true;
    }
    var addition =
        new InventoryCapacityPlanner.ItemSpec(outFp, perBatch, maxStack);
    var report =
        InventoryCapacityPlanner.simulateOccupancy(
            slots, removals, List.of(addition), List.of(), null);
    if (report.fits()) {
      capacityRecoveryAttempts = 0;
      return true;
    }
    protectedItemIds.add(outId);
    int requiredSlots =
        Math.max(1, report.emptySlotsBefore() + report.deficitSlots());
    return recoverCapacity(slots, requiredSlots, protectedItemIds);
  }

  private boolean recoverCapacity(
      List<InventoryCapacityPlanner.BagSlot> slots,
      int requiredSlots,
      java.util.Set<String> protectedItemIds) {
    int empty = 0;
    for (var s : slots) if (!s.protectedSlot() && s.count() == 0) empty++;
    if (requiredSlots <= empty) {
      capacityRecoveryAttempts = 0;
      return true;
    }

    var protectedIds = new HashSet<>(protectedItemIds);
    protectedIds.addAll(activeRecipeProtectedIds);
    if (stations.containsKey("qed")) {
      protectedIds.add(QedStationContract.LAMP);
      for (String item : plainBag().keySet()) if (QedCycle.log(item)) protectedIds.add(item);
    }
    for (var line : initialLines) protectedIds.add(line.item().split("#", 2)[0]);
    if (stations.containsKey("brewing_stand")) {
      protectedIds.addAll(Set.of("minecraft:glass_bottle", "minecraft:potion", "minecraft:blaze_powder",
          "minecraft:water_bucket", "minecraft:nether_wart", "minecraft:glowstone_dust",
          "minecraft:ghast_tear", "minecraft:glistering_melon_slice", "minecraft:magma_cream"));
    }
    var plan =
        InventoryCapacityPlanner.planSpaceRecovery(
            slots, requiredSlots, observedStagingKeys(), true, protectedIds);
    if (plan.strategy() == InventoryCapacityPlanner.RecoveryStrategy.NONE_NEEDED) {
      capacityRecoveryAttempts = 0;
      return true;
    }
    if (plan.strategy() == InventoryCapacityPlanner.RecoveryStrategy.COMPACT_INVENTORY) {
      if (Minecraft.getInstance().screen != null) {
        child("close_screen", new JsonObject(), r -> {});
        return false;
      }
      if (++capacityRecoveryAttempts > 2) {
        finishTask("blocked", plan.reason());
        return false;
      }
      child(
          "organize_inventory",
          new JsonObject(),
          r -> {
            if (Rules.actionFailed(r)) consecutiveFailures++;
            else consecutiveFailures = 0;
          });
      return false;
    }
    if (plan.strategy() == InventoryCapacityPlanner.RecoveryStrategy.STAGE_TO_CONTAINER
        && !plan.stagingManifest().isEmpty()) {
      var target = findObservedStaging(plan.stagingManifest().get(0).containerRef());
      if (target == null) {
        finishTask("blocked", "[STAGING_UNOBSERVED] 暂存箱未完成观察，不能写入");
        return false;
      }
      if (Minecraft.getInstance().screen != null) {
        child("close_screen", new JsonObject(), r -> {});
        return false;
      }
      if (++capacityRecoveryAttempts > 2) {
        finishTask("blocked", plan.reason());
        return false;
      }
      var entry = plan.stagingManifest().get(0);
      int amount = Math.min(64, Math.max(0, entry.count()));
      if (amount <= 0) {
        finishTask("blocked", plan.reason());
        return false;
      }
      var args = new JsonObject();
      args.addProperty("x", target.x());
      args.addProperty("y", target.y());
      args.addProperty("z", target.z());
      args.addProperty("item", entry.fingerprint());
      args.addProperty("count", amount);
      Actions.lastTransfer = null;
      if (!beginOperation("stage", entry.fingerprint(), amount, target.canonicalKey())) return false;
      child(
          "deposit",
          args,
          r -> {
            if (isZeroWriteRejection(r)) {
              cancelOperation("stage_zero_write_refused");
              finishTask("partial", Rules.clean(r, 160));
              return;
            }
            if (Rules.actionFailed(r) && !matchesReceipt(Actions.lastTransfer)) {
              settleOperation(false, 0, 0, "stage_tool_failed");
              consecutiveFailures++;
              finishTask("partial", "[OP_UNRESOLVED] 暂存结果不明确，保留现场");
              return;
            }
            var receipt = Actions.lastTransfer;
            if (matchesReceipt(receipt) && receipt.deposit()) {
              stagedByTask.merge(entry.fingerprint(), receipt.moved(), Math::addExact);
              settleOperation(true, receipt.moved(), receipt.moved(), "stage_receipt");
              containersToObserve.add(target.canonicalKey());
              consecutiveFailures = 0;
            } else {
              settleOperation(false, 0, 0, "stage_receipt_missing");
              finishTask("partial", "[OP_UNRESOLVED] 暂存缺少权威回执，不重复存放");
            }
          });
      return false;
    }
    finishTask("blocked", plan.reason());
    return false;
  }

  private MaterialPrepPlan.PhysicalContainer findObservedStaging(String canonicalKey) {
    if (canonicalKey == null) return null;
    for (var s : staging) {
      if (s != null
          && canonicalKey.equals(s.canonicalKey())
          && observedContainers.containsKey(canonicalKey)) return observedContainers.get(canonicalKey);
    }
    return null;
  }

  @Override
  void tick() {
    if (!persistedBeforeWrite || terminal || writeBlocked) return;
    if (qedCycle != null) {
      try {
        if (qedCycle.tick()) {
          qedCycle = null;
          settleOperation(true, 1, 1, "qed_grid_consumed_output_received");
        }
      } catch (RuntimeException drift) {
        qedCycle = null;
        settleOperation(false, 0, 0, "qed_interrupted");
        finishTask("partial", "[OP_UNRESOLVED] QED " + Rules.clean(drift.getMessage(), 100));
      }
      return;
    }
    if (++stepBudget > 1800) {
      finishTask("partial", "达到周期预算，保留状态供续作");
      return;
    }
    if (consecutiveFailures >= 3) {
      finishTask("partial", "连续子操作失败 3 次，中止任务并保留现场与已交付记录");
      return;
    }
    var mc = Minecraft.getInstance();
    if (mc.player == null || mc.level == null) {
      finishTask("blocked", "世界未连接");
      return;
    }
    if (!scannedStations) {
      scannedStations = true;
      craftingTablePos = stations.containsKey("crafting_table")
          ? stations.get("crafting_table") : findNearbyTable(mc.player.blockPosition());
    }
    if (!containersToObserve.isEmpty()) {
      String key = containersToObserve.peekFirst();
      var target = findContainerByKey(key);
      if (target == null) {
        containersToObserve.removeFirst();
        return;
      }
      var pos = new BlockPos(target.x(), target.y(), target.z());
      if (mc.player.containerMenu != mc.player.inventoryMenu && MenuContext.matches(pos)) {
        if (!MenuContext.synchronizedNow()) return;
        if (!MaterialTransferOperation.verifiedStorageAt(pos) || !mc.player.containerMenu.getCarried().isEmpty()) {
          finishTask("blocked", "[STORAGE_UNVERIFIED] 需普通存储容器和空光标");
          return;
        }
        Map<String, Integer> stock = readContainerStock(mc.player.containerMenu);
        observedContainers.put(
            key,
            new MaterialPrepPlan.PhysicalContainer(
                target.ref(),
                target.dimension(),
                target.x(),
                target.y(),
                target.z(),
                target.blockId(),
                true,
                stock));
        containersToObserve.removeFirst();
        consecutiveFailures = 0;
        child("close_screen", new JsonObject(), r -> {});
        return;
      }
      var openArgs = new JsonObject();
      openArgs.addProperty("x", target.x());
      openArgs.addProperty("y", target.y());
      openArgs.addProperty("z", target.z());
      child(
          "open_container",
          openArgs,
          r -> {
            if (Rules.actionFailed(r)) {
              observedContainers.remove(key);
              finishTask("blocked", "[STOCK_UNKNOWN] 本次容器读取失败，不沿用上次读数");
            } else {
              consecutiveFailures = 0;
            }
          });
      return;
    }

    var observedDest =
        destination == null ? null : observedContainers.getOrDefault(destination.canonicalKey(), destination);
    List<MaterialPrepPlan.PhysicalContainer> observedSrcs = new ArrayList<>();
    if (sources != null) {
      for (var s : sources) {
        if (s != null) observedSrcs.add(observedContainers.getOrDefault(s.canonicalKey(), s));
      }
    }
    var liveLines = new ArrayList<MaterialPrepPlan.LineLedger>();
    for (var line : initialLines) {
      int destCurr =
          observedDest != null && observedDest.observed()
              ? observedDest.stock().getOrDefault(line.item(), 0)
              : line.destinationCurrent();
      liveLines.add(
          new MaterialPrepPlan.LineLedger(
              line.item(),
              line.target(),
              line.destinationPreexisting(),
              destCurr,
              deliveredByTask.getOrDefault(line.item(), line.aiVerifiedDelivered()),
              line.playerContribution(),
              line.verifiedCannonConsumed(),
              line.unattributedRemoval()));
    }

    var library = ClientRecipes.crafting();
    var report =
        MaterialPrepPlan.build(
            planId,
            quantityMode,
            1,
            liveLines,
            excluded,
            manualFinish,
            observedSrcs,
            observedDest,
            plainBag(),
            Map.of(),
            library.plans(),
            craftingTablePos != null,
            allowCraft,
            SAMPLE_CACHE,
            Store.scope(),
            RecipeBridge.generation());

    if (!report.error().isBlank()) {
      finishTask("blocked", report.error());
      return;
    }
    activeRecipeProtectedIds = collectProtectedTreeIds(report, library.plans());

    // Deliver any ready item already held in bag -> destination chest first.
    Map<String, Integer> held = plainBag();
    for (var line : report.lines()) {
      if (line.status() == MaterialPrepPlan.LineStatus.COMPLETE
          || line.status() == MaterialPrepPlan.LineStatus.EXCLUDED) continue;
      int inBag = held.getOrDefault(line.item(), 0);
      if (inBag > 0 && line.netDeficit() > 0 && observedDest != null && observedDest.observed()) {
        if (mc.screen != null) {
          child("close_screen", new JsonObject(), r -> {});
          return;
        }
        int toDeliver = Math.min(64, Math.min(inBag, line.netDeficit()));
        var dep = new JsonObject();
        dep.addProperty("x", observedDest.x());
        dep.addProperty("y", observedDest.y());
        dep.addProperty("z", observedDest.z());
        dep.addProperty("item", line.item());
        dep.addProperty("count", toDeliver);
        Actions.lastTransfer = null;
        if (!beginOperation("deposit", line.item(), toDeliver, observedDest.canonicalKey())) return;
        child(
            "deposit",
            dep,
            r -> {
              if (isZeroWriteRejection(r)) {
                cancelOperation("deposit_zero_write_refused");
                finishTask("partial", Rules.clean(r, 160));
                return;
              }
              if (Rules.actionFailed(r) && !matchesReceipt(Actions.lastTransfer)) {
                settleOperation(false, 0, 0, "deposit_tool_failed");
                consecutiveFailures++;
                finishTask("partial", "[OP_UNRESOLVED] 存入结果不明确，保留现场，先核对目标箱");
                return;
              }
              consecutiveFailures = 0;
              var receipt = Actions.lastTransfer;
              if (matchesReceipt(receipt) && receipt.deposit()) {
                settleOperation(true, receipt.moved(), receipt.moved(), "deposit_receipt");
              } else {
                settleOperation(false, 0, 0, "deposit_receipt_missing");
                finishTask("partial", "[OP_UNRESOLVED] 存入缺少权威回执，不重复交付");
                return;
              }
              containersToObserve.add(observedDest.canonicalKey());
            });
        return;
      }
    }

    for (var line : report.lines()) {
      if (line.netDeficit() <= 0 || line.status() == MaterialPrepPlan.LineStatus.EXCLUDED) continue;
      String recipe = potionRecipes.get(line.item());
      if (recipe == null || !allowCraft) continue;
      if (!readyToProduce(observedDest, observedSrcs)) return;
      if (fetchAvailable(line.item(), Math.min(3, line.netDeficit()), observedSrcs)) return;
      brewNext(recipe, line.netDeficit(), held, observedSrcs);
      return;
    }

    if (allowCraft && stations.containsKey("machine")) {
      if (handleGenericMachineStation(observedDest, observedSrcs, held, report)) return;
    }

    if (allowCraft && stations.containsKey("qed")) {
      for (var line : report.lines()) {
        if (!QedStationContract.TORCH.equals(line.item()) || line.netDeficit() <= 0
            || line.status() == MaterialPrepPlan.LineStatus.EXCLUDED) continue;
        if (!readyToProduce(observedDest, observedSrcs)) return;
        if (fetchAvailable(line.item(), Math.min(64, line.netDeficit()), observedSrcs)) return;
        if (Store.config.legacyQedFallback) {
          try { QedCycle.checkRecipe(); }
          catch (RuntimeException error) {
            finishTask("blocked", Rules.clean(error.getMessage(), 140));
            return;
          }
          int missing = 5 - held.getOrDefault(QedStationContract.LAMP, 0);
          if (missing <= 0) {
            prepareQed(line.netDeficit(), held, observedSrcs);
            return;
          }
          if (fetchAvailable(QedStationContract.LAMP, missing, observedSrcs)) return;
          report = MaterialPrepPlan.build(planId, MaterialPrepPlan.QuantityMode.TARGET_STOCK, 1,
              List.of(new MaterialPrepPlan.LineLedger(QedStationContract.LAMP, 5, 0, 0, 0, 0, 0, 0)),
              Set.of(), Map.of(), observedSrcs, null, held, Map.of(), library.plans(),
              craftingTablePos != null, true, SAMPLE_CACHE, Store.scope(), RecipeBridge.generation());
          if (!report.error().isBlank() || report.lines().isEmpty() || report.lines().get(0).craftSteps().isEmpty()) {
            finishTask("partial", "[LAMP_REQUIRED] 需要吊灯或可用的工作台配方及原料");
            return;
          }
          break;
        }
        String regenFp = BrewJob.bottleKey("strong_regeneration");
        String healFp = BrewJob.bottleKey("strong_healing");
        int targetCycles = Math.min(8, line.netDeficit());
        int affordableLogs = 0;
        for (var e : held.entrySet()) if (QedCycle.log(e.getKey())) affordableLogs += e.getValue();
        int batchCycles =
            Math.max(
                1,
                Math.min(
                    targetCycles,
                    Math.max(
                        1,
                        Math.min(
                            held.getOrDefault(QedStationContract.LAMP, 0) / 5,
                            Math.min(
                                Math.max(1, affordableLogs / 2),
                                Math.min(
                                    held.getOrDefault(regenFp, 0),
                                    held.getOrDefault(healFp, 0)))))));
        int missingLamps = 5 - held.getOrDefault(QedStationContract.LAMP, 0);
        if (missingLamps > 0) {
          if (fetchAvailable(QedStationContract.LAMP, Math.min(64, 5 * targetCycles - held.getOrDefault(QedStationContract.LAMP, 0)), observedSrcs)) return;
          report = MaterialPrepPlan.build(planId, MaterialPrepPlan.QuantityMode.TARGET_STOCK, 1,
              List.of(new MaterialPrepPlan.LineLedger(QedStationContract.LAMP, 5 * targetCycles, 0, 0, 0, 0, 0, 0)),
              Set.of(), Map.of(), observedSrcs, null, held, Map.of(), library.plans(),
              craftingTablePos != null, true, SAMPLE_CACHE, Store.scope(), RecipeBridge.generation());
          if (!report.error().isBlank() || report.lines().isEmpty() || report.lines().get(0).craftSteps().isEmpty()) {
            finishTask("partial", "[LAMP_REQUIRED] 需要吊灯或可用的工作台配方及原料");
            return;
          }
          break;
        }
        if (affordableLogs < 2) {
          for (var src : observedSrcs) for (var id : src.stock().keySet())
            if (QedCycle.log(id) && fetchAvailable(id, 2 * targetCycles - affordableLogs, observedSrcs)) return;
          finishTask("partial", "[MISSING_LOGS] 需要符合 minecraft:logs 标签的原木");
          return;
        }
        for (String potion : List.of("strong_regeneration", "strong_healing")) {
          String fp = BrewJob.bottleKey(potion);
          if (held.getOrDefault(fp, 0) > 0) continue;
          if (fetchAvailable(fp, Math.min(3, targetCycles), observedSrcs)) return;
          brewNext(potion, Math.min(3, targetCycles), held, observedSrcs);
          return;
        }
        var qedSkill =
            MachineSkillStore.findReusableSkill(
                Store.data == null ? null : Store.data.machineSkills,
                stationSkillId.isBlank() ? GenericMachineCatalog.QED_MAGNUM_TORCH_SKILL_ID : stationSkillId,
                "excessive_utilities:qed",
                QedStationContract.TORCH);
        var qedProfile = qedSkill != null ? qedSkill.profile() : GenericMachineCatalog.qedProfile();
        var qedRecipe =
            qedSkill != null
                ? qedSkill.recipe()
                : GenericMachineCatalog.qedMagnumTorchRecipe(regenFp, healFp);
        dispatchGenericMachine(
            stations.get("qed"),
            qedProfile,
            qedRecipe,
            batchCycles,
            qedSkill != null ? qedSkill.skillId() : "",
            held,
            observedSrcs);
        return;
      }
    }

    // Fetch missing ingredients or run crafting for the first craftable line with bag/source stock.
    Map<String, Integer> observedSourcePool = new TreeMap<>();
    for (var src : observedSrcs) {
      if (!src.observed() || src.stock() == null) continue;
      src.stock().forEach((k, v) -> {
        if (v != null && v > 0) observedSourcePool.merge(k, v, Integer::sum);
      });
    }
    for (var line : report.lines()) {
      if ((line.status() == MaterialPrepPlan.LineStatus.READY
              || line.status() == MaterialPrepPlan.LineStatus.PARTIAL)
          && !line.craftSteps().isEmpty()) {
        var step = line.craftSteps().get(0);
        Map<String, Integer> needFetch =
            RecipeDagPlanner.missingBagIngredientsForStep(
                step, library.plans(), held, observedSourcePool);
        if (!needFetch.isEmpty()) {
          if (mc.screen != null) {
            child("close_screen", new JsonObject(), r -> {});
            return;
          }
          for (var ingEntry : needFetch.entrySet()) {
            String ingItem = ingEntry.getKey();
            int ingNeed = ingEntry.getValue();
            for (var src : observedSrcs) {
              if (!src.observed() || src.stock() == null) continue;
              int avail = src.stock().getOrDefault(ingItem, 0);
              if (avail > 0) {
                int pull = Math.min(64, Math.min(avail, ingNeed));
                if (!ensureRoomFor(ingItem, pull)) return;
                var fetchArgs = new JsonObject();
                fetchArgs.addProperty("x", src.x());
                fetchArgs.addProperty("y", src.y());
                fetchArgs.addProperty("z", src.z());
                fetchArgs.addProperty("item", ingItem);
                fetchArgs.addProperty("count", pull);
                Actions.lastTransfer = null;
                if (!beginOperation("fetch", ingItem, pull, src.canonicalKey())) return;
                child(
                    "fetch",
                    fetchArgs,
                    r -> {
                      if (isZeroWriteRejection(r)) {
                        cancelOperation("fetch_zero_write_refused");
                        finishTask("partial", Rules.clean(r, 160));
                        return;
                      }
                      if (Rules.actionFailed(r) && !matchesReceipt(Actions.lastTransfer)) {
                        settleOperation(false, 0, 0, "fetch_tool_failed");
                        consecutiveFailures++;
                        finishTask("partial", "[OP_UNRESOLVED] 取料结果不明确，保留现场，不重复取料");
                        return;
                      }
                      consecutiveFailures = 0;
                      var receipt = Actions.lastTransfer;
                      if (matchesReceipt(receipt) && !receipt.deposit()) {
                        settleOperation(true, receipt.moved(), receipt.moved(), "fetch_receipt");
                        containersToObserve.add(src.canonicalKey());
                      } else {
                        settleOperation(false, 0, 0, "fetch_receipt_missing");
                        finishTask("partial", "[OP_UNRESOLVED] 取料缺少权威回执，不重复取料");
                      }
                    });
                return;
              }
            }
          }
        }
        if (!ensureRoomForCraft(step, library.plans())) return;
        if (step.needsTable()) {
          if (craftingTablePos == null) continue;
          if (!(mc.player.containerMenu instanceof CraftingMenu && MenuContext.matches(craftingTablePos))) {
            if (mc.screen != null) {
              child("close_screen", new JsonObject(), r -> {});
              return;
            }
            var open = new JsonObject();
            open.addProperty("x", craftingTablePos.getX());
            open.addProperty("y", craftingTablePos.getY());
            open.addProperty("z", craftingTablePos.getZ());
            child(
                "open_container",
                open,
                r -> {
                  if (Rules.actionFailed(r)) consecutiveFailures++;
                  else consecutiveFailures = 0;
                });
            return;
          }
        } else {
          if (mc.screen == null) {
            child(
                "open_inventory",
                new JsonObject(),
                r -> {
                  if (Rules.actionFailed(r)) consecutiveFailures++;
                  else consecutiveFailures = 0;
                });
            return;
          }
          if (!(mc.player.containerMenu instanceof InventoryMenu
              || mc.player.containerMenu instanceof CraftingMenu)) {
            child("close_screen", new JsonObject(), r -> {});
            return;
          }
        }
        var craftArgs = new JsonObject();
        craftArgs.addProperty("recipe", step.recipeId());
        int repeats = Math.min(64, step.batches());
        craftArgs.addProperty("repeats", repeats);
        if (!beginOperation("craft", step.recipeId(), repeats, craftingTablePos == null ? "" : craftingTablePos.toShortString())) return;
        craftProof = null;
        child(
            "craft_batch",
            craftArgs,
            r -> {
              var outcome = craftProof;
              craftProof = null;
              if (isZeroWriteRejection(r)
                  || (outcome != null && outcome.confirmedBatches() == 0 && outcome.clicks() == 0)) {
                cancelOperation("craft_zero_write_refused");
                finishTask("partial", outcome != null ? outcome.message() : Rules.clean(r, 160));
                return;
              }
              if (outcome == null || outcome.confirmedBatches() <= 0
                  || outcome.confirmedBatches() > repeats || outcome.produced().isEmpty()) {
                settleOperation(false, 0, 0, "craft_tool_failed");
                consecutiveFailures++;
                finishTask("partial", "[OP_UNRESOLVED] 制作结果不明确，保留合成栏，先核对再续作");
              } else {
                consecutiveFailures = 0;
                settleOperation(true, outcome.confirmedBatches(), outcome.confirmedBatches(), "craft_batch_receipt");
                if (!outcome.gridEmpty() || !outcome.cursorEmpty())
                  finishTask("partial", "[CRAFT_PENDING] 已记录实际批数，需先收回余料或光标");
              }
            });
        return;
      }
    }

    // Otherwise fetch needed base or ready items directly from observed sources (or task staging) into bag.
    var fetchPools = fetchSourcesWithStaged(observedSrcs);
    for (var line : report.lines()) {
      if ((line.status() == MaterialPrepPlan.LineStatus.READY
              || line.status() == MaterialPrepPlan.LineStatus.PARTIAL)
          && (line.sourceAvailable() > 0 || stagedByTask.getOrDefault(line.item(), 0) > 0)) {
        for (var src : fetchPools) {
          if (!src.observed()) continue;
          int avail = src.stock().getOrDefault(line.item(), 0);
          if (avail > 0) {
            if (mc.screen != null) {
              child("close_screen", new JsonObject(), r -> {});
              return;
            }
            int pull = Math.min(64, Math.min(avail, line.netDeficit()));
            if (!ensureRoomFor(line.item(), pull)) return;
            var fetchArgs = new JsonObject();
            fetchArgs.addProperty("x", src.x());
            fetchArgs.addProperty("y", src.y());
            fetchArgs.addProperty("z", src.z());
            fetchArgs.addProperty("item", line.item());
            fetchArgs.addProperty("count", pull);
            Actions.lastTransfer = null;
            if (!beginOperation("fetch", line.item(), pull, src.canonicalKey())) return;
            child(
                "fetch",
                fetchArgs,
                r -> {
                  if (isZeroWriteRejection(r)) {
                    cancelOperation("fetch_zero_write_refused");
                    finishTask("partial", Rules.clean(r, 160));
                    return;
                  }
                  if (Rules.actionFailed(r) && !matchesReceipt(Actions.lastTransfer)) {
                    settleOperation(false, 0, 0, "fetch_tool_failed");
                    consecutiveFailures++;
                    finishTask("partial", "[OP_UNRESOLVED] 取料结果不明确，保留现场，不重复取料");
                    return;
                  }
                  consecutiveFailures = 0;
                  var receipt = Actions.lastTransfer;
                  if (matchesReceipt(receipt) && !receipt.deposit()) {
                    consumeStaged(line.item(), receipt.moved());
                    settleOperation(true, receipt.moved(), receipt.moved(), "fetch_receipt");
                    containersToObserve.add(src.canonicalKey());
                  } else {
                    settleOperation(false, 0, 0, "fetch_receipt_missing");
                    finishTask("partial", "[OP_UNRESOLVED] 取料缺少权威回执，不重复取料");
                  }
                });
            return;
          }
        }
      }
    }

    if (mc.screen != null) {
      child("close_screen", new JsonObject(), c -> {});
      return;
    }

    boolean allDone =
        report.lines().stream()
            .allMatch(
                l ->
                    l.status() == MaterialPrepPlan.LineStatus.COMPLETE
                        || l.status() == MaterialPrepPlan.LineStatus.EXCLUDED);
    if (allDone && retrieveRemainingStaged(bagFreeSlots())) {
      return;
    }
    finishTask(allDone ? "completed" : "partial", allDone ? "清单已交付并核对完成" : "已完成所有可独立推进项目，剩余存在缺口");
  }

  private void prepareQed(int deficit, Map<String, Integer> bag,
      List<MaterialPrepPlan.PhysicalContainer> srcs) {
    var mc = Minecraft.getInstance();
    var station = stations.get("qed");
    var logs = new ArrayList<String>();
    for (var entry : bag.entrySet()) {
      if (QedCycle.log(entry.getKey()))
        for (int i = 0; i < entry.getValue() && logs.size() < 2; i++) logs.add(entry.getKey());
    }
    if (logs.size() < 2) {
      for (var src : srcs) for (var id : src.stock().keySet())
        if (QedCycle.log(id) && fetchAvailable(id, 2 - logs.size(), srcs)) return;
      finishTask("partial", "[MISSING_LOGS] 需要两件符合 minecraft:logs 标签的原木");
      return;
    }
    for (String potion : List.of("strong_regeneration", "strong_healing")) {
      String fp = BrewJob.bottleKey(potion);
      if (bag.getOrDefault(fp, 0) > 0) continue;
      if (fetchAvailable(fp, Math.min(3, deficit), srcs)) return;
      brewNext(potion, deficit, bag, srcs);
      return;
    }
    if (mc.screen != null && !MenuContext.matches(station)) {
      child("close_screen", new JsonObject(), r -> {});
      return;
    }
    if (mc.screen == null) {
      child("open_container", at(station), r -> {
        if (Rules.actionFailed(r)) finishTask("blocked", "[QED_UNREACHABLE] 无法打开指定的 QED");
      });
      return;
    }
    if (!MenuContext.synchronizedNow() || !MenuContext.receivedFullContent()
        || Objects.requireNonNullElse(Actions.reflectedInt(mc.player.containerMenu, "getAmountNearbyCrystals"), 0) <= 0) {
      if (++qedSyncWait > 80) finishTask("blocked", "[QED_NOT_READY] 缺少水晶或未同步，零投料");
      return;
    }
    qedSyncWait = 0;
    try {
      var grid = QedStationContract.grid(BrewJob.bottleKey("strong_regeneration"),
          BrewJob.bottleKey("strong_healing"), logs.get(0), logs.get(1));
      var cycle = new QedCycle(station, grid, taskRecord().getAsJsonObject("spec"));
      if (beginOperation("qed", QedStationContract.TORCH, 1, station.toShortString())) qedCycle = cycle;
    } catch (RuntimeException unavailable) {
      finishTask("blocked", Rules.clean(unavailable.getMessage(), 140));
    }
  }

  private boolean readyToProduce(MaterialPrepPlan.PhysicalContainer dest,
      List<MaterialPrepPlan.PhysicalContainer> srcs) {
    if (dest == null || !dest.observed() || srcs.stream().anyMatch(s -> !s.observed())) {
      finishTask("blocked", "[STOCK_UNKNOWN] 生产前须能核实目的箱与所有来源");
      return false;
    }
    return true;
  }

  private static JsonObject at(BlockPos pos) {
    var out = new JsonObject();
    out.addProperty("x", pos.getX());
    out.addProperty("y", pos.getY());
    out.addProperty("z", pos.getZ());
    return out;
  }

  // Returns true when this tick was consumed, including capacity recovery or stopping.
  private boolean fetchAvailable(String item, int requested,
      List<MaterialPrepPlan.PhysicalContainer> srcs) {
    if (requested <= 0) return false;
    for (var src : srcs) {
      if (!src.observed()) continue;
      int pull = Math.min(requested, src.stock().getOrDefault(item, 0));
      if (pull <= 0) continue;
      if (Minecraft.getInstance().screen != null) {
        child("close_screen", new JsonObject(), r -> {});
        return true;
      }
      if (!ensureRoomFor(item, pull)) return true;
      var args = at(new BlockPos(src.x(), src.y(), src.z()));
      args.addProperty("item", item);
      args.addProperty("count", pull);
      if (!beginOperation("fetch", item, pull, src.canonicalKey())) return true;
      Actions.lastTransfer = null;
      child("fetch", args, r -> {
        if (isZeroWriteRejection(r)) {
          cancelOperation("fetch_zero_write_refused");
          finishTask("partial", Rules.clean(r, 160));
          return;
        }
        var receipt = Actions.lastTransfer;
        if (matchesReceipt(receipt) && !receipt.deposit()) {
          consumeStaged(item, receipt.moved());
          settleOperation(true, receipt.moved(), receipt.moved(), "fetch_receipt");
          containersToObserve.add(src.canonicalKey());
        } else {
          settleOperation(false, 0, 0, "fetch_unconfirmed");
          finishTask("partial", "[OP_UNRESOLVED] 工位取料未确认，不重发");
        }
      });
      return true;
    }
    return false;
  }

  private void refillCauldron(BlockPos pos, Map<String, Integer> bag,
      List<MaterialPrepPlan.PhysicalContainer> srcs) {
    var mc = Minecraft.getInstance();
    String water = "minecraft:water_bucket", empty = "minecraft:bucket";
    if (!allowWorldChanges || mc.player.isCreative() || !mc.level.hasChunkAt(pos)
        || !(mc.level.getBlockState(pos).is(Blocks.CAULDRON) || mc.level.getBlockState(pos).is(Blocks.WATER_CAULDRON))) {
      finishTask("blocked", "[CAULDRON_UNVERIFIED] 只允许在生存模式为明确授权的炼药锅补水");
      return;
    }
    int before = bag.getOrDefault(water, 0), emptyBefore = bag.getOrDefault(empty, 0);
    if (before < 1) {
      if (!fetchAvailable(water, 1, srcs)) finishTask("partial", "[WATER_BUCKET_REQUIRED] 缺少预装水桶");
      return;
    }
    if (!beginOperation("refill_cauldron", water, 1, pos.toShortString())) return;
    var refill = at(pos);
    refill.addProperty("item", water);
    refill.addProperty("cauldron_only", true);
    child("use_item_on_block", refill, r -> {
      var after = plainBag();
      boolean full = BrewJob.waterCauldronLevel(mc, pos.getX(), pos.getY(), pos.getZ()) == 3;
      if (!Rules.actionFailed(r) && full && after.getOrDefault(water, 0) == before - 1
          && after.getOrDefault(empty, 0) == emptyBefore + 1) {
        settleOperation(true, 1, 1, "full_cauldron_bucket_exchange");
      } else if (isZeroWriteRejection(r)) {
        cancelOperation("cauldron_zero_write_refused");
        finishTask("partial", Rules.clean(r, 160));
      } else {
        settleOperation(false, 0, 0, "cauldron_unconfirmed");
        finishTask("partial", "[OP_UNRESOLVED] 补水后未同时核实水位和空桶，不再补水");
      }
    });
  }

  private void brewNext(String recipe, int deficit, Map<String, Integer> bag,
      List<MaterialPrepPlan.PhysicalContainer> srcs) {
    var mc = Minecraft.getInstance();
    var stand = stations.get("brewing_stand");
    if (stand == null || !mc.level.hasChunkAt(stand) || !mc.level.getBlockState(stand).is(Blocks.BREWING_STAND)) {
      finishTask("blocked", "[STATION_UNSUPPORTED] 需要已加载的 brewing_stand");
      return;
    }
    if (mc.screen != null) {
      child("close_screen", new JsonObject(), r -> {});
      return;
    }
    int batch = BrewRecipePlan.nextBatch(deficit, 0, 0);
    String water = BrewJob.bottleKey("water"), output = BrewJob.bottleKey(recipe);
    int missing = Math.max(0, batch - bag.getOrDefault(water, 0));
    if (fetchAvailable(water, missing, srcs)) return;
    var args = at(stand);
    var ingredients = new LinkedHashMap<String, Integer>();
    if (missing > 0) {
      var pos = stations.getOrDefault("water_source", stations.get("water_cauldron"));
      if (pos == null || !mc.level.hasChunkAt(pos)
          || (stations.containsKey("water_cauldron") && !allowWorldChanges)
          || (stations.containsKey("water_source") && (!mc.level.getBlockState(pos).is(Blocks.WATER)
              || !mc.level.getFluidState(pos).isSource()))) {
        finishTask("blocked", "[WATER_REQUIRED] 需要已装水的瓶子或可用水源，消耗炼药锅水位须授权");
        return;
      }
      args.addProperty("water_source", pos.toShortString());
      ingredients.put("minecraft:glass_bottle", missing);
    }
    for (var stage : BrewRecipePlan.of(recipe).stages()) ingredients.merge(stage.ingredient(), 1, Integer::sum);
    for (var need : ingredients.entrySet()) {
      int gap = need.getValue() - bag.getOrDefault(need.getKey(), 0);
      if (gap <= 0) continue;
      if (fetchAvailable(need.getKey(), gap, srcs)) return;
      finishTask("partial", "[MISSING_INGREDIENT] " + need.getKey() + " x" + gap);
      return;
    }
    if (bag.getOrDefault("minecraft:blaze_powder", 0) == 0
        && fetchAvailable("minecraft:blaze_powder", 1, srcs)) return;
    if (missing > 0 && !ensureRoomFor(water, missing)) return;
    var cauldron = stations.get("water_cauldron");
    if (missing > 0 && cauldron != null &&
        BrewJob.waterCauldronLevel(mc, cauldron.getX(), cauldron.getY(), cauldron.getZ()) < missing) {
      refillCauldron(cauldron, bag, srcs);
      return;
    }
    int before = bag.getOrDefault(output, 0);
    args.addProperty("recipe", recipe);
    args.addProperty("count", batch);
    if (!beginOperation("brew", output, batch, stand.toShortString())) return;
    child("brew_batch", args, text -> {
      JsonObject proof;
      try { proof = JsonParser.parseString(text).getAsJsonObject(); }
      catch (RuntimeException bad) { proof = new JsonObject(); }
      if ("verified".equals(Agent.str(proof, "status", ""))
          && recipe.equals(Agent.str(proof, "recipe", ""))
          && Agent.number(proof, "received", 0) == batch
          && plainBag().getOrDefault(output, 0) - before == batch) {
        settleOperation(true, batch, batch, "brew_verified_inventory");
      } else if (isZeroWriteRejection(text)) {
        cancelOperation("brew_zero_write_cancelled");
        finishTask("partial", Rules.clean(text, 160));
      } else {
        settleOperation(false, 0, 0, "brew_unconfirmed");
        finishTask("partial", "[OP_UNRESOLVED] 酿造未完全核实，保留工位 " + Agent.str(proof, "reason_code", ""));
      }
    });
  }

  private void finishTask(String status, String summary) {
    if (terminal || ACTIVE.get(taskId) != this) return;
    terminal = true;
    ACTIVE.remove(taskId, this);
    var rec = Store.data.materialPrepTasks.get(taskId);
    boolean saved = false;
    if (rec != null) {
      rec.addProperty("status", status);
      rec.addProperty("summary", summary);
      rec.add("delivered", Store.GSON.toJsonTree(deliveredByTask));
      rec.addProperty("updated_at", java.time.Instant.now().toString());
      saved = Store.saveWorld();
    }
    long wallMs = Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
    PrepTelemetry.shared()
        .recordOp(
            Agent.task,
            "material_prep_" + taskId,
            taskId,
            idempotencyKey,
            "1",
            "",
            wallMs,
            ticks,
            0,
            0,
            0,
            0);
    var out = new JsonObject();
    out.addProperty("status", status);
    out.addProperty("business_success", "completed".equals(status));
    out.addProperty("persisted", saved);
    out.addProperty("task_id", taskId);
    out.addProperty("plan_id", planId);
    out.addProperty("summary", summary);
    out.add("delivered", Store.GSON.toJsonTree(deliveredByTask));
    if (!stagedByTask.isEmpty()) out.add("staged_remaining", Store.GSON.toJsonTree(stagedByTask));
    resultDelivered = true;
    finish(out.toString());
  }

  private boolean handleGenericMachineStation(
      MaterialPrepPlan.PhysicalContainer observedDest,
      List<MaterialPrepPlan.PhysicalContainer> observedSrcs,
      Map<String, Integer> held,
      MaterialPrepPlan.PlanReport report) {
    BlockPos pos = stations.get("machine");
    if (pos == null) return false;
    var mc = Minecraft.getInstance();
    String blockId =
        mc.level != null && mc.level.hasChunkAt(pos)
            ? BuiltInRegistries.BLOCK.getKey(mc.level.getBlockState(pos).getBlock()).toString()
            : stationMachineId;
    var storeMap = Store.data == null ? null : Store.data.machineSkills;
    GenericMachineSpec.MachineProfile profile = null;
    GenericMachineSpec.ProcessRecipe recipe = null;
    String resolvedSkillId = stationSkillId;

    if (machineProcessSpec != null) {
      if (machineProcessSpec.has("profile") && machineProcessSpec.get("profile").isJsonObject()) {
        profile = GenericMachineSpec.parseProfile(machineProcessSpec.getAsJsonObject("profile"));
      }
      JsonObject rObj =
          machineProcessSpec.has("recipe") && machineProcessSpec.get("recipe").isJsonObject()
              ? machineProcessSpec.getAsJsonObject("recipe")
              : machineProcessSpec;
      if (rObj.has("outputs")) {
        recipe = GenericMachineSpec.parseRecipe(rObj);
      }
    }
    if (profile == null || recipe == null) {
      String wantedOut = "";
      for (var line : report.lines()) {
        if (line.netDeficit() > 0 && line.status() != MaterialPrepPlan.LineStatus.EXCLUDED) {
          wantedOut = line.item();
          break;
        }
      }
      var skill = MachineSkillStore.findReusableSkill(storeMap, stationSkillId, blockId, wantedOut);
      if (skill != null) {
        if (profile == null) profile = skill.profile();
        if (recipe == null) recipe = skill.recipe();
        resolvedSkillId = skill.skillId();
      }
    }
    if (profile == null || recipe == null) {
      finishTask("blocked", "[MACHINE_SKILL_MISSING] 陌生机器缺少 machine_process 定义或可用技能");
      return true;
    }

    for (var line : report.lines()) {
      if (line.netDeficit() <= 0 || line.status() == MaterialPrepPlan.LineStatus.EXCLUDED) continue;
      final String targetItem = line.item();
      var primaryOut =
          recipe.outputs().stream()
              .filter(o -> !o.byproduct() && targetItem.equals(o.item()))
              .findFirst()
              .orElse(null);
      if (primaryOut == null) continue;
      if (!readyToProduce(observedDest, observedSrcs)) return true;
      if (fetchAvailable(targetItem, Math.min(64, line.netDeficit()), observedSrcs)) return true;

      int needBatches =
          Math.max(
              1,
              Math.min(
                  recipe.maxBatchesPerVisit(),
                  (line.netDeficit() + primaryOut.count() - 1) / Math.max(1, primaryOut.count())));
      // Pull missing inputs from observed sources before launching the station job.
      for (var in : recipe.inputs()) {
        if (in.reusable() && held.getOrDefault(in.matcher(), 0) >= in.count()) continue;
        int want = in.reusable() ? in.count() : in.count();
        if (fetchMatchingInput(in.matcher(), want, held, observedSrcs)) return true;
      }
      for (String keyItem : recipe.keyMatchers().values()) {
        int needed = countKeyOccurrences(recipe.gridPattern(), keyItem, recipe.keyMatchers());
        if (fetchMatchingInput(keyItem, needed, held, observedSrcs)) return true;
      }

      dispatchGenericMachine(
          pos, profile, recipe, needBatches, resolvedSkillId, held, observedSrcs);
      return true;
    }
    return false;
  }

  private boolean fetchMatchingInput(
      String matcher,
      int minNeeded,
      Map<String, Integer> held,
      List<MaterialPrepPlan.PhysicalContainer> srcs) {
    int have = 0;
    for (var e : held.entrySet()) {
      if (GenericMachineSpec.matchesItem(matcher, e.getKey().split("#", 2)[0], e.getKey(), Set.of())) {
        have += e.getValue();
      }
    }
    if (have >= minNeeded) return false;
    int need = minNeeded - have;
    for (var src : srcs) {
      if (!src.observed() || src.stock() == null) continue;
      for (var e : src.stock().entrySet()) {
        if (e.getValue() > 0
            && GenericMachineSpec.matchesItem(matcher, e.getKey().split("#", 2)[0], e.getKey(), Set.of())) {
          if (fetchAvailable(e.getKey(), Math.min(64, Math.min(e.getValue(), need)), srcs)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static int countKeyOccurrences(
      List<String> pattern, String targetMatcher, Map<String, String> keyMatchers) {
    int n = 0;
    for (String row : pattern) {
      for (int i = 0; i < row.length(); i++) {
        String key = String.valueOf(row.charAt(i));
        if (targetMatcher.equals(keyMatchers.get(key))) n++;
      }
    }
    return Math.max(1, n);
  }

  private void dispatchGenericMachine(
      BlockPos stationPos,
      GenericMachineSpec.MachineProfile profile,
      GenericMachineSpec.ProcessRecipe recipe,
      int batches,
      String skillId,
      Map<String, Integer> held,
      List<MaterialPrepPlan.PhysicalContainer> observedSrcs) {
    String outItem =
        recipe.outputs().stream()
            .filter(o -> !o.byproduct())
            .map(GenericMachineSpec.OutputEntry::item)
            .findFirst()
            .orElse(recipe.recipeId());
    if (!ensureRoomFor(outItem, batches)) return;
    if (!beginOperation("machine", outItem, batches, stationPos.toShortString())) return;
    latestMachineRun = null;
    JsonObject spec =
        taskRecord() != null && taskRecord().has("spec")
            ? taskRecord().getAsJsonObject("spec")
            : new JsonObject();
    childJob(
        new GenericMachineJob(
            stationPos,
            profile,
            recipe,
            spec,
            batches,
            skillId,
            run -> latestMachineRun = run,
            r -> {}),
        r -> {
          var run = latestMachineRun;
          latestMachineRun = null;
          if (isZeroWriteRejection(r) || (run != null && run.clicks() == 0 && !run.success())) {
            cancelOperation("machine_zero_write_cancelled");
            finishTask("partial", run != null ? run.detail() : Rules.clean(r, 160));
            return;
          }
          if (run != null && run.success() && run.batchesCompleted() > 0) {
            consecutiveFailures = 0;
            settleOperation(
                true, run.batchesCompleted(), run.batchesCompleted(), "machine_verified");
          } else {
            settleOperation(false, 0, 0, "machine_unconfirmed");
            consecutiveFailures++;
            finishTask(
                "partial",
                "[OP_UNRESOLVED] " + (run != null ? run.detail() : Rules.clean(r, 140)));
          }
        });
  }

  private static Set<String> collectProtectedTreeIds(
      MaterialPrepPlan.PlanReport report, List<RecipePlanner.Recipe> recipes) {
    Set<String> ids = new HashSet<>();
    if (report == null) return ids;
    for (var line : report.lines()) {
      if (line.status() == MaterialPrepPlan.LineStatus.COMPLETE
          || line.status() == MaterialPrepPlan.LineStatus.EXCLUDED) continue;
      ids.add(line.item().split("#", 2)[0]);
      if (line.craftSteps() != null) {
        for (var step : line.craftSteps()) {
          if (step.outputItem() != null) ids.add(step.outputItem().split("#", 2)[0]);
          if (recipes != null) {
            for (var r : recipes) {
              if (r != null && step.recipeId().equals(r.id()) && r.ingredients() != null) {
                for (var cand : r.ingredients()) if (cand != null) ids.addAll(cand);
              }
            }
          }
        }
      }
    }
    return ids;
  }

  private List<MaterialPrepPlan.PhysicalContainer> fetchSourcesWithStaged(
      List<MaterialPrepPlan.PhysicalContainer> observedSrcs) {
    if (stagedByTask.isEmpty() || staging.isEmpty()) return observedSrcs;
    List<MaterialPrepPlan.PhysicalContainer> combined = new ArrayList<>(observedSrcs);
    for (var s : staging) {
      if (s == null) continue;
      var obs = observedContainers.get(s.canonicalKey());
      if (obs != null && obs.observed()) combined.add(obs);
    }
    return combined;
  }

  private void consumeStaged(String item, int amount) {
    if (amount <= 0) return;
    stagedByTask.computeIfPresent(item, (k, v) -> v <= amount ? null : v - amount);
  }

  private int bagFreeSlots() {
    int free = 0;
    for (var s : bagSlots()) if (!s.protectedSlot() && s.count() == 0) free++;
    return free;
  }

  private boolean retrieveRemainingStaged(int freeSlots) {
    if (stagedByTask.isEmpty() || freeSlots <= 0) return false;
    var obsStaging = new ArrayList<MaterialPrepPlan.PhysicalContainer>();
    for (var s : staging) {
      var obs = s == null ? null : observedContainers.get(s.canonicalKey());
      if (obs != null && obs.observed()) obsStaging.add(obs);
    }
    for (var entry : List.copyOf(stagedByTask.entrySet())) {
      int left = entry.getValue();
      if (left <= 0) continue;
      int maxPull = Math.min(64, left);
      if (fetchAvailable(entry.getKey(), maxPull, obsStaging)) return true;
    }
    return false;
  }

  private MaterialPrepPlan.PhysicalContainer findContainerByKey(String key) {
    if (destination != null && key.equals(destination.canonicalKey())) return destination;
    if (sources != null) {
      for (var s : sources) if (s != null && key.equals(s.canonicalKey())) return s;
    }
    for (var s : staging) if (s != null && key.equals(s.canonicalKey())) return s;
    return null;
  }

  private static Map<String, Integer> readContainerStock(AbstractContainerMenu menu) {
    var mc = Minecraft.getInstance();
    var playerInv = mc.player == null ? null : mc.player.getInventory();
    Map<String, Integer> stock = new TreeMap<>();
    for (var slot : menu.slots) {
      if (playerInv != null && PlayerSlots.isPlayer(slot, playerInv)) continue;
      ItemStack st = slot.getItem();
      if (st.is(net.minecraft.world.item.Items.POTION)) {
        stock.merge(WorldSense.fingerprint(st), st.getCount(), Integer::sum);
      } else if (!st.isEmpty() && !st.hasTag()) {
        stock.merge(BuiltInRegistries.ITEM.getKey(st.getItem()).toString(), st.getCount(), Integer::sum);
      }
    }
    return stock;
  }

  private static BlockPos findNearbyTable(BlockPos center) {
    var lvl = Minecraft.getInstance().level;
    if (lvl == null) return null;
    BlockPos best = null;
    for (int dx = -8; dx <= 8; dx++) {
      for (int dy = -3; dy <= 3; dy++) {
        for (int dz = -8; dz <= 8; dz++) {
          BlockPos p = center.offset(dx, dy, dz);
          if (lvl.hasChunkAt(p) && lvl.getBlockState(p).is(Blocks.CRAFTING_TABLE)) {
            if (best == null || p.distSqr(center) < best.distSqr(center)) best = p.immutable();
          }
        }
      }
    }
    return best;
  }

  private static Map<String, BlockPos> stationPositions(JsonObject spec, String dim) {
    Map<String, BlockPos> out = new TreeMap<>();
    if (spec.has("stations")) for (var el : spec.getAsJsonArray("stations")) {
      var station = resolveContainer(el, dim);
      var kind = Agent.str(el.getAsJsonObject(), "kind", "");
      if (station == null || out.putIfAbsent(kind, new BlockPos(station.x(), station.y(), station.z())) != null)
        throw new IllegalArgumentException("[INVALID_ARGUMENT] 工位缺坐标或重复");
    }
    return out;
  }

  private static MaterialPrepPlan.PhysicalContainer resolveContainer(JsonElement el, String dim) {
    var value = resolveLocation(el, dim);
    if (value != null && !dim.equals(value.dimension()))
      throw new IllegalArgumentException("[TASK_SCOPE_MISMATCH] 不支持跨维度工位或容器");
    return value;
  }

  private static MaterialPrepPlan.PhysicalContainer resolveLocation(JsonElement el, String dim) {
    if (el == null || el.isJsonNull()) return null;
    if (el.isJsonPrimitive()) {
      String ref = el.getAsString().trim();
      List<MaterialPrepPlan.PhysicalContainer> matches = new ArrayList<>();
      if (Store.data != null && Store.data.places != null) {
        for (var e : Store.data.places.entrySet()) {
          var p = e.getValue();
          if (p == null) continue;
          if (ref.equals(e.getKey()) || ref.equals(p.name)) {
            matches.add(
                new MaterialPrepPlan.PhysicalContainer(
                    ref,
                    p.dimension == null || p.dimension.isBlank() ? dim : p.dimension,
                    p.x,
                    p.y,
                    p.z,
                    p.block == null ? "" : p.block,
                    false,
                    Map.of()));
          }
        }
      }
      String ambig = MaterialPrepPlan.detectAmbiguousRef(ref, matches);
      if (!ambig.isEmpty()) {
        throw new IllegalArgumentException(ambig);
      }
      if (matches.isEmpty()) {
        throw new IllegalArgumentException(
            "[CONTAINER_NOT_FOUND] 未找到已记住容器地标：" + ref + "；请先 remember_place 或提供明确 x/y/z 坐标");
      }
      return matches.get(0);
    }
    var obj = el.getAsJsonObject();
    if (obj.has("x") && obj.has("y") && obj.has("z")) {
      return new MaterialPrepPlan.PhysicalContainer(
          Agent.str(obj, "ref", ""),
          Agent.str(obj, "dimension", dim),
          obj.get("x").getAsInt(),
          obj.get("y").getAsInt(),
          obj.get("z").getAsInt(),
          "",
          false,
          Map.of());
    }
    return resolveContainer(obj.get("ref"), dim);
  }

  private static List<MaterialPrepPlan.PhysicalContainer> resolveSources(JsonElement raw, String dim) {
    List<MaterialPrepPlan.PhysicalContainer> list = new ArrayList<>();
    if (raw == null || !raw.isJsonArray()) return list;
    for (var el : raw.getAsJsonArray()) {
      var pc = resolveContainer(el, dim);
      if (pc != null) list.add(pc);
    }
    return list;
  }

  private static List<MaterialPrepPlan.LineLedger> parseLines(
      JsonObject args, MaterialPrepPlan.PhysicalContainer dest) {
    List<MaterialPrepPlan.LineLedger> list = new ArrayList<>();
    if (args.has("items") && args.get("items").isJsonArray()) {
      for (var el : args.getAsJsonArray("items")) {
        var o = el.getAsJsonObject();
        String item = o.get("item").getAsString().trim();
        if (o.has("potion")) item = BrewJob.bottleKey(o.get("potion").getAsString());
        int target = o.get("target").getAsInt();
        if ("supplementaries:raked_gravel".equals(item)) {
          list.add(new MaterialPrepPlan.LineLedger("minecraft:gravel", target, 0, 0, 0, 0, 0, 0));
        } else {
          list.add(new MaterialPrepPlan.LineLedger(item, target, 0, 0, 0, 0, 0, 0));
        }
      }
      return list;
    }
    if (args.has("blueprint") && args.get("blueprint").isJsonObject()) {
      var bp = args.getAsJsonObject("blueprint");
      String bpName = Agent.str(bp, "name", "");
      int rot = Agent.number(bp, "rotation", 0);
      String mirror = Agent.str(bp, "mirror", "none");
      try {
        var spec = BlueprintLibrary.load(bpName, rot, mirror);
        Map<String, Integer> merged = new TreeMap<>();
        for (var row : BlueprintPlanner.diffBom(spec, Map.of(), Map.of())) {
          if ("supplementaries:raked_gravel".equals(row.itemId())) {
            merged.merge("minecraft:gravel", row.need(), Integer::sum);
          } else if (!row.itemId().startsWith("minecraft:potted_") && !"minecraft:water_cauldron".equals(row.itemId())) {
            merged.merge(row.itemId(), row.need(), Integer::sum);
          }
        }
        merged.forEach((item, need) -> list.add(new MaterialPrepPlan.LineLedger(item, need, 0, 0, 0, 0, 0, 0)));
      } catch (Exception e) {
        throw new IllegalArgumentException("[BLUEPRINT_IO] 无法读取蓝图 " + bpName + "：" + e.getMessage());
      }
    }
    return list;
  }

  private static Map<String, Integer> parseManualFinish(JsonObject args) {
    Map<String, Integer> manual = new TreeMap<>();
    if (args.has("items") && args.get("items").isJsonArray()) {
      for (var el : args.getAsJsonArray("items")) {
        var o = el.getAsJsonObject();
        String item = o.get("item").getAsString().trim();
        int target = o.get("target").getAsInt();
        if ("supplementaries:raked_gravel".equals(item)
            || item.startsWith("minecraft:potted_")
            || "minecraft:water_cauldron".equals(item)) {
          manual.merge(item, target, Integer::sum);
        }
      }
    } else if (args.has("blueprint") && args.get("blueprint").isJsonObject()) {
      var bp = args.getAsJsonObject("blueprint");
      try {
        var spec =
            BlueprintLibrary.load(
                Agent.str(bp, "name", ""), Agent.number(bp, "rotation", 0), Agent.str(bp, "mirror", "none"));
        for (var row : BlueprintPlanner.diffBom(spec, Map.of(), Map.of())) {
          if ("supplementaries:raked_gravel".equals(row.itemId())
              || row.itemId().startsWith("minecraft:potted_")
              || "minecraft:water_cauldron".equals(row.itemId())) {
            manual.merge(row.itemId(), row.need(), Integer::sum);
          }
        }
      } catch (Exception ignored) {
      }
    }
    return manual;
  }

  private static Set<String> parseExcluded(JsonObject args) {
    Set<String> set = new LinkedHashSet<>();
    if (args.has("exclude_items") && args.get("exclude_items").isJsonArray()) {
      for (var el : args.getAsJsonArray("exclude_items")) {
        if (el.isJsonPrimitive()) set.add(el.getAsString().trim());
      }
    }
    if (set.contains("minecraft:potion") && args.has("items")) {
      for (var el : args.getAsJsonArray("items")) {
        var row = el.getAsJsonObject();
        if (row.has("potion")) set.add(BrewJob.bottleKey(row.get("potion").getAsString()));
      }
    }
    return set;
  }

  private static Map<String, Integer> plainBag() {
    var mc = Minecraft.getInstance();
    if (mc.player == null) return Map.of();
    Map<String, Integer> out = new TreeMap<>();
    for (int i = 0; i < 36; i++) {
      var st = mc.player.getInventory().getItem(i);
      if (!st.isEmpty() && LogisticsRuntime.protectedItem(st)) continue;
      if (st.is(net.minecraft.world.item.Items.POTION)) {
        out.merge(WorldSense.fingerprint(st), st.getCount(), Integer::sum);
      } else if (!st.isEmpty() && !st.hasTag()) {
        String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
        if (!LogisticsRuntime.protectedId(id)) {
          out.merge(id, st.getCount(), Integer::sum);
        }
      }
    }
    return out;
  }
}
