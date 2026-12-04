package dev.mibao.companion;

import java.util.*;

/** World-local goal queue. No automatic replay of persisted work after reconnect. */
public final class CommunityBoard {
  public static class Member {
    public String id = UUID.randomUUID().toString(),
        name = "",
        uuid = "",
        role = "MEMBER",
        delivery = "",
        report = "DEFAULT";
    public boolean enabled = true;
  }

  public static class Task {
    public String id = "",
        sender = "",
        name = "",
        text = "",
        dimension = "",
        delivery = "",
        state = "WAITING",
        note = "";
    public long created;
    public Map<String, Integer> requires = new LinkedHashMap<>();
    public boolean resume;
    public List<String> orders = new ArrayList<>();
    public String mentionId = "", role = "MEMBER", runId = "";
    public boolean ackSent, naturalReplySent;
    public String worldScope = "",
        dateKey = "",
        targetPlace = "",
        claimOwner = "",
        lastDriver = "",
        sourceEventId = "",
        pendingRequestId = "",
        lastVerifiedSummary = "",
        closedByOwner = "",
        closedSummary = "",
        requestedOutcome = "",
        verifiedRef = "";
    public long claimGeneration, updatedAt, closedGeneration;
    public int revision = 1;
    public boolean pendingVerification;
    public List<String> activeDates = new ArrayList<>();
  }

  public static boolean isTerminal(String state) {
    return state != null
        && Set.of("COMPLETED", "COMPLETE", "DONE", "ENDED", "FAILED", "CANCELLED")
            .contains(state.strip().toUpperCase(Locale.ROOT));
  }

  public List<Task> tasks = new ArrayList<>();

  public Task add(
      String sender, String name, String text, String dimension, String delivery, long now) {
    text = Rules.clean(text, 2000).trim();
    if (text.isBlank()) throw new IllegalArgumentException("任务为空");
    for (var t : tasks)
      if (t.sender.equals(sender)
          && t.text.equals(text)
          && t.dimension.equals(dimension)
          && now - t.created < 30_000
          && Set.of("WAITING", "ACTIVE").contains(t.state)) return t;
    if (tasks.stream().filter(t -> Set.of("WAITING", "WAITING_MATERIALS").contains(t.state)).count()
            >= 24
        || tasks.stream()
                .filter(
                    t ->
                        t.sender.equals(sender)
                            && Set.of("WAITING", "WAITING_MATERIALS").contains(t.state))
                .count()
            >= 6) throw new IllegalArgumentException("待办已满：总计24项，每人6项");
    while (tasks.size() >= 64) {
      var old =
          tasks.stream()
              .filter(t -> !Set.of("WAITING", "ACTIVE", "WAITING_MATERIALS").contains(t.state))
              .findFirst();
      if (old.isEmpty()) throw new IllegalArgumentException("队列记录已满");
      tasks.remove(old.get());
    }
    var t = new Task();
    t.id = UUID.randomUUID().toString().substring(0, 12);
    t.sender = sender;
    t.name = name;
    t.text = text;
    t.dimension = dimension;
    t.delivery = delivery;
    t.targetPlace = delivery;
    t.created = now;
    t.updatedAt = now;
    t.dateKey = CompanionJournal.dateKey(now);
    if (!t.dateKey.isBlank()) t.activeDates.add(t.dateKey);
    tasks.add(t);
    return t;
  }

  public Task byId(String id) {
    if (id == null || id.isBlank()) return null;
    for (var t : tasks) if (id.equals(t.id)) return t;
    return null;
  }

  public Task byMentionId(String mentionId) {
    if (mentionId == null || mentionId.isBlank()) return null;
    for (int i = tasks.size() - 1; i >= 0; i--) {
      var t = tasks.get(i);
      if (mentionId.equals(t.mentionId)) return t;
    }
    return null;
  }

  public Task bySourceEventId(String eventId) {
    if (eventId == null || eventId.isBlank()) return null;
    for (var t : tasks) if (eventId.equals(t.sourceEventId)) return t;
    return null;
  }

  public Task addWithEvent(
      String sender,
      String name,
      String text,
      String dimension,
      String delivery,
      String worldScope,
      String sourceEventId,
      long now) {
    Task dup = bySourceEventId(sourceEventId);
    if (dup != null) return dup;
    Task t = add(sender, name, text, dimension, delivery, now);
    t.worldScope = CompanionJournal.canonicalWorldScope(worldScope);
    t.sourceEventId = sourceEventId == null ? "" : sourceEventId;
    return t;
  }

  public long claim(String taskId, String newOwner, String driver, long now) {
    return claim(taskId, newOwner, driver, false, "", now);
  }

  public long claim(
      String taskId, String newOwner, String driver, boolean verified, long now) {
    return claim(taskId, newOwner, driver, verified, "", now);
  }

