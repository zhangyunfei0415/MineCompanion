package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class UsageStatsTest {
  private JsonObject j(String s) {
    return JsonParser.parseString(s).getAsJsonObject();
  }

  @Test
  void responsesCacheAndReasoningAreSubsetsNotAddedAgain() {
    var c =
        UsageStats.parse(
            "RESPONSES",
            j(
                "{\"usage\":{\"input_tokens\":100,\"output_tokens\":40,\"input_tokens_details\":{\"cached_tokens\":80},\"output_tokens_details\":{\"reasoning_tokens\":30}}}"));
    assertEquals(100L, c.input());
    assertEquals(40L, c.output());
    assertEquals(80L, c.cached());
    assertEquals(30L, c.reasoning());
  }

  @Test
  void anthropicUncachedAndCacheReadsWritesHaveDifferentAccounting() {
    var c =
        UsageStats.parse(
            "ANTHROPIC",
            j(
                "{\"usage\":{\"input_tokens\":10,\"output_tokens\":20,\"cache_read_input_tokens\":80,\"cache_creation_input_tokens\":10}}"));
    assertEquals(100L, c.input());
    assertEquals(80L, c.cached());
    assertEquals(10L, c.cacheWrite());
    assertNull(c.reasoning());
  }

  @Test
  void geminiOutputIncludesThinkingButCachesStayWithinPrompt() {
    var c =
        UsageStats.parse(
            "GEMINI",
            j(
                "{\"usageMetadata\":{\"promptTokenCount\":100,\"candidatesTokenCount\":20,\"thoughtsTokenCount\":30,\"cachedContentTokenCount\":80}}"));
    assertEquals(100L, c.input());
    assertEquals(50L, c.output());
    assertEquals(30L, c.reasoning());
  }

  @Test
  void missingUsageIsUnknownAndProviderModelsAreCountedSeparately() {
    var map = new LinkedHashMap<String, UsageStats.Total>();
    UsageStats.add(map, "CHAT", "a", "host", 401, 10, UsageStats.parse("CHAT", new JsonObject()));
    assertTrue(UsageStats.human(map).contains("输入 未报告"));
    UsageStats.add(
        map, "RESPONSES", "a", "host", 200, 30, new UsageStats.Counts(20L, 10L, null, null, null));
    assertEquals(2, map.size());
    assertEquals(1, map.values().iterator().next().failed);
  }

  @Test
  void chatSupportsDeepseekCacheFieldAndNullableUsage() {
    assertEquals(
        12L,
        UsageStats.parse(
                "CHAT",
                j(
                    "{\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":2,\"prompt_cache_hit_tokens\":12}}"))
            .cached());
    assertNull(UsageStats.parse("CHAT", j("{\"usage\":null}")).input());
  }

  @Test
  void deepSeekPairedHitMissComputesExactWeightedHitRateAndCoverage() {
    var map = new LinkedHashMap<String, UsageStats.Total>();
    // Sample 1: hit=90, miss=10 (90% on 100 tokens)
    var s1 =
        UsageStats.parse(
            "CHAT",
            j(
                "{\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10,\"prompt_cache_hit_tokens\":90,\"prompt_cache_miss_tokens\":10}}"));
    // Sample 2: hit=0, miss=200 (0% on 200 tokens -> weighted rate must be 90/300 = 30.0%)
    var s2 =
        UsageStats.parse(
            "CHAT",
            j(
                "{\"usage\":{\"prompt_tokens\":200,\"completion_tokens\":10,\"prompt_cache_hit_tokens\":0,\"prompt_cache_miss_tokens\":200}}"));
    // Sample 3: interrupted/unreported
    var s3 = UsageStats.Counts.EMPTY;

    UsageStats.add(map, "CHAT", "deepseek-flash", "api.deepseek.com", 200, 100, s1, ModelRequest.Outcome.HTTP_OK);
    UsageStats.add(map, "CHAT", "deepseek-flash", "api.deepseek.com", 200, 120, s2, ModelRequest.Outcome.HTTP_OK);
    UsageStats.add(map, "CHAT", "deepseek-flash", "api.deepseek.com", 200, 50, s3, ModelRequest.Outcome.INTERRUPTED);

    var total = map.values().iterator().next();
    assertEquals(UsageStats.CacheStatus.PAIRED, s1.cacheStatus());
    assertEquals(UsageStats.CacheStatus.PAIRED, s2.cacheStatus());
    assertEquals(0L, s2.cached());
    assertEquals(200L, s2.cacheMiss());
    assertEquals(2, total.pairedCacheSamples);
    assertEquals(3, total.requests);
    assertEquals(1, total.interrupted);
    assertEquals("2/3", total.cacheCoverageLabel());
    assertEquals(0.30, total.weightedCacheHitRate().orElseThrow(), 1e-6);
    String report = UsageStats.human(map);
    assertTrue(report.contains("30.0%"));
    assertTrue(report.contains("2/3"));
  }

  @Test
  void distinguishesMissingZeroInvalidAndConflictingCacheFields() {
    var missing =
        UsageStats.parse(
            "CHAT", j("{\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":5}}"));
    assertNull(missing.cached());
    assertNull(missing.cacheMiss());
    assertEquals(UsageStats.CacheStatus.UNKNOWN, missing.cacheStatus());

    var zero =
        UsageStats.parse(
            "CHAT",
            j(
                "{\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":5,\"prompt_cache_hit_tokens\":0,\"prompt_cache_miss_tokens\":50}}"));
    assertEquals(0L, zero.cached());
    assertEquals(50L, zero.cacheMiss());
    assertEquals(UsageStats.CacheStatus.PAIRED, zero.cacheStatus());

    var negative =
        UsageStats.parse(
            "CHAT",
            j(
                "{\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":5,\"prompt_cache_hit_tokens\":-1,\"prompt_cache_miss_tokens\":50}}"));
    assertEquals(UsageStats.CacheStatus.INVALID, negative.cacheStatus());
    assertNull(negative.cached());

    var decimal =
        UsageStats.parse(
            "CHAT",
            j(
                "{\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":5,\"prompt_cache_hit_tokens\":12.5,\"prompt_cache_miss_tokens\":37}}"));
    assertEquals(UsageStats.CacheStatus.INVALID, decimal.cacheStatus());

    var nestedConflict =
        UsageStats.parse(
            "CHAT",
            j(
                "{\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":5,\"prompt_cache_hit_tokens\":90,\"prompt_cache_miss_tokens\":10,\"prompt_tokens_details\":{\"cached_tokens\":80}}}"));
    assertEquals(UsageStats.CacheStatus.CONFLICT, nestedConflict.cacheStatus());
    assertTrue(nestedConflict.cacheConflict());
    assertEquals(90L, nestedConflict.cached());

    var sumMismatch =
        UsageStats.parse(
            "CHAT",
            j(
                "{\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":5,\"prompt_cache_hit_tokens\":70,\"prompt_cache_miss_tokens\":10}}"));
    assertEquals(UsageStats.CacheStatus.CONFLICT, sumMismatch.cacheStatus());
    assertEquals(70L, sumMismatch.cached());

    // Conflicts & invalids are excluded from weighted hit rate
    var map = new LinkedHashMap<String, UsageStats.Total>();
    UsageStats.add(map, "CHAT", "deepseek-flash", "api.deepseek.com", 200, 10, nestedConflict);
    UsageStats.add(map, "CHAT", "deepseek-flash", "api.deepseek.com", 200, 10, decimal);
    var total = map.values().iterator().next();
    assertTrue(total.weightedCacheHitRate().isEmpty());
    assertEquals(1, total.cacheConflictSamples);
    assertEquals(1, total.cacheInvalidSamples);
    assertTrue(UsageStats.human(map).contains("暂无可计比例"));
  }

  @Test
  void legacySnapshotRemainsReadableWithUnknownMissAndRate() {
    String legacyJson =
        "{\"protocol\":\"CHAT\",\"model\":\"deepseek-flash\",\"host\":\"api.deepseek.com\",\"requests\":5,\"failed\":0,\"usageReported\":5,\"input\":500,\"output\":100,\"cached\":300,\"cacheWrite\":0,\"reasoning\":20,\"latencyMs\":1000,\"inputReported\":5,\"outputReported\":5,\"cachedReported\":5,\"reasoningReported\":1}";
    var total = new Gson().fromJson(legacyJson, UsageStats.Total.class);
    assertEquals(300L, total.cached);
    assertEquals(0L, total.cacheMissReported);
    assertTrue(total.weightedCacheHitRate().isEmpty());
    var map = Map.of("CHAT|api.deepseek.com|deepseek-flash", total);
    String report = UsageStats.human(map);
    assertTrue(report.contains("缓存读取 300"));
    assertTrue(report.contains("缓存未命中 未报告"));
    assertTrue(report.contains("暂无可计比例"));
  }

  @Test
  void r4SingleMissExceedingPromptTokensIsConflictAndR1SeparatesHttpOkFromInterrupted() {
    var missOverflow =
        UsageStats.parse(
            "CHAT",
            j(
                "{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"prompt_cache_miss_tokens\":12}}"));
    assertEquals(UsageStats.CacheStatus.CONFLICT, missOverflow.cacheStatus());
    assertTrue(missOverflow.cacheConflict());

    var map = new LinkedHashMap<String, UsageStats.Total>();
    UsageStats.add(
        map,
        "CHAT",
        "deepseek-flash",
        "api.deepseek.com",
        200,
        50,
        missOverflow,
        ModelRequest.Outcome.STREAM_ERROR);
    var total = map.values().iterator().next();
    assertEquals(1, total.cacheConflictSamples);
    assertEquals(0, total.cacheMissReported, "Conflicting miss must not pollute aggregate cacheMiss");
    assertEquals(1, total.httpSucceeded, "HTTP 200 succeeded even though SSE stream failed");
    assertEquals(0, total.failed);
    assertEquals(1, total.interrupted);
  }
}
