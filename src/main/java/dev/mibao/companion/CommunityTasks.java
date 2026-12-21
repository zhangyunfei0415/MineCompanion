package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import net.minecraft.client.Minecraft;

/** Confirmed sender identities only; every goal executes through the existing Agent. */
public final class CommunityTasks {
  private static boolean dispatching;
  private static int ticks;
  private static final MentionDialogueTracker dialogueTracker = new MentionDialogueTracker();
  private static String lastAvailableTaskId = "";
  private static long lastAvailableAtMs = 0L;

  public static boolean dispatching() {
    return dispatching;
  }

  public static MentionDialogueTracker dialogueTracker() {
    return dialogueTracker;
  }

  public static void resetTransientDialogue() {
    dialogueTracker.clearAll();
    chatSignatures.clear();
    lastAvailableTaskId = "";
    lastAvailableAtMs = 0L;
  }

  public static boolean hasActiveFollowupOrBurst(String uuid) {
    if (uuid == null || uuid.isBlank()) return false;
    return dialogueTracker.hasActiveFollowupOrBurst(Store.scope(), uuid, System.currentTimeMillis());
  }

  public static int activeFollowupCount() {
    return dialogueTracker.activeFollowupCount(Store.scope(), System.currentTimeMillis());
  }

  public static void superseded() {
    var t = board().active();
    if (t != null) {
      t.state = "INTERRUPTED";
      t.claimOwner = "";
      t.updatedAt = System.currentTimeMillis();
      t.note = "被本机新目标接替，旧目标未重放";
      CompanionJournal.syncTask(
          Store.data.workJournal, t, Store.data.logisticsRecords, Store.scope());
    }
  }

  public static JsonObject claimWork(
      String workId, String callerOwner, String driver, boolean verified) {
    return claimWork(workId, callerOwner, driver, verified, "");
  }

  public static JsonObject claimWork(
      String workId, String callerOwner, String driver, boolean verified, String evidenceRef) {
    if (workId == null || workId.isBlank()) {
      throw new IllegalArgumentException("[INVALID_ARGUMENT] work_id 不能为空");
    }
    CommunityBoard.Task t = board().byId(workId);
    if (t == null) {
      throw new IllegalArgumentException("[TASK_NOT_FOUND] 未找到任务 work_id=" + workId);
    }
    String sc = Store.scope();
    if (!CompanionJournal.scopesMatch(t.worldScope, sc)) {
      throw new IllegalArgumentException("[STALE_SCOPE] 该任务属于其他世界作用域");
    }
    if (CommunityBoard.isTerminal(t.state)) {
      throw new IllegalArgumentException("[WORK_ALREADY_CLOSED] 任务已结案: " + t.id);
    }
    MentionPolicy.Role resolvedRole =
        MentionPolicy.resolveRole(
            Store.data.members,
            Store.data.revokedMembers,
            Store.config.owner,
            Store.config.trusted,
            t.sender,
            t.name);
    if (!MentionPolicy.canWork(resolvedRole)) {
      throw new IllegalArgumentException("[PERMISSION_DENIED] 发起成员授权已撤销或为访客，禁止认领执行");
    }
    var active = board().active();
    if (active != null && !active.id.equals(t.id)) {
      throw new IllegalArgumentException(
          "[BUSY] 已有活动多人任务 work_id=" + active.id + "，请先结案或切换");
    }
    var out =
        CompanionJournal.claimWork(
            board(),
            Store.data.workJournal,
            Store.data.logisticsRecords,
            sc,
            workId,
            callerOwner,
            driver,
            verified,
            evidenceRef,
            System.currentTimeMillis());
    if (Set.of(
            "WAITING",
            "WAITING_MATERIALS",
            "SUSPENDED",
            "PAUSED",
            "HANDOFF",
            "INTERRUPTED",
            "STOPPED",
            "PARTIAL")
        .contains(t.state)) {
      t.state = "ACTIVE";
    }
    if (t.runId == null || t.runId.isBlank()) {
      t.runId = UUID.randomUUID().toString().substring(0, 8);
    }
    t.role = resolvedRole.name();
    t.worldScope = sc;
    CompanionJournal.syncTask(Store.data.workJournal, t, Store.data.logisticsRecords, sc);
    boolean persisted = Store.saveWorld();
    if (!persisted) Store.save();
    out.addProperty("task_id", t.id);
    out.addProperty("state", t.state);
    out.addProperty("sender", t.name);
    out.addProperty("text", t.text);
    out.addProperty("persisted", persisted);
    out.add("work", Store.data.workJournal.entries.get(t.id).toJson());
    return out;
  }

  public static void handoffDriver(
      String fromDriver,
      String toDriver,
      String reason,
      boolean pendingVerify,
      String pendingReqId,
      long now) {
    if (Store.data == null) return;
    CompanionJournal.handoffDriver(
        board(),
        Store.data.workJournal,
        Store.data.logisticsRecords,
        Store.scope(),
        fromDriver,
        toDriver,
        reason,
        pendingVerify,
        pendingReqId,
        now);
    Store.saveWorld();
  }

  private static Minecraft mc() {
    return Minecraft.getInstance();
  }

  private static CommunityBoard board() {
    return Store.data.community;
  }

  public static void halt() {
    board().stop();
  }

  public static void reconnect() {
    board().reconnect();
  }

  public static CommunityBoard.Member member(String uuid, String name) {
    if (MemberDirectory.revoked(Store.data.revokedMembers, uuid, name)) return null;
    var m = CommunityBoard.resolve(Store.data.members, uuid, name);
    if (m != null) {
      if (m.uuid.isBlank()) {
        m.uuid = uuid;
        Store.save();
      }
      return m;
    }
    // A disabled explicitly configured member overrides the old name lists.
    if (Store.data.members.stream()
        .anyMatch(x -> x.uuid.equals(uuid) || x.name.equalsIgnoreCase(name))) return null;
    boolean owner = name.equalsIgnoreCase(Store.config.owner),
        trusted =
            Arrays.stream(Store.config.trusted.split("[,，\\s]+")).anyMatch(name::equalsIgnoreCase);
    if (!owner && !trusted) return null;
    m = new CommunityBoard.Member();
    m.name = name;
    m.uuid = uuid;
    m.role = owner ? "ADMIN" : "MEMBER";
    Store.data.members.add(m);
    Store.save();
    return m;
  }

  public static void receive(String uuid, String name, String text) {
    receiveMention(
        uuid, name, new MentionPolicy.ExtractedMention(Store.config.name, text == null ? "" : text, true));
  }

  public static void receiveMention(
      String uuid, String name, MentionPolicy.ExtractedMention extracted) {
    receiveMention(uuid, name, extracted, extracted == null ? "" : extracted.body());
  }

  /**
   * Per-message chat signature ledger. A mention/task is only trusted as signed when every piece
   * of text it is built from was recorded as a signed chat message; a single shared "latest
   * signed" flag per player used to leak trust from a signed message to a later unsigned one.
   */
  static final class ChatSignatureLedger {
    private record Entry(String fullText, String burstText, boolean signed, long at) {}

    static final long TTL_MS = 10 * 60_000L;
    static final int MAX_PER_KEY = 32;
    private final Map<String, ArrayDeque<Entry>> byKey = new HashMap<>();

    static String squash(String s) {
      if (s == null) return "";
      return s.strip().replaceAll("\\s+", " ");
    }

