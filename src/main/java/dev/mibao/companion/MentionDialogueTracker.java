package dev.mibao.companion;

import java.util.*;

/**
 * Per-(worldScope, senderUuid) bounded conversation tracker for:
 * 1) No-@ follow-up continuation after the companion asks a clarification question (configurable
 *    window, default 90s, 0 or 15..3600s);
 * 2) Short-window (~1s) burst coalescing so two rapid chat lines from the same player merge cleanly
 *    before semantic triage.
 *
 * <p>Zero {@code net.minecraft.*} imports so all state transitions are directly offline-testable.
 */
public final class MentionDialogueTracker {
  public static final long DEFAULT_BURST_WINDOW_MS = 1000L;
  public static final int MAX_FOLLOWUP_SESSIONS = 32;

  public record FollowupSession(
      String worldScope,
      String senderUuid,
      String senderName,
      String pendingQuestion,
      String pendingDraft,
      String relatedWorkId,
      long createdMs,
      long expiresAtMs) {}

  public record MergedBurst(
      String worldScope,
      String senderUuid,
      String senderName,
      String matchedAlias,
      String combinedRaw,
      String combinedExtracted,
      boolean followup,
      String pendingQuestion,
      String pendingDraft,
      String relatedWorkId,
      long firstAtMs) {}

  private static final class PendingBurst {
    final String worldScope;
    final String senderUuid;
    final String senderName;
    final String matchedAlias;
    final StringBuilder rawLines = new StringBuilder();
    final StringBuilder extractedLines = new StringBuilder();
    final boolean followup;
    final String pendingQuestion;
    final String pendingDraft;
    final String relatedWorkId;
    final long firstAtMs;
    long dueAtMs;

    PendingBurst(
        String worldScope,
        String senderUuid,
        String senderName,
        String matchedAlias,
        String firstRaw,
        String firstExtracted,
        boolean followup,
        String pendingQuestion,
        String pendingDraft,
        String relatedWorkId,
        long nowMs,
        long mergeWindowMs) {
      this.worldScope = worldScope;
      this.senderUuid = senderUuid;
      this.senderName = senderName;
      this.matchedAlias = matchedAlias;
      this.rawLines.append(firstRaw);
      this.extractedLines.append(firstExtracted);
      this.followup = followup;
      this.pendingQuestion = pendingQuestion;
      this.pendingDraft = pendingDraft;
      this.relatedWorkId = relatedWorkId;
      this.firstAtMs = nowMs;
      this.dueAtMs = nowMs + Math.max(0L, mergeWindowMs);
    }

    void append(String raw, String extracted, long nowMs, long mergeWindowMs) {
      if (raw != null && !raw.isBlank()) {
        if (rawLines.length() > 0) rawLines.append("；");
        rawLines.append(Rules.clean(raw, 200).trim());
      }
      if (extracted != null && !extracted.isBlank()) {
        if (extractedLines.length() > 0) extractedLines.append("；");
        extractedLines.append(Rules.clean(extracted, 200).trim());
      }
      this.dueAtMs = Math.max(this.dueAtMs, nowMs + Math.max(0L, mergeWindowMs));
    }

    MergedBurst toMerged() {
      return new MergedBurst(
          worldScope,
          senderUuid,
          senderName,
          matchedAlias,
          Rules.clean(rawLines.toString(), 480),
          Rules.clean(extractedLines.toString(), 480),
          followup,
          pendingQuestion,
          pendingDraft,
          relatedWorkId,
          firstAtMs);
    }
  }

  private final Map<String, FollowupSession> followups = new LinkedHashMap<>();
  private final Map<String, PendingBurst> bursts = new LinkedHashMap<>();
  private final Map<String, Long> playerSeq = new HashMap<>();

  public synchronized long bumpPlayerSeq(String worldScope, String senderUuid) {
    String key = keyOf(worldScope, senderUuid);
    if (key.isEmpty()) return 0L;
    long next = playerSeq.getOrDefault(key, 0L) + 1L;
    playerSeq.put(key, next);
    return next;
  }

  public synchronized long currentPlayerSeq(String worldScope, String senderUuid) {
    String key = keyOf(worldScope, senderUuid);
    return key.isEmpty() ? 0L : playerSeq.getOrDefault(key, 0L);
  }

  public synchronized void clearPlayerIfSeq(String worldScope, String senderUuid, long seq) {
    String key = keyOf(worldScope, senderUuid);
    if (key.isEmpty()) return;
    if (seq > 0L && playerSeq.getOrDefault(key, 0L) != seq) return;
    followups.remove(key);
    bursts.remove(key);
  }

  public synchronized void openClarificationIfSeq(
      String worldScope,
      String senderUuid,
      long seq,
      String senderName,
      String question,
      String draft,
      String relatedWorkId,
      long nowMs,
      int ttlSeconds) {
    String key = keyOf(worldScope, senderUuid);
    if (key.isEmpty()) return;
    if (seq > 0L && playerSeq.getOrDefault(key, 0L) != seq) return;
    openClarification(worldScope, senderUuid, senderName, question, draft, relatedWorkId, nowMs, ttlSeconds);
  }

