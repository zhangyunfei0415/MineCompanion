package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import dev.mibao.companion.HarnessWakeupPolicy.Capability;
import dev.mibao.companion.HarnessWakeupPolicy.WakeStage;
import dev.mibao.companion.MentionPolicy.MentionKind;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class MentionClassificationAndWakeupTest {

  @Test
  void extractsHanSuffixesGuardsQuotesAndAvoidsLongerPlayerPrefixCollision() {
    var directCmd = MentionPolicy.extractMention("@小勤跟着我", "小勤", "BotPlayer", List.of("小勤二号"));
    assertNotNull(directCmd);
    assertTrue(directCmd.atStart());
    assertEquals("跟着我", directCmd.body());
    assertEquals(MentionKind.LOCAL_COMMAND, MentionPolicy.classify("@小勤跟着我", directCmd).kind());

    var colonCmd = MentionPolicy.extractMention("＠小勤：暂停", "小勤", "BotPlayer", List.of());
    assertNotNull(colonCmd);
    assertEquals(MentionKind.LOCAL_COMMAND, MentionPolicy.classify("＠小勤：暂停", colonCmd).kind());

    // Longer known player name prefix collision must NOT trigger @小勤.
    assertNull(MentionPolicy.extractMention("@小勤二号 帮我拿木头", "小勤", "BotPlayer", List.of("小勤二号")));

    // Quoted or indirect mentions must be classified as QUOTED_IGNORE.
    var indirect = MentionPolicy.extractMention("他刚才说了 @小勤 停止", "小勤", "BotPlayer", List.of());
    assertNotNull(indirect);
    assertFalse(indirect.atStart());
    assertEquals(MentionKind.QUOTED_IGNORE, MentionPolicy.classify("他刚才说了 @小勤 停止", indirect).kind());

    var quoted = MentionPolicy.extractMention("谁说\"@小勤 停止\"", "小勤", "BotPlayer", List.of());
    assertNotNull(quoted);
    assertEquals(MentionKind.QUOTED_IGNORE, MentionPolicy.classify("谁说\"@小勤 停止\"", quoted).kind());

    // Read-only query vs work request.
    var roq = MentionPolicy.extractMention("@小勤 今天做了什么", "小勤", "BotPlayer", List.of());
    assertEquals(MentionKind.READ_ONLY_QUERY, MentionPolicy.classify("@小勤 今天做了什么", roq).kind());

    var work = MentionPolicy.extractMention("@小勤 帮我挖两个铁矿", "小勤", "BotPlayer", List.of());
    assertEquals(MentionKind.WORK_REQUEST, MentionPolicy.classify("@小勤 帮我挖两个铁矿", work).kind());

    // 2s bucket event deduplication
    assertEquals(
        MentionPolicy.eventDedupeId("s1", "u1", "hi", 10_100L),
        MentionPolicy.eventDedupeId("s1", "u1", "hi", 11_900L));
    assertNotEquals(
        MentionPolicy.eventDedupeId("s1", "u1", "hi", 10_100L),
        MentionPolicy.eventDedupeId("s1", "u1", "hi", 12_500L));
  }

  @Test
  void wakeupPolicyEnforcesLoopbackAndMetadataOnlyPayload() {
    assertThrows(
        IllegalArgumentException.class,
        () -> HarnessWakeupPolicy.validateLoopbackUrl("https://evil.example.com/wake"));
    assertEquals(
        "127.0.0.1",
        HarnessWakeupPolicy.validateLoopbackUrl("http://127.0.0.1:25580/wake").getHost());
    assertEquals(
        "/probe",
        HarnessWakeupPolicy.resolveProbeUrl("http://127.0.0.1:25580/wake").getPath());

    JsonObject payload =
        HarnessWakeupPolicy.buildWakePayload(
            "s|overworld", 3L, "work-9", "m-9", "Alice", "MEMBER", "WORK_REQUEST", "帮我挖铁");
    String serialized = payload.toString();
    assertFalse(serialized.contains("apiKey"));
    assertFalse(serialized.contains("mcpToken"));
    assertFalse(serialized.contains("localCredentials"));
    assertEquals("work-9", payload.get("work_id").getAsString());

    assertFalse(
        HarnessWakeupPolicy.shouldAttemptWake(
            false, "HARNESS", "ACTIVE_WAKE", false, false, 50_000L, 0L, 10));
    assertFalse(
        HarnessWakeupPolicy.shouldAttemptWake(
            true, "API", "ACTIVE_WAKE", false, false, 50_000L, 0L, 10));
    assertFalse(
        HarnessWakeupPolicy.shouldAttemptWake(
            true, "HARNESS", "ACTIVE_WAKE", true, false, 50_000L, 0L, 10));
    assertFalse(
        HarnessWakeupPolicy.shouldAttemptWake(
            true, "HARNESS", "POLL_ONLY", false, false, 50_000L, 0L, 10));
    assertTrue(
        HarnessWakeupPolicy.shouldAttemptWake(
            true, "HARNESS", "ACTIVE_WAKE", false, false, 50_000L, 0L, 10));
  }

  @Test
  void wakeupServiceTracksStagesProbeZeroRetriesOn429AndPauseSkip() throws Exception {
    AtomicInteger wakeHits = new AtomicInteger();
    AtomicInteger mode = new AtomicInteger(200); // 200=ok, 429=rate limit, 500=error
    HttpServer srv = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    srv.createContext(
        "/probe",
        ex -> {
          byte[] out = "{\"ok\":true,\"capability\":\"ACTIVE_WAKE\",\"model_calls\":0}"
              .getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(200, out.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(out);
          }
        });
    srv.createContext(
        "/wake",
        ex -> {
          wakeHits.incrementAndGet();
          int status = mode.get();
          byte[] out =
              (status == 200
                      ? "{\"accepted\":true,\"stage\":\"TURN_STARTED\",\"capability\":\"ACTIVE_WAKE\"}"
                      : "{\"accepted\":false}")
                  .getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(status, out.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(out);
          }
        });
    srv.start();
    try {
      int port = srv.getAddress().getPort();
      String wakeUrl = "http://127.0.0.1:" + port + "/wake";
      HarnessWakeupService svc = new HarnessWakeupService(5L);

      var probeRes = svc.probeConnection(wakeUrl, "tok");
      assertTrue(probeRes.get("ok").getAsBoolean());
      assertEquals(0, probeRes.get("model_calls").getAsInt());
      assertEquals(Capability.ACTIVE_WAKE, svc.capability());

      JsonObject p1 =
          HarnessWakeupPolicy.buildWakePayload(
              "s", 1L, "w-1", "m-1", "Alice", "MEMBER", "WORK_REQUEST", "挖矿");
      assertEquals(
          WakeStage.TURN_STARTED,
          svc.triggerWakeAsync(wakeUrl, "tok", p1, 2, () -> false, id -> false).get());
      assertEquals(1L, svc.statusJson().get("delivered").getAsLong());
      assertEquals(1L, svc.statusJson().get("turn_started").getAsLong());

      // Claim & completion update separate counters cleanly.
      svc.markClaimed("w-1");
      svc.markCompleted("w-1");
      assertEquals(1L, svc.statusJson().get("claimed").getAsLong());
      assertEquals(1L, svc.statusJson().get("completed").getAsLong());

      // 500 retries at most 2 times (total 3 hits for w-2) then FAILS.
      mode.set(500);
      int before500 = wakeHits.get();
      JsonObject p2 =
          HarnessWakeupPolicy.buildWakePayload(
              "s", 1L, "w-2", "m-2", "Bob", "MEMBER", "WORK_REQUEST", "修桥");
      assertEquals(
          WakeStage.FAILED,
          svc.triggerWakeAsync(wakeUrl, "tok", p2, 2, () -> false, id -> false).get());
      assertEquals(3, wakeHits.get() - before500);

      // 429 does ZERO retries (exact 1 hit for w-3) and marks RATE_LIMITED.
      mode.set(429);
      int before429 = wakeHits.get();
      JsonObject p3 =
          HarnessWakeupPolicy.buildWakePayload(
              "s", 1L, "w-3", "m-3", "Bob", "MEMBER", "WORK_REQUEST", "采砂");
      assertEquals(
          WakeStage.RATE_LIMITED,
          svc.triggerWakeAsync(wakeUrl, "tok", p3, 2, () -> false, id -> false).get());
      assertEquals(1, wakeHits.get() - before429);
      assertEquals(1L, svc.statusJson().get("rate_limited").getAsLong());

      // Paused skips immediately without hitting network.
      AtomicBoolean paused = new AtomicBoolean(true);
      int beforePause = wakeHits.get();
      assertEquals(
          WakeStage.SKIPPED,
          svc.triggerWakeAsync(wakeUrl, "tok", p2, 2, paused::get, id -> false).get());
      assertEquals(beforePause, wakeHits.get());
    } finally {
      srv.stop(0);
    }
  }

  @Test
  void mcpExposesWorkJournalAndClaimWorkDecoupledFromTTLWithEnrichedWakeup() {
    var tools = McpBridge.schema();
    assertEquals(21, tools.size());
    Set<String> names = new HashSet<>();
    for (var el : tools) names.add(el.getAsJsonObject().get("name").getAsString());
    assertTrue(names.contains("work_journal"));
    assertTrue(names.contains("claim_work"));
    assertTrue(names.contains("accept_mention_work"));

    assertEquals(600_000L, PlayerMentionInbox.DEFAULT_TTL_MS);
    var inbox = new PlayerMentionInbox();
    var m =
        inbox.enqueue(
            "s1", 1L, "u-alice", "Alice", MentionPolicy.Role.MEMBER, "小勤", "帮我搬箱子", 10_000L, 120_000L);
    assertNotNull(m);
    // Persisted board retains mentionId mapping even after inbox TTL expires.
    var board = new CommunityBoard();
    var t = board.addWithEvent("u-alice", "Alice", "帮我搬箱子", "minecraft:overworld", "", "s1", "e-1", 10_000L);
    t.mentionId = m.id;
    assertNull(inbox.get(m.id, "s1", 200_000L));
    assertSame(t, board.byMentionId(m.id));
    long gen = board.claim(t.id, "HARNESS:dsh", "HARNESS", true, 200_000L);
    assertEquals(1L, gen);

    var enriched =
        HarnessWakeupPolicy.buildWakePayload(
            "s1",
            2L,
            t.id,
            m.id,
            "Alice",
            "MEMBER",
            "WORK_REQUEST",
            "帮我搬箱子",
            "小勤",
            "HARNESS",
            25579);
    assertEquals("小勤", enriched.get("bot_name").getAsString());
    assertEquals("HARNESS", enriched.get("driver").getAsString());
    assertEquals("minecraft", enriched.get("mcp_server").getAsString());
    assertEquals(25579, enriched.get("mcp_port").getAsInt());
    assertTrue(enriched.get("workflow_hint").getAsString().contains("claim_work"));
    String raw = enriched.toString();
    assertFalse(raw.contains("apiKey"));
    assertFalse(raw.contains("mcpToken"));
    assertFalse(raw.contains("localCredentials"));
    assertFalse(raw.contains("harnessWakeToken"));
  }
}
