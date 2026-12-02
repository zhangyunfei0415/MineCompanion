package dev.mibao.companion;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure multiplayer @mention extraction, UUID-bound role resolution, safe public-chat gating, and
 * hard GUEST read-only sandboxing. Zero {@code net.minecraft.*} dependencies for offline JUnit
 * testing.
 */
public final class MentionPolicy {
  public enum Role {
    OWNER,
    ADMIN,
    MEMBER,
    GUEST
  }

  public enum ReplyPhase {
    CHAT,
    ACK,
    PROGRESS,
    FINAL
  }

  public enum MentionActionDecision {
    NO_MENTION,
    ALLOW_MEMBER,
    SANDBOX_GUEST,
    REJECT_STALE_OR_CLOSED
  }

  public enum MentionKind {
    LOCAL_COMMAND,
    QUOTED_IGNORE,
    READ_ONLY_QUERY,
    WORK_REQUEST
  }

  public enum IdentityTrust {
    SIGNED_PLAYER_CHAT,
    SESSION_PLAYER_CHAT,
    VERIFIED_PLAYER_CHAT,
    UNVERIFIED_SYSTEM_CHAT
  }

  public static IdentityTrust playerChatTrust(boolean hasOnlineProfile, boolean hasCryptographicSignature) {
    if (!hasOnlineProfile) return IdentityTrust.UNVERIFIED_SYSTEM_CHAT;
    return hasCryptographicSignature
        ? IdentityTrust.SIGNED_PLAYER_CHAT
        : IdentityTrust.SESSION_PLAYER_CHAT;
  }

  public static boolean isVerifiedPlayerTrust(IdentityTrust trust) {
    return trust == IdentityTrust.SIGNED_PLAYER_CHAT
        || trust == IdentityTrust.SESSION_PLAYER_CHAT
        || trust == IdentityTrust.VERIFIED_PLAYER_CHAT;
  }

  public record ChatEnvelope(
      String rawText, String senderUuid, String senderName, String channelKind, IdentityTrust trust) {}

  public record ExtractedMention(String alias, String body, boolean atStart) {}

  public record ClassifiedMention(
      MentionKind kind, ExtractedMention extracted, String normalizedBody, String reason) {}

  private static final List<String> QUOTE_CHARS = List.of("\"", "'", "「", "」", "『", "』", "“", "”");
  private static final List<String> INDIRECT_MARKERS =
      List.of("刚才说", "刚刚说", "刚才问", "说了", "说 ", "说:", "说：", "提到", "转述", "引用", "复述", "said ", "quoted ");
  private static final Pattern WORK_VERBS =
      Pattern.compile(
          "(?:去挖|去砍|去采|去造|去修|去建|去取|去拿|去放|去做|合成|烧制|熔炼|搬运|整理|清点|送|补货|种|收割|挖|做|造|修|建|放|取|拿|gather|mine|craft|build|deliver|fetch|bring)");
  private static final Pattern CONDITIONAL_ACTION =
      Pattern.compile(
          "(?:不够|没有|缺|少了|少的话|要是不够|如果不够).{0,6}(?:就|帮|去|给)?(?:送|拿|挖|做|补|造|放|取)");
  private static final Pattern READONLY_QUERY_PAT =
      Pattern.compile(
          "(?:在干嘛|在做什么|在干啥|进度如何|进度怎么样|你在哪|在哪儿|在哪里|有多少|有几个|还有多少|看看|看下|查一下|查查|状态如何|情况怎么样|今天做了什么|今天干了什么|帮谁干了活|昨天做了什么|完成了吗|搞定了吗)");

  /** Explicit tiny read-only allowlist for unprivileged GUEST chat (never mutates world/state). */
  public static final Set<String> GUEST_READONLY_TOOLS =
      Set.of(
          "observe_compact",
          "inspect_client",
          "inspect_scene",
          "search_items",
          "lookup_recipes",
          "lookup_client_recipes",
          "recipe_details",
          "recipe_status",
          "capability_catalog",
          "integration_status",
          "light_survey",
          "column_probe",
          "terraform_preview");

  private MentionPolicy() {}

  /**
   * Extracts a mention targeting either {@code configName} (e.g. 小勤) or {@code playerName}
   * (actual MC account name), preferring longer alias on overlapping prefixes and preferring a
   * leading mention over mid-sentence mentions.
   */
  public static ExtractedMention extractMention(
      String message, String configName, String playerName) {
    return extractMention(message, configName, playerName, List.of());
  }