  public long claim(
      String taskId,
      String newOwner,
      String driver,
      boolean verified,
      String evidenceRef,
      long now) {
    Task t = byId(taskId);
    if (t == null) throw new IllegalArgumentException("[TASK_NOT_FOUND] 未找到任务 work_id=" + taskId);
    if (isTerminal(t.state)) {
      throw new IllegalArgumentException("[WORK_ALREADY_CLOSED] 任务已结案: " + t.id);
    }
    String cleanOwner = newOwner == null ? "" : newOwner;
    String cleanRef = evidenceRef == null ? "" : Rules.clean(evidenceRef, 120).trim();
    long ts = now > 0 ? now : System.currentTimeMillis();
    if (t.claimOwner != null
        && !t.claimOwner.isBlank()
        && t.claimOwner.equals(cleanOwner)
        && (!t.pendingVerification || verified || !cleanRef.isBlank())
        && "ACTIVE".equals(t.state)) {
      if (verified || !cleanRef.isBlank()) {
        t.pendingVerification = false;
        t.pendingRequestId = "";
        if (!cleanRef.isBlank()) t.verifiedRef = cleanRef;
      }
      t.updatedAt = ts;
      return t.claimGeneration > 0 ? t.claimGeneration : 1L;
    }
    boolean clearedByEvidence = verified || !cleanRef.isBlank();
    if (t.pendingVerification && !clearedByEvidence) {
      throw new IllegalArgumentException(
          "[WORK_PENDING_VERIFICATION] 任务存在待核实前序在途动作，请先 observe/logistics_status 核实后带 verified=true 或 evidence_ref 接管");
    }
    if (clearedByEvidence) {
      t.pendingVerification = false;
      t.pendingRequestId = "";
      if (!cleanRef.isBlank()) t.verifiedRef = cleanRef;
    }
    t.claimGeneration++;
    t.claimOwner = cleanOwner;
    t.lastDriver = driver == null ? "" : driver;
    t.updatedAt = ts;
    String dk = CompanionJournal.dateKey(t.updatedAt);
    if (!dk.isBlank() && (t.activeDates == null || !t.activeDates.contains(dk))) {
      if (t.activeDates == null) t.activeDates = new ArrayList<>();
      t.activeDates.add(dk);
    }
    return t.claimGeneration;
  }

  public void verifyClaim(String taskId, String callerOwner, long expectedGen) {
    if (taskId == null || taskId.isBlank()) return;
    Task t = byId(taskId);
    if (t == null) throw new IllegalArgumentException("[TASK_NOT_FOUND] 未找到任务 work_id=" + taskId);
    if (t.pendingVerification) {
      throw new IllegalArgumentException(
          "[WORK_PENDING_VERIFICATION] work_id="
              + t.id
              + " 存在待核实前序在途动作，请先核实后带 verified=true 或 evidence_ref 认领");
    }
    if (t.claimOwner == null || t.claimOwner.isBlank()) {
      throw new IllegalArgumentException("[WORK_NOT_CLAIMED] work_id=" + t.id + " 尚未被认领持有");
    }
    if (!t.claimOwner.equals(callerOwner == null ? "" : callerOwner)) {
      throw new IllegalArgumentException(
          "[WORK_CLAIM_SUPERSEDED] work_id=" + t.id + " 当前由 " + t.claimOwner + " 认领持有");
    }
    if (expectedGen < 0 || (expectedGen > 0 && t.claimGeneration != expectedGen)) {
      throw new IllegalArgumentException(
          "[WORK_CLAIM_SUPERSEDED] work_id="
              + t.id
              + " 代次已变更 (expected="
              + expectedGen
              + ", actual="
              + t.claimGeneration
              + ")");
    }
  }

  public void releaseClaimsForHandoff(
      String fromDriver, String reason, boolean pendingVerify, String pendingReqId, long now) {
    pauseForHandoff(fromDriver, reason, pendingVerify, pendingReqId, now);
  }

  public void pauseForHandoff(
      String fromDriver, String reason, boolean pendingVerify, String pendingReqId, long now) {
    long ts = now > 0 ? now : System.currentTimeMillis();
    for (var t : tasks) {
      boolean activeWork =
          Set.of("ACTIVE", "WAITING", "WAITING_MATERIALS", "SUSPENDED", "PAUSED", "HANDOFF")
              .contains(t.state);
      if (!activeWork && t.claimOwner.isBlank()) continue;
      boolean inFlight =
          "ACTIVE".equals(t.state) || "PAUSED".equals(t.state) || "SUSPENDED".equals(t.state);
      boolean ownedByFrom =
          !t.claimOwner.isBlank()
              && fromDriver != null
              && !fromDriver.isBlank()
              && (t.claimOwner.equalsIgnoreCase(fromDriver)
                  || (t.lastDriver != null && t.lastDriver.equalsIgnoreCase(fromDriver)));
      if (!t.claimOwner.isBlank()) t.claimGeneration++;
      t.claimOwner = "";
      if (fromDriver != null && !fromDriver.isBlank()) t.lastDriver = fromDriver;
      if (inFlight) {
        t.state = "HANDOFF";
        t.resume = true;
      }
      // Only genuinely in-flight / claimed work can carry an unverified previous action. Unrelated
      // queued WAITING / WAITING_MATERIALS orders never started a write and must stay dispatchable.
      if (pendingVerify && (inFlight || ownedByFrom)) {
        t.pendingVerification = true;
        if (pendingReqId != null && !pendingReqId.isBlank()) t.pendingRequestId = pendingReqId;
      }
      t.updatedAt = ts;
      if (reason != null && !reason.isBlank()) {
        t.note = Rules.clean(reason, 300);
      }
    }
  }

