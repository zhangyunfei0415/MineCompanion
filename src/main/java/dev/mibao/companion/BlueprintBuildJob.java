package dev.mibao.companion;

import com.google.gson.*;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Layer-by-layer client blueprint construction job owning a managed {@link PlaceJob} / {@link
 * MiningJob} directly (so {@code Actions.job} always stays {@code BlueprintBuildJob}), with 3+1
 * wave dependency ordering, 3D multi-mode automatic scaffolding + temp-support micro-cycles,
 * structured failure diagnostics, SHA-256 checkpoint isolation, and LIFO safe teardown.
 */
public final class BlueprintBuildJob extends Actions.Job {
  private static final String CHECKPOINT_KEY = "blueprint_active";
  private static final String REVIEW_KEY = "blueprint_player_reviewed";
  private static final int MAX_RECORDED_FAILURES = 16;
  private static final String PROCESS_ID = UUID.randomUUID().toString();

  private record PendingWrite(String kind, String process, String operationId) {}

  private record ScaffoldEntry(int wx, int wy, int wz, String blockId, String kind,
      Map<String, String> placedState) {
    JsonObject toJson() {
      var o = new JsonObject();
      o.addProperty("wx", wx);
      o.addProperty("wy", wy);
      o.addProperty("wz", wz);
      o.addProperty("block", blockId);
      o.addProperty("kind", kind);
      o.add("placed_state", Store.GSON.toJsonTree(placedState));
      return o;
    }

    static ScaffoldEntry fromJson(JsonObject o) {
      if (o == null || !o.has("wx") || !o.has("wy") || !o.has("wz") || !o.has("block")) return null;
      if (!o.has("placed_state") || !o.get("placed_state").isJsonObject()) return null;
      Map<String, String> properties = new LinkedHashMap<>();
      o.getAsJsonObject("placed_state").entrySet().forEach(
          e -> properties.put(e.getKey(), e.getValue().getAsString()));
      return new ScaffoldEntry(
          o.get("wx").getAsInt(),
          o.get("wy").getAsInt(),
          o.get("wz").getAsInt(),
          o.get("block").getAsString(),
          o.has("kind") ? o.get("kind").getAsString() : "RAMP_STEP",
          Map.copyOf(properties));
    }
  }

  private record PendingScaffold(
      int wx,
      int wy,
      int wz,
      String blockId,
      String kind,
      boolean isTempSupport,
      int retryStepIdx,
      String bandKey) {}

  private final String fileName;
  private final String displayName;
  private final String blueprintSha256;
  private final boolean fullRange;
  private final Set<String> unverifiedTransforms;
  private final String worldDim;
  private final boolean initiallyAsk;
  private final int anchorX, anchorY, anchorZ, rotation, yMin, yMax, maxBlocks;
  private final String mirror;
  private final BlueprintScaffoldPlanner.Mode requestedScaffoldMode;
  private final String requestedScaffoldBlock;
  private final boolean keepScaffold;
  private final int bpMinX, bpMaxX, bpMinZ, bpMaxZ, baseGroundY;

  private final List<BlueprintPlanner.BuildStep> steps;
  private final Set<String> blueprintSolidKeys = new HashSet<>();
  private final Map<String, Integer> missingCounts = new LinkedHashMap<>();
  private final List<JsonObject> failures = new ArrayList<>();
  private final List<JsonObject> stateMismatchSamples = new ArrayList<>();
  private final JsonArray structureDifferences = new JsonArray();
  private final List<String> unloadedSamples = new ArrayList<>();
  private final ArrayDeque<Integer> deferredRetryQueue = new ArrayDeque<>();
  private final Set<Integer> retriedSteps = new HashSet<>();
  private final Set<Integer> provisionalTried = new HashSet<>();
  private final BitSet confirmedSteps = new BitSet();
  private final Map<BlockPos, PendingWrite> unresolvedWrites = new LinkedHashMap<>();
  private final Map<BlockPos, List<String>> alignmentTrials = new LinkedHashMap<>();
  private final Set<Integer> tempTriedSteps = new HashSet<>();
  private final Set<String> elevationPlannedBands = new HashSet<>();
  private final Map<Integer, Integer> stepScaffoldAttempts = new HashMap<>();
  private final Set<String> solidFallbackBands = new HashSet<>();
  private final ArrayDeque<PendingScaffold> pendingScaffoldPlacements = new ArrayDeque<>();
  private final List<ScaffoldEntry> scaffoldStack = new ArrayList<>();
  private Navigator teardownApproachNav;
  private ScaffoldEntry teardownApproachEntry;
  private Consumer<Boolean> teardownApproachCallback;
  private boolean teardownApproachIsStepOff;
  private boolean teardownStepOffTried;
  private final Set<String> scaffoldKeys = new HashSet<>();
  private final ScaffoldJob.DropScope removedDrops = new ScaffoldJob.DropScope();
  private final Deque<String> pendingDropCollectIds = new ArrayDeque<>();

  private int cursor,
      placed,
      verifiedNew,
      alreadyMatched,
      stateMismatch,
      skippedMissingItem,
      skippedUnsupported,
      blockedExisting,
      unloaded,
      failed,
      scaffoldsPlaced,
      scaffoldsRemoved,
      scaffoldsCollected,
      teardownFailed;
  private PlaceJob activePlace;
  private int readySecondSlab = -1;
  private MiningJob activeMine;
  private ScaffoldEntry activeMineEntry;
  private Consumer<Boolean> activeMineCallback;
  private CollectionJob activeCollect;
  private BlueprintPlanner.BuildStep activeStep;
  private int activeStepIndex = -1;
  private final ArrayDeque<ScaffoldEntry> pendingTempCleanups = new ArrayDeque<>();
  private int tempCleanupTargetStepIdx = -1;
  private boolean tearingDown;
  private boolean teardownClimbCleared;
  private boolean dropCollectStarted;
  private final ScaffoldJob.ClimbExit climbExit = new ScaffoldJob.ClimbExit();
  private String needScaffoldError = "";
  private boolean finishedNormally;
  private boolean cleanupOnly;
  private boolean alignCreate, fillWater, finishingStarted;
  private BlueprintFinishingJob activeFinishing;
  private String finishingReceipt = "";
  private int confirmedFinishingUses;
  private String cleanupReturnState = "paused";
  private JsonObject beforeCleanup;
  private int finalScanAfter = -1;
  private int verificationCursor;
  private int matchedFluid, fluidTargets, missingCells;
  private boolean verifying;

  public BlueprintBuildJob finishing(boolean alignCreate, boolean fillWater) {
    this.alignCreate = alignCreate;
    this.fillWater = fillWater;
    saveCheckpoint("running");
    return this;
  }

  public static boolean needsAlignment() {
    JsonObject cp = currentCheckpoint();
    return cp != null && "true".equals(string(cp, "align_create"));
  }

  public static boolean needsWater() {
    JsonObject cp = currentCheckpoint();
    return cp != null && "true".equals(string(cp, "fill_water"));
  }

  public static boolean needsRemoval(Boolean keepOverride) {
    JsonObject cp = currentCheckpoint();
    if (cp == null) return false;
    boolean keep = keepOverride != null ? keepOverride : "true".equals(string(cp, "keep_scaffold"));
    return !keep && (nonempty(cp, "scaffold_stack")
        || BlueprintScaffoldPlanner.parseMode(string(cp, "scaffold_mode"))
            != BlueprintScaffoldPlanner.Mode.NONE);
  }

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  public BlueprintBuildJob(
      String name,
      int anchorX,
      int anchorY,
      int anchorZ,
      int rotation,
      String mirror,
      int yMin,
      int yMax,
      Consumer<String> done)
      throws IOException {
    this(name, anchorX, anchorY, anchorZ, rotation, mirror, yMin, yMax, 0, "auto", "", false, done);
  }

  public BlueprintBuildJob(
      String name,
      int anchorX,
      int anchorY,
      int anchorZ,
      int rotation,
      String mirror,
      int yMin,
      int yMax,
      int maxBlocks,
      Consumer<String> done)
      throws IOException {
    this(
        name,
        anchorX,
        anchorY,
        anchorZ,
        rotation,
        mirror,
        yMin,
        yMax,
        maxBlocks,
        "auto",
        "",
        false,
        done);
  }

  public BlueprintBuildJob(
      String name,
      int anchorX,
      int anchorY,
      int anchorZ,
      int rotation,
      String mirror,
      int yMin,
      int yMax,
      int maxBlocks,
      String scaffoldMode,
      String scaffoldBlock,
      boolean keepScaffold,
      Consumer<String> done)
      throws IOException {
    this(
        name,
        anchorX,
        anchorY,
        anchorZ,
        rotation,
        mirror,
        yMin,
        yMax,
        maxBlocks,
        scaffoldMode,
        scaffoldBlock,
        keepScaffold,
        true,
        "",
        done);
  }

  BlueprintBuildJob(
      String name,
      int anchorX,
      int anchorY,
      int anchorZ,
      int rotation,
      String mirror,
      int yMin,
      int yMax,
      int maxBlocks,
      String scaffoldMode,
      String scaffoldBlock,
      boolean keepScaffold,
      boolean saveInitialCheckpoint,
      String expectedHash,
      Consumer<String> done)
      throws IOException {
    super(done);
    BlueprintLibrary.LoadedBlueprint loaded =
        BlueprintLibrary.loadWithMeta(name, rotation, mirror);
    BlueprintFormat.BlueprintSpec spec = loaded.spec();
    this.fileName = loaded.entry().name();
    this.displayName = spec.name;
    this.blueprintSha256 = loaded.sha256();
    BlueprintOperations.checkHash(expectedHash, this.blueprintSha256);
    if (CrosshairContext.isSubspaceCoordinate(anchorX, anchorY, anchorZ)) {
      throw new IllegalArgumentException(
          CrosshairContext.guardMessage("蓝图施工", anchorX, anchorY, anchorZ));
    }
    this.worldDim = Store.worldDimKey();
    this.initiallyAsk = !Store.config.fullGameControl && "ASK".equals(Store.config.permission);
    this.anchorX = anchorX;
    this.anchorY = anchorY;
    this.anchorZ = anchorZ;
    this.rotation = BlueprintFormat.normalizeRotation(rotation);
    this.mirror = BlueprintFormat.normalizeMirror(mirror);
    this.yMin = Math.max(0, yMin);
    this.yMax = Math.min(spec.sizeY - 1, yMax < 0 ? spec.sizeY - 1 : yMax);
    this.fullRange = this.yMin == 0 && this.yMax == spec.sizeY - 1;
    this.unverifiedTransforms = spec.unverifiedTransforms;
    this.maxBlocks = Math.max(0, maxBlocks);
    this.requestedScaffoldMode = BlueprintScaffoldPlanner.parseMode(scaffoldMode);
    this.requestedScaffoldBlock = scaffoldBlock == null ? "" : scaffoldBlock.strip();
    this.keepScaffold = keepScaffold;
    this.bpMinX = anchorX;
    this.bpMaxX = anchorX + spec.sizeX - 1;
    this.bpMinZ = anchorZ;
    this.bpMaxZ = anchorZ + spec.sizeZ - 1;
    var p = mc().player;
    this.baseGroundY = p == null ? anchorY : Math.min(anchorY, p.blockPosition().getY());
    for (var v : spec.voxels) {
      blueprintSolidKeys.add(
          BlueprintScaffoldPlanner.posKey(anchorX + v.x(), anchorY + v.y(), anchorZ + v.z()));
    }
    this.steps =
        BlueprintPlanner.allTargets(spec, anchorX, anchorY, anchorZ, this.yMin, this.yMax);
    if (steps.isEmpty()) throw new IllegalArgumentException("[EMPTY_RANGE] 选定范围没有蓝图目标");
    if (saveInitialCheckpoint) {
      for (var step : steps) {
        var block = ResourceLocation.tryParse(step.blockId());
        if (block == null || !BuiltInRegistries.BLOCK.containsKey(block)) {
          throw new IllegalArgumentException("[BLUEPRINT_BLOCK_UNAVAILABLE] 当前版本缺少蓝图方块 " + step.blockId());
        }
      }
      JsonObject previous = currentCheckpoint();
      if (previous != null && (!Set.of("complete", "aborted", "range_complete").contains(string(previous, "state"))
          || nonempty(previous, "scaffold_stack") || nonempty(previous, "unresolved_writes"))) {
        throw new IllegalStateException("[BLUEPRINT_ACTIVE] 当前世界已有施工断点，请先查看状态、续建或中止");
      }
      saveCheckpoint("running");
    }
  }

