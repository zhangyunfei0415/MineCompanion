package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Write-once deterministic compact tool_result formatter. Never rewrites historical entries across
 * turns, passes read-only receipt query responses directly as valid bounded JSON without
 * re-wrapping, and separates may_mutate from verified_mutated.
 */
public final class ToolResultSummary {
  public static final int MAX_COMPACT_CHARS = 900;
  /**
   * Smallest raw excerpt kept when the structured fields already ate most of {@link
   * #MAX_COMPACT_CHARS}. Below this the summary stops describing the receipt and the model has to
   * spend a round trip on {@code task_result} just to learn what happened.
   */
  public static final int MIN_SUMMARY_CHARS = 240;
  public static final Set<String> RECEIPT_QUERY_TOOLS =
      Set.of("task_status", "task_result", "task_timeline");
  private static final Pattern BASE64_IMAGE =
      Pattern.compile("data:image/[^\"\\s,;]+;base64,[A-Za-z0-9+/=]+");

  public static String formatToolResultForHistory(
      String tool,
      String callId,
      String rawResult,
      ToolResultLedger ledger,
      String worldScope,
      String taskSessionId,
      boolean deepSeekChat) {
    String cleanTool = tool == null ? "" : tool;
    String raw = rawResult == null ? "" : rawResult;
    if (RECEIPT_QUERY_TOOLS.contains(cleanTool) && isStructuredReceiptResponse(raw)) {
      if (raw.length() <= ToolResultLedger.MAX_RECEIPT_PAGE_JSON_CHARS) {
        return raw;
      }
      return boundedValidReceiptJson(raw);
    }
    String receiptRef =
        ledger == null ? "" : ledger.record(worldScope, taskSessionId, cleanTool, callId, raw);
    return deepSeekChat ? compact(cleanTool, callId, raw, receiptRef) : raw;
  }

  static String boundedValidReceiptJson(String raw) {
    try {
      JsonObject src = JsonParser.parseString(raw).getAsJsonObject();
      boolean hasRawResult =
          src.has("raw_result")
              && src.get("raw_result").isJsonPrimitive()
              && src.getAsJsonPrimitive("raw_result").isString();
      String text = hasRawResult ? src.get("raw_result").getAsString() : raw;
      int baseOffset =
          hasRawResult && src.has("offset") && src.get("offset").isJsonPrimitive()
              ? Math.max(0, src.get("offset").getAsInt())
              : 0;
      int reportedTotalLen =
          hasRawResult && src.has("raw_length") && src.get("raw_length").isJsonPrimitive()
              ? src.get("raw_length").getAsInt()
              : baseOffset + text.length();
      int totalLen = Math.max(baseOffset + text.length(), reportedTotalLen);

      String fullCandidate =
          buildBoundedReceiptEnvelope(src, hasRawResult, text, text.length(), baseOffset, totalLen);
      if (fullCandidate.length() <= ToolResultLedger.MAX_RECEIPT_PAGE_JSON_CHARS) {
        return fullCandidate;
      }

      int lo = 0;
      int hi = text.length();
      int bestLen = 0;
      while (lo <= hi) {
        int mid = (lo + hi) >>> 1;
        String candidate =
            buildBoundedReceiptEnvelope(src, hasRawResult, text, mid, baseOffset, totalLen);
        if (candidate.length() <= ToolResultLedger.MAX_RECEIPT_PAGE_JSON_CHARS) {
          bestLen = mid;
          lo = mid + 1;
        } else {
          hi = mid - 1;
        }
      }
      return buildBoundedReceiptEnvelope(src, hasRawResult, text, bestLen, baseOffset, totalLen);
    } catch (Exception e) {
      JsonObject fallback = new JsonObject();
      fallback.addProperty("source", "bounded_receipt_view");
      fallback.addProperty("truncated", true);
      fallback.addProperty("has_more", false);
      fallback.addProperty("next_offset", -1);
      fallback.addProperty(
          "excerpt", ToolResultLedger.trimToSerializedJsonChars(raw, 1200, 1200));
      return fallback.toString();
    }
  }