  public static boolean wake(
      Task t, String dimension, java.util.function.ToIntFunction<String> count) {
    if (!t.state.equals("WAITING_MATERIALS")
        || !t.dimension.equals(dimension)
        || t.requires.isEmpty()
        || !t.requires.entrySet().stream()
            .allMatch(e -> count.applyAsInt(e.getKey()) >= e.getValue())) return false;
    t.state = "WAITING";
    t.resume = true;
    return true;
  }

  public static int wakeAvailable(List<Task> tasks, String dimension, Map<String, Integer> stock) {
    var remaining = new LinkedHashMap<>(stock);
    for (var t : tasks)
      if (t.state.equals("WAITING") && t.resume && t.dimension.equals(dimension))
        t.requires.forEach((id, n) -> remaining.merge(id, -n, Integer::sum));
    int woke = 0;
    for (var t : tasks)
      if (wake(t, dimension, id -> remaining.getOrDefault(id, 0))) {
        woke++;
        t.requires.forEach((id, n) -> remaining.merge(id, -n, Integer::sum));
      }
    return woke;
  }

  public static int reserved(List<Task> tasks, String dimension, String item) {
    return tasks.stream()
        .filter(t -> t.state.equals("WAITING") && t.resume && t.dimension.equals(dimension))
        .mapToInt(t -> t.requires.getOrDefault(item, 0))
        .sum();
  }

  public Task active() {
    return tasks.stream().filter(t -> t.state.equals("ACTIVE")).findFirst().orElse(null);
  }

  public Task next(String dimension) {
    return tasks.stream()
        .filter(t -> t.state.equals("WAITING") && t.dimension.equals(dimension))
        .findFirst()
        .orElse(null);
  }

  public Task nextResumable(String dimension) {
    return tasks.stream()
        .filter(
            t ->
                ("WAITING".equals(t.state) || "HANDOFF".equals(t.state))
                    && t.dimension.equals(dimension))
        .findFirst()
        .orElse(null);
  }

  /**
   * Next resumable task the API tick may auto-dispatch. Tasks whose previous in-flight action is
   * still unverified are skipped: they must be re-claimed with real observed evidence.
   */
  public Task nextAutoDispatchable(String dimension) {
    return tasks.stream()
        .filter(
            t ->
                ("WAITING".equals(t.state) || "HANDOFF".equals(t.state))
                    && t.dimension.equals(dimension)
                    && !t.pendingVerification)
        .findFirst()
        .orElse(null);
  }

  public Task firstPendingVerification(String worldScope) {
    for (var t : tasks) {
      if (t != null
          && !isTerminal(t.state)
          && t.pendingVerification
          && CompanionJournal.scopesMatch(t.worldScope, worldScope)) {
        return t;
      }
    }
    return null;
  }

  public boolean change(String id, String requester, boolean admin, String replacement) {
    var t =
        tasks.stream()
            .filter(x -> x.id.equals(id))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("任务ID不存在"));
    if (!admin && !t.sender.equals(requester)) throw new IllegalArgumentException("只能修改自己尚未执行的任务");
    if (!Set.of("WAITING", "WAITING_MATERIALS").contains(t.state))
      throw new IllegalArgumentException("任务已开始或结束，先核实现状，不能当待办重放");
    if (replacement == null) t.state = "CANCELLED";
    else {
      String v = Rules.clean(replacement, 2000).trim();
      if (v.isBlank()) throw new IllegalArgumentException("修改内容为空");
      t.text = v;
      t.revision++;
      t.requires.clear();
      t.state = "WAITING";
    }
    t.updatedAt = System.currentTimeMillis();
    return true;
  }

  public void stop() {
    for (var t : tasks)
      if (Set.of("ACTIVE", "WAITING", "WAITING_MATERIALS", "HANDOFF", "PAUSED", "SUSPENDED")
          .contains(t.state)) {
        t.state = "STOPPED";
        t.note = "控制已停止，未自动恢复";
      }
  }

  public void reconnect() {
    for (var t : tasks)
      if (Set.of("ACTIVE", "WAITING", "WAITING_MATERIALS", "HANDOFF").contains(t.state)) {
        t.state = "SUSPENDED";
        t.note = "旧连接记录，仅作参考；重新观察后另下目标，不重放";
      }
  }

  public static Member resolve(List<Member> members, String uuid, String name) {
    if (uuid == null || uuid.isBlank()) return null;
    for (var m : members)
      if (m.enabled && (m.uuid.isBlank() ? m.name.equalsIgnoreCase(name) : m.uuid.equals(uuid)))
        return m;
    return null;
  }
}
