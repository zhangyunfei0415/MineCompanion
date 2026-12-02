package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

/**
 * Persistent cross-driver work journal backed by {@link CommunityBoard.Task} and verified {@link
 * LogisticsRecord} receipts. Never infers delivered counts from chest stock deltas.
 */
public final class CompanionJournal {
  private static final int MAX_ENTRIES = 256;
  private static final Set<String> TERMINAL_STATES =
      Set.of("COMPLETED", "COMPLETE", "DONE", "ENDED", "FAILED", "CANCELLED");

  public static String canonicalWorldScope(String scope) {
    if (scope == null) return "";
    String clean = scope.trim();
    if (clean.isEmpty()) return "";
    int pipe = clean.indexOf('|');
    return pipe >= 0 ? clean.substring(0, pipe).trim() : clean;
  }

  public static boolean scopesMatch(String entryScope, String queryScope) {
    String a = canonicalWorldScope(entryScope);
    String b = canonicalWorldScope(queryScope);
    return a.isEmpty() || b.isEmpty() || a.equals(b);
  }

  public static final class ProgressSnapshot {
    public int target;
    public int verifiedDelivered;
    public int fetched;
    public int produced;
    public int remaining;
    public boolean uncertain;
    public int linkedOrderCount;
    public int missingOrderCount;
    public boolean allOrdersStock;
    public boolean allStockCompleted;
    public List<String> orderIds = new ArrayList<>();
    public String summaryText = "";

    public JsonObject toJson() {
      var o = new JsonObject();
      o.addProperty("target", target);
      o.addProperty("verified_delivered", verifiedDelivered);
      o.addProperty("fetched", fetched);
      o.addProperty("produced", produced);
      o.addProperty("remaining", remaining);
      o.addProperty("uncertain", uncertain);
      o.addProperty("linked_orders", linkedOrderCount);
      o.addProperty("missing_orders", missingOrderCount);
      o.addProperty("all_orders_stock", allOrdersStock);
      o.addProperty("all_stock_completed", allStockCompleted);
      var arr = new JsonArray();
      for (String id : orderIds) arr.add(id);
      o.add("order_ids", arr);
      o.addProperty("summary", summaryText);
      return o;
    }
  }

  public static final class WorkEntry {
    public String workId = "";
    public String scope = "";
    public String dateKey = "";
    public List<String> activeDates = new ArrayList<>();
    public String playerUuid = "";
    public String playerName = "";
    public String role = "MEMBER";
    public String rawRequest = "";
    public String targetPlace = "";
    public String dimension = "";
    public String state = "WAITING";
    public String lastDriver = "";
    public String claimOwner = "";
    public long claimGeneration;
    public boolean initiator;
    public boolean ackSent;
    public boolean naturalReplySent;
    public boolean pendingVerification;
    public String pendingRequestId = "";
    public List<String> orders = new ArrayList<>();
    public ProgressSnapshot progress = new ProgressSnapshot();
    public String lastVerifiedSummary = "";
    public String note = "";
    public String sourceEventId = "";
    public long createdAt;
    public long updatedAt;

    public JsonObject toJson() {
      var o = new JsonObject();
      o.addProperty("work_id", workId);
      o.addProperty("scope", scope);
      o.addProperty("date_key", dateKey);
      var dates = new JsonArray();
      for (String d : activeDates) dates.add(d);
      o.add("active_dates", dates);
      o.addProperty("player_uuid", playerUuid);
      o.addProperty("player_name", playerName);
      o.addProperty("role", role);
      o.addProperty("raw_request", Rules.clean(rawRequest, 240));
      o.addProperty("target_place", targetPlace);
      o.addProperty("dimension", dimension);
      o.addProperty("state", state);
      o.addProperty("last_driver", lastDriver);
      o.addProperty("claim_owner", claimOwner);
      o.addProperty("claim_generation", claimGeneration);
      o.addProperty("initiator", initiator);
      o.addProperty("ack_sent", ackSent);
      o.addProperty("natural_reply_sent", naturalReplySent);
      o.addProperty("pending_verification", pendingVerification);
      if (pendingRequestId != null && !pendingRequestId.isBlank()) {
        o.addProperty("pending_request_id", pendingRequestId);
      }
      o.add("progress", (progress == null ? new ProgressSnapshot() : progress).toJson());
      o.addProperty("last_verified_summary", Rules.clean(lastVerifiedSummary, 240));
      o.addProperty("note", Rules.clean(note, 240));
      if (sourceEventId != null && !sourceEventId.isBlank()) {
        o.addProperty("source_event_id", sourceEventId);
      }
      o.addProperty("created_at", createdAt);
      o.addProperty("updated_at", updatedAt);
      return o;
    }
  }