    static String norm(String s, int max) {
      return squash(Rules.clean(s == null ? "" : s, max));
    }

    synchronized void record(String key, String text, boolean signed, long now) {
      String full = norm(text, 2000);
      String burst = norm(text, 200);
      if (key == null || key.isBlank() || full.isEmpty()) return;
      var q = byKey.computeIfAbsent(key, k -> new ArrayDeque<>());
      q.addLast(new Entry(full, burst, signed, now));
      while (q.size() > MAX_PER_KEY) q.removeFirst();
    }

    /**
     * True only when {@code aggregateText} (either a single message or a {@code ；}-joined burst)
     * matches recorded signed messages for this key; any unsigned latest part or unknown text
     * yields false.
     */
    synchronized boolean signedFor(String key, String aggregateText, long now) {
      var q = byKey.get(key);
      String agg = norm(aggregateText, 16000);
      if (q == null || agg.isEmpty()) return false;
      q.removeIf(e -> now - e.at() > TTL_MS);
      var latestFull = new HashMap<String, Boolean>();
      var latestBurst = new HashMap<String, Boolean>();
      for (var e : q) {
        latestFull.put(e.fullText(), e.signed());
        if (!e.burstText().isEmpty()) latestBurst.put(e.burstText(), e.signed());
      }
      Boolean direct = latestFull.get(agg);
      if (direct != null) return direct;
      Boolean directBurst = latestBurst.get(agg);
      if (directBurst != null) return directBurst;
      if (!agg.contains("；")) return false;
      boolean matchedAny = false;
      for (String rawPart : agg.split("；")) {
        String part = squash(rawPart);
        if (part.isEmpty()) continue;
        Boolean partSigned = latestFull.get(part);
        if (partSigned == null) partSigned = latestBurst.get(part);
        if (!Boolean.TRUE.equals(partSigned)) return false;
        matchedAny = true;
      }
      return matchedAny;
    }

    synchronized void clear() {
      byKey.clear();
    }
  }

  static final ChatSignatureLedger chatSignatures = new ChatSignatureLedger();

  public static void receiveMention(
      String uuid, String name, MentionPolicy.ExtractedMention extracted, String rawMessage) {
    receiveMention(uuid, name, extracted, rawMessage, false);
  }

  public static void receiveMention(
      String uuid,
      String name,
      MentionPolicy.ExtractedMention extracted,
      String rawMessage,
      boolean signatureVerified) {
    if (extracted == null) return;
    String rawBody = rawMessage == null ? extracted.body() : rawMessage;
    recordChatSigned(Store.scope(), uuid, rawBody, signatureVerified);
    MentionPolicy.ClassifiedMention classified = MentionPolicy.classify(rawBody, extracted);
    if (classified.kind() == MentionPolicy.MentionKind.QUOTED_IGNORE) {
      TaskTimeline.add("mention_quoted_ignored", name + ": " + Rules.clean(rawBody, 80), "");
      return;
    }

    MentionPolicy.Role role =
        MentionPolicy.resolveRole(
            Store.data.members,
            Store.data.revokedMembers,
            Store.config.owner,
            Store.config.trusted,
            uuid,
            name);
    String text = classified.normalizedBody();
    if (text.isBlank()) return;

    if (role == MentionPolicy.Role.GUEST) {
      if (!Store.config.allowGuestChat) {
        TaskTimeline.add("command_rejected", "未授权成员：" + name, "");
        return;
      }
      if (!Agent.enabled) return;
      if (classified.kind() == MentionPolicy.MentionKind.LOCAL_COMMAND) {
        Messages.mentionReply(
            name,
            "抱歉，你是访客身份，目前仅支持安全闲聊与基础问答，无法执行控制或操作指令。",
            MentionPolicy.ReplyPhase.CHAT,
            "BRIEF",
            false,
            false);
        return;
      }
      long mentionTtlMs = Rules.bounded(Store.config.mentionTtlSeconds, 60, 3600) * 1000L;
      var guestMention =
          HarnessController.inbox()
              .enqueue(
                  HarnessController.currentScope(),
                  HarnessController.worldGeneration(),
                  uuid,
                  name,
                  role,
                  extracted.alias(),
                  text,
                  System.currentTimeMillis(),
                  mentionTtlMs);
      if (guestMention == null) return;
      guestMention.intentKind = "GUEST_CHAT";
      guestMention.signatureVerified = signatureVerified;
      guestMention.trust = MentionPolicy.playerChatTrust(true, signatureVerified);
      if (Store.config.driver.equals("HARNESS")) {
        HarnessController.publishPlayerMention(guestMention, "");
        HarnessController.maybeWakeOnMention(
            guestMention, "", "GUEST_CHAT", text);
      } else {
        Agent.replyGuestMention(guestMention);
      }
      return;
    }

    var m = member(uuid, name);
    String mode =
        m != null
            ? CommunityReport.mode(m.report, Store.config.teamReport)
            : CommunityReport.mode("DEFAULT", Store.config.teamReport);
    String delivery = m != null ? m.delivery : "";
    boolean admin = role == MentionPolicy.Role.OWNER || role == MentionPolicy.Role.ADMIN;

    if (classified.kind() == MentionPolicy.MentionKind.LOCAL_COMMAND) {
      var follow = ChatCommand.follow(text);
      if (follow != null) {
        dialogueTracker.clearPlayer(Store.scope(), uuid);
        FollowControl.command(follow, uuid, result -> Messages.teamReport(name, result, mode));
        return;
      }
      if (ChatCommand.incompleteFollow(text)) {
        dialogueTracker.openClarification(
            Store.scope(),
            uuid,
            name,
            "请说「跟着我」「跟随 玩家名」或「停止跟随」",
            "",
            "",
            System.currentTimeMillis(),
            Store.config.mentionFollowupSeconds);
        Messages.teamReport(name, "请说「跟着我」「跟随 玩家名」或「停止跟随」", mode);
        return;
      }
      var dutyCmd = ChatCommand.duty(text);
      if (dutyCmd != null) {
        dialogueTracker.clearPlayer(Store.scope(), uuid);
        DutyScheduler.handleChatCommand(dutyCmd, result -> Messages.teamReport(name, result, mode));
        return;
      }
      if (text.equals("停止") || text.equalsIgnoreCase("stop")) {
        dialogueTracker.clearPlayer(Store.scope(), uuid);
        Agent.stop("收到授权玩家 " + name + " 的停止指令");
        return;
      }
      if (text.equals("暂停") || text.equals("继续")) {
        Agent.pause(text.equals("暂停"));
        return;
      }
      if (text.equals("任务列表") || text.equals("进度")) {
        var active = board().active();
        String brief =
            (active == null ? "当前无活动目标" : "当前执行 " + active.id + " · " + active.name)
                + "；你的待办："
                + board().tasks.stream()
                    .filter(
                        t ->
                            t.sender.equals(uuid)
                                && Set.of("WAITING", "WAITING_MATERIALS").contains(t.state))
                    .map(t -> t.id + " " + t.state)
                    .toList();
        Messages.teamReport(name, mode.equals("DETAIL") ? human() : brief, mode);
        return;
      }
      if (text.startsWith("取消任务 ")) {
        dialogueTracker.clearPlayer(Store.scope(), uuid);
        board().change(text.substring(5).trim(), uuid, admin, null);
        Store.save();
        Messages.teamReport(name, "待办已取消", mode);
        return;
      }
      if (text.startsWith("修改任务 ")) {
        String[] p = text.substring(5).split("\\s+", 2);
        if (p.length != 2) throw new IllegalArgumentException("修改任务 ID 新目标");
        dialogueTracker.clearPlayer(Store.scope(), uuid);
        board().change(p[0], uuid, admin, p[1]);
        Store.save();
        Messages.teamReport(name, "待办目标已修改", mode);
        return;
      }
    }

    if (!Agent.enabled) {
      Companion.notifyUser("收到 " + name + " 的目标，但AI未接管；没有自动开启或排队");
      return;
    }

    long now = System.currentTimeMillis();
    String worldScope = Store.scope();
    var existingFollowup = dialogueTracker.consumeActive(worldScope, uuid, now);
    String pendingQuestion = existingFollowup != null ? existingFollowup.pendingQuestion() : "";
    String pendingDraft = existingFollowup != null ? existingFollowup.pendingDraft() : "";
    String relatedWorkId =
        existingFollowup != null && !existingFollowup.relatedWorkId().isBlank()
            ? existingFollowup.relatedWorkId()
            : findRecentPlayerTaskId(uuid);

    if (Store.config.mentionBurstMerge) {
      dialogueTracker.stageBurst(
          worldScope,
          uuid,
          name,
          extracted.alias(),
          rawBody,
          text,
          existingFollowup != null,
          pendingQuestion,
          pendingDraft,
          relatedWorkId,
          now,
          MentionDialogueTracker.DEFAULT_BURST_WINDOW_MS);
      return;
    }
    triageAndDispatch(
        uuid,
        name,
        role,
        extracted.alias(),
        rawBody,
        text,
        existingFollowup != null,
        pendingQuestion,
        pendingDraft,
        relatedWorkId,
        mode,
        delivery);
  }

