package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 0.8.9 DeepSeek B1/B2: the tool menu must stay stable inside a task and announce every change, the
 * observation must never advertise a tool the current menu omits, and the loop guard must stop
 * counting failures forever.
 */
class DeepSeekToolSurfaceTest {

  private static Set<String> names(JsonArray tools) {
    var out = new LinkedHashSet<String>();
    for (var el : tools) {
      JsonObject fn = el.getAsJsonObject().getAsJsonObject("function");
      if (fn != null && fn.has("name")) out.add(fn.get("name").getAsString());
    }
    return out;
  }

  @Test
  void commonMenuCarriesRunOrderSoTheRecommendedToolIsAlwaysCallable() {
    var common = names(ToolMenu.select(ToolSchemas.all(), "随便走走", Set.of()));
    assertTrue(common.contains("run_order"), "COMMON must include run_order: " + common);
    assertTrue(common.contains("observe_compact"));
    assertTrue(common.contains("finish"));
  }

  @Test
  void legalNextActionsOnlyOffersToolsTheCurrentMenuAnnounces() {
    var production =
        names(
            ToolMenu.select(
                ToolSchemas.all(), "sess_legal", "制作并交付八块铁锭", Set.of(), true));
    var productionActions = ObservationCompactor.legalNextActions(production);
    assertTrue(production.contains("run_order"));
    assertTrue(productionActions.contains("run_order"), "production menu announces run_order");
    assertTrue(productionActions.size() <= 3);

    var combatOnly = Set.of("observe_compact", "hunt_mobs", "finish");
    var combatActions = ObservationCompactor.legalNextActions(combatOnly);
    assertFalse(
        combatActions.contains("run_order"),
        "a menu without run_order must not be told to call run_order: " + combatActions);
    assertEquals(List.of("observe_compact", "finish"), combatActions);

    assertEquals(List.of("observe_compact", "finish"), ObservationCompactor.legalNextActions(Set.of()));
  }

  @Test
  void stageSnapshotRecordsOneSwitchPerExplicitProfileChangeAndNoneAcrossTenTurns() {
    var snapshot = new ModelContext.StageToolSnapshot();
    String task = "制作并交付八块铁锭";
    snapshot.resolve("sess_switch", true, task, () -> Set.of("jei" ), ToolSchemas::all, true);
    assertEquals("production", snapshot.currentProfile());
    assertEquals(0, snapshot.switchCount(), "the initial freeze is not a switch");
    assertFalse(snapshot.switchedSinceFreeze());
    assertTrue(snapshot.switchNote().isEmpty());

    JsonArray first = snapshot.resolve("sess_switch", true, task, () -> Set.of("jei"), ToolSchemas::all, true);
    for (int i = 0; i < 10; i++) {
      JsonArray next =
          snapshot.resolve("sess_switch", true, task, () -> Set.of("jei"), ToolSchemas::all, true);
      assertEquals(first.toString(), next.toString(), "menu must stay byte-identical for 10 turns");
    }
    assertEquals(0, snapshot.switchCount(), "ten identical turns must record no switch");

    ToolMenu.use("logistics", "sess_switch", task);
    snapshot.resolve("sess_switch", true, task, () -> Set.of("jei"), ToolSchemas::all, true);
    assertEquals(1, snapshot.switchCount());
    assertTrue(snapshot.switchedSinceFreeze());
    var history = snapshot.switchHistory();
    assertEquals(2, history.size(), "initial freeze plus one explicit switch");
    var last = history.get(history.size() - 1);
    assertEquals("explicit_profile", last.reason());
    assertEquals("production", last.previousProfile());
    assertEquals("logistics", last.profile());
    assertNotEquals(last.previousSignature(), last.signature());
    assertTrue(last.atMs() > 0L);
    assertTrue(snapshot.switchNote().contains("explicit_profile"), snapshot.switchNote());
    ToolMenu.clearTaskOverride("sess_switch");
  }

