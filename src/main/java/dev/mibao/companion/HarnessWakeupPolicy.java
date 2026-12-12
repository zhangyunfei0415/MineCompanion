package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * Pure loopback wakeup validation, metadata-only payload construction, and rate-limit/pause gating.
 */
public final class HarnessWakeupPolicy {
  public enum Capability {
    ACTIVE_WAKE,
    POLL_ONLY,
    UNVERIFIED
  }

  public enum WakeStage {
    DELIVERED,
    TURN_STARTED,
    CLAIMED,
    COMPLETED,
    RATE_LIMITED,
    FAILED,
    SKIPPED
  }

  private static final Set<String> LOOPBACK_HOSTS =
      Set.of("localhost", "127.0.0.1", "[::1]", "::1");

  private HarnessWakeupPolicy() {}

  public static URI validateLoopbackUrl(String endpoint) {
    if (endpoint == null || endpoint.isBlank()) {
      throw new IllegalArgumentException("[WAKE_ENDPOINT] 请填写本机回环唤醒地址");
    }
    URI uri;
    try {
      uri = URI.create(endpoint.trim());
    } catch (Exception e) {
      throw new IllegalArgumentException("[WAKE_ENDPOINT] 唤醒地址格式不正确");
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
    if ((!"http".equals(scheme) && !"https".equals(scheme))
        || uri.getUserInfo() != null
        || uri.getFragment() != null
        || !LOOPBACK_HOSTS.contains(host)) {
      throw new IllegalArgumentException(
          "[WAKE_NON_LOOPBACK] 主动唤醒仅允许本机回环地址 (127.0.0.1 / localhost / [::1])");
    }
    return uri;
  }

  public static URI resolveProbeUrl(String wakeEndpoint) {
    URI wake = validateLoopbackUrl(wakeEndpoint);
    String path = wake.getPath() == null ? "" : wake.getPath();
    String probePath = path.endsWith("/wake") ? path.substring(0, path.length() - 5) + "/probe" : "/probe";
    try {
      return new URI(wake.getScheme(), null, wake.getHost(), wake.getPort(), probePath, null, null);
    } catch (Exception e) {
      throw new IllegalArgumentException("[WAKE_ENDPOINT] 无法构造 /probe 地址");
    }
  }

  /** Builds a metadata-only wakeup payload; never contains API keys, MCP tokens, or secrets. */
  public static JsonObject buildWakePayload(
      String scope,
      long epoch,
      String workId,
      String mentionId,
      String senderName,
      String role,
      String kind,
      String summaryExcerpt) {
    return buildWakePayload(
        scope, epoch, workId, mentionId, senderName, role, kind, summaryExcerpt, "", "", 0);
  }

  /**
   * Builds an enriched metadata-only wakeup payload with bot/MCP execution hints; never contains
   * API keys, MCP tokens, or credentials.
   */
  public static JsonObject buildWakePayload(
      String scope,
      long epoch,
      String workId,
      String mentionId,
      String senderName,
      String role,
      String kind,
      String summaryExcerpt,
      String botName,
      String driver,
      int mcpPort) {
    return buildWakePayload(
        scope,
        epoch,
        workId,
        mentionId,
        senderName,
        role,
        kind,
        summaryExcerpt,
        botName,
        driver,
        mcpPort,
        "neoforge-1.21.1",
        "");
  }

  public static JsonObject buildWakePayload(
      String scope,
      long epoch,
      String workId,
      String mentionId,
      String senderName,
      String role,
      String kind,
      String summaryExcerpt,
      String botName,
      String driver,
      int mcpPort,
      String platform,
      String serverInstance) {
    var o = new JsonObject();
    o.addProperty("schema", 1);
    o.addProperty("platform", platform == null || platform.isBlank() ? "neoforge-1.21.1" : platform);
    if (serverInstance != null && !serverInstance.isBlank()) {
      o.addProperty("server_instance", serverInstance);
    }
    o.addProperty("event", "player_mention");
    o.addProperty("scope", scope == null ? "" : scope);
    o.addProperty("epoch", epoch);
    o.addProperty("work_id", workId == null ? "" : workId);
    o.addProperty("mention_id", mentionId == null ? "" : mentionId);
    o.addProperty("sender_name", senderName == null ? "" : Rules.clean(senderName, 64));
    o.addProperty("role", role == null ? "" : role);
    o.addProperty("kind", kind == null ? "" : kind);
    o.addProperty("summary", summaryExcerpt == null ? "" : Rules.clean(summaryExcerpt, 160));
    if (botName != null && !botName.isBlank()) o.addProperty("bot_name", Rules.clean(botName, 48));
    if (driver != null && !driver.isBlank()) o.addProperty("driver", driver);
    o.addProperty("mcp_server", "minecraft");
    if (mcpPort > 0) o.addProperty("mcp_port", mcpPort);
    o.addProperty("workflow_hint", workflowHintForKind(kind, role));
    o.addProperty("timestamp", System.currentTimeMillis());
    return o;
  }

  private static String workflowHintForKind(String kind) {
    return workflowHintForKind(kind, "MEMBER");
  }

  private static String workflowHintForKind(String kind, String role) {
    String cleanKind = kind == null ? "" : kind.strip().toUpperCase(Locale.ROOT);
    String cleanRole = role == null ? "" : role.strip().toUpperCase(Locale.ROOT);
    if ("GUEST".equals(cleanRole)
        || "READ_ONLY_QUERY".equals(cleanKind)
        || "GUEST_CHAT".equals(cleanKind)
        || "SOCIAL_ACK".equals(cleanKind)) {
      return "只读/安全聊天通道，严禁调用 claim_work / accept_mention_work / complete_mention_task 或任何写操作工具；直接调用 minecraft MCP：1) status 与 connect 2) 只读查看 status/work_journal/mentions（访客仅限只读安全聊天，勿泄露主机信息） 3) reply_to_mention(lease, mention_id, text, phase='CHAT', resolve=true) 回复玩家。";
    }
    return "直接调用 minecraft MCP 工具，不要搜索本地代码仓库：1) status 与 connect（若无有效租约） 2) 调用 work_journal 与 mentions 一次性拉取全部待办/连续新单 3) 使用 claim_work(lease, work_id) 认领（勿重复覆盖他人） 4) 通过 action 绑定 work_id+claim_generation 执行并核实回执 5) complete_mention_task(lease, task_id=work_id, claim_generation, outcome, summary, reply_text) 结案并回复玩家。";
  }

  public static boolean isWakeEligible(
      boolean enabled, String driver, String mode, boolean paused) {
    if (!enabled || !"HARNESS".equals(driver) || paused) return false;
    return !"POLL_ONLY".equalsIgnoreCase(mode);
  }

  public static boolean shouldAttemptWake(
      boolean enabled,
      String driver,
      String mode,
      boolean paused,
      boolean rateLimited,
      long nowMs,
      long lastWakeMs,
      int cooldownSec) {
    if (!isWakeEligible(enabled, driver, mode, paused) || rateLimited) return false;
    long cooldownMs = Math.max(1, cooldownSec) * 1000L;
    return lastWakeMs <= 0 || (nowMs - lastWakeMs) >= cooldownMs;
  }
}
