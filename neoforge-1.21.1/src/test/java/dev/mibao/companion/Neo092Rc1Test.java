package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.lwjgl.glfw.GLFW;

class Neo092Rc1Test {

  @Test
  void triggerControlDispatchedNeverPromotesToVerifiedMutated() {
    JsonObject res =
        GuiProfileActions.triggerDispatchedResult(
            "side_top", true, false, false, true, Map.of(0, 10), Map.of(0, 11));
    assertEquals("dispatched", res.get("status").getAsString());
    assertFalse(res.get("business_success").getAsBoolean());
    assertTrue(res.getAsJsonObject("data_delta").has("0"));

    JsonObject outcomeObj = ActionOutcome.describe(res.toString());
    String outcome = outcomeObj.get("outcome").getAsString();
    assertNotEquals("verified", outcome);
    assertFalse(ToolResultLedger.isVerifiedMutated(true, outcome, res));
  }

  @Test
  void aePlanSummaryCountsEntriesAndMissingTotalsWithoutMutatingState() {
    JsonObject state = new JsonObject();
    state.addProperty("kind", "CraftConfirmMenu");
    state.addProperty("no_cpu", false);
    state.addProperty("cpu_bytes", 16384L);
    state.addProperty("calculating", false);
    state.addProperty("simulation", true);
    state.addProperty("used_bytes", 2400L);
    JsonArray plan = new JsonArray();
    for (long missing : new long[] {0L, 5L, 3L}) {
      JsonObject row = new JsonObject();
      row.addProperty("missing", missing);
      plan.add(row);
    }
    state.add("plan", plan);

    JsonObject summary = AeWorkflowBridge.buildPlanSummary(state);
    assertNotNull(summary);
    assertEquals(3, summary.get("plan_entry_count").getAsInt());
    assertEquals(2, summary.get("missing_entry_count").getAsInt());
    assertEquals(8L, summary.get("total_missing").getAsLong());
    assertTrue(summary.get("has_missing").getAsBoolean());
    assertEquals(2400L, summary.get("used_bytes").getAsLong());
    assertEquals(16384L, summary.get("cpu_bytes").getAsLong());
    assertTrue(summary.get("simulation").getAsBoolean());

    assertNull(AeWorkflowBridge.buildPlanSummary(null));
    JsonObject other = new JsonObject();
    other.addProperty("kind", "CraftAmountMenu");
    assertNull(AeWorkflowBridge.buildPlanSummary(other));
  }

  @Test
  void toolMenuResolveProfileSwitchesByMenuAndHonorsExplicitOverride() {
    assertEquals("production", ToolMenu.resolveProfile("", "挖铁矿", "CraftConfirmMenu"));
    assertEquals("gui", ToolMenu.resolveProfile("", "挖铁矿", "ftbquests:QuestScreen"));
    assertEquals("gui", ToolMenu.resolveProfile("", "挖铁矿", "container:minecraft:chest"));
    assertEquals(
        "logistics", ToolMenu.resolveProfile("", "把箱子里的铁拿过来", "container:minecraft:chest"));
    assertEquals("production", ToolMenu.resolveProfile("", "打开AE2合成界面", ""));

    String session = "override-test-session";
    try {
      ToolMenu.use("gathering", session, "ae合成");
      assertEquals("gathering", ToolMenu.resolveProfile(session, "ae合成", "CraftConfirmMenu"));
    } finally {
      ToolMenu.clearTaskOverride(session);
    }

    JsonArray prodTools =
        ToolMenu.select(ToolSchemas.all(), "", "ae合成", "", Set.of("ae2", "jei"), false);
    JsonArray guiTools =
        ToolMenu.select(ToolSchemas.all(), "", "打开任务书", "", Set.of("ae2", "jei"), false);
    assertTrue(hasTool(prodTools, "machine_adapters"));
    assertTrue(hasTool(guiTools, "machine_adapters"));
  }

  @Test
  void stageToolSnapshotFreezesWithinMenuAndSwitchesOnMenuChange() {
    var snapshot = new ModelContext.StageToolSnapshot();
    String task = "去挖矿并收拾箱子";
    Set<String> mods = Set.of("ae2", "jei");

    JsonArray first = snapshot.resolve("s1", true, task, "", () -> mods, ToolSchemas::all, false);
    String sig1 = ToolMenu.signature(first);
    JsonArray second = snapshot.resolve("s1", true, task, "", () -> mods, ToolSchemas::all, false);
    assertEquals(sig1, ToolMenu.signature(second));
    assertEquals(0, snapshot.switchCount());

    JsonArray chestTools =
        snapshot.resolve(
            "s1", true, task, "container:minecraft:chest", () -> mods, ToolSchemas::all, false);
    assertEquals("gui", snapshot.currentProfile());
    assertTrue(snapshot.switchedSinceFreeze());
    assertTrue(snapshot.switchNote().contains("menu_context_switch"));
    assertTrue(hasTool(chestTools, "inspect_gui"));

    JsonArray aeTools =
        snapshot.resolve("s1", true, task, "CraftConfirmMenu", () -> mods, ToolSchemas::all, false);
    assertEquals("production", snapshot.currentProfile());
    assertTrue(hasTool(aeTools, "ae_craft_plan"));
    assertNotEquals(sig1, ToolMenu.signature(aeTools));
  }

