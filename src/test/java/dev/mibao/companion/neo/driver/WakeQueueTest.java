package dev.mibao.companion.neo.driver;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class WakeQueueTest {
  @Test
  void secondPlayerIsDeliveredAfterCooldownAnd429ThenFirstRetries() {
    var sent = new ArrayList<String>();
    var responses = new ArrayList<CompletableFuture<Integer>>();
    var queue = new WakeQueue((url, body, authorized) -> {
      sent.add(body.get("mention_id").getAsString());
      var response = new CompletableFuture<Integer>();
      responses.add(response);
      return response;
    }, 1000);
    queue.enqueue("alice", event("a1"), () -> true);
    queue.tick(1, "local", true);
    queue.enqueue("bob", event("b1"), () -> true);
    queue.enqueue("bob", event("b2"), () -> true);
    responses.getFirst().complete(429);
    queue.tick(2, "local", true);
    queue.tick(1001, "local", true);
    assertEquals(List.of("a1"), sent);
    queue.tick(1002, "local", true);
    responses.getLast().complete(200);
    queue.tick(1003, "local", true);
    queue.tick(2003, "local", true);
    assertEquals(List.of("a1", "b2", "a1"), sent);
  }

  @Test
  void pausedOrRevokedEventsDoNotSend() {
    var queue = new WakeQueue((url, body, authorized) -> fail("Unexpected wake"), 1000);
    assertTrue(WakeQueue.isWakeEligible(true, "HARNESS", "ACTIVE_WAKE", false));
    assertFalse(WakeQueue.isWakeEligible(true, "HARNESS", "POLL_ONLY", false));
    assertFalse(WakeQueue.isWakeEligible(true, "HARNESS", "ACTIVE_WAKE", true));
    assertFalse(WakeQueue.isWakeEligible(true, "API", "ACTIVE_WAKE", false));
    queue.enqueue("alice", event("a1"), () -> true);
    queue.tick(1, "local", false);
    queue.enqueue("bob", event("b1"), () -> false);
    queue.tick(1001, "local", true);
  }

  private static JsonObject event(String id) {
    var event = new JsonObject();
    event.addProperty("mention_id", id);
    return event;
  }
}
