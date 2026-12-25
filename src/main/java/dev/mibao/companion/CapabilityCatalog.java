package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;

/**
 * Stable descriptions shared by local skills, model tools and Harness. No game runtime required.
 */
public final class CapabilityCatalog {
  public static String family(String tool) {
    if (tool.startsWith("explore_")) return "exploration";
    if (tool.startsWith("blueprint_") || tool.startsWith("terraform_") || tool.equals("rollback_journal"))
      return "construction";
    if (tool.equals("policy_whitelist")) return "logistics";
    if (tool.equals("fish")) return "gathering";
    if (tool.equals("illuminate_area")) return "construction";
    if (tool.equals("vehicle_control")) return "movement";
    if (Set.of("run_order", "prepare_bag", "logistics_status", "material_prep").contains(tool))
      return "logistics";
    if (tool.startsWith("ae_") || tool.startsWith("rs_")) return "virtual_storage";
    if (Set.of("game_command", "creative_take", "creative_clear_slot").contains(tool))
      return "test_preparation";
    if (tool.equals("write_sign") || tool.equals("vanilla_menu_select") || tool.equals("inspect_tooltip"))
      return "interface";
    if (tool.startsWith("gui_")
        || Set.of("click_slot", "open_inventory", "close_screen", "wait_menu", "stow_cursor")
            .contains(tool)) return "interface";
    if (tool.equals("ui_profile_draft") || tool.startsWith("bundle_")) return "skills";
    if (tool.equals("demo_summarize")) return "observation";
    if (tool.contains("inventory")
        || Set.of("fetch", "deposit", "transport", "restock", "open_container").contains(tool))
      return "inventory";
    if (Set.of("go_to", "look_at", "press_control").contains(tool)) return "movement";
    if (Set.of(
            "press_key",
            "use_hand",
            "use_crosshair",
            "interact_block",
            "use_block",
            "use_item_on_block",
            "configure_pipe",
            "select_slot",
            "use_entity")
        .contains(tool)) return "interaction";
    if (tool.contains("craft") || tool.contains("smelt") || tool.equals("brew_batch")
        || tool.equals("enchant_item") || tool.equals("anvil_item")
        || tool.equals("prepare_workshop"))
      return "production";
    if (tool.contains("crop") || tool.contains("farm") || tool.contains("harvest"))
      return "farming";
    if (Set.of("break_block", "attack_block", "plan_mining", "preview_mining_route",
        "excavate_mine_route", "mining_status").contains(tool)) return "gathering";
    if (Set.of("swim_out", "unstick").contains(tool)) return "movement";
    if (tool.startsWith("mine") || tool.equals("chop_wood") || tool.startsWith("collect"))
      return "gathering";
    if (tool.equals("hunt_mobs")) return "combat";
    if (tool.contains("recipe") || tool.equals("search_items")) return "recipes";
    if (tool.contains("library") || tool.contains("skill")) return "skills";
    return "observation";
  }

  static boolean mutates(String tool, JsonObject args) {
    if ("material_prep".equals(tool)) return !MaterialPrepArgs.isReadOnly(args);
    if (tool != null && tool.startsWith("blueprint_")) return BlueprintOperations.recordsChange(tool, args);
    return mutates(tool);
  }

  public static boolean mutates(String tool) {
    return Set.of(
            "run_order",
            "prepare_bag",
            "resume_order",
            "blueprint_build",
            "terraform_run",
            "terraform_control",
            "rollback_journal",
            "policy_whitelist")
        .contains(tool)
        || Rules.WRITE.contains(tool)
        || Set.of(
                "select_slot",
                "open_inventory",
                "close_screen",
                "use_entity",
                "drop_inventory",
                "run_library_skill",
                "run_skill",
                "run_preset",
                "work_session",
                "farm_cycle",
                "craft_item",
                "smelt_item",
                "prepare_workshop",
                "transport",
                "restock")
            .contains(tool);
  }

  public static String dependency(String tool) {
    if (tool.startsWith("ae_")) return "ae2";
    if (tool.startsWith("rs_")) return "refinedstorage";
    if (Set.of(
            "search_items",
            "lookup_recipes",
            "recipe_details",
            "show_recipe",
            "jei_transfer_recipe")
        .contains(tool)) return "jei";
    return "";
  }

  public static JsonObject describe(String query, Set<String> installed) {
    var o = new JsonObject();
    o.addProperty("schema_version", 1);
    var entries = new JsonArray();
    for (String name : new TreeSet<>(Rules.TOOLS)) {
      String f = family(name), dep = dependency(name);
      if (query != null && !query.isBlank() && !name.contains(query) && !f.contains(query))
        continue;
      var r = new JsonObject();
      r.addProperty("tool", name);
      r.addProperty("family", f);
      r.addProperty("write", mutates(name));
      r.addProperty("dependency", dep);
      r.addProperty("component_present", dep.isEmpty() || installed.contains(dep));
      r.addProperty(
          "availability",
          !dep.isEmpty() && !installed.contains(dep)
              ? "missing_component"
              : "runtime_preconditions_apply");
      r.addProperty(
          "preconditions",
          "takeover for actions; current world/mode/menu/permissions checked at execution");
      r.addProperty(
          "evidence", "tool-specific actual state/receipts; returned is not business success");
      entries.add(r);
    }
    o.add("capabilities", entries);
    o.addProperty("legacy_tool_names_preserved", true);
    o.addProperty("open_skill_bundle_schema", 2);
    o.addProperty("universal_custom_machine_support", false);
    return o;
  }
}
