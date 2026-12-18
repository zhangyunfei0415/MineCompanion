package dev.mibao.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Secret-free, restart-deduplicated performance and reliability telemetry for material preparation,
 * mouse gestures, and workstation interactions. Zero {@code net.minecraft.*} dependencies.
 */
public final class PrepTelemetry {
  public record Segment(
      String dedupKey,
      String runId,
      String segmentId,
      String taskId,
      String opId,
      String attemptId,
      String requestAlias,
      long wallMs,
      long ticks,
      int modelRoundtrips,
      int harnessRequests,
      int fullGuiReads,
      int menuClicks,
      int worldInteractions,
      int resyncs,
      int materialLoss,
      int pendingLocks,
      long maxPendingBlockMs,
      int manualF8Interventions,
      boolean pausedExcluded,
      boolean tpsUnavailable) {}

  public record Summary(
      int uniqueSegments,
      long wallMs,
      long ticks,
      int modelRoundtrips,
      int harnessRequests,
      int fullGuiReads,
      int menuClicks,
      int worldInteractions,
      int resyncs,
      int materialLoss,
      int pendingLocks,
      long maxPendingBlockMs,
      int manualF8Interventions) {}

  private static final int MAX_SEGMENTS = 512;
  private static final int MAX_SEEN_KEYS = 4096;
  private final Map<String, Segment> segments = new LinkedHashMap<>();
  private final Set<String> seenKeys = new LinkedHashSet<>();
  private long cumulativeUnique;
  private long cumulativeWallMs;
  private long cumulativeTicks;
  private long cumulativeModel;
  private long cumulativeHarness;
  private long cumulativeGuiReads;
  private long cumulativeClicks;
  private long cumulativeWorld;
  private long cumulativeResyncs;
  private long cumulativeLoss;
  private long cumulativePending;
  private long cumulativeMaxPendingBlockMs;
  private long cumulativeF8;
  private long evictedSegments;

  private static final PrepTelemetry SHARED = new PrepTelemetry();

  public static PrepTelemetry shared() {
    return SHARED;
  }