  /**
   * Extracts a mention targeting either {@code configName} (e.g. 小勤) or {@code playerName},
   * supporting Han suffixes like {@code @小勤跟着我} while avoiding prefix collisions against
   * known longer player/member names (e.g. {@code @小勤二号}).
   */
  public static ExtractedMention extractMention(
      String message, String configName, String playerName, Collection<String> otherPlayerNames) {
    return extractMention(message, configName, playerName, "", otherPlayerNames);
  }

  public static ExtractedMention extractMention(
      String message,
      String configName,
      String playerName,
      String extraAliasesCsv,
      Collection<String> otherPlayerNames) {
    if (message == null || message.isBlank()) return null;
    List<String> aliases = buildAliases(configName, playerName, extraAliasesCsv);
    if (aliases.isEmpty()) return null;

    String stripped = message.stripLeading();
    ExtractedMention leadingBest = null;
    int leadingEnd = -1;
    for (String alias : aliases) {
      Matcher m = mentionPattern(alias).matcher(stripped);
      if (m.lookingAt() && !collidesWithOtherPlayer(stripped, m.start(), alias, otherPlayerNames)) {
        if (leadingBest == null || alias.length() > leadingBest.alias().length()) {
          String body = ChatCommand.normalize(stripped.substring(m.end()));
          if (!body.isBlank()) {
            leadingBest = new ExtractedMention(alias, body, true);
            leadingEnd = m.end();
          }
        }
      }
    }
    if (leadingBest != null && leadingEnd > 0) return leadingBest;

    int earliestIdx = Integer.MAX_VALUE;
    String earliestAlias = "";
    int earliestEnd = -1;
    for (String alias : aliases) {
      Matcher m = mentionPattern(alias).matcher(message);
      while (m.find()) {
        if (collidesWithOtherPlayer(message, m.start(), alias, otherPlayerNames)) continue;
        int start = m.start();
        if (start < earliestIdx
            || (start == earliestIdx && alias.length() > earliestAlias.length())) {
          earliestIdx = start;
          earliestAlias = alias;
          earliestEnd = m.end();
        }
        break;
      }
    }
    if (earliestEnd < 0) return null;
    // Preserve both prefix constraints ("先别搬，@小勤 等我确认") and trailing mentions ("铁有多少，@小勤？").
    String fullWithoutAt = stripMentionToken(message, earliestIdx, earliestEnd);
    String combined = ChatCommand.normalize(fullWithoutAt);
    return combined.isBlank() ? null : new ExtractedMention(earliestAlias, combined, false);
  }

  /** Returns true when {@code message} explicitly @mentions a known other player (never our bot). */
  public static boolean mentionsOtherPlayer(
      String message,
      String configName,
      String playerName,
      String extraAliasesCsv,
      Collection<String> otherPlayerNames) {
    if (message == null || message.isBlank()) return false;
    if (extractMention(message, configName, playerName, extraAliasesCsv, otherPlayerNames) != null) {
      return false;
    }
    if (otherPlayerNames == null || otherPlayerNames.isEmpty()) return false;
    for (String other : otherPlayerNames) {
      if (other == null || other.isBlank()) continue;
      if (mentionPattern(other.strip()).matcher(message).find()) return true;
    }
    return false;
  }

  private static String stripMentionToken(String raw, int start, int end) {
    String prefix = raw.substring(0, start).replaceAll("[,，、\\s]+$", "").trim();
    String suffix = raw.substring(end).replaceFirst("^[：:,，、\\s]+", "").trim();
    if (prefix.isEmpty()) return suffix;
    if (suffix.isEmpty()) return prefix;
    return prefix + "，" + suffix;
  }

  private static List<String> buildAliases(
      String configName, String playerName, String extraAliasesCsv) {
    List<String> aliases = new ArrayList<>();
    addDistinctAlias(aliases, configName);
    addDistinctAlias(aliases, playerName);
    if (extraAliasesCsv != null && !extraAliasesCsv.isBlank()) {
      for (String part : extraAliasesCsv.split("[,，;；]+")) {
        addDistinctAlias(aliases, part);
      }
    }
    aliases.sort((a, b) -> Integer.compare(b.length(), a.length()));
    return aliases;
  }

  public static ClassifiedMention classify(String rawMessage, ExtractedMention extracted) {
    if (extracted == null) {
      return new ClassifiedMention(MentionKind.QUOTED_IGNORE, null, "", "未命中提及");
    }
    String raw = rawMessage == null ? "" : rawMessage;
    String body = ChatCommand.control(ChatCommand.normalize(extracted.body()));
    if (!extracted.atStart() && isQuotedOrIndirect(raw, extracted.alias())) {
      return new ClassifiedMention(MentionKind.QUOTED_IGNORE, extracted, body, "句中引用或转述他人口吻");
    }
    if (extracted.atStart() && isLocalControlCommand(body)) {
      return new ClassifiedMention(MentionKind.LOCAL_COMMAND, extracted, body, "本地快速控制指令");
    }
    if (isReadOnlyQuery(body)) {
      return new ClassifiedMention(MentionKind.READ_ONLY_QUERY, extracted, body, "只读状态询问，不入队派工");
    }
    return new ClassifiedMention(MentionKind.WORK_REQUEST, extracted, body, "多人协作或动作请求");
  }

