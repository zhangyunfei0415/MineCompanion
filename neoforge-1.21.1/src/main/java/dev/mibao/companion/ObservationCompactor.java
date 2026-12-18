package dev.mibao.companion;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Pure, task-scoped observation compactor and domain state fingerprint calculator. Clocks and
 * timestamps are excluded from domain fingerprints so idle ticks never trigger false state changes.
 */
public final class ObservationCompactor {
  public record CompactedScene(
      JsonObject scene, String domainFingerprint, boolean stateChanged, long revision) {}

  private ObservationCompactor() {}

  /**
   * Number of blocks per axis that a position change is ignored for. A walking player moves one
   * block per tick, so raw coordinates make every observe look changed and defeat the "unchanged
   * scene, reuse the last one" rule. Quantising to a coarse grid keeps "I moved somewhere else"
   * while dropping "I took one step".
   */
  private static final int POSITION_QUANTUM = 8;

  private static void putQuantisedPosition(JsonObject rawObs, JsonObject canonical, String axis) {
    if (rawObs == null || !rawObs.has(axis)) return;
    JsonElement e = rawObs.get(axis);
    if (e == null || !e.isJsonPrimitive()) return;
    try {
      // floorDiv, not integer division: truncation rounds toward zero and makes the cell at a
      // negative boundary twice as wide as every other cell.
      canonical.addProperty(axis, Math.floorDiv(e.getAsInt(), POSITION_QUANTUM));
    } catch (RuntimeException ignored) {
      // Non-numeric coordinates carry no location meaning; the rest of the fingerprint still holds.
      canonical.add(axis, e.deepCopy());
    }
  }

  public static String computeDomainFingerprint(JsonObject rawObs) {
    if (rawObs == null) return "";
    JsonObject canonical = new JsonObject();
    copyIfPresent(rawObs, canonical, "dimension");
    copyIfPresent(rawObs, canonical, "game_mode");
    copyIfPresent(rawObs, canonical, "screen");
    copyIfPresent(rawObs, canonical, "menu_summary");
    copyIfPresent(rawObs, canonical, "menu_id");
    copyIfPresent(rawObs, canonical, "menu_state_id");
    copyIfPresent(rawObs, canonical, "view_id");
    copyIfPresent(rawObs, canonical, "gui_view");
    copyIfPresent(rawObs, canonical, "paused");
    copyIfPresent(rawObs, canonical, "paused_by");
    copyIfPresent(rawObs, canonical, "pause_reason_code");
    copyIfPresent(rawObs, canonical, "can_resume");
    copyIfPresent(rawObs, canonical, "pause_source");
    copyIfPresent(rawObs, canonical, "health");
    copyIfPresent(rawObs, canonical, "food");
    putQuantisedPosition(rawObs, canonical, "x");
    putQuantisedPosition(rawObs, canonical, "y");
    putQuantisedPosition(rawObs, canonical, "z");
    copyIfPresent(rawObs, canonical, "cursor");
    copyIfPresent(rawObs, canonical, "job");
    copyIfPresent(rawObs, canonical, "active_job");
    copyIfPresent(rawObs, canonical, "duty");
    copyIfPresent(rawObs, canonical, "death_recovery");

    if (rawObs.has("inventory") && rawObs.get("inventory").isJsonArray()) {
      List<String> items = new ArrayList<>();
      for (JsonElement el : rawObs.getAsJsonArray("inventory")) {
        if (!el.isJsonObject()) continue;
        JsonObject slot = el.getAsJsonObject();
        String item = str(slot, "item");
        int count = slot.has("count") && slot.get("count").isJsonPrimitive()
            ? slot.get("count").getAsInt()
            : 0;
        String fp = str(slot, "fingerprint");
        items.add(item + "#" + fp + "=" + count);
      }
      Collections.sort(items);
      JsonArray sortedInv = new JsonArray();
      items.forEach(sortedInv::add);
      canonical.add("inventory", sortedInv);
    }

    return sha256Hex(canonical.toString());
  }

