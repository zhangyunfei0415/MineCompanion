package dev.mibao.companion;

import com.google.gson.*;
import java.math.BigDecimal;
import java.util.*;

/**
 * Provider-reported counts; absent fields remain unknown, cache/reasoning subsets are not billed
 * twice, and DeepSeek paired hit/miss samples compute weighted cache hit rates.
 */
public final class UsageStats {
  public enum CacheStatus {
    UNKNOWN,
    PAIRED,
    PARTIAL,
    INVALID,
    CONFLICT
  }

  public record Counts(
      Long input,
      Long output,
      Long cached,
      Long cacheWrite,
      Long reasoning,
      Long cacheMiss,
      CacheStatus cacheStatus,
      boolean cacheConflict) {
    public Counts(Long input, Long output, Long cached, Long cacheWrite, Long reasoning) {
      this(input, output, cached, cacheWrite, reasoning, null, CacheStatus.UNKNOWN, false);
    }

    public static final Counts EMPTY = new Counts(null, null, null, null, null);
  }

  public static class Total {
    public String protocol = "", model = "", host = "";
    public long requests,
        failed,
        usageReported,
        input,
        output,
        cached,
        cacheWrite,
        reasoning,
        latencyMs;
    public long inputReported, outputReported, cachedReported, reasoningReported;
    public long cacheMiss, cacheMissReported;
    public long pairedCacheHit, pairedCacheMiss, pairedCacheSamples;
    public long cacheConflictSamples, cacheInvalidSamples;
    public long logicalCalls, httpSucceeded, interrupted, protocolCompleted, actionsCompleted;

    public OptionalDouble weightedCacheHitRate() {
      if (pairedCacheSamples <= 0) return OptionalDouble.empty();
      long denom = pairedCacheHit + pairedCacheMiss;
      if (denom <= 0) return OptionalDouble.empty();
      return OptionalDouble.of((double) pairedCacheHit / (double) denom);
    }

    public double cacheCoverage() {
      return requests <= 0 ? 0.0 : (double) pairedCacheSamples / (double) requests;
    }

    public String cacheCoverageLabel() {
      return pairedCacheSamples + "/" + requests;
    }
  }

  private enum FieldState {
    MISSING,
    VALID,
    INVALID
  }

  private record IntField(FieldState state, Long value) {}