  public static String dryRunReport(
      String name,
      int anchorX,
      int anchorY,
      int anchorZ,
      int rotation,
      String mirror,
      int yMin,
      int yMax)
      throws IOException {
    BlueprintLibrary.LoadedBlueprint loaded =
        BlueprintLibrary.loadWithMeta(name, rotation, mirror);
    return BlueprintPreview.synchronous(loaded, anchorX, anchorY, anchorZ, yMin, yMax);
  }

  public static void previewAsync(String name, int ax, int ay, int az, int rot, String mir,
      int yMin, int yMax, Consumer<String> done) {
    BlueprintPreview.begin(name, ax, ay, az, rot, mir, yMin, yMax, done);
  }

  public static void tickPreviews() {
    BlueprintPreview.tick();
  }

  public static Map<String, Integer> previewRemainingMaterials(
      String name, int x, int y, int z, int rotation, String mirror, int yMin, int yMax)
      throws IOException {
    var spec = BlueprintLibrary.loadWithMeta(name, rotation, mirror).spec();
    return previewRemainingMaterials(spec, x, y, z, yMin, yMax);
  }

  public static Map<String, Integer> previewRemainingMaterials(
      BlueprintFormat.BlueprintSpec spec, int x, int y, int z, int yMin, int yMax) {
    int hi = yMax < 0 ? spec.sizeY - 1 : Math.min(spec.sizeY - 1, yMax);
    var targets = BlueprintPlanner.allTargets(spec, x, y, z, Math.max(0, yMin), hi);
    if (targets.isEmpty()) throw new IllegalStateException("[EMPTY_RANGE] 选定范围没有蓝图目标");
    Map<String, Integer> result = new LinkedHashMap<>();
    for (var target : targets) {
      var status = inspect(target);
      if (status == BlueprintPlanner.MatchStatus.MATCHED) continue;
      if (BlueprintPlanner.pendingWater(target, status)
          && mc().level.getBlockState(pos(target)).isAir()) {
        if (BlueprintFinishPolicy.waterSource(target.targetState()))
          result.merge("minecraft:water_bucket", 1, Integer::sum);
        continue;
      }
      if (status == null || status == BlueprintPlanner.MatchStatus.BLOCKED_EXISTING
          || status == BlueprintPlanner.MatchStatus.STATE_MISMATCH || !canPlace(target)) {
        throw new IllegalStateException("[BLUEPRINT_PREFLIGHT_BLOCKED] 无法校验备料范围："
            + pos(target).toShortString() + " " + target.blockId() + " " + status);
      }
      result.merge(target.itemId(), BlueprintPlanner.materialRemaining(target, status), Integer::sum);
    }
    return Map.copyOf(result);
  }

  static BlockPos pos(BlueprintPlanner.BuildStep target) {
    return new BlockPos(target.wx(), target.wy(), target.wz());
  }

  private static BlueprintPlanner.MatchStatus inspect(BlueprintPlanner.BuildStep target) {
    var client = mc();
    BlockPos pos = pos(target);
    if (!loaded(client, pos)) return null;
    BlockState current = client.level.getBlockState(pos);
    return BlueprintPlanner.classifyBlock(
        BuiltInRegistries.BLOCK.getKey(current.getBlock()).toString(), extractProperties(current),
        current.canBeReplaced(), target);
  }

  static boolean loaded(Minecraft client, BlockPos pos) {
    return client.level != null && !client.level.isOutsideBuildHeight(pos) && client.level.hasChunkAt(pos);
  }

  static boolean canPlace(BlueprintPlanner.BuildStep target) {
    if (BlueprintPlanner.isUnsupportedDirect(target.blockId(), target.targetState())
        || !isItemPlaceable(target.itemId())) return false;
    if (!BlueprintPlanner.doubleSlab(target)) return true;
    ResourceLocation block = ResourceLocation.tryParse(target.blockId());
    return block != null && BuiltInRegistries.BLOCK.get(block) instanceof SlabBlock
        && !"true".equals(target.targetState().get("waterlogged"));
  }

  public static JsonObject statusJson() {
    return statusJson(0, MAX_RECORDED_FAILURES);
  }

  public static JsonObject statusJson(int offset, int limit) {
    if (Actions.job instanceof BlueprintBuildJob job) {
      var o = job.buildSummaryJson(job.tearingDown ? "teardown" : "running");
      JsonArray rows = job.cleanupOnly && job.beforeCleanup != null
          && job.beforeCleanup.has("final_differences")
          ? job.beforeCleanup.getAsJsonArray("final_differences") : job.structureDifferences;
      BlueprintPlanner.addDifferencePage(o, rows, offset, limit);
      o.addProperty("active_now", true);
      if (job.activeStep != null) {
        var cur = new JsonObject();
        cur.addProperty("step_index", job.activeStepIndex);
        cur.addProperty("wx", job.activeStep.wx());
        cur.addProperty("wy", job.activeStep.wy());
        cur.addProperty("wz", job.activeStep.wz());
        cur.addProperty("block", job.activeStep.blockId());
        cur.addProperty("item", job.activeStep.itemId());
        cur.addProperty("sub_status", ActionSummary.describe(Actions.status));
        o.add("current_step", cur);
      }
      return o;
    }
    if (Store.data != null && Store.data.blueprintCheckpoints != null) {
      JsonObject cp =
          Store.data.blueprintCheckpoints.get(Store.worldDimKey() + "|" + CHECKPOINT_KEY);
      if (cp != null) {
        var o = statusView(cp, offset, limit);
        o.addProperty("active_now", false);
        if (!"2".equals(string(cp, "checkpoint_schema"))) o.addProperty("legacy_read_only", true);
        return o;
      }
    }
    var empty = new JsonObject();
    empty.addProperty("state", "none");
    empty.addProperty("active_now", false);
    BlueprintPlanner.addDifferencePage(empty, new JsonArray(), offset, limit);
    return empty;
  }

  private static JsonObject currentCheckpoint() {
    if (Store.data == null || Store.data.blueprintCheckpoints == null) return null;
    return Store.data.blueprintCheckpoints.get(Store.worldDimKey() + "|" + CHECKPOINT_KEY);
  }

  record AbortedReview(net.minecraft.client.multiplayer.ClientLevel world, String scope,
      JsonObject checkpoint, boolean releaseScaffolds, JsonArray observations) {}

  static AbortedReview inspectAbortedReview(boolean releaseScaffolds) {
    var client = mc();
    var cp = currentCheckpoint();
    if (!manualReviewAllowed() || cp == null || !"aborted".equals(string(cp, "state"))
        || (!nonempty(cp, "unresolved_writes")
            && !(releaseScaffolds && nonempty(cp, "scaffold_stack")))) return null;
    return new AbortedReview(client.level, Store.worldDimKey(), cp, releaseScaffolds,
        recoveryObservations(cp, releaseScaffolds));
  }

  static String confirmAbortedReview(AbortedReview review) {
    if (review == null || !manualReviewAllowed() || review.world() != mc().level
        || !review.scope().equals(Store.worldDimKey()) || review.checkpoint() != currentCheckpoint()
        || !"aborted".equals(string(review.checkpoint(), "state"))) {
      return "现场、工程或作业状态已变化，请重新核对。";
    }
    var cp = review.checkpoint();
    var current = recoveryObservations(cp, review.releaseScaffolds());
    if (!current.equals(review.observations())) return "现场已变化，请重新核对记录。";
    for (var row : current) {
      if (!row.getAsJsonObject().get("loaded").getAsBoolean()) {
        return "部分复核位置未加载，请先到相关工地并重新核对。";
      }
    }
    if (!Store.claimControl()) return "另一窗口持有此实例的记录写入权。";
    var checkpoints = Store.data.blueprintCheckpoints;
    String activeKey = review.scope() + "|" + CHECKPOINT_KEY;
    String archiveKey = review.scope() + "|" + REVIEW_KEY;
    var archived = new JsonObject();
    archived.addProperty("reviewed_at", java.time.Instant.now().toString());
    archived.addProperty("blueprint_sha256", string(cp, "blueprint_sha256"));
    archived.addProperty("file_name", string(cp, "file_name"));
    archived.addProperty("released_scaffolds", review.releaseScaffolds());
    archived.add("observations", current);
    var previousArchive = checkpoints.get(archiveKey);
    var history = new JsonArray();
    if (previousArchive != null && nonempty(previousArchive, "reviews")) {
      var older = previousArchive.getAsJsonArray("reviews");
      for (int i = Math.max(0, older.size() - 7); i < older.size(); i++) history.add(older.get(i));
    }
    history.add(archived);
    var archive = new JsonObject();
    archive.add("reviews", history);
    var previousCheckpoints = new LinkedHashMap<>(checkpoints);
    checkpoints.put(archiveKey, archive);
    // Store evicts oldest checkpoint keys. Refresh the active key only after preserving its record.
    checkpoints.remove(activeKey);
    checkpoints.put(activeKey, BlueprintPlanner.releaseAbortedBlockers(cp, review.releaseScaffolds()));
    if (!Store.saveWorld()) {
      checkpoints.clear();
      checkpoints.putAll(previousCheckpoints);
      return "世界记录未能保存，原工程仍保留占用。";
    }
    return review.releaseScaffolds()
        ? "已归档现场复核及遗留责任，玩家接手临设，可以新开工程。"
        : "已归档未决操作。仍登记的临设可继续安全清理。";
  }

  private static boolean manualReviewAllowed() {
    return mc().level != null && mc().player != null && mc().screen instanceof WorkbenchScreen
        && !GameInputJob.injecting && Actions.job == null && !Agent.busy
        && Agent.production == null && Agent.routine == null && Agent.session == null
        && Agent.pendingTool.isEmpty();
  }

  private static JsonArray recoveryObservations(JsonObject cp, boolean releaseScaffolds) {
    var observed = new JsonArray();
    appendReviewRows(cp, "unresolved_writes", observed);
    if (releaseScaffolds) appendReviewRows(cp, "scaffold_stack", observed);
    return observed;
  }

