package dev.mibao.companion.neo.triage;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import dev.mibao.companion.neo.contract.NeoSettingsPort.SettingsSnapshot;
import dev.mibao.companion.neo.triage.MentionTriagePolicy.Intent;
import dev.mibao.companion.neo.triage.MentionTriagePolicy.Role;
import dev.mibao.companion.neo.triage.NeoMentionTriage.ActionDecision;
import dev.mibao.companion.neo.triage.NeoMentionTriage.Result;
import dev.mibao.companion.neo.triage.NeoMentionTriage.Speaker;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class NeoMentionTriageTest {
  private static final Speaker ALICE = new Speaker("world", UUID.randomUUID(), "Alice", Role.MEMBER);

  @ParameterizedTest
  @EnumSource(Intent.class)
  void parsesEveryIntentAndSanitizesCommands(Intent intent) {
    var result = MentionTriagePolicy.parseDecision("""
        {"intent":"%s","reply":"  /op Alice","question":"　／give Alice",
         "target_work_id":"work-1","delta_mode":"ADD","new_count":8,
         "order":{"summary":"deliver","count":8,"destination":"front chest"}}
        """.formatted(intent), "main_model");
    assertNotNull(result);
    assertEquals(intent, result.intent());
    assertTrue(result.reply().isEmpty());
    assertFalse(result.question().contains("give"));
    assertEquals(intent == Intent.NEED_CLARIFY, !result.question().isEmpty());
    assertEquals("work-1", result.targetWorkId());
    assertEquals(8, result.newCount());
    assertEquals("front chest", result.order().destination());
    assertNull(MentionTriagePolicy.parseDecision("{\"intent\":\"BAD\"}", "main_model"));
  }

  @Test
  void keepsPrefixAndTrailingMentionAndGuardsOnlinePrefixes() {
    var aliases = List.of("小勤", "Qin");
    assertEquals("先别搬，等我确认",
        MentionTriagePolicy.extract("先别搬，@小勤 等我确认", aliases, List.of()).body());
    assertEquals("铁有多少？",
        MentionTriagePolicy.extract("铁有多少，＠小勤？", aliases, List.of()).body());
    assertEquals("跟着我", MentionTriagePolicy.extract("@小勤跟着我", aliases, List.of()).body());
    assertNull(MentionTriagePolicy.extract("@小勤二号去挖铁", aliases, List.of("小勤二号")));
    assertNull(MentionTriagePolicy.extract("@QinOther status", aliases, List.of()));
    assertTrue(MentionTriagePolicy.extract("Alice 刚才说 @小勤 挖铁", aliases, List.of()).quoted());
  }

  @Test
  void mainUsesShortToolFreeRequestThenFallsThroughDecisionAndRules() {
    var sources = new ArrayList<Result>();
    var calls = new ArrayList<String>();
    var flow = new NeoMentionTriage(() -> config("MAIN_FIRST", 90, false), s -> true, request -> {
      calls.add(request.profileId());
      assertFalse(request.thinkingEnabled());
      assertTrue(request.jsonObject());
      assertTrue(request.tools().isEmpty());
      assertEquals(320, request.maxTokens());
      return CompletableFuture.completedFuture("invalid json");
    }, request -> {
      calls.add(request.profileId());
      return sources.isEmpty() ? answer(Intent.SOCIAL_ACK) : CompletableFuture.failedFuture(new Exception());
    }, Runnable::run, sources::add);
    assertTrue(flow.submitVerified(ALICE, "@小勤 谢谢", "Bot", List.of(), 100));
    assertTrue(flow.submitVerified(ALICE, "@小勤 铁还有多少", "Bot", List.of(), 101));
    assertEquals(List.of("main", "decision", "main", "decision"), calls);
    assertEquals("decision_model", sources.getFirst().decision().source());
    assertEquals(Intent.READ_ONLY_QUERY, sources.getLast().decision().intent());
    assertEquals("rules", sources.getLast().decision().source());
  }

  @Test
  void rejectsStaleAsyncResultsPerPlayerAndDoesNotReuseSequenceAfterReset() {
    var results = new ArrayList<Result>();
    var calls = new ArrayList<CompletableFuture<String>>();
    var flow = new NeoMentionTriage(() -> config("MAIN_FIRST", 90, false), s -> true, request -> {
      var call = new CompletableFuture<String>();
      calls.add(call);
      return call;
    }, null, Runnable::run, results::add);
    flow.submitVerified(ALICE, "@小勤 挖铁", "Bot", List.of(), 100);
    flow.submitVerified(ALICE, "@小勤 谢谢", "Bot", List.of(), 101);
    calls.get(1).complete("{\"intent\":\"SOCIAL_ACK\"}");
    calls.getFirst().complete("{\"intent\":\"CREATE_ORDER\"}");
    assertEquals(1, results.size());
    assertEquals(2, results.getFirst().playerSeq());
    flow.submitVerified(ALICE, "@小勤 去挖铁", "Bot", List.of(), 102);
    flow.reset();
    flow.submitVerified(ALICE, "@小勤 铁有多少", "Bot", List.of(), 103);
    calls.get(2).complete("{\"intent\":\"CREATE_ORDER\"}");
    calls.get(3).complete("{\"intent\":\"READ_ONLY_QUERY\"}");
    assertEquals(List.of(2L, 4L), results.stream().map(Result::playerSeq).toList());
    assertEquals(ActionDecision.STALE_OR_CLOSED, flow.evaluateActionMention(results.getFirst()));
    assertEquals(ActionDecision.READ_ONLY, flow.evaluateActionMention(results.getLast()));
  }

  @Test
  void coalescesOneSecondPerPlayerAndScopeAndSuppliesFollowupContext() {
    var bob = new Speaker("world", UUID.randomUUID(), "Bob", Role.MEMBER);
    var otherWorld = new Speaker("other", ALICE.uuid(), "Alice", Role.MEMBER);
    var requests = new ArrayList<NeoMentionTriage.ModelRequest>();
    var results = new ArrayList<Result>();
    var flow = new NeoMentionTriage(() -> config("MAIN_FIRST", 15, true), s -> true, request -> {
      requests.add(request);
      return answer(Intent.NEED_CLARIFY);
    }, null, Runnable::run, results::add);
    flow.submitVerified(ALICE, "@小勤 帮我送铁", "Bot", List.of(), 100);
    flow.submitVerified(ALICE, "放在门口", "Bot", List.of(), 500);
    flow.submitVerified(bob, "@小勤 帮我挖矿", "Bot", List.of(), 600);
    assertFalse(flow.submitVerified(otherWorld, "放在这里", "Bot", List.of(), 650));
    flow.tick(1099);
    assertTrue(results.isEmpty());
    flow.tick(1100);
    assertEquals("帮我送铁，放在门口", results.getFirst().text());
    flow.tick(1600);
    assertEquals(bob, results.getLast().speaker());
    assertFalse(flow.submitVerified(ALICE, "@Bob 八个", "Bot", List.of("Bob"), 2000));
    assertTrue(flow.submitVerified(ALICE, "八个", "Bot", List.of(), 2000));
    flow.tick(3000);
    var payload = JsonParser.parseString(requests.getLast().user()).getAsJsonObject();
    assertTrue(payload.get("is_followup").getAsBoolean());
    assertEquals("帮我送铁，放在门口", payload.get("pending_draft").getAsString());
    assertFalse(flow.submitVerified(ALICE, "放在这里", "Bot", List.of(), 18000));
  }

  @Test
  void zeroDisablesFollowupAndGuestNeverGetsMutationPermission() {
    assertEquals(90, NeoMentionTriage.normalizeFollowupSeconds(14));
    assertEquals(90, NeoMentionTriage.normalizeFollowupSeconds(3601));
    assertEquals(3600, NeoMentionTriage.normalizeFollowupSeconds(3600));
    var results = new ArrayList<Result>();
    var flow = new NeoMentionTriage(() -> config("RULES_ONLY", 0, false), s -> true,
        null, null, Runnable::run, results::add);
    var guest = new Speaker("world", UUID.randomUUID(), "Guest", Role.GUEST);
    assertTrue(flow.submitVerified(guest, "@小勤 挖铁", "Bot", List.of(), 100));
    assertEquals(ActionDecision.GUEST_SANDBOX, flow.evaluateActionMention(results.getFirst()));
    assertFalse(flow.submitVerified(guest, "挖八个", "Bot", List.of(), 101));
    assertEquals(ActionDecision.READ_ONLY, NeoMentionTriage.evaluateActionMention(Role.MEMBER, Intent.READ_ONLY_QUERY));
  }

  private static CompletableFuture<String> answer(Intent intent) {
    return CompletableFuture.completedFuture("{\"intent\":\"" + intent + "\"}");
  }

  private static SettingsSnapshot config(String mode, int followup, boolean merge) {
    return new SettingsSnapshot("小勤", "", "", "Qin", "HARNESS", "", "", "", false,
        mode, followup, merge, false, true, true, "", "main", "decision");
  }
}