  /** Receives a verified-player chat message without @ when awaiting clarification or burst continuation. */
  public static void receiveFollowup(String uuid, String name, String rawMessage) {
    receiveFollowup(uuid, name, rawMessage, false);
  }

  public static void receiveFollowup(
      String uuid, String name, String rawMessage, boolean signatureVerified) {
    if (uuid == null || uuid.isBlank() || name == null || name.isBlank() || rawMessage == null) return;
    recordChatSigned(Store.scope(), uuid, rawMessage, signatureVerified);
    MentionPolicy.Role role =
        MentionPolicy.resolveRole(
            Store.data.members,
            Store.data.revokedMembers,
            Store.config.owner,
            Store.config.trusted,
            uuid,
            name);
    if (!MentionPolicy.canWork(role) || !Agent.enabled) return;
    long now = System.currentTimeMillis();
    String worldScope = Store.scope();
    String normalized = ChatCommand.normalize(rawMessage);
    if (normalized.isBlank()) return;

    var mem = member(uuid, name);
    String mode =
        mem != null
            ? CommunityReport.mode(mem.report, Store.config.teamReport)
            : CommunityReport.mode("DEFAULT", Store.config.teamReport);
    String delivery = mem != null ? mem.delivery : "";

    if (Store.config.mentionBurstMerge && dialogueTracker.hasPendingBurst(worldScope, uuid)) {
      dialogueTracker.stageBurst(
          worldScope,
          uuid,
          name,
          Store.config.name,
          rawMessage,
          normalized,
          false,
          "",
          "",
          findRecentPlayerTaskId(uuid),
          now,
          MentionDialogueTracker.DEFAULT_BURST_WINDOW_MS);
      return;
    }
    var followup = dialogueTracker.consumeActive(worldScope, uuid, now);
    if (followup == null) return;
    String relatedId =
        !followup.relatedWorkId().isBlank() ? followup.relatedWorkId() : findRecentPlayerTaskId(uuid);
    if (Store.config.mentionBurstMerge) {
      dialogueTracker.stageBurst(
          worldScope,
          uuid,
          name,
          Store.config.name,
          rawMessage,
          normalized,
          true,
          followup.pendingQuestion(),
          followup.pendingDraft(),
          relatedId,
          now,
          MentionDialogueTracker.DEFAULT_BURST_WINDOW_MS);
      return;
    }
    triageAndDispatch(
        uuid,
        name,
        role,
        Store.config.name,
        rawMessage,
        normalized,
        true,
        followup.pendingQuestion(),
        followup.pendingDraft(),
        relatedId,
        mode,
        delivery);
  }

  /** Periodic client-tick maintenance for burst flushing, followup pruning, and Harness task notices. */
  public static void tickMentionRuntime() {
    if (mc().level == null || Store.data == null || Store.data.community == null) return;
    long now = System.currentTimeMillis();
    String worldScope = Store.scope();
    var ready = dialogueTracker.drainReady(worldScope, now);
    for (var burst : ready) {
      MentionPolicy.Role role =
          MentionPolicy.resolveRole(
              Store.data.members,
              Store.data.revokedMembers,
              Store.config.owner,
              Store.config.trusted,
              burst.senderUuid(),
              burst.senderName());
      if (!MentionPolicy.canWork(role) || !Agent.enabled) continue;
      var mem = member(burst.senderUuid(), burst.senderName());
      String mode =
          mem != null
              ? CommunityReport.mode(mem.report, Store.config.teamReport)
              : CommunityReport.mode("DEFAULT", Store.config.teamReport);
      String delivery = mem != null ? mem.delivery : "";
      triageAndDispatch(
          burst.senderUuid(),
          burst.senderName(),
          role,
          burst.matchedAlias(),
          burst.combinedRaw(),
          burst.combinedExtracted(),
          burst.followup(),
          burst.pendingQuestion(),
          burst.pendingDraft(),
          burst.relatedWorkId(),
          mode,
          delivery);
    }

    if (Store.config.driver.equals("HARNESS")
        && HarnessController.leaseActive()
        && board().active() == null
        && !HarnessController.foregroundBusy()) {
      var nextTask = board().next(mc().level.dimension().identifier().toString());
      if (nextTask != null
          && (!nextTask.id.equals(lastAvailableTaskId) || now - lastAvailableAtMs >= 30_000L)) {
        lastAvailableTaskId = nextTask.id;
        lastAvailableAtMs = now;
        HarnessController.communityTaskAvailable(nextTask);
      }
    }
  }

  private static String findRecentPlayerTaskId(String uuid) {
    if (uuid == null || uuid.isBlank() || Store.data == null || Store.data.community == null) return "";
    var active = board().active();
    if (active != null && uuid.equals(active.sender)) return active.id;
    for (int i = board().tasks.size() - 1; i >= 0; i--) {
      var t = board().tasks.get(i);
      if (t != null && uuid.equals(t.sender) && !CommunityBoard.isTerminal(t.state)) {
        return t.id;
      }
    }
    return "";
  }

