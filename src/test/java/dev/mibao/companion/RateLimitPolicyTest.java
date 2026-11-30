package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.time.*;
import java.time.format.DateTimeFormatter;
import org.junit.jupiter.api.Test;

class RateLimitPolicyTest {
  @Test
  void absentAndMalformedHeadersUseBoundedBackoff() {
    assertEquals(5000, RateLimitPolicy.delayMillis("", 0, 0));
    assertEquals(10000, RateLimitPolicy.delayMillis("invalid", 1, 0));
  }

  @Test
  void serverDelayIsRespectedAndLongDelayDoesNotTriggerAnEarlyRetry() {
    assertEquals(2000, RateLimitPolicy.delayMillis("2", 0, 0));
    assertEquals(1000, RateLimitPolicy.delayMillis("-1", 0, 0));
    assertEquals(-1, RateLimitPolicy.delayMillis("120", 0, 0));
  }

  @Test
  void standardHttpDateUsesTheActualWait() {
    long now = Instant.parse("2026-11-10T00:00:00Z").toEpochMilli();
    String header =
        ZonedDateTime.ofInstant(Instant.ofEpochMilli(now + 30000), ZoneOffset.UTC)
            .format(DateTimeFormatter.RFC_1123_DATE_TIME);
    assertEquals(30000, RateLimitPolicy.delayMillis(header, 0, now));
  }

  @Test
  void quotaExhaustionIsDifferentFromTemporaryChannelLimit() {
    assertTrue(RateLimitPolicy.quota("{\"code\":\"insufficient_quota\"}"));
    assertFalse(RateLimitPolicy.quota("Channel rate limit reached"));
  }

  @Test
  void p1JitteredBackoffRetryableStatusesAndPublicErrorCategoriesStayBounded() {
    assertEquals(1000, RateLimitPolicy.delayMillisWithJitter("0", 0, 0, 0.5, 10000));
    assertEquals(3750, RateLimitPolicy.delayMillisWithJitter("", 0, 0, 0.0, 10000));
    assertEquals(6250, RateLimitPolicy.delayMillisWithJitter("", 0, 0, 1.0, 10000));
    assertEquals(-1, RateLimitPolicy.delayMillisWithJitter("30", 0, 0, 0.5, 10000));
    assertEquals(-1, RateLimitPolicy.delayMillisWithJitter("", 0, 0, 1.0, 3000));

    assertTrue(RateLimitPolicy.isRetryableServerStatus(500));
    assertTrue(RateLimitPolicy.isRetryableServerStatus(502));
    assertTrue(RateLimitPolicy.isRetryableServerStatus(503));
    assertTrue(RateLimitPolicy.isRetryableServerStatus(504));
    assertFalse(RateLimitPolicy.isRetryableServerStatus(400));

    assertTrue(RateLimitPolicy.isNonRetryableClientStatus(401));
    assertTrue(RateLimitPolicy.isNonRetryableClientStatus(402));
    assertEquals("auth_error", RateLimitPolicy.publicErrorCategory(401, "sk-secret"));
    assertEquals("insufficient_balance", RateLimitPolicy.publicErrorCategory(402, "no balance"));
    assertEquals("quota_exceeded", RateLimitPolicy.publicErrorCategory(429, "insufficient_quota"));
    assertEquals("rate_limit", RateLimitPolicy.publicErrorCategory(429, "slow down"));
    assertEquals("vision_unsupported", RateLimitPolicy.publicErrorCategory(400, "image not supported"));
  }
}