  @Test
  void instanceOverridesEvictLeastRecentlyUsedTaskNotInsertionOrder() {
    for (int i = 0; i < 70; i++) ToolMenu.use("logistics", "lru_" + i, "");
    // Touch an early survivor; inserting the next batch must evict colder entries, not this one.
    ToolMenu.use("farming", "lru_5", "");
    for (int i = 70; i < 100; i++) ToolMenu.use("logistics", "lru_" + i, "");
    assertEquals("farming", ToolMenu.profile("lru_5", ""));
    assertEquals("logistics", ToolMenu.profile("lru_99", ""));
    for (int i = 0; i < 100; i++) ToolMenu.clearTaskOverride("lru_" + i);
  }

  @Test
  void successClearsPriorFailuresSoAnActionIsNotVetoedAfterItWorks() {
    var guard = new LoopGuard();
    JsonObject args = new JsonObject();
    args.addProperty("item", "minecraft:iron_ingot");
    args.addProperty("count", 8);
    String fp = "fp_chest";

    assertEquals(
        LoopGuard.Action.ALLOW,
        guard.recordActionFailure("s1", "fetch", args, "no_space", fp, null).action());
    var second = guard.recordActionFailure("s1", "fetch", args, "no_space", fp, null);
    assertEquals(LoopGuard.Action.STOP_REPEAT, second.action());
    assertEquals("LOOP_STOP_SAME_ERROR", second.code());
    assertTrue(guard.isBlockedByRepeat("s1", "fetch", args, fp));

    assertEquals(1, guard.recordActionSuccess("s1", "fetch", args, fp));
    assertFalse(
        guard.isBlockedByRepeat("s1", "fetch", args, fp),
        "a settled success must clear the counters that were blocking this action");
    assertEquals(
        "FIRST_FAILURE_WITH_GUIDANCE",
        guard.recordActionFailure("s1", "fetch", args, "no_space", fp, null).code());
  }

  @Test
  void movingOneStepDoesNotCountAsAStateChangeButAnotherAreaDoes() {
    JsonObject base = new JsonObject();
    base.addProperty("x", 100);
    base.addProperty("y", 64);
    base.addProperty("z", -200);
    base.addProperty("screen", "game");

    JsonObject oneStep = base.deepCopy();
    oneStep.addProperty("x", 101);
    oneStep.addProperty("z", -199);

    JsonObject farAway = base.deepCopy();
    farAway.addProperty("x", 140);

    String baseFp = ObservationCompactor.computeDomainFingerprint(base);
    assertEquals(
        baseFp,
        ObservationCompactor.computeDomainFingerprint(oneStep),
        "a single step must not change the domain fingerprint");
    assertNotEquals(
        baseFp,
        ObservationCompactor.computeDomainFingerprint(farAway),
        "walking to another area must still change the fingerprint");
  }

  @Test
  void compactSummaryKeepsAReadableExcerptEvenWhenStructuredFieldsDominate() {
    var ledger = new ToolResultLedger();
    StringBuilder raw = new StringBuilder("{\"status\":\"verified\",\"payload\":\"");
    for (int i = 0; i < 4000; i++) raw.append('x');
    raw.append("\"}");
    String ref = ledger.record("run_order", "call_big_1", raw.toString());
    JsonObject compact =
        com.google.gson.JsonParser.parseString(
                ToolResultSummary.compact("run_order", "call_big_1", raw.toString(), ref))
            .getAsJsonObject();
    assertEquals("verified", compact.get("outcome").getAsString());
    assertEquals("call_big_1", compact.get("call_id").getAsString());
    assertEquals("run_order", compact.get("tool").getAsString());
    String summary = compact.get("summary").getAsString();
    assertTrue(
        summary.length() >= ToolResultSummary.MIN_SUMMARY_CHARS,
        "summary excerpt collapsed to " + summary.length() + " chars");
    assertTrue(summary.contains("[详见账本:"), "truncation must point at the full receipt");
    assertTrue(compact.has("query_hint"), "a ledger ref must stay queryable");
    assertTrue(compact.get("summary").getAsString().length() < raw.length());
  }