  public static String eventDedupeId(
      String scope, String senderUuid, String normalizedText, long nowMs) {
    long bucket = Math.max(0L, nowMs) / 2000L;
    String raw =
        (scope == null ? "" : scope)
            + "|"
            + (senderUuid == null ? "" : senderUuid)
            + "|"
            + (normalizedText == null ? "" : normalizedText)
            + "|"
            + bucket;
    return "evt-" + Integer.toHexString(raw.hashCode()) + "-" + bucket;
  }

  private static boolean isQuotedOrIndirect(String raw, String alias) {
    int atIdx = findMentionIndex(raw, alias);
    String prefix = atIdx > 0 ? raw.substring(0, atIdx) : raw;
    String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
    for (String q : QUOTE_CHARS) {
      if (raw.contains(q) && (prefix.contains(q) || raw.indexOf(q) < atIdx)) return true;
    }
    for (String marker : INDIRECT_MARKERS) {
      if (lowerPrefix.contains(marker)) return true;
    }
    return false;
  }

  private static int findMentionIndex(String raw, String alias) {
    if (raw == null || alias == null) return -1;
    int idx1 = raw.toLowerCase(Locale.ROOT).indexOf("@" + alias.toLowerCase(Locale.ROOT));
    int idx2 = raw.toLowerCase(Locale.ROOT).indexOf("＠" + alias.toLowerCase(Locale.ROOT));
    if (idx1 < 0) return idx2;
    if (idx2 < 0) return idx1;
    return Math.min(idx1, idx2);
  }

  private static boolean isLocalControlCommand(String body) {
    if (body == null || body.isBlank()) return false;
    return ChatCommand.follow(body) != null
        || ChatCommand.incompleteFollow(body)
        || ChatCommand.duty(body) != null
        || body.equals("停止")
        || body.equalsIgnoreCase("stop")
        || body.equals("暂停")
        || body.equals("继续")
        || body.equals("进度")
        || body.equals("任务列表")
        || body.startsWith("取消任务 ")
        || body.startsWith("修改任务 ");
  }

  private static final Pattern EXPLICIT_WORK_PREFIX =
      Pattern.compile("(?:请去|去挖|去拿|去取|去放|去做|去造|去修|去建|gather|mine|craft|build|deliver)");

  private static boolean isReadOnlyQuery(String body) {
    if (body == null || body.isBlank()) return false;
    String clean = body.strip().toLowerCase(Locale.ROOT);
    if (CONDITIONAL_ACTION.matcher(clean).find()) return false;
    if (EXPLICIT_WORK_PREFIX.matcher(clean).find()) return false;
    if (READONLY_QUERY_PAT.matcher(clean).find()) return true;
    return !WORK_VERBS.matcher(clean).find() && (clean.endsWith("吗") || clean.endsWith("么"));
  }

  private static boolean collidesWithOtherPlayer(
      String text, int atIndex, String alias, Collection<String> otherPlayerNames) {
    if (otherPlayerNames == null || otherPlayerNames.isEmpty() || atIndex + 1 >= text.length()) {
      return false;
    }
    String afterAt = text.substring(atIndex + 1);
    for (String other : otherPlayerNames) {
      if (other == null) continue;
      String clean = other.strip();
      if (clean.length() <= alias.length()) continue;
      if (afterAt.length() >= clean.length()
          && afterAt.substring(0, clean.length()).equalsIgnoreCase(clean)) {
        return true;
      }
    }
    return false;
  }

  private static void addDistinctAlias(List<String> aliases, String raw) {
    if (raw == null) return;
    String clean = raw.strip();
    if (clean.isEmpty()) return;
    for (String existing : aliases) {
      if (existing.equalsIgnoreCase(clean)) return;
    }
    aliases.add(clean);
  }

