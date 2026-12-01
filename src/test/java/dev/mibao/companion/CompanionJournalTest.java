package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;

class CompanionJournalTest {
  private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

  @Test
  void handlesTwoPlayersTwoDriversSameChestAndContinuedByWithoutDoubleCounting() {
    String scope = "server-alpha";
    long t0 = 1_700_000_000_000L;
    var data = new Store.Data();

    // Player A requests 64 iron ingots to chest "storehouse"; event dedupe prevents duplicate work.
    var task =
        data.community.addWithEvent(
            "uuid-a",
            "PlayerA",
            "去挖并送64个铁锭到storehouse",
            "minecraft:overworld",
            "storehouse",
            scope,
            "evt-a-1",
            t0);
    var dup =
        data.community.addWithEvent(
            "uuid-a",
            "PlayerA",
            "去挖并送64个铁锭到storehouse",
            "minecraft:overworld",
            "storehouse",
            scope,
            "evt-a-1",
            t0 + 500L);
    assertEquals(task.id, dup.id);
    task.mentionId = "m-1";
    task.role = "MEMBER";
    task.ackSent = true;
    task.state = "ACTIVE";

    // Driver 1 (API) claims work and delivers 24 verified.
    var gen1 = data.community.claim(task.id, "API", "API", true, t0 + 1000L);
    assertEquals(1L, gen1);

    var r1 = new LogisticsRecord();
    r1.id = "ord-1";
    r1.target = 64;
    r1.plan.addProperty("kind", "deliver");
    r1.plan.addProperty("item", "minecraft:iron_ingot");
    r1.transfer("rcpt-1", true, 24, "minecraft:iron_ingot");
    r1.state = "PARTIAL";
    data.logisticsRecords.put(r1.id, r1);
    task.orders.add(r1.id);

    // Player B drops 100 iron ingots directly into the same chest (external stock delta),
    // and Driver 1 hits 429 rate limit with an unverified in-flight request.
    CompanionJournal.handoffDriver(
        data.community,
        data.workJournal,
        data.logisticsRecords,
        scope,
        "API",
        "HARNESS",
        "429 限流移交 Harness",
        true,
        "req-inflight-1",
        t0 + 2000L);

    var entryAfterHandoff = data.workJournal.entries.get(task.id);
    assertNotNull(entryAfterHandoff);
    assertTrue(entryAfterHandoff.pendingVerification);
    assertEquals(24, entryAfterHandoff.progress.verifiedDelivered);
    assertEquals(40, entryAfterHandoff.progress.remaining);
    assertNotEquals("COMPLETED", entryAfterHandoff.state);
    String handoff = CompanionJournal.handoffSummary(data.workJournal, scope, 3);
    assertTrue(handoff.contains("已核实交付=24/64"));
    assertTrue(handoff.contains("不得凭箱内存量差推定完成"));

    // Unverified claim from Driver 2 is rejected while pendingVerification is true.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CompanionJournal.claimWork(
                data.community,
                data.workJournal,
                data.logisticsRecords,
                scope,
                task.id,
                "HARNESS:dsh",
                "HARNESS",
                false,
                t0 + 2500L));

    // Verified claim succeeds and advances generation; stale Driver 1 is rejected.
    var claim2 =
        CompanionJournal.claimWork(
            data.community,
            data.workJournal,
            data.logisticsRecords,
            scope,
            task.id,
            "HARNESS:dsh",
            "HARNESS",
            true,
            t0 + 3000L);
    long gen2 = claim2.get("claim_generation").getAsLong();
    assertTrue(gen2 > gen1);

    IllegalArgumentException stale =
        assertThrows(
            IllegalArgumentException.class,
            () -> data.community.verifyClaim(task.id, "API", gen1));
    assertTrue(stale.getMessage().contains("[WORK_CLAIM_SUPERSEDED]"));

    // Driver 2 resumes ord-1 with ord-2 for remaining 40; BOTH attached + continuedBy linked.
    var r2 = new LogisticsRecord();
    r2.id = "ord-2";
    r2.target = 40;
    r2.plan.addProperty("kind", "deliver");
    r2.plan.addProperty("item", "minecraft:iron_ingot");
    r2.transfer("rcpt-2", true, 40, "minecraft:iron_ingot");
    r2.state = "COMPLETE";
    r1.continuedBy = r2.id;
    data.logisticsRecords.put(r2.id, r2);
    task.orders.add(r2.id); // attached as duplicate link too -> must NOT double-count!
    task.state = "COMPLETED";

    CompanionJournal.syncAll(data, scope);
    var completed = data.workJournal.entries.get(task.id);
    assertEquals(64, completed.progress.target);
    assertEquals(64, completed.progress.verifiedDelivered);
    assertEquals(0, completed.progress.remaining);
  }

  @Test
  void supportsCrossMidnightQueryRestartRoundTripAndPagination() {
    ZoneId zone = ZoneId.systemDefault();
    long day1Ms = ZonedDateTime.of(2026, 11, 29, 23, 55, 0, 0, zone).toInstant().toEpochMilli();
    long day2Ms = ZonedDateTime.of(2026, 11, 30, 0, 5, 0, 0, zone).toInstant().toEpochMilli();
    String scope = "world-night";

    var data = new Store.Data();
    var cross =
        data.community.addWithEvent(
            "u-alice", "Alice", "夜间修墙", "minecraft:overworld", "", scope, "e-1", day1Ms);
    cross.mentionId = "m-night";
    cross.ackSent = true;
    cross.naturalReplySent = false;
    data.community.claim(cross.id, "API", "API", true, day2Ms);
    cross.state = "INTERRUPTED";

    var t2 =
        data.community.addWithEvent(
            "u-bob", "Bob", "整理仓库", "minecraft:overworld", "", scope, "e-2", day2Ms);
    var t3 =
        data.community.addWithEvent(
            "u-alice", "Alice", "采沙子", "minecraft:overworld", "", scope, "e-3", day2Ms + 1000L);
    t3.state = "COMPLETED";

    CompanionJournal.syncAll(data, scope);

    // Query day 2 finds cross-midnight task because activeDates includes 2026-11-30!
    JsonObject day2Query =
        CompanionJournal.query(
            data.workJournal, scope, "2026-11-30", "2026-11-30", "Alice", "", 0, 10);
    assertEquals(2, day2Query.get("total").getAsInt());

    // Pagination check
    JsonObject page1 =
        CompanionJournal.query(data.workJournal, scope, "", "", "", "", 0, 2);
    assertEquals(3, page1.get("total").getAsInt());
    assertEquals(2, page1.getAsJsonArray("entries").size());
    assertTrue(page1.get("has_more").getAsBoolean());

    JsonObject page2 =
        CompanionJournal.query(data.workJournal, scope, "", "", "", "", 2, 2);
    assertEquals(1, page2.getAsJsonArray("entries").size());
    assertFalse(page2.get("has_more").getAsBoolean());

    // Simulate save -> restart round-trip preserving mention flags + claimGeneration + journal
    String persistedJson = GSON.toJson(data);
    Store.Data reloaded = GSON.fromJson(persistedJson, Store.Data.class);
    var reloadedTask = reloaded.community.byId(cross.id);
    assertNotNull(reloadedTask);
    assertEquals("m-night", reloadedTask.mentionId);
    assertTrue(reloadedTask.ackSent);
    assertFalse(reloadedTask.naturalReplySent);
    assertEquals(1L, reloadedTask.claimGeneration);
    assertEquals("INTERRUPTED", reloaded.workJournal.entries.get(cross.id).state);
  }
}
