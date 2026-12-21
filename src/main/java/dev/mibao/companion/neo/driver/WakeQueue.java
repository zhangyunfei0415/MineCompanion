package dev.mibao.companion.neo.driver;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/** Owner-thread wake queue. Each player keeps a slot while transport is cooling down. */
public final class WakeQueue {
  public interface Transport {
    CompletableFuture<Integer> send(String url, JsonObject payload, BooleanSupplier stillAuthorized);
    default void tick() {}
    default void reset() {}
  }

  private record Pending(JsonObject payload, BooleanSupplier authorized) {}
  private record Flight(String key, Pending pending, CompletableFuture<Integer> response) {}

  private final Map<String, Pending> pending = new LinkedHashMap<>();
  private final Transport transport;
  private final long cooldownMillis;
  private Flight flight;
  private long nextSend;

  public WakeQueue(Transport transport, long cooldownMillis) {
    this.transport = Objects.requireNonNull(transport);
    this.cooldownMillis = Math.max(1000, cooldownMillis);
  }

  public static boolean isWakeEligible(boolean enabled, String driver, String mode, boolean paused) {
    return enabled && "HARNESS".equals(driver) && !paused && !"POLL_ONLY".equalsIgnoreCase(mode);
  }

  /** A newer notification for the same player replaces its pending notification. The journal
   * remains the source of truth for all of that player's work. */
  public void enqueue(String playerInScope, JsonObject payload, BooleanSupplier stillAuthorized) {
    pending.put(playerInScope, new Pending(payload.deepCopy(), stillAuthorized));
  }

  public void tick(long nowMillis, String url, boolean eligible) {
    if (!eligible || url == null || url.isBlank()) {
      reset();
      return;
    }
    transport.tick();
    if (flight != null) {
      if (!flight.response().isDone()) return;
      int status = flight.response().handle((code, error) -> error == null && code != null ? code : 0).join();
      if (status == 429 && flight.pending().authorized().getAsBoolean()) {
        // Reinsert behind players already waiting. A newer event for this player wins.
        pending.putIfAbsent(flight.key(), flight.pending());
      }
      flight = null;
      nextSend = nowMillis + cooldownMillis;
    }
    if (nowMillis < nextSend) return;
    var entries = pending.entrySet().iterator();
    while (entries.hasNext()) {
      var entry = entries.next();
      String key = entry.getKey();
      Pending event = entry.getValue();
      entries.remove();
      if (!event.authorized().getAsBoolean()) continue;
      var response = transport.send(url, event.payload(), event.authorized());
      flight = new Flight(key, event, response);
      return;
    }
  }

  public void reset() {
    if (flight != null) transport.reset();
    flight = null;
    pending.clear();
    nextSend = 0;
  }
}