  private static IntField parseIntField(JsonObject o, String key) {
    if (o == null || !o.has(key) || o.get(key).isJsonNull()) {
      return new IntField(FieldState.MISSING, null);
    }
    JsonElement el = o.get(key);
    if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
      return new IntField(FieldState.INVALID, null);
    }
    try {
      BigDecimal bd = el.getAsBigDecimal();
      if (bd.stripTrailingZeros().scale() > 0) return new IntField(FieldState.INVALID, null);
      if (bd.signum() < 0 || bd.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) {
        return new IntField(FieldState.INVALID, null);
      }
      return new IntField(FieldState.VALID, bd.longValueExact());
    } catch (Exception e) {
      return new IntField(FieldState.INVALID, null);
    }
  }

  private static Long number(JsonObject o, String key) {
    return parseIntField(o, key).value();
  }

  private static JsonObject object(JsonObject o, String key) {
    return o != null && o.has(key) && o.get(key).isJsonObject() ? o.getAsJsonObject(key) : null;
  }

  private static Long sum(Long a, Long b) {
    return a == null && b == null
        ? null
        : Optional.ofNullable(a).orElse(0L) + Optional.ofNullable(b).orElse(0L);
  }

  public static Counts parse(String protocol, JsonObject response) {
    var u = object(response, "GEMINI".equals(protocol) ? "usageMetadata" : "usage");
    if ("CHAT".equals(protocol)) {
      IntField prompt = parseIntField(u, "prompt_tokens");
      IntField completion = parseIntField(u, "completion_tokens");
      IntField reasoning = parseIntField(object(u, "completion_tokens_details"), "reasoning_tokens");
      IntField explicitHit = parseIntField(u, "prompt_cache_hit_tokens");
      IntField explicitMiss = parseIntField(u, "prompt_cache_miss_tokens");
      IntField nestedCached = parseIntField(object(u, "prompt_tokens_details"), "cached_tokens");

      Long cached;
      Long miss = explicitMiss.state() == FieldState.VALID ? explicitMiss.value() : null;
      CacheStatus status;
      boolean conflict = false;

      if (explicitHit.state() == FieldState.INVALID
          || explicitMiss.state() == FieldState.INVALID
          || (explicitHit.state() == FieldState.MISSING
              && nestedCached.state() == FieldState.INVALID)) {
        cached = explicitHit.state() == FieldState.VALID ? explicitHit.value() : null;
        status = CacheStatus.INVALID;
      } else if (explicitHit.state() == FieldState.VALID) {
        cached = explicitHit.value();
        if (nestedCached.state() == FieldState.INVALID
            || (nestedCached.state() == FieldState.VALID
                && !nestedCached.value().equals(cached))) {
          conflict = true;
        }
        if (prompt.state() == FieldState.VALID && cached > prompt.value()) {
          conflict = true;
        }
        if (prompt.state() == FieldState.VALID && miss != null && miss > prompt.value()) {
          conflict = true;
        }
        if (miss != null && prompt.state() == FieldState.VALID && (cached + miss) != prompt.value()) {
          conflict = true;
        }
        status = conflict ? CacheStatus.CONFLICT : (miss != null ? CacheStatus.PAIRED : CacheStatus.PARTIAL);
      } else {
        cached = nestedCached.state() == FieldState.VALID ? nestedCached.value() : null;
        if (prompt.state() == FieldState.VALID && cached != null && cached > prompt.value()) {
          conflict = true;
        }
        if (prompt.state() == FieldState.VALID && miss != null && miss > prompt.value()) {
          conflict = true;
        }
        if (cached != null
            && miss != null
            && prompt.state() == FieldState.VALID
            && (cached + miss) != prompt.value()) {
          conflict = true;
        }
        if (conflict) {
          status = CacheStatus.CONFLICT;
        } else if (cached != null && miss != null) {
          status = CacheStatus.PAIRED;
        } else if (cached != null || miss != null) {
          status = CacheStatus.PARTIAL;
        } else {
          status = CacheStatus.UNKNOWN;
        }
      }
      return new Counts(
          prompt.value(),
          completion.value(),
          cached,
          null,
          reasoning.value(),
          miss,
          status,
          conflict);
    }
    if ("RESPONSES".equals(protocol))
      return new Counts(
          number(u, "input_tokens"),
          number(u, "output_tokens"),
          number(object(u, "input_tokens_details"), "cached_tokens"),
          null,
          number(object(u, "output_tokens_details"), "reasoning_tokens"));
    if ("ANTHROPIC".equals(protocol)) {
      Long write = number(u, "cache_creation_input_tokens"),
          read = number(u, "cache_read_input_tokens");
      return new Counts(
          sum(number(u, "input_tokens"), sum(write, read)),
          number(u, "output_tokens"),
          read,
          write,
          null);
    }
    Long thought = number(u, "thoughtsTokenCount");
    return new Counts(
        number(u, "promptTokenCount"),
        sum(number(u, "candidatesTokenCount"), thought),
        number(u, "cachedContentTokenCount"),
        null,
        thought);
  }

  private static Total bucket(
      Map<String, Total> totals, String protocol, String model, String host) {
    String cleanModel = Rules.clean(model, 120);
    String cleanHost = host == null ? "" : host;
    String key = protocol + "|" + cleanHost + "|" + cleanModel;
    if (!totals.containsKey(key) && totals.size() >= 64)
      totals.remove(totals.keySet().iterator().next());
    var t = totals.computeIfAbsent(key, k -> new Total());
    t.protocol = protocol;
    t.host = cleanHost;
    t.model = cleanModel;
    return t;
  }

  public static void recordLogicalCall(
      Map<String, Total> totals, String protocol, String model, String host) {
    bucket(totals, protocol, model, host).logicalCalls++;
  }

  public static void recordProtocolCompleted(
      Map<String, Total> totals, String protocol, String model, String host) {
    bucket(totals, protocol, model, host).protocolCompleted++;
  }

  public static void recordActionCompleted(
      Map<String, Total> totals, String protocol, String model, String host) {
    bucket(totals, protocol, model, host).actionsCompleted++;
  }

  public static void add(
      Map<String, Total> totals,
      String protocol,
      String model,
      String host,
      int status,
      long latency,
      Counts c) {
    add(totals, protocol, model, host, status, latency, c, null);
  }

  public static void add(
      Map<String, Total> totals,
      String protocol,
      String model,
      String host,
      int status,
      long latency,
      Counts c,
      ModelRequest.Outcome outcome) {
    var t = bucket(totals, protocol, model, host);
    Counts counts = c == null ? Counts.EMPTY : c;
    t.requests++;
    if (status >= 200 && status < 300) {
      t.httpSucceeded++;
    } else {
      t.failed++;
    }
    if (outcome == ModelRequest.Outcome.INTERRUPTED
        || outcome == ModelRequest.Outcome.STREAM_ERROR
        || outcome == ModelRequest.Outcome.TIMEOUT) {
      t.interrupted++;
    }
    t.latencyMs += Math.max(0, latency);
    if (counts.input() != null || counts.output() != null) t.usageReported++;
    if (counts.input() != null) {
      t.input += counts.input();
      t.inputReported++;
    }
    if (counts.output() != null) {
      t.output += counts.output();
      t.outputReported++;
    }
    if (counts.cached() != null) {
      t.cached += counts.cached();
      t.cachedReported++;
    }
    if (counts.cacheWrite() != null) t.cacheWrite += counts.cacheWrite();
    if (counts.reasoning() != null) {
      t.reasoning += counts.reasoning();
      t.reasoningReported++;
    }
    boolean cleanCacheSample =
        !counts.cacheConflict()
            && counts.cacheStatus() != CacheStatus.CONFLICT
            && counts.cacheStatus() != CacheStatus.INVALID;
    if (counts.cacheMiss() != null && cleanCacheSample) {
      t.cacheMiss += counts.cacheMiss();
      t.cacheMissReported++;
    }
    if (counts.cacheStatus() == CacheStatus.PAIRED
        && cleanCacheSample
        && counts.cached() != null
        && counts.cacheMiss() != null) {
      t.pairedCacheHit += counts.cached();
      t.pairedCacheMiss += counts.cacheMiss();
      t.pairedCacheSamples++;
    } else if (counts.cacheStatus() == CacheStatus.CONFLICT || counts.cacheConflict()) {
      t.cacheConflictSamples++;
    } else if (counts.cacheStatus() == CacheStatus.INVALID) {
      t.cacheInvalidSamples++;
    }
  }

  public static String human(Map<String, Total> totals) {
    var b =
        new StringBuilder(
            "模型用量 · 当前世界\n仅统计提供商实际返回的数据，不是账户余额或账单。\n缓存与推理是明细，勿重复加到总token；缺失字段显示未报告。\n\n");
    for (var t : totals.values()) {
      var rate = t.weightedCacheHitRate();
      String rateText =
          rate.isPresent()
              ? String.format(
                  Locale.ROOT,
                  "%.1f%%（有效样本 %s）",
                  rate.getAsDouble() * 100.0,
                  t.cacheCoverageLabel())
              : "暂无可计比例（有效样本 " + t.cacheCoverageLabel() + "）";
      b.append(t.protocol)
          .append(" · ")
          .append(t.model)
          .append(" · ")
          .append(t.host)
          .append("\n逻辑调用 ")
          .append(t.logicalCalls)
          .append(" / 请求 ")
          .append(t.requests)
          .append(" / HTTP成功 ")
          .append(t.httpSucceeded)
          .append(" / HTTP失败 ")
          .append(t.failed)
          .append(" / 中断 ")
          .append(t.interrupted)
          .append(" / 协议完成 ")
          .append(t.protocolCompleted)
          .append(" / 有用量回执 ")
          .append(t.usageReported)
          .append("\n输入 ")
          .append(t.inputReported == 0 ? "未报告" : t.input)
          .append(" · 输出 ")
          .append(t.outputReported == 0 ? "未报告" : t.output)
          .append("\n缓存读取 ")
          .append(t.cachedReported == 0 ? "未报告" : t.cached)
          .append(" · 缓存未命中 ")
          .append(t.cacheMissReported == 0 ? "未报告" : t.cacheMiss)
          .append(" · 推理 ")
          .append(t.reasoningReported == 0 ? "未报告" : t.reasoning)
          .append("\n加权缓存命中率 ")
          .append(rateText);
      if (t.cacheConflictSamples > 0 || t.cacheInvalidSamples > 0) {
        b.append(" · 异常样本(冲突/非法)=")
            .append(t.cacheConflictSamples)
            .append('/')
            .append(t.cacheInvalidSamples);
      }
      b.append("\n累计请求耗时 ").append(t.latencyMs).append(" ms\n\n");
    }
    return b.append("Harness外部推理用量不在本模组API统计内。未设置价格，因此不估算费用。").toString();
  }

  private UsageStats() {}
}
