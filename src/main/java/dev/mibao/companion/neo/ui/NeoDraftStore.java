package dev.mibao.companion.neo.ui;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Draft state, 1-step undo staging, and SESSION_DRAFTS whitelist persistence across Esc/reopen.
 * Pure Java with zero Minecraft imports for offline verification.
 */
public final class NeoDraftStore {
  public static final Map<String, String> SESSION_DRAFTS = new ConcurrentHashMap<>();

  private final Map<String, String> sessionStore;
  private final Map<String, String> drafts = new HashMap<>();
  private final Set<String> dirtyKeys = new HashSet<>();

  public NeoDraftStore() {
    this(SESSION_DRAFTS);
  }

  public NeoDraftStore(Map<String, String> sessionStore) {
    this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore");
    this.drafts.putAll(sessionStore);
  }

  /** Whitelist: only persona/* and mention/aliases survive Esc/reopen in SESSION_DRAFTS. */
  public static boolean isPersistableDraftKey(String key) {
    return key != null && (key.startsWith("persona/") || key.equals("mention/aliases"));
  }

  public boolean hasKey(String key) {
    return drafts.containsKey(key);
  }

  public boolean hasPrefix(String prefix) {
    return dirtyKeys.stream().anyMatch(k -> k.startsWith(prefix));
  }

  public boolean hasDirty() {
    return !dirtyKeys.isEmpty();
  }

  public String value(String key, String fallback) {
    return drafts.getOrDefault(key, fallback);
  }

  public void put(String key, String value) {
    drafts.put(key, value);
  }

  public void putDirty(String key, String value, String baseline) {
    drafts.put(key, value);
    if (!Objects.equals(value, baseline)) dirtyKeys.add(key);
    else dirtyKeys.remove(key);
  }

  public void remove(String key) {
    drafts.remove(key);
    dirtyKeys.remove(key);
    sessionStore.remove(key);
  }

  public void clearPrefix(String prefix) {
    drafts.keySet().removeIf(k -> k.startsWith(prefix));
    dirtyKeys.removeIf(k -> k.startsWith(prefix));
    sessionStore.keySet().removeIf(k -> k.startsWith(prefix));
  }

  /** Flushes live widget strings and persists only whitelisted keys into the session store. */
  public void saveDrafts(Map<String, String> liveValues) {
    if (liveValues != null) {
      drafts.putAll(liveValues);
    }
    sessionStore.clear();
    for (var entry : drafts.entrySet()) {
      if (isPersistableDraftKey(entry.getKey())) {
        sessionStore.put(entry.getKey(), entry.getValue());
      }
    }
  }

  /** Stages a new document value while recording the previous draft for 1-step undo. */
  public void stageDocWithUndo(
      String key, String prevKey, String nextValue, String savedBaseline) {
    String cur = value(key, savedBaseline);
    if (!Objects.equals(cur, nextValue)) {
      put(prevKey, cur);
    }
    putDirty(key, nextValue, savedBaseline);
  }

  /** Restores the 1-step undo snapshot if present and removes the undo slot. */
  public boolean undoDoc(String key, String prevKey, String savedBaseline) {
    if (!hasKey(prevKey)) return false;
    String prev = value(prevKey, savedBaseline);
    putDirty(key, prev, savedBaseline);
    clearPrefix(prevKey);
    return true;
  }

  /** Clears transient local command input on task submit without touching persona drafts. */
  public void clearCommandOnSubmit() {
    remove("command");
  }
}
