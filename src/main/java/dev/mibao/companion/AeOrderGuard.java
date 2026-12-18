package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;

/** Matches unresolved AE orders without relying on menu, terminal, call ID or inventory counts. */
final class AeOrderGuard {
  static final String KEY = "ae_order:";

  enum ConflictKind {
    NONE,
    SAME_TARGET_PENDING,
    UNCERTAIN_LEGACY_RECORD,
    TARGET_MISSING,
    TARGET_UNPROVEN_IN_PLAN,
    PLAN_INCOMPLETE,
    PLAN_TRUNCATED,
    UNBOUND_CONFIRM_MENU
  }

  record RequestedTarget(
      String fingerprint,
      long requestedCount,
      String source,
      String worldScope,
      String dimension,
      String taskId,
      int amountMenuId,
      int confirmMenuId,
      boolean boundToConfirmMenu) {}

  record Decision(
      boolean allowed,
      ConflictKind conflictKind,
      String reasonCode,
      String targetFingerprint,
      long requestedCount,
      String targetSource,
      boolean boundToConfirmMenu,
      List<String> knownCandidates,
      List<String> unknownNonItemKinds,
      List<String> sharedIntermediates,
      boolean planComplete,
      JsonObject conflictRecord,
      String conflictShortId,
      String nextAction) {
    JsonObject toJson() {
      var out = new JsonObject();
      out.addProperty("allowed", allowed);
      out.addProperty("conflict_kind", conflictKind.name());
      if (!reasonCode.isBlank()) out.addProperty("reason_code", reasonCode);
      if (!targetFingerprint.isBlank()) out.addProperty("target_fingerprint", targetFingerprint);
      if (requestedCount > 0) out.addProperty("requested_count", requestedCount);
      if (!targetSource.isBlank()) out.addProperty("target_source", targetSource);
      out.addProperty("bound_to_confirm_menu", boundToConfirmMenu);
      out.addProperty("plan_complete", planComplete);
      out.add("known_candidates", toArray(knownCandidates));
      out.add("unknown_non_item_kinds", toArray(unknownNonItemKinds));
      if (!sharedIntermediates.isEmpty()) out.add("shared_intermediates", toArray(sharedIntermediates));
      if (!conflictShortId.isBlank()) out.addProperty("blocked_by", conflictShortId);
      if (!nextAction.isBlank()) out.addProperty("next_action", nextAction);
      return out;
    }
  }

  static RequestedTarget boundTarget(
      JsonObject requested,
      String source,
      String worldScope,
      String dimension,
      String taskId,
      int amountMenuId,
      int confirmMenuId,
      boolean boundToConfirmMenu) {
    if (requested == null) {
      return new RequestedTarget(
          "", 0, source == null ? "" : source, nvl(worldScope), nvl(dimension), nvl(taskId),
          amountMenuId, confirmMenuId, false);
    }
    String fp = str(requested, "fingerprint");
    long count = longVal(requested, "requested", longVal(requested, "amount", 0));
    return new RequestedTarget(
        fp,
        count,
        source == null ? "craft_amount_menu" : source,
        nvl(worldScope),
        nvl(dimension),
        nvl(taskId),
        amountMenuId,
        confirmMenuId,
        boundToConfirmMenu && !fp.isBlank() && count > 0);
  }

