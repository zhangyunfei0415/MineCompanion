package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Independent NeoForge tests for 0.9.3rc1 regression fixes, NeoForge tool schema parity (228),
 * ToolMenu budget invariants, and the 12 SettingsCatalog search keywords.
 */
class Rc1RegressionAndSurfaceTest {
  @Test
  void toolSurfaceParityMatches230AndToolMenuFarmingStaysBounded() {
    var all = ToolSchemas.all();
    assertEquals(Rules.TOOLS.size(), all.size());
    assertEquals(230, all.size());
    assertTrue(Rules.TOOLS.contains("inspect_crosshair"));
    assertTrue(Rules.TOOLS.contains("use_crosshair"));
    assertTrue(Rules.TOOLS.contains("material_prep"));
    assertTrue(Rules.TOOLS.contains("craft_grid"));
    assertTrue(Rules.TOOLS.contains("configure_pipe"));
    assertFalse(Rules.WRITE.contains("inspect_crosshair"));
    assertTrue(Rules.WRITE.contains("use_crosshair"));
    assertTrue(Rules.WRITE.contains("material_prep"));
    assertTrue(Rules.WRITE.contains("craft_grid"));
    assertTrue(Rules.WRITE.contains("configure_pipe"));
    assertTrue(ControlPolicy.needsInputPermission("use_crosshair"));
    assertFalse(ControlPolicy.needsInputPermission("inspect_crosshair"));

    var farming = ToolMenu.select(all, "farming-check", "帮我种小麦并收割", Set.of(), true);
    assertTrue(farming.size() <= 38, "farming profile grew too large: " + farming.size());
  }

  @Test
  void preDispatchGateRejectsUnfocusedAndThreatActiveWrites() {
    Store.Config cfg = new Store.Config();
    cfg.permission = "FULL";
    cfg.fullGameControl = true;
    PreDispatchGate.Env unfocused =
        new PreDispatchGate.Env() {
          @Override
          public boolean enabled() {
            return true;
          }

          @Override
          public boolean inputFocusPermitted() {
            return false;
          }

          @Override
          public boolean recovering() {
            return false;
          }

          @Override
          public Store.Config config() {
            return cfg;
          }

          @Override
          public CommandProfile commands() {
            return new CommandProfile();
          }

          @Override
          public boolean recoveryAllows(String tool) {
            return false;
          }

          @Override
          public boolean needsInputPermission(String tool) {
            return ControlPolicy.needsInputPermission(tool);
          }

          @Override
          public boolean playerCommand(String command, CommandProfile profile) {
            return false;
          }

          @Override
          public boolean askApproved() {
            return false;
          }
        };
    var resUnfocused = PreDispatchGate.check("use_crosshair", new JsonObject(), unfocused);
    assertEquals(PreDispatchGate.Kind.REFUSED, resUnfocused.kind());
    assertTrue(resUnfocused.message().contains("[INPUT_FOCUS]"));

    PreDispatchGate.Env threat =
        new PreDispatchGate.Env() {
          @Override
          public boolean enabled() {
            return true;
          }

          @Override
          public boolean respondingToThreat() {
            return true;
          }

          @Override
          public boolean recovering() {
            return false;
          }

          @Override
          public Store.Config config() {
            return cfg;
          }

          @Override
          public CommandProfile commands() {
            return new CommandProfile();
          }

          @Override
          public boolean recoveryAllows(String tool) {
            return false;
          }

          @Override
          public boolean needsInputPermission(String tool) {
            return ControlPolicy.needsInputPermission(tool);
          }

          @Override
          public boolean playerCommand(String command, CommandProfile profile) {
            return false;
          }

          @Override
          public boolean askApproved() {
            return false;
          }
        };
    var resThreat = PreDispatchGate.check("use_crosshair", new JsonObject(), threat);
    assertEquals(PreDispatchGate.Kind.REFUSED, resThreat.kind());
    assertTrue(resThreat.message().contains("[THREAT_ACTIVE]"));
  }

  @Test
  void blueprintPrepareSettlementAndOriginalSmeltTakeProofsWorkCorrectly() {
    var pipeline = new ToolDispatchPipeline();
    pipeline.reset("s1", "scope1", 1L);
    JsonObject prepArgs = JsonParser.parseString("{\"name\":\"ship.nbt\",\"x\":0,\"y\":64,\"z\":0}").getAsJsonObject();
    var first = pipeline.beforeDispatch("call-1", "blueprint_prepare", prepArgs, 1L, "minecraft:overworld", "fp1", List.of(), null);
    assertTrue(first.shouldExecute());
    assertTrue(pipeline.onSettled("call-1", 1L, "blueprint_prepare", prepArgs, "minecraft:overworld", "fp1", "{\"status\":\"prepared\",\"business_success\":true}", "", null));

    var second = pipeline.beforeDispatch("call-2", "blueprint_prepare", prepArgs, 1L, "minecraft:overworld", "fp2", List.of(), null);
    assertTrue(second.shouldExecute(), "Cleanly settled blueprint_prepare must not deadlock next prepare call");

    JsonObject goodEvidence =
        JsonParser.parseString("{\"synchronized\":true,\"output_taken_confirmed\":4,\"unaccounted_input\":0,\"business_success\":true}").getAsJsonObject();
    assertTrue(MaterialTransferProof.originalSmeltTake(goodEvidence, 4));
    JsonObject badUnaccounted = goodEvidence.deepCopy();
    badUnaccounted.addProperty("unaccounted_input", 2);
    assertFalse(MaterialTransferProof.originalSmeltTake(badUnaccounted, 4));
    JsonObject badBiz = goodEvidence.deepCopy();
    badBiz.addProperty("business_success", false);
    assertFalse(MaterialTransferProof.originalSmeltTake(badBiz, 4));
  }

  @Test
  void settingsCatalogTwelveHighFrequencyKeywordsRankExpectedTargetsFirst() {
    Map<String, String> expectedTopIds = new LinkedHashMap<>();
    expectedTopIds.put("解锁", "pending_recovery_review");
    expectedTopIds.put("点不掉", "pending_recovery_review");
    expectedTopIds.put("核验", "pending_recovery_review");
    expectedTopIds.put("待核实", "pending_recovery_review");
    expectedTopIds.put("AE", "pending_recovery_review");
    expectedTopIds.put("原单", "pending_recovery_review");
    expectedTopIds.put("订单", "pending_recovery_review");
    expectedTopIds.put("恢复记录", "pending_recovery_review");
    expectedTopIds.put("配频", "world_commands");
    expectedTopIds.put("NBT", "world_commands");
    expectedTopIds.put("租约", "harness_lease");
    expectedTopIds.put("开路", "navigation_terrain");

    for (var entry : expectedTopIds.entrySet()) {
      var hits = SettingsCatalog.search(entry.getKey());
      assertFalse(hits.isEmpty(), "Expected search hit for keyword: " + entry.getKey());
      assertEquals(
          entry.getValue(),
          hits.get(0).id(),
          "Wrong #1 search hit for keyword '" + entry.getKey() + "'");
    }
  }
}
