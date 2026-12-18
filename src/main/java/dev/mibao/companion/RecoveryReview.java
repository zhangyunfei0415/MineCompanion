package dev.mibao.companion;

import com.google.gson.*;
import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Validates a local player's review against the exact loaded-world checkpoint they opened. */
final class RecoveryReview {
  record Review(String scope, String key, String operation, String revision) {}

  record Item(
      Review review,
      String shortId,
      String kind,
      String kindLabel,
      String targetSummary,
      String contextSummary,
      String updatedAt,
      JsonObject record) {}

  record Anomaly(String key, String operation, String reason, String updatedAt, JsonObject record) {}

  record Snapshot(
      String scope,
      List<Item> actionable,
      List<Anomaly> anomalies,
      int totalCheckpoints,
      int reviewedCount) {}

  record BusyState(
      boolean blocked,
      boolean hasActiveWriter,
      List<String> blockers,
      List<String> pausedTasks,
      String summary) {}

  enum CommitCode {
    CONFIRMED,
    WORLD_CHANGED,
    STALE_REVISION,
    ALREADY_REVIEWED,
    CONTROL_LOCKED,
    SAVE_FAILED,
    BUSY_BLOCKED
  }

  record CommitResult(
      CommitCode code,
      String shortId,
      int beforeCount,
      int afterCount,
      String message,
      String diagnostic) {}

