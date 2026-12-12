package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;

/**
 * Unified logical-request budget across retries (429 / bounded 5xx) and at most one image-to-text
 * fallback, with monotonic deadline, injectable clock/sleeper/jitter, and sanitized errors.
 */
public final class ModelRequest {
  @FunctionalInterface
  public interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  public record RequestBudget(
      int maxAttempts,
      long totalDeadlineMs,
      LongSupplier nanoClock,
      LongSupplier wallClock,
      Sleeper sleeper,
      DoubleSupplier jitterSource,
      BooleanSupplier cancelled) {
    public static RequestBudget defaults() {
      return new RequestBudget(
          3,
          120_000L,
          System::nanoTime,
          System::currentTimeMillis,
          Thread::sleep,
          () -> ThreadLocalRandom.current().nextDouble(),
          () -> Thread.currentThread().isInterrupted());
    }
  }
  public enum Outcome {
    HTTP_OK,
    HTTP_ERROR,
    STREAM_ERROR,
    INTERRUPTED,
    TIMEOUT,
    TRANSPORT_ERROR
  }

  public record Attempt(
      int status, long latency, UsageStats.Counts usage, Outcome outcome, String errorCode) {
    public Attempt(int status, long latency, UsageStats.Counts usage) {
      this(
          status,
          latency,
          usage == null ? UsageStats.Counts.EMPTY : usage,
          status >= 200 && status < 300 ? Outcome.HTTP_OK : Outcome.HTTP_ERROR,
          "");
    }
  }

  public record Result(HttpResponse<String> response, boolean usedImage, List<Attempt> attempts) {}

  public static Result exchange(
      HttpClient client, URI uri, String key, JsonObject body, boolean image, Runnable rejected)
      throws Exception {
    return exchange(client, uri, key, body, image, rejected, "CHAT");
  }

  public static Result exchange(
      HttpClient client,
      URI uri,
      String key,
      JsonObject body,
      boolean image,
      Runnable rejected,
      String protocol)
      throws Exception {
    return exchange(client, uri, key, body, image, rejected, protocol, false, p -> {});
  }

  public static Result exchange(
      HttpClient client,
      URI uri,
      String key,
      JsonObject body,
      boolean image,
      Runnable rejected,
      String protocol,
      boolean streaming,
      Consumer<ProviderStream.Preview> preview)
      throws Exception {
    return exchange(
        client, uri, key, body, image, rejected, protocol, streaming, preview, a -> {}, false);
  }

  public static Result exchange(
      HttpClient client,
      URI uri,
      String key,
      JsonObject body,
      boolean image,
      Runnable rejected,
      String protocol,
      boolean streaming,
      Consumer<ProviderStream.Preview> preview,
      Consumer<Attempt> onAttempt)
      throws Exception {
    return exchange(
        client, uri, key, body, image, rejected, protocol, streaming, preview, onAttempt, false);
  }

  public static Result exchange(
      HttpClient client,
      URI uri,
      String key,
      JsonObject body,
      boolean image,
      Runnable rejected,
      String protocol,
      boolean streaming,
      Consumer<ProviderStream.Preview> preview,
      Consumer<Attempt> onAttempt,
      boolean strictFinishReason)
      throws Exception {
    return exchange(
        client,
        uri,
        key,
        body,
        image,
        rejected,
        protocol,
        streaming,
        preview,
        onAttempt,
        strictFinishReason,
        RequestBudget.defaults());
  }

  public static Result exchange(
      HttpClient client,
      URI uri,
      String key,
      JsonObject body,
      boolean image,
      Runnable rejected,
      String protocol,
      boolean streaming,
      Consumer<ProviderStream.Preview> preview,
      Consumer<Attempt> onAttempt,
      boolean strictFinishReason,
      RequestBudget budget)
      throws Exception {
    return exchange(client, uri, key, body, image, rejected, protocol, streaming, preview,
        onAttempt, strictFinishReason, budget, 0);
  }

