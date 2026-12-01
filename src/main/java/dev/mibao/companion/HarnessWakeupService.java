package dev.mibao.companion;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mibao.companion.HarnessWakeupPolicy.Capability;
import dev.mibao.companion.HarnessWakeupPolicy.WakeStage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Asynchronous loopback-only HTTP wakeup client with bounded retries, zero retries on 429/pause,
 * separate delivery/turn/claim/completion counters, and zero-model-call /probe verification.
 */
public final class HarnessWakeupService {
  private static final HarnessWakeupService SHARED = new HarnessWakeupService(150L);

  private final HttpClient http;
  private final ExecutorService executor;
  private final long retryDelayMs;

  private Capability capability = Capability.UNVERIFIED;
  private WakeStage lastStage = WakeStage.SKIPPED;
  private long attemptsCount;
  private long deliveredCount;
  private long turnStartedCount;
  private long claimedCount;
  private long completedCount;
  private long rateLimitedCount;
  private long failedCount;
  private long skippedCount;
  private long lastAttemptAtMs;
  private long lastSuccessAtMs;
  private long rateLimitedUntilMs;
  private int lastHttpStatus;
  private String lastError = "";
  private String lastProbeStatus = "未探测";
  private String lastWorkId = "";
  private final Set<String> claimedWorkIds = new HashSet<>();

  private record PendingCoalescedWake(
      String endpoint,
      String token,
      JsonObject payload,
      int cooldownSec,
      BooleanSupplier isPaused,
      Predicate<String> isWorkAlreadyClaimed) {}