  private static String buildBoundedReceiptEnvelope(
      JsonObject src,
      boolean hasRawResult,
      String text,
      int sliceLen,
      int baseOffset,
      int totalLen) {
    JsonObject out = new JsonObject();
    String source = str(src, "source");
    out.addProperty(
        "source",
        source.isBlank()
            ? "bounded_receipt_view"
            : ToolResultLedger.trimToSerializedJsonChars(source, 80, 100));
    for (String k : List.of("receipt_ref", "task_id", "job_id", "request_id", "status", "outcome")) {
      if (src.has(k) && src.get(k).isJsonPrimitive()) {
        int maxRaw = "receipt_ref".equals(k) ? 64 : ("status".equals(k) || "outcome".equals(k) ? 80 : 120);
        int maxSer = "receipt_ref".equals(k) ? 80 : ("status".equals(k) || "outcome".equals(k) ? 100 : 160);
        out.addProperty(
            k, ToolResultLedger.trimToSerializedJsonChars(src.get(k).getAsString(), maxRaw, maxSer));
      }
    }
    for (String k : List.of("actual", "missing", "limit")) {
      if (src.has(k)
          && src.get(k).isJsonPrimitive()
          && src.getAsJsonPrimitive(k).isNumber()
          && src.get(k).toString().length() <= 32) {
        out.add(k, src.get(k).deepCopy());
      }
    }
    String slice = text.substring(0, sliceLen);
    if (hasRawResult) {
      int returnedEnd = baseOffset + sliceLen;
      boolean hasMore = returnedEnd < totalLen;
      int nextOffset = hasMore ? returnedEnd : -1;
      out.addProperty("raw_length", totalLen);
      out.addProperty("offset", baseOffset);
      out.addProperty("has_more", hasMore);
      out.addProperty("next_offset", nextOffset);
      String ref = out.has("receipt_ref") ? out.get("receipt_ref").getAsString() : "";
      if (hasMore && !ref.isBlank()) {
        int limit =
            out.has("limit") && out.get("limit").isJsonPrimitive()
                ? out.get("limit").getAsInt()
                : ToolResultLedger.DEFAULT_PAGE_LIMIT;
        out.addProperty(
            "next_query_hint",
            ToolResultLedger.trimToSerializedJsonChars(
                "task_result(task_id=\""
                    + ref
                    + "\", offset="
                    + nextOffset
                    + ", limit="
                    + limit
                    + ")",
                160,
                180));
      }
      out.addProperty("raw_result", slice);
      out.addProperty("replay_safe", false);
    } else {
      out.addProperty("truncated", sliceLen < text.length());
      out.addProperty("has_more", false);
      out.addProperty("next_offset", -1);
      out.addProperty("excerpt", slice);
      out.addProperty("replay_safe", false);
    }
    if (sliceLen == 0) {
      for (String optionalKey :
          List.of(
              "next_query_hint",
              "request_id",
              "job_id",
              "task_id",
              "outcome",
              "status",
              "source",
              "receipt_ref")) {
        if (out.toString().length() <= ToolResultLedger.MAX_RECEIPT_PAGE_JSON_CHARS) break;
        out.remove(optionalKey);
      }
    }
    return out.toString();
  }

  private static boolean isStructuredReceiptResponse(String raw) {
    if (raw == null || !raw.startsWith("{")) return false;
    try {
      JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
      return "tool_result_ledger".equals(str(obj, "source"))
          || obj.has("receipt_ref")
          || obj.has("task_id")
          || obj.has("receipts")
          || obj.has("events");
    } catch (Exception e) {
      return false;
    }
  }