  public static final class Ledger {
    public int schema = 1;
    public Map<String, WorkEntry> entries = new LinkedHashMap<>();
    public String latestMentionId = "";

    public void normalize() {
      if (entries == null) entries = new LinkedHashMap<>();
      entries.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
      for (var e : entries.values()) {
        if (e.scope != null && e.scope.indexOf('|') >= 0) {
          String rawScope = e.scope.trim();
          int pipe = rawScope.indexOf('|');
          e.scope = canonicalWorldScope(rawScope);
          String dimSuffix = rawScope.substring(pipe + 1).trim();
          if ((e.dimension == null || e.dimension.isBlank()) && !dimSuffix.isBlank()) {
            e.dimension = dimSuffix;
          }
        } else {
          e.scope = canonicalWorldScope(e.scope);
        }
        if (e.activeDates == null) e.activeDates = new ArrayList<>();
        if (e.orders == null) e.orders = new ArrayList<>();
        if (e.progress == null) e.progress = new ProgressSnapshot();
        if (e.progress.orderIds == null) e.progress.orderIds = new ArrayList<>();
        if (e.dateKey == null || e.dateKey.isBlank()) {
          e.dateKey = e.createdAt > 0 ? CompanionJournal.dateKey(e.createdAt) : "";
        }
        if (!e.dateKey.isBlank() && !e.activeDates.contains(e.dateKey)) {
          e.activeDates.add(0, e.dateKey);
        }
        if (e.claimOwner == null) e.claimOwner = "";
        if (e.lastDriver == null) e.lastDriver = "";
        if (e.pendingRequestId == null) e.pendingRequestId = "";
        if (e.lastVerifiedSummary == null) e.lastVerifiedSummary = "";
        if (e.note == null) e.note = "";
        if (e.sourceEventId == null) e.sourceEventId = "";
      }
      if (latestMentionId == null) latestMentionId = "";
      while (entries.size() > MAX_ENTRIES) {
        String victim =
            entries.entrySet().stream()
                .filter(e -> TERMINAL_STATES.contains(e.getValue().state))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
        if (victim == null) break;
        entries.remove(victim);
      }
    }
  }

  private CompanionJournal() {}

