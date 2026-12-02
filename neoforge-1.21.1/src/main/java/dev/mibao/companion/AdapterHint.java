package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;

/**
 * Redirects generic tool failures to the dedicated adapter tools a storage mod already ships.
 *
 * <p>A generic {@code fetch}/{@code deposit}/{@code gui_slot} failure on an AE2 or Refined Storage
 * terminal is not a missing capability: the companion already has {@code ae_*} / {@code rs_*}
 * tools. Pointing at them is the difference between the model retrying a generic path and taking the
 * one that works. Pure Java so it can run in tests without a client.
 */
public final class AdapterHint {
  /** Family name for the AE2 storage network (ModId {@code ae2}). */
  public static final String AE2 = "ae2";

  /** Family name for Refined Storage (ModId {@code refinedstorage}). */
  public static final String REFINED_STORAGE = "refinedstorage";

  /** Lookup order matters: the first family whose marker appears wins. */
  private static final Map<String, List<String>> MARKERS =
      new LinkedHashMap<>(
          Map.of(
              AE2,
              List.of(
                  "appeng.menu.me.",
                  "appeng.client.gui.me.",
                  "appeng.api.stacks.aeitemkey",
                  "appeng.helpers.inventoryaction"),
              REFINED_STORAGE,
              List.of(
                  "com.refinedmods.refinedstorage.container.grid",
                  "com.refinedmods.refinedstorage.screen.grid",
                  "com.refinedmods.refinedstorage.container.diskdrive",
                  "com.refinedmods.refinedstorage.screen.grid.stack")));

  private static final Map<String, String> TOOLS = Map.of(AE2, "ae_fetch/ae_deposit/ae_inventory/ae_request_craft", REFINED_STORAGE, "rs_fetch/rs_deposit/rs_inventory");

  /**
   * Tool names whose failure should be explained as "there is a dedicated tool", keyed by family.
   * Generic storage movement is what the model falls back to on a terminal it does not recognise.
   */
  private static final Map<String, Set<String>> GENERIC_MOVERS =
      Map.of(
          AE2,
          Set.of("fetch", "deposit", "gui_slot", "move_inventory", "gui_transfer", "gui_take_role"),
          REFINED_STORAGE,
          Set.of("fetch", "deposit", "gui_slot", "move_inventory", "gui_transfer", "gui_take_role"));

  /**
   * Mod family behind a menu or slot class name.
   *
   * @param className fully qualified class name of the open menu, screen, or slot; may be blank
   * @return {@link #AE2} or {@link #REFINED_STORAGE}, or an empty string when nothing matches
   */
  public static String familyFor(String className) {
    if (className == null || className.isBlank()) return "";
    String lower = className.toLowerCase(Locale.ROOT);
    for (var e : MARKERS.entrySet()) {
      for (String marker : e.getValue()) if (lower.startsWith(marker) || lower.contains(marker)) return e.getKey();
    }
    return "";
  }

  /**
   * Whether generic storage movement should be redirected to the family tools.
   *
   * @param family family from {@link #familyFor(String)}
   * @param tool the generic tool that failed
   * @return true when a dedicated tool exists for this family and tool
   */
  public static boolean redirects(String family, String tool) {
    if (family == null || family.isEmpty() || tool == null) return false;
    var set = GENERIC_MOVERS.get(family);
    return set != null && set.contains(tool);
  }

  /**
   * Adds the dedicated-tool alternatives to an existing reason-code object.
   *
   * @param out reason-code object to enrich in place; a null or absent family is a no-op
   * @param family family from {@link #familyFor(String)}
   * @param tool the generic tool that failed
   * @return the same object, for call chaining
   */
  public static JsonObject enrich(JsonObject out, String family, String tool) {
    if (out == null || !redirects(family, tool)) return out;
    String tools = TOOLS.get(family);
    var alternatives = out.getAsJsonArray("suggested_alternatives");
    if (alternatives == null) {
      alternatives = new JsonArray();
      out.add("suggested_alternatives", alternatives);
    }
    for (String t : List.of(tools.split("/"))) if (!contains(alternatives, t)) alternatives.add(t);
    out.addProperty("adapter_family", family);
    out.addProperty("adapter_tools", tools);
    String detail = out.has("reason_detail") ? out.get("reason_detail").getAsString() : "";
    if (!detail.contains(tools))
      out.addProperty(
          "reason_detail",
          detail
              + "｜该界面属于 "
              + (family.equals(AE2) ? "AE2" : "Refined Storage")
              + " 网络终端，通用槽位点击不是正确入口；直接用 "
              + tools
              + "（先用 inventory 读真实网络数量）。");
    return out;
  }

  /**
   * One-sentence redirect for a plain-text failure message whose code path has no reason object.
   *
   * @param family family from {@link #familyFor(String)}
   * @return a trailing sentence naming the dedicated tools, or an empty string when nothing matches
   */
  public static String sentence(String family) {
    if (family == null || family.isEmpty()) return "";
    return "该界面是 "
        + (family.equals(AE2) ? "AE2" : "Refined Storage")
        + " 网络终端，请改用 "
        + TOOLS.get(family)
        + "（先 inventory 读真实网络数量）；";
  }

  /**
   * Replacement advice for a world tool that refused because a storage terminal is open.
   *
   * <p>Closing the screen is the wrong next step for {@code fetch}/{@code deposit}: the dedicated
   * adapter tools read the same terminal and work with it open, so telling the model to close first
   * costs two round trips and lands it back on the generic path.
   *
   * @param family family from {@link #familyFor(String)}
   * @param tool the world tool that was refused
   * @return advised next step naming the dedicated tools, or an empty string when not applicable
   */
  public static String terminalRedirect(String family, String tool) {
    if (!redirects(family, tool)) return "";
    String tools = TOOLS.get(family);
    return "[ADAPTER_REQUIRED] 当前界面是 "
        + (family.equals(AE2) ? "AE2" : "Refined Storage")
        + " 网络终端，"
        + tool
        + " 不是它的入口，也不会因为关闭界面变得可用；直接用 "
        + tools
        + "（这些工具就是对着这个终端读写的，不需要先关界面）。";
  }

  private static boolean contains(JsonArray array, String value) {
    for (JsonElement e : array) if (e.isJsonPrimitive() && e.getAsString().equals(value)) return true;
    return false;
  }

  private AdapterHint() {}
}