  static boolean reviewable(String key, JsonObject data) {
    if (key == null || data == null) return false;
    int separator = key.indexOf('|');
    if (separator < 0 || !bool(data, "uncertain")) return false;
    if (TransferAttribution.isDynamicAuditOnly(data)) return false;
    String kind = key.substring(separator + 1);
    if (!(kind.startsWith(AeOrderGuard.KEY)
        || kind.startsWith("material_transfer:")
        || kind.equals("blueprint_prepare"))) return false;
    String operation = field(data, "operation");
    try {
      return UUID.fromString(operation).toString().equals(operation);
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  static List<Item> auditOnly(String scope, Map<String, JsonObject> checkpoints) {
    String cleanScope = scope == null ? "disconnected" : scope;
    if (checkpoints == null || checkpoints.isEmpty() || "disconnected".equals(cleanScope)) {
      return List.of();
    }
    var list = new ArrayList<Item>();
    for (var entry : checkpoints.entrySet()) {
      String key = entry.getKey();
      JsonObject rec = entry.getValue();
      if (key == null || rec == null || !TransferAttribution.isDynamicAuditOnly(rec)) continue;
      String op = field(rec, "operation");
      list.add(
          new Item(
              new Review(cleanScope, key, op, field(rec, "updated")),
              shortOperation(op),
              "dynamic_audit",
              "动态库存仅审计",
              summarizeTarget(rec),
              summarizeContext(rec),
              field(rec, "updated"),
              rec.deepCopy()));
    }
    list.sort(Comparator.comparing(Item::updatedAt).reversed());
    return List.copyOf(list);
  }

  static Review select(String scope, String key, JsonObject data) {
    return reviewable(key, data)
        ? new Review(scope, key, field(data, "operation"), field(data, "updated"))
        : null;
  }

  static Snapshot inspect(String scope, Map<String, JsonObject> checkpoints) {
    String cleanScope = scope == null ? "disconnected" : scope;
    if (checkpoints == null || checkpoints.isEmpty() || "disconnected".equals(cleanScope)) {
      return new Snapshot(cleanScope, List.of(), List.of(), checkpoints == null ? 0 : checkpoints.size(), 0);
    }
    var actionable = new ArrayList<Item>();
    var anomalies = new ArrayList<Anomaly>();
    int reviewedCount = 0;
    var seenReviewed = new HashSet<String>();
    for (var entry : checkpoints.entrySet()) {
      String key = entry.getKey();
      JsonObject rec = entry.getValue();
      if (key == null || rec == null) continue;
      if ("player_reviewed".equals(field(rec, "phase"))
          || "auto_reconciled".equals(field(rec, "phase"))) {
        String op = field(rec, "operation");
        if (op.isBlank() || seenReviewed.add(op)) reviewedCount++;
        continue;
      }
      if (bool(rec, "auto_isolated")) {
        String reason = field(rec, "isolation_reason");
        anomalies.add(
            new Anomaly(
                key,
                field(rec, "operation"),
                reason.isBlank() ? "证据不足，自动隔离同一风险，未解除原有硬锁" : reason,
                field(rec, "updated"),
                rec.deepCopy()));
      }
      Review review = select(cleanScope, key, rec);
      if (review != null) {
        String op = review.operation();
        String shortId = shortOperation(op);
        String kind = classifyKind(key);
        actionable.add(
            new Item(
                review,
                shortId,
                kind,
                kindLabel(kind),
                summarizeTarget(rec),
                summarizeContext(rec),
                field(rec, "updated"),
                rec.deepCopy()));
      } else if (!bool(rec, "auto_isolated")
          && bool(rec, "uncertain")
          && !TransferAttribution.isDynamicAuditOnly(rec)) {
        String reason = anomalyReason(key, rec);
        anomalies.add(
            new Anomaly(
                key,
                field(rec, "operation"),
                reason,
                field(rec, "updated"),
                rec.deepCopy()));
      }
    }
    actionable.sort(
        Comparator.comparing(Item::updatedAt).reversed().thenComparing(a -> a.review().key()));
    return new Snapshot(
        cleanScope, List.copyOf(actionable), List.copyOf(anomalies), checkpoints.size(), reviewedCount);
  }

  static BusyState classifyBusy(
      boolean sameWorld,
      boolean hasJob,
      String jobStatus,
      boolean agentBusy,
      boolean production,
      boolean routine,
      boolean session,
      boolean transport,
      boolean restock,
      boolean resource,
      boolean pendingTool,
      boolean harnessBusy) {
    return classifyBusy(
        sameWorld,
        false,
        hasJob,
        jobStatus,
        agentBusy,
        production,
        routine,
        session,
        transport,
        restock,
        resource,
        pendingTool,
        harnessBusy);
  }

  static BusyState classifyBusy(
      boolean sameWorld,
      boolean paused,
      boolean hasJob,
      String jobStatus,
      boolean agentBusy,
      boolean production,
      boolean routine,
      boolean session,
      boolean transport,
      boolean restock,
      boolean resource,
      boolean pendingTool,
      boolean harnessBusy) {
    var blockers = new ArrayList<String>();
    var pausedTasks = new ArrayList<String>();
    boolean activeWriter = false;
    if (!sameWorld) {
      blockers.add("当前世界已切换");
    }
    if (hasJob) {
      activeWriter = true;
      blockers.add(jobStatus == null || jobStatus.isBlank() ? "前台作业执行中" : "前台作业（" + jobStatus + "）");
    }
    if (agentBusy) blockers.add("模型请求进行中");
    if (production) {
      if (paused) pausedTasks.add("生产任务已暂停");
      else {
        activeWriter = true;
        blockers.add("生产任务运行中");
      }
    }
    if (transport) {
      if (paused) pausedTasks.add("物流搬运任务已暂停");
      else {
        activeWriter = true;
        blockers.add("物流搬运任务运行中");
      }
    }
    if (restock) {
      if (paused) pausedTasks.add("补货任务已暂停");
      else {
        activeWriter = true;
        blockers.add("补货任务运行中");
      }
    }
    if (resource) {
      if (paused) pausedTasks.add("采集任务已暂停");
      else {
        activeWriter = true;
        blockers.add("采集任务运行中");
      }
    }
    if (routine) {
      if (paused) pausedTasks.add("托管例程已暂停");
      else blockers.add("托管例程进行中");
    }
    if (session) {
      if (paused) pausedTasks.add("工作会话已挂起");
      else blockers.add("工作会话挂起/进行中");
    }
    if (pendingTool) blockers.add("存在待人工审批工具操作");
    if (harnessBusy) {
      activeWriter = true;
      blockers.add("Harness 在途请求未结案");
    }
    String summary;
    if (!blockers.isEmpty()) {
      summary = String.join(" · ", blockers);
    } else if (!pausedTasks.isEmpty()) {
      summary = "已安全暂停挂起任务（" + String.join("、", pausedTasks) + "），无活跃写入，可直接核实原单";
    } else {
      summary = "";
    }
    return new BusyState(
        !blockers.isEmpty(), activeWriter, List.copyOf(blockers), List.copyOf(pausedTasks), summary);
  }

  static CommitResult commit(
      Review selected,
      String currentScope,
      Map<String, JsonObject> checkpoints,
      BusyState busy,
      BooleanSupplier claimControl,
      BooleanSupplier saveWorld,
      Instant at) {
    String shortId = selected == null ? "" : shortOperation(selected.operation());
    String scope = currentScope == null ? "disconnected" : currentScope;
    if (selected == null || "disconnected".equals(scope) || !selected.scope().equals(scope)) {
      return new CommitResult(
          CommitCode.WORLD_CHANGED,
          shortId,
          0,
          0,
          "当前世界已变化，请返回面板重新进入「待核实订单与物料」。",
          "code=WORLD_CHANGED op=" + shortId);
    }
    if (busy != null && busy.blocked()) {
      String detail = busy.summary().isBlank() ? "当前存在在途作业或挂起会话" : busy.summary();
      return new CommitResult(
          CommitCode.BUSY_BLOCKED,
          shortId,
          inspect(scope, checkpoints).actionable().size(),
          inspect(scope, checkpoints).actionable().size(),
          "暂不能解除：" + detail + "。请先安全暂停并等待在途完成后重试。",
          "code=BUSY_BLOCKED op=" + shortId + " active_writer=" + busy.hasActiveWriter());
    }
    int beforeCount = inspect(scope, checkpoints).actionable().size();
    JsonObject current = checkpoints == null ? null : checkpoints.get(selected.key());
    if (current != null && "player_reviewed".equals(field(current, "phase")) && !bool(current, "uncertain")) {
      return new CommitResult(
          CommitCode.ALREADY_REVIEWED,
          shortId,
          beforeCount,
          beforeCount,
          "原记录 " + shortId + " 已核实结案，无需重复操作。",
          "code=ALREADY_REVIEWED op=" + shortId);
    }
    JsonObject verified = verified(selected, scope, current, at);
    if (verified == null) {
      return new CommitResult(
          CommitCode.STALE_REVISION,
          shortId,
          beforeCount,
          beforeCount,
          "原记录已变化或版本不一致，请刷新列表后重新核对。",
          "code=STALE_REVISION op=" + shortId);
    }
    if (!claimControl.getAsBoolean()) {
      return new CommitResult(
          CommitCode.CONTROL_LOCKED,
          shortId,
          beforeCount,
          beforeCount,
          "另一游戏窗口持有本实例写入控制锁，原记录仍待核实。",
          "code=CONTROL_LOCKED op=" + shortId);
    }
    int pipe = selected.key().indexOf('|');
    String archive = selected.key().substring(0, pipe) + "|player_reviewed:" + selected.operation();
    boolean archiveExisted = checkpoints.containsKey(archive);
    JsonObject previousArchive =
        archiveExisted && checkpoints.get(archive) != null ? checkpoints.get(archive).deepCopy() : null;
    JsonObject currentCopy = current.deepCopy();

    checkpoints.put(selected.key(), verified);
    checkpoints.put(archive, verified.deepCopy());
    if (!saveWorld.getAsBoolean()) {
      checkpoints.put(selected.key(), currentCopy);
      if (!archiveExisted) checkpoints.remove(archive);
      else checkpoints.put(archive, previousArchive);
      int afterFailCount = inspect(scope, checkpoints).actionable().size();
      return new CommitResult(
          CommitCode.SAVE_FAILED,
          shortId,
          beforeCount,
          afterFailCount,
          "世界记录未能写入磁盘，已完整回滚内存修改；原单 " + shortId + " 仍待核实。",
          "code=SAVE_FAILED op=" + shortId + " rolled_back=true before=" + beforeCount);
    }
    JsonObject persisted = checkpoints.get(selected.key());
    if (persisted == null
        || bool(persisted, "uncertain")
        || !"player_reviewed".equals(field(persisted, "phase"))) {
      return new CommitResult(
          CommitCode.SAVE_FAILED,
          shortId,
          beforeCount,
          inspect(scope, checkpoints).actionable().size(),
          "保存校验未确认已解除状态，请刷新核实。",
          "code=VERIFY_MISMATCH op=" + shortId);
    }
    int afterCount = inspect(scope, checkpoints).actionable().size();
    return new CommitResult(
        CommitCode.CONFIRMED,
        shortId,
        beforeCount,
        afterCount,
        "已解除 " + shortId + "（待核实 " + beforeCount + " -> " + afterCount + "）· 已解除，未重发，未计产量",
        "code=CONFIRMED op=" + shortId + " before=" + beforeCount + " after=" + afterCount);
  }

  static JsonObject verified(Review review, String scope, JsonObject current, Instant at) {
    if (review == null || "disconnected".equals(scope) || !review.scope().equals(scope)
        || !reviewable(review.key(), current)
        || !review.operation().equals(field(current, "operation"))
        || !review.revision().equals(field(current, "updated"))) return null;
    var outcome = current.deepCopy();
    outcome.addProperty("phase", "player_reviewed");
    outcome.addProperty("uncertain", false);
    outcome.addProperty("resolution", "verified_by_local_player");
    outcome.addProperty("reviewed_at", at.toString());
    outcome.addProperty("resume", "reobserve_before_new_operation");
    return outcome;
  }

  static void normalizeCheckpoints(Map<String, JsonObject> checkpoints) {
    if (checkpoints == null) return;
    checkpoints.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
    if (checkpoints.size() <= 120) return;
    var it = checkpoints.entrySet().iterator();
    while (checkpoints.size() > 120 && it.hasNext()) {
      if (!bool(it.next().getValue(), "uncertain")) it.remove();
    }
    if (checkpoints.size() <= 120) return;
    var auditIt = checkpoints.entrySet().iterator();
    while (checkpoints.size() > 120 && auditIt.hasNext()) {
      if (TransferAttribution.isDynamicAuditOnly(auditIt.next().getValue())) auditIt.remove();
    }
  }

  static String humanSummary(Snapshot snap) {
    if (snap == null) return "暂无待核实订单或物料记录。";
    if (snap.actionable().isEmpty() && snap.anomalies().isEmpty()) {
      return "当前世界暂无待核实订单或物料阻塞（历史已核实 " + snap.reviewedCount()
          + " 笔）；常规核验无需打开 F8 逐条点击。";
    }
    var out = new StringBuilder();
    out.append("待处理订单与物料：").append(snap.actionable().size()).append(" 项");
    if (!snap.anomalies().isEmpty()) {
      out.append(" · 自动隔离/异常检查点：").append(snap.anomalies().size()).append(" 项");
    }
    out.append("\n常规核验由后台自动处理，无需逐条点击 F8；未证实的同一风险保持隔离，不会拖住无关任务。");
    for (int i = 0; i < Math.min(5, snap.actionable().size()); i++) {
      var item = snap.actionable().get(i);
      out.append("\n- [")
          .append(item.kindLabel())
          .append("] ")
          .append(item.targetSummary())
          .append(" · ")
          .append(item.shortId());
    }
    for (int i = 0; i < Math.min(3, snap.anomalies().size()); i++) {
      var a = snap.anomalies().get(i);
      out.append("\n! [已隔离] ").append(a.key()).append("（").append(a.reason()).append("）");
    }
    return out.toString();
  }

  /** Outcome summary shared by status APIs and mirrored by the recovery screen. */
  static JsonObject summaryJson(String scope, Map<String, JsonObject> checkpoints) {
    var snapshot = inspect(scope, checkpoints);
    var out = new JsonObject();
    out.addProperty("total_checkpoints", snapshot.totalCheckpoints());
    out.addProperty("actionable", snapshot.actionable().size());
    out.addProperty("anomalies", snapshot.anomalies().size());
    out.addProperty("reviewed", snapshot.reviewedCount());
    out.addProperty("needs_player_review", !snapshot.actionable().isEmpty());
    int auto = 0;
    int isolated = 0;
    if (checkpoints != null) {
      for (var rec : checkpoints.values()) {
        if (rec == null) continue;
        if (bool(rec, "auto_isolated") && bool(rec, "uncertain")) isolated++;
        if ("auto_reconciled".equals(field(rec, "phase"))) auto++;
      }
    }
    out.addProperty("auto_reconciled", auto);
    out.addProperty("auto_isolated", isolated);
    out.addProperty("required_f8_clicks", snapshot.actionable().size());
    return out;
  }

  /**
   * Resolves only checkpoints carrying explicit settlement evidence and isolates the remaining
   * ambiguous records without clearing their hard locks. Saves at most once and rolls back the
   * in-memory map when persistence fails.
   */
  static int autoReconcile(
      Map<String, JsonObject> checkpoints, BooleanSupplier saveWorld, Instant at) {
    return autoReconcile(checkpoints, saveWorld, at, ignored -> 0);
  }

  static int autoReconcile(Map<String, JsonObject> checkpoints, BooleanSupplier saveWorld,
      Instant at, java.util.function.ToIntFunction<JsonObject> liveProof) {
    if (checkpoints == null || checkpoints.isEmpty()) return 0;
    var changed = new LinkedHashMap<String, JsonObject>();
    int autoResolved = 0;
    // Upgrade legacy fingerprint-keyed transfer records to their operation-keyed identity before
    // classification. Existing operation-keyed records are never overwritten; rollback restores
    // both the removed legacy key and any replacement target.
    for (var entry : List.copyOf(checkpoints.entrySet())) {
      String oldKey = entry.getKey();
      JsonObject rec = entry.getValue();
      if (oldKey == null || rec == null) continue;
      int pipe = oldKey.indexOf('|');
      if (pipe < 0) continue;
      String kind = oldKey.substring(pipe + 1);
      if (!kind.startsWith("material_transfer:")) continue;
      String operation = field(rec, "operation");
      if (!isUuid(operation)) continue;
      String targetKey =
          oldKey.substring(0, pipe) + "|material_transfer:" + operation;
      if (targetKey.equals(oldKey) || checkpoints.containsKey(targetKey)) continue;
      if (!changed.containsKey(oldKey)) changed.put(oldKey, rec.deepCopy());
      if (!changed.containsKey(targetKey)) changed.put(targetKey, null);
      JsonObject migrated = rec.deepCopy();
      migrated.addProperty("migrated_from_legacy_key", oldKey);
      migrated.addProperty("migrated_at", at.toString());
      migrated.addProperty("updated", at.toString());
      checkpoints.remove(oldKey);
      checkpoints.put(targetKey, migrated);
    }
    for (var entry : List.copyOf(checkpoints.entrySet())) {
      String key = entry.getKey();
      JsonObject rec = entry.getValue();
      if (key == null || rec == null) continue;
      String phase = field(rec, "phase");
      if ("player_reviewed".equals(phase) || "auto_reconciled".equals(phase)) continue;
      boolean provable = autoProvable(rec);
      int observed = 0;
      int stepCount = (int) longField(rec, "step_count", 0);
      if (!provable && ("transfer_started".equals(phase) || "transfer_partial".equals(phase))
          && reviewable(key, rec)
          && key.equals(field(rec,"dimension") + "|material_transfer:" + field(rec,"operation"))) {
        try {
          observed = liveProof.applyAsInt(rec);
          provable = observed > 0 && observed == stepCount;
        } catch (RuntimeException unavailable) {
          // Missing optional adapter or invalid old record. Its lock stays local and intact.
        }
      }
      boolean partialProof = !provable && observed > 0 && observed < stepCount
          && observed > (int) longField(rec, "verified_step", 0);
      if (!provable && !partialProof && bool(rec, "auto_isolated")) continue;
      boolean reviewable = reviewable(key, rec) || TransferAttribution.isDynamicAuditOnly(rec);
      boolean knownKind = knownReviewKind(key);
      if (!provable && !partialProof && !((reviewable || knownKind) && bool(rec, "uncertain"))) continue;
      if (!changed.containsKey(key)) changed.put(key, rec.deepCopy());
      if (provable) {
        autoResolved++;
        JsonObject resolved = rec.deepCopy();
        resolved.remove("auto_isolated");
        resolved.remove("isolation_reason");
        if (observed > 0) {
          resolved.addProperty("verified_step", observed);
          resolved.addProperty("action_lock_released", true);
          resolved.addProperty("source_attribution", "VERIFIED_EXACT");
          resolved.addProperty("original_write_replay_allowed", false);
        }
        resolved.addProperty("auto_resolved_from_phase", phase);
        resolved.addProperty("phase", "auto_reconciled");
        resolved.addProperty("uncertain", false);
        resolved.addProperty("resolution", "auto_evidence");
        resolved.addProperty("reviewed_by", "automation");
        resolved.addProperty("needs_player_review", false);
        resolved.addProperty("resume", "reobserve_before_new_operation");
        resolved.addProperty("reviewed_at", at.toString());
        resolved.addProperty("updated", at.toString());
        checkpoints.put(key, resolved);
      } else if (partialProof) {
        JsonObject partial = rec.deepCopy();
        partial.addProperty("phase", "transfer_partial");
        partial.addProperty("verified_step", observed);
        partial.addProperty("partial_verified", true);
        partial.addProperty("source_attribution", "VERIFIED_PARTIAL");
        partial.addProperty("action_lock_released", false);
        partial.addProperty("original_write_replay_allowed", false);
        partial.addProperty("auto_isolated", true);
        partial.addProperty("needs_player_review", true);
        partial.addProperty("isolation_reason", "部分转移已双侧核实，剩余未证实数量仍待核对");
        partial.addProperty("isolated_at", at.toString());
        partial.addProperty("resume", "reobserve_before_new_operation");
        partial.addProperty("updated", at.toString());
        checkpoints.put(key, partial);
      } else {
        JsonObject isolated = rec.deepCopy();
        isolated.addProperty("auto_isolated", true);
        isolated.addProperty("needs_player_review", reviewable(key, rec) || TransferAttribution.isHardLock(rec));
        isolated.addProperty("isolation_reason", "证据不足，仅隔离同一目标风险；原硬锁保留，等待新证据");
        isolated.addProperty("isolated_at", at.toString());
        isolated.addProperty("resume", "reobserve_before_new_operation");
        isolated.addProperty("updated", at.toString());
        checkpoints.put(key, isolated);
      }
    }
    if (changed.isEmpty()) return 0;
    if (saveWorld.getAsBoolean()) return autoResolved;
    for (var entry : changed.entrySet()) {
      if (entry.getValue() == null) checkpoints.remove(entry.getKey());
      else checkpoints.put(entry.getKey(), entry.getValue());
    }
    return 0;
  }

  private static boolean isUuid(String value) {
    if (value == null || value.isEmpty() || value.length() > 64) return false;
    try {
      return UUID.fromString(value).toString().equals(value);
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  private static boolean knownReviewKind(String key) {
    if (key == null) return false;
    int separator = key.indexOf('|');
    if (separator < 0) return false;
    String kind = key.substring(separator + 1);
    return kind.startsWith(AeOrderGuard.KEY)
        || kind.startsWith("material_transfer:")
        || kind.equals("blueprint_prepare");
  }

  private static boolean autoProvable(JsonObject rec) {
    if (rec == null) return false;
    if (TransferAttribution.isDynamicAuditOnly(rec)
        && "SETTLED_IN_HAND".equals(field(rec, "possession_state"))) return true;
    if (bool(rec, "action_lock_released")
        && "SETTLED_IN_HAND".equals(field(rec, "possession_state"))) {
      String attribution = field(rec, "source_attribution");
      return "VERIFIED_EXACT".equals(attribution)
          || "DYNAMIC_UNATTRIBUTED".equals(attribution);
    }
    return false;
  }

  static String shortOperation(String operation) {
    if (operation == null || operation.isBlank()) return "";
    return operation.length() <= 8 ? operation : operation.substring(0, 8);
  }

  static String classifyKind(String key) {
    if (key != null && key.contains("|" + AeOrderGuard.KEY)) return "ae_order";
    if (key != null && key.endsWith("|blueprint_prepare")) return "blueprint_prepare";
    return "material_transfer";
  }

  static String kindLabel(String kind) {
    return switch (kind) {
      case "ae_order" -> "AE 合成订单";
      case "blueprint_prepare" -> "蓝图备料";
      default -> "物料转移";
    };
  }

  static String summarizeTarget(JsonObject record) {
    if (record == null) return "记录已变化";
    if (record.has("requested_item") && record.get("requested_item").isJsonObject()) {
      var item = record.getAsJsonObject("requested_item");
      String id = shortItemId(field(item, "fingerprint"));
      if (id.isBlank()) id = field(item, "id");
      if (id.isBlank()) id = field(item, "client_description");
      long req = longField(item, "requested", longField(item, "amount", 0));
      if (!id.isBlank()) return req > 0 ? id + " ×" + req : id;
    }
    if (record.has("products")
        && record.get("products").isJsonArray()
        && !record.getAsJsonArray("products").isEmpty()) {
      var products = record.getAsJsonArray("products");
      var first = products.get(0);
      String name = first != null && first.isJsonPrimitive() ? shortItemId(first.getAsString()) : "";
      if (!name.isBlank()) {
        return name + (products.size() == 1 ? "" : " 等 " + products.size() + " 类可能产物");
      }
    }
    String item = field(record, "fingerprint");
    if (item.isBlank()) item = field(record, "item");
    if (!item.isBlank()) return shortItemId(item);
    String product = field(record, "output");
    return product.isBlank() ? "产物或物料未识别" : shortItemId(product);
  }

  static String summarizeContext(JsonObject record) {
    if (record == null) return "记录已变化";
    var location =
        record.has("source")
            ? record.get("source")
            : (record.has("furnace") ? record.get("furnace") : record.get("anchor"));
    String source = "";
    if (location != null && location.isJsonObject()) {
      var c = location.getAsJsonObject();
      String xs = field(c, "x"), ys = field(c, "y"), zs = field(c, "z");
      if (!xs.isBlank() && !ys.isBlank() && !zs.isBlank()) source = xs + ", " + ys + ", " + zs;
    } else if (location != null && location.isJsonPrimitive() && location.getAsJsonPrimitive().isNumber()) {
      long packed = location.getAsLong();
      int bx = (int) (packed >> 38);
      int by = (int) ((packed << 52) >> 52);
      int bz = (int) ((packed << 26) >> 38);
      source = bx + ", " + by + ", " + bz;
    }
    String dir =
        record.has("deposit") && record.get("deposit").isJsonPrimitive()
            ? (record.get("deposit").getAsBoolean() ? "存入" : "取出")
            : "";
    String dim = field(record, "dimension");
    if (dim.isBlank()) dim = "维度未知";
    String steps =
        record.has("step_count") && record.get("step_count").isJsonPrimitive()
            ? " ×" + record.get("step_count").getAsString()
            : "";
    return dim + (source.isBlank() ? "" : " · " + source) + (dir.isBlank() ? "" : " · " + dir) + steps
        + (bool(record, "auto_isolated") ? " · 已自动隔离" : "");
  }

  private static String anomalyReason(String key, JsonObject data) {
    int sep = key.indexOf('|');
    if (sep < 0) return "检查点键缺少维度分隔符";
    String kind = key.substring(sep + 1);
    if (kind.startsWith(AeOrderGuard.KEY)
        || kind.startsWith("material_transfer:")
        || kind.equals("blueprint_prepare")) {
      String op = field(data, "operation");
      if (op.isBlank()) return "缺少原操作 UUID";
      try {
        UUID.fromString(op);
      } catch (IllegalArgumentException e) {
        return "原操作编号不是有效 UUID";
      }
      return "记录结构待核对";
    }
    return "非订单类阻塞检查点（" + kind + "），需在只读历史中排查";
  }

  private static String shortItemId(String fp) {
    return fp == null ? "" : fp.split("#", 2)[0];
  }

  private static String field(JsonObject data, String key) {
    return data != null && data.has(key) && data.get(key).isJsonPrimitive()
        ? data.get(key).getAsString()
        : "";
  }

  private static boolean bool(JsonObject data, String key) {
    return data != null
        && data.has(key)
        && data.get(key).isJsonPrimitive()
        && data.get(key).getAsBoolean();
  }

  private static long longField(JsonObject data, String key, long fallback) {
    return data != null
        && data.has(key)
        && data.get(key).isJsonPrimitive()
        && data.get(key).getAsJsonPrimitive().isNumber()
        ? data.get(key).getAsLong()
        : fallback;
  }
}