  @Test
  void capabilityCatalogSupportsFamilyOverviewAliasesAndFullEscape() {
    Set<String> mods = Set.of("ae2", "jei");

    JsonObject overview = CapabilityCatalog.describe("", mods);
    assertEquals("family_overview", overview.get("mode").getAsString());
    assertEquals(0, overview.getAsJsonArray("capabilities").size());
    assertTrue(overview.getAsJsonArray("families").size() >= 6);

    JsonObject full = CapabilityCatalog.describe("*", mods);
    assertEquals("all", full.get("mode").getAsString());
    assertEquals(Rules.TOOLS.size(), full.getAsJsonArray("capabilities").size());

    JsonObject mech = CapabilityCatalog.describe("机械动力", mods);
    assertTrue(mech.get("total_matches").getAsInt() > 0);
    assertTrue(hasCatalogTool(mech.getAsJsonArray("capabilities"), "machine_adapters", null));

    JsonObject questZh = CapabilityCatalog.describe("任务书", mods);
    JsonObject questId = CapabilityCatalog.describe("ftbquests", mods);
    assertTrue(hasCatalogTool(questZh.getAsJsonArray("capabilities"), "quest_book_open", "gui"));
    assertTrue(hasCatalogTool(questId.getAsJsonArray("capabilities"), "quest_book_act", "gui"));

    JsonObject ae = CapabilityCatalog.describe("ae2", mods);
    assertTrue(hasCatalogTool(ae.getAsJsonArray("capabilities"), "ae_craft_plan", "production"));
  }

  @Test
  void slimSystemPromptAndProfileNotesStayCompact() {
    String rules = StablePromptLayout.fixedSystemRules(true);
    int utf8Bytes = rules.getBytes(StandardCharsets.UTF_8).length;
    assertTrue(utf8Bytes < 4500, "Expected slim CORE_RULES < 4500 bytes, got " + utf8Bytes);

    String prodNotes = StablePromptLayout.profileNotes("production", Set.of("ae_craft_plan"));
    assertTrue(prodNotes.contains("AE下单"));
    assertTrue(prodNotes.contains("配方"));

    String guiNotes = StablePromptLayout.profileNotes("gui", Set.of("quest_book_open"));
    assertTrue(guiNotes.contains("FTB任务书"));
    assertTrue(guiNotes.contains("stow_cursor"));
  }

  @Test
  void pressLedgerReconcilesConsecutiveMissingTicksAndNonDeepSeekEnforcesHardBudget() {
    var ledger = new WatchMode.PressLedger();
    long win = 99L;
    ledger.record(win, GLFW.GLFW_KEY_W, 17, true, null);

    // Tick 1 missing: must not release prematurely
    assertTrue(ledger.reconcile((w, k) -> false, 2).isEmpty());
    // Tick 2 pressed again: miss counter resets
    assertTrue(ledger.reconcile((w, k) -> true, 2).isEmpty());
    // Tick 3 missing (only 1 consecutive tick after reset): must not release
    assertTrue(ledger.reconcile((w, k) -> false, 2).isEmpty());
    // Tick 4 missing (2 consecutive ticks): releases cleanly
    var released = ledger.reconcile((w, k) -> false, 2);
    assertEquals(1, released.size());
    assertEquals(GLFW.GLFW_KEY_W, released.get(0).key());
    assertTrue(ledger.reconcile((w, k) -> false, 2).isEmpty());

    // Non-DeepSeek (GEMINI & GENERIC_CHAT) prepareFinalWire enforces hardBudget cleanly
    ProviderCapabilities.Profile gemini =
        ProviderCapabilities.resolve(
            "GEMINI", "https://generativelanguage.googleapis.com", "gemini-2.5-flash", "AUTO");
    JsonObject obs = new JsonObject();
    obs.addProperty("role", "user");
    obs.addProperty("content", "当前真实游戏状态：正常");
    var reqTooTight =
        new ModelContext.StableRequest(
            StablePromptLayout.fixedSystemMessage(true),
            null,
            List.of(),
            obs,
            new JsonArray(),
            256,
            200,
            200,
            new ReasoningVault(),
            gemini,
            "s-budget",
            "test");
    ModelContext.PreparedWire blocked =
        ModelContext.prepareFinalWire(
            reqTooTight, "gemini-2.5-flash", "DEFAULT", "MEDIUM", "MEDIUM", false, false);
    assertFalse(blocked.ok());
    assertEquals("CONTEXT_OVER_BUDGET", blocked.errorCode());

    ProviderCapabilities.Profile mini =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.openai.com/v1/chat/completions", "gpt-4o-mini", "AUTO");
    var reqOk =
        new ModelContext.StableRequest(
            StablePromptLayout.fixedSystemMessage(true),
            null,
            List.of(),
            obs,
            new JsonArray(),
            256,
            40000,
            60000,
            new ReasoningVault(),
            mini,
            "s-mini",
            "test");
    ModelContext.PreparedWire ok =
        ModelContext.prepareFinalWire(
            reqOk, "gpt-4o-mini", "DEFAULT", "MEDIUM", "MEDIUM", false, true);
    assertTrue(ok.ok());
    assertNotNull(ok.wireBody());
    assertFalse(ok.wireBody().get("stream").getAsBoolean());
  }

  private static boolean hasTool(JsonArray tools, String name) {
    for (JsonElement el : tools) {
      if (el.isJsonObject()
          && el.getAsJsonObject().has("function")
          && name.equals(el.getAsJsonObject().getAsJsonObject("function").get("name").getAsString())) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasCatalogTool(JsonArray arr, String name, String expectedProfile) {
    for (JsonElement el : arr) {
      if (!el.isJsonObject()) continue;
      JsonObject obj = el.getAsJsonObject();
      if (name.equals(obj.get("tool").getAsString())) {
        return expectedProfile == null
            || expectedProfile.equals(obj.get("suggested_profile").getAsString());
      }
    }
    return false;
  }
}