  private static void appendReviewRows(JsonObject cp, String field, JsonArray observations) {
    if (!nonempty(cp, field)) return;
    var client = mc();
    for (var value : cp.getAsJsonArray(field)) {
      var row = value.getAsJsonObject();
      var pos = new BlockPos(row.get("wx").getAsInt(), row.get("wy").getAsInt(), row.get("wz").getAsInt());
      var result = row.deepCopy();
      result.remove("process");
      result.addProperty("record_type", field);
      boolean loaded = loaded(client, pos);
      result.addProperty("loaded", loaded);
      if (loaded) {
        var state = client.level.getBlockState(pos);
        result.addProperty("observed_block", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        result.add("observed_state", Store.GSON.toJsonTree(extractProperties(state)));
      }
      observations.add(result);
    }
  }

  private static String string(JsonObject row, String field) {
    return row.has(field) && row.get(field).isJsonPrimitive() ? row.get(field).getAsString() : "";
  }

  private static boolean nonempty(JsonObject row, String field) {
    return row.has(field) && row.get(field).isJsonArray() && !row.getAsJsonArray(field).isEmpty();
  }

  public static JsonObject pauseActive() {
    if (!(Actions.job instanceof BlueprintBuildJob job)) {
      var out = new JsonObject();
      out.addProperty("paused", false);
      out.addProperty("message", "当前没有正在运行的蓝图任务。");
      return out;
    }
    job.stopChild();
    job.finishedNormally = true;
    RollbackJob.recordingSuppressed = false;
    job.saveCheckpoint("paused");
    JsonObject summary = job.buildSummaryJson("paused");
    job.finish("部分完成：[BLUEPRINT_PAUSED] 已暂停蓝图施工并保存断点。" + summary);
    var out = summary.deepCopy();
    out.addProperty("paused", true);
    return out;
  }

  public static JsonObject abortActive() {
    if (Actions.job instanceof BlueprintBuildJob job) {
      job.stopChild();
      job.finishedNormally = true;
      if (job.cleanupOnly) job.cleanupReturnState = "aborted";
      RollbackJob.recordingSuppressed = false;
      job.saveCheckpoint("aborted");
      JsonObject summary = job.buildSummaryJson("aborted");
      job.finish("部分完成：[BLUEPRINT_ABORTED] 已中止蓝图施工，临设和未决写入仍保留在工程记录。" + summary);
      var out = summary.deepCopy();
      out.addProperty("aborted", true);
      return out;
    }
    var out = new JsonObject();
    JsonObject cp = currentCheckpoint();
    if (cp != null) {
      cp.addProperty("state", "aborted");
      Store.saveSoon();
    }
    out.addProperty("aborted", true);
    out.addProperty("message", "工程已中止，保留现场记录供查询。");
    return out;
  }

  public static boolean clearWorldCheckpoint() {
    JsonObject cp = currentCheckpoint();
    if (cp == null || Actions.job instanceof BlueprintBuildJob
        || nonempty(cp, "scaffold_stack") || nonempty(cp, "unresolved_writes")) return false;
    Object prev = Store.data.blueprintCheckpoints.remove(Store.worldDimKey() + "|" + CHECKPOINT_KEY);
    if (prev != null) {
      Store.saveSoon();
      return true;
    }
    return false;
  }

  public static Actions.Job cleanupScaffold(Consumer<String> done) throws IOException {
    if (Store.data != null && Store.data.blueprintCheckpoints != null) {
      JsonObject cp =
          Store.data.blueprintCheckpoints.get(Store.worldDimKey() + "|" + CHECKPOINT_KEY);
      if (cp != null
          && cp.has("scaffold_stack")
          && cp.get("scaffold_stack").isJsonArray()
          && cp.getAsJsonArray("scaffold_stack").size() > 0) {
        BlueprintBuildJob job = restore(0, null, done, true);
        job.cursor = job.steps.size();
        job.tearingDown = true;
        job.cleanupOnly = true;
        job.cleanupReturnState = string(cp, "state");
        job.beforeCleanup = cp;
        return job;
      }
    }
    throw new IllegalStateException("[NOT_FOUND] 当前蓝图工程没有可清理的临设");
  }

  public static BlueprintBuildJob resumeFromCheckpoint(int maxBlocks, Consumer<String> done)
      throws IOException {
    return resumeFromCheckpoint(maxBlocks, null, done);
  }

  public static BlueprintBuildJob resumeFromCheckpoint(
      int maxBlocks, Boolean keepScaffoldOverride, Consumer<String> done) throws IOException {
    return restore(maxBlocks, keepScaffoldOverride, done, false);
  }

  private static BlueprintBuildJob restore(
      int maxBlocks, Boolean keepScaffoldOverride, Consumer<String> done, boolean cleanup)
      throws IOException {
    if (Store.data == null || Store.data.blueprintCheckpoints == null)
      throw new IllegalStateException("[NOT_FOUND] 当前世界没有可恢复的蓝图断点");
    String key = Store.worldDimKey() + "|" + CHECKPOINT_KEY;
    JsonObject cp = Store.data.blueprintCheckpoints.get(key);
    if (cp == null || (!cp.has("file_name") && !cp.has("name")))
      throw new IllegalStateException("[NOT_FOUND] 当前世界没有可恢复的蓝图断点");
    if (!"2".equals(string(cp, "checkpoint_schema"))
        || string(cp, "blueprint_sha256").isBlank()
        || string(cp, "world_dim").isBlank()) {
      throw new IllegalStateException("[LEGACY_BLUEPRINT] 旧断点仅供查询，请用原图和锚点只读重扫");
    }
    if (!cleanup && "aborted".equals(string(cp, "state")))
      throw new IllegalStateException("[BLUEPRINT_ABORTED] 已中止工程不能续建");
    if (cp.has("world_dim")) {
      String savedDim = cp.get("world_dim").getAsString();
      if (!savedDim.isBlank() && !savedDim.equals(Store.worldDimKey())) {
        throw new IllegalStateException(
            "[WRONG_CONTEXT] 蓝图断点属于其他世界或维度：" + savedDim + "，拒绝跨界续建");
      }
    }
    String targetName =
        cp.has("file_name") && !cp.get("file_name").getAsString().isBlank()
            ? cp.get("file_name").getAsString()
            : cp.get("name").getAsString();
    int rot = cp.has("rotation") ? cp.get("rotation").getAsInt() : 0;
    String mir = cp.has("mirror") ? cp.get("mirror").getAsString() : "none";
    String expectedSha = cp.has("blueprint_sha256") ? cp.get("blueprint_sha256").getAsString() : "";
    String scMode = cp.has("scaffold_mode") ? cp.get("scaffold_mode").getAsString() : "auto";
    String scBlock = cp.has("scaffold_block") ? cp.get("scaffold_block").getAsString() : "";
    boolean keep =
        keepScaffoldOverride != null
            ? keepScaffoldOverride
            : (cp.has("keep_scaffold") && cp.get("keep_scaffold").getAsBoolean());
    BlueprintBuildJob job =
        new BlueprintBuildJob(
            targetName,
            cp.get("anchor_x").getAsInt(),
            cp.get("anchor_y").getAsInt(),
            cp.get("anchor_z").getAsInt(),
            rot,
            mir,
            cp.get("y_min").getAsInt(),
            cp.get("y_max").getAsInt(),
            maxBlocks,
            scMode,
            scBlock,
            keep,
            false,
            "",
            done);
    if (!expectedSha.equalsIgnoreCase(job.blueprintSha256)) {
      throw new IllegalStateException(
          "[BLUEPRINT_HASH_MISMATCH] 蓝图文件与断点 SHA-256 不符，保留原工程供查询");
    }
    if (cp.has("scaffold_stack") && cp.get("scaffold_stack").isJsonArray()) {
      for (JsonElement el : cp.getAsJsonArray("scaffold_stack")) {
        ScaffoldEntry se = el.isJsonObject() ? ScaffoldEntry.fromJson(el.getAsJsonObject()) : null;
        if (se == null) {
          throw new IllegalStateException("[SCAFFOLD_OWNERSHIP_UNCONFIRMED] 工程记录中有临设缺少放置证据");
        }
        if (job.scaffoldKeys.add(BlueprintScaffoldPlanner.posKey(se.wx(), se.wy(), se.wz()))) {
          job.scaffoldStack.add(se);
        }
      }
    }
    if (nonempty(cp, "unresolved_writes")) {
      for (JsonElement el : cp.getAsJsonArray("unresolved_writes")) {
        JsonObject row = el.getAsJsonObject();
        job.unresolvedWrites.put(
            new BlockPos(row.get("wx").getAsInt(), row.get("wy").getAsInt(), row.get("wz").getAsInt()),
            new PendingWrite(string(row, "kind"), string(row, "process"), string(row, "operation_id")));
      }
    }
    if (nonempty(cp, "confirmed_cells")) {
      Set<BlockPos> processed = new HashSet<>();
      for (JsonElement el : cp.getAsJsonArray("confirmed_cells")) {
        var row = el.getAsJsonObject();
        processed.add(new BlockPos(row.get("wx").getAsInt(), row.get("wy").getAsInt(), row.get("wz").getAsInt()));
      }
      for (int i = 0; i < job.steps.size(); i++) {
        if (processed.contains(pos(job.steps.get(i)))) job.confirmedSteps.set(i);
      }
    }
    String encoded = string(cp, "confirmed_step_bits");
    if (!encoded.isBlank()) {
      job.confirmedSteps.or(BitSet.valueOf(Base64.getDecoder().decode(encoded)));
      if (job.confirmedSteps.length() > job.steps.size()) {
        throw new IllegalStateException("[BLUEPRINT_CHECKPOINT_INVALID] 断点确认索引超出蓝图范围");
      }
    }
    if (nonempty(cp, "alignment_trials")) {
      for (JsonElement entry : cp.getAsJsonArray("alignment_trials")) {
        var row = entry.getAsJsonObject();
        var pos = new BlockPos(row.get("wx").getAsInt(), row.get("wy").getAsInt(),
            row.get("wz").getAsInt());
        var values = new ArrayList<String>();
        for (JsonElement e : row.getAsJsonArray("tried")) values.add(e.getAsString());
        if (values.size() > BlueprintFinishPolicy.MAX_WRENCH_USES
            || job.alignmentTrials.put(pos, values) != null)
          throw new IllegalStateException("[BLUEPRINT_CHECKPOINT_INVALID] 校向记录异常，不能自动续建");
      }
    }
    job.alignCreate = needsAlignment();
    job.fillWater = needsWater();
    if (!cleanup) job.saveCheckpoint("running");
    return job;
  }

  @Override
  void tick() {
    if (finishedNormally) return;
    if (epoch != Agent.epoch || mc().level != world || !scope.equals(Store.scope())
        || !worldDim.equals(Store.worldDimKey())) {
      stopChild();
      finishedNormally = true;
      finish("部分完成：[WRONG_CONTEXT] 世界或维度已变更，已停止蓝图写操作。");
      return;
    }
    boolean willRemove = cleanupOnly || (!keepScaffold && (tearingDown || !scaffoldStack.isEmpty()
        || !pendingTempCleanups.isEmpty() || requestedScaffoldMode != BlueprintScaffoldPlanner.Mode.NONE));
    if (!runtimeWriteAllowed(initiallyAsk, !cleanupOnly, willRemove)) {
      stopChild();
      finishedNormally = true;
      saveCheckpoint("paused");
      finish("部分完成：[PERMISSION_REQUIRED] 建造操作授权或控制权已失效，工程已暂停。"
          + buildSummaryJson("paused"));
      return;
    }
    if (++ticks > 14400) {
      stopChild();
      finishedNormally = true;
      RollbackJob.recordingSuppressed = false;
      saveCheckpoint("timeout");
      finish("部分完成：[BLUEPRINT_TIMEOUT] 蓝图施工达到单次超时，已保存断点。" + buildSummaryJson("timeout"));
      return;
    }
    var mc = mc();
    if (mc.player == null || mc.level == null) {
      stopChild();
      finishedNormally = true;
      RollbackJob.recordingSuppressed = false;
      saveCheckpoint("disconnected");
      finish("失败：[WRONG_CONTEXT] 世界未就绪");
      return;
    }
    if (SurvivalPolicy.shouldPauseBuildWork(
        mc.player.getHealth(),
        mc.player.getMaxHealth(),
        mc.player.getFoodData().getFoodLevel(),
        mc.gameMode != null && mc.gameMode.getPlayerMode() == GameType.CREATIVE,
        Store.config.testIgnoreLowHealth)) {
      stopChild();
      finishedNormally = true;
      RollbackJob.recordingSuppressed = false;
      saveCheckpoint("paused");
      finish(
          "部分完成：[BLUEPRINT_PAUSED] 生命或饱食过低（生命 "
              + Math.round(mc.player.getHealth())
              + "，饱食 "
              + mc.player.getFoodData().getFoodLevel()
              + "），已暂停蓝图施工并保存断点，请补给后继续。"
              + buildSummaryJson("paused"));
      return;
    }

    if (activePlace != null) {
      boolean suppress = activeStep == null;
      RollbackJob.recordingSuppressed = suppress;
      try {
        activePlace.tick();
      } finally {
        RollbackJob.recordingSuppressed = false;
      }
      updateStatusLine();
      return;
    }
    if (verifying) {
      finishBuild();
      return;
    }

    if (activeMine != null) {
      RollbackJob.recordingSuppressed = true;
      try {
        BlockPos position = new BlockPos(activeMineEntry.wx(), activeMineEntry.wy(), activeMineEntry.wz());
        if (!mc.level.hasChunkAt(position)
            || (!mc.level.getBlockState(position).isAir()
                && !sameScaffold(activeMineEntry, mc.level.getBlockState(position)))
            || mc.player.blockPosition().below().equals(position)) {
          activeMine.stop();
          activeMine = null;
          activeMineCallback.accept(false);
        } else activeMine.tick();
      } finally {
        RollbackJob.recordingSuppressed = false;
      }
      updateStatusLine();
      return;
    }

    if (activeCollect != null) {
      RollbackJob.recordingSuppressed = true;
      try {
        activeCollect.tick();
      } finally {
        RollbackJob.recordingSuppressed = false;
      }
      updateStatusLine();
      return;
    }

    if (teardownApproachNav != null) {
      int nr = teardownApproachNav.tick();
      if (nr == 0) {
        updateStatusLine();
        return;
      }
      ScaffoldEntry approached = teardownApproachEntry;
      Consumer<Boolean> cb = teardownApproachCallback;
      boolean wasStepOff = teardownApproachIsStepOff;
      teardownApproachNav.stop();
      teardownApproachNav = null;
      teardownApproachEntry = null;
      teardownApproachCallback = null;
      teardownApproachIsStepOff = false;
      if (nr < 0 || approached == null) {
        if (cb != null) cb.accept(false);
        return;
      }
      if (wasStepOff) {
        boolean onGround = mc.player != null && mc.player.onGround();
        boolean onScaffolding = isStandingOnScaffolding(mc);
        boolean onTrackedSupport =
            mc.player != null
                && scaffoldKeys.contains(
                    BlueprintScaffoldPlanner.posKey(
                        mc.player.blockPosition().getX(),
                        mc.player.blockPosition().getY() - 1,
                        mc.player.blockPosition().getZ()));
        boolean stillNeedsStepOff =
            mc.player != null
                && TeardownReachPlanner.needsSolidStepOff(
                    mc.player.blockPosition().getX(),
                    mc.player.blockPosition().getY(),
                    mc.player.blockPosition().getZ(),
                    approached.wx(),
                    approached.wy(),
                    approached.wz());
        if (!TeardownReachPlanner.stepOffVerified(
            onGround, onScaffolding, onTrackedSupport, stillNeedsStepOff)) {
          if (cb != null) cb.accept(false);
          return;
        }
      }
      launchScaffoldMine(approached, wasStepOff, cb);
      return;
    }

    if (tearingDown) {
      tickTeardown(mc);
      return;
    }

    if (!pendingTempCleanups.isEmpty() && tempCleanupTargetStepIdx < 0) {
      // Remove completed step's temporary side-face support block before moving on
      ScaffoldEntry temp = pendingTempCleanups.peekFirst();
      launchScaffoldMine(
          temp,
          ok -> {
            pendingTempCleanups.pollFirst();
            var key = BlueprintScaffoldPlanner.posKey(temp.wx(), temp.wy(), temp.wz());
            if (!ok) scaffoldStack.add(temp);
            else {
              scaffoldKeys.remove(key);
              scaffoldsRemoved++;
            }
            saveCheckpoint("running");
          });
      return;
    }

    if (!pendingScaffoldPlacements.isEmpty()) {
      tickNextScaffoldPlacement(mc);
      return;
    }

    if (maxBlocks > 0
        && placed >= maxBlocks
        && (cursor < steps.size() || readySecondSlab >= 0 || !deferredRetryQueue.isEmpty())) {
      finishedNormally = true;
      saveCheckpoint("paused");
      finish(
          "部分完成：[BLUEPRINT_BATCH_LIMIT] 本批已放置 "
              + placed
              + " 格，断点已保存，可用 blueprint_status(action=resume) 续建。"
              + buildSummaryJson("paused"));
      return;
    }

    boolean creative =
        mc.gameMode != null && mc.gameMode.getPlayerMode() == GameType.CREATIVE;
    updateStatusLine();

    int scanBudget = 0;
    while (scanBudget < 32) {
      boolean isRetry = false;
      boolean secondSlab = readySecondSlab >= 0;
      int stepIdx;
      if (secondSlab) {
        stepIdx = readySecondSlab;
        readySecondSlab = -1;
      } else if (cursor < steps.size()) {
        stepIdx = cursor++;
      } else if (!deferredRetryQueue.isEmpty()) {
        stepIdx = deferredRetryQueue.removeFirst();
        isRetry = true;
      } else {
        break;
      }
      scanBudget++;
      BlueprintPlanner.BuildStep step = steps.get(stepIdx);
      BlockPos pos = new BlockPos(step.wx(), step.wy(), step.wz());
      if (!loaded(mc, pos)) {
        unloaded++;
        if (unloadedSamples.size() < 8) unloadedSamples.add(pos.toShortString());
        continue;
      }
      BlockState cur = mc.level.getBlockState(pos);
      String curId = BuiltInRegistries.BLOCK.getKey(cur.getBlock()).toString();
      Map<String, String> curProps = extractProperties(cur);
      boolean replaceable = cur.canBeReplaced() || BlueprintFormat.isAirBlock(curId);
      BlueprintPlanner.MatchStatus match =
          BlueprintPlanner.classifyBlock(curId, curProps, replaceable, step);
      if (!mayProceed(pos, match, step)) continue;
      if (secondSlab && match == BlueprintPlanner.MatchStatus.MISSING) {
        recordFailure(stepIdx, step, pos, "PLACE_CHANGED", "已确认的第一层半砖已被移除");
        continue;
      }
      if (match == BlueprintPlanner.MatchStatus.MATCHED) {
        alreadyMatched++;
        continue;
      }
      if (match == BlueprintPlanner.MatchStatus.STATE_MISMATCH) {
        stateMismatch++;
        if (stateMismatchSamples.size() < MAX_RECORDED_FAILURES) {
          stateMismatchSamples.add(sampleDiff(pos, step, curId, curProps));
        }
        continue;
      }
      if (match == BlueprintPlanner.MatchStatus.BLOCKED_EXISTING) {
        blockedExisting++;
        continue;
      }
      if (!canPlace(step)) {
        skippedUnsupported++;
        continue;
      }
      int needed = BlueprintPlanner.materialRemaining(step, match);
      if (!creative && BlueprintLibrary.playerBagItemCounts().getOrDefault(step.itemId(), 0) < needed) {
        skippedMissingItem++;
        missingCounts.merge(step.itemId(), needed, Integer::sum);
        continue;
      }

      launchChildPlace(stepIdx, step, isRetry);
      return;
    }

    if (cursor >= steps.size()
        && readySecondSlab < 0
        && deferredRetryQueue.isEmpty()
        && pendingScaffoldPlacements.isEmpty()
        && activePlace == null
        && activeMine == null) {
      scaffoldStack.addAll(pendingTempCleanups);
      pendingTempCleanups.clear();
      if (!keepScaffold && (!scaffoldStack.isEmpty()
          || (!dropCollectStarted && !removedDrops.items().isEmpty()))) {
        tearingDown = true;
        saveCheckpoint("teardown");
        tickTeardown(mc);
        return;
      }
      finishBuild();
    }
  }

  static boolean runtimeWriteAllowed(boolean initiallyAsk, boolean place, boolean remove) {
    if (!Agent.enabled || Agent.paused || LocalDialogue.editing || !Companion.inputFocusPermitted()) {
      return false;
    }
    var cfg = Store.config;
    if (cfg.fullGameControl || "FULL".equals(cfg.permission)) return true;
    if ("ASK".equals(cfg.permission)) return initiallyAsk;
    return "LIMITED".equals(cfg.permission) && (!place || cfg.allowPlace) && (!remove || cfg.allowMine);
  }

  private void finishBuild() {
    verifying = true;
    if (cleanupOnly) {
      finishedNormally = true;
      saveCheckpoint(cleanupReturnState);
      finish((scaffoldStack.isEmpty() && teardownFailed == 0 ? "成功：" : "部分完成：")
          + "蓝图临设清理，剩余 " + scaffoldStack.size() + " 格。"
          + buildSummaryJson(cleanupReturnState));
      return;
    }
    if (activeFinishing != null) {
      activeFinishing.tick();
      return;
    }
    if (!finishingStarted && (alignCreate || fillWater) && unresolvedWrites.isEmpty()
        && teardownFailed == 0 && scaffoldStack.isEmpty() && unverifiedTransforms.isEmpty()) {
      finishingStarted = true;
      activeFinishing = new BlueprintFinishingJob(steps, alignCreate, fillWater && fullRange,
          alignmentTrials, reply -> {
        if (finishedNormally || Actions.job != this) return;
        finishingReceipt = reply;
        confirmedFinishingUses = activeFinishing.confirmedUses();
        Set<BlockPos> pending = activeFinishing.unresolvedPositions();
        unresolvedWrites.entrySet().removeIf(e -> e.getValue().kind().equals("finishing")
            && !pending.contains(e.getKey()));
        activeFinishing = null;
        finalScanAfter = -1;
        saveCheckpoint("running");
      });
      activeFinishing.managed = true;
      activeFinishing.beforeDispatch(pos -> prepareWrite(pos, "finishing"));
      activeFinishing.onSettled(
          pos -> {
            PendingWrite pw = unresolvedWrites.get(pos);
            if (pw != null && "finishing".equals(pw.kind())) {
              unresolvedWrites.remove(pos);
              saveCheckpoint("running");
            }
          });
      return;
    }
    if (finalScanAfter < 0) finalScanAfter = ticks + 10;
    if (ticks < finalScanAfter) return;
    if (!verifyStructureBatch()) {
      Actions.status = "蓝图结构核验 · " + verificationCursor + "/" + steps.size();
      return;
    }
    finishedNormally = true;
    String endState = BlueprintPlanner.completionState(steps.size(), alreadyMatched + verifiedNew,
        fullRange, !unresolvedWrites.isEmpty() || !unverifiedTransforms.isEmpty() || teardownFailed > 0
            || (!keepScaffold && (!scaffoldStack.isEmpty() || !pendingTempCleanups.isEmpty())));
    saveCheckpoint(endState);
    var summary = buildSummaryJson(endState);
    String head = "complete".equals(endState) ? "成功" : "部分完成";
    String scaffInfo =
        scaffoldsPlaced > 0 || scaffoldsRemoved > 0 || scaffoldsCollected > 0
            ? "，脚手架 搭"
                + scaffoldsPlaced
                + "/拆"
                + scaffoldsRemoved
                + (scaffoldsCollected > 0 ? "/收" + scaffoldsCollected : "")
            : "";
    String prefix = !needScaffoldError.isBlank() && placed == 0 ? head + "：[NEED_SCAFFOLD] " : head + "：";
    finish(
        prefix
            + ("complete".equals(endState) ? "蓝图结构已核验 "
                : "range_complete".equals(endState) ? "选定范围已核验 " : "蓝图结构仍有未完成项 ")
            + fileName
            + "（新放 "
            + verifiedNew
            + "，已有 "
            + alreadyMatched
            + "，属性不符 "
            + stateMismatch
            + "，缺料跳过 "
            + skippedMissingItem
            + "，不支持/无支撑跳过 "
            + skippedUnsupported
            + "，被占 "
            + blockedExisting
            + "，未加载 "
            + unloaded
            + "，失败 "
            + failed
            + scaffInfo
            + "）。"
            + summary);
  }

  private boolean mayProceed(BlockPos position, BlueprintPlanner.MatchStatus status,
      BlueprintPlanner.BuildStep step) {
    PendingWrite pending = unresolvedWrites.get(position);
    if (pending == null) return true;
    if (mc().level == null || !mc().level.hasChunkAt(position)) return false;
    BlockState live = mc().level.getBlockState(position);
    boolean authoritative = (!pending.process().isBlank() && !PROCESS_ID.equals(pending.process()))
        || live.equals(PlayerEvidence.block(position));
    boolean firstBottom = status == BlueprintPlanner.MatchStatus.MERGE_SLAB
        && "bottom".equals(extractProperties(live).get("type"));
    boolean intermediate = "finishing".equals(pending.kind()) && alignCreate
        && status == BlueprintPlanner.MatchStatus.STATE_MISMATCH
        && BlueprintFinishPolicy.confirmedIntermediate(step.blockId(),
            BuiltInRegistries.BLOCK.getKey(live.getBlock()).toString(), step.targetState(),
            extractProperties(live), alignmentTrials.get(position), authoritative);
    if (!intermediate && !BlueprintPlanner.canSettleWrite(pending.kind(), status, firstBottom, authoritative)) {
      return false;
    }
    unresolvedWrites.remove(position);
    saveCheckpoint("running");
    return true;
  }

  private boolean prepareWrite(BlockPos position, String kind) {
    if (Actions.job != this || epoch != Agent.epoch || mc().level != world
        || !scope.equals(Store.scope()) || !worldDim.equals(Store.worldDimKey())) return false;
    PendingWrite existing = unresolvedWrites.get(position);
    if (existing != null && !("finishing".equals(kind) && kind.equals(existing.kind())
        && PROCESS_ID.equals(existing.process()))) return false;
    PendingWrite previous = unresolvedWrites.put(position,
        new PendingWrite(kind, PROCESS_ID, UUID.randomUUID().toString()));
    saveCheckpoint("running");
    if (Store.saveWorld()) return true;
    if (previous == null) unresolvedWrites.remove(position);
    else unresolvedWrites.put(position, previous);
    saveCheckpoint("running");
    return false;
  }

  private boolean verifyStructureBatch() {
    if (verificationCursor == 0) {
      alreadyMatched = verifiedNew = skippedUnsupported = stateMismatch = blockedExisting = unloaded = 0;
      stateMismatchSamples.clear();
      unloadedSamples.clear();
    }
    int end = Math.min(steps.size(), verificationCursor + 128);
    for (int i = verificationCursor; i < end; i++) {
      var step = steps.get(i);
      var status = inspect(step);
      BlockPos position = pos(step);
      boolean fluid = step.blockId().equals("minecraft:water") || step.blockId().equals("minecraft:lava");
      if (fluid) fluidTargets++;
      boolean settled = status != null && mayProceed(position, status, step);
      String difference = "";
      if (status == null) {
        unloaded++;
        difference = "unloaded";
        if (unloadedSamples.size() < 8) unloadedSamples.add(position.toShortString());
      } else if (status == BlueprintPlanner.MatchStatus.MATCHED) {
        if (fluid) matchedFluid++;
        if (confirmedSteps.get(i)) verifiedNew++;
        else alreadyMatched++;
        if (!settled) difference = "unresolved";
      } else if (status == BlueprintPlanner.MatchStatus.BLOCKED_EXISTING) {
        blockedExisting++;
        difference = "blocked_existing";
      } else if (!canPlace(step)) {
        skippedUnsupported++;
        difference = "unsupported";
      } else if (status == BlueprintPlanner.MatchStatus.STATE_MISMATCH
          || status == BlueprintPlanner.MatchStatus.MERGE_SLAB) {
        stateMismatch++;
        difference = status == BlueprintPlanner.MatchStatus.MERGE_SLAB ? "single_slab" : "state_mismatch";
        if (stateMismatchSamples.size() < MAX_RECORDED_FAILURES) {
          var current = mc().level.getBlockState(position);
          stateMismatchSamples.add(sampleDiff(position, step,
              BuiltInRegistries.BLOCK.getKey(current.getBlock()).toString(), extractProperties(current)));
        }
      } else {
        missingCells++;
        difference = "missing";
      }
      if (!difference.isEmpty()) {
        BlockState actual = status == null ? null : mc().level.getBlockState(position);
        JsonObject row = sampleDiff(position, step,
            actual == null ? "unloaded" : BuiltInRegistries.BLOCK.getKey(actual.getBlock()).toString(),
            actual == null ? Map.of() : extractProperties(actual));
        row.addProperty("kind", difference);
        row.addProperty("step_index", i);
        structureDifferences.add(row);
      }
    }
    verificationCursor = end;
    return end == steps.size();
  }

  private void tickNextScaffoldPlacement(Minecraft mc) {
    while (!pendingScaffoldPlacements.isEmpty()) {
      PendingScaffold ps = pendingScaffoldPlacements.removeFirst();
      BlockPos pos = new BlockPos(ps.wx(), ps.wy(), ps.wz());
      String key = BlueprintScaffoldPlanner.posKey(ps.wx(), ps.wy(), ps.wz());
      if (blueprintSolidKeys.contains(key) || !mc.level.hasChunkAt(pos)) {
        stopScaffoldPlan("[SCAFFOLD_SITE_CHANGED] 临设工位未加载或与永久目标重叠：" + pos.toShortString());
        return;
      }
      BlockState cur = mc.level.getBlockState(pos);
      if (!cur.isAir() || unresolvedWrites.containsKey(pos) || !scaffoldMaterialSafe(ps.blockId(), pos)) {
        stopScaffoldPlan("[SCAFFOLD_SITE_CHANGED] 临设工位占用、未决或材料不安全：" + pos.toShortString());
        return;
      }
      if (mc.gameMode == null || mc.gameMode.getPlayerMode() != GameType.CREATIVE) {
        int liveBag = BlueprintLibrary.playerBagItemCounts().getOrDefault(ps.blockId(), 0);
        int reservedBom = remainingBomCounts().getOrDefault(ps.blockId(), 0);
        if (liveBag - reservedBom < 1) {
          stopScaffoldPlan(
              "[NEED_SCAFFOLD] 背包材料 "
                  + ps.blockId()
                  + " 扣除剩余蓝图用量后已无富余，停止继续搭架（需留存主体物料）");
          return;
        }
      }
      PlaceJob job =
          new PlaceJob(
              ps.blockId(),
              pos,
              reply -> {
                boolean dispatched = activePlace != null && activePlace.wasDispatched();
                activePlace = null;
                if (finishedNormally || Actions.job != this) return;
                var live = mc.level != null && mc.level.hasChunkAt(pos) ? mc.level.getBlockState(pos) : null;
                if (dispatched && !Rules.actionFailed(reply) && live != null
                    && BuiltInRegistries.BLOCK.getKey(live.getBlock()).toString().equals(ps.blockId())) {
                  unresolvedWrites.remove(pos);
                  scaffoldsPlaced++;
                  ScaffoldEntry se =
                      new ScaffoldEntry(ps.wx(), ps.wy(), ps.wz(), ps.blockId(), ps.kind(),
                          extractProperties(live));
                  scaffoldKeys.add(key);
                  if (ps.isTempSupport() && !keepScaffold) {
                    pendingTempCleanups.addLast(se);
                    tempCleanupTargetStepIdx = ps.retryStepIdx();
                  } else {
                    scaffoldStack.add(se);
                  }
                  saveCheckpoint("running");
                  Store.saveWorld();
                  if (ps.retryStepIdx() >= 0) {
                    deferredRetryQueue.addFirst(ps.retryStepIdx());
                  }
                } else if (dispatched) {
                  stopScaffoldPlan("[SCAFFOLD_PLACE_UNCONFIRMED] 临设放置未确认：" + pos.toShortString());
                } else {
                  handleScaffoldPlaceFailure(ps);
                }
              });
      job.managed = true;
      job.beforeDispatch(() -> mc.level != null && mc.level.hasChunkAt(pos)
          && mc.level.getBlockState(pos).isAir() && scaffoldMaterialSafe(ps.blockId(), pos)
          && prepareWrite(pos, "scaffold"));
      activePlace = job;
      updateStatusLine();
      return;
    }
  }

  private void stopScaffoldPlan(String detail) {
    needScaffoldError = detail;
    pendingScaffoldPlacements.clear();
    saveCheckpoint("running");
  }

  private static boolean scaffoldMaterialSafe(String item, BlockPos pos) {
    if (BlueprintScaffoldPlanner.FORBIDDEN_SCAFFOLD_BLOCKS.contains(item)) return false;
    var key = ResourceLocation.tryParse(item);
    var level = mc().level;
    if (key == null || level == null || !(BuiltInRegistries.ITEM.get(key) instanceof BlockItem blockItem)) {
      return false;
    }
    if (item.equals("minecraft:scaffolding")) return true;
    var block = blockItem.getBlock();
    var state = block.defaultBlockState();
    return !(block instanceof FallingBlock) && !state.hasBlockEntity()
        && state.getFluidState().isEmpty() && state.isCollisionShapeFullBlock(level, pos);
  }

  private void handleScaffoldPlaceFailure(PendingScaffold failedCell) {
    int retryIdx = failedCell.retryStepIdx();
    boolean isTowerOrOverhang =
        "SCAFFOLD_TOWER".equals(failedCell.kind()) || "SCAFFOLD_OVERHANG".equals(failedCell.kind());
    if (!failedCell.isTempSupport()
        && isTowerOrOverhang
        && !failedCell.bandKey().isBlank()
        && requestedScaffoldMode == BlueprintScaffoldPlanner.Mode.AUTO
        && solidFallbackBands.add(failedCell.bandKey())) {
      List<PendingScaffold> kept = new ArrayList<>();
      while (!pendingScaffoldPlacements.isEmpty()) {
        PendingScaffold next = pendingScaffoldPlacements.removeFirst();
        if (failedCell.bandKey().equals(next.bandKey())) {
          if (next.retryStepIdx() >= 0) retryIdx = next.retryStepIdx();
        } else {
          kept.add(next);
        }
      }
      pendingScaffoldPlacements.addAll(kept);

      int colon = failedCell.bandKey().indexOf(':');
      int targetStandY = Integer.parseInt(failedCell.bandKey().substring(0, colon));
      String side = failedCell.bandKey().substring(colon + 1);
      int rise = Math.max(1, targetStandY - baseGroundY);
      var mat =
          BlueprintScaffoldPlanner.selectMaterial(
              BlueprintScaffoldPlanner.Mode.SOLID_RAMP,
              "",
              BlueprintLibrary.playerBagItemCounts(),
              remainingBomCounts(),
              rise,
              rise * 2 + 4);
      if (mat.error().isBlank() && !mat.blockId().isBlank()) {
        Set<String> occupied = new HashSet<>(blueprintSolidKeys);
        occupied.addAll(scaffoldKeys);
        int tx = retryIdx >= 0 && retryIdx < steps.size() ? steps.get(retryIdx).wx() : (bpMinX + bpMaxX) / 2;
        int tz = retryIdx >= 0 && retryIdx < steps.size() ? steps.get(retryIdx).wz() : (bpMinZ + bpMaxZ) / 2;
        List<BlueprintScaffoldPlanner.ScaffoldCell> plan =
            BlueprintScaffoldPlanner.planHollowPerimeterRamp(
                bpMinX, bpMaxX, bpMinZ, bpMaxZ, baseGroundY, targetStandY, side, tx, tz, occupied);
        if (!plan.isEmpty() && scaffoldPlanFits(plan, mat)) {
          // Insert backward into deque front so removeFirst() builds strictly bottom-to-top!
          for (int i = plan.size() - 1; i >= 0; i--) {
            var cell = plan.get(i);
            int link = (i == plan.size() - 1) ? retryIdx : -1;
            pendingScaffoldPlacements.addFirst(
                new PendingScaffold(
                    cell.wx(),
                    cell.wy(),
                    cell.wz(),
                    mat.blockId(),
                    cell.kind().name(),
                    false,
                    link,
                    failedCell.bandKey()));
          }
          return;
        }
      }
    }
    if (retryIdx >= 0) {
      deferredRetryQueue.addLast(retryIdx);
    }
  }

  private void tickTeardown(Minecraft mc) {
    if (unresolvedWrites.values().stream().anyMatch(w -> w.kind().equals("scaffold"))) {
      teardownFailed++;
      tearingDown = false;
      finishBuild();
      return;
    }
    while (!scaffoldStack.isEmpty()) {
      int lastIdx = scaffoldStack.size() - 1;
      ScaffoldEntry entry = scaffoldStack.get(lastIdx);
      String key = BlueprintScaffoldPlanner.posKey(entry.wx(), entry.wy(), entry.wz());
      BlockPos pos = new BlockPos(entry.wx(), entry.wy(), entry.wz());
      if (blueprintSolidKeys.contains(key)) {
        scaffoldStack.remove(lastIdx);
        scaffoldKeys.remove(key);
        continue;
      }
      if (!mc.level.hasChunkAt(pos)) {
        teardownFailed++;
        teardownClimbCleared = false;
        climbExit.reset();
        tearingDown = false;
        saveCheckpoint("teardown");
        finishBuild();
        return;
      }
      BlockState cur = mc.level.getBlockState(pos);
      String curId = BuiltInRegistries.BLOCK.getKey(cur.getBlock()).toString();
      if (cur.isAir()) {
        scaffoldStack.remove(lastIdx);
        scaffoldKeys.remove(key);
        continue;
      }
      if (!curId.equals(entry.blockId()) || !entry.placedState().equals(extractProperties(cur))) {
        teardownFailed++;
        tearingDown = false;
        finishBuild();
        return;
      }
      if ("minecraft:scaffolding".equals(entry.blockId())
          && !teardownClimbCleared
          && (mc.player.onClimbable() || isStandingOnScaffolding(mc))) {
        ScaffoldJob.ClimbExit.ExitState exit = climbExit.step(mc);
        if (exit == ScaffoldJob.ClimbExit.ExitState.MOVING) return;
        if (exit == ScaffoldJob.ClimbExit.ExitState.BLOCKED) {
          if (mc.player != null && !teardownStepOffTried) {
            teardownStepOffTried = true;
            BlockPos safeCell =
                ScaffoldJob.findSolidStepOffCell(
                    mc,
                    mc.player.blockPosition(),
                    baseGroundY,
                    p -> scaffoldKeys.contains(BlueprintScaffoldPlanner.posKey(p.getX(), p.getY(), p.getZ())));
            if (safeCell != null) {
              Navigator stepOffNav = new Navigator();
              if (stepOffNav.startLocal(safeCell)) {
                climbExit.reset();
                teardownApproachNav = stepOffNav;
                teardownApproachEntry = entry;
                teardownApproachIsStepOff = true;
                teardownApproachCallback = teardownMineCallback(entry, key);
                return;
              }
            }
          }
          teardownFailed++;
          teardownClimbCleared = false;
          climbExit.reset();
          tearingDown = false;
          saveCheckpoint("teardown");
          finishBuild();
          return;
        }
        teardownClimbCleared = true;
      }
      if (!"minecraft:scaffolding".equals(entry.blockId())
          && mc.player != null
          && !teardownStepOffTried
          && TeardownReachPlanner.needsSolidStepOff(
              mc.player.blockPosition().getX(),
              mc.player.blockPosition().getY(),
              mc.player.blockPosition().getZ(),
              pos.getX(),
              pos.getY(),
              pos.getZ())) {
        teardownStepOffTried = true;
        BlockPos safeCell =
            ScaffoldJob.findSolidStepOffCell(
                mc,
                pos,
                baseGroundY,
                p -> scaffoldKeys.contains(BlueprintScaffoldPlanner.posKey(p.getX(), p.getY(), p.getZ())));
        if (safeCell != null) {
          Navigator stepOffNav = new Navigator();
          if (stepOffNav.startLocal(safeCell)) {
            teardownApproachNav = stepOffNav;
            teardownApproachEntry = entry;
            teardownApproachIsStepOff = true;
            teardownApproachCallback = teardownMineCallback(entry, key);
            return;
          }
        }
      }
      PlayerControls.release();
      launchScaffoldMine(entry, teardownMineCallback(entry, key));
      return;
    }
    teardownClimbCleared = false;
    teardownStepOffTried = false;
    climbExit.reset();
    boolean collectMode =
        mc.gameMode != null
            && (mc.gameMode.getPlayerMode() == GameType.SURVIVAL
                || mc.gameMode.getPlayerMode() == GameType.ADVENTURE);
    if (!dropCollectStarted
        && TeardownReachPlanner.shouldCollectTeardownDrops(
            collectMode, scaffoldsRemoved, !removedDrops.items().isEmpty())) {
      dropCollectStarted = true;
      pendingDropCollectIds.addAll(removedDrops.items());
    }
    if (dropCollectStarted && launchNextScaffoldDropCollection(mc)) {
      return;
    }
    tearingDown = false;
    finishBuild();
  }

  private boolean launchNextScaffoldDropCollection(Minecraft mc) {
    if (mc.level == null || mc.player == null) {
      pendingDropCollectIds.clear();
      return false;
    }
    if (mc.player.containerMenu != mc.player.inventoryMenu || mc.screen != null) {
      pendingDropCollectIds.clear();
      return false;
    }
    BlockPos center =
        new BlockPos((bpMinX + bpMaxX) / 2, baseGroundY, (bpMinZ + bpMaxZ) / 2);
    int radius = Math.min(22, Math.max(10, Math.max(bpMaxX - bpMinX, bpMaxZ - bpMinZ) + 8));
    var area = new net.minecraft.world.phys.AABB(center).inflate(radius);
    while (!pendingDropCollectIds.isEmpty()) {
      String itemId = pendingDropCollectIds.removeFirst();
      var drops =
          mc.level.getEntitiesOfClass(
              net.minecraft.world.entity.item.ItemEntity.class,
              area,
              e -> e.isAlive() && removedDrops.contains(itemId, e));
      if (drops.isEmpty()) continue;
      try {
        CollectionJob job =
            new CollectionJob(
                    itemId,
                    Integer.MAX_VALUE,
                    radius,
                    center,
                    e -> removedDrops.contains(itemId, e),
                    true,
                    reply -> {
                      if (CollectionJob.lastReceipt != null && CollectionJob.lastReceipt.inventoryVerified()) {
                        scaffoldsCollected += Math.max(0, CollectionJob.lastReceipt.gained());
                      }
                      activeCollect = null;
                    })
                .maxTicks(400)
                .backgroundDuty(true);
        job.managed = true;
        activeCollect = job;
        updateStatusLine();
        return true;
      } catch (IllegalArgumentException e) {
        activeCollect = null;
      }
    }
    return false;
  }

  private Consumer<Boolean> teardownMineCallback(ScaffoldEntry entry, String key) {
    return ok -> {
      teardownClimbCleared = false;
      teardownStepOffTried = false;
      climbExit.reset();
      if (ok) {
        int idx = scaffoldStack.size() - 1;
        if (idx >= 0 && scaffoldStack.get(idx).equals(entry)) {
          scaffoldStack.remove(idx);
          scaffoldKeys.remove(key);
          scaffoldsRemoved++;
          saveCheckpoint(tearingDown ? "teardown" : "running");
        }
      } else {
        // Enforce strict LIFO: retain blocked stack top and pause teardown cleanly.
        teardownFailed++;
        tearingDown = false;
        saveCheckpoint("teardown");
        finishBuild();
      }
    };
  }

  private static boolean isStandingOnScaffolding(Minecraft mc) {
    if (mc.player == null || mc.level == null) return false;
    BlockPos feet = mc.player.blockPosition();
    return (mc.level.hasChunkAt(feet)
            && mc.level.getBlockState(feet).getBlock()
                instanceof net.minecraft.world.level.block.ScaffoldingBlock)
        || (mc.level.hasChunkAt(feet.below())
            && mc.level.getBlockState(feet.below()).getBlock()
                instanceof net.minecraft.world.level.block.ScaffoldingBlock);
  }

  private void launchScaffoldMine(ScaffoldEntry entry, Consumer<Boolean> onResult) {
    launchScaffoldMine(entry, true, onResult);
  }

  private void launchScaffoldMine(
      ScaffoldEntry entry, boolean allowApproach, Consumer<Boolean> onResult) {
    BlockPos pos = new BlockPos(entry.wx(), entry.wy(), entry.wz());
    var player = mc().player;
    var level = mc().level;
    boolean loaded = level != null && level.hasChunkAt(pos);
    if (!loaded || player == null || player.blockPosition().below().equals(pos)) {
      if (onResult != null) onResult.accept(false);
      return;
    }
    var state = level.getBlockState(pos);
    if (!sameScaffold(entry, state)) {
      if (onResult != null) onResult.accept(false);
      return;
    }
    double dist = player == null ? 0.0 : Math.sqrt(pos.distSqr(player.blockPosition()));
    TeardownReachPlanner.Decision decision = TeardownReachPlanner.plan(dist, loaded);
    if (decision.mode() == TeardownReachPlanner.PlanMode.TOO_FAR) {
      if (onResult != null) onResult.accept(false);
      return;
    }
    if (decision.mode() == TeardownReachPlanner.PlanMode.APPROACH_THEN_MINE) {
      if (!allowApproach) {
        if (onResult != null) onResult.accept(false);
        return;
      }
      Navigator nav =
          new Navigator().interactionDy(-6, 3).allowScaffoldingColumnMine(true).maxRadius(5);
      if (nav.startForInteraction(pos)) {
        teardownApproachNav = nav;
        teardownApproachEntry = entry;
        teardownApproachCallback = onResult;
        return;
      }
      if (onResult != null) onResult.accept(false);
      return;
    }
    try {
      Set<UUID> beforeDrops = ScaffoldJob.DropScope.nearby(mc(), pos, entry.blockId());
      MiningJob mine =
          new MiningJob(
                  entry.blockId(),
                  1,
                  decision.mineRadius(),
                  pos,
                  true,
                  5,
                  reply -> {
                    activeMine = null;
                    if (finishedNormally || Actions.job != this) return;
                    boolean removed = !Rules.actionFailed(reply)
                        && level.hasChunkAt(pos) && level.getBlockState(pos).isAir();
                    if (removed) removedDrops.observe(mc(), pos, entry.blockId(), beforeDrops);
                    if (onResult != null) onResult.accept(removed);
                  })
              .scaffoldTeardown(true);
      mine.managed = true;
      activeMine = mine;
      activeMineEntry = entry;
      activeMineCallback = onResult == null ? ignored -> {} : onResult;
    } catch (IllegalArgumentException e) {
      if (onResult != null) onResult.accept(false);
    }
  }

  private static boolean sameScaffold(ScaffoldEntry entry, BlockState state) {
    String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
    if (!entry.blockId().equals(id)) return false;
    var expected = new TreeMap<>(entry.placedState());
    var actual = extractProperties(state);
    if ("minecraft:scaffolding".equals(id)) {
      expected.remove("distance");
      expected.remove("bottom");
      actual.remove("distance");
      actual.remove("bottom");
    }
    return expected.equals(actual);
  }

  private void launchChildPlace(int stepIdx, BlueprintPlanner.BuildStep step, boolean isRetry) {
    launchChildPlace(stepIdx, step, isRetry, "");
  }

  private void launchChildPlace(int stepIdx, BlueprintPlanner.BuildStep step, boolean isRetry,
      String provisionalProperty) {
    activeStep = step;
    activeStepIndex = stepIdx;
    BlockPos pos = new BlockPos(step.wx(), step.wy(), step.wz());
    boolean doubleSlab = BlueprintPlanner.doubleSlab(step);
    boolean merge = doubleSlab && inspect(step) == BlueprintPlanner.MatchStatus.MERGE_SLAB;
    String writeKind = doubleSlab && !merge ? "first_slab" : "block";
    PlaceJob place =
        new PlaceJob(
            step.itemId(),
            pos,
            reply -> handleChildFinish(stepIdx, step, pos, isRetry, writeKind, reply));
    place.managed = true;
    place.beforeDispatch(() -> inspect(step) == (merge
        ? BlueprintPlanner.MatchStatus.MERGE_SLAB : BlueprintPlanner.MatchStatus.MISSING)
        && prepareWrite(pos, writeKind));
    if (merge) {
      place.mergeSlab();
    } else if (doubleSlab) {
      var firstHalf = new JsonObject();
      firstHalf.addProperty("type", "bottom");
      place.state(firstHalf);
    } else if (step.placementState() != null && step.placementState().size() > 0) {
      JsonObject initial = step.placementState().deepCopy();
      if (!provisionalProperty.isEmpty()) {
        initial.remove(provisionalProperty);
        place.allowHorizontalCorrection(provisionalProperty);
      }
      place.state(initial);
    }
    activePlace = place;
  }

  private void handleChildFinish(
      int stepIdx,
      BlueprintPlanner.BuildStep step,
      BlockPos pos,
      boolean isRetry,
      String writeKind,
      String reply) {
    boolean dispatched = activePlace != null && activePlace.wasDispatched();
    activePlace = null;
    activeStep = null;
    activeStepIndex = -1;
    if (finishedNormally || Actions.job != this) return;

    var live = inspect(step);
    if (dispatched && live == BlueprintPlanner.MatchStatus.MERGE_SLAB
        && "first_slab".equals(writeKind) && mayProceed(pos, live, step)) {
      readySecondSlab = stepIdx;
      saveCheckpoint("running");
      return;
    }
    if (tempCleanupTargetStepIdx == stepIdx) {
      tempCleanupTargetStepIdx = -1; // Triggers temp cleanup on next tick before continuing
    }

    if (dispatched && ((live == BlueprintPlanner.MatchStatus.MATCHED && mayProceed(pos, live, step))
        || (live == BlueprintPlanner.MatchStatus.STATE_MISMATCH && !Rules.actionFailed(reply)))) {
      unresolvedWrites.remove(pos);
      if (!Rules.actionFailed(reply)) {
        confirmedSteps.set(stepIdx);
        placed++;
      }
      saveCheckpoint("running");
      return;
    }
    if (dispatched) {
      // The action was sent. Only physical evidence can settle it, including after resumption.
      recordFailure(stepIdx, step, pos, "PLACE_UNCONFIRMED", reply);
      saveCheckpoint("running");
      return;
    }
    if (!Rules.actionFailed(reply)) {
      return;
    }

    if (reply.contains("缺少") || reply.contains("不足")) {
      skippedMissingItem++;
      missingCounts.merge(step.itemId(), 1, Integer::sum);
      return;
    }

    String code = ReasonCodes.describe(reply).get("reason_code").getAsString();
    String adjustable = BlueprintFinishPolicy.property(step.blockId(), step.targetState());
    if (alignCreate && code.equals("PLACEMENT_STATE_UNAVAILABLE") && !adjustable.isEmpty()
        && live == BlueprintPlanner.MatchStatus.MISSING
        && BlueprintLibrary.playerBagItemCounts().getOrDefault("create:wrench", 0) > 0
        && provisionalTried.add(stepIdx)) {
      launchChildPlace(stepIdx, step, isRetry, adjustable);
      return;
    }
    boolean needsAccess =
        Set.of(
                "NOT_REACHABLE",
                "UNREACHABLE",
                "NO_SUPPORT_FACE",
                "PLACEMENT_STATE_UNAVAILABLE",
                "NO_PLACE_SITE",
                "NO_VISIBLE_FACE")
            .contains(code);

    if (needsAccess && requestedScaffoldMode != BlueprintScaffoldPlanner.Mode.NONE) {
      if (tryPlanTempSupportOrScaffold(stepIdx, step, code)) {
        return;
      }
    }

    boolean transientFailure =
        Set.of(
                "NOT_REACHABLE",
                "UNREACHABLE",
                "PLACE_CHANGED",
                "NO_SUPPORT_FACE",
                "NO_PLACE_SITE")
            .contains(code);
    if (!isRetry && transientFailure && retriedSteps.add(stepIdx)) {
      deferredRetryQueue.addLast(stepIdx);
      return;
    }

    if (code.equals("TARGET_OCCUPIED")) {
      blockedExisting++;
    } else if (code.equals("NO_SUPPORT_FACE") || code.equals("PLACEMENT_STATE_UNAVAILABLE")) {
      skippedUnsupported++;
    } else {
      failed++;
    }
    recordFailure(stepIdx, step, pos, code, reply);
  }

  private boolean tryPlanTempSupportOrScaffold(
      int stepIdx, BlueprintPlanner.BuildStep step, String reasonCode) {
    var mc = mc();
    if (mc.level == null || mc.player == null) return false;
    Map<String, Integer> bag = BlueprintLibrary.playerBagItemCounts();
    Map<String, Integer> remBom = remainingBomCounts();

    // 1. Try single-block temporary side support first when missing horizontal/axis face
    boolean faceMissing =
        reasonCode.equals("NO_SUPPORT_FACE")
            || reasonCode.equals("PLACEMENT_STATE_UNAVAILABLE")
            || BlueprintPlanner.forbidsUpFace(step);
    if (faceMissing && tempTriedSteps.add(stepIdx)) {
      String solidReq =
          "minecraft:scaffolding".equals(requestedScaffoldBlock) ? "" : requestedScaffoldBlock;
      var solidMat =
          BlueprintScaffoldPlanner.selectMaterial(
              BlueprintScaffoldPlanner.Mode.PILLAR, solidReq, bag, remBom, 1, 1);
      if (solidMat.error().isBlank() && !solidMat.blockId().isBlank()) {
        BlueprintScaffoldPlanner.ScaffoldCell aux =
            BlueprintScaffoldPlanner.pickTempSupportPos(
                step,
                blueprintSolidKeys,
                c -> {
                  BlockPos p = new BlockPos(c[0], c[1], c[2]);
                  return mc.level.hasChunkAt(p) && mc.level.getBlockState(p).isAir()
                      && !unresolvedWrites.containsKey(p) && scaffoldMaterialSafe(solidMat.blockId(), p);
                },
                c -> Reach.placement(new BlockPos(c[0], c[1], c[2])) != null);
        if (aux != null) {
          pendingScaffoldPlacements.addLast(
              new PendingScaffold(
                  aux.wx(), aux.wy(), aux.wz(), solidMat.blockId(), aux.kind().name(), true, stepIdx, ""));
          return true;
        }
      }
    }

    // 2. Plan 3D elevation ramp or scaffolding tower for unreachable upper layers / facing sectors
    int targetStandY = step.wy() - 1;
    int groundY = Math.min(baseGroundY, mc.player.blockPosition().getY());
    if (targetStandY <= groundY) return false;

    String side = BlueprintPlanner.requiredStanceSide(step);
    if (side.isBlank()) side = nearestOuterSide(step);
    String bandKey = targetStandY + ":" + side;
    boolean bandAlreadyPlanned = elevationPlannedBands.contains(bandKey);
    int attempts = stepScaffoldAttempts.getOrDefault(stepIdx, 0);
    if (attempts >= 2) return false;
    stepScaffoldAttempts.put(stepIdx, attempts + 1);

    int rise = targetStandY - groundY;
    var mat =
        BlueprintScaffoldPlanner.selectMaterial(
            requestedScaffoldMode, requestedScaffoldBlock, bag, remBom, rise, rise * 2 + 4);
    if (!mat.error().isBlank() || mat.blockId().isBlank()) {
      needScaffoldError = mat.error();
      recordFailure(
          stepIdx, step, new BlockPos(step.wx(), step.wy(), step.wz()), "NEED_SCAFFOLD", mat.error());
      return false;
    }

    Set<String> occupied = new HashSet<>(blueprintSolidKeys);
    occupied.addAll(scaffoldKeys);

    List<BlueprintScaffoldPlanner.ScaffoldCell> plan = List.of();
    if (!bandAlreadyPlanned) {
      if (mat.resolvedMode() == BlueprintScaffoldPlanner.Mode.SCAFFOLDING) {
        int[] baseAndDir = scaffoldingAnchorForStep(side, step);
        plan =
            BlueprintScaffoldPlanner.planScaffoldingTower(
                baseAndDir[0],
                groundY,
                baseAndDir[1],
                targetStandY,
                baseAndDir[2],
                baseAndDir[3],
                baseAndDir[4],
                occupied);
      } else {
        plan =
            BlueprintScaffoldPlanner.planHollowPerimeterRamp(
                bpMinX,
                bpMaxX,
                bpMinZ,
                bpMaxZ,
                groundY,
                targetStandY,
                side,
                step.wx(),
                step.wz(),
                occupied);
      }
    }
    if (plan.isEmpty() || !planReachesStep(plan, step)) {
      var clusterTargets = new ArrayList<BlueprintScaffoldPlanner.Pos>();
      var requiredSides = new HashMap<BlueprintScaffoldPlanner.Pos, String>();
      var stepPos = new BlueprintScaffoldPlanner.Pos(step.wx(), step.wy(), step.wz());
      clusterTargets.add(stepPos);
      String stepReqSide = BlueprintPlanner.requiredStanceSide(step);
      if (!stepReqSide.isBlank()) requiredSides.put(stepPos, stepReqSide);
      for (int i = cursor; i < steps.size() && clusterTargets.size() < 48; i++) {
        var s = steps.get(i);
        if (Math.abs(s.wy() - step.wy()) <= 2 && Math.abs(s.wx() - step.wx()) <= 10 && Math.abs(s.wz() - step.wz()) <= 10) {
          var p = new BlueprintScaffoldPlanner.Pos(s.wx(), s.wy(), s.wz());
          if (!p.equals(stepPos)) {
            clusterTargets.add(p);
            String req = BlueprintPlanner.requiredStanceSide(s);
            if (!req.isBlank()) requiredSides.put(p, req);
          }
        }
      }
      var worldView =
          new BlueprintScaffoldPlanner.WorldView() {
            @Override
            public boolean isLoaded(int x, int y, int z) {
              return mc.level.hasChunkAt(new BlockPos(x, y, z));
            }

            @Override
            public boolean isFreeAir(int x, int y, int z) {
              BlockPos bp = new BlockPos(x, y, z);
              if (!mc.level.hasChunkAt(bp)) return false;
              if (blueprintSolidKeys.contains(BlueprintScaffoldPlanner.posKey(x, y, z))) return false;
              var st = mc.level.getBlockState(bp);
              return st.isAir();
            }

            @Override
            public boolean isWalkableStand(int x, int y, int z) {
              return hasSturdyTopFace(x, y - 1, z) && isFreeAir(x, y, z) && isFreeAir(x, y + 1, z);
            }

            @Override
            public boolean hasSturdyTopFace(int x, int y, int z) {
              BlockPos bp = new BlockPos(x, y, z);
              return mc.level.hasChunkAt(bp)
                  && mc.level.getBlockState(bp).isFaceSturdy(mc.level, bp, net.minecraft.core.Direction.UP);
            }
          };
      var clusterPlan =
          BlueprintScaffoldPlanner.planCluster(
              worldView,
              clusterTargets,
              new BlueprintScaffoldPlanner.Pos(mc.player.getBlockX(), groundY, mc.player.getBlockZ()),
              mat.resolvedMode(),
              4.2,
              occupied,
              stepPos,
              requiredSides);
      if (clusterPlan.validLifo()
          && !clusterPlan.buildOrder().isEmpty()
          && !clusterPlan.uncoveredTargets().contains(stepPos)) {
        plan = clusterPlan.buildOrder();
      } else if (!planReachesStep(plan, step)) {
        plan = List.of();
      }
    }
    if (plan.isEmpty() || !planReachesStep(plan, step)) return false;

    if (mat.resolvedMode() == BlueprintScaffoldPlanner.Mode.SCAFFOLDING) {
      var vanillaCheck =
          BlueprintScaffoldPlanner.validateVanillaScaffoldingLifo(
              plan,
              pos -> {
                BlockPos bp = new BlockPos(pos[0], pos[1], pos[2]);
                return mc.level.hasChunkAt(bp)
                    && mc.level.getBlockState(bp).isFaceSturdy(mc.level, bp, net.minecraft.core.Direction.UP);
              },
              occupied);
      if (!vanillaCheck.ok()) {
        needScaffoldError = vanillaCheck.reason();
        recordFailure(
            stepIdx,
            step,
            new BlockPos(step.wx(), step.wy(), step.wz()),
            "NEED_SCAFFOLD",
            vanillaCheck.reason());
        return false;
      }
    }

    if (!scaffoldPlanFits(plan, mat)) {
      recordFailure(
          stepIdx, step, pos(step), "NEED_SCAFFOLD", needScaffoldError);
      return false;
    }

    elevationPlannedBands.add(bandKey);
    for (int i = 0; i < plan.size(); i++) {
      var cell = plan.get(i);
      int linkRetry = (i == plan.size() - 1) ? stepIdx : -1;
      pendingScaffoldPlacements.addLast(
          new PendingScaffold(
              cell.wx(),
              cell.wy(),
              cell.wz(),
              mat.blockId(),
              cell.kind().name(),
              false,
              linkRetry,
              bandKey));
    }
    return true;
  }

  private boolean scaffoldPlanFits(
      List<BlueprintScaffoldPlanner.ScaffoldCell> plan, BlueprintScaffoldPlanner.MaterialChoice material) {
    var mc = mc();
    boolean creative = mc.gameMode != null && mc.gameMode.getPlayerMode() == GameType.CREATIVE;
    if (!creative && plan.size() > material.availableSurplus()) {
      needScaffoldError = "[NEED_SCAFFOLD] 施工方案需要 " + plan.size() + " 格 " + material.blockId()
          + "，扣除永久用料后仅有 " + material.availableSurplus() + " 格富余。";
      return false;
    }
    for (var cell : plan) {
      BlockPos target = new BlockPos(cell.wx(), cell.wy(), cell.wz());
      if (mc.level == null || !mc.level.hasChunkAt(target) || !mc.level.getBlockState(target).isAir()
          || unresolvedWrites.containsKey(target) || !scaffoldMaterialSafe(material.blockId(), target)) {
        needScaffoldError = "[SCAFFOLD_SITE_CHANGED] 临设格无法确认可用：" + target.toShortString();
        return false;
      }
    }
    return true;
  }

  private boolean planReachesStep(
      List<BlueprintScaffoldPlanner.ScaffoldCell> plan, BlueprintPlanner.BuildStep step) {
    String reqSide = BlueprintPlanner.requiredStanceSide(step);
    var targetPos = new BlueprintScaffoldPlanner.Pos(step.wx(), step.wy(), step.wz());
    var player = mc().player;
    if (player == null) return false;
    double eyeOffset = player.getEyeY() - player.getY();
    for (var c : plan) {
      double standY = c.wy() + 1.0;
      double eyeY = standY + eyeOffset;
      double dx = (step.wx() + 0.5) - (c.wx() + 0.5);
      double dy = (step.wy() + 0.5) - eyeY;
      double dz = (step.wz() + 0.5) - (c.wz() + 0.5);
      if (dx * dx + dy * dy + dz * dz <= 21.16
          && BlueprintScaffoldPlanner.stanceMatchesRequiredSide(c.wx(), c.wz(), targetPos, reqSide)) {
        return true;
      }
    }
    return false;
  }

  private String nearestOuterSide(BlueprintPlanner.BuildStep step) {
    int dn = Math.abs(step.wz() - bpMinZ);
    int ds = Math.abs(bpMaxZ - step.wz());
    int dw = Math.abs(step.wx() - bpMinX);
    int de = Math.abs(bpMaxX - step.wx());
    int best = Math.min(Math.min(dn, ds), Math.min(dw, de));
    if (best == dn) return "north";
    if (best == ds) return "south";
    if (best == dw) return "west";
    return "east";
  }

  private int[] scaffoldingAnchorForStep(String side, BlueprintPlanner.BuildStep step) {
    int clampedX = Math.max(bpMinX, Math.min(bpMaxX, step.wx()));
    int clampedZ = Math.max(bpMinZ, Math.min(bpMaxZ, step.wz()));
    return switch (side) {
      case "south" -> {
        int baseZ = bpMaxZ + 2;
        int over = Math.max(2, Math.min(5, baseZ - step.wz()));
        yield new int[] {clampedX, baseZ, 0, -1, over};
      }
      case "west" -> {
        int baseX = bpMinX - 2;
        int over = Math.max(2, Math.min(5, step.wx() - baseX));
        yield new int[] {baseX, clampedZ, 1, 0, over};
      }
      case "east" -> {
        int baseX = bpMaxX + 2;
        int over = Math.max(2, Math.min(5, baseX - step.wx()));
        yield new int[] {baseX, clampedZ, -1, 0, over};
      }
      default -> {
        int baseZ = bpMinZ - 2;
        int over = Math.max(2, Math.min(5, step.wz() - baseZ));
        yield new int[] {clampedX, baseZ, 0, 1, over};
      }
    };
  }

  private Map<String, Integer> remainingBomCounts() {
    Map<String, Integer> rem = new LinkedHashMap<>();
    for (var step : steps) {
      if (!canPlace(step)) continue;
      var status = inspect(step);
      int count = status == null ? BlueprintPlanner.itemCountForVoxel(step.blockId(), step.targetState())
          : BlueprintPlanner.materialRemaining(step, status);
      if (count > 0) rem.merge(step.itemId(), count, Integer::sum);
    }
    return rem;
  }

  private void recordFailure(
      int stepIdx, BlueprintPlanner.BuildStep step, BlockPos pos, String reasonCode, String reply) {
    if (failures.size() >= MAX_RECORDED_FAILURES) return;
    var mc = mc();
    String curId = "unloaded";
    Map<String, String> curProps = Map.of();
    if (mc.level != null && mc.level.hasChunkAt(pos)) {
      BlockState cur = mc.level.getBlockState(pos);
      curId = BuiltInRegistries.BLOCK.getKey(cur.getBlock()).toString();
      curProps = extractProperties(cur);
    }
    var item = new JsonObject();
    item.addProperty("step_index", stepIdx);
    item.addProperty("wx", step.wx());
    item.addProperty("wy", step.wy());
    item.addProperty("wz", step.wz());
    item.addProperty("expected_block", step.blockId());
    item.add("expected_state", Store.GSON.toJsonTree(step.targetState()));
    item.addProperty("actual_block", curId);
    item.add("actual_state", Store.GSON.toJsonTree(curProps));
    item.addProperty("reason_code", reasonCode);
    item.addProperty("detail", Rules.clean(reply, 240));
    failures.add(item);
  }

  private void updateStatusLine() {
    if (tearingDown) {
      Actions.status =
          activeCollect != null
              ? "蓝图回收掉落脚手架 · 已收 " + scaffoldsCollected + " 件"
              : "蓝图脚手架安全拆解 · 剩余 " + scaffoldStack.size() + " 格";
      return;
    }
    if (activePlace != null && (!pendingScaffoldPlacements.isEmpty() || activeStep == null)) {
      Actions.status = "蓝图搭高脚手架 · 已搭 " + scaffoldsPlaced + " 格";
      return;
    }
    Actions.status =
        "蓝图施工 "
            + fileName
            + " · "
            + cursor
            + "/"
            + steps.size()
            + "（新放 "
            + placed
            + " · 已有 "
            + alreadyMatched
            + "）";
  }

  private void saveCheckpoint(String state) {
    if (Store.data == null || !worldDim.equals(Store.worldDimKey())) return;
    if (cleanupOnly) state = cleanupReturnState;
    if (Store.data.blueprintCheckpoints == null)
      Store.data.blueprintCheckpoints = new LinkedHashMap<>();
    Store.data.blueprintCheckpoints.put(
        worldDim + "|" + CHECKPOINT_KEY, checkpointJson(state));
    Store.saveSoon();
  }

  private JsonObject buildSummaryJson(String state) {
    return statusView(checkpointJson(state));
  }

  private static JsonObject statusView(JsonObject checkpoint) {
    return statusView(checkpoint, 0, MAX_RECORDED_FAILURES);
  }

  private static JsonObject statusView(JsonObject checkpoint, int offset, int limit) {
    var out = new JsonObject();
    checkpoint.entrySet().forEach(entry -> {
      String key = entry.getKey();
      if ("confirmed_step_bits".equals(key) || "confirmed_cells".equals(key)
          || "alignment_trials".equals(key) || "final_differences".equals(key)) return;
      JsonElement value = entry.getValue();
      if (("scaffold_stack".equals(key) || "unresolved_writes".equals(key)) && value.isJsonArray()) {
        var preview = new JsonArray();
        var rows = value.getAsJsonArray();
        for (int i = 0; i < Math.min(MAX_RECORDED_FAILURES, rows.size()); i++) {
          JsonElement element = rows.get(i).deepCopy();
          if (element.isJsonObject()) element.getAsJsonObject().remove("process");
          preview.add(element);
        }
        out.add(key, preview);
        out.addProperty(key + "_total", rows.size());
      } else {
        out.add(key, value.deepCopy());
      }
    });
    var differences = checkpoint.get("final_differences");
    BlueprintPlanner.addDifferencePage(out, differences != null && differences.isJsonArray()
        ? differences.getAsJsonArray() : new JsonArray(), offset, limit);
    return out;
  }

  private JsonObject checkpointJson(String state) {
    var o = new JsonObject();
    o.addProperty("checkpoint_schema", 2);
    o.addProperty("verified_mutated", placed > 0 || confirmedFinishingUses > 0
        || scaffoldsPlaced > 0 || scaffoldsRemoved > 0);
    o.addProperty("confirmed_finishing_uses", confirmedFinishingUses);
    o.addProperty("scope", fullRange ? "full" : "selected_layers");
    o.addProperty("align_create", alignCreate);
    o.addProperty("fill_water", fillWater);
    if (!finishingReceipt.isBlank()) o.addProperty("finishing_receipt", finishingReceipt);
    o.addProperty("structure_verification", switch (state) {
      case "complete" -> "verified";
      case "range_complete" -> "verified_selected_layers";
      case "partial" -> "differences_remaining";
      default -> verificationCursor > 0 ? "scanning" : "not_verified";
    });
    if (finishedNormally && verificationCursor == steps.size()) {
      o.add("final_differences", structureDifferences);
    }
    o.addProperty("functional_verification", "not_tested");
    o.addProperty("production_verification", "not_tested");
    o.addProperty("power_verification", "unknown");
    o.add("unverified_transforms", Store.GSON.toJsonTree(unverifiedTransforms));
    var pending = new JsonArray();
    unresolvedWrites.forEach((pos, kind) -> {
      var row = positionJson(pos);
      row.addProperty("kind", kind.kind());
      row.addProperty("process", kind.process());
      row.addProperty("operation_id", kind.operationId());
      pending.add(row);
    });
    o.add("unresolved_writes", pending);
    var trials = new JsonArray();
    alignmentTrials.forEach((pos, values) -> {
      var entry = positionJson(pos);
      entry.add("tried", Store.GSON.toJsonTree(values));
      trials.add(entry);
    });
    o.add("alignment_trials", trials);
    o.addProperty("alignment_attempts", alignmentTrials.values().stream().mapToInt(List::size).sum());
    o.addProperty("confirmed_step_bits", Base64.getEncoder().encodeToString(confirmedSteps.toByteArray()));
    o.addProperty("confirmed_placements", confirmedSteps.cardinality());
    o.addProperty("state", state);
    o.addProperty("name", fileName);
    o.addProperty("file_name", fileName);
    o.addProperty("display_name", displayName);
    o.addProperty("world_dim", worldDim);
    o.addProperty("blueprint_sha256", blueprintSha256);
    o.addProperty("anchor_x", anchorX);
    o.addProperty("anchor_y", anchorY);
    o.addProperty("anchor_z", anchorZ);
    o.addProperty("rotation", rotation);
    o.addProperty("mirror", mirror);
    o.addProperty("y_min", yMin);
    o.addProperty("y_max", yMax);
    o.addProperty("scaffold_mode", requestedScaffoldMode.name().toLowerCase(Locale.ROOT));
    if (!requestedScaffoldBlock.isBlank()) o.addProperty("scaffold_block", requestedScaffoldBlock);
    o.addProperty("keep_scaffold", keepScaffold);
    o.addProperty("scaffolds_placed", scaffoldsPlaced);
    o.addProperty("scaffolds_removed", scaffoldsRemoved);
    o.addProperty("scaffolds_collected", scaffoldsCollected);
    o.addProperty("scaffolds_remaining", scaffoldStack.size() + pendingTempCleanups.size());
    o.addProperty("cursor", cursor);
    o.addProperty("total_steps", steps.size());
    o.addProperty("placed", placed);
    o.addProperty("verified_new", verifiedNew);
    o.addProperty("verified_cells", verificationCursor);
    o.addProperty("missing_cells", missingCells);
    o.addProperty("fluid_targets_verified", fluidTargets);
    o.addProperty("fluid_cells_matched", matchedFluid);
    o.addProperty("already_matched", alreadyMatched);
    o.addProperty("state_mismatch", stateMismatch);
    o.addProperty("skipped_missing_item", skippedMissingItem);
    o.addProperty("skipped_unsupported", skippedUnsupported);
    o.addProperty("blocked_existing", blockedExisting);
    o.addProperty("unloaded", unloaded);
    o.addProperty("failed", failed);
    if (!needScaffoldError.isBlank()) o.addProperty("need_scaffold_detail", needScaffoldError);
    if (!scaffoldStack.isEmpty() || !pendingTempCleanups.isEmpty()) {
      var scArr = new JsonArray();
      for (ScaffoldEntry se : scaffoldStack) scArr.add(se.toJson());
      for (ScaffoldEntry se : pendingTempCleanups) scArr.add(se.toJson());
      o.add("scaffold_stack", scArr);
    }
    if (!missingCounts.isEmpty()) {
      var miss = new JsonObject();
      for (var e : missingCounts.entrySet()) miss.addProperty(e.getKey(), e.getValue());
      o.add("missing_items", miss);
    }
    if (!failures.isEmpty()) {
      var arr = new JsonArray();
      failures.forEach(arr::add);
      o.add("failures", arr);
    }
    if (!stateMismatchSamples.isEmpty()) {
      var arr = new JsonArray();
      stateMismatchSamples.forEach(arr::add);
      o.add("state_mismatch_samples", arr);
    }
    if (!unloadedSamples.isEmpty()) {
      var arr = new JsonArray();
      unloadedSamples.forEach(arr::add);
      o.add("unloaded_samples", arr);
    }
    if (!cleanupOnly || beforeCleanup == null) return o;
    var preserved = new JsonObject();
    beforeCleanup.entrySet().forEach(e -> preserved.add(e.getKey(), e.getValue()));
    preserved.addProperty("state", cleanupReturnState);
    preserved.addProperty("cleanup_removed", scaffoldsRemoved);
    preserved.addProperty("verified_mutated", scaffoldsRemoved > 0);
    preserved.addProperty("cleanup_collected", scaffoldsCollected);
    preserved.addProperty("cleanup_remaining", scaffoldStack.size());
    preserved.addProperty("cleanup_failures", teardownFailed);
    preserved.add("unresolved_writes", o.get("unresolved_writes"));
    preserved.addProperty("scaffolds_remaining", scaffoldStack.size());
    if (!scaffoldStack.isEmpty()) preserved.add("scaffold_stack", o.get("scaffold_stack"));
    else preserved.remove("scaffold_stack");
    return preserved;
  }

  private static JsonObject positionJson(BlockPos pos) {
    var row = new JsonObject();
    row.addProperty("wx", pos.getX());
    row.addProperty("wy", pos.getY());
    row.addProperty("wz", pos.getZ());
    return row;
  }

  static JsonObject sampleDiff(
      BlockPos p, BlueprintPlanner.BuildStep step, String curId, Map<String, String> curProps) {
    var o = new JsonObject();
    o.addProperty("wx", p.getX());
    o.addProperty("wy", p.getY());
    o.addProperty("wz", p.getZ());
    o.addProperty("expected_block", step.blockId());
    o.add("expected_state", Store.GSON.toJsonTree(step.targetState()));
    o.addProperty("actual_block", curId);
    o.add("actual_state", Store.GSON.toJsonTree(curProps));
    return o;
  }

  @SuppressWarnings("unchecked")
  static Map<String, String> extractProperties(BlockState state) {
    Map<String, String> out = new LinkedHashMap<>();
    if (state == null) return out;
    for (var entry : state.getValues().entrySet()) {
      putProp(out, (net.minecraft.world.level.block.state.properties.Property) entry.getKey(), entry.getValue());
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static <T extends Comparable<T>> void putProp(
      Map<String, String> out,
      net.minecraft.world.level.block.state.properties.Property<T> prop,
      Comparable<?> val) {
    out.put(prop.getName(), prop.getName((T) val));
  }

  private static boolean isItemPlaceable(String itemId) {
    if (itemId == null || itemId.isBlank()) return false;
    ResourceLocation rl = ResourceLocation.tryParse(itemId);
    if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) return false;
    return BuiltInRegistries.ITEM.get(rl) instanceof BlockItem;
  }

  private void stopChild() {
    RollbackJob.recordingSuppressed = false;
    if (teardownApproachNav != null) {
      teardownApproachNav.stop();
      teardownApproachNav = null;
    }
    teardownApproachEntry = null;
    teardownApproachCallback = null;
    teardownApproachIsStepOff = false;
    teardownStepOffTried = false;
    if (activePlace != null) {
      activePlace.stop();
      activePlace = null;
    }
    if (activeFinishing != null) {
      activeFinishing.stop();
      activeFinishing = null;
    }
    if (activeMine != null) {
      activeMine.stop();
      activeMine = null;
    }
    if (activeCollect != null) {
      activeCollect.stop();
      activeCollect = null;
    }
    pendingDropCollectIds.clear();
    activeStep = null;
    activeStepIndex = -1;
    PlayerControls.release();
  }

  @Override
  void stop() {
    stopChild();
    if (!finishedNormally) {
      saveCheckpoint(tearingDown ? "teardown" : "paused");
    }
    super.stop();
  }

  @Override
  String interrupted() {
    saveCheckpoint(tearingDown ? "teardown" : "paused");
    return "蓝图施工已暂停；已新放置 " + placed + " 格，脚手架残留 " + scaffoldStack.size() + " 格，断点已保存。";
  }
}
