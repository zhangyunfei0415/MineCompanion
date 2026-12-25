package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;

/**
 * World- and task-scoped bounded in-memory ledger of full raw tool receipts with valid JSON
 * paginated lookup so closed menus and compacted turns never lose authoritative execution evidence.
 */
public final class ToolResultLedger {
  public static final int MAX_SCOPES = 8;
  public static final int MAX_ENTRIES = 256;
  public static final int MAX_TOTAL_CHARS = 512_000;
  public static final int DEFAULT_PAGE_LIMIT = 800;
  public static final int MAX_RECEIPT_PAGE_JSON_CHARS = 3600;

  private static final Set<String> UNVERIFIED_STATUSES =
      Set.of(
          "unverified",
          "dispatched",
          "unknown",
          "interrupted_unknown_result",
          "rejected",
          "failed",
          "cancelled",
          "pending",
          "submitted",
          "position_changed",
          "state_matches");

  public record Receipt(
      String ref,
      String worldScope,
      String taskSessionId,
      String tool,
      String callId,
      String requestId,
      String jobId,
      String outcome,
      boolean mayMutate,
      boolean verifiedMutated,
      Long actual,
      Long missing,
      String rawResult,
      long recordedAt) {}

  public record ParsedMetrics(String requestId, String jobId, Long actual, Long missing) {}

  public record EvidenceSummary(String text, List<String> receiptRefs) {}

  private static final class ScopeStore {
    final Map<String, Receipt> byRef = new LinkedHashMap<>();
    int totalChars = 0;
  }

  private static final ToolResultLedger SHARED = new ToolResultLedger();

  public static ToolResultLedger shared() {
    return SHARED;
  }

  private final Map<String, ScopeStore> byScope = new LinkedHashMap<>();
  private long seq = 0;

  public synchronized String record(String tool, String callId, String rawResult) {
    return record("", "", tool, callId, rawResult);
  }

  public synchronized String record(
      String worldScope, String tool, String callId, String rawResult) {
    return record(worldScope, "", tool, callId, rawResult);
  }

  public synchronized String record(
      String worldScope, String taskSessionId, String tool, String callId, String rawResult) {
    return record(worldScope, taskSessionId, tool, callId, rawResult, null);
  }

  synchronized String record(
      String worldScope, String taskSessionId, String tool, String callId, String rawResult,
      JsonObject args) {
    String scope = normalizeScope(worldScope);
    String session = normalizeScope(taskSessionId);
    String cleanTool = tool == null ? "" : tool;
    String cleanCallId = callId == null ? "" : callId;
    String raw = rawResult == null ? "" : rawResult;

    JsonObject parsed = parseToolReceipt(cleanTool, raw);
    ParsedMetrics metrics = extractMetrics(raw, parsed);
    String outcome = extractOutcome(raw);
    boolean mayMutate = args == null ? CapabilityCatalog.mutates(cleanTool)
        : CapabilityCatalog.mutates(cleanTool, args);
    boolean verifiedMutated = isVerifiedMutated(mayMutate, outcome, parsed, metrics.actual());
    String ref = "rcpt_" + (++seq);

    if (raw.length() > MAX_TOTAL_CHARS / 2) {
      raw = raw.substring(0, MAX_TOTAL_CHARS / 2) + "\n...[ledger_truncated]";
    }

    if (!byScope.containsKey(scope) && byScope.size() >= MAX_SCOPES) {
      byScope.remove(byScope.keySet().iterator().next());
    }
    ScopeStore store = byScope.computeIfAbsent(scope, k -> new ScopeStore());
    Receipt r =
        new Receipt(
            ref,
            scope,
            session,
            cleanTool,
            cleanCallId,
            metrics.requestId(),
            metrics.jobId(),
            outcome,
            mayMutate,
            verifiedMutated,
            metrics.actual(),
            metrics.missing(),
            raw,
            System.currentTimeMillis());
    store.byRef.put(ref, r);
    store.totalChars += raw.length();

    while ((store.byRef.size() > MAX_ENTRIES || store.totalChars > MAX_TOTAL_CHARS)
        && !store.byRef.isEmpty()) {
      String oldestKey = store.byRef.keySet().iterator().next();
      Receipt removed = store.byRef.remove(oldestKey);
      if (removed != null) store.totalChars -= removed.rawResult().length();
    }
    return ref;
  }

  public synchronized Receipt lookup(String refOrId) {
    return lookup("", refOrId);
  }