  private static void triageAndDispatch(
      String uuid,
      String name,
      MentionPolicy.Role role,
      String matchedAlias,
      String rawBody,
      String extractedText,
      boolean followup,
      String pendingQuestion,
      String pendingDraft,
      String relatedWorkId,
      String mode,
      String delivery) {
    if (!Agent.enabled) return;
    String worldScope = Store.scope();
    long worldGen = HarnessController.worldGeneration();
    String dim = mc().level == null ? "disconnected" : mc().level.dimension().identifier().toString();

    List<String> recentChat = new ArrayList<>();
    for (var el : ChatBuffer.recentJson(worldScope, 5)) {
      if (el.isJsonObject()) {
        String s = Agent.str(el.getAsJsonObject(), "sender", "");
        String msg = Agent.str(el.getAsJsonObject(), "text", "");
        recentChat.add((s.isBlank() ? "" : s + ": ") + msg);
      } else if (el.isJsonPrimitive()) {
        recentChat.add(el.getAsString());
      }
    }
    List<String> playerTasks = new ArrayList<>();
    for (int i = board().tasks.size() - 1; i >= 0 && playerTasks.size() < 5; i--) {
      var t = board().tasks.get(i);
      if (t != null && uuid.equals(t.sender) && !CommunityBoard.isTerminal(t.state)) {
        var prog = CompanionJournal.computeProgress(t.orders, Store.data.logisticsRecords);
        playerTasks.add(
            t.id
                + "["
                + t.state
                + "] "
                + Rules.clean(t.text, 70)
                + (prog.target > 0 ? " (已交" + prog.verifiedDelivered + "/" + prog.target + ")" : ""));
      }
    }
    List<String> knownPlaces = new ArrayList<>();
    if (Store.data.places != null) {
      for (var entry : Store.data.places.entrySet()) {
        if (knownPlaces.size() >= 8) break;
        if (entry.getValue() != null && dim.equals(entry.getValue().dimension)) {
          knownPlaces.add(entry.getKey());
        }
      }
    }
    StringBuilder bagSummary = new StringBuilder();
    try {
      int shown = 0;
      for (var entry : PlayerEvidence.actual("*").entrySet()) {
        if (shown >= 10) break;
        if (shown++ > 0) bagSummary.append(", ");
        bagSummary.append(entry.getKey().replace("minecraft:", "")).append("x").append(entry.getValue());
      }
    } catch (Exception ignored) {
    }
    String companionState =
        (Agent.paused ? "已暂停" : "运行中")
            + " · 驱动="
            + Store.config.driver
            + (Agent.task.isBlank() ? " · 空闲" : " · 当前=" + Rules.clean(Agent.task, 50));

    var input =
        new MentionTriagePolicy.TriageInput(
            Store.config.name,
            name,
            role.name(),
            rawBody,
            extractedText,
            followup,
            pendingQuestion,
            pendingDraft,
            relatedWorkId,
            recentChat,
            playerTasks,
            knownPlaces,
            bagSummary.toString(),
            companionState);
    var extractedForRules =
        new MentionPolicy.ExtractedMention(
            matchedAlias == null ? Store.config.name : matchedAlias, extractedText, false);

    long triageSeq = dialogueTracker.bumpPlayerSeq(worldScope, uuid);
    final boolean mentionSigned = isMentionSigned(worldScope, uuid, rawBody);
    MentionTriageService.triageAsync(
        input,
        extractedForRules,
        worldScope,
        worldGen,
        decision ->
            applyTriageDecision(
                uuid,
                name,
                matchedAlias,
                extractedText,
                mode,
                delivery,
                worldScope,
                worldGen,
                triageSeq,
                mentionSigned,
                decision));
  }

