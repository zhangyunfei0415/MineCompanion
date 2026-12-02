package dev.mibao.companion.neo.driver;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import dev.mibao.companion.neo.contract.NeoSettingsPort;
import dev.mibao.companion.neo.contract.NeoToolRegistry;
import dev.mibao.companion.neo.driver.NeoDriverCoordinator.Access;
import dev.mibao.companion.neo.driver.NeoDriverCoordinator.Driver;
import dev.mibao.companion.neo.triage.MentionTriagePolicy.Decision;
import dev.mibao.companion.neo.triage.MentionTriagePolicy.Role;
import dev.mibao.companion.neo.triage.NeoMentionTriage;
import dev.mibao.companion.neo.triage.NeoMentionTriage.Result;
import dev.mibao.companion.neo.triage.NeoMentionTriage.Speaker;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class NeoDriverCoordinatorTest {
  private static final String WORLD = "server/world";
  private static final Speaker ALICE = new Speaker(WORLD, UUID.randomUUID(), "Alice", Role.MEMBER);
  private static final Speaker BOB = new Speaker(WORLD, UUID.randomUUID(), "Bob", Role.MEMBER);

  @Test
  void registersToolsAndHonorsGenerationAcrossBothHandoffs() {
    var fixture = new Fixture();
    var api = new Access(WORLD, Driver.API, "api:one", null);
    var harness = new Access(WORLD, Driver.HARNESS, "harness:one", null);
    String workId = fixture.add(WORLD, ALICE);
    assertEquals(1, fixture.coordinator.claim(api, workId, 0).claimGeneration());
    fixture.settings.driver = "HARNESS";

    var registry = new Registry();
    fixture.coordinator.register(registry, () -> harness);
    assertEquals(Set.of("work_journal"), registry.reads.keySet());
    assertEquals(Set.of("claim_work", "complete_mention_task"), registry.actions.keySet());
    var orders = registry.reads.get("work_journal").apply(new JsonObject()).getAsJsonArray("orders");
    assertEquals(1, orders.size());
    var claim = registry.actions.get("claim_work");
    assertError("WORK_CLAIM_SUPERSEDED", () -> claim.apply(work(workId, 0)));
    assertEquals(2, claim.apply(work(workId, 1)).get("claim_generation").getAsLong());
    assertEquals(2, claim.apply(work(workId, 2)).get("claim_generation").getAsLong());
    assertError("DRIVER_INACTIVE", () -> fixture.coordinator.complete(api, workId, 1, "", ""));
    var otherHarness = new Access(WORLD, Driver.HARNESS, "harness:other", null);
    assertError("WORK_ALREADY_CLAIMED", () -> fixture.coordinator.claim(otherHarness, workId, 2));

    fixture.settings.driver = "API";
    assertEquals(3, fixture.coordinator.claim(api, workId, 2).claimGeneration());
    assertError("WORK_CLAIM_SUPERSEDED", () -> fixture.coordinator.complete(api, workId, 1, "", ""));
    fixture.settings.driver = "HARNESS";
    assertEquals(4, claim.apply(work(workId, 3)).get("claim_generation").getAsLong());
    var complete = registry.actions.get("complete_mention_task");
    assertError("WORK_CLAIM_SUPERSEDED", () -> complete.apply(work(workId, 2)));
    var completion = new JsonObject();
    completion.addProperty("task_id", workId);
    completion.addProperty("claim_generation", 4);
    completion.addProperty("outcome", "COMPLETED");
    assertEquals("COMPLETED", complete.apply(completion).get("state").getAsString());
  }

  @Test
  void rejectsCrossWorldAndOverriddenScope() {
    var fixture = new Fixture();
    var api = new Access(WORLD, Driver.API, "api:one", null);
    String wrongWorld = fixture.add("server/other", ALICE);
    assertError("WORLD_SCOPE_MISMATCH", () -> fixture.coordinator.claim(api, wrongWorld, 0));
    var args = new JsonObject();
    args.addProperty("world_scope", "server/other");
    assertError("WORLD_SCOPE_MISMATCH", () -> fixture.coordinator.list(api, args));
  }

  @Test
  void readOnlyMemberAndGuestCannotClaimCompleteOrApplyMention() {
    var fixture = new Fixture();
    fixture.settings.driver = "HARNESS";
    String aliceWork = fixture.add(WORLD, ALICE);
    fixture.add(WORLD, BOB);
    var read = fixture.submit(ALICE, "@Qin status");
    var registry = new Registry();
    fixture.coordinator.register(registry, () -> new Access(WORLD, Driver.HARNESS, "harness:one", read));
    assertError("MENTION_SANDBOX", () -> registry.actions.get("claim_work").apply(work(aliceWork, 0)));
    assertError("MENTION_SANDBOX", () -> registry.actions.get("complete_mention_task").apply(work(aliceWork, 0)));
    assertError("MENTION_SANDBOX", () -> fixture.coordinator.applyMention(read));
    var args = new JsonObject();
    args.addProperty("player", BOB.uuid().toString());
    var rows = registry.reads.get("work_journal").apply(args).getAsJsonArray("orders");
    assertEquals(1, rows.size());
    assertEquals(aliceWork, rows.get(0).getAsJsonObject().get("work_id").getAsString());

    var guest = fixture.submit(new Speaker(WORLD, UUID.randomUUID(), "Guest", Role.GUEST), "@Qin craft torches");
    assertError("MENTION_SANDBOX", () -> fixture.coordinator.applyMention(guest));
    assertError("MENTION_SANDBOX", () -> fixture.coordinator.claim(
        new Access(WORLD, Driver.HARNESS, "harness:one", guest), aliceWork, 0));
  }

  @Test
  void explicitInvalidCancelAndAmendNeverFallBackAndImplicitTargetStaysWithPlayer() {
    var fixture = new Fixture();
    String aliceWork = fixture.add(WORLD, ALICE);
    String bobWork = fixture.add(WORLD, BOB);
    assertError("WORK_NOT_FOUND", () -> fixture.coordinator.applyMention(
        fixture.submit(ALICE, "@Qin cancel work_id=missing")));
    assertError("WORK_NOT_FOUND", () -> fixture.coordinator.applyMention(
        fixture.submit(ALICE, "@Qin amend work_id=missing add 8")));
    assertError("WORK_PLAYER_MISMATCH", () -> fixture.coordinator.applyMention(
        fixture.submit(ALICE, "@Qin cancel work_id=" + bobWork)));
    var amended = fixture.coordinator.applyMention(fixture.submit(ALICE, "@Qin amend add 8"));
    assertEquals(aliceWork, amended.workId());
    assertEquals(9, amended.targetCount());
    var cancelled = fixture.coordinator.applyMention(fixture.submit(ALICE, "@Qin cancel"));
    assertEquals(aliceWork, cancelled.workId());
    assertEquals("OPEN", fixture.journal.byId(bobWork).state());
  }

  @Test
  void coordinatorQueuesAuthorizedWakeWithPublishedIdentity() {
    var fixture = new Fixture();
    fixture.settings.driver = "HARNESS";
    var result = fixture.submit(ALICE, "@Qin craft torches");
    fixture.coordinator.enqueueWake(result, new NeoDriverCoordinator.WakeEvent("event-1", "instance", 7),
        "ACTIVE_WAKE", false, ignored -> true);
    fixture.coordinator.tickWake(1000, WORLD, "ACTIVE_WAKE", false);
    var payload = fixture.wakes.getFirst();
    assertEquals(WORLD, payload.get("scope").getAsString());
    assertEquals("event-1", payload.get("mention_id").getAsString());
    assertEquals("instance", payload.get("server_instance").getAsString());
    assertEquals(7, payload.get("epoch").getAsLong());
  }

  private static void assertError(String code, Runnable action) {
    assertEquals(code, assertThrows(IllegalArgumentException.class, action::run).getMessage());
  }

  private static JsonObject work(String id, long generation) {
    var args = new JsonObject();
    args.addProperty("work_id", id);
    args.addProperty("claim_generation", generation);
    return args;
  }

  private static final class Fixture {
    final Settings settings = new Settings();
    final Journal journal = new Journal();
    final List<Result> results = new ArrayList<>();
    final List<JsonObject> wakes = new ArrayList<>();
    final NeoMentionTriage triage = new NeoMentionTriage(settings::snapshot, speaker -> true, null,
        null, Runnable::run, results::add);
    final NeoDriverCoordinator coordinator = new NeoDriverCoordinator(journal, settings, triage,
        new WakeQueue((url, payload, authorized) -> {
          wakes.add(payload);
          return CompletableFuture.completedFuture(200);
        }, 1000), () -> WORLD);

    Result submit(Speaker speaker, String text) {
      int before = results.size();
      assertTrue(triage.submitVerified(speaker, text, "Bot", List.of(), before + 100));
      assertEquals(before + 1, results.size());
      return results.getLast();
    }

    String add(String scope, Speaker speaker) {
      return journal.createOrder(scope, speaker.uuid().toString(), speaker.name(), "MEMBER", "work",
          "", 1, settings.driver).workId();
    }
  }

  private static final class Registry implements NeoToolRegistry {
    final Map<String, Function<JsonObject, JsonObject>> reads = new LinkedHashMap<>();
    final Map<String, Function<JsonObject, JsonObject>> actions = new LinkedHashMap<>();

    public void registerReadOnly(String name, String description, Function<JsonObject, JsonObject> handler) {
      reads.put(name, handler);
    }

    public void registerAction(String name, String description, Function<JsonObject, JsonObject> handler) {
      actions.put(name, handler);
    }
  }

  private static final class Settings implements NeoSettingsPort {
    String driver = "API";

    public SettingsSnapshot snapshot() {
      return new SettingsSnapshot("Qin", "", "", "", driver, "", "", "", false, "RULES_ONLY", 90,
          false, false, true, true, "http://127.0.0.1:12345/wake", "", "");
    }

    public SettingsSnapshot update(Consumer<MutableSettings> mutator) { throw unsupported(); }
    public String personaText() { throw unsupported(); }
    public void savePersona(String text) { throw unsupported(); }
    public String preferencesText() { throw unsupported(); }
    public void savePreferences(String text) { throw unsupported(); }
    public HistoryView recentDialogue(int limit) { throw unsupported(); }
    public Set<UUID> authorizedPlayers() { return Set.of(); }
    public boolean authorizePlayer(UUID id) { throw unsupported(); }
    public boolean revokePlayer(UUID id) { throw unsupported(); }
    public boolean harnessEnabled() { return true; }
    public void toggleHarness() { throw unsupported(); }
    public void emergencyStop() { throw unsupported(); }
  }

  private static final class Journal implements NeoDriverCoordinator.AmendmentPort {
    private final Map<String, WorkOrder> orders = new LinkedHashMap<>();

    public WorkOrder createOrder(String scope, String uuid, String name, String role, String text,
        String item, int count, String driver) {
      var id = "work-" + (orders.size() + 1);
      return save(new WorkOrder(id, scope, uuid, name, role, text, item, count, 0, "OPEN", "", 0,
          driver, "", orders.size(), "", List.of()));
    }

    public WorkOrder claim(String id, String scope, String owner, String driver) {
      var order = byId(id);
      assertEquals(scope, order.worldScope());
      return change(order, "ACTIVE", owner, order.claimGeneration() + 1, driver, order.targetCount(), "");
    }

    public WorkOrder complete(String id, String owner, long generation, String outcome, String summary) {
      var order = byId(id);
      assertEquals(owner, order.claimOwner());
      assertEquals(generation, order.claimGeneration());
      return change(order, outcome, owner, generation, order.driver(), order.targetCount(), outcome);
    }

    public WorkOrder cancel(String id, String actor, boolean admin, String reason) {
      var order = byId(id);
      assertTrue(admin || actor.equals(order.senderUuid()));
      return change(order, "CANCELLED", "", order.claimGeneration() + 1, order.driver(), order.targetCount(), "");
    }

    public WorkOrder amend(WorkOrder expected, UUID actor, Decision amendment) {
      assertSame(expected, byId(expected.workId()));
      assertEquals(expected.senderUuid(), actor.toString());
      return change(expected, expected.state(), expected.claimOwner(), expected.claimGeneration(),
          expected.driver(), expected.targetCount() + amendment.newCount(), "");
    }

    public List<WorkOrder> list(String scope, String player, String status, int offset, int limit) {
      return orders.values().stream().filter(order -> scope.equals(order.worldScope()))
          .filter(order -> player.isBlank() || player.equals(order.senderUuid())).skip(offset).limit(limit).toList();
    }

    public WorkOrder byId(String id) { return orders.get(id); }
    public WorkOrder active(String scope) { throw unsupported(); }

    public WorkOrder recordVerifiedDelivery(String id, String scope, String driver, int delta, String note) {
      throw unsupported();
    }

    public Progress progressOf(WorkOrder order) {
      return new Progress(order.targetCount(), 0, order.targetCount(), false, 0, false);
    }

    private WorkOrder change(WorkOrder before, String state, String owner, long generation, String driver,
        int count, String outcome) {
      return save(new WorkOrder(before.workId(), before.worldScope(), before.senderUuid(), before.senderName(),
          before.role(), before.text(), before.targetItem(), count, 0, state, owner, generation, driver, "",
          before.updatedAt(), outcome, List.of()));
    }

    private WorkOrder save(WorkOrder order) {
      orders.put(order.workId(), order);
      return order;
    }
  }

  private static UnsupportedOperationException unsupported() { return new UnsupportedOperationException(); }
}