  static Decision evaluate(
      RequestedTarget requested, JsonObject confirmation, Map<String, JsonObject> ledger) {
    if (confirmation == null
        || !confirmation.has("plan")
        || !confirmation.get("plan").isJsonArray()) {
      return new Decision(
          false,
          ConflictKind.PLAN_INCOMPLETE,
          "AE_PLAN_INCOMPLETE",
          requested == null ? "" : nvl(requested.fingerprint()),
          requested == null ? 0 : requested.requestedCount(),
          requested == null ? "" : nvl(requested.source()),
          requested != null && requested.boundToConfirmMenu(),
          List.of(),
          List.of(),
          List.of(),
          false,
          null,
          "",
          "重新读取确认页并确认计划已同步");
    }
    var plan = confirmation.getAsJsonArray("plan");
    boolean truncated =
        bool(confirmation, "plan_truncated")
            || longVal(confirmation, "plan_entries_omitted", 0) > 0
            || plan.size() > 1024;
    if (truncated) {
      return new Decision(
          false,
          ConflictKind.PLAN_TRUNCATED,
          "AE_PLAN_TRUNCATED",
          requested == null ? "" : nvl(requested.fingerprint()),
          requested == null ? 0 : requested.requestedCount(),
          requested == null ? "" : nvl(requested.source()),
          requested != null && requested.boundToConfirmMenu(),
          List.of(),
          List.of(),
          List.of(),
          false,
          null,
          "",
          "计划条目被截断或超过1024条，重新完整观察确认页");
    }

    var known = new TreeSet<String>();
    var unknownKinds = new TreeSet<String>();
    for (var element : plan) {
      if (!element.isJsonObject()) {
        unknownKinds.add("invalid_row");
        continue;
      }
      var row = element.getAsJsonObject();
      if (longVal(row, "craft", 0) <= 0) continue;
      boolean exactSupported =
          !row.has("exact_item_comparison_supported") || bool(row, "exact_item_comparison_supported");
      String fp = str(row, "fingerprint");
      if (exactSupported && !fp.isBlank()) {
        known.add(fp);
      } else {
        String kind = str(row, "kind");
        unknownKinds.add(kind.isBlank() ? "non_item" : kind);
      }
    }

    List<String> knownList = List.copyOf(known);
    List<String> unknownList = List.copyOf(unknownKinds);
    String reqFp = requested == null ? "" : nvl(requested.fingerprint());
    long reqCount = requested == null ? 0 : requested.requestedCount();
    String reqSource = requested == null ? "" : nvl(requested.source());
    boolean bound = requested != null && requested.boundToConfirmMenu();

    // Check legacy uncertain records lacking products regardless, so any diagnostic pinpoints them.
    PendingMatch pendingMatch = matchPendingLedger(ledger, reqFp, known);

    if (requested == null || !bound || reqFp.isBlank() || reqCount <= 0) {
      if (pendingMatch.unknownRecord() != null) {
        return new Decision(
            false,
            ConflictKind.UNCERTAIN_LEGACY_RECORD,
            "AE_PENDING_UNKNOWN_PRODUCTS",
            reqFp,
            reqCount,
            reqSource,
            bound,
            knownList,
            unknownList,
            List.of(),
            true,
            pendingMatch.unknownRecord(),
            shortOperation(pendingMatch.unknownRecord()),
            "存在缺少产物指纹的旧 AE 待核实订单，请先在 F8「待核实订单与物料」核实原单 "
                + shortOperation(pendingMatch.unknownRecord()));
      }
      ConflictKind kind =
          requested == null || reqFp.isBlank() || reqCount <= 0
              ? ConflictKind.TARGET_MISSING
              : ConflictKind.UNBOUND_CONFIRM_MENU;
      return new Decision(
          false,
          kind,
          "AE_TARGET_UNPROVEN",
          reqFp,
          reqCount,
          reqSource,
          bound,
          knownList,
          unknownList,
          List.of(),
          true,
          pendingMatch.sameTargetRecord(),
          shortOperation(pendingMatch.sameTargetRecord()),
          "当前确认页缺少从数量页连续绑定的目标物品或数量，请重新从数量页发起计划并观察确认页");
    }

    if (!known.contains(reqFp)) {
      return new Decision(
          false,
          ConflictKind.TARGET_UNPROVEN_IN_PLAN,
          "AE_TARGET_UNPROVEN",
          reqFp,
          reqCount,
          reqSource,
          true,
          knownList,
          unknownList,
          List.of(),
          true,
          null,
          "",
          "确认页正产出计划未包含精确目标指纹，可能已换页或配方变化；请重新发起计划并读取确认页");
    }

    if (pendingMatch.sameTargetRecord() != null) {
      String shortId = shortOperation(pendingMatch.sameTargetRecord());
      return new Decision(
          false,
          ConflictKind.SAME_TARGET_PENDING,
          "AE_ORDER_CONFLICT",
          reqFp,
          reqCount,
          reqSource,
          true,
          knownList,
          unknownList,
          pendingMatch.sharedIntermediates(),
          true,
          pendingMatch.sameTargetRecord(),
          shortId,
          "相同目标已有待核实原单 " + shortId + "，禁止重复下单；请核对 AE CPU/库存或按 F8 在「待核实订单与物料」处理");
    }

    if (pendingMatch.unknownRecord() != null) {
      String shortId = shortOperation(pendingMatch.unknownRecord());
      return new Decision(
          false,
          ConflictKind.UNCERTAIN_LEGACY_RECORD,
          "AE_PENDING_UNKNOWN_PRODUCTS",
          reqFp,
          reqCount,
          reqSource,
          true,
          knownList,
          unknownList,
          pendingMatch.sharedIntermediates(),
          true,
          pendingMatch.unknownRecord(),
          shortId,
          "旧 AE 订单 " + shortId + " 缺少产物指纹，无法证明互不重叠；请先在 F8「待核实订单与物料」核实");
    }

    return new Decision(
        true,
        ConflictKind.NONE,
        "",
        reqFp,
        reqCount,
        reqSource,
        true,
        knownList,
        unknownList,
        pendingMatch.sharedIntermediates(),
        true,
        null,
        "",
        "");
  }

  private record PendingMatch(
      JsonObject sameTargetRecord, JsonObject unknownRecord, List<String> sharedIntermediates) {}