  public static Result exchange(
      HttpClient client,
      URI uri,
      String key,
      JsonObject body,
      boolean image,
      Runnable rejected,
      String protocol,
      boolean streaming,
      Consumer<ProviderStream.Preview> preview,
      Consumer<Attempt> onAttempt,
      boolean strictFinishReason,
      RequestBudget budget,
      int outputRetryTokens)
      throws Exception {
    ApiWire.validate(uri);
    RequestBudget b = budget == null ? RequestBudget.defaults() : budget;
    int maxAttempts = Math.max(1, b.maxAttempts());
    long totalDeadlineMs = Math.max(1000L, b.totalDeadlineMs());
    long startNanos = b.nanoClock().getAsLong();
    long deadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(totalDeadlineMs);

    var attempts = new ArrayList<Attempt>();
    Consumer<Attempt> sink = onAttempt == null ? a -> {} : onAttempt;
    Consumer<ProviderStream.Preview> previewSink = preview == null ? p -> {} : preview;
    JsonObject currentBody = body;
    boolean currentImage = image;
    boolean imageFallbackUsed = false;
    int backoffAttempt = 0;
    HttpResponse<String> lastResponse = null;

    while (true) {
      long remainingNanos = deadlineNanos - b.nanoClock().getAsLong();
      if (b.cancelled().getAsBoolean()) throw new InterruptedException();
      if (remainingNanos <= 0) {
        if (lastResponse != null) {
          return new Result(lastResponse, currentImage, List.copyOf(attempts));
        }
        throw new java.net.http.HttpTimeoutException("模型请求总预算耗尽");
      }
      HttpResponse<String> r;
      try {
        r = send(
              client,
              uri,
              key,
              currentBody,
              protocol,
              attempts,
              sink,
              streaming,
              previewSink,
              strictFinishReason,
              deadlineNanos,
              b.nanoClock());
        if (outputRetryTokens > 0 && r.statusCode() >= 200 && r.statusCode() < 300 && !streaming) {
          try {
            ApiWire.parseChat(com.google.gson.JsonParser.parseString(r.body()).getAsJsonObject(),
                strictFinishReason);
          } catch (ApiWire.OutputLimitException limit) {
            throw limit;
          } catch (RuntimeException invalidResponse) {
            // The caller handles other protocol failures. They do not trigger a resend.
          }
        }
      } catch (ApiWire.OutputLimitException limit) {
        if (outputRetryTokens <= 0 || attempts.size() >= maxAttempts
            || b.nanoClock().getAsLong() >= deadlineNanos || b.cancelled().getAsBoolean()) throw limit;
        currentBody = currentBody.deepCopy();
        currentBody.addProperty("max_tokens", outputRetryTokens);
        outputRetryTokens = 0;
        lastResponse = null;
        previewSink.accept(new ProviderStream.Preview("", "输出截断，在本轮剩余请求预算内重试一次"));
        continue;
      }
      lastResponse = r;
      int code = r.statusCode();
      String rBody = r.body();
      if (code >= 200 && code < 300) {
        return new Result(r, currentImage, List.copyOf(attempts));
      }

      long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - b.nanoClock().getAsLong());

      if (currentImage && !imageFallbackUsed && VisionPolicy.unsupported(code, rBody)) {
        if (rejected != null) rejected.run();
        if (b.cancelled().getAsBoolean()) throw new InterruptedException();
        if (attempts.size() < maxAttempts && remainingMs > 0) {
          imageFallbackUsed = true;
          currentImage = false;
          currentBody = ProviderWire.textOnly(currentBody);
          continue;
        }
        return new Result(r, currentImage, List.copyOf(attempts));
      }

      boolean retryable429 = code == 429 && !RateLimitPolicy.quota(rBody);
      boolean retryable5xx = RateLimitPolicy.isRetryableServerStatus(code);
      if ((retryable429 || retryable5xx) && attempts.size() < maxAttempts && remainingMs > 0) {
        if (b.cancelled().getAsBoolean()) throw new InterruptedException();
        String retryAfter = r.headers().firstValue("Retry-After").orElse("");
        long nowWall = b.wallClock().getAsLong();
        long delay =
            RateLimitPolicy.delayMillisWithJitter(
                retryAfter,
                backoffAttempt++,
                nowWall,
                b.jitterSource().getAsDouble(),
                remainingMs);
        if (delay < 0) {
          long earliest = RateLimitPolicy.earliestServerRetryMillis(retryAfter, nowWall);
          previewSink.accept(
              new ProviderStream.Preview(
                  "",
                  earliest > 0
                      ? "限流/退避等待超过当前总预算，最早可于 " + ((earliest + 999) / 1000) + " 秒后重试；动作不重放"
                      : "服务繁忙(" + RateLimitPolicy.publicErrorCategory(code, rBody) + ")且超过预算；动作不重放"));
          return new Result(r, currentImage, List.copyOf(attempts));
        }
        previewSink.accept(
            new ProviderStream.Preview(
                "",
                "服务限流/瞬时异常(HTTP "
                    + code
                    + ")，退避 "
                    + ((delay + 500) / 1000)
                    + " 秒后重试；游戏动作不重放"));
        RuntimeStats.add("rate_limit_retries");
        b.sleeper().sleep(delay);
        if (b.cancelled().getAsBoolean()) throw new InterruptedException();
        continue;
      }

      return new Result(r, currentImage, List.copyOf(attempts));
    }
  }

  private static final ExecutorService READERS =
      Executors.newFixedThreadPool(
          2,
          r -> {
            var t = new Thread(r, "companion-api-stream-reader");
            t.setDaemon(true);
            return t;
          });

  private static HttpResponse<String> send(
      HttpClient client,
      URI uri,
      String key,
      JsonObject body,
      String protocol,
      List<Attempt> attempts,
      Consumer<Attempt> onAttempt,
      boolean streaming,
      Consumer<ProviderStream.Preview> preview,
      boolean strictFinishReason,
      long deadlineNanos,
      LongSupplier nanoClock)
      throws Exception {
    if (streaming) {
      uri = ProviderStream.endpoint(protocol, uri);
      body = ProviderStream.request(protocol, body);
    }
    String serializedBody = body.toString();
    var builder =
        HttpRequest.newBuilder(uri)
            .header("Content-Type", "application/json");
    ProviderWire.headers(protocol, key).forEach(builder::header);
    if (streaming) builder.header("Accept", "text/event-stream");
    var bodyPublisher = HttpRequest.BodyPublishers.ofString(serializedBody);
    long start = nanoClock.getAsLong();
    long remainingBeforeSendNanos = deadlineNanos - start;
    long remainingMs = TimeUnit.NANOSECONDS.toMillis(remainingBeforeSendNanos);
    if (remainingBeforeSendNanos <= 0 || remainingMs <= 0) {
      throw new java.net.http.HttpTimeoutException("模型请求总预算耗尽");
    }
    long boundedTimeoutMs = Math.min(100_000L, remainingMs);
    HttpRequest req = builder.timeout(Duration.ofMillis(boundedTimeoutMs)).POST(bodyPublisher).build();
    int statusCode = 0;
    boolean recorded = false;
    var activeStream = new AtomicReference<ProviderStream>();
    try {
      var raw = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
      statusCode = raw.statusCode();
      String payload;
      var reader =
          READERS.submit(
              () ->
                  readPayload(
                      raw, protocol, streaming, preview, strictFinishReason, activeStream));
      try {
        long remainingForReadNanos =
            Math.min(TimeUnit.SECONDS.toNanos(100), deadlineNanos - nanoClock.getAsLong());
        if (remainingForReadNanos <= 0) throw new TimeoutException();
        payload = reader.get(remainingForReadNanos, TimeUnit.NANOSECONDS);
      } catch (ExecutionException e) {
        if (e.getCause() instanceof Exception cause) throw cause;
        throw new IOException("API流读取失败", e.getCause());
      } catch (TimeoutException e) {
        throw new java.net.http.HttpTimeoutException("API流超时");
      } finally {
        reader.cancel(true);
        raw.body().close();
      }
      var response = new TextResponse(raw, payload);
      JsonObject json = new JsonObject();
      try {
        json = com.google.gson.JsonParser.parseString(payload).getAsJsonObject();
      } catch (Exception ignored) {
      }
      Outcome outcome =
          response.statusCode() >= 200 && response.statusCode() < 300
              ? Outcome.HTTP_OK
              : Outcome.HTTP_ERROR;
      long latencyMs = Math.max(0L, (nanoClock.getAsLong() - start) / 1_000_000L);
      Attempt attempt =
          new Attempt(
              response.statusCode(),
              latencyMs,
              UsageStats.parse(protocol, json),
              outcome,
              outcome == Outcome.HTTP_OK
                  ? ""
                  : RateLimitPolicy.publicErrorCategory(response.statusCode(), payload));
      attempts.add(attempt);
      recorded = true;
      onAttempt.accept(attempt);
      return response;
    } catch (Exception e) {
      if (!recorded) {
        recorded = true;
        ProviderStream s = activeStream.get();
        UsageStats.Counts failedUsage =
            s != null && s.hasUsage()
                ? UsageStats.parse(protocol, s.usageEnvelope())
                : UsageStats.Counts.EMPTY;
        Outcome outcome = classifyFailure(e);
        Attempt failed =
            new Attempt(
                statusCode,
                Math.max(0L, (nanoClock.getAsLong() - start) / 1_000_000L),
                failedUsage,
                outcome,
                e.getClass().getSimpleName());
        attempts.add(failed);
        onAttempt.accept(failed);
      }
      throw e;
    }
  }

  private static Outcome classifyFailure(Exception e) {
    if (e instanceof InterruptedException || e instanceof InterruptedIOException) {
      return Outcome.INTERRUPTED;
    }
    if (e instanceof HttpTimeoutException || e instanceof TimeoutException) {
      return Outcome.TIMEOUT;
    }
    if (e instanceof IllegalArgumentException) {
      return Outcome.STREAM_ERROR;
    }
    return Outcome.TRANSPORT_ERROR;
  }

  private static String readPayload(
      HttpResponse<InputStream> raw,
      String protocol,
      boolean streaming,
      Consumer<ProviderStream.Preview> preview,
      boolean strictFinishReason,
      AtomicReference<ProviderStream> activeStream)
      throws Exception {
    if (streaming
        && raw.statusCode() == 200
        && raw.headers()
            .firstValue("content-type")
            .orElse("")
            .toLowerCase(Locale.ROOT)
            .contains("text/event-stream")) {
      var assembler = new ProviderStream(protocol, preview, strictFinishReason);
      activeStream.set(assembler);
      SseReader.read(raw.body(), assembler::accept);
      return assembler.finish().toString();
    }
    byte[] bytes = raw.body().readNBytes(4_000_001);
    if (bytes.length > 4_000_000) throw new IOException("API回复超过预算");
    if (streaming && raw.statusCode() == 200)
      preview.accept(new ProviderStream.Preview("", "接口返回整段回复 · 未使用流式"));
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private record TextResponse(HttpResponse<InputStream> source, String body)
      implements HttpResponse<String> {
    public int statusCode() {
      return source.statusCode();
    }

    public HttpRequest request() {
      return source.request();
    }

    public Optional<HttpResponse<String>> previousResponse() {
      return Optional.empty();
    }

    public HttpHeaders headers() {
      return source.headers();
    }

    public Optional<javax.net.ssl.SSLSession> sslSession() {
      return source.sslSession();
    }

    public URI uri() {
      return source.uri();
    }

    public HttpClient.Version version() {
      return source.version();
    }
  }
}