  private final ScheduledExecutorService coalesceScheduler =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "minecompanion-harness-wake-coalesce");
            t.setDaemon(true);
            return t;
          });
  private PendingCoalescedWake pendingCoalesced;
  private boolean coalesceScheduled;
  private long coalescedCount;

  HarnessWakeupService(long retryDelayMs) {
    this.retryDelayMs = Math.max(0L, retryDelayMs);
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    this.executor =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "minecompanion-harness-wake");
              t.setDaemon(true);
              return t;
            });
  }

  public static HarnessWakeupService shared() {
    return SHARED;
  }

  /**
   * Sends a wakeup immediately if outside cooldown/429 window; otherwise coalesces into a single
   * delayed reminder so sequential orders from multiple players are never silently dropped.
   */
  public Future<WakeStage> triggerOrCoalesceWake(
      String endpoint,
      String token,
      JsonObject payload,
      int cooldownSec,
      BooleanSupplier isPaused,
      Predicate<String> isWorkAlreadyClaimed) {
    long now = System.currentTimeMillis();
    String workId = payload != null && payload.has("work_id") ? payload.get("work_id").getAsString() : "";
    long delayMs = 0L;
    synchronized (this) {
      boolean claimed =
          !workId.isBlank()
              && (claimedWorkIds.contains(workId)
                  || (isWorkAlreadyClaimed != null && isWorkAlreadyClaimed.test(workId)));
      if ((isPaused != null && isPaused.getAsBoolean()) || claimed) {
        skippedCount++;
        lastStage = WakeStage.SKIPPED;
        return CompletableFuture.completedFuture(WakeStage.SKIPPED);
      }
      long cooldownMs = Math.max(2, cooldownSec) * 1000L;
      long untilReady = Math.max(rateLimitedUntilMs, lastAttemptAtMs > 0 ? lastAttemptAtMs + cooldownMs : 0L);
      if (untilReady > now) {
        delayMs = (untilReady - now) + 100L;
        JsonObject copy = payload == null ? new JsonObject() : payload.deepCopy();
        copy.addProperty("coalesced_pending", true);
        pendingCoalesced =
            new PendingCoalescedWake(
                endpoint, token, copy, cooldownSec, isPaused, isWorkAlreadyClaimed);
        coalescedCount++;
        if (!coalesceScheduled) {
          coalesceScheduled = true;
          coalesceScheduler.schedule(this::flushCoalescedWake, delayMs, TimeUnit.MILLISECONDS);
        }
        return CompletableFuture.completedFuture(WakeStage.DELIVERED);
      }
    }
    return triggerWakeAsync(endpoint, token, payload, cooldownSec, isPaused, isWorkAlreadyClaimed);
  }

  private void flushCoalescedWake() {
    PendingCoalescedWake next;
    synchronized (this) {
      coalesceScheduled = false;
      next = pendingCoalesced;
      pendingCoalesced = null;
      if (next == null) return;
      long now = System.currentTimeMillis();
      long cooldownMs = Math.max(2, next.cooldownSec()) * 1000L;
      long untilReady =
          Math.max(rateLimitedUntilMs, lastAttemptAtMs > 0 ? lastAttemptAtMs + cooldownMs : 0L);
      if (untilReady > now) {
        pendingCoalesced = next;
        coalesceScheduled = true;
        coalesceScheduler.schedule(
            this::flushCoalescedWake, (untilReady - now) + 100L, TimeUnit.MILLISECONDS);
        return;
      }
    }
    triggerWakeAsync(
        next.endpoint(),
        next.token(),
        next.payload(),
        next.cooldownSec(),
        next.isPaused(),
        next.isWorkAlreadyClaimed());
  }

  public Future<WakeStage> triggerWakeAsync(
      String endpoint,
      String token,
      JsonObject payload,
      int cooldownSec,
      BooleanSupplier isPaused,
      Predicate<String> isWorkAlreadyClaimed) {
    long now = System.currentTimeMillis();
    String workId = payload != null && payload.has("work_id") ? payload.get("work_id").getAsString() : "";
    synchronized (this) {
      if ((now < rateLimitedUntilMs)
          || (isPaused != null && isPaused.getAsBoolean())
          || (!workId.isBlank()
              && (claimedWorkIds.contains(workId)
                  || (isWorkAlreadyClaimed != null && isWorkAlreadyClaimed.test(workId))))) {
        skippedCount++;
        lastStage = WakeStage.SKIPPED;
        return CompletableFuture.completedFuture(WakeStage.SKIPPED);
      }
    }
    return executor.submit(
        () -> deliverWithBoundedRetries(endpoint, token, payload, cooldownSec, isPaused, isWorkAlreadyClaimed));
  }

  WakeStage deliverWithBoundedRetries(
      String endpoint,
      String token,
      JsonObject payload,
      int cooldownSec,
      BooleanSupplier isPaused,
      Predicate<String> isWorkAlreadyClaimed) {
    URI uri;
    try {
      uri = HarnessWakeupPolicy.validateLoopbackUrl(endpoint);
    } catch (IllegalArgumentException e) {
      synchronized (this) {
        failedCount++;
        lastStage = WakeStage.FAILED;
        lastError = e.getMessage();
      }
      return WakeStage.FAILED;
    }

    String workId = payload != null && payload.has("work_id") ? payload.get("work_id").getAsString() : "";
    String body = payload == null ? "{}" : payload.toString();

    for (int attempt = 0; attempt <= 2; attempt++) {
      synchronized (this) {
        long now = System.currentTimeMillis();
        boolean claimed =
            !workId.isBlank()
                && (claimedWorkIds.contains(workId)
                    || (isWorkAlreadyClaimed != null && isWorkAlreadyClaimed.test(workId)));
        if ((isPaused != null && isPaused.getAsBoolean()) || claimed || now < rateLimitedUntilMs) {
          skippedCount++;
          lastStage = WakeStage.SKIPPED;
          return WakeStage.SKIPPED;
        }
        attemptsCount++;
        lastAttemptAtMs = now;
        lastWorkId = workId;
      }

      try {
        HttpRequest.Builder req =
            HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (token != null && !token.isBlank()) {
          req.header("Authorization", "Bearer " + token.trim());
        }
        HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        int code = resp.statusCode();
        synchronized (this) {
          lastHttpStatus = code;
          if (code >= 200 && code < 300) {
            deliveredCount++;
            lastSuccessAtMs = System.currentTimeMillis();
            lastError = "";
            WakeStage resultStage = WakeStage.DELIVERED;
            try {
              var parsed = JsonParser.parseString(resp.body()).getAsJsonObject();
              if (parsed.has("stage")
                  && "TURN_STARTED".equalsIgnoreCase(parsed.get("stage").getAsString())) {
                turnStartedCount++;
                resultStage = WakeStage.TURN_STARTED;
              }
              if (parsed.has("capability")
                  && "POLL_ONLY".equalsIgnoreCase(parsed.get("capability").getAsString())) {
                capability = Capability.POLL_ONLY;
              } else {
                capability = Capability.ACTIVE_WAKE;
              }
            } catch (Exception ignored) {
              capability = Capability.ACTIVE_WAKE;
            }
            lastStage = resultStage;
            return resultStage;
          }
          if (code == 429) {
            rateLimitedCount++;
            rateLimitedUntilMs = System.currentTimeMillis() + Math.max(2, cooldownSec) * 1000L;
            lastStage = WakeStage.RATE_LIMITED;
            lastError = "HTTP 429 RATE_LIMITED";
            // Zero retries on 429 rate-limit!
            return WakeStage.RATE_LIMITED;
          }
          if (code == 400 || code == 401 || code == 403 || code == 404) {
            failedCount++;
            lastStage = WakeStage.FAILED;
            lastError = "HTTP " + code;
            return WakeStage.FAILED;
          }
          lastError = "HTTP " + code;
        }
      } catch (Exception ex) {
        synchronized (this) {
          lastHttpStatus = 0;
          lastError = Rules.clean(ex.getClass().getSimpleName() + ": " + ex.getMessage(), 140);
        }
      }

      if (attempt < 2 && retryDelayMs > 0) {
        try {
          Thread.sleep(retryDelayMs * (attempt + 1));
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }

    synchronized (this) {
      failedCount++;
      lastStage = WakeStage.FAILED;
      return WakeStage.FAILED;
    }
  }

  public JsonObject probeConnection(String wakeEndpoint, String token) {
    URI probeUri = HarnessWakeupPolicy.resolveProbeUrl(wakeEndpoint);
    var payload = new JsonObject();
    payload.addProperty("probe", true);
    payload.addProperty("model_calls", 0);
    payload.addProperty("timestamp", System.currentTimeMillis());

    var out = new JsonObject();
    try {
      HttpRequest.Builder req =
          HttpRequest.newBuilder(probeUri)
              .timeout(Duration.ofSeconds(3))
              .header("Content-Type", "application/json; charset=utf-8")
              .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8));
      if (token != null && !token.isBlank()) {
        req.header("Authorization", "Bearer " + token.trim());
      }
      HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
      int code = resp.statusCode();
      synchronized (this) {
        lastHttpStatus = code;
        if (code >= 200 && code < 300) {
          var parsed = JsonParser.parseString(resp.body()).getAsJsonObject();
          String capRaw =
              parsed.has("capability")
                  ? parsed.get("capability").getAsString()
                  : "ACTIVE_WAKE";
          capability =
              "POLL_ONLY".equalsIgnoreCase(capRaw)
                  ? Capability.POLL_ONLY
                  : Capability.ACTIVE_WAKE;
          lastProbeStatus = "正常 (" + capability.name() + ")";
          lastError = "";
          out.addProperty("ok", true);
          out.addProperty("capability", capability.name());
          out.addProperty("model_calls", 0);
          out.addProperty("status", lastProbeStatus);
          return out;
        }
        capability = Capability.POLL_ONLY;
        lastProbeStatus = "失败 HTTP " + code + "（降级 POLL_ONLY）";
        lastError = lastProbeStatus;
      }
    } catch (Exception e) {
      synchronized (this) {
        capability = Capability.POLL_ONLY;
        lastProbeStatus = "不可达（降级 POLL_ONLY）";
        lastError = Rules.clean(e.getMessage(), 120);
      }
    }
    out.addProperty("ok", false);
    out.addProperty("capability", capability.name());
    out.addProperty("model_calls", 0);
    out.addProperty("status", lastProbeStatus);
    return out;
  }

  public synchronized void markClaimed(String workId) {
    if (workId != null && !workId.isBlank()) claimedWorkIds.add(workId);
    claimedCount++;
    lastStage = WakeStage.CLAIMED;
  }

  public synchronized void markCompleted(String workId) {
    completedCount++;
    lastStage = WakeStage.COMPLETED;
  }

  public synchronized Capability capability() {
    return capability;
  }

  public synchronized long lastAttemptAtMs() {
    return lastAttemptAtMs;
  }

  public synchronized boolean isRateLimitedNow() {
    return System.currentTimeMillis() < rateLimitedUntilMs;
  }

  public synchronized JsonObject statusJson() {
    var o = new JsonObject();
    o.addProperty("capability", capability.name());
    o.addProperty("last_stage", lastStage.name());
    o.addProperty("attempts", attemptsCount);
    o.addProperty("delivered", deliveredCount);
    o.addProperty("turn_started", turnStartedCount);
    o.addProperty("claimed", claimedCount);
    o.addProperty("completed", completedCount);
    o.addProperty("rate_limited", rateLimitedCount);
    o.addProperty("failed", failedCount);
    o.addProperty("skipped", skippedCount);
    o.addProperty("coalesced", coalescedCount);
    o.addProperty("last_http_status", lastHttpStatus);
    o.addProperty("last_probe_status", lastProbeStatus);
    o.addProperty("last_work_id", lastWorkId);
    o.addProperty("last_error", lastError);
    return o;
  }
}