  public synchronized Receipt lookup(String worldScope, String refOrId) {
    if (refOrId == null || refOrId.isBlank()) return null;
    ScopeStore store = byScope.get(normalizeScope(worldScope));
    if (store == null) return null;
    Receipt direct = store.byRef.get(refOrId);
    if (direct != null) return direct;
    List<Receipt> snapshot = new ArrayList<>(store.byRef.values());
    for (int i = snapshot.size() - 1; i >= 0; i--) {
      Receipt r = snapshot.get(i);
      if (refOrId.equals(r.callId())
          || (!r.requestId().isBlank() && refOrId.equals(r.requestId()))
          || (!r.jobId().isBlank() && refOrId.equals(r.jobId()))) {
        return r;
      }
    }
    return null;
  }

  public synchronized JsonObject receiptView(
      String worldScope, String refOrId, int offset, int limit) {
    Receipt r = lookup(worldScope, refOrId);
    if (r == null) return null;
    int rawLen = r.rawResult().length();
    int safeOffset = Math.max(0, Math.min(rawLen, offset));
    int safeLimit = Rules.bounded(limit <= 0 ? DEFAULT_PAGE_LIMIT : limit, 64, 4000);
    int maxEnd = Math.min(rawLen, safeOffset + safeLimit);
    if (safeOffset >= maxEnd) {
      return buildReceiptPageJson(r, safeOffset, maxEnd, safeLimit);
    }
    JsonObject fullCandidate = buildReceiptPageJson(r, safeOffset, maxEnd, safeLimit);
    if (fullCandidate.toString().length() <= MAX_RECEIPT_PAGE_JSON_CHARS) {
      return fullCandidate;
    }
    int lo = safeOffset;
    int hi = maxEnd;
    int bestEnd = safeOffset;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      int len = buildReceiptPageJson(r, safeOffset, mid, safeLimit).toString().length();
      if (len <= MAX_RECEIPT_PAGE_JSON_CHARS) {
        bestEnd = mid;
        lo = mid + 1;
      } else {
        hi = mid - 1;
      }
    }
    return buildReceiptPageJson(r, safeOffset, bestEnd, safeLimit);
  }

  static String trimToSerializedJsonChars(
      String text, int maxRawChars, int maxSerializedChars) {
    String cleaned = Rules.clean(text, maxRawChars);
    if (cleaned.isEmpty()) return "";
    if (new JsonPrimitive(cleaned).toString().length() <= maxSerializedChars) return cleaned;
    int lo = 0;
    int hi = cleaned.length();
    int best = 0;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      if (new JsonPrimitive(cleaned.substring(0, mid)).toString().length() <= maxSerializedChars) {
        best = mid;
        lo = mid + 1;
      } else {
        hi = mid - 1;
      }
    }
    if (best > 0 && Character.isHighSurrogate(cleaned.charAt(best - 1))) {
      best--;
    }
    return cleaned.substring(0, best);
  }

  private static JsonObject buildReceiptPageJson(
      Receipt r, int safeOffset, int end, int safeLimit) {
    int rawLen = r.rawResult().length();
    boolean hasMore = end < rawLen;
    String ref = trimToSerializedJsonChars(r.ref(), 64, 80);
    JsonObject out = new JsonObject();
    out.addProperty("source", "tool_result_ledger");
    out.addProperty("world_scope", trimToSerializedJsonChars(r.worldScope(), 120, 160));
    if (!r.taskSessionId().isBlank()) {
      out.addProperty("task_session_id", trimToSerializedJsonChars(r.taskSessionId(), 120, 160));
    }
    out.addProperty("receipt_ref", ref);
    out.addProperty("tool", trimToSerializedJsonChars(r.tool(), 80, 100));
    out.addProperty("call_id", trimToSerializedJsonChars(r.callId(), 120, 160));
    if (!r.requestId().isBlank()) {
      out.addProperty("request_id", trimToSerializedJsonChars(r.requestId(), 120, 160));
    }
    if (!r.jobId().isBlank()) {
      out.addProperty("job_id", trimToSerializedJsonChars(r.jobId(), 120, 160));
    }
    out.addProperty("outcome", trimToSerializedJsonChars(r.outcome(), 64, 80));
    out.addProperty("may_mutate", r.mayMutate());
    out.addProperty("verified_mutated", r.verifiedMutated());
    if (r.actual() != null) out.addProperty("actual", r.actual());
    if (r.missing() != null) out.addProperty("missing", r.missing());
    out.addProperty("raw_length", rawLen);
    out.addProperty("offset", safeOffset);
    out.addProperty("limit", safeLimit);
    out.addProperty("has_more", hasMore);
    out.addProperty("next_offset", hasMore ? end : -1);
    if (hasMore) {
      out.addProperty(
          "next_query_hint",
          trimToSerializedJsonChars(
              "task_result(task_id=\""
                  + ref
                  + "\", offset="
                  + end
                  + ", limit="
                  + safeLimit
                  + ")",
              160,
              180));
    }
    out.addProperty("raw_result", r.rawResult().substring(safeOffset, end));
    out.addProperty("replay_safe", false);
    if (end <= safeOffset) {
      for (String optionalKey :
          List.of(
              "world_scope",
              "task_session_id",
              "call_id",
              "request_id",
              "job_id",
              "tool",
              "outcome",
              "next_query_hint")) {
        if (out.toString().length() <= MAX_RECEIPT_PAGE_JSON_CHARS) break;
        out.remove(optionalKey);
      }
    }
    return out;
  }

  public synchronized JsonObject listReceipts(String worldScope, int offset, int limit) {
    ScopeStore store = byScope.get(normalizeScope(worldScope));
    List<Receipt> all = store == null ? List.of() : new ArrayList<>(store.byRef.values());
    Collections.reverse(all);
    int safeOffset = Math.max(0, offset);
    int safeLimit = Rules.bounded(limit <= 0 ? 20 : limit, 1, 40);
    JsonArray arr = new JsonArray();
    for (int i = safeOffset; i < all.size() && arr.size() < safeLimit; i++) {
      Receipt r = all.get(i);
      JsonObject item = new JsonObject();
      item.addProperty("receipt_ref", r.ref());
      item.addProperty("tool", r.tool());
      item.addProperty("call_id", r.callId());
      item.addProperty("outcome", r.outcome());
      item.addProperty("may_mutate", r.mayMutate());
      item.addProperty("verified_mutated", r.verifiedMutated());
      if (r.actual() != null) item.addProperty("actual", r.actual());
      if (r.missing() != null) item.addProperty("missing", r.missing());
      arr.add(item);
    }
    JsonObject out = new JsonObject();
    out.addProperty("source", "tool_result_ledger");
    out.addProperty("world_scope", normalizeScope(worldScope));
    out.addProperty("total", all.size());
    out.addProperty("offset", safeOffset);
    out.addProperty("limit", safeLimit);
    out.add("receipts", arr);
    return out;
  }

  public synchronized EvidenceSummary summarizeEvidence(
      String worldScope, Collection<String> refs) {
    return summarizeEvidence(worldScope, "", refs);
  }

  public synchronized EvidenceSummary summarizeEvidence(
      String worldScope, String taskSessionId, Collection<String> refs) {
    ScopeStore store = byScope.get(normalizeScope(worldScope));
    String session = normalizeScope(taskSessionId);
    if (store == null) {
      if (refs == null || refs.isEmpty()) return new EvidenceSummary("", List.of());
      return missingEvidence(refs);
    }
    StringBuilder b = new StringBuilder();
    List<String> outRefs = new ArrayList<>();
    Set<String> seenRefs = new LinkedHashSet<>();
    if (refs != null && !refs.isEmpty()) {
      for (String refOrId : refs) {
        if (refOrId == null || refOrId.isBlank()) continue;
        Receipt r = lookup(worldScope, refOrId);
        boolean sessionMatches =
            r != null
                && (session.isEmpty()
                    || r.taskSessionId().isEmpty()
                    || session.equals(r.taskSessionId()));
        if (sessionMatches) {
          if (seenRefs.add(r.ref())) {
            appendReceiptEvidence(b, r);
            outRefs.add(r.ref());
          }
        } else if (seenRefs.add(refOrId)) {
          if (!b.isEmpty()) b.append("；");
          b.append(refOrId).append("[证据缺失/未知，请按原任务或持久订单核对，禁止重放]");
          outRefs.add(refOrId);
        }
      }
      return new EvidenceSummary(b.toString(), List.copyOf(outRefs));
    }
    if (session.isEmpty()) {
      return new EvidenceSummary("", List.of());
    }
    for (Receipt r : store.byRef.values()) {
      if (session.equals(r.taskSessionId()) && seenRefs.add(r.ref())) {
        appendReceiptEvidence(b, r);
        outRefs.add(r.ref());
      }
    }
    return new EvidenceSummary(b.toString(), List.copyOf(outRefs));
  }

  private static EvidenceSummary missingEvidence(Collection<String> refs) {
    StringBuilder b = new StringBuilder();
    List<String> outRefs = new ArrayList<>();
    for (String id : refs) {
      if (id == null || id.isBlank() || outRefs.contains(id)) continue;
      if (!b.isEmpty()) b.append("；");
      b.append(id).append("[证据缺失/未知，请按原任务或持久订单核对，禁止重放]");
      outRefs.add(id);
    }
    return new EvidenceSummary(b.toString(), List.copyOf(outRefs));
  }

  private static void appendReceiptEvidence(StringBuilder b, Receipt r) {
    if (!b.isEmpty()) b.append("；");
    b.append(r.ref()).append('[').append(r.tool()).append(':').append(r.outcome());
    if (!r.jobId().isBlank()) b.append(", job=").append(r.jobId());
    if (r.actual() != null) b.append(", actual=").append(r.actual());
    if (r.missing() != null) b.append(", missing=").append(r.missing());
    b.append(", verified_mutated=").append(r.verifiedMutated());
    b.append(']');
  }

  public synchronized void clearScope(String worldScope) {
    byScope.remove(normalizeScope(worldScope));
  }

  public synchronized void clear() {
    byScope.clear();
  }

  public synchronized int size() {
    return byScope.values().stream().mapToInt(s -> s.byRef.size()).sum();
  }

  public synchronized int size(String worldScope) {
    ScopeStore store = byScope.get(normalizeScope(worldScope));
    return store == null ? 0 : store.byRef.size();
  }

  static ParsedMetrics extractMetrics(String raw, JsonObject parsed) {
    String reqId = extractJsonString(parsed, "request_id", "request");
    String jobId = extractJsonString(parsed, "job_id", "record_id", "id");
    Long actual = extractJsonLong(parsed, "actual", "completed_count", "transferred", "count");
    Long missing = extractJsonLong(parsed, "missing", "shortage", "remaining");
    return new ParsedMetrics(reqId, jobId, actual, missing);
  }

  static boolean isVerifiedMutated(boolean mayMutate, String outcome, JsonObject parsed) {
    Long actual = extractJsonLong(parsed, "actual", "completed_count", "transferred", "count");
    return isVerifiedMutated(mayMutate, outcome, parsed, actual);
  }

  static boolean isVerifiedMutated(
      boolean mayMutate, String outcome, JsonObject parsed, Long actual) {
    if (!mayMutate) return false;
    if (outcome == null
        || "failed".equals(outcome)
        || "cancelled".equals(outcome)
        || "observation".equals(outcome)
        || "reported_effect_unverified".equals(outcome)
        || "unknown".equals(outcome)) {
      return false;
    }
    if (parsed != null && parsed.has("status") && parsed.get("status").isJsonPrimitive()) {
      String rawStatus = parsed.get("status").getAsString().trim().toLowerCase(Locale.ROOT);
      if (UNVERIFIED_STATUSES.contains(rawStatus)) return false;
    }
    if (actual != null) {
      if (actual <= 0) return false;
      if (parsed != null
          && parsed.has("verified_mutated")
          && parsed.get("verified_mutated").isJsonPrimitive()
          && parsed.getAsJsonPrimitive("verified_mutated").isBoolean()) {
        return parsed.get("verified_mutated").getAsBoolean();
      }
      return true;
    }
    if ("partial".equals(outcome)) {
      return false;
    }
    if (parsed != null) {
      for (String k : List.of("verified_mutated", "mutated")) {
        if (parsed.has(k)
            && parsed.get(k).isJsonPrimitive()
            && parsed.getAsJsonPrimitive(k).isBoolean()) {
          return parsed.get(k).getAsBoolean();
        }
      }
    }
    return "verified".equals(outcome);
  }

  private static String normalizeScope(String worldScope) {
    return worldScope == null ? "" : worldScope;
  }

  private static String extractOutcome(String raw) {
    try {
      JsonObject desc = ActionOutcome.describe(raw);
      return desc.has("outcome") ? desc.get("outcome").getAsString() : "unknown";
    } catch (Exception e) {
      return "unknown";
    }
  }

  // Existing clients expect a localized prefix on construction results. Only this specific
  // tool's own checkpoint envelope may carry structured evidence after that prefix.
  static JsonObject parseToolReceipt(String tool, String raw) {
    if (raw == null || raw.startsWith("{")) return parseJsonObject(raw);
    if (!"blueprint_build".equals(tool) && !"blueprint_status".equals(tool)) return null;
    int index = raw.lastIndexOf("{\"checkpoint_schema\":2,");
    if (index < 0) return null;
    var parsed = parseJsonObject(raw.substring(index));
    return parsed != null && parsed.has("structure_verification") && parsed.has("state")
        && parsed.has("blueprint_sha256") ? parsed : null;
  }

  private static JsonObject parseJsonObject(String raw) {
    if (raw == null || !raw.startsWith("{")) return null;
    try {
      return JsonParser.parseString(raw).getAsJsonObject();
    } catch (Exception ignored) {
      return null;
    }
  }

  private static String extractJsonString(JsonObject obj, String... keys) {
    if (obj == null) return "";
    for (String k : keys) {
      if (obj.has(k) && obj.get(k).isJsonPrimitive()) {
        String v = obj.get(k).getAsString();
        if (!v.isBlank()) return v;
      }
    }
    return "";
  }

  private static Long extractJsonLong(JsonObject obj, String... keys) {
    if (obj == null) return null;
    for (String k : keys) {
      if (obj.has(k) && obj.get(k).isJsonPrimitive() && obj.getAsJsonPrimitive(k).isNumber()) {
        try {
          return obj.get(k).getAsBigDecimal().longValueExact();
        } catch (Exception ignored) {
        }
      }
    }
    return null;
  }

  public static String containerReceiptJson(
      boolean verified,
      boolean deposit,
      boolean reopened,
      boolean cursorAnomaly,
      int moved,
      int wanted,
      String item,
      String targetKey,
      String shortage) {
    return containerReceiptJson(
        verified, deposit, reopened, cursorAnomaly, moved, wanted, item, targetKey, shortage, -1, -1);
  }

  public static String containerReceiptJson(
      boolean verified,
      boolean deposit,
      boolean reopened,
      boolean cursorAnomaly,
      int moved,
      int wanted,
      String item,
      String targetKey,
      String shortage,
      int containerSlots,
      int containerEmpty) {
    int safeMoved = verified ? Math.max(0, moved) : 0;
    int safeWanted = Math.max(0, wanted);
    int missing = verified ? Math.max(0, safeWanted - safeMoved) : safeWanted;
    boolean fullSuccess = verified && safeMoved >= safeWanted;
    boolean containerFull = containerSlots > 0 && containerEmpty == 0;
    String status = !verified ? "unverified" : (fullSuccess ? "verified" : "partial");
    String summary =
        verified
            ? (fullSuccess ? "成功" : "部分完成")
                + "："
                + (reopened ? "已重新打开目标并取得服务器同步" : "流畅模式已用服务器槽位更新核对双方库存，无需重复开箱")
                + "，核实"
                + (deposit ? "存入" : "取出")
                + safeMoved
                + "/"
                + safeWanted
                + " 个 "
                + (item == null ? "" : item)
                + (containerSlots >= 0
                    ? (containerFull
                        ? "；容器已满（剩余空槽 0/" + containerSlots + "）"
                        : "；容器剩余空槽 " + containerEmpty + "/" + containerSlots)
                    : "")
                + (!fullSuccess && shortage != null && !shortage.isBlank() ? "；" + shortage : "")
            : cursorAnomaly
                ? "失败：[CURSOR_ANOMALY] 批次归还时源槽位已被其他物品占用，鼠标物品未按计划归位；双方库存不确定，请核对。不会继续重试点击。"
                : "失败：重新打开后的双方库存与计划不符；可能有部分转移或其他玩家同时操作，请核对。不会继续重试点击。";
    JsonObject out = new JsonObject();
    out.addProperty("source", "container_job");
    out.addProperty("status", status);
    out.addProperty("business_success", fullSuccess);
    out.addProperty("verified", verified);
    out.addProperty("deposit", deposit);
    out.addProperty("item", item == null ? "" : item);
    out.addProperty("target_key", targetKey == null ? "" : targetKey);
    out.addProperty("actual", safeMoved);
    out.addProperty("target", safeWanted);
    out.addProperty("missing", missing);
    if (containerSlots >= 0) {
      out.addProperty("container_slots", containerSlots);
      out.addProperty("container_empty", containerEmpty);
      out.addProperty("container_full", containerFull);
    }
    if (!fullSuccess) {
      out.addProperty(
          "reason_code",
          cursorAnomaly
              ? "CURSOR_ANOMALY"
              : (!verified
                  ? "TRANSFER_UNVERIFIED"
                  : (deposit && containerFull ? "CONTAINER_FULL" : "PARTIAL_TRANSFER")));
    }
    out.addProperty("summary", summary);
    return out.toString();
  }
}