  public synchronized void openClarification(
      String worldScope,
      String senderUuid,
      String senderName,
      String question,
      String draft,
      String relatedWorkId,
      long nowMs,
      int ttlSeconds) {
    pruneLocked(worldScope, nowMs);
    int normalizedTtl = ModelProfileStore.normalizeMentionFollowupSeconds(ttlSeconds);
    if (normalizedTtl <= 0) return;
    String key = keyOf(worldScope, senderUuid);
    if (key.isEmpty()) return;
    while (followups.size() >= MAX_FOLLOWUP_SESSIONS) {
      String oldest = followups.keySet().iterator().next();
      followups.remove(oldest);
    }
    followups.put(
        key,
        new FollowupSession(
            safeScope(worldScope),
            senderUuid.strip(),
            Rules.clean(senderName, 32),
            Rules.clean(question, 200),
            Rules.clean(draft, 300),
            relatedWorkId == null ? "" : relatedWorkId.strip(),
            nowMs,
            nowMs + normalizedTtl * 1000L));
  }

  public synchronized FollowupSession peekActive(
      String worldScope, String senderUuid, long nowMs) {
    pruneLocked(worldScope, nowMs);
    String key = keyOf(worldScope, senderUuid);
    if (key.isEmpty()) return null;
    FollowupSession s = followups.get(key);
    if (s == null || nowMs > s.expiresAtMs()) {
      followups.remove(key);
      return null;
    }
    return s;
  }

  public synchronized FollowupSession consumeActive(
      String worldScope, String senderUuid, long nowMs) {
    FollowupSession s = peekActive(worldScope, senderUuid, nowMs);
    if (s != null) {
      followups.remove(keyOf(worldScope, senderUuid));
    }
    return s;
  }

  public synchronized void clearPlayer(String worldScope, String senderUuid) {
    String key = keyOf(worldScope, senderUuid);
    if (!key.isEmpty()) {
      followups.remove(key);
      bursts.remove(key);
    }
  }

  public synchronized boolean hasPendingBurst(String worldScope, String senderUuid) {
    String key = keyOf(worldScope, senderUuid);
    return !key.isEmpty() && bursts.containsKey(key);
  }

  public synchronized boolean hasActiveFollowupOrBurst(
      String worldScope, String senderUuid, long nowMs) {
    return peekActive(worldScope, senderUuid, nowMs) != null
        || hasPendingBurst(worldScope, senderUuid);
  }

  public synchronized void stageBurst(
      String worldScope,
      String senderUuid,
      String senderName,
      String matchedAlias,
      String rawText,
      String extractedText,
      boolean followup,
      String pendingQuestion,
      String pendingDraft,
      String relatedWorkId,
      long nowMs,
      long mergeWindowMs) {
    String key = keyOf(worldScope, senderUuid);
    if (key.isEmpty()) return;
    playerSeq.put(key, playerSeq.getOrDefault(key, 0L) + 1L);
    PendingBurst existing = bursts.get(key);
    if (existing != null) {
      existing.append(rawText, extractedText, nowMs, mergeWindowMs);
      return;
    }
    bursts.put(
        key,
        new PendingBurst(
            safeScope(worldScope),
            senderUuid.strip(),
            Rules.clean(senderName, 32),
            matchedAlias == null ? "" : matchedAlias,
            Rules.clean(rawText, 240).trim(),
            Rules.clean(extractedText, 240).trim(),
            followup,
            pendingQuestion == null ? "" : pendingQuestion,
            pendingDraft == null ? "" : pendingDraft,
            relatedWorkId == null ? "" : relatedWorkId,
            nowMs,
            mergeWindowMs));
  }

  public synchronized List<MergedBurst> drainReady(String currentWorldScope, long nowMs) {
    pruneLocked(currentWorldScope, nowMs);
    if (bursts.isEmpty()) return List.of();
    String cur = safeScope(currentWorldScope);
    List<MergedBurst> out = new ArrayList<>();
    Iterator<Map.Entry<String, PendingBurst>> it = bursts.entrySet().iterator();
    while (it.hasNext()) {
      PendingBurst b = it.next().getValue();
      if (!cur.isEmpty() && !b.worldScope.isEmpty() && !cur.equals(b.worldScope)) {
        it.remove();
        continue;
      }
      if (nowMs >= b.dueAtMs) {
        out.add(b.toMerged());
        it.remove();
      }
    }
    return out;
  }

  public synchronized int activeFollowupCount(String worldScope, long nowMs) {
    pruneLocked(worldScope, nowMs);
    return followups.size();
  }

  public synchronized void clearAll() {
    followups.clear();
    bursts.clear();
    playerSeq.clear();
  }

  private void pruneLocked(String worldScope, long nowMs) {
    String cur = safeScope(worldScope);
    followups
        .entrySet()
        .removeIf(
            e -> {
              FollowupSession s = e.getValue();
              if (nowMs > s.expiresAtMs()) return true;
              return !cur.isEmpty() && !s.worldScope().isEmpty() && !cur.equals(s.worldScope());
            });
  }

  private static String safeScope(String scope) {
    return CompanionJournal.canonicalWorldScope(scope);
  }

  private static String keyOf(String worldScope, String senderUuid) {
    String u = senderUuid == null ? "" : senderUuid.strip();
    if (u.isEmpty()) return "";
    return safeScope(worldScope) + "::" + u;
  }
}