  private static void applyTriageDecision(
      String uuid,
      String name,
      String matchedAlias,
      String extractedText,
      String mode,
      String delivery,
      String expectedScope,
      long expectedWorldGen,
      long triageSeq,
      boolean mentionSigned,
      MentionTriagePolicy.TriageResult decision) {
    if (decision == null || !Agent.enabled || mc().level == null) return;
    long now = System.currentTimeMillis();
    String worldScope = Store.scope();
    if (!CompanionJournal.scopesMatch(expectedScope, worldScope)
        || HarnessController.worldGeneration() != expectedWorldGen
        || dialogueTracker.currentPlayerSeq(expectedScope, uuid) != triageSeq) {
      TaskTimeline.add("mention_triage_stale", name + ": " + Rules.clean(extractedText, 60), "");
      return;
    }
    MentionPolicy.Role liveRole =
        MentionPolicy.resolveRole(
            Store.data.members,
            Store.data.revokedMembers,
            Store.config.owner,
            Store.config.trusted,
            uuid,
            name);
    if (!MentionPolicy.canWork(liveRole)) {
      dialogueTracker.clearPlayerIfSeq(worldScope, uuid, triageSeq);
      TaskTimeline.add("mention_triage_revoked", name + ": " + Rules.clean(extractedText, 60), "");
      return;
    }
    String sc = HarnessController.currentScope();
    String dim = mc().level.dimension().identifier().toString();
    boolean admin = liveRole == MentionPolicy.Role.OWNER || liveRole == MentionPolicy.Role.ADMIN;
    long mentionTtlMs = Rules.bounded(Store.config.mentionTtlSeconds, 60, 3600) * 1000L;

    switch (decision.intent()) {
      case IGNORED ->
          TaskTimeline.add("mention_triage_ignored", name + ": " + Rules.clean(extractedText, 80), "");
      case SOCIAL_ACK -> {
        dialogueTracker.clearPlayerIfSeq(worldScope, uuid, triageSeq);
        String msg =
            decision.reply() != null && !decision.reply().isBlank()
                ? decision.reply()
                : "收到～需要帮忙随时叫我。";
        Messages.mentionReply(name, msg, MentionPolicy.ReplyPhase.CHAT, mode, false, false);
        TaskTimeline.add("mention_social_ack", name + ": " + Rules.clean(extractedText, 60), msg);
      }
      case READ_ONLY_QUERY -> {
        dialogueTracker.clearPlayerIfSeq(worldScope, uuid, triageSeq);
        var mention =
            HarnessController.inbox()
                .enqueue(
                    sc,
                    HarnessController.worldGeneration(),
                    uuid,
                    name,
                    liveRole,
                    matchedAlias,
                    extractedText,
                    now,
                    mentionTtlMs);
        if (mention != null) {
          boolean signed = mentionSigned;
          mention.intentKind = "READ_ONLY_QUERY";
          mention.signatureVerified = signed;
          mention.trust = MentionPolicy.playerChatTrust(true, signed);
        }
        if (Store.config.driver.equals("HARNESS")) {
          if (mention != null) {
            HarnessController.publishPlayerMention(mention, "");
            HarnessController.maybeWakeOnMention(mention, "", "READ_ONLY_QUERY", extractedText);
          }
        } else {
          Agent.replyMemberReadOnlyQuery(mention, mode);
        }
      }
      case NEED_CLARIFY -> {
        String draft =
            decision.order() != null && !decision.order().summary().isBlank()
                ? decision.order().summary()
                : extractedText;
        String question =
            decision.question() != null && !decision.question().isBlank()
                ? decision.question()
                : "请补充需要处理的具体物品、数量或交付位置？";
        dialogueTracker.openClarificationIfSeq(
            worldScope,
            uuid,
            triageSeq,
            name,
            question,
            draft,
            decision.targetWorkId(),
            now,
            Store.config.mentionFollowupSeconds);
        Messages.mentionReply(name, question, MentionPolicy.ReplyPhase.CHAT, mode, false, false);
        TaskTimeline.add("mention_clarify_asked", name + ": " + question, draft);
      }
      case CANCEL_ORDER -> {
        dialogueTracker.clearPlayerIfSeq(worldScope, uuid, triageSeq);
        String targetId = resolveTargetWorkId(decision.targetWorkId(), uuid, admin);
        if (targetId.isBlank()) {
          Messages.mentionReply(
              name, "当前没有找到可取消的任务，请指定任务 ID 哦。", MentionPolicy.ReplyPhase.CHAT, mode, false, false);
          return;
        }
        var target = board().byId(targetId);
        if (target == null) return;
        if (Set.of("WAITING", "WAITING_MATERIALS").contains(target.state)) {
          board().change(target.id, uuid, admin, null);
          target.updatedAt = now;
          CompanionJournal.syncTask(Store.data.workJournal, target, Store.data.logisticsRecords, worldScope);
          Store.save();
          Messages.teamReport(name, "已取消待办 " + target.id + "（" + Rules.clean(target.text, 40) + "）", mode);
          return;
        }
        var prog = CompanionJournal.computeProgress(target.orders, Store.data.logisticsRecords);
        if ("ACTIVE".equals(target.state)) {
          if (Store.config.driver.equals("HARNESS")) {
            HarnessController.cancelAnyInflightRequest("收到授权成员 " + name + " 取消当前任务 " + target.id);
            TaskGateway.interruptActive("cancelled", "收到授权成员 " + name + " 取消任务 " + target.id);
          } else if (Store.config.driver.equals("API")) {
            Agent.cancelSingleCommunityTask("收到授权成员 " + name + " 取消当前任务 " + target.id);
          }
          target.state = "CANCELLED";
          target.claimOwner = "";
          target.closedByOwner = uuid;
          target.closedGeneration = target.claimGeneration;
          target.note =
              prog.target > 0
                  ? "由 " + name + " 取消（已核实交付 " + prog.verifiedDelivered + "/" + prog.target + "，余下取消）"
                  : "由 " + name + " 取消";
          target.closedSummary = target.note;
          target.updatedAt = now;
          CompanionJournal.syncTask(Store.data.workJournal, target, Store.data.logisticsRecords, worldScope);
          Store.save();
          String msg =
              prog.target > 0
                  ? "已取消任务 " + target.id + "（已交付 " + prog.verifiedDelivered + "/" + prog.target + "，余下已取消）"
                  : "已停止并取消任务 " + target.id;
          Messages.mentionReply(name, msg, MentionPolicy.ReplyPhase.FINAL, mode, target.ackSent, false);
        }
      }
      case AMEND_ORDER -> {
        dialogueTracker.clearPlayerIfSeq(worldScope, uuid, triageSeq);
        String targetId = resolveTargetWorkId(decision.targetWorkId(), uuid, admin);
        if (targetId.isBlank()) {
          // No open order to amend -> fall back smoothly into creating new order.
          createAndDispatchOrder(
              uuid, name, liveRole, matchedAlias, extractedText, mode, delivery, decision, now, worldScope, sc, dim, mentionTtlMs, triageSeq, mentionSigned);
          return;
        }
        var target = board().byId(targetId);
        if (target == null) return;
        String newGoal =
            decision.order() != null && !decision.order().summary().isBlank()
                ? decision.order().summary()
                : extractedText;
        if (Set.of("WAITING", "WAITING_MATERIALS").contains(target.state)) {
          board().change(target.id, uuid, admin, newGoal);
          CompanionJournal.syncTask(Store.data.workJournal, target, Store.data.logisticsRecords, worldScope);
          Store.save();
          Messages.teamReport(
              name,
              "已修订待办 " + target.id + "（v" + target.revision + "）：" + Rules.clean(target.text, 60),
              mode);
        } else {
          var prog = CompanionJournal.computeProgress(target.orders, Store.data.logisticsRecords);
          target.revision++;
          target.text =
              Rules.clean(
                  target.text
                      + " [v"
                      + target.revision
                      + " 修订："
                      + newGoal
                      + (prog.target > 0 ? "；修订时已核实交付=" + prog.verifiedDelivered + "/" + prog.target : "")
                      + "]",
                  1800);
          target.note = "玩家已补充修订：" + Rules.clean(newGoal, 140);
          target.updatedAt = now;
          CompanionJournal.syncTask(Store.data.workJournal, target, Store.data.logisticsRecords, worldScope);
          Store.save();
          Messages.teamReport(
              name,
              "已记录任务 "
                  + target.id
                  + " 的补充修订"
                  + (prog.target > 0 ? "（当前已核实交付 " + prog.verifiedDelivered + "）" : ""),
              mode);
        }
      }
      case CREATE_ORDER ->
          createAndDispatchOrder(
              uuid, name, liveRole, matchedAlias, extractedText, mode, delivery, decision, now, worldScope, sc, dim, mentionTtlMs, triageSeq, mentionSigned);
    }
  }

  private static String resolveTargetWorkId(String candidateId, String uuid, boolean admin) {
    if (candidateId != null && !candidateId.isBlank()) {
      var direct = board().byId(candidateId.strip());
      if (direct != null
          && !CommunityBoard.isTerminal(direct.state)
          && (admin || uuid.equals(direct.sender))) {
        return direct.id;
      }
      return "";
    }
    var active = board().active();
    if (active != null && (admin || uuid.equals(active.sender))) return active.id;
    for (int i = board().tasks.size() - 1; i >= 0; i--) {
      var t = board().tasks.get(i);
      if (t != null && !CommunityBoard.isTerminal(t.state) && uuid.equals(t.sender)) {
        return t.id;
      }
    }
    return "";
  }

  private static void createAndDispatchOrder(
      String uuid,
      String name,
      MentionPolicy.Role role,
      String matchedAlias,
      String extractedText,
      String mode,
      String memberDefaultDelivery,
      MentionTriagePolicy.TriageResult decision,
      long now,
      String worldScope,
      String sc,
      String dim,
      long mentionTtlMs,
      long triageSeq,
      boolean mentionSigned) {
    dialogueTracker.clearPlayerIfSeq(worldScope, uuid, triageSeq);
    String orderText = extractedText;
    String resolvedDelivery = memberDefaultDelivery;
    if (decision.order() != null) {
      if (!decision.order().summary().isBlank()) {
        orderText = decision.order().summary();
      }
      if (!decision.order().destination().isBlank()) {
        resolvedDelivery = decision.order().destination();
      }
    }
    var mention =
        HarnessController.inbox()
            .enqueue(
                sc,
                HarnessController.worldGeneration(),
                uuid,
                name,
                role,
                matchedAlias,
                orderText,
                now,
                mentionTtlMs);
    if (mention != null) {
      boolean signed = mentionSigned;
      mention.intentKind = "WORK_REQUEST";
      mention.signatureVerified = signed;
      mention.trust = MentionPolicy.playerChatTrust(true, signed);
    }
    String dedupeId = MentionPolicy.eventDedupeId(worldScope, uuid, orderText, now);
    var t = board().addWithEvent(uuid, name, orderText, dim, resolvedDelivery, worldScope, dedupeId, now);
    t.role = role.name();
    t.worldScope = worldScope;
    if (mention != null) {
      t.mentionId = mention.id;
      mention.taskId = t.id;
    }
    CompanionJournal.syncTask(Store.data.workJournal, t, Store.data.logisticsRecords, worldScope);
    boolean saved = Store.saveWorld();
    if (!saved) Store.save();

    if (Store.config.driver.equals("HARNESS")) {
      if (!HarnessController.leaseActive()) {
        Messages.mentionReply(
            name,
            "收到工单 " + t.id + "，已写入待办账本，等待外部执行器连接接手～",
            MentionPolicy.ReplyPhase.ACK,
            mode,
            t.ackSent,
            false);
        t.ackSent = true;
        CompanionJournal.syncTask(Store.data.workJournal, t, Store.data.logisticsRecords, worldScope);
      }
      if (mention != null) {
        HarnessController.publishPlayerMention(mention, t.id);
        HarnessController.maybeWakeOnMention(mention, t.id, "WORK_REQUEST", orderText);
      }
      return;
    }

    if (board().active() != null || !Agent.task.isBlank() || HarnessController.foregroundBusy()) {
      Messages.mentionReply(
          name,
          "收到啦（工单 " + t.id + "），我先把眼下这件事处理完就来帮你看看～",
          MentionPolicy.ReplyPhase.ACK,
          mode,
          false,
          false);
      t.ackSent = true;
      CompanionJournal.syncTask(Store.data.workJournal, t, Store.data.logisticsRecords, worldScope);
    }
  }

