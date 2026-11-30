package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

class StreamingTransportTest {
  private static final String FIRST =
      "data: {\"choices\":[{\"delta\":{\"content\":\"正在检查\"}}]}\n\n";
  private static final String LAST =
      "data:"
          + " {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":3}}\n\n"
          + "data: [DONE]\n\n";

  private static URI uri(HttpServer s) {
    return URI.create("http://127.0.0.1:" + s.getAddress().getPort() + "/");
  }

  @Test
  void previewArrivesBeforeServerFinishesAndUsageIsOneAttempt() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var preview = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var seen = new AtomicReference<String>();
    server.createContext(
        "/",
        e -> {
          seen.set(new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          e.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
          e.sendResponseHeaders(200, 0);
          try (var out = e.getResponseBody()) {
            out.write(FIRST.getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
              release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            out.write(LAST.getBytes(StandardCharsets.UTF_8));
          } finally {
            e.close();
          }
        });
    server.start();
    var executor = Executors.newSingleThreadExecutor();
    try {
      var pending =
          executor.submit(
              () ->
                  ModelRequest.exchange(
                      HttpClient.newHttpClient(),
                      uri(server),
                      "fixture-key",
                      new JsonObject(),
                      false,
                      () -> {},
                      "CHAT",
                      true,
                      p -> preview.countDown()));
      assertTrue(
          preview.await(4, TimeUnit.SECONDS),
          "must receive text while server still holds final frame");
      assertFalse(pending.isDone());
      release.countDown();
      var result = pending.get(5, TimeUnit.SECONDS);
      assertEquals(1, result.attempts().size());
      assertEquals(20L, result.attempts().get(0).usage().input());
      assertTrue(JsonParser.parseString(seen.get()).getAsJsonObject().get("stream").getAsBoolean());
      assertEquals(
          "正在检查",
          ProviderWire.response(
                  "CHAT", JsonParser.parseString(result.response().body()).getAsJsonObject())
              .get("content")
              .getAsString());
    } finally {
      release.countDown();
      executor.shutdownNow();
      server.stop(0);
    }
  }

  @Test
  void streamErrorDoesNotRetryOrReturnTools() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var requests = new AtomicInteger();
    server.createContext(
        "/",
        e -> {
          requests.incrementAndGet();
          e.getResponseHeaders().add("Content-Type", "text/event-stream");
          e.sendResponseHeaders(200, 0);
          e.getResponseBody()
              .write(
                  (FIRST + "event: error\ndata: {\"error\":{\"type\":\"overloaded\"}}\n\n")
                      .getBytes(StandardCharsets.UTF_8));
          e.close();
        });
    server.start();
    try {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ModelRequest.exchange(
                  HttpClient.newHttpClient(),
                  uri(server),
                  "fixture-key",
                  new JsonObject(),
                  false,
                  () -> {},
                  "CHAT",
                  true,
                  p -> {}));
      assertEquals(1, requests.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void bufferedGatewayIsReportedHonestly() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        e -> {
          byte[] b =
              "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"整段回复\"}}]}"
                  .getBytes(StandardCharsets.UTF_8);
          e.getResponseHeaders().add("Content-Type", "application/json");
          e.sendResponseHeaders(200, b.length);
          e.getResponseBody().write(b);
          e.close();
        });
    server.start();
    try {
      var stage = new AtomicReference<String>();
      var result =
          ModelRequest.exchange(
              HttpClient.newHttpClient(),
              uri(server),
              "fixture-key",
              new JsonObject(),
              false,
              () -> {},
              "CHAT",
              true,
              p -> stage.set(p.stage()));
      assertTrue(stage.get().contains("未使用流式"));
      assertEquals(200, result.response().statusCode());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void cancellationClosesBlockedStreamWithoutAnotherRequest() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var preview = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var workerEnded = new CountDownLatch(1);
    var requests = new AtomicInteger();
    server.createContext(
        "/",
        e -> {
          requests.incrementAndGet();
          e.getResponseHeaders().add("Content-Type", "text/event-stream");
          e.sendResponseHeaders(200, 0);
          try {
            e.getResponseBody().write(FIRST.getBytes(StandardCharsets.UTF_8));
            e.getResponseBody().flush();
            release.await(5, TimeUnit.SECONDS);
          } catch (Exception ignored) {
          } finally {
            e.close();
          }
        });
    server.start();
    var executor = Executors.newSingleThreadExecutor();
    try {
      var f =
          executor.submit(
              () -> {
                try {
                  ModelRequest.exchange(
                      HttpClient.newHttpClient(),
                      uri(server),
                      "fixture-key",
                      new JsonObject(),
                      false,
                      () -> {},
                      "CHAT",
                      true,
                      p -> preview.countDown());
                } catch (Exception expected) {
                } finally {
                  workerEnded.countDown();
                }
              });
      assertTrue(preview.await(4, TimeUnit.SECONDS));
      f.cancel(true);
      assertTrue(workerEnded.await(3, TimeUnit.SECONDS), "cancel must close blocked body reader");
      assertEquals(1, requests.get());
    } finally {
      release.countDown();
      executor.shutdownNow();
      server.stop(0);
    }
  }

  @Test
  void deepSeekSseTailUsageSupportsBothFrameShapesAndIgnoresDuplicateSnapshots() throws Exception {
    for (boolean standaloneUsageFrame : new boolean[] {false, true}) {
      var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/",
          e -> {
            e.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            e.sendResponseHeaders(200, 0);
            StringBuilder sse = new StringBuilder();
            sse.append(
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"检查完成\"}}],\"usage\":null}\n\n");
            if (standaloneUsageFrame) {
              sse.append(
                  "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n");
              sse.append(
                  "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20,\"prompt_cache_hit_tokens\":90,\"prompt_cache_miss_tokens\":10}}\n\n");
              sse.append(
                  "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20,\"prompt_cache_hit_tokens\":90,\"prompt_cache_miss_tokens\":10}}\n\n");
            } else {
              sse.append(
                  "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20,\"prompt_cache_hit_tokens\":90,\"prompt_cache_miss_tokens\":10}}\n\n");
            }
            sse.append("data: [DONE]\n\n");
            e.getResponseBody().write(sse.toString().getBytes(StandardCharsets.UTF_8));
            e.close();
          });
      server.start();
      try {
        var recorded = new java.util.ArrayList<ModelRequest.Attempt>();
        var res =
            ModelRequest.exchange(
                HttpClient.newHttpClient(),
                uri(server),
                "fixture-key",
                new JsonObject(),
                false,
                () -> {},
                "CHAT",
                true,
                p -> {},
                recorded::add);
        assertEquals(1, recorded.size());
        assertEquals(ModelRequest.Outcome.HTTP_OK, recorded.get(0).outcome());
        assertEquals(90L, recorded.get(0).usage().cached());
        assertEquals(10L, recorded.get(0).usage().cacheMiss());
        assertEquals(UsageStats.CacheStatus.PAIRED, recorded.get(0).usage().cacheStatus());
        assertEquals(1, res.attempts().size());
      } finally {
        server.stop(0);
      }
    }
  }

  @Test
  void retryAndStreamFailureReportEveryAttemptViaCallbackWithoutDroppingEarlier429()
      throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var hits = new AtomicInteger();
    server.createContext(
        "/",
        e -> {
          int n = hits.incrementAndGet();
          if (n == 1) {
            e.getResponseHeaders().add("Retry-After", "0");
            byte[] b = "{\"error\":\"rate_limit\"}".getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(429, b.length);
            e.getResponseBody().write(b);
            e.close();
            return;
          }
          e.getResponseHeaders().add("Content-Type", "text/event-stream");
          e.sendResponseHeaders(200, 0);
          e.getResponseBody()
              .write(
                  (FIRST + "event: error\ndata: {\"error\":{\"type\":\"overloaded\"}}\n\n")
                      .getBytes(StandardCharsets.UTF_8));
          e.close();
        });
    server.start();
    try {
      var attempts = new java.util.ArrayList<ModelRequest.Attempt>();
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ModelRequest.exchange(
                  HttpClient.newHttpClient(),
                  uri(server),
                  "fixture-key",
                  new JsonObject(),
                  false,
                  () -> {},
                  "CHAT",
                  true,
                  p -> {},
                  attempts::add));
      assertEquals(2, attempts.size());
      assertEquals(429, attempts.get(0).status());
      assertEquals(ModelRequest.Outcome.HTTP_ERROR, attempts.get(0).outcome());
      assertEquals(200, attempts.get(1).status());
      assertEquals(ModelRequest.Outcome.STREAM_ERROR, attempts.get(1).outcome());
      assertNull(attempts.get(1).usage().input());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void b5FailedStreamsPreserveLastValidUsageOnLengthAndDisconnectAndReportEmptyWhenAbsent()
      throws Exception {
    // Case 1: length termination carrying usage -> throws OUTPUT_LIMIT, attempt keeps usage!
    // Case 2: usage frame received then connection drops before [DONE] -> attempt keeps usage!
    // Case 3: connection drops before any usage frame -> attempt gets Counts.EMPTY!
    for (int mode = 0; mode < 3; mode++) {
      final int testMode = mode;
      var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/",
          e -> {
            e.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            e.sendResponseHeaders(200, 0);
            try (var out = e.getResponseBody()) {
              if (testMode == 0) {
                out.write(
                    ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"截断\"},\"finish_reason\":\"length\"}],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":160,\"prompt_cache_hit_tokens\":80,\"prompt_cache_miss_tokens\":40}}\n\ndata: [DONE]\n\n")
                        .getBytes(StandardCharsets.UTF_8));
              } else if (testMode == 1) {
                out.write(
                    ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"半段\"}}]}\n\n"
                            + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":90,\"completion_tokens\":12,\"prompt_cache_hit_tokens\":60,\"prompt_cache_miss_tokens\":30}}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
              } else {
                out.write(FIRST.getBytes(StandardCharsets.UTF_8));
              }
            } finally {
              e.close();
            }
          });
      server.start();
      try {
        var recorded = new java.util.ArrayList<ModelRequest.Attempt>();
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ModelRequest.exchange(
                    HttpClient.newHttpClient(),
                    uri(server),
                    "fixture-key",
                    new JsonObject(),
                    false,
                    () -> {},
                    "CHAT",
                    true,
                    p -> {},
                    recorded::add,
                    true));
        assertEquals(1, recorded.size());
        assertEquals(ModelRequest.Outcome.STREAM_ERROR, recorded.get(0).outcome());
        if (testMode == 0) {
          assertEquals(120L, recorded.get(0).usage().input());
          assertEquals(80L, recorded.get(0).usage().cached());
          assertEquals(40L, recorded.get(0).usage().cacheMiss());
        } else if (testMode == 1) {
          assertEquals(90L, recorded.get(0).usage().input());
          assertEquals(60L, recorded.get(0).usage().cached());
          assertEquals(30L, recorded.get(0).usage().cacheMiss());
        } else {
          assertNull(recorded.get(0).usage().input());
        }
      } finally {
        server.stop(0);
      }
    }
  }

  @Test
  void b5ThrowingCallbackIsInvokedStrictlyOnceWithoutDoubleCountingInCatch() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        e -> {
          byte[] out =
              "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}"
                  .getBytes(StandardCharsets.UTF_8);
          e.getResponseHeaders().add("Content-Type", "application/json");
          e.sendResponseHeaders(200, out.length);
          e.getResponseBody().write(out);
          e.close();
        });
    server.start();
    try {
      var callbackCalls = new AtomicInteger();
      assertThrows(
          IllegalStateException.class,
          () ->
              ModelRequest.exchange(
                  HttpClient.newHttpClient(),
                  uri(server),
                  "fixture-key",
                  new JsonObject(),
                  false,
                  () -> {},
                  "CHAT",
                  false,
                  p -> {},
                  attempt -> {
                    callbackCalls.incrementAndGet();
                    throw new IllegalStateException("sink failed after side effect");
                  },
                  true));
      assertEquals(1, callbackCalls.get(), "onAttempt must be called strictly once even if it throws");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void p1Retry429Then503Then200WithinSingleBudgetAndRecordsEveryAttempt() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var hits = new AtomicInteger();
    server.createContext(
        "/",
        e -> {
          int n = hits.incrementAndGet();
          byte[] out =
              (n == 1
                      ? "{\"error\":\"rate limit\"}"
                      : n == 2
                          ? "{\"error\":\"upstream busy\"}"
                          : "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"done\"}}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}")
                  .getBytes(StandardCharsets.UTF_8);
          e.getResponseHeaders().add("Content-Type", "application/json");
          if (n == 1) e.getResponseHeaders().add("Retry-After", "2");
          e.sendResponseHeaders(n == 1 ? 429 : (n == 2 ? 503 : 200), out.length);
          e.getResponseBody().write(out);
          e.close();
        });
    server.start();
    try {
      var fakeNano = new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);
      var sleeps = new java.util.ArrayList<Long>();
      var recorded = new java.util.ArrayList<ModelRequest.Attempt>();
      var budget =
          new ModelRequest.RequestBudget(
              3,
              30_000L,
              fakeNano::get,
              () -> 1_700_000_000_000L,
              ms -> {
                sleeps.add(ms);
                fakeNano.addAndGet(ms * 1_000_000L);
              },
              () -> 0.5,
              () -> false);

      var res =
          ModelRequest.exchange(
              HttpClient.newHttpClient(),
              uri(server),
              "fixture-key",
              new JsonObject(),
              false,
              () -> {},
              "CHAT",
              false,
              p -> {},
              recorded::add,
              true,
              budget);
      assertEquals(200, res.response().statusCode());
      assertEquals(3, hits.get());
      assertEquals(List.of(2000L, 10_000L), sleeps);
      assertEquals(3, recorded.size());
      assertEquals("rate_limit", recorded.get(0).errorCode());
      assertEquals("server_error", recorded.get(1).errorCode());
      assertEquals("", recorded.get(2).errorCode());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void p1Quota429CancelledSleepAndLongRetryAfterStopWithinSingleBudget() throws Exception {
    // 1. Quota 429 -> 1 request, 0 sleeps
    var quotaServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var quotaHits = new AtomicInteger();
    quotaServer.createContext(
        "/",
        e -> {
          quotaHits.incrementAndGet();
          byte[] out = "{\"error\":\"insufficient_quota\"}".getBytes(StandardCharsets.UTF_8);
          e.sendResponseHeaders(429, out.length);
          e.getResponseBody().write(out);
          e.close();
        });
    quotaServer.start();
    try {
      var sleeps = new java.util.ArrayList<Long>();
      var budget =
          new ModelRequest.RequestBudget(
              3, 30_000L, System::nanoTime, System::currentTimeMillis, sleeps::add, () -> 0.5, () -> false);
      var res =
          ModelRequest.exchange(
              HttpClient.newHttpClient(),
              uri(quotaServer),
              "fixture-key",
              new JsonObject(),
              false,
              () -> {},
              "CHAT",
              false,
              p -> {},
              a -> {},
              true,
              budget);
      assertEquals(429, res.response().statusCode());
      assertEquals(1, quotaHits.get());
      assertTrue(sleeps.isEmpty());
    } finally {
      quotaServer.stop(0);
    }

    // 2. Long Retry-After (90s > 60s cap) -> stops immediately, surfaces hint, 0 sleeps
    var longRetryServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var longHits = new AtomicInteger();
    longRetryServer.createContext(
        "/",
        e -> {
          longHits.incrementAndGet();
          byte[] out = "{\"error\":\"rate limit\"}".getBytes(StandardCharsets.UTF_8);
          e.getResponseHeaders().add("Retry-After", "90");
          e.sendResponseHeaders(429, out.length);
          e.getResponseBody().write(out);
          e.close();
        });
    longRetryServer.start();
    try {
      var sleeps = new java.util.ArrayList<Long>();
      var previews = new java.util.ArrayList<String>();
      var budget =
          new ModelRequest.RequestBudget(
              3, 120_000L, System::nanoTime, System::currentTimeMillis, sleeps::add, () -> 0.5, () -> false);
      var res =
          ModelRequest.exchange(
              HttpClient.newHttpClient(),
              uri(longRetryServer),
              "fixture-key",
              new JsonObject(),
              false,
              () -> {},
              "CHAT",
              false,
              p -> previews.add(p.stage()),
              a -> {},
              true,
              budget);
      assertEquals(429, res.response().statusCode());
      assertEquals(1, longHits.get());
      assertTrue(sleeps.isEmpty());
      assertTrue(previews.stream().anyMatch(t -> t.contains("90 秒")));
    } finally {
      longRetryServer.stop(0);
    }

    // 3. 503 followed by user cancel during sleep -> 0 extra requests
    var cancelServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var cancelHits = new AtomicInteger();
    cancelServer.createContext(
        "/",
        e -> {
          cancelHits.incrementAndGet();
          byte[] out = "{\"error\":\"unavailable\"}".getBytes(StandardCharsets.UTF_8);
          e.sendResponseHeaders(503, out.length);
          e.getResponseBody().write(out);
          e.close();
        });
    cancelServer.start();
    try {
      var cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
      var budget =
          new ModelRequest.RequestBudget(
              3,
              60_000L,
              System::nanoTime,
              System::currentTimeMillis,
              ms -> cancelled.set(true),
              () -> 0.5,
              cancelled::get);
      assertThrows(
          InterruptedException.class,
          () ->
              ModelRequest.exchange(
                  HttpClient.newHttpClient(),
                  uri(cancelServer),
                  "fixture-key",
                  new JsonObject(),
                  false,
                  () -> {},
                  "CHAT",
                  false,
                  p -> {},
                  a -> {},
                  true,
                  budget));
      assertEquals(1, cancelHits.get());
    } finally {
      cancelServer.stop(0);
    }
  }

  @Test
  void p1MidStreamDisconnectInsideToolArgumentsNeverRetries() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var hits = new AtomicInteger();
    server.createContext(
        "/",
        e -> {
          hits.incrementAndGet();
          String truncatedSse =
              "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_half\",\"type\":\"function\",\"function\":{\"name\":\"deposit\",\"arguments\":\"{\\\"place\\\":\\\"box\\\"\"}}]}}]}\n\n";
          e.getResponseHeaders().add("Content-Type", "text/event-stream");
          e.sendResponseHeaders(200, 0);
          e.getResponseBody().write(truncatedSse.getBytes(StandardCharsets.UTF_8));
          e.getResponseBody().flush();
          e.close();
        });
    server.start();
    try {
      var recorded = new java.util.ArrayList<ModelRequest.Attempt>();
      JsonObject body = JsonParser.parseString("{\"model\":\"deepseek-flash\",\"messages\":[]}").getAsJsonObject();
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ModelRequest.exchange(
                  HttpClient.newHttpClient(),
                  uri(server),
                  "fixture-key",
                  body,
                  false,
                  () -> {},
                  "CHAT",
                  true,
                  p -> {},
                  recorded::add,
                  true));
      assertEquals(1, hits.get(), "Interrupted stream inside tool arguments must NEVER retry");
      assertEquals(1, recorded.size());
      assertEquals(ModelRequest.Outcome.STREAM_ERROR, recorded.get(0).outcome());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void p1RateLimitAndImageFallbackShareSingleThreeAttemptBudget() throws Exception {
    // Case A: 429 -> 400 image unsupported -> 200 text-only within 3 attempts!
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var hits = new AtomicInteger();
    server.createContext(
        "/",
        e -> {
          int n = hits.incrementAndGet();
          byte[] out =
              (n == 1
                      ? "{\"error\":\"rate limit\"}"
                      : n == 2
                          ? "{\"error\":\"This model does not support image input\"}"
                          : "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"text_ok\"}}]}")
                  .getBytes(StandardCharsets.UTF_8);
          e.getResponseHeaders().add("Content-Type", "application/json");
          if (n == 1) e.getResponseHeaders().add("Retry-After", "1");
          e.sendResponseHeaders(n == 1 ? 429 : (n == 2 ? 400 : 200), out.length);
          e.getResponseBody().write(out);
          e.close();
        });
    server.start();
    try {
      var sleeps = new java.util.ArrayList<Long>();
      var rejectedCalls = new AtomicInteger();
      var budget =
          new ModelRequest.RequestBudget(
              3, 60_000L, System::nanoTime, System::currentTimeMillis, sleeps::add, () -> 0.5, () -> false);
      JsonObject imgBody =
          JsonParser.parseString(
                  "{\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,AAA\"}}]}]}")
              .getAsJsonObject();

      var res =
          ModelRequest.exchange(
              HttpClient.newHttpClient(),
              uri(server),
              "fixture-key",
              imgBody,
              true,
              rejectedCalls::incrementAndGet,
              "CHAT",
              false,
              p -> {},
              a -> {},
              true,
              budget);
      assertEquals(200, res.response().statusCode());
      assertFalse(res.usedImage());
      assertEquals(3, hits.get());
      assertEquals(1, rejectedCalls.get());
      assertEquals(List.of(1000L), sleeps);
    } finally {
      server.stop(0);
    }

    // Case B: 429 -> 429 -> 400 image unsupported consumes all 3 attempts -> NO 4th request!
    var exhausted = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var exHits = new AtomicInteger();
    exhausted.createContext(
        "/",
        e -> {
          int n = exHits.incrementAndGet();
          byte[] out =
              (n <= 2
                      ? "{\"error\":\"rate limit\"}"
                      : "{\"error\":\"This model does not support image input\"}")
                  .getBytes(StandardCharsets.UTF_8);
          e.getResponseHeaders().add("Content-Type", "application/json");
          e.getResponseHeaders().add("Retry-After", "1");
          e.sendResponseHeaders(n <= 2 ? 429 : 400, out.length);
          e.getResponseBody().write(out);
          e.close();
        });
    exhausted.start();
    try {
      var rejectedCalls = new AtomicInteger();
      var budget =
          new ModelRequest.RequestBudget(
              3, 60_000L, System::nanoTime, System::currentTimeMillis, ms -> {}, () -> 0.5, () -> false);
      JsonObject imgBody =
          JsonParser.parseString(
                  "{\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,AAA\"}}]}]}")
              .getAsJsonObject();
      var res =
          ModelRequest.exchange(
              HttpClient.newHttpClient(),
              uri(exhausted),
              "fixture-key",
              imgBody,
              true,
              rejectedCalls::incrementAndGet,
              "CHAT",
              false,
              p -> {},
              a -> {},
              true,
              budget);
      assertEquals(400, res.response().statusCode());
      assertEquals(3, exHits.get());
      assertEquals(1, rejectedCalls.get());
      assertEquals(3, res.attempts().size());
    } finally {
      exhausted.stop(0);
    }
  }

  @Test
  void p1MonotonicDeadlineEnforcedOnExactExpiryOversleepAndShortRemainder() throws Exception {
    // Case 1: Retry-After equals remaining budget (10s) -> sleep would leave 0ms, so 0 sleeps & 0 extra HTTP!
    var exactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var exactHits = new AtomicInteger();
    exactServer.createContext(
        "/",
        e -> {
          exactHits.incrementAndGet();
          byte[] out = "{\"error\":\"rate limit\"}".getBytes(StandardCharsets.UTF_8);
          e.getResponseHeaders().add("Retry-After", "10");
          e.sendResponseHeaders(429, out.length);
          e.getResponseBody().write(out);
          e.close();
        });
    exactServer.start();
    try {
      var fakeNano = new AtomicLong(1_000_000_000L);
      var sleeps = new java.util.ArrayList<Long>();
      var budget =
          new ModelRequest.RequestBudget(
              3, 10_000L, fakeNano::get, () -> 1_700_000_000_000L, sleeps::add, () -> 0.5, () -> false);
      var res =
          ModelRequest.exchange(
              HttpClient.newHttpClient(),
              uri(exactServer),
              "fixture-key",
              new JsonObject(),
              false,
              () -> {},
              "CHAT",
              false,
              p -> {},
              a -> {},
              true,
              budget);
      assertEquals(429, res.response().statusCode());
      assertEquals(1, exactHits.get());
      assertTrue(sleeps.isEmpty());
    } finally {
      exactServer.stop(0);
    }

    // Case 2: Sleeper oversleeps past total deadline -> loop aborts BEFORE sending second HTTP!
    var oversleepServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var oversleepHits = new AtomicInteger();
    oversleepServer.createContext(
        "/",
        e -> {
          oversleepHits.incrementAndGet();
          byte[] out = "{\"error\":\"busy\"}".getBytes(StandardCharsets.UTF_8);
          e.sendResponseHeaders(503, out.length);
          e.getResponseBody().write(out);
          e.close();
        });
    oversleepServer.start();
    try {
      var fakeNano = new AtomicLong(1_000_000_000L);
      var sleeps = new java.util.ArrayList<Long>();
      var budget =
          new ModelRequest.RequestBudget(
              3,
              10_000L,
              fakeNano::get,
              () -> 1_700_000_000_000L,
              ms -> {
                sleeps.add(ms);
                // Oversleep past 10s deadline (12s elapsed!)
                fakeNano.addAndGet(12_000_000_000L);
              },
              () -> 0.5,
              () -> false);
      var res =
          ModelRequest.exchange(
              HttpClient.newHttpClient(),
              uri(oversleepServer),
              "fixture-key",
              new JsonObject(),
              false,
              () -> {},
              "CHAT",
              false,
              p -> {},
              a -> {},
              true,
              budget);
      assertEquals(503, res.response().statusCode());
      assertEquals(1, oversleepHits.get(), "Must never issue another HTTP request after oversleeping past deadline");
      assertEquals(1, sleeps.size());
    } finally {
      oversleepServer.stop(0);
    }

    // Case 3: Image rejection leaves only 100ms remaining -> 2nd send MUST enforce ~100ms timeout (NOT widened to 1000ms)!
    var shortServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var shortHits = new AtomicInteger();
    shortServer.createContext(
        "/",
        e -> {
          int n = shortHits.incrementAndGet();
          if (n == 1) {
            byte[] out = "{\"error\":\"model does not support image input\"}".getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(400, out.length);
            e.getResponseBody().write(out);
            e.close();
          } else {
            try {
              Thread.sleep(600);
            } catch (InterruptedException ignored) {
            }
            byte[] out = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"late\"}}]}".getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(200, out.length);
            e.getResponseBody().write(out);
            e.close();
          }
        });
    shortServer.start();
    try {
      var fakeNano = new AtomicLong(1_000_000_000L);
      var sendCount = new AtomicInteger();
      // 1st nanoClock read starts clock, subsequent reads after 1st response simulate 900ms elapsed of 1000ms budget -> 100ms left!
      LongSupplier advancingClock =
          () -> {
            if (shortHits.get() >= 1 && sendCount.get() == 0) {
              sendCount.incrementAndGet();
              fakeNano.addAndGet(900_000_000L);
            }
            return fakeNano.get();
          };
      var budget =
          new ModelRequest.RequestBudget(
              3, 1_000L, advancingClock, () -> 1_700_000_000_000L, ms -> {}, () -> 0.5, () -> false);
      JsonObject imgBody =
          JsonParser.parseString(
                  "{\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,AAA\"}}]}]}")
              .getAsJsonObject();
      assertThrows(
          java.net.http.HttpTimeoutException.class,
          () ->
              ModelRequest.exchange(
                  HttpClient.newHttpClient(),
                  uri(shortServer),
                  "fixture-key",
                  imgBody,
                  true,
                  () -> {},
                  "CHAT",
                  false,
                  p -> {},
                  a -> {},
                  true,
                  budget));
      assertEquals(2, shortHits.get());
    } finally {
      shortServer.stop(0);
    }
  }

  @Test
  void beforeSendDeadlineExhaustedPreventsHttpRequest() throws Exception {
    for (long subMsLeft : new long[] {0L, -500_000L, 400_000L}) {
      var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      var hits = new AtomicInteger();
      server.createContext(
          "/",
          e -> {
            hits.incrementAndGet();
            byte[] out = "{}".getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(200, out.length);
            e.getResponseBody().write(out);
            e.close();
          });
      server.start();
      try {
        // Call 1 (budget start): t = 1_000_000_000L (deadline = +1000ms = 2_000_000_000L)
        // Call 2 (loop pre-check): t = 1_100_000_000L (passes loop pre-check with 900ms remaining)
        // Call 3 (send pre-send check): advances past or to sub-millisecond remainder -> MUST abort before client.send!
        var clockStep = new AtomicInteger();
        LongSupplier edgeClock =
            () -> {
              int step = clockStep.getAndIncrement();
              if (step == 0) return 1_000_000_000L;
              if (step == 1) return 1_100_000_000L;
              return 2_000_000_000L - subMsLeft;
            };
        var budget =
            new ModelRequest.RequestBudget(
                2, 1_000L, edgeClock, () -> 1_700_000_000_000L, ms -> {}, () -> 0.5, () -> false);
        assertThrows(
            java.net.http.HttpTimeoutException.class,
            () ->
                ModelRequest.exchange(
                    HttpClient.newHttpClient(),
                    uri(server),
                    "fixture-key",
                    new JsonObject(),
                    false,
                    () -> {},
                    "CHAT",
                    true,
                    p -> {},
                    a -> {},
                    true,
                    budget));
        assertEquals(
            0,
            hits.get(),
            "Must never dispatch HTTP POST when monotonic clock exhausted budget before client.send (subMsLeft="
                + subMsLeft
                + ")");
      } finally {
        server.stop(0);
      }
    }
  }
}