  @Test
  void menuSwitchHistoryIsBoundedAndResetClearsIt() {
    var snapshot = new ModelContext.StageToolSnapshot();
    String task = "制作并交付八块铁锭";
    snapshot.resolve("sess_bound", true, task, () -> Set.of(), ToolSchemas::all, true);
    String[] profiles = {"logistics", "production", "gathering", "farming", "combat", "gui"};
    for (int i = 0; i < 40; i++) {
      ToolMenu.use(profiles[i % profiles.length], "sess_bound", "");
      snapshot.resolve("sess_bound", true, task, () -> Set.of(), ToolSchemas::all, true);
    }
    assertTrue(snapshot.switchHistory().size() <= 16, "switch history must be bounded");
    assertTrue(snapshot.switchCount() > 0);
    snapshot.reset();
    assertEquals(0, snapshot.switchCount());
    assertTrue(snapshot.switchHistory().isEmpty());
    assertTrue(snapshot.switchNote().isEmpty());
    ToolMenu.clearTaskOverride("sess_bound");
  }

  @Test
  void menuMetricsReportBytesSoSchemaGrowthIsMeasurable() {
    var full = ToolSchemas.all();
    var compact = ToolMenu.select(full, "sess_metrics", "制作并交付八块铁锭", Set.of(), true);
    var fullMetrics = ToolMenu.measure("all", full);
    var compactMetrics = ToolMenu.measure("production", compact);
    assertEquals(full.size(), fullMetrics.toolCount());
    assertEquals(compact.size(), compactMetrics.toolCount());
    assertTrue(compactMetrics.toolCount() < fullMetrics.toolCount());
    assertTrue(compactMetrics.serializedBytes() < fullMetrics.serializedBytes());
    assertFalse(compactMetrics.signature().isBlank());
    assertNotEquals(fullMetrics.signature(), compactMetrics.signature());
  }

  @Test
  void selectToolProfileReportsPreviousProfileAndWhetherItChanged() {
    String task = "制作并交付八块铁锭";
    JsonObject first = ToolMenu.use("logistics", "sess_report", task);
    assertEquals("logistics", first.get("profile").getAsString());
    assertTrue(first.get("changed").getAsBoolean());
    JsonObject again = ToolMenu.use("logistics", "sess_report", task);
    assertFalse(again.get("changed").getAsBoolean());
    JsonObject auto = ToolMenu.use("auto", "sess_report", task);
    assertEquals("logistics", auto.get("previous_profile").getAsString());
    assertEquals("production", auto.get("profile").getAsString());
    assertTrue(auto.get("changed").getAsBoolean());
  }

  @Test
  void compactToolMenuIsOnByDefaultAndStillReducibleForLegacySaves() {
    assertTrue(new Store.Config().compactToolMenu, "compactToolMenu must default to true");
    assertEquals(
        220,
        ToolSchemas.all().size(),
        "the full schema stays available; only the default menu shrinks");
  }

  @Test
  void dependencyGatedToolsStayOutOfTheMenuWithoutTheirMod() {
    var absent = names(ToolMenu.select(ToolSchemas.all(), "sess_dep", "AE合成样板", Set.of(), true));
    var present =
        names(ToolMenu.select(ToolSchemas.all(), "sess_dep", "AE合成样板", Set.of("jei", "ae2"), true));
    assertFalse(absent.contains("ae_pattern_action"));
    assertTrue(present.contains("ae_pattern_action"));
  }

  @Test
  void everyCompactReceiptNamesTheNextToolAndWhetherItCanBeRepeated() {
    var ledger = new ToolResultLedger();
    String failed = ledger.record("mine_expedition", "call_fail_1", "{\"status\":\"rejected\"}");
    JsonObject failedReceipt =
        com.google.gson.JsonParser.parseString(
                ToolResultSummary.compact(
                    "mine_expedition", "call_fail_1", "{\"status\":\"rejected\"}", failed))
            .getAsJsonObject();
    assertEquals("mining_status", failedReceipt.get("next_tool").getAsString());
    assertFalse(
        failedReceipt.get("replay_safe").getAsBoolean(), "a mutating tool must never invite a replay");

    String ok = ledger.record("observe_compact", "call_ok_1", "{\"status\":\"verified\"}");
    JsonObject okReceipt =
        com.google.gson.JsonParser.parseString(
                ToolResultSummary.compact(
                    "observe_compact", "call_ok_1", "{\"status\":\"verified\"}", ok))
            .getAsJsonObject();
    assertEquals("observe_compact", okReceipt.get("next_tool").getAsString());
    assertTrue(
        okReceipt.get("replay_safe").getAsBoolean(),
        "a non-mutating tool stays replay-safe so a repeated observation is harmless");
  }
}
