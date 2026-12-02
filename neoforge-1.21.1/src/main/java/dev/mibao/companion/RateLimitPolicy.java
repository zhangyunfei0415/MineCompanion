package dev.mibao.companion;

import java.time.*;
import java.time.format.DateTimeFormatter;

public final class RateLimitPolicy {
  public static long delayMillis(String header, int attempt, long now) {
    long millis = 5000L * (1L << Math.min(3, Math.max(0, attempt)));
    if (header != null && !header.isBlank()) {
      try {
        millis = Math.multiplyExact(Long.parseLong(header.strip()), 1000L);
      } catch (RuntimeException e) {
        try {
          millis =
              ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME)
                      .toInstant()
                      .toEpochMilli()
                  - now;
        } catch (RuntimeException ignored) {
        }
      }
    }
    // Do not violate a long server backoff by retrying earlier; return -1 and surface it instead.
    return millis > 60000 ? -1 : Math.max(1000, millis);
  }

  public static long earliestServerRetryMillis(String header, long now) {
    if (header == null || header.isBlank()) return -1;
    try {
      return Math.max(1000L, Math.multiplyExact(Long.parseLong(header.strip()), 1000L));
    } catch (RuntimeException e) {
      try {
        long ms =
            ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant()
                    .toEpochMilli()
                - now;
        return Math.max(1000L, ms);
      } catch (RuntimeException ignored) {
        return -1;
      }
    }
  }

  public static long delayMillisWithJitter(
      String header, int attempt, long nowWallMs, double jitterUnit, long remainingBudgetMs) {
    if (remainingBudgetMs <= 0) return -1;
    long headerWait = earliestServerRetryMillis(header, nowWallMs);
    long millis;
    if (headerWait > 0) {
      millis = headerWait;
    } else {
      long base = 5000L * (1L << Math.min(3, Math.max(0, attempt)));
      double clampedJitter = Math.max(0.0, Math.min(1.0, jitterUnit));
      double factor = 0.75 + 0.5 * clampedJitter;
      millis = Math.round(base * factor);
    }
    if (millis > 60_000L || millis >= remainingBudgetMs) return -1;
    return Math.max(1000L, millis);
  }

  public static boolean isRetryableServerStatus(int status) {
    return status == 500 || status == 502 || status == 503 || status == 504;
  }

  public static boolean isNonRetryableClientStatus(int status) {
    return status == 400
        || status == 401
        || status == 402
        || status == 403
        || status == 404
        || status == 422;
  }

  public static String publicErrorCategory(int status, String body) {
    if (status == 401 || status == 403) return "auth_error";
    if (status == 402) return "insufficient_balance";
    if (status == 429) return quota(body) ? "quota_exceeded" : "rate_limit";
    if (VisionPolicy.unsupported(status, body)) return "vision_unsupported";
    if (isRetryableServerStatus(status)) return "server_error";
    if (isNonRetryableClientStatus(status)) return "invalid_request";
    return status >= 500 ? "server_error" : "http_error";
  }

  public static boolean quota(String body) {
    String text = body == null ? "" : body.toLowerCase(java.util.Locale.ROOT);
    return text.contains("insufficient_quota")
        || text.contains("freeusagelimit")
        || text.contains("quota exceeded")
        || text.contains("余额不足");
  }

  private RateLimitPolicy() {}
}