  public static String sanitizeRequestId(String rawRequestId) {
    if (rawRequestId == null || rawRequestId.isBlank()) return "none";
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(rawRequestId.trim().getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder("req_");
      for (int i = 0; i < 6; i++) {
        hex.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
        hex.append(Character.forDigit(digest[i] & 0xF, 16));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException impossible) {
      return "req_unknown";
    }
  }

  public static String dedupKey(
      String runId, String segmentId, String taskId, String opId, String attemptId) {
    return nonNull(runId)
        + "|"
        + nonNull(segmentId)
        + "|"
        + nonNull(taskId)
        + "|"
        + nonNull(opId)
        + "|"
        + nonNull(attemptId);
  }

  public synchronized void record(Segment segment) {
    if (segment == null || segment.dedupKey() == null || segment.dedupKey().isBlank()) return;
    String key = segment.dedupKey();
    Segment previous = segments.get(key);
    if (previous != null) {
      accumulate(previous, -1L);
    } else {
      if (segments.size() >= MAX_SEGMENTS) {
        segments.remove(segments.keySet().iterator().next());
        evictedSegments++;
      }
      if (seenKeys.add(key)) {
        cumulativeUnique++;
        if (seenKeys.size() > MAX_SEEN_KEYS) {
          var oldestKey = seenKeys.iterator().next();
          seenKeys.remove(oldestKey);
        }
      }
    }
    // Same composite ID across restart updates/replaces rather than double-counting. Cumulative
    // totals retain expired-window history and the active map remains the bounded detail view.
    accumulate(segment, 1L);
    segments.put(key, segment);
  }

  private void accumulate(Segment s, long sign) {
    cumulativeWallMs = safeDelta(cumulativeWallMs, s.wallMs(), sign);
    cumulativeTicks = safeDelta(cumulativeTicks, s.ticks(), sign);
    cumulativeModel = safeDelta(cumulativeModel, s.modelRoundtrips(), sign);
    cumulativeHarness = safeDelta(cumulativeHarness, s.harnessRequests(), sign);
    cumulativeGuiReads = safeDelta(cumulativeGuiReads, s.fullGuiReads(), sign);
    cumulativeClicks = safeDelta(cumulativeClicks, s.menuClicks(), sign);
    cumulativeWorld = safeDelta(cumulativeWorld, s.worldInteractions(), sign);
    cumulativeResyncs = safeDelta(cumulativeResyncs, s.resyncs(), sign);
    cumulativeLoss = safeDelta(cumulativeLoss, s.materialLoss(), sign);
    cumulativePending = safeDelta(cumulativePending, s.pendingLocks(), sign);
    cumulativeMaxPendingBlockMs =
        Math.max(cumulativeMaxPendingBlockMs, Math.max(0L, s.maxPendingBlockMs()));
    cumulativeF8 = safeDelta(cumulativeF8, s.manualF8Interventions(), sign);
  }

  private static long safeDelta(long current, long value, long sign) {
    long delta = sign < 0 ? -Math.max(0L, value) : Math.max(0L, value);
    try {
      return Math.max(0L, Math.addExact(current, delta));
    } catch (ArithmeticException overflow) {
      return sign < 0 ? Long.MAX_VALUE : Long.MAX_VALUE;
    }
  }

  public synchronized void recordOp(
      String runId,
      String segmentId,
      String taskId,
      String opId,
      String attemptId,
      String rawRequestId,
      long wallMs,
      long ticks,
      int menuClicks,
      int resyncs,
      int worldInteractions,
      int fullGuiReads) {
    String key = dedupKey(runId, segmentId, taskId, opId, attemptId);
    record(
        new Segment(
            key,
            nonNull(runId),
            nonNull(segmentId),
            nonNull(taskId),
            nonNull(opId),
            nonNull(attemptId),
            sanitizeRequestId(rawRequestId),
            Math.max(0L, wallMs),
            Math.max(0L, ticks),
            0,
            0,
            Math.max(0, fullGuiReads),
            Math.max(0, menuClicks),
            Math.max(0, worldInteractions),
            Math.max(0, resyncs),
            0,
            0,
            0L,
            0,
            false,
            false));
  }

  public synchronized Summary summarize() {
    return new Summary(
        (int) Math.min(Integer.MAX_VALUE, cumulativeUnique),
        cumulativeWallMs,
        cumulativeTicks,
        (int) Math.min(Integer.MAX_VALUE, cumulativeModel),
        (int) Math.min(Integer.MAX_VALUE, cumulativeHarness),
        (int) Math.min(Integer.MAX_VALUE, cumulativeGuiReads),
        (int) Math.min(Integer.MAX_VALUE, cumulativeClicks),
        (int) Math.min(Integer.MAX_VALUE, cumulativeWorld),
        (int) Math.min(Integer.MAX_VALUE, cumulativeResyncs),
        (int) Math.min(Integer.MAX_VALUE, cumulativeLoss),
        (int) Math.min(Integer.MAX_VALUE, cumulativePending),
        cumulativeMaxPendingBlockMs,
        (int) Math.min(Integer.MAX_VALUE, cumulativeF8));
  }

  public synchronized JsonObject toJson() {
    Summary sum = summarize();
    var out = new JsonObject();
    out.addProperty("unique_segments", sum.uniqueSegments());
    out.addProperty("window_segments", segments.size());
    out.addProperty("evicted_segments", evictedSegments);
    out.addProperty("wall_ms", sum.wallMs());
    out.addProperty("ticks", sum.ticks());
    out.addProperty("model_roundtrips", sum.modelRoundtrips());
    out.addProperty("harness_requests", sum.harnessRequests());
    out.addProperty("full_gui_reads", sum.fullGuiReads());
    out.addProperty("menu_clicks", sum.menuClicks());
    out.addProperty("world_interactions", sum.worldInteractions());
    out.addProperty("resyncs", sum.resyncs());
    out.addProperty("material_loss", sum.materialLoss());
    out.addProperty("pending_locks", sum.pendingLocks());
    out.addProperty("max_pending_block_ms", sum.maxPendingBlockMs());
    out.addProperty("manual_f8_interventions", sum.manualF8Interventions());
    return out;
  }

  public synchronized JsonArray exportSegments(int limit) {
    var arr = new JsonArray();
    int count = 0;
    int cap = Math.max(1, Math.min(200, limit));
    for (Segment s : segments.values()) {
      if (count++ >= cap) break;
      var o = new JsonObject();
      o.addProperty("dedup_key", s.dedupKey());
      o.addProperty("run_id", s.runId());
      o.addProperty("segment_id", s.segmentId());
      o.addProperty("task_id", s.taskId());
      o.addProperty("op_id", s.opId());
      o.addProperty("attempt_id", s.attemptId());
      o.addProperty("request_alias", s.requestAlias());
      o.addProperty("wall_ms", s.wallMs());
      o.addProperty("ticks", s.ticks());
      o.addProperty("menu_clicks", s.menuClicks());
      o.addProperty("resyncs", s.resyncs());
      o.addProperty("world_interactions", s.worldInteractions());
      o.addProperty("full_gui_reads", s.fullGuiReads());
      arr.add(o);
    }
    return arr;
  }

  public synchronized void clear() {
    segments.clear();
    seenKeys.clear();
    cumulativeUnique = 0L;
    cumulativeWallMs = 0L;
    cumulativeTicks = 0L;
    cumulativeModel = 0L;
    cumulativeHarness = 0L;
    cumulativeGuiReads = 0L;
    cumulativeClicks = 0L;
    cumulativeWorld = 0L;
    cumulativeResyncs = 0L;
    cumulativeLoss = 0L;
    cumulativePending = 0L;
    cumulativeMaxPendingBlockMs = 0L;
    cumulativeF8 = 0L;
    evictedSegments = 0L;
  }

  private static String nonNull(String s) {
    return s == null ? "" : s.trim();
  }

  private static long safeAdd(long a, long b) {
    try {
      return Math.addExact(a, Math.max(0L, b));
    } catch (ArithmeticException overflow) {
      return Long.MAX_VALUE;
    }
  }
}