  public static CompactedScene compact(
      JsonObject rawObs,
      String goal,
      String stepSummary,
      Set<String> relevantItems,
      String lastChangedEvidence,
      List<String> legalNextActions,
      String previousFingerprint,
      long previousRevision) {
    String fp = computeDomainFingerprint(rawObs);
    boolean changed = previousFingerprint == null || previousFingerprint.isBlank() || !previousFingerprint.equals(fp);
    long rev = changed ? previousRevision + 1 : Math.max(1L, previousRevision);

    JsonObject out = new JsonObject();
    out.addProperty("schema", "compact_observation_v1");
    if (goal != null && !goal.isBlank()) out.addProperty("goal", Rules.clean(goal, 200));
    if (stepSummary != null && !stepSummary.isBlank()) {
      out.addProperty("step", Rules.clean(stepSummary, 180));
    }
    out.addProperty("state_revision", rev);
    out.addProperty("state_changed", changed);
    out.addProperty("domain_fingerprint", fp);

    String invSource = str(rawObs, "inventory_source");
    if (invSource.isBlank()) {
      String src = str(rawObs, "source");
      invSource =
          src.contains("current_client_view")
              ? "current_client_view"
              : (src.isBlank() ? "unknown" : src);
    }
    out.addProperty("inventory_source", invSource);

    Map<String, Integer> relevantCounts = new LinkedHashMap<>();
    Map<String, String> relevantFingerprints = new LinkedHashMap<>();
    int occupiedSlots = 0;
    if (rawObs != null && rawObs.has("inventory") && rawObs.get("inventory").isJsonArray()) {
      for (JsonElement el : rawObs.getAsJsonArray("inventory")) {
        if (!el.isJsonObject()) continue;
        occupiedSlots++;
        JsonObject slot = el.getAsJsonObject();
        String item = str(slot, "item");
        if (relevantItems == null || relevantItems.isEmpty() || relevantItems.contains(item)) {
          int c = slot.has("count") && slot.get("count").isJsonPrimitive()
              ? slot.get("count").getAsInt()
              : 0;
          relevantCounts.merge(item, c, Integer::sum);
          String itemFp = str(slot, "fingerprint");
          if (!itemFp.isBlank()) relevantFingerprints.putIfAbsent(item, itemFp);
        }
      }
    }
    JsonObject relObj = new JsonObject();
    for (Map.Entry<String, Integer> e : relevantCounts.entrySet()) {
      JsonObject itemInfo = new JsonObject();
      itemInfo.addProperty("count", e.getValue());
      if (relevantFingerprints.containsKey(e.getKey())) {
        itemInfo.addProperty("fingerprint", relevantFingerprints.get(e.getKey()));
      }
      relObj.add(e.getKey(), itemInfo);
    }
    out.addProperty("occupied_slots", occupiedSlots);
    out.add("relevant_inventory", relObj);

    if (lastChangedEvidence != null && !lastChangedEvidence.isBlank()) {
      out.addProperty("last_changed_evidence", Rules.clean(lastChangedEvidence, 220));
    }

    JsonObject controls = new JsonObject();
    if (rawObs != null) {
      copyIfPresent(rawObs, controls, "screen");
      copyIfPresent(rawObs, controls, "paused");
      copyIfPresent(rawObs, controls, "cursor");
      copyIfPresent(rawObs, controls, "death_recovery");
    }
    if (rawObs != null && rawObs.has("menu_summary") && rawObs.get("menu_summary").isJsonObject()) {
      controls.add("menu_summary", rawObs.get("menu_summary").deepCopy());
    }
    if (rawObs != null) {
      copyIfPresent(rawObs, controls, "paused_by");
      copyIfPresent(rawObs, controls, "pause_reason_code");
      copyIfPresent(rawObs, controls, "job");
    }
    out.add("controls", controls);

    if (legalNextActions != null && !legalNextActions.isEmpty()) {
      JsonArray next = new JsonArray();
      int count = 0;
      for (String act : legalNextActions) {
        if (act == null || act.isBlank()) continue;
        next.add(Rules.clean(act, 80));
        if (++count >= 3) break;
      }
      out.add("legal_next_actions", next);
    }

    // Place clock strictly at tail; excluded from domainFingerprint so ticks don't trigger diff.
    if (rawObs != null && rawObs.has("observed_at_ms")) {
      out.add("observed_at_ms", rawObs.get("observed_at_ms").deepCopy());
    }
    return new CompactedScene(out, fp, changed, rev);
  }

  /**
   * Recommends the next actions the model can actually call this turn. Only tools present in the
   * announced menu are offered, so an observation never points at a tool the current profile omits.
   *
   * @param announced tool names present in this turn's tool menu
   * @return at most three legal next actions, most useful first
   */
  public static List<String> legalNextActions(Set<String> announced) {
    return legalNextActions(announced, "", "");
  }