  public static JsonObject acceptMentionWork(String mentionId, String note) {
    return acceptMentionWork(mentionId, note, "HARNESS", false, "");
  }

  public static JsonObject acceptMentionWork(
      String mentionId, String note, String callerOwner, boolean verified) {
    return acceptMentionWork(mentionId, note, callerOwner, verified, "");
  }

  public static JsonObject acceptMentionWork(
      String mentionId, String note, String callerOwner, boolean verified, String evidenceRef) {
    long now = System.currentTimeMillis();
    String sc = HarnessController.currentScope();
    String worldScope = Store.scope();
    String owner = (callerOwner == null || callerOwner.isBlank()) ? "HARNESS" : callerOwner;
    String driver = owner.startsWith("HARNESS") ? "HARNESS" : Store.config.driver;
    var m = HarnessController.inbox().get(mentionId, sc, now);
    if (m == null) {
      var persisted = board().byMentionId(mentionId);
      if (persisted != null
          && CompanionJournal.scopesMatch(persisted.worldScope, worldScope)
          && !CommunityBoard.isTerminal(persisted.state)) {
        if (note != null && !note.isBlank()) persisted.note = Rules.clean(note, 300);
        var claimed = claimWork(persisted.id, owner, driver, verified, evidenceRef);
        claimed.addProperty("mention_id", mentionId);
        claimed.addProperty("recovered_from_journal", true);
        claimed.addProperty("busy", HarnessController.foregroundBusy());
        return claimed;
      }
      throw new IllegalArgumentException("[MENTION_NOT_FOUND] 未找到有效或未过期的玩家提及会话");
    }
    if (!MentionPolicy.canWork(m.role)
        || MemberDirectory.revoked(Store.data.revokedMembers, m.senderUuid, m.senderName)) {
      throw new IllegalArgumentException("[PERMISSION_DENIED] 访客或已撤销成员禁止派发或执行任务");
    }
    if (m.isReadOnlyOrGuest()) {
      throw new IllegalArgumentException("[READ_ONLY_MENTION] 该提及为只读或寒暄会话，禁止提升为工单");
    }
    var mem = member(m.senderUuid, m.senderName);
    String delivery = mem != null ? mem.delivery : "";
    String dim = mc().level == null ? "disconnected" : mc().level.dimension().identifier().toString();
    var t = (m.taskId != null && !m.taskId.isBlank()) ? board().byId(m.taskId) : board().byMentionId(m.id);
    if (t == null) {
      t =
          board()
              .addWithEvent(
                  m.senderUuid, m.senderName, m.text, dim, delivery, worldScope, "mention:" + m.id, now);
    }
    t.mentionId = m.id;
    t.role = m.role.name();
    t.ackSent = m.ackSent;
    t.worldScope = worldScope;
    if (note != null && !note.isBlank()) t.note = Rules.clean(note, 300);
    var claimed = claimWork(t.id, owner, driver, verified, evidenceRef);
    HarnessController.inbox().resolveAsWork(m.id, sc, t.id, now);
    claimed.addProperty("mention_id", m.id);
    claimed.addProperty("busy", HarnessController.foregroundBusy());
    var active = board().active();
    if (active != null) claimed.addProperty("active_task_id", active.id);
    return claimed;
  }

  public static JsonObject completeMentionTask(
      String taskId, String outcome, String summary, String replyText) {
    return completeMentionTask(taskId, outcome, summary, replyText, "HARNESS", 0L);
  }

