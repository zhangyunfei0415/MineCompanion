package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ToolMenuTest {
  @Test
  void miningDelegationExposesThePlannerEvenInMixedTasks() {
    var tools = names(ToolMenu.select(ToolSchemas.all(), "采矿委托：找铁矿并熔炼", Set.of()));
    assertTrue(tools.containsAll(Set.of("plan_mining", "mine_expedition", "excavate_mine_route")));
    assertEquals("gathering", ToolMenu.profile("从这里开矿道，暗处插火把"));
  }
  @Test
  void fieldSkillsAreDiscoverableInTheirTaskProfiles() {
    assertEquals("construction", ToolMenu.profile("给暗处插火把照明"));
    assertEquals("gathering", ToolMenu.profile("去钓鱼"));
    assertTrue(names(ToolMenu.select(ToolSchemas.all(), "照明", Set.of()))
        .containsAll(Set.of("light_survey", "illuminate_area", "find_blocks")));
    assertEquals("construction", ToolMenu.profile("读取蓝图并用回滚日志撤销误放"));
    assertTrue(
        names(ToolMenu.select(ToolSchemas.all(), "蓝图建造", Set.of()))
            .containsAll(
                Set.of(
                    "blueprint_list",
                    "blueprint_inspect",
                    "blueprint_build",
                    "blueprint_status",
                    "rollback_journal",
                    "policy_whitelist",
                    "report_plan")));
    assertTrue(names(ToolMenu.select(ToolSchemas.all(), "钓鱼", Set.of())).contains("fish"));
    assertTrue(Rules.WRITE.containsAll(Set.of("fish", "illuminate_area")));
    assertTrue(ControlPolicy.needsInputPermission("fish"));
    assertFalse(Rules.limitedDenial("illuminate_area", true, false, true).isEmpty());
  }
  private Set<String> names(JsonArray tools) {
    var names = new HashSet<String>();
    tools.forEach(
        e -> names.add(e.getAsJsonObject().getAsJsonObject("function").get("name").getAsString()));
    return names;
  }

  @Test
  void farmingMenuOmitsCombatAndExposesTaskInterfaceAndSwitch() {
    var tools = names(ToolMenu.select(ToolSchemas.all(), "种植和收割", Set.of("jei", "ae2")));
    assertTrue(
        tools.containsAll(
            Set.of(
                "farm_cycle", "task_submit", "task_status", "select_tool_profile", "stow_cursor")));
    assertFalse(tools.contains("hunt_mobs"));
    assertTrue(tools.size() <= 38);
  }

  @Test
  void productionOnlyIncludesOptionalCapabilitiesWhenInstalled() {
    var absent = names(ToolMenu.select(ToolSchemas.all(), "AE合成样板", Set.of()));
    assertFalse(absent.contains("jei_transfer_recipe"));
    assertFalse(absent.contains("ae_pattern_action"));
    var present = names(ToolMenu.select(ToolSchemas.all(), "AE合成样板", Set.of("jei", "ae2")));
    assertTrue(
        present.containsAll(
            Set.of("jei_transfer_recipe", "ae_workflow_state", "ae_pattern_action")));
  }

  @Test
  void requestedProfileAffectsOnlyThatTaskAndNeverAddsUnknownTools() {
    ToolMenu.use("gui", "profile-test-task");
    assertEquals("gui", ToolMenu.profile("profile-test-task"));
    assertEquals("logistics", ToolMenu.profile("搬运铁锭"));
    assertThrows(IllegalArgumentException.class, () -> ToolMenu.use("root", "profile-test-task"));
    ToolMenu.use("auto", "profile-test-task");
  }

  @Test
  void p1CraftAndDeliverEightIronIngotsRoutesToProductionWithOrders() {
    String taskText = "制作并交付八块铁锭";
    assertEquals("production", ToolMenu.profile("sess_craft_deliver", taskText));
    var tools = names(ToolMenu.select(ToolSchemas.all(), "sess_craft_deliver", taskText, Set.of(), true));
    assertTrue(
        tools.containsAll(
            Set.of(
                "run_order",
                "logistics_status",
                "resume_order",
                "craft_item",
                "smelt_item",
                "fetch",
                "deposit",
                "observe_compact",
                "task_result")));
    assertFalse(tools.contains("hunt_mobs"));
  }

  @Test
  void p1LevelFarmlandRoutesToConstructionWithTerraformTools() {
    String taskText = "把农田整平";
    assertEquals("construction", ToolMenu.profile("sess_terraform", taskText));
    var tools = names(ToolMenu.select(ToolSchemas.all(), "sess_terraform", taskText, Set.of(), true));
    assertTrue(
        tools.containsAll(
            Set.of("terraform_preview", "terraform_run", "terraform_control", "observe_compact")));
    assertFalse(tools.contains("farm_cycle"));
  }

  @Test
  void p1BuildPlatformThenFarmStartsConstructionAndSwitchesExplicitly() {
    String taskId = "sess_platform_then_farm";
    String taskText = "先搭平台再农作";
    assertEquals("construction", ToolMenu.profile(taskId, taskText));
    var stage1 = names(ToolMenu.select(ToolSchemas.all(), taskId, taskText, Set.of(), true));
    assertTrue(stage1.containsAll(Set.of("preview_platform", "build_platform", "select_tool_profile")));

    JsonObject switched = ToolMenu.use("farming", taskId, taskText);
    assertEquals("farming", switched.get("profile").getAsString());
    var stage2 = names(ToolMenu.select(ToolSchemas.all(), taskId, taskText, Set.of(), true));
    assertTrue(stage2.containsAll(Set.of("farm_cycle", "plant_crops", "harvest_replant")));
    assertFalse(stage2.contains("build_platform"));
    ToolMenu.clearTaskOverride(taskId);
  }

  @Test
  void p1TwoInstancesWithSameTextNeverInheritManualProfileOverride() {
    String sameText = "制作并交付八块铁锭";
    ToolMenu.use("gui", "inst_A", sameText);
    assertEquals("gui", ToolMenu.profile("inst_A", sameText));
    assertEquals("production", ToolMenu.profile("inst_B", sameText));
    ToolMenu.clearTaskOverride("inst_A");
  }

  @Test
  void p1StageToolSnapshotFreezesOrderAndSignatureAcrossTenConsecutiveTurns() {
    var snapshot = new ModelContext.StageToolSnapshot();
    String taskId = "sess_10_turns";
    String taskText = "制作并交付八块铁锭";
    JsonArray first =
        snapshot.resolve(taskId, true, taskText, () -> Set.of("jei"), ToolSchemas::all, true);
    String firstSig = ToolMenu.signature(first);
    assertEquals("production", snapshot.currentProfile());
    for (int turn = 2; turn <= 10; turn++) {
      JsonArray next =
          snapshot.resolve(taskId, true, taskText, () -> Set.of("jei"), ToolSchemas::all, true);
      assertEquals(firstSig, ToolMenu.signature(next), "Tool menu signature changed on turn " + turn);
      assertEquals(first.toString(), next.toString());
    }
    ToolMenu.use("logistics", taskId, taskText);
    JsonArray afterSwitch =
        snapshot.resolve(taskId, true, taskText, () -> Set.of("jei"), ToolSchemas::all, true);
    assertNotEquals(firstSig, ToolMenu.signature(afterSwitch));
    assertEquals("logistics", snapshot.currentProfile());
    ToolMenu.clearTaskOverride(taskId);
  }

  @Test
  void p1CompactMenuSizesAndNumericCatalogBaselineRemainBounded() {
    JsonArray full = ToolSchemas.all();
    var fullMetrics = ToolMenu.measure("all", full);
    assertEquals(227, fullMetrics.toolCount());
    for (String sampleTask :
        List.of("制作并交付八块铁锭", "把农田整平", "先搭平台再农作", "种植和收割", "搬运铁锭")) {
      String prof = ToolMenu.profile("metric_" + sampleTask.hashCode(), sampleTask);
      JsonArray selected = ToolMenu.select(full, "metric_" + sampleTask.hashCode(), sampleTask, Set.of(), true);
      var m = ToolMenu.measure(prof, selected);
      assertTrue(m.toolCount() < 75, "Compact profile " + prof + " too large: " + m.toolCount());
      assertTrue(m.serializedBytes() < fullMetrics.serializedBytes());
      var mNames = names(selected);
      assertTrue(mNames.containsAll(Set.of("observe_compact", "task_status", "task_result", "select_tool_profile", "finish")));
    }
    String aeHint = ToolMenu.entryHintForTool("ae_pattern_action", Set.of());
    assertTrue(aeHint.contains("ae2"));
    String farmHint = ToolMenu.entryHintForTool("farm_cycle", Set.of());
    assertTrue(farmHint.contains("select_tool_profile") && farmHint.contains("farming"));
  }

  @Test
  void vanillaProductionAndLogisticsAlwaysOfferRecipesAndOrdinaryChests() {
    var production = names(ToolMenu.select(ToolSchemas.all(), "制作机械零件", Set.of()));
    var logistics = names(ToolMenu.select(ToolSchemas.all(), "搬运普通箱材料", Set.of()));
    for (var tools : List.of(production, logistics)) {
      assertTrue(tools.containsAll(Set.of("lookup_client_recipes", "open_container", "fetch")));
      assertFalse(tools.stream().anyMatch(n -> n.startsWith("rs_") || n.startsWith("ae_")));
      assertFalse(tools.contains("lookup_recipes"));
    }
    assertTrue(production.containsAll(Set.of("craft_batch", "craft_item", "blueprint_prepare")));
    assertTrue(ObservationCompactor.legalNextActions(production, "production", "")
        .contains("lookup_client_recipes"));
  }

  @Test
  void constructionKeepsCaptureAndPreparationAndNetworkAdaptersStayIndependent() {
    var construction = names(ToolMenu.select(ToolSchemas.all(), "把现场扫描并制作一份蓝图", Set.of()));
    assertTrue(construction.containsAll(Set.of("blueprint_capture", "blueprint_prepare", "blueprint_build")));
    for (String task : List.of("制作零件", "搬运物资")) {
      var rs = names(ToolMenu.select(ToolSchemas.all(), task, Set.of("refinedstorage")));
      assertTrue(rs.containsAll(Set.of("rs_inventory", "rs_fetch", "rs_deposit")));
      assertFalse(rs.contains("ae_inventory"));
      assertFalse(rs.contains("jei_transfer_recipe"));
      var ae = names(ToolMenu.select(ToolSchemas.all(), task, Set.of("ae2")));
      assertTrue(ae.containsAll(Set.of("ae_inventory", "ae_fetch", "ae_deposit")));
      assertFalse(ae.contains("rs_inventory"));
    }
  }
}
