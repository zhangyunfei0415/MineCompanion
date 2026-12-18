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
  /**
   * Hard cap on the structured projection. The projection and the excerpt floor together decide the
   * final size, so the whole compact receipt stays near {@link #MAX_COMPACT_CHARS} instead of
   * silently growing to 1.2 KB.
   */
  public static final int MAX_DETAIL_CHARS = 420;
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
    return formatToolResultForHistory(tool, callId, rawResult, ledger, worldScope, taskSessionId,
        deepSeekChat, null);
  }

  static String formatToolResultForHistory(
      String tool, String callId, String rawResult, ToolResultLedger ledger, String worldScope,
      String taskSessionId, boolean deepSeekChat, JsonObject args) {
    String cleanTool = tool == null ? "" : tool;
    String raw = rawResult == null ? "" : rawResult;
    if (RECEIPT_QUERY_TOOLS.contains(cleanTool) && isStructuredReceiptResponse(raw)) {
      if (raw.length() <= ToolResultLedger.MAX_RECEIPT_PAGE_JSON_CHARS) {
        return raw;
      }
      return boundedValidReceiptJson(raw);
    }
    String receiptRef =
        ledger == null ? "" : ledger.record(worldScope, taskSessionId, cleanTool, callId, raw, args);
    return deepSeekChat ? compact(cleanTool, callId, raw, receiptRef, args) : raw;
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
    return compact(tool, callId, rawResult, receiptRef, null);
  }

  private static String compact(
      String tool, String callId, String rawResult, String receiptRef, JsonObject args) {
    String cleanTool = tool == null ? "" : tool;
    String cleanCallId = callId == null ? "" : callId;
    String raw = rawResult == null ? "" : rawResult;
    String ref = receiptRef == null ? "" : receiptRef;

    JsonObject outcomeObj = ActionOutcome.describe(raw);
    String outcome = str(outcomeObj, "outcome");
    if (outcome.isBlank()) outcome = "unknown";
    String reasonCode = str(outcomeObj, "reason_code");
    boolean mayMutate = args == null ? CapabilityCatalog.mutates(cleanTool)
        : CapabilityCatalog.mutates(cleanTool, args);
    JsonObject parsed = ToolResultLedger.parseToolReceipt(cleanTool, raw);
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
    if (!ref.isBlank()) {
      out.addProperty("query_tool", "task_result");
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

    int headroom = MAX_COMPACT_CHARS - out.toString().length() - 24;
    int detailBudget = Math.max(0, Math.min(MAX_DETAIL_CHARS, headroom - MIN_SUMMARY_CHARS));
    String detail = structuredDetail(cleanTool, parsed, detailBudget);
    if (!detail.isBlank()) out.addProperty("detail", detail);

    String sanitized = sanitizeRawExcerpt(raw, ref);
    int available = MAX_COMPACT_CHARS - out.toString().length() - 24;
    if (sanitized.length() > available) {
      // Structured fields (outcome/actual/missing/verified_mutated/detail) are never truncated;
      // only this raw excerpt shrinks. Keep it above the floor so the model can still judge the
      // receipt, then point at the ledger for the full text.
      int head = Math.max(MIN_SUMMARY_CHARS, Math.min(available, sanitized.length()));
      head = Math.min(head, sanitized.length());
      sanitized = sanitized.substring(0, head) + "...[详见账本:" + ref + "]";
    }
    out.addProperty("summary", sanitized);
    return boundedCompact(out);
  }

  private static String boundedCompact(JsonObject receipt) {
    String encoded = receipt.toString();
    if (encoded.length() <= MAX_COMPACT_CHARS) return encoded;
    String summary = receipt.remove("summary").getAsString();
    int markerAt = summary.lastIndexOf("...[详见账本:");
    String reference = str(receipt, "receipt_ref");
    String marker = reference.isBlank() ? "" : "...[详见账本:" + reference + "]";
    String excerpt = markerAt < 0 ? summary : summary.substring(0, markerAt);
    receipt.addProperty("truncated", true);
    if (fitExcerpt(receipt, excerpt, marker)) return receipt.toString();
    for (String field : List.of("detail", "fingerprint", "item", "domain_status_tool",
        "next_tool", "reason_code", "query_hint", "call_id",
        "request_id", "job_id")) {
      receipt.remove(field);
      if (fitExcerpt(receipt, excerpt, marker)) return receipt.toString();
    }
    if (receipt.toString().length() <= MAX_COMPACT_CHARS) return receipt.toString();
    JsonObject fallback = new JsonObject();
    fallback.addProperty("outcome", str(receipt, "outcome"));
    fallback.addProperty("truncated", true);
    String ref = str(receipt, "receipt_ref");
    if (!ref.isBlank()) {
      fallback.addProperty("receipt_ref", ref);
      fallback.addProperty("query_tool", "task_result");
    }
    if (fallback.toString().length() <= MAX_COMPACT_CHARS) return fallback.toString();
    return "{\"outcome\":\"unknown\",\"truncated\":true}";
  }

  private static boolean fitExcerpt(JsonObject receipt, String excerpt, String marker) {
    receipt.addProperty("summary", "");
    int budget = MAX_COMPACT_CHARS - receipt.toString().length() + 2;
    int minimum = Math.min(excerpt.length(), Math.max(0, MIN_SUMMARY_CHARS - marker.length()));
    if (new JsonPrimitive(excerpt.substring(0, minimum) + marker).toString().length() > budget) {
      receipt.remove("summary");
      return false;
    }
    int low = minimum;
    int high = excerpt.length();
    while (low < high) {
      int mid = (low + high + 1) >>> 1;
      if (new JsonPrimitive(excerpt.substring(0, mid) + marker).toString().length() <= budget)
        low = mid;
      else high = mid - 1;
    }
    if (low > 0 && low < excerpt.length() && Character.isHighSurrogate(excerpt.charAt(low - 1))) low--;
    receipt.addProperty("summary", excerpt.substring(0, low) + marker);
    return true;
  }

  /** Tools whose receipt carries slot/recipe/plan structure worth a bounded projection. */
  private static final Set<String> DETAIL_TOOLS =
      Set.of(
          "inspect_gui",
          "inspect_menu",
          "open_container",
          "open_inventory",
          "inspect_block",
          "lookup_recipes",
          "recipe_details",
          "search_items",
          "query_world",
          "scan_world",
          "blueprint_inspect",
          "blueprint_capture",
          "blueprint_build",
          "blueprint_prepare",
          "blueprint_list",
          "blueprint_status",
          "ae_craft_plan",
          "ae_inventory",
          "ae_workflow_state",
          "machine_adapters",
          "inventory_memory",
          "quest_book_state",
          "task_status");

  /** Boolean fields whose {@code false} value is an actionable warning, never noise. */
  private static final Set<String> FALSE_IS_MEANINGFUL =
      Set.of("loaded_now", "loaded", "present", "inventory_known", "absence_means_air",
          "complete", "can_save", "round_trip_verified", "business_success", "active_now");

  private static final List<String> DETAIL_SCALARS =
      List.of(
          "preview_id", "complete", "can_save", "unknown", "excluded", "round_trip_verified",
          "structure_verification", "functional_verification", "power_verification",
          "production_verification", "differences_total", "confirmed_placements",
          "steps_in_range", "needs_placement", "water_sources_to_supply", "falling_water_to_verify",
          "correctable", "blocked_existing",
          "skipped_unsupported", "unloaded", "state_mismatch", "craft_batches_confirmed",
          "smelt_output_confirmed", "fuel_budget_remaining", "blueprint_sha256",
          "gui_view",
          "ae_view",
          "menu_kind",
          "menu_type",
          "total_slots",
          "next_action",
          "plan_summary",
          "danger",
          "warning",
          "held",
          "main_hand",
          "offhand",
          "main_hand_durability",
          "offhand_durability",
          "hotbar_slot",
          "selected_item",
          "match_count",
          "region",
          "loaded_now",
          "loaded",
          "present",
          "inventory_known",
          "absence_means_air",
          "pending",
          "status",
          "stale_hint",
          "total_matching",
          "total_known",
          "total_missing_items",
          "next_offset",
          "truncated",
          "has_more");

  private static final List<String> DETAIL_ITEM_ARRAYS =
      List.of("items", "results", "outputs", "missing_items", "ingredients", "candidates");

  /**
   * Projects the decision-critical part of a receipt before any heavy array is elided.
   *
   * <p>{@link #sanitizeRawExcerpt} replaces a long {@code slots}/{@code items} array with a bare
   * count, which left the model unable to tell a machine input slot from an output slot and forced
   * an extra {@code task_result} or full {@code observe} round. This projection keeps the slot roles
   * and item identities inside the compact budget instead, and understands the real receipt shapes:
   * {@code Actions.item()} empty slots ({@code minecraft:air} + count 0), JEI recipe rows
   * ({@code token/category/title/recipe_id}), JEI slot views ({@code role/name/alternatives}),
   * blueprint {@code materials} ({@code item/need/in_bag/in_base_chests/missing}) and
   * {@code query_world} {@code objects}.
   *
   * @param tool the tool that produced the receipt
   * @param parsed the receipt body, or null when it was not JSON
   * @return a compact "k:v ..." projection, or "" when the tool has nothing to project
   */
  static String structuredDetail(String tool, JsonObject parsed) {
    return structuredDetail(tool, parsed, MAX_DETAIL_CHARS);
  }

  static String structuredDetail(String tool, JsonObject parsed, int budget) {
    if (parsed == null || tool == null || !DETAIL_TOOLS.contains(tool) || budget <= 0) return "";
    try {
      StringBuilder b = new StringBuilder();
      if (tool.startsWith("blueprint_")) {
        for (String key : List.of("state", "status", "business_success", "active_now", "next_offset")) {
          if (parsed.has(key) && parsed.get(key).isJsonPrimitive())
            appendDetail(b, key, parsed.get(key).getAsString(), 40);
        }
        for (String key : List.of("pending", "network_pending", "unresolved_writes")) {
          JsonElement entry = parsed.get(key);
          if (entry != null && entry.isJsonArray() && !entry.getAsJsonArray().isEmpty())
            entry = entry.getAsJsonArray().get(0);
          if (entry == null || !entry.isJsonObject()) continue;
          for (String field : List.of("operation", "operation_id", "request_id", "step", "kind")) {
            JsonElement value = entry.getAsJsonObject().get(field);
            if (value != null && value.isJsonPrimitive())
              appendDetail(b, key + "." + field, value.getAsString(), 48);
          }
        }
      }
      for (String key : DETAIL_SCALARS) {
        if (tool.startsWith("blueprint_") && (key.equals("status") || key.equals("next_offset"))) continue;
        if (b.length() >= budget - 12) return clamp(b, budget);
        if (!parsed.has(key) || !parsed.get(key).isJsonPrimitive()) continue;
        JsonPrimitive prim = parsed.get(key).getAsJsonPrimitive();
        String value = prim.getAsString();
        if (value.isBlank()) continue;
        if (prim.isBoolean() && "false".equals(value) && !FALSE_IS_MEANINGFUL.contains(key)) {
          continue;
        }
        appendDetail(b, key, value, key.endsWith("_summary") ? 160 : 64);
      }
      if (tool.startsWith("blueprint_")) {
        for (String name : List.of("held_gap", "source_confirmed", "unresolved_plan", "remaining_materials")) {
          if (!parsed.has(name) || !parsed.get(name).isJsonObject()) continue;
          for (var row : parsed.getAsJsonObject(name).entrySet()) {
            if (b.length() >= budget - 12) return clamp(b, budget);
            if (row.getValue().isJsonPrimitive())
              appendDetail(b, name + "." + row.getKey(), row.getValue().getAsString(), 32);
          }
        }
      }
      appendSlots(b, parsed, budget);
      appendMaterials(b, parsed, budget);
      appendObjects(b, parsed, budget);
      appendRecipes(b, parsed, budget);
      for (String key : DETAIL_ITEM_ARRAYS) appendItemArray(b, parsed, key, budget);
      return clamp(b, budget);
    } catch (RuntimeException e) {
      // An unexpected receipt shape must never break the compact projection: the receipt itself is
      // still delivered through the raw excerpt below.
      return "";
    }
  }

  private static String clamp(StringBuilder b, int budget) {
    if (b.length() <= budget) return b.toString();
    int cut = b.lastIndexOf(" ", budget);
    if (cut <= 0) cut = budget;
    return b.substring(0, cut);
  }

  /**
   * Whether an empty slot is worth naming. Vanilla and mod machines expose named roles
   * ({@code smelting_input}, {@code fuel}, {@code output}, {@code craft_result}, ...), so an empty
   * furnace's indices are decision-critical. Bulk storage and the player inventory surface as
   * {@code unclassified}/{@code player_*} and must never consume the projection budget.
   */
  private static boolean functionalEmptyRole(String role) {
    if (role == null || role.isBlank()) return false;
    String r = role.toLowerCase(Locale.ROOT);
    return !r.startsWith("player") && !r.equals("unclassified") && !r.equals("unknown");
  }

  /**
   * Menu slots. Skips {@code minecraft:air}/count 0 slots (an empty chest would otherwise fill the
   * whole projection with air), keeps a named functional role of an empty machine, and reads the JEI
   * {@code role/name/alternatives} view shape.
   */
  private static void appendSlots(StringBuilder b, JsonObject parsed, int budget) {
    JsonElement el = parsed.get("slots");
    if (el == null || !el.isJsonArray()) return;
    int cap = Math.max(60, Math.min(240, budget - b.length() - 16));
    List<String> parts = new ArrayList<>();
    int chars = 0;
    for (JsonElement item : el.getAsJsonArray()) {
      if (item == null || !item.isJsonObject()) continue;
      JsonObject slot = item.getAsJsonObject();
      String role = Rules.clean(str(slot, "role"), 18);
      String index = intText(slot, "menu_slot");
      if (index.isBlank()) index = intText(slot, "slot");
      if (slot.has("alternatives") && slot.get("alternatives").isJsonArray()) {
        String name = str(slot, "name");
        if (name.isBlank()) name = firstAlternative(slot.getAsJsonArray("alternatives"));
        if (name.isBlank()) continue;
        parts.add((role.isBlank() ? "?" : role) + "=" + shortId(name));
      } else {
        String id = str(slot, "id");
        if (id.isBlank()) id = str(slot, "item");
        int count = intOf(slot, "count");
        if (id.isBlank() || count <= 0 || isEmptySlotId(id)) {
          if (!functionalEmptyRole(role)) continue;
          parts.add((index.isBlank() ? role : index + ":" + role) + "=empty");
        } else {
          String label = index;
          if (!role.isBlank()) label = label.isBlank() ? role : label + ":" + role;
          parts.add((label.isBlank() ? "" : label + "=") + shortId(id) + "x" + count);
        }
      }
      chars += parts.get(parts.size() - 1).length() + 1;
      if (chars > cap || parts.size() >= 6) break;
    }
    if (!parts.isEmpty()) appendDetail(b, "slots", String.join(";", parts), cap + 8);
  }

  /** Blueprint bill of materials: the gap first, because that is what the model must act on. */
  private static void appendMaterials(StringBuilder b, JsonObject parsed, int budget) {
    JsonElement el = parsed.get("materials");
    if (el == null || !el.isJsonArray()) return;
    List<JsonObject> rows = new ArrayList<>();
    for (JsonElement item : el.getAsJsonArray()) {
      if (item != null && item.isJsonObject()) rows.add(item.getAsJsonObject());
    }
    rows.sort((x, y) -> Integer.compare(intOf(y, "missing"), intOf(x, "missing")));
    int cap = Math.max(50, Math.min(180, budget - b.length() - 16));
    List<String> parts = new ArrayList<>();
    int chars = 0;
    for (JsonObject row : rows) {
      String id = str(row, "item");
      if (id.isBlank()) continue;
      int need = intOf(row, "need");
      int missing = intOf(row, "missing");
      String part =
          shortId(id)
              + (need > 0 ? "x" + need : "")
              + (missing > 0 ? " missing=" + missing : "");
      parts.add(part);
      chars += part.length() + 1;
      if (chars > cap || parts.size() >= 5) break;
    }
    if (!parts.isEmpty()) appendDetail(b, "materials", String.join(",", parts), cap + 8);
  }

  /** World objects: identity plus coordinates, and an explicit unloaded marker. */
  private static void appendObjects(StringBuilder b, JsonObject parsed, int budget) {
    JsonElement el = parsed.get("objects");
    if (el == null || !el.isJsonArray()) return;
    int cap = Math.max(50, Math.min(180, budget - b.length() - 16));
    List<String> parts = new ArrayList<>();
    int chars = 0;
    for (JsonElement item : el.getAsJsonArray()) {
      if (item == null || !item.isJsonObject()) continue;
      JsonObject o = item.getAsJsonObject();
      // Block id first: it is actionable (open_container/inspect_block take it), the display name
      // is only a label.
      String name = str(o, "block");
      if (name.isBlank()) name = str(o, "name");
      if (name.isBlank()) name = str(o, "key");
      if (name.isBlank()) continue;
      String coords = "";
      if (o.has("x") && o.has("y") && o.has("z")) {
        coords = intText(o, "x") + "," + intText(o, "y") + "," + intText(o, "z");
      }
      boolean loaded = !o.has("loaded_now") || o.get("loaded_now").getAsBoolean();
      String part =
          shortId(name) + (coords.isBlank() ? "" : "@" + coords) + (loaded ? "" : "!unloaded");
      parts.add(part);
      chars += part.length() + 1;
      if (chars > cap || parts.size() >= 5) break;
    }
    if (!parts.isEmpty()) appendDetail(b, "objects", String.join(",", parts), cap + 8);
  }

  /**
   * JEI lookup rows. The {@code token} is what {@code recipe_details} requires, so the first two
   * rows keep it; dropping it would force the model to re-run the lookup.
   */
  private static void appendRecipes(StringBuilder b, JsonObject parsed, int budget) {
    JsonElement el = parsed.get("recipes");
    if (el == null || !el.isJsonArray()) return;
    int cap = Math.max(60, Math.min(230, budget - b.length() - 16));
    List<String> parts = new ArrayList<>();
    int chars = 0;
    for (JsonElement item : el.getAsJsonArray()) {
      if (item == null || !item.isJsonObject()) continue;
      JsonObject o = item.getAsJsonObject();
      String title = str(o, "title");
      String id = str(o, "recipe_id");
      if (id.isBlank()) id = str(o, "category");
      String token = str(o, "token");
      String head = title.isBlank() ? id : (id.isBlank() || title.equals(id) ? title : title + "(" + id + ")");
      if (head.isBlank()) continue;
      String part = head + (parts.size() < 2 && !token.isBlank() ? "#" + token : "");
      parts.add(part);
      chars += part.length() + 1;
      if (chars > cap || parts.size() >= 4) break;
    }
    if (!parts.isEmpty()) appendDetail(b, "recipes", String.join(" | ", parts), cap + 8);
  }

  private static void appendItemArray(StringBuilder b, JsonObject parsed, String key, int budget) {
    JsonElement el = parsed.get(key);
    if (el == null || !el.isJsonArray() || el.getAsJsonArray().isEmpty()) return;
    int cap = Math.max(50, Math.min(160, budget - b.length() - 16));
    List<String> parts = new ArrayList<>();
    int chars = 0;
    for (JsonElement item : el.getAsJsonArray()) {
      String part = "";
      if (item != null && item.isJsonObject()) {
        JsonObject o = item.getAsJsonObject();
        String id = str(o, "id");
        if (id.isBlank()) id = str(o, "item");
        if (id.isBlank()) id = str(o, "name");
        if (id.isBlank()) id = str(o, "fluid");
        if (id.isBlank()) continue;
        int count = intOf(o, "count");
        if (count <= 0) count = intOf(o, "amount");
        part = shortId(id) + (count > 0 ? "x" + count : "");
      } else if (item != null && item.isJsonPrimitive()) {
        part = Rules.clean(item.getAsString(), 48);
      }
      if (part.isBlank()) continue;
      parts.add(part);
      chars += part.length() + 1;
      if (chars > cap || parts.size() >= 6) break;
    }
    if (!parts.isEmpty()) appendDetail(b, key, String.join(",", parts), cap + 8);
  }

  private static void appendDetail(StringBuilder b, String key, String value, int max) {
    String clean = Rules.clean(value, max);
    if (clean.isBlank()) return;
    if (b.length() > 0) b.append(' ');
    b.append(key).append('=').append(clean);
  }

  private static int intOf(JsonObject o, String key) {
    if (o == null || !o.has(key)) return 0;
    try {
      JsonElement e = o.get(key);
      return e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? e.getAsInt() : 0;
    } catch (RuntimeException e) {
      return 0;
    }
  }

  private static String intText(JsonObject o, String key) {
    if (o == null || !o.has(key)) return "";
    JsonElement e = o.get(key);
    return e.isJsonPrimitive() ? e.getAsString() : "";
  }

  private static boolean isEmptySlotId(String id) {
    if (id == null) return true;
    String v = id.trim();
    return v.isEmpty() || "air".equals(v) || "minecraft:air".equals(v);
  }

  private static String firstAlternative(JsonArray alternatives) {
    for (JsonElement el : alternatives) {
      if (el == null || !el.isJsonObject()) continue;
      JsonObject o = el.getAsJsonObject();
      String name = str(o, "name");
      if (name.isBlank()) name = str(o, "id");
      if (name.isBlank()) name = str(o, "fluid");
      if (!name.isBlank()) return name;
    }
    return "";
  }

  private static String shortId(String id) {
    String v = id == null ? "" : id.trim();
    return v.startsWith("minecraft:") ? v.substring("minecraft:".length()) : v;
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