  public static String dateKey(long epochMs) {
    long ts = epochMs > 0 ? epochMs : System.currentTimeMillis();
    return Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).toLocalDate().toString();
  }

  /**
   * Computes exact verified progress across all linked orders and their {@code continuedBy}
   * chains using cycle-safe visited tracking so resumed orders are never double-counted.
   */
  public static ProgressSnapshot computeProgress(
      Collection<String> orderIds, Map<String, LogisticsRecord> records) {
    ProgressSnapshot snap = new ProgressSnapshot();
    if (orderIds == null || orderIds.isEmpty()) {
      return snap;
    }
    Set<String> visited = new LinkedHashSet<>();
    Deque<String> queue = new ArrayDeque<>();
    for (String id : orderIds) {
      if (id != null && !id.isBlank() && visited.add(id)) {
        queue.add(id);
      }
    }
    Set<String> continuedIds = new HashSet<>();
    List<LogisticsRecord> resolved = new ArrayList<>();
    int missingCount = 0;
    boolean anyUncertain = false;
    while (!queue.isEmpty()) {
      String id = queue.poll();
      LogisticsRecord r = records == null ? null : records.get(id);
      if (r == null) {
        missingCount++;
        anyUncertain = true;
        continue;
      }
      resolved.add(r);
      snap.orderIds.add(id);
      if (r.continuedBy != null && !r.continuedBy.isBlank()) {
        continuedIds.add(r.continuedBy);
        if (visited.add(r.continuedBy)) {
          queue.add(r.continuedBy);
        }
      }
    }
    int totalTarget = 0;
    int totalDelivered = 0;
    int totalFetched = 0;
    int totalProduced = 0;
    boolean allStock = !resolved.isEmpty();
    boolean allStockDone = !resolved.isEmpty();
    StringBuilder sb = new StringBuilder();
    for (LogisticsRecord r : resolved) {
      totalDelivered += Math.max(0, r.delivered);
      totalFetched += Math.max(0, r.fetched);
      totalProduced += Math.max(0, r.produced);
      anyUncertain |= r.uncertain;
      boolean isStock =
          r.plan != null && r.plan.has("kind") && "stock".equals(r.plan.get("kind").getAsString());
      allStock &= isStock;
      allStockDone &= isStock && "COMPLETE".equals(r.state) && !r.uncertain;
      if (!continuedIds.contains(r.id)) {
        totalTarget += Math.max(0, r.target);
      }
      if (sb.length() < 180) {
        if (sb.length() > 0) sb.append("；");
        sb.append(r.summary());
      }
    }
    if (totalTarget == 0 && !resolved.isEmpty()) {
      totalTarget = Math.max(0, resolved.get(0).target);
    }
    snap.target = totalTarget;
    snap.verifiedDelivered = totalDelivered;
    snap.fetched = totalFetched;
    snap.produced = totalProduced;
    snap.remaining = Math.max(0, totalTarget - totalDelivered);
    snap.uncertain = anyUncertain;
    snap.linkedOrderCount = resolved.size();
    snap.missingOrderCount = missingCount;
    snap.allOrdersStock = !resolved.isEmpty() && allStock && missingCount == 0;
    snap.allStockCompleted = !resolved.isEmpty() && allStockDone && missingCount == 0;
    snap.summaryText = Rules.clean(sb.toString(), 240);
    return snap;
  }

  public static WorkEntry syncTask(
      Ledger ledger,
      CommunityBoard.Task t,
      Map<String, LogisticsRecord> records,
      String fallbackScope) {
    if (ledger == null || t == null || t.id == null || t.id.isBlank()) return null;
    ledger.normalize();
    WorkEntry e = ledger.entries.computeIfAbsent(t.id, k -> new WorkEntry());
    e.workId = t.id;
    String rawScope = (t.worldScope != null && !t.worldScope.isBlank()) ? t.worldScope : safe(fallbackScope);
    String canonicalScope = canonicalWorldScope(rawScope);
    if (t.worldScope != null && !t.worldScope.equals(canonicalScope)) {
      t.worldScope = canonicalScope;
    }
    e.scope = canonicalScope;
    if (t.dateKey == null || t.dateKey.isBlank()) {
      t.dateKey = dateKey(t.created);
    }
    e.dateKey = t.dateKey;
    if (t.activeDates == null) t.activeDates = new ArrayList<>();
    if (!t.dateKey.isBlank() && !t.activeDates.contains(t.dateKey)) {
      t.activeDates.add(0, t.dateKey);
    }
    e.activeDates = new ArrayList<>(t.activeDates);
    e.playerUuid = safe(t.sender);
    e.playerName = safe(t.name);
    e.role = safe(t.role).isEmpty() ? "MEMBER" : t.role;
    e.rawRequest = safe(t.text);
    e.targetPlace = !safe(t.targetPlace).isEmpty() ? t.targetPlace : safe(t.delivery);
    e.dimension = safe(t.dimension);
    e.state = safe(t.state).isEmpty() ? "WAITING" : t.state;
    e.lastDriver = safe(t.lastDriver);
    e.claimOwner = safe(t.claimOwner);
    e.claimGeneration = t.claimGeneration;
    e.initiator = !safe(t.mentionId).isEmpty() || !safe(t.sender).isEmpty();
    e.ackSent = t.ackSent;
    e.naturalReplySent = t.naturalReplySent;
    e.pendingVerification = t.pendingVerification;
    e.pendingRequestId = safe(t.pendingRequestId);
    e.orders = t.orders == null ? new ArrayList<>() : new ArrayList<>(t.orders);
    e.progress = computeProgress(e.orders, records);
    if (!e.progress.summaryText.isBlank()) {
      e.lastVerifiedSummary = e.progress.summaryText;
      t.lastVerifiedSummary = e.progress.summaryText;
    } else if (t.lastVerifiedSummary != null && !t.lastVerifiedSummary.isBlank()) {
      e.lastVerifiedSummary = t.lastVerifiedSummary;
    }
    e.note = safe(t.note);
    e.sourceEventId = safe(t.sourceEventId);
    e.createdAt = t.created;
    e.updatedAt = t.updatedAt > 0 ? t.updatedAt : t.created;
    if (t.mentionId != null && !t.mentionId.isBlank()) {
      ledger.latestMentionId = t.mentionId;
    }
    return e;
  }

  public static void syncAll(Store.Data data, String scope) {
    if (data == null) return;
    if (data.workJournal == null) data.workJournal = new Ledger();
    if (data.community != null && data.community.tasks != null) {
      for (CommunityBoard.Task t : data.community.tasks) {
        syncTask(data.workJournal, t, data.logisticsRecords, scope);
      }
    }
    data.workJournal.normalize();
  }

  public static JsonObject claimWork(
      CommunityBoard board,
      Ledger ledger,
      Map<String, LogisticsRecord> records,
      String scope,
      String workId,
      String callerOwner,
      String driver,
      long now) {
    return claimWork(board, ledger, records, scope, workId, callerOwner, driver, false, now);
  }

  public static JsonObject claimWork(
      CommunityBoard board,
      Ledger ledger,
      Map<String, LogisticsRecord> records,
      String scope,
      String workId,
      String callerOwner,
      String driver,
      boolean verified,
      long now) {
    return claimWork(board, ledger, records, scope, workId, callerOwner, driver, verified, "", now);
  }

  public static JsonObject claimWork(
      CommunityBoard board,
      Ledger ledger,
      Map<String, LogisticsRecord> records,
      String scope,
      String workId,
      String callerOwner,
      String driver,
      boolean verified,
      String evidenceRef,
      long now) {
    if (board == null) throw new IllegalArgumentException("[WORK_BOARD_MISSING] 任务队列未就绪");
    long gen = board.claim(workId, callerOwner, driver, verified, evidenceRef, now);
    CommunityBoard.Task t = board.byId(workId);
    WorkEntry entry = syncTask(ledger, t, records, scope);
    var out = new JsonObject();
    out.addProperty("work_id", t.id);
    out.addProperty("claim_owner", t.claimOwner);
    out.addProperty("claim_generation", gen);
    out.addProperty("driver", driver);
    out.addProperty("state", t.state);
    if (t.verifiedRef != null && !t.verifiedRef.isBlank()) {
      out.addProperty("verified_ref", t.verifiedRef);
    }
    if (entry != null) out.add("work", entry.toJson());
    return out;
  }

  public static void handoffDriver(
      CommunityBoard board,
      Ledger ledger,
      Map<String, LogisticsRecord> records,
      String scope,
      String fromDriver,
      String toDriver,
      String reason,
      boolean pendingVerification,
      String pendingRequestId,
      long now) {
    if (board == null) return;
    board.releaseClaimsForHandoff(fromDriver, reason, pendingVerification, pendingRequestId, now);
    if (ledger != null) {
      for (CommunityBoard.Task t : board.tasks) {
        syncTask(ledger, t, records, scope);
      }
      ledger.normalize();
    }
  }

  public static JsonObject query(
      Ledger ledger,
      String scope,
      String dateFrom,
      String dateTo,
      String player,
      String statusFilter,
      int offset,
      int limit) {
    var o = new JsonObject();
    if (ledger == null) {
      o.add("entries", new JsonArray());
      o.addProperty("total", 0);
      o.addProperty("offset", 0);
      o.addProperty("limit", 10);
      o.addProperty("has_more", false);
      o.addProperty("handoff_summary", "");
      return o;
    }
    ledger.normalize();
    String cleanFrom = safe(dateFrom);
    String cleanTo = safe(dateTo);
    String cleanPlayer = safe(player).toLowerCase(Locale.ROOT);
    String cleanStatus = safe(statusFilter).toUpperCase(Locale.ROOT);
    int safeOffset = Math.max(0, offset);
    int safeLimit = Rules.bounded(limit <= 0 ? 10 : limit, 1, 20);

    List<WorkEntry> matched = new ArrayList<>();
    List<WorkEntry> all = new ArrayList<>(ledger.entries.values());
    Collections.reverse(all);
    for (WorkEntry e : all) {
      if (!scopesMatch(e.scope, scope)) continue;
      if (!matchesDateRange(e, cleanFrom, cleanTo)) continue;
      if (!cleanPlayer.isEmpty()
          && !safe(e.playerName).toLowerCase(Locale.ROOT).contains(cleanPlayer)
          && !safe(e.playerUuid).toLowerCase(Locale.ROOT).contains(cleanPlayer)) continue;
      if (!cleanStatus.isEmpty() && !cleanStatus.equals(safe(e.state).toUpperCase(Locale.ROOT))) {
        continue;
      }
      matched.add(e);
    }
    var arr = new JsonArray();
    matched.stream().skip(safeOffset).limit(safeLimit).forEach(e -> arr.add(e.toJson()));
    o.add("entries", arr);
    o.addProperty("total", matched.size());
    o.addProperty("offset", safeOffset);
    o.addProperty("limit", safeLimit);
    o.addProperty("has_more", safeOffset + arr.size() < matched.size());
    o.addProperty("handoff_summary", handoffSummary(ledger, scope, 3));
    return o;
  }

  public static String handoffSummary(Ledger ledger, String scope, int maxItems) {
    if (ledger == null || ledger.entries.isEmpty()) return "";
    List<WorkEntry> candidates = new ArrayList<>();
    List<WorkEntry> reversed = new ArrayList<>(ledger.entries.values());
    Collections.reverse(reversed);
    for (WorkEntry e : reversed) {
      if (!scopesMatch(e.scope, scope)) continue;
      if (!TERMINAL_STATES.contains(safe(e.state).toUpperCase(Locale.ROOT))
          || e.pendingVerification) {
        candidates.add(e);
        if (candidates.size() >= Math.max(1, maxItems)) break;
      }
    }
    if (candidates.isEmpty()) return "";
    var sb = new StringBuilder("[交接账本摘要]");
    for (WorkEntry e : candidates) {
      ProgressSnapshot p = e.progress == null ? new ProgressSnapshot() : e.progress;
      sb.append(" work_id=").append(e.workId);
      sb.append(" 发起人=").append(e.playerName);
      sb.append(" 状态=").append(e.state);
      if (!e.claimOwner.isBlank()) sb.append(" 认领=").append(e.claimOwner);
      if (p.target > 0 || p.verifiedDelivered > 0) {
        sb.append(" 已核实交付=").append(p.verifiedDelivered).append("/").append(p.target);
        sb.append(" 剩余=").append(p.remaining);
      }
      if (e.pendingVerification) {
        sb.append(" [待核实前序在途动作，先observe/logistics_status核实，不得凭箱内存量差推定完成]");
      }
      if (!e.note.isBlank()) sb.append(" 备注=").append(Rules.clean(e.note, 80));
      sb.append("；");
    }
    return sb.toString();
  }

  private static boolean matchesDateRange(WorkEntry e, String from, String to) {
    if (from.isEmpty() && to.isEmpty()) return true;
    List<String> dates = new ArrayList<>();
    if (!safe(e.dateKey).isEmpty()) dates.add(e.dateKey);
    if (e.activeDates != null) {
      for (String d : e.activeDates) if (!safe(d).isEmpty() && !dates.contains(d)) dates.add(d);
    }
    for (String d : dates) {
      boolean afterFrom = from.isEmpty() || d.compareTo(from) >= 0;
      boolean beforeTo = to.isEmpty() || d.compareTo(to) <= 0;
      if (afterFrom && beforeTo) return true;
    }
    return false;
  }

  private static String safe(String s) {
    return s == null ? "" : s.trim();
  }
}