  public static JsonObject completeMentionTask(
      String taskId,
      String outcome,
      String summary,
      String replyText,
      String callerOwner,
      long claimGeneration) {
    var t = (taskId != null && !taskId.isBlank()) ? board().byId(taskId) : board().active();
    if (t == null) {
      throw new IllegalArgumentException("[TASK_NOT_FOUND] 当前没有匹配的活动多人任务");
    }
    String cleanOutcome = outcome == null ? "COMPLETED" : outcome.strip().toUpperCase(Locale.ROOT);
    if ("DONE".equals(cleanOutcome) || "COMPLETE".equals(cleanOutcome)) {
      cleanOutcome = "COMPLETED";
    }
    if (!Set.of("COMPLETED", "PARTIAL", "FAILED", "CANCELLED").contains(cleanOutcome)) {
      throw new IllegalArgumentException(
          "[INVALID_ARGUMENT] outcome 须为 COMPLETED/PARTIAL/FAILED/CANCELLED");
    }
    if (CommunityBoard.isTerminal(t.state)
        || ("PARTIAL".equals(t.state)
            && t.closedGeneration > 0
            && (claimGeneration <= 0 || claimGeneration == t.closedGeneration))) {
      String existingNorm =
          Set.of("DONE", "COMPLETE", "COMPLETED").contains(t.state.strip().toUpperCase(Locale.ROOT))
              ? "COMPLETED"
              : t.state.strip().toUpperCase(Locale.ROOT);
      String targetNorm = cleanOutcome;
      boolean sameGen =
          claimGeneration <= 0
              || t.closedGeneration <= 0
              || claimGeneration == t.closedGeneration;
      String requestedNorm =
          t.requestedOutcome == null ? "" : t.requestedOutcome.strip().toUpperCase(Locale.ROOT);
      boolean downgradedReplayMatch =
          ("PARTIAL".equals(existingNorm) || "FAILED".equals(existingNorm))
              && "COMPLETED".equals(targetNorm)
              && "COMPLETED".equals(requestedNorm);
      if ((existingNorm.equals(targetNorm) || downgradedReplayMatch) && sameGen) {
        var progress = CompanionJournal.computeProgress(t.orders, Store.data.logisticsRecords);
        var replay = new JsonObject();
        replay.addProperty("work_id", t.id);
        replay.addProperty("task_id", t.id);
        replay.addProperty("state", t.state);
        replay.addProperty("recipient", t.name);
        replay.addProperty("claim_generation", t.claimGeneration);
        replay.addProperty("idempotent_replay", true);
        replay.addProperty("final_reply_sent", false);
        replay.addProperty("verified_delivered", progress.verifiedDelivered);
        replay.addProperty("target", progress.target);
        replay.addProperty("remaining", progress.remaining);
        replay.addProperty("uncertain", progress.uncertain);
        replay.addProperty("message", "多人任务已按相同结果结案（幂等重放，未重复扣库存或重发公屏）");
        return replay;
      }
      if (CommunityBoard.isTerminal(t.state)) {
        throw new IllegalArgumentException(
            "[WORK_ALREADY_CLOSED_CONFLICT] 任务已终态结案为 " + t.state + "，拒绝覆盖为 " + cleanOutcome);
      }
    }
    if (!"ACTIVE".equals(t.state)) {
      throw new IllegalArgumentException(
          "[WORK_NOT_ACTIVE] 任务当前状态为 " + t.state + "，须由当前持有者先认领进入 ACTIVE 后再结案");
    }
    board().verifyClaim(t.id, callerOwner, claimGeneration);
    if ("COMPLETED".equals(cleanOutcome) && HarnessController.foregroundBusy()) {
      throw new IllegalArgumentException("[BUSY] 请先完成或停止当前前台子作业再结案");
    }
    var progress = CompanionJournal.computeProgress(t.orders, Store.data.logisticsRecords);
    String effectiveState = cleanOutcome;
    String downgradedFrom = "";
    if ("COMPLETED".equals(cleanOutcome)
        && (progress.missingOrderCount > 0
            || (!progress.allStockCompleted
                && progress.linkedOrderCount > 0
                && progress.target > 0
                && progress.verifiedDelivered < progress.target))) {
      downgradedFrom = "COMPLETED";
      effectiveState = progress.verifiedDelivered > 0 ? "PARTIAL" : "FAILED";
    }
    String evidenceSuffix =
        progress.missingOrderCount > 0
            ? "（存在 " + progress.missingOrderCount + " 个缺失物流记录）"
            : progress.linkedOrderCount > 0 && progress.target > 0
                ? "（已核实交付 "
                    + progress.verifiedDelivered
                    + "/"
                    + progress.target
                    + "，剩余 "
                    + progress.remaining
                    + "）"
                : "";
    String cleanSummary =
        summary == null || summary.isBlank() ? "Harness 已结案" : Rules.clean(summary, 240);
    if (!downgradedFrom.isEmpty()
        && !evidenceSuffix.isBlank()
        && !cleanSummary.contains(evidenceSuffix)) {
      cleanSummary = Rules.clean(cleanSummary + evidenceSuffix, 300);
    }
    t.requestedOutcome = cleanOutcome;
    t.state = effectiveState;
    t.closedByOwner = callerOwner == null ? "" : callerOwner;
    t.closedGeneration = t.claimGeneration;
    t.closedSummary = cleanSummary;
    t.claimOwner = "";
    t.pendingVerification = false;
    t.pendingRequestId = "";
    t.updatedAt = System.currentTimeMillis();
    t.note = cleanSummary;

    Messages.ReceiptState receiptState = Messages.ReceiptState.SUPPRESSED;
    boolean finalSent = false;
    if (replyText != null && !replyText.isBlank() && !t.naturalReplySent) {
      String finalText = replyText;
      if (!downgradedFrom.isEmpty()
          && !evidenceSuffix.isBlank()
          && !finalText.contains(evidenceSuffix)) {
        finalText = finalText + evidenceSuffix;
      }
      receiptState =
          Messages.mentionReplyDetailed(
              t.name, finalText, MentionPolicy.ReplyPhase.FINAL, reportMode(), t.ackSent, true);
      t.naturalReplySent = true;
      finalSent = receiptState == Messages.ReceiptState.QUEUED_PUBLIC;
    }
    CompanionJournal.syncTask(Store.data.workJournal, t, Store.data.logisticsRecords, Store.scope());
    boolean persisted = Store.saveWorld();
    if (!persisted) Store.save();
    var out = new JsonObject();
    out.addProperty("work_id", t.id);
    out.addProperty("task_id", t.id);
    out.addProperty("state", t.state);
    if (!downgradedFrom.isEmpty()) out.addProperty("downgraded_from", downgradedFrom);
    out.addProperty("recipient", t.name);
    out.addProperty("claim_generation", t.claimGeneration);
    out.addProperty("verified_delivered", progress.verifiedDelivered);
    out.addProperty("target", progress.target);
    out.addProperty("remaining", progress.remaining);
    out.addProperty("uncertain", progress.uncertain);
    out.addProperty("final_reply_sent", finalSent);
    out.addProperty("receipt_state", receiptState.name());
    out.addProperty("persisted", persisted);
    out.addProperty("message", downgradedFrom.isEmpty() ? "多人任务已结案" : "已按已核实交付证据降级结案为 " + t.state);
    return out;
  }

  public static boolean tick() {
    if (mc().level == null) return false;
    if (++ticks % 10 == 0) {
      var stock = new LinkedHashMap<String, Integer>();
      for (var t : board().tasks)
        for (String id : t.requires.keySet()) stock.put(id, plainCount(id));
      if (CommunityBoard.wakeAvailable(
              board().tasks, mc().level.dimension().identifier().toString(), stock)
          > 0) Store.save();
    }
    boolean harness = Store.config.driver.equals("HARNESS");
    if (harness) {
      // Harness mode never auto-claims or promotes tasks inside game tick; consumers claim via claim_work.
      return false;
    }
    if (board().active() != null) return false;
    if (!Agent.task.isBlank() || mc().gui.screen() != null) {
      return false;
    }
    // Tasks still carrying an unverified in-flight action (pendingVerification) are never
    // auto-dispatched here; they need a real observation + explicit claim_work evidence.
    var t = board().nextAutoDispatchable(mc().level.dimension().identifier().toString());
    if (t == null) return false;
    if (!CompanionJournal.scopesMatch(t.worldScope, Store.scope())) return false;
    MentionPolicy.Role resolvedRole =
        MentionPolicy.resolveRole(
            Store.data.members,
            Store.data.revokedMembers,
            Store.config.owner,
            Store.config.trusted,
            t.sender,
            t.name);
    if (!MentionPolicy.canWork(resolvedRole)) {
      t.state = "CANCELLED";
      t.note = "成员授权已撤销";
      Store.save();
      return true;
    }
    if (t.pendingVerification) return false;
    t.requires.clear();
    // No fabricated evidence: never pass a static evidence ref nor verified=true from the tick.
    claimWork(t.id, "API", "API", false, "");
    dispatching = true;
    try {
      Agent.submitFromMention(t);
    } finally {
      dispatching = false;
    }
    return true;
  }

  private static void recordChatSigned(
      String worldScope, String uuid, String text, boolean signed) {
    if (uuid == null || uuid.isBlank()) return;
    chatSignatures.record(chatKey(worldScope, uuid), text, signed, System.currentTimeMillis());
  }

  private static String chatKey(String worldScope, String uuid) {
    return CompanionJournal.canonicalWorldScope(worldScope) + "|" + uuid;
  }

  /** Signature state of exactly the text this mention was built from (burst-aware). */
  private static boolean isMentionSigned(String worldScope, String uuid, String aggregateRaw) {
    if (uuid == null || uuid.isBlank()) return false;
    return chatSignatures.signedFor(
        chatKey(worldScope, uuid), aggregateRaw, System.currentTimeMillis());
  }

  public static boolean ackSent() {
    var t = board().active();
    return t != null && t.ackSent;
  }

  public static void markAckSent() {
    var t = board().active();
    if (t != null) t.ackSent = true;
  }

  public static void markNaturalReplySent() {
    var t = board().active();
    if (t != null) t.naturalReplySent = true;
  }

