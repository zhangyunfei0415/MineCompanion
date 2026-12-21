package dev.mibao.companion.neo.nav.core;

import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Thread-safe TTL edge blacklist mapping {@code (fromKey, toKey) -> expiresAtTick}.
 */
public final class EdgeBlacklist {
  public record EdgeKey(long fromKey, long toKey) {}

  private final Map<EdgeKey, Long> blocked = new HashMap<>();

  public EdgeBlacklist() {}

  private EdgeBlacklist(Map<EdgeKey, Long> initial) {
    this.blocked.putAll(initial);
  }

  public synchronized void block(long fromKey, long toKey, long currentTick, long ttlTicks) {
    if (ttlTicks <= 0) {
      return;
    }
    long expiresAt = currentTick + ttlTicks;
    EdgeKey key = new EdgeKey(fromKey, toKey);
    Long existing = blocked.get(key);
    if (existing == null || expiresAt > existing) {
      blocked.put(key, expiresAt);
    }
  }

  public synchronized boolean isBlocked(long fromKey, long toKey, long currentTick) {
    EdgeKey key = new EdgeKey(fromKey, toKey);
    Long expiresAt = blocked.get(key);
    if (expiresAt == null) {
      return false;
    }
    if (currentTick >= expiresAt) {
      blocked.remove(key);
      return false;
    }
    return true;
  }

  public synchronized int pruneExpired(long currentTick) {
    int removed = 0;
    Iterator<Map.Entry<EdgeKey, Long>> it = blocked.entrySet().iterator();
    while (it.hasNext()) {
      if (currentTick >= it.next().getValue()) {
        it.remove();
        removed++;
      }
    }
    return removed;
  }

  public synchronized void clear() {
    blocked.clear();
  }

  public synchronized int size() {
    return blocked.size();
  }

  public synchronized Map<EdgeKey, Long> entriesSnapshot(long currentTick) {
    pruneExpired(currentTick);
    return Collections.unmodifiableMap(new HashMap<>(blocked));
  }

  public synchronized EdgeBlacklist snapshotCopy(long currentTick) {
    pruneExpired(currentTick);
    return new EdgeBlacklist(blocked);
  }
}