  private static Pattern mentionPattern(String alias) {
    return Pattern.compile(
        "[@＠]" + Pattern.quote(alias) + "(?![A-Za-z0-9_])",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
  }

  /**
   * Resolves verified sender identity without mutating config/members. Same-name impersonators
   * whose UUID differs from a UUID-bound member always resolve to {@link Role#GUEST}.
   */
  public static Role resolveRole(
      List<CommunityBoard.Member> members,
      Set<String> revoked,
      String ownerName,
      String trustedCsv,
      String uuid,
      String name) {
    if (uuid == null || uuid.isBlank() || name == null || name.isBlank()) return Role.GUEST;
    String safeUuid = uuid.strip();
    String safeName = name.strip();
    String cleanOwner = ownerName == null ? "" : ownerName.strip();
    if (revoked != null && MemberDirectory.revoked(revoked, safeUuid, safeName)) {
      return Role.GUEST;
    }
    if (members != null) {
      boolean hasExplicitDisabledMatch = false;
      for (CommunityBoard.Member m : members) {
        if (m == null) continue;
        if (m.uuid != null && !m.uuid.isBlank()) {
          if (m.uuid.equals(safeUuid)) {
            if (!m.enabled) return Role.GUEST;
            return roleFromMember(m.role, safeName, cleanOwner);
          }
          if (m.name != null && m.name.equalsIgnoreCase(safeName)) {
            // UUID mismatch against an already UUID-bound name: hard-reject impersonator.
            return Role.GUEST;
          }
        }
      }
      for (CommunityBoard.Member m : members) {
        if (m == null) continue;
        if ((m.uuid == null || m.uuid.isBlank())
            && m.name != null
            && m.name.equalsIgnoreCase(safeName)) {
          if (!m.enabled) {
            hasExplicitDisabledMatch = true;
            break;
          }
          return roleFromMember(m.role, safeName, cleanOwner);
        }
      }
      if (hasExplicitDisabledMatch) return Role.GUEST;
    }
    if (!cleanOwner.isEmpty() && safeName.equalsIgnoreCase(cleanOwner)) return Role.OWNER;
    if (trustedCsv != null && !trustedCsv.isBlank()) {
      for (String token : trustedCsv.split("[,，\\s]+")) {
        if (!token.isBlank() && token.equalsIgnoreCase(safeName)) return Role.MEMBER;
      }
    }
    return Role.GUEST;
  }

  private static Role roleFromMember(String memberRole, String safeName, String cleanOwner) {
    if (!cleanOwner.isEmpty() && safeName.equalsIgnoreCase(cleanOwner)) return Role.OWNER;
    if ("OWNER".equalsIgnoreCase(memberRole)) return Role.OWNER;
    if ("ADMIN".equalsIgnoreCase(memberRole)) return Role.ADMIN;
    return Role.MEMBER;
  }

  public static boolean canWork(Role role) {
    return role == Role.OWNER || role == Role.ADMIN || role == Role.MEMBER;
  }

  public static MentionActionDecision evaluateActionMention(
      String mentionId, boolean mentionFound, Role role, boolean closed) {
    return evaluateActionMention(mentionId, mentionFound, role, closed, false);
  }

  public static MentionActionDecision evaluateActionMention(
      String mentionId,
      boolean mentionFound,
      Role role,
      boolean closed,
      boolean readOnlyIntent) {
    if (mentionId == null || mentionId.isBlank()) return MentionActionDecision.NO_MENTION;
    if (!mentionFound || closed) return MentionActionDecision.REJECT_STALE_OR_CLOSED;
    return (role == Role.GUEST || readOnlyIntent)
        ? MentionActionDecision.SANDBOX_GUEST
        : MentionActionDecision.ALLOW_MEMBER;
  }

  public static boolean isHardCommandAllowed(Role role) {
    return canWork(role);
  }

  public static List<String> capabilities(Role role) {
    return canWork(role) ? List.of("reply", "observe_safe", "request_work") : List.of("reply");
  }

  public static boolean isGuestReadOnlyTool(String tool) {
    return tool != null
        && GUEST_READONLY_TOOLS.contains(tool)
        && !Rules.WRITE.contains(tool);
  }

  /**
   * Checks whether raw or sanitized text begins with '/' after stripping formatting codes and
   * control chars.
   */
  public static boolean isSlashCommand(String raw) {
    if (raw == null) return false;
    String stripped = raw.replaceAll("(?i)\u00a7.", "");
    StringBuilder out = new StringBuilder(stripped.length());
    for (int i = 0; i < stripped.length(); i++) {
      char c = stripped.charAt(i);
      if (c >= ' ' && c != 127 && c != '\u00a7') out.append(c);
    }
    return out.toString().stripLeading().startsWith("/");
  }

  public static boolean shouldSendPublicReply(
      boolean publicReplyEnabled,
      ReplyPhase phase,
      String reportMode,
      boolean ackAlreadySent,
      String text) {
    if (!publicReplyEnabled || phase == null || text == null || text.isBlank()) return false;
    if (isSlashCommand(text)) return false;
    return switch (phase) {
      case CHAT, FINAL -> true;
      case ACK -> !ackAlreadySent;
      case PROGRESS -> CommunityReport.intermediate(reportMode, false, false, false, text);
    };
  }
}
