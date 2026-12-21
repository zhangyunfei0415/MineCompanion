package dev.mibao.companion.neo.ui;

import static org.junit.jupiter.api.Assertions.*;

import dev.mibao.companion.neo.contract.NeoCapabilityRegistry;
import dev.mibao.companion.neo.contract.NeoSettingsPort;
import dev.mibao.companion.neo.contract.WorkJournalPort;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class NeoUiStudioTest {

  @Test
  void allSixThemesSatisfyContrastInvariantsAndFallbacks() {
    assertEquals(List.of("霓虹", "霓虹亮", "深海", "纸白", "终端", "原版"), NeoUiTheme.ALL);
    for (String id : NeoUiTheme.ALL) {
      NeoUiTheme t = NeoUiTheme.of(id);
      assertEquals(id, t.id());
      assertEquals("纸白".equals(id) || "霓虹亮".equals(id), t.light());
      assertNotEquals(t.windowBg(), t.text());
      assertNotEquals(t.cardBg(), t.accent());
      assertFalse(t.shortBadge().isBlank());
      assertTrue(NeoUiTheme.contrastRatio(t.text(), t.windowBg()) >= 7.0, id + " text/windowBg");
      assertTrue(NeoUiTheme.contrastRatio(t.text(), t.cardBg()) >= 7.0, id + " text/cardBg");
      assertTrue(NeoUiTheme.contrastRatio(t.textSecondary(), t.cardBg()) >= 4.5, id + " sec/cardBg");
      assertTrue(NeoUiTheme.contrastRatio(t.textMuted(), t.cardBg()) >= 4.5, id + " muted/cardBg");
      assertTrue(NeoUiTheme.contrastRatio(t.textOnAccent(), t.accent()) >= 4.5, id + " onAccent/accent");
      assertTrue(NeoUiTheme.contrastRatio(t.accent(), t.cardBg()) >= 4.5, id + " accent/cardBg");
      int bg85 = t.hudBg(85);
      assertTrue(((bg85 >>> 24) & 0xff) >= 200);
      NeoUiTheme toggled = NeoUiTheme.of(t.toggledLightDarkId());
      assertTrue(NeoUiTheme.ALL.contains(toggled.id()));
      assertNotEquals(t.light(), toggled.light(), id + " toggle flips polarity");
    }
    assertTrue(NeoUiTheme.of("霓虹").isAurora());
    assertTrue(NeoUiTheme.of("霓虹亮").isAurora());
    assertFalse(NeoUiTheme.of("深海").isAurora());
    assertEquals("霓虹", NeoUiTheme.of(null).id());
    assertEquals("霓虹", NeoUiTheme.of("missing").id());
    assertEquals(0x80ffffff, NeoUiTheme.withAlpha(0xffffffff, 128));
    assertEquals(0xff808080, NeoUiTheme.lerpColor(0xff000000, 0xffffffff, 0.5f));
  }

  @Test
  void presetsAndMentionTriggersDeduplicateCaseInsensitively() {
    var all = NeoPersonaPresets.all();
    assertEquals(4, all.size());
    for (var preset : all) {
      assertFalse(preset.id().isBlank());
      assertFalse(preset.label().isBlank());
      assertFalse(preset.content().isBlank());
      assertTrue(
          preset.content().contains("不虚构")
              || preset.content().contains("绝不硬编")
              || preset.content().contains("真实回执")
              || preset.content().contains("事实"),
          preset.id());
    }
    assertEquals("DEEPSEEK", NeoPersonaPresets.forAvatar("DEEPSEEK").id());
    assertEquals("CHATGPT", NeoPersonaPresets.forAvatar("CHATGPT").id());
    assertEquals("GEMINI", NeoPersonaPresets.forAvatar("GEMINI").id());
    assertEquals("DEFAULT", NeoPersonaPresets.forAvatar("UNKNOWN").id());

    var triggers =
        NeoPersonaPresets.activeMentionTriggers(
            "Jull", "BotPlayer", "小勤, jull；勤宝，botplayer;  ");
    assertEquals(List.of("Jull", "BotPlayer", "小勤", "勤宝"), triggers);

    assertEquals(List.of("小勤"), NeoPersonaPresets.activeMentionTriggers("小勤", "", "  "));
  }

  @Test
  void sessionDraftsWhitelistAndCommandSubmitCleanup() {
    assertTrue(NeoDraftStore.isPersistableDraftKey("persona/name"));
    assertTrue(NeoDraftStore.isPersistableDraftKey("persona/doc_persona"));
    assertTrue(NeoDraftStore.isPersistableDraftKey("persona/prev_persona"));
    assertTrue(NeoDraftStore.isPersistableDraftKey("mention/aliases"));
    assertFalse(NeoDraftStore.isPersistableDraftKey("command"));
    assertFalse(NeoDraftStore.isPersistableDraftKey("api/key"));
    assertFalse(NeoDraftStore.isPersistableDraftKey("model/main_profile"));
    assertFalse(NeoDraftStore.isPersistableDraftKey(null));

    Map<String, String> session = new HashMap<>();
    var store = new NeoDraftStore(session);
    store.saveDrafts(
        Map.of(
            "persona/doc_persona", "custom persona draft",
            "mention/aliases", "小勤,勤宝",
            "command", "mine 16 iron",
            "model/main_profile", "secret-profile"));

    assertEquals(
        Set.of("persona/doc_persona", "mention/aliases"),
        session.keySet());
    assertFalse(session.containsKey("command"));
    assertFalse(session.containsKey("model/main_profile"));

    // Simulate Esc & reopen
    var reopened = new NeoDraftStore(session);
    assertEquals("custom persona draft", reopened.value("persona/doc_persona", "fallback"));
    assertEquals("小勤,勤宝", reopened.value("mention/aliases", ""));
    assertEquals("", reopened.value("command", ""));

    // Clear command on submit leaves persona/* and mention/aliases intact
    reopened.putDirty("command", "dig tunnel", "");
    reopened.clearCommandOnSubmit();
    assertFalse(reopened.hasKey("command"));
    assertEquals("custom persona draft", reopened.value("persona/doc_persona", ""));
    assertEquals("小勤,勤宝", reopened.value("mention/aliases", ""));
  }

  @Test
  void oneStepUndoRestoresPriorDraftAcrossPresetOrClipboardImport() {
    Map<String, String> session = new HashMap<>();
    var store = new NeoDraftStore(session);
    String saved = "initial saved persona";

    // User types a custom draft first
    store.putDirty("persona/doc_persona", "user typed draft", saved);
    assertTrue(store.hasPrefix("persona/doc_persona"));

    // User loads preset -> previous draft is captured in persona/prev_persona
    String preset = NeoPersonaPresets.forAvatar("GEMINI").content();
    store.stageDocWithUndo("persona/doc_persona", "persona/prev_persona", preset, saved);
    assertEquals(preset, store.value("persona/doc_persona", saved));
    assertTrue(store.hasKey("persona/prev_persona"));
    assertEquals("user typed draft", store.value("persona/prev_persona", ""));

    // Undo restores "user typed draft" and clears undo slot
    assertTrue(store.undoDoc("persona/doc_persona", "persona/prev_persona", saved));
    assertEquals("user typed draft", store.value("persona/doc_persona", saved));
    assertFalse(store.hasKey("persona/prev_persona"));
    assertFalse(store.undoDoc("persona/doc_persona", "persona/prev_persona", saved));
  }

  @Test
  void memoryModelsRenderTolerantRedactedDialogueWorkJournalAndCapabilities() throws Exception {
    var settings = new FakeSettingsPort();
    settings.update(
        s -> {
          s.name = "星灵";
          s.mentionAliases = "小星,star";
          s.avatar = "GEMINI";
        });
    settings.savePersona(NeoPersonaPresets.forAvatar("GEMINI").content());
    settings.savePreferences("简洁汇报，不虚构未开箱数量");
    settings.addDialogue(1000L, "minecraft:overworld", "user", "帮我取 32 个铁锭");
    settings.addDialogue(2000L, "minecraft:overworld", "assistant", "Bearer sk-secret123456");
    settings.addDialogue(3000L, "minecraft:the_nether", "halt", "key=my-live-token 急停");
    settings.skippedMalformed = 2;

    var dialogue =
        NeoMemoryModels.buildDialogueView(
            settings.recentDialogue(30), settings.snapshot().name(), "my-live-token");
    assertEquals(2, dialogue.skippedMalformed());
    assertEquals(3, dialogue.entries().size());
    // Reverse chronological order
    assertEquals("中断", dialogue.entries().get(0).speaker());
    assertEquals("key=[隐藏密钥] 急停", dialogue.entries().get(0).text());
    assertEquals("星灵", dialogue.entries().get(1).speaker());
    assertEquals("内容已隐藏：可能包含凭据", dialogue.entries().get(1).text());
    assertEquals("你", dialogue.entries().get(2).speaker());
    assertEquals("帮我取 32 个铁锭", dialogue.entries().get(2).text());

    var journal = new FakeWorkJournalPort();
    var order =
        journal.createOrder(
            "local/test",
            UUID.randomUUID().toString(),
            "Steve",
            "MEMBER",
            "送 64 个铁锭到材料箱",
            "minecraft:iron_ingot",
            64,
            "HARNESS");
    journal.recordVerifiedDelivery(order.workId(), "local/test", "HARNESS", 24, "chest-1");
    var rows =
        NeoMemoryModels.buildWorkOrderRows(
            journal.list("local/test", "", "", 0, 20), journal);
    assertEquals(1, rows.size());
    assertEquals(64, rows.getFirst().target());
    assertEquals(24, rows.getFirst().verifiedDelivered());

    var registry = new NeoCapabilityRegistry();
    var capRows = NeoMemoryModels.buildIntegrationRows(registry);
    assertTrue(capRows.size() >= 7);
    assertTrue(capRows.stream().noneMatch(r -> r.verified() || r.available()));
    assertTrue(capRows.stream().allMatch(r -> "未核验/未就绪".equals(r.statusLabel())));

    registry.register(
        new NeoCapabilityRegistry.CapabilityStatus(
            "jei", "JEI (Just Enough Items)", true, true, "19.70.0.469", "已核验"));
    var updatedRows = NeoMemoryModels.buildIntegrationRows(registry);
    var jei = updatedRows.stream().filter(r -> r.id().equals("jei")).findFirst().orElseThrow();
    assertEquals("已核验可用", jei.statusLabel());
  }

  @Test
  void navigationLayoutRoutesAndSettingsCatalogStayConsistent() {
    var layout = NeoDeskLayout.of(800, 480);
    assertEquals(2, layout.columns());
    assertTrue(layout.columnWidth() > 100);
    assertEquals(1, NeoDeskLayout.of(320, 240).columns());

    for (int i = 0; i < NeoSettingsCatalog.ALL.size(); i++) {
      var entry = NeoSettingsCatalog.ALL.get(i);
      assertTrue(entry.page() >= 0 && entry.page() <= 6, entry.id());
    }
    assertTrue(
        NeoSettingsCatalog.search("鲸娘 模板").stream().anyMatch(e -> e.page() == 2));
    assertTrue(
        NeoSettingsCatalog.search("主题 gemini").stream().anyMatch(e -> e.page() == 5));
    assertEquals(2, NeoDeskRoute.of(16, true).page());
    assertEquals(7, NeoDeskRoute.of(18, false).page());
  }

  private static final class FakeSettingsPort implements NeoSettingsPort {
    private SettingsSnapshot snap =
        new SettingsSnapshot(
            "小勤",
            "",
            "",
            "",
            "HARNESS",
            "霓虹",
            "DEEPSEEK",
            "MOE",
            true,
            "MAIN_FIRST",
            90,
            true,
            false,
            false,
            false,
            "",
            "default",
            "off");
    private String persona = NeoPersonaPresets.DEFAULT_PERSONA;
    private String prefs = "";
    private final List<DialogueLine> dialogue = new ArrayList<>();
    private final Set<UUID> authorized = new LinkedHashSet<>();
    private boolean harnessOn;
    int skippedMalformed;
    String error = "";

    void addDialogue(long at, String dim, String kind, String text) {
      dialogue.add(new DialogueLine(at, dim, kind, text));
    }

    @Override
    public SettingsSnapshot snapshot() {
      return snap;
    }

    @Override
    public SettingsSnapshot update(Consumer<MutableSettings> mutator) {
      var m = new MutableSettings(snap);
      mutator.accept(m);
      snap = m.toSnapshot();
      return snap;
    }

    @Override
    public String personaText() {
      return persona;
    }

    @Override
    public void savePersona(String text) {
      persona = text == null ? "" : text;
    }

    @Override
    public String preferencesText() {
      return prefs;
    }

    @Override
    public void savePreferences(String text) {
      prefs = text == null ? "" : text;
    }

    @Override
    public HistoryView recentDialogue(int limit) {
      int from = Math.max(0, dialogue.size() - Math.max(1, limit));
      return new HistoryView(List.copyOf(dialogue.subList(from, dialogue.size())), skippedMalformed, error);
    }

    @Override
    public Set<UUID> authorizedPlayers() {
      return Set.copyOf(authorized);
    }

    @Override
    public boolean authorizePlayer(UUID id) {
      return id != null && authorized.add(id);
    }

    @Override
    public boolean revokePlayer(UUID id) {
      return id != null && authorized.remove(id);
    }

    @Override
    public boolean harnessEnabled() {
      return harnessOn;
    }

    @Override
    public void toggleHarness() {
      harnessOn = !harnessOn;
    }

    @Override
    public void emergencyStop() {
      harnessOn = false;
    }
  }

  private static final class FakeWorkJournalPort implements WorkJournalPort {
    private final Map<String, WorkOrder> orders = new LinkedHashMap<>();
    private int seq;

    @Override
    public WorkOrder createOrder(
        String worldScope,
        String senderUuid,
        String senderName,
        String role,
        String text,
        String targetItem,
        int targetCount,
        String driver) {
      String id = "W-" + (++seq);
      var order =
          new WorkOrder(
              id,
              worldScope,
              senderUuid,
              senderName,
              role,
              text,
              targetItem,
              targetCount,
              0,
              "ACTIVE",
              "",
              1L,
              driver,
              "",
              System.currentTimeMillis(),
              "",
              List.of());
      orders.put(id, order);
      return order;
    }

    @Override
    public WorkOrder claim(String workId, String worldScope, String claimOwner, String driver) {
      var cur = orders.get(workId);
      if (cur == null) return null;
      var next =
          new WorkOrder(
              cur.workId(),
              cur.worldScope(),
              cur.senderUuid(),
              cur.senderName(),
              cur.role(),
              cur.text(),
              cur.targetItem(),
              cur.targetCount(),
              cur.deliveredCount(),
              "ACTIVE",
              claimOwner,
              cur.claimGeneration() + 1,
              driver,
              cur.note(),
              System.currentTimeMillis(),
              cur.requestedOutcome(),
              cur.linkedOrderIds());
      orders.put(workId, next);
      return next;
    }

    @Override
    public WorkOrder recordVerifiedDelivery(
        String workId, String worldScope, String driver, int deltaDelivered, String evidenceNote) {
      var cur = orders.get(workId);
      if (cur == null) return null;
      var next =
          new WorkOrder(
              cur.workId(),
              cur.worldScope(),
              cur.senderUuid(),
              cur.senderName(),
              cur.role(),
              cur.text(),
              cur.targetItem(),
              cur.targetCount(),
              cur.deliveredCount() + deltaDelivered,
              cur.state(),
              cur.claimOwner(),
              cur.claimGeneration(),
              driver,
              evidenceNote,
              System.currentTimeMillis(),
              cur.requestedOutcome(),
              cur.linkedOrderIds());
      orders.put(workId, next);
      return next;
    }

    @Override
    public WorkOrder complete(
        String workId,
        String callerOwner,
        long claimGeneration,
        String requestedOutcome,
        String summary) {
      var cur = orders.get(workId);
      if (cur == null) return null;
      var next =
          new WorkOrder(
              cur.workId(),
              cur.worldScope(),
              cur.senderUuid(),
              cur.senderName(),
              cur.role(),
              cur.text(),
              cur.targetItem(),
              cur.targetCount(),
              cur.deliveredCount(),
              "COMPLETED",
              cur.claimOwner(),
              cur.claimGeneration(),
              cur.driver(),
              summary,
              System.currentTimeMillis(),
              requestedOutcome,
              cur.linkedOrderIds());
      orders.put(workId, next);
      return next;
    }

    @Override
    public WorkOrder cancel(String workId, String actorUuid, boolean admin, String reason) {
      var cur = orders.get(workId);
      if (cur == null) return null;
      var next =
          new WorkOrder(
              cur.workId(),
              cur.worldScope(),
              cur.senderUuid(),
              cur.senderName(),
              cur.role(),
              cur.text(),
              cur.targetItem(),
              cur.targetCount(),
              cur.deliveredCount(),
              "CANCELLED",
              cur.claimOwner(),
              cur.claimGeneration(),
              cur.driver(),
              reason,
              System.currentTimeMillis(),
              cur.requestedOutcome(),
              cur.linkedOrderIds());
      orders.put(workId, next);
      return next;
    }

    @Override
    public List<WorkOrder> list(
        String worldScope, String player, String status, int offset, int limit) {
      return orders.values().stream()
          .filter(o -> worldScope == null || worldScope.isBlank() || worldScope.equals(o.worldScope()))
          .skip(Math.max(0, offset))
          .limit(Math.max(1, limit))
          .toList();
    }

    @Override
    public WorkOrder byId(String workId) {
      return orders.get(workId);
    }

    @Override
    public WorkOrder active(String worldScope) {
      return orders.values().stream()
          .filter(o -> !WorkJournalPort.isTerminal(o.state()))
          .findFirst()
          .orElse(null);
    }

    @Override
    public Progress progressOf(WorkOrder order) {
      if (order == null) return new Progress(0, 0, 0, true, 0, false);
      int rem = Math.max(0, order.targetCount() - order.deliveredCount());
      return new Progress(
          order.targetCount(), order.deliveredCount(), rem, false, 0, rem == 0);
    }
  }
}