  public static String context() {
    var t = board().active();
    String handoff = CompanionJournal.handoffSummary(Store.data.workJournal, Store.scope(), 3);
    String base =
        t == null
            ? ""
            : "\n当前多人对话对象="
                + t.name
                + "（身份="
                + t.role
                + "，任务ID="
                + t.id
                + "，本世界默认交付地点="
                + (t.delivery.isBlank() ? "未设置，任务未指定时先查询或澄清" : t.delivery)
                + "）。若对方只是闲聊或提问，直接自然简短回复并结束；若需要动手且观察/评估可尝试，请先用简洁一句话回应对方（例如「好，我试试看，这就去！」）再调用工具；若确实做不到或缺权限，礼貌说明原因（所有工具失败与缺失条件不得编造）。";
    return handoff.isBlank() ? base : base + "\n" + handoff;
  }

  public static String reportMode() {
    var t = board().active();
    if (t == null) return Store.config.teamReport;
    var m = Store.data.members.stream().filter(x -> x.uuid.equals(t.sender)).findFirst();
    return CommunityReport.mode(m.map(x -> x.report).orElse("DEFAULT"), Store.config.teamReport);
  }

  public static String recipient() {
    var t = board().active();
    return t == null ? "" : t.name;
  }

  public static void result(String tool, String result) {
    var t = board().active();
    if (t != null
        && CapabilityCatalog.mutates(tool)
        && result != null
        && !result.startsWith("{")
        && !result.startsWith("[")) t.note = Rules.clean(result, 400);
  }

  public static void ended() {
    var t = board().active();
    if (t != null) {
      String mode = reportMode();
      t.state = t.requires.isEmpty() ? LogisticsRuntime.outcome(t) : "WAITING_MATERIALS";
      t.note = LogisticsRuntime.summary(t);
      if (t.note.isBlank()) t.note = "执行会话结束，业务结果以工具回执为准";
      t.claimOwner = "";
      t.updatedAt = System.currentTimeMillis();
      CompanionJournal.syncTask(Store.data.workJournal, t, Store.data.logisticsRecords, Store.scope());
      Store.save();
      if (!t.naturalReplySent || t.state.equals("WAITING_MATERIALS")) {
        Messages.teamReport(
            t.name,
            "任务 "
                + t.id
                + (t.state.equals("WAITING_MATERIALS") ? " 等待随身补给 " + t.requires + "：" : " 结案：")
                + t.note,
            mode);
      }
    }
  }

  private static int plainCount(String id) {
    int n = 0;
    for (int i = 0; i < 36; i++) {
      var s = mc().player.getInventory().getItem(i);
      if (!s.isEmpty()
          && !NeoItemCompat.hasTag(s)
          && net.minecraft.core.registries.BuiltInRegistries.ITEM
              .getKey(s.getItem())
              .toString()
              .equals(id)) n += s.getCount();
    }
    return n;
  }

  public static String waitFor(JsonObject required, String note) {
    var t = board().active();
    if (t == null) throw new IllegalArgumentException("没有活动多人目标");
    if (Agent.routine != null
        || Actions.job != null
        || Agent.session != null
        || Agent.production != null
        || Agent.resource != null
        || Agent.transport != null
        || Agent.restock != null
        || !Agent.pendingTool.isBlank()) throw new IllegalArgumentException("先结算当前子作业再挂起");
    var values = new LinkedHashMap<String, Integer>();
    for (var e : required.entrySet()) {
      if (!e.getKey().matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || values.size() >= 16)
        throw new IllegalArgumentException("需要1..16种普通注册ID");
      int n;
      try {
        n = e.getValue().getAsBigDecimal().intValueExact();
      } catch (Exception ex) {
        throw new IllegalArgumentException("需求必须是整数");
      }
      if (n < 1 || n > 256) throw new IllegalArgumentException("需求数量1..256");
      values.put(e.getKey(), n);
    }
    if (values.isEmpty()) throw new IllegalArgumentException("补给条件为空");
    t.requires = values;
    t.note = Rules.clean(note, 400);
    return "已记录补给条件；会话结束后挂起，材料到位只重新规划剩余目标，不重放原动作";
  }

  public static String finish(String id, String result) {
    var t = board().active();
    if (t == null || !t.id.equals(id)) throw new IllegalArgumentException("没有对应活动目标");
    if (Agent.routine != null
        || Agent.busy
        || Actions.job != null
        || Agent.session != null
        || Agent.production != null
        || Agent.resource != null
        || Agent.transport != null
        || Agent.restock != null
        || !Agent.pendingTool.isBlank())
      throw new IllegalArgumentException("先完成或停止当前子作业，不提前结束队列目标");
    String mode = reportMode();
    var progress = CompanionJournal.computeProgress(t.orders, Store.data.logisticsRecords);
    String state = LogisticsRuntime.outcome(t);
    if ("DONE".equals(state)
        && (progress.missingOrderCount > 0
            || (!progress.allStockCompleted
                && progress.linkedOrderCount > 0
                && progress.target > 0
                && progress.verifiedDelivered < progress.target))) {
      state = progress.verifiedDelivered > 0 ? "PARTIAL" : "BLOCKED";
    }
    t.state = state;
    t.closedByOwner = "API";
    t.closedGeneration = t.claimGeneration;
    t.note = LogisticsRuntime.summary(t) + "；规划者摘要：" + Rules.clean(result, 200);
    t.closedSummary = t.note;
    t.claimOwner = "";
    t.updatedAt = System.currentTimeMillis();
    CompanionJournal.syncTask(Store.data.workJournal, t, Store.data.logisticsRecords, Store.scope());
    Store.save();
    Messages.teamReport(t.name, "任务 " + t.id + " 结案：" + t.note, mode);
    return "队列目标已结案，不自动证明生产完成";
  }

  public static JsonObject journalView(JsonObject a) {
    CompanionJournal.syncAll(Store.data, Store.scope());
    String singleDate = Agent.str(a, "date", "");
    String dateFrom = singleDate.isBlank() ? Agent.str(a, "date_from", "") : singleDate;
    String dateTo = singleDate.isBlank() ? Agent.str(a, "date_to", "") : singleDate;
    String player = Agent.str(a, "player", "");
    String statusFilter = Agent.str(a, "status", "");
    int offset = a != null && a.has("offset") ? a.get("offset").getAsInt() : 0;
    int limit = a != null && a.has("limit") ? a.get("limit").getAsInt() : 10;
    return CompanionJournal.query(
        Store.data.workJournal,
        Store.scope(),
        dateFrom,
        dateTo,
        player,
        statusFilter,
        offset,
        limit);
  }

  public static JsonObject view() {
    return view(new JsonObject());
  }

  public static JsonObject view(JsonObject a) {
    var o = new JsonObject();
    o.addProperty("schema", 1);
    o.add("tasks", Store.GSON.toJsonTree(board().tasks));
    o.add("members", Store.GSON.toJsonTree(Store.data.members));
    o.addProperty("auto_replay_after_reconnect", false);
    o.add("work_journal", journalView(a));
    return o;
  }

  public static String human() {
    var b = new StringBuilder("多人任务队列（当前世界）\n");
    for (var t : board().tasks)
      b.append(t.id)
          .append(" · ")
          .append(t.name)
          .append(" · ")
          .append(t.state)
          .append(" · ")
          .append(t.text)
          .append('\n');
    return b.toString();
  }

  private CommunityTasks() {}
}