  public static String compact(
      String tool, String callId, String rawResult, String receiptRef) {
    String cleanTool = tool == null ? "" : tool;
    String cleanCallId = callId == null ? "" : callId;
    String raw = rawResult == null ? "" : rawResult;
    String ref = receiptRef == null ? "" : receiptRef;

    JsonObject outcomeObj = ActionOutcome.describe(raw);
    String outcome = str(outcomeObj, "outcome");
    if (outcome.isBlank()) outcome = "unknown";
    String reasonCode = str(outcomeObj, "reason_code");
    boolean mayMutate = CapabilityCatalog.mutates(cleanTool);

    JsonObject parsed = null;
    if (raw.startsWith("{")) {
      try {
        parsed = JsonParser.parseString(raw).getAsJsonObject();
      } catch (Exception ignored) {
      }
    }
    ToolResultLedger.ParsedMetrics metrics = ToolResultLedger.extractMetrics(raw, parsed);
    boolean verifiedMutated =
        ToolResultLedger.isVerifiedMutated(mayMutate, outcome, parsed, metrics.actual());

    JsonObject out = new JsonObject();
    out.addProperty("tool", cleanTool);
    out.addProperty("call_id", cleanCallId);
    if (!ref.isBlank()) out.addProperty("receipt_ref", ref);

    if (!metrics.requestId().isBlank()) out.addProperty("request_id", metrics.requestId());
    if (!metrics.jobId().isBlank()) out.addProperty("job_id", metrics.jobId());
    out.addProperty("outcome", outcome);
    if (!reasonCode.isBlank()) out.addProperty("reason_code", reasonCode);
    out.addProperty("may_mutate", mayMutate);
    out.addProperty("verified_mutated", verifiedMutated);

    if (metrics.actual() != null) out.addProperty("actual", metrics.actual());
    if (metrics.missing() != null) out.addProperty("missing", metrics.missing());
    if (parsed != null) {
      copyFirstString(parsed, out, "fingerprint", "fingerprint", "item_fingerprint");
      copyFirstString(parsed, out, "item", "item");
    }
    out.addProperty("query_tool", "task_result");
    if (!ref.isBlank()) {
      out.addProperty("query_hint", "task_result(task_id=\"" + ref + "\")");
    }
    String domainTool = domainStatusTool(cleanTool);
    if (!domainTool.isBlank()) {
      out.addProperty("domain_status_tool", domainTool);
    }
    // C5: every receipt answers "what now" and "can this be repeated" in the same projection, so
    // the model never has to infer either from the free-text excerpt below. Replaying a mutating
    // call can double-apply it, so only a tool that cannot change the world is replay-safe.
    out.addProperty("next_tool", LoopGuard.recommendNextTool(cleanTool, outcome, parsed));
    out.addProperty("replay_safe", !mayMutate);

    String sanitized = sanitizeRawExcerpt(raw, ref);
    int available = MAX_COMPACT_CHARS - out.toString().length() - 24;
    if (sanitized.length() > available) {
      // Structured fields (outcome/actual/missing/verified_mutated) are never truncated; only this
      // raw excerpt shrinks. Keep it above the floor so the model can still judge the receipt, then
      // point at the ledger for the full text.
      int head = Math.max(MIN_SUMMARY_CHARS, Math.min(available, sanitized.length()));
      head = Math.min(head, sanitized.length());
      sanitized = sanitized.substring(0, head) + "...[详见账本:" + ref + "]";
    }
    out.addProperty("summary", sanitized);
    return out.toString();
  }

  private static String sanitizeRawExcerpt(String raw, String ref) {
    String clean = BASE64_IMAGE.matcher(raw).replaceAll("[image_ref:" + ref + "]");
    if (clean.startsWith("{")) {
      try {
        JsonObject obj = JsonParser.parseString(clean).getAsJsonObject().deepCopy();
        for (String heavyKey : List.of("slots", "inventory", "items", "logs", "entries", "events")) {
          if (obj.has(heavyKey) && obj.get(heavyKey).isJsonArray()) {
            int count = obj.getAsJsonArray(heavyKey).size();
            if (count > 8) {
              obj.addProperty(heavyKey, "[" + count + "项已入账本:" + ref + "]");
            }
          }
        }
        return obj.toString();
      } catch (Exception ignored) {
      }
    }
    return clean;
  }

  public static String domainStatusTool(String tool) {
    if (tool == null) return "";
    if (tool.contains("mine") || tool.contains("excavate")) return "mining_status";
    if (tool.equals("run_order")
        || tool.contains("restock")
        || tool.contains("transport")
        || tool.contains("logistics")) {
      return "logistics_status";
    }
    if (tool.contains("build") || tool.contains("platform") || tool.contains("blueprint")) {
      return "blueprint_status";
    }
    return "";
  }

  private static void copyFirstString(
      JsonObject src, JsonObject dst, String outKey, String... candidates) {
    for (String k : candidates) {
      if (src.has(k) && src.get(k).isJsonPrimitive() && src.getAsJsonPrimitive(k).isString()) {
        String v = src.get(k).getAsString();
        if (!v.isBlank()) {
          dst.addProperty(outKey, v);
          return;
        }
      }
    }
  }

  private static String str(JsonObject o, String k) {
    return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
  }

  private ToolResultSummary() {}
}