  /**
   * Scene-aware variant: a screen being open, or the active tool profile, changes which action is
   * actually useful next. Offering {@code run_order} while a machine GUI is open is noise the model
   * has to filter out, and that filtering is exactly the tool-selection cost this hint exists to
   * remove.
   *
   * @param announced tool names present in this turn's tool menu
   * @param activeProfile the tool profile of this request, or ""
   * @param activeMenuKind the open menu kind, or "" when no screen is open
   * @return at most three legal next actions, most useful first
   */
  public static List<String> legalNextActions(
      Set<String> announced, String activeProfile, String activeMenuKind) {
    if (announced == null || announced.isEmpty()) return List.of("observe_compact", "finish");
    boolean screenOpen = activeMenuKind != null && !activeMenuKind.isBlank();
    List<String> priority = new ArrayList<>();
    if (screenOpen) {
      priority.add("inspect_gui");
      priority.add("gui_put_role");
      priority.add("gui_take_role");
      priority.add("stow_cursor");
      priority.add("close_screen");
    }
    String profile = activeProfile == null ? "" : activeProfile.trim().toLowerCase(Locale.ROOT);
    switch (profile) {
      case "production" -> {
        priority.add("lookup_client_recipes");
        priority.add("lookup_recipes");
        priority.add("craft_item");
        priority.add("blueprint_prepare");
      }
      case "gathering" -> {
        priority.add("plan_mining");
        priority.add("mine_expedition");
        priority.add("fish");
      }
      case "construction" -> {
        priority.add("terraform_preview");
        priority.add("blueprint_inspect");
        priority.add("blueprint_prepare");
        priority.add("place_block");
      }
      case "farming" -> {
        priority.add("farm_cycle");
        priority.add("harvest_plants");
      }
      case "logistics" -> {
        priority.add("run_order");
        priority.add("fetch");
        priority.add("deposit");
        priority.add("lookup_client_recipes");
      }
      case "follow" -> {
        priority.add("follow_status");
        priority.add("follow_start");
      }
      case "combat" -> priority.add("hunt_mobs");
      case "gui" -> {
        priority.add("quest_book_state");
        priority.add("inspect_tooltip");
      }
      default -> {
      }
    }
    priority.add("run_order");
    priority.add("fetch");
    priority.add("deposit");
    priority.add("observe_compact");
    priority.add("finish");
    var out = new ArrayList<String>();
    for (String act : priority) {
      if (!announced.contains(act) || out.contains(act)) continue;
      out.add(act);
      if (out.size() >= 3) break;
    }
    if (out.isEmpty()) out.add("observe_compact");
    return out;
  }

  public static Set<String> extractTaskItemHints(String taskText, LogisticsRecord activeOrder) {
    var hints = new LinkedHashSet<String>();
    if (activeOrder != null && activeOrder.plan != null) {
      String item = str(activeOrder.plan, "item");
      String input = str(activeOrder.plan, "input");
      if (!item.isBlank()) hints.add(item);
      if (!input.isBlank()) hints.add(input);
    }
    if (taskText != null && !taskText.isBlank()) {
      var matcher = java.util.regex.Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+").matcher(taskText);
      while (matcher.find()) hints.add(matcher.group());
      if (taskText.contains("铁") || taskText.contains("iron")) {
        hints.add("minecraft:iron_ingot");
        hints.add("minecraft:raw_iron");
        hints.add("minecraft:iron_ore");
      }
      if (taskText.contains("金") || taskText.contains("gold")) {
        hints.add("minecraft:gold_ingot");
        hints.add("minecraft:raw_gold");
      }
      if (taskText.contains("煤") || taskText.contains("coal") || taskText.contains("熔炼") || taskText.contains("烧")) {
        hints.add("minecraft:coal");
        hints.add("minecraft:charcoal");
      }
    }
    return hints;
  }

  private static void copyIfPresent(JsonObject src, JsonObject dst, String key) {
    if (src != null && src.has(key) && !src.get(key).isJsonNull()) {
      dst.add(key, src.get(key).deepCopy());
    }
  }

  private static String str(JsonObject o, String key) {
    return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
  }

  private static String sha256Hex(String input) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (Exception e) {
      return Integer.toHexString(input.hashCode());
    }
  }
}
