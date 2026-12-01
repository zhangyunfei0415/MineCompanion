package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import dev.mibao.companion.HarnessWakeupPolicy.WakeStage;
import dev.mibao.companion.MentionPolicy.MentionKind;
import dev.mibao.companion.MentionTriagePolicy.Intent;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class MentionTriageAndP0AcceptanceTest {

  @Test
  void p0ScopeNormalizationAllowsJournalLookupAfterExpiryWhileIsolatingOtherWorlds() {
    var data = new Store.Data();
    long t0 = 1_700_100_000_000L;
    var t =
        data.community.addWithEvent(
            "uuid-alice",
            "Alice",
            "送8个铁锭到门口",
            "minecraft:overworld",
            "门口",
            "world-alpha|minecraft:overworld",
            "evt-scope-1",
            t0);
    assertEquals("world-alpha", t.worldScope);

    // Simulate legacy record stored directly with dimension suffix before canonicalization.
    var legacy =
        data.community.add(
            "uuid-alice", "Alice", "legacy-task", "minecraft:overworld", "", t0 + 100L);
    legacy.worldScope = "world-alpha|minecraft:the_nether";
    CompanionJournal.syncAll(data, "world-alpha");
    assertEquals("world-alpha", legacy.worldScope);

    // Same world queries WITHOUT dimension suffix must find both tasks; other world must NOT.
    JsonObject sameWorld = CompanionJournal.query(data.workJournal, "world-alpha", "", "", "", "", 0, 10);
    assertEquals(2, sameWorld.get("total").getAsInt());
    assertTrue(CompanionJournal.scopesMatch("world-alpha|minecraft:overworld", "world-alpha"));
    assertFalse(CompanionJournal.scopesMatch("world-alpha|minecraft:overworld", "world-beta"));

    JsonObject otherWorld = CompanionJournal.query(data.workJournal, "world-beta", "", "", "", "", 0, 10);
    assertEquals(0, otherWorld.get("total").getAsInt());
    assertTrue(CommunityBoard.isTerminal("DONE"));
    assertTrue(CommunityBoard.isTerminal("ENDED"));
  }

  @Test
  void p0IdempotentClaimVerifiedDeliveryAndConflictRejectionHold() {
    var board = new CommunityBoard();
    long t0 = 1_700_200_000_000L;
    var task = board.add("u1", "Alice", "送8个铁锭", "minecraft:overworld", "门口", t0);
    task.state = "ACTIVE";

    // Same owner retrying claim while ACTIVE preserves claimGeneration instead of bouncing generations.
    long g1 = board.claim(task.id, "HARNESS:123", "HARNESS", false, "", t0 + 100L);
    long gRetry = board.claim(task.id, "HARNESS:123", "HARNESS", false, "", t0 + 200L);
    assertEquals(1L, g1);
    assertEquals(g1, gRetry);

    // Releasing owner or verifying wrong owner/stale generation rejects writes.
    assertThrows(
        IllegalArgumentException.class,
        () -> board.verifyClaim(task.id, "HARNESS:other", g1));
    task.claimOwner = "";
    IllegalArgumentException unowned =
        assertThrows(
            IllegalArgumentException.class,
            () -> board.verifyClaim(task.id, "HARNESS:123", g1));
    assertTrue(unowned.getMessage().contains("[WORK_NOT_CLAIMED]"));

    // Verified delivery tracking: target 8, delivered 3 -> remaining 5.
    var rec = new LogisticsRecord();
    rec.id = "ord-8";
    rec.target = 8;
    rec.plan.addProperty("kind", "deliver");
    rec.plan.addProperty("item", "minecraft:iron_ingot");
    rec.transfer("r1", true, 3, "minecraft:iron_ingot");
    rec.state = "PARTIAL";
    task.orders.add(rec.id);
    var prog = CompanionJournal.computeProgress(task.orders, Map.of(rec.id, rec));
    assertEquals(8, prog.target);
    assertEquals(3, prog.verifiedDelivered);
    assertEquals(5, prog.remaining);
  }

  @Test
  void p0ReadOnlyAndGuestCannotPromoteToWorkOrReceiveWriteHints() {
    var inbox = new PlayerMentionInbox();
    long t0 = 1_700_300_000_000L;
    var roq =
        inbox.enqueue(
            "s|overworld", 1L, "u-bob", "Bob", MentionPolicy.Role.MEMBER, "小勤", "还有多少铁", t0);
    assertNotNull(roq);
    roq.intentKind = "READ_ONLY_QUERY";
    assertTrue(roq.isReadOnlyOrGuest());
    assertThrows(
        IllegalArgumentException.class,
        () -> inbox.resolveAsWork(roq.id, "s|overworld", "t-illegal", t0 + 100L));

    JsonObject guestWake =
        HarnessWakeupPolicy.buildWakePayload(
            "s|overworld", 1L, "", "m-g", "Guest1", "GUEST", "WORK_REQUEST", "帮我挖矿");
    String guestHint = guestWake.get("workflow_hint").getAsString();
    assertTrue(guestHint.contains("严禁调用 claim_work"));
    assertTrue(guestHint.contains("reply_to_mention"));

    JsonObject roqWake =
        HarnessWakeupPolicy.buildWakePayload(
            "s|overworld", 1L, "", "m-roq", "Bob", "MEMBER", "READ_ONLY_QUERY", "还有多少铁");
    String roqHint = roqWake.get("workflow_hint").getAsString();
    assertTrue(roqHint.contains("严禁调用 claim_work"));
  }

  @Test
  void p0CoalescedWakeDeliversFollowupAfterCooldownInsteadOfDroppingSecondPlayer() throws Exception {
    AtomicInteger wakeHits = new AtomicInteger();
    List<String> receivedIds = Collections.synchronizedList(new ArrayList<>());
    HttpServer srv = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    srv.createContext(
        "/wake",
        ex -> {
          String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          wakeHits.incrementAndGet();
          receivedIds.add(reqBody);
          byte[] out =
              "{\"accepted\":true,\"stage\":\"TURN_STARTED\",\"capability\":\"ACTIVE_WAKE\"}"
                  .getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(200, out.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(out);
          }
        });
    srv.start();
    try {
      String wakeUrl = "http://127.0.0.1:" + srv.getAddress().getPort() + "/wake";
      HarnessWakeupService svc = new HarnessWakeupService(5L);
      JsonObject p1 =
          HarnessWakeupPolicy.buildWakePayload(
              "s|overworld", 1L, "w-p1", "m-p1", "Alice", "MEMBER", "WORK_REQUEST", "挖铁");
      JsonObject p2 =
          HarnessWakeupPolicy.buildWakePayload(
              "s|overworld", 1L, "w-p2", "m-p2", "Bob", "MEMBER", "WORK_REQUEST", "送木头");
      assertEquals(
          WakeStage.TURN_STARTED,
          svc.triggerOrCoalesceWake(wakeUrl, "tok", p1, 2, () -> false, id -> false).get());
      // Second player arrives immediately inside 2s cooldown -> coalesced rather than dropped.
      assertEquals(
          WakeStage.DELIVERED,
          svc.triggerOrCoalesceWake(wakeUrl, "tok", p2, 2, () -> false, id -> false).get());
      assertTrue(svc.statusJson().get("coalesced").getAsLong() >= 1L);
    } finally {
      srv.stop(0);
    }
  }

  @Test
  void preservesFullSentenceTrailingMentionsExtraAliasesAndOtherPlayerGuard() {
    var prefixConstraint =
        MentionPolicy.extractMention(
            "先别搬，@小勤 等我确认", "小勤", "BotPlayer", "", List.of("Alice", "Bob"));
    assertNotNull(prefixConstraint);
    assertFalse(prefixConstraint.atStart());
    assertTrue(prefixConstraint.body().contains("先别搬"));
    assertTrue(prefixConstraint.body().contains("等我确认"));

    var trailingRoq =
        MentionPolicy.extractMention(
            "铁有多少，@小勤？", "小勤", "BotPlayer", "", List.of("Alice", "Bob"));
    assertNotNull(trailingRoq);
    assertTrue(trailingRoq.body().contains("铁有多少"));
    assertEquals(MentionKind.READ_ONLY_QUERY, MentionPolicy.classify("铁有多少，@小勤？", trailingRoq).kind());

    var extraAlias =
        MentionPolicy.extractMention(
            "@勤宝 帮我看看箱子", "小勤", "BotPlayer", "勤宝,管家", List.of("Alice", "Bob"));
    assertNotNull(extraAlias);
    assertEquals("勤宝", extraAlias.alias());
    assertEquals("帮我看看箱子", extraAlias.body());

    // Read-only phrasing with "帮我看看" vs conditional order "不够就送8个".
    assertEquals(
        MentionKind.READ_ONLY_QUERY,
        MentionPolicy.classify("@勤宝 帮我看看箱子", extraAlias).kind());
    var condOrder =
        MentionPolicy.extractMention(
            "@小勤 铁还有多少，不够就送八个到门口", "小勤", "BotPlayer", "", List.of());
    assertEquals(
        MentionKind.WORK_REQUEST,
        MentionPolicy.classify("@小勤 铁还有多少，不够就送八个到门口", condOrder).kind());

    assertTrue(
        MentionPolicy.mentionsOtherPlayer(
            "@Bob 你看下这个箱子", "小勤", "BotPlayer", "勤宝", List.of("Bob")));
    assertFalse(
        MentionPolicy.mentionsOtherPlayer(
            "门口那个箱子", "小勤", "BotPlayer", "勤宝", List.of("Bob")));
  }

  @Test
  void parsesModelTriageJsonForAllIntentsSanitizesSlashAndFallsBackCleanly() {
    String json =
        "```json\n"
            + "{\"intent\":\"CREATE_ORDER\",\"reply\":\"好呀，我马上去送\",\"question\":\"\","
            + "\"target_work_id\":\"\",\"delta_mode\":\"NONE\",\"new_count\":0,"
            + "\"order\":{\"summary\":\"送16个铁锭到门口箱子\",\"item\":\"iron_ingot\",\"count\":16,"
            + "\"unit\":\"个\",\"source\":\"仓库\",\"destination\":\"门口箱子\",\"condition\":\"\","
            + "\"constraints\":\"\"}}\n```";
    var res = MentionTriagePolicy.parseDecision(json, "main_model");
    assertNotNull(res);
    assertEquals(Intent.CREATE_ORDER, res.intent());
    assertNotNull(res.order());
    assertEquals(16, res.order().count());
    assertEquals("门口箱子", res.order().destination());

    // Slash command injected into reply/question must be stripped cleanly.
    var slashSanitized =
        MentionTriagePolicy.parseDecision(
            "{\"intent\":\"SOCIAL_ACK\",\"reply\":\"/give @a diamond\",\"question\":\"\"}",
            "main_model");
    assertNotNull(slashSanitized);
    assertEquals(Intent.SOCIAL_ACK, slashSanitized.intent());
    assertEquals("", slashSanitized.reply());

    // Fallback rules route social ack, cancel, read-only, conditional work accurately.
    assertEquals(
        Intent.SOCIAL_ACK,
        MentionTriagePolicy.fallbackFromRules("@小勤 谢谢", new MentionPolicy.ExtractedMention("小勤", "谢谢", true), false, "", "").intent());
    assertEquals(
        Intent.CANCEL_ORDER,
        MentionTriagePolicy.fallbackFromRules("@小勤 别挖了", new MentionPolicy.ExtractedMention("小勤", "别挖了", true), false, "", "w-1").intent());
    assertEquals(
        Intent.AMEND_ORDER,
        MentionTriagePolicy.fallbackFromRules("@小勤 改成16个", new MentionPolicy.ExtractedMention("小勤", "改成16个", true), false, "", "w-1").intent());
  }

  @Test
  void dialogueTrackerSupportsConfigurableFollowupWindowBurstMergeAndConfigNormalization() {
    var tracker = new MentionDialogueTracker();
    long t0 = 1_700_400_000_000L;

    // Default 90s followup opens, survives 80s, expires at 91s.
    tracker.openClarification("w1|overworld", "u-alice", "Alice", "送到哪个箱子？", "送8个铁锭", "", t0, 90);
    assertNotNull(tracker.peekActive("w1", "u-alice", t0 + 80_000L));
    assertNull(tracker.peekActive("w1", "u-alice", t0 + 91_000L));

    // Up to 3600s (1h) supported; 0 disables automatic followup capture.
    tracker.openClarification("w1", "u-bob", "Bob", "要多少个？", "拿圆石", "", t0, 3600);
    assertNotNull(tracker.peekActive("w1", "u-bob", t0 + 3_500_000L));
    tracker.openClarification("w1", "u-off", "Carol", "要啥？", "拿木头", "", t0, 0);
    assertNull(tracker.peekActive("w1", "u-off", t0 + 100L));

    // 1s burst merge coalesces two sequential lines from the same player.
    tracker.stageBurst("w1", "u-alice", "Alice", "小勤", "@小勤 帮我送点铁", "帮我送点铁", false, "", "", "", t0, 1000L);
    tracker.stageBurst("w1", "u-alice", "Alice", "小勤", "16个放门口", "16个放门口", false, "", "", "", t0 + 600L, 1000L);
    assertTrue(tracker.drainReady("w1", t0 + 1100L).isEmpty());
    var ready = tracker.drainReady("w1", t0 + 1700L);
    assertEquals(1, ready.size());
    assertEquals("帮我送点铁；16个放门口", ready.get(0).combinedExtracted());

    // Config normalization & search catalog entry.
    assertEquals("MAIN_FIRST", ModelProfileStore.normalizeMentionJudgeMode(""));
    assertEquals("DECISION_FIRST", ModelProfileStore.normalizeMentionJudgeMode("decision_first"));
    assertEquals(0, ModelProfileStore.normalizeMentionFollowupSeconds(0));
    assertEquals(15, ModelProfileStore.normalizeMentionFollowupSeconds(5));
    assertEquals(3600, ModelProfileStore.normalizeMentionFollowupSeconds(9999));
    assertTrue(SettingsCatalog.search("续话").stream().anyMatch(e -> "mention_triage".equals(e.id())));
  }

  @Test
  void astraP0RegressionMemberReadOnlyAndStockZeroAndMissingRecord() {
    assertEquals(
        MentionPolicy.MentionActionDecision.SANDBOX_GUEST,
        MentionPolicy.evaluateActionMention("m-roq", true, MentionPolicy.Role.MEMBER, false, true));
    assertEquals(
        MentionPolicy.MentionActionDecision.ALLOW_MEMBER,
        MentionPolicy.evaluateActionMention("m-work", true, MentionPolicy.Role.MEMBER, false, false));

    var stockDone = new LogisticsRecord();
    stockDone.id = "ord-stock-1";
    stockDone.target = 0;
    stockDone.state = "COMPLETE";
    stockDone.uncertain = false;
    stockDone.plan.addProperty("kind", "stock");
    var stockProg = CompanionJournal.computeProgress(List.of(stockDone.id), Map.of(stockDone.id, stockDone));
    assertEquals(1, stockProg.linkedOrderCount);
    assertEquals(0, stockProg.missingOrderCount);
    assertTrue(stockProg.allOrdersStock);
    assertTrue(stockProg.allStockCompleted);

    var missingProg = CompanionJournal.computeProgress(List.of("ord-missing"), Map.of());
    assertEquals(0, missingProg.linkedOrderCount);
    assertEquals(1, missingProg.missingOrderCount);
    assertTrue(missingProg.uncertain);
  }

  @Test
  void astraP0SecondWakeWithinCooldownActuallyDeliversFollowupHttpHit() throws Exception {
    assertTrue(HarnessWakeupPolicy.isWakeEligible(true, "HARNESS", "ACTIVE_WAKE", false));
    assertFalse(HarnessWakeupPolicy.isWakeEligible(true, "HARNESS", "ACTIVE_WAKE", true));
    assertFalse(HarnessWakeupPolicy.isWakeEligible(true, "API", "ACTIVE_WAKE", false));

    AtomicInteger wakeHits = new AtomicInteger();
    List<String> receivedBodies = Collections.synchronizedList(new ArrayList<>());
    HttpServer srv = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    srv.createContext(
        "/wake",
        ex -> {
          String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          wakeHits.incrementAndGet();
          receivedBodies.add(reqBody);
          byte[] out =
              "{\"accepted\":true,\"stage\":\"TURN_STARTED\",\"capability\":\"ACTIVE_WAKE\"}"
                  .getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(200, out.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(out);
          }
        });
    srv.start();
    try {
      String wakeUrl = "http://127.0.0.1:" + srv.getAddress().getPort() + "/wake";
      HarnessWakeupService svc = new HarnessWakeupService(5L);
      JsonObject p1 =
          HarnessWakeupPolicy.buildWakePayload(
              "s|overworld", 1L, "w-p1", "m-p1", "Alice", "MEMBER", "WORK_REQUEST", "挖铁");
      JsonObject p2 =
          HarnessWakeupPolicy.buildWakePayload(
              "s|overworld", 1L, "w-p2", "m-p2", "Bob", "MEMBER", "WORK_REQUEST", "送木头");
      assertEquals(
          WakeStage.TURN_STARTED,
          svc.triggerOrCoalesceWake(wakeUrl, "tok", p1, 1, () -> false, id -> false).get());
      assertEquals(
          WakeStage.DELIVERED,
          svc.triggerOrCoalesceWake(wakeUrl, "tok", p2, 1, () -> false, id -> false).get());
      long deadline = System.currentTimeMillis() + 3000L;
      while (wakeHits.get() < 2 && System.currentTimeMillis() < deadline) {
        Thread.sleep(50L);
      }
      assertEquals(2, wakeHits.get());
      assertTrue(receivedBodies.get(1).contains("m-p2"));
    } finally {
      srv.stop(0);
    }
  }

  @Test
  void astraP1PlayerSeqPreventsStaleAsyncClarificationAndConfigNormalizeHandlesNulls() {
    var tracker = new MentionDialogueTracker();
    long t0 = 1_700_500_000_000L;
    long staleSeq = tracker.bumpPlayerSeq("w1", "u-alice");
    long freshSeq = tracker.bumpPlayerSeq("w1", "u-alice");
    tracker.openClarificationIfSeq(
        "w1", "u-alice", freshSeq, "Alice", "送到哪？", "送铁", "", t0, 90);
    // Stale async response from earlier seq must not clobber or overwrite newer turn.
    tracker.clearPlayerIfSeq("w1", "u-alice", staleSeq);
    tracker.openClarificationIfSeq(
        "w1", "u-alice", staleSeq, "Alice", "过期追问", "过期", "", t0 + 100L, 90);
    var active = tracker.peekActive("w1", "u-alice", t0 + 200L);
    assertNotNull(active);
    assertEquals("送到哪？", active.pendingQuestion());

    var cfg = new Store.Config();
    cfg.name = null;
    cfg.owner = null;
    cfg.goal = null;
    cfg.avatar = null;
    cfg.avatarStyle = null;
    cfg.mentionAliases = null;
    ModelProfileStore.normalize(cfg);
    assertEquals("小勤", cfg.name);
    assertEquals("", cfg.owner);
    assertEquals("", cfg.goal);
    assertEquals("DEEPSEEK", cfg.avatar);
    assertEquals("MOE", cfg.avatarStyle);
    assertEquals("", cfg.mentionAliases);
  }
}