  private static PendingMatch matchPendingLedger(
      Map<String, JsonObject> ledger, String targetFingerprint, Set<String> knownCandidates) {
    if (ledger == null || ledger.isEmpty()) return new PendingMatch(null, null, List.of());
    JsonObject sameTarget = null;
    JsonObject unknown = null;
    var shared = new TreeSet<String>();
    for (var entry : ledger.entrySet()) {
      String key = entry.getKey();
      JsonObject record = entry.getValue();
      if (key == null || record == null || !key.contains("|" + KEY) || !bool(record, "uncertain")) {
        continue;
      }
      if (!record.has("products")
          || !record.get("products").isJsonArray()
          || record.getAsJsonArray("products").isEmpty()) {
        if (unknown == null) unknown = record;
        continue;
      }
      Set<String> pendingProducts = new HashSet<>();
      for (var el : record.getAsJsonArray("products")) {
        if (el != null && el.isJsonPrimitive()) pendingProducts.add(el.getAsString());
      }
      if (!targetFingerprint.isBlank() && pendingProducts.contains(targetFingerprint)) {
        if (sameTarget == null) sameTarget = record;
      }
      Set<String> pendingIntermediates = new HashSet<>();
      if (record.has("plan_intermediates") && record.get("plan_intermediates").isJsonArray()) {
        for (var el : record.getAsJsonArray("plan_intermediates")) {
          if (el != null && el.isJsonPrimitive()) pendingIntermediates.add(el.getAsString());
        }
      }
      for (String candidate : knownCandidates) {
        if (candidate.equals(targetFingerprint)) continue;
        if (pendingProducts.contains(candidate) || pendingIntermediates.contains(candidate)) {
          shared.add(candidate);
        }
      }
      if (!targetFingerprint.isBlank() && pendingIntermediates.contains(targetFingerprint)) {
        shared.add(targetFingerprint);
      }
    }
    return new PendingMatch(sameTarget, unknown, List.copyOf(shared));
  }

  static List<String> possibleProducts(JsonObject requested, JsonObject confirmation) {
    var keys = new TreeSet<String>();
    if (confirmation == null || !confirmation.has("plan") || !confirmation.get("plan").isJsonArray()) {
      return List.of();
    }
    boolean sawUnknown = false;
    for (var entry : confirmation.getAsJsonArray("plan")) {
      if (!entry.isJsonObject()) {
        sawUnknown = true;
        continue;
      }
      var row = entry.getAsJsonObject();
      if (longVal(row, "craft", 0) <= 0) continue;
      boolean exactSupported =
          !row.has("exact_item_comparison_supported") || bool(row, "exact_item_comparison_supported");
      String fp = str(row, "fingerprint");
      if (!exactSupported || fp.isBlank()) {
        sawUnknown = true;
        continue;
      }
      keys.add(fp);
    }
    if (requested != null && requested.has("fingerprint") && requested.get("fingerprint").isJsonPrimitive()) {
      String key = requested.get("fingerprint").getAsString();
      if (!key.isBlank()) return keys.contains(key) ? List.of(key) : List.of();
    }
    return sawUnknown ? List.of() : List.copyOf(keys);
  }

  static JsonObject conflict(Map<String, JsonObject> ledger, List<String> products) {
    if (ledger == null) return null;
    for (var entry : ledger.entrySet()) {
      String key = entry.getKey();
      var record = entry.getValue();
      if (key == null || record == null || !key.contains("|" + KEY) || !bool(record, "uncertain")) {
        continue;
      }
      if (products == null
          || products.isEmpty()
          || !record.has("products")
          || !record.get("products").isJsonArray()
          || record.getAsJsonArray("products").isEmpty()) {
        return record;
      }
      for (var el : record.getAsJsonArray("products")) {
        if (el != null && el.isJsonPrimitive() && products.contains(el.getAsString())) return record;
      }
    }
    return null;
  }

  static String shortOperation(JsonObject record) {
    if (record == null) return "";
    String op = str(record, "operation");
    if (op.isBlank()) return "";
    return op.length() <= 8 ? op : op.substring(0, 8);
  }

  private static JsonArray toArray(Collection<String> items) {
    var arr = new JsonArray();
    if (items != null) {
      for (String s : items) arr.add(s);
    }
    return arr;
  }

  private static String nvl(String s) {
    return s == null ? "" : s;
  }

  private static String str(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) return "";
    var el = obj.get(key);
    return el.isJsonPrimitive() ? el.getAsString() : "";
  }

  private static boolean bool(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) return false;
    var el = obj.get(key);
    return el.isJsonPrimitive() && el.getAsBoolean();
  }

  private static long longVal(JsonObject obj, String key, long fallback) {
    if (obj == null || !obj.has(key)) return fallback;
    var el = obj.get(key);
    return el.isJsonPrimitive() ? el.getAsLong() : fallback;
  }
}
