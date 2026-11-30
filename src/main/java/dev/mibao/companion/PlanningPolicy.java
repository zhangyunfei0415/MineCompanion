package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Locale;

/** Planner effort is independent from execution verification and never grants permissions. */
public final class PlanningPolicy {
  public static final List<String> THINKING_MODES = List.of("DEFAULT", "DISABLED", "ENABLED");
  private static final List<String> UNSUPPORTED_THINKING_SAMPLING =
      List.of("temperature", "top_p", "presence_penalty", "frequency_penalty", "logprobs", "top_logprobs");

  public static String effort(String value) {
    return "LOW".equals(value) ? "LOW" : "HIGH".equals(value) ? "HIGH" : "MEDIUM";
  }

  public static int rounds(String effort, int base) {
    base = Rules.bounded(base, 1, 96);
    return switch (effort(effort)) {
      case "LOW" -> Math.max(1, (base + 2) / 3);
      case "HIGH" -> Math.min(96, base * 2);
      default -> base;
    };
  }

  public static String title(String effort) {
    return switch (effort(effort)) {
      case "LOW" -> "低";
      case "HIGH" -> "高";
      default -> "中";
    };
  }

  public static String next(String effort) {
    return switch (effort(effort)) {
      case "LOW" -> "MEDIUM";
      case "MEDIUM" -> "HIGH";
      default -> "LOW";
    };
  }

  public static String instruction(String effort) {
    return switch (effort(effort)) {
      case "LOW" -> "优先已验证技能和熟悉流程，少量必要观察后连续执行；复杂问题报告具体缺口，不反复空转。";
      case "HIGH" -> "复杂任务先查依赖、工具、材料、工作站与交付位置，考虑替代方案和恢复路径，分阶段执行并汇报简洁规划摘要。已知动作仍交给本地执行器。";
      default -> "为当前小任务安排完整步骤，检查相关材料与设施；条件变化后调整计划，已知流程交给本地执行器。";
    };
  }

  public static boolean nativeSupportedProtocol(String protocol) {
    return "CHAT".equals(protocol) || "RESPONSES".equals(protocol);
  }

  public static void applyNative(JsonObject wire, String protocol, String effort, boolean enabled) {
    if (!enabled) return;
    String value = effort(effort).toLowerCase(Locale.ROOT);
    if ("RESPONSES".equals(protocol)) {
      var reasoning = new JsonObject();
      reasoning.addProperty("effort", value);
      wire.add("reasoning", reasoning);
    } else if ("CHAT".equals(protocol)) {
      wire.addProperty("reasoning_effort", value);
      if (wire.has("max_tokens")) wire.add("max_completion_tokens", wire.remove("max_tokens"));
    }
  }

  public static String thinkingMode(String value) {
    if (value == null || value.isBlank()) return "DEFAULT";
    String upper = value.trim().toUpperCase(Locale.ROOT);
    return THINKING_MODES.contains(upper) ? upper : "DEFAULT";
  }

  public static String normalizeDeepSeekEffort(String value) {
    if (value == null || value.isBlank()) return "";
    String lower = value.trim().toLowerCase(Locale.ROOT);
    return switch (lower) {
      case "low", "high", "max" -> lower;
      default -> "";
    };
  }

  public static String resolvedDeepSeekEffort(String explicitEffort, String planningEffort) {
    String clean = normalizeDeepSeekEffort(explicitEffort);
    if (!clean.isEmpty()) return clean;
    return switch (effort(planningEffort)) {
      case "LOW" -> "low";
      case "HIGH" -> "high";
      default -> "high";
    };
  }

  public enum EffectiveThinking {
    PROVIDER_DEFAULT,
    DISABLED,
    ENABLED
  }

  public record ThinkingContract(
      EffectiveThinking effectiveThinking,
      boolean requireReasoningOnToolReply,
      boolean replayReasoningInTools) {}

  public static ThinkingContract applyThinking(
      JsonObject wire,
      ProviderCapabilities.Profile profile,
      String thinkingMode,
      String thinkingEffort,
      String planningEffort,
      boolean legacyNativeReasoning,
      boolean guestShortReply) {
    boolean hasTools =
        wire != null
            && wire.has("tools")
            && wire.get("tools").isJsonArray()
            && !wire.getAsJsonArray("tools").isEmpty();
    if (wire == null || profile == null) {
      return new ThinkingContract(EffectiveThinking.PROVIDER_DEFAULT, false, false);
    }
    if (profile.isNativeProtocol() || profile.kind() == ProviderCapabilities.Kind.GENERIC_CHAT) {
      if (!guestShortReply) {
        applyNative(wire, profile.protocol(), planningEffort, legacyNativeReasoning);
      }
      return new ThinkingContract(EffectiveThinking.PROVIDER_DEFAULT, false, false);
    }
    if (profile.kind() == ProviderCapabilities.Kind.DEEPSEEK_LEGACY_CHAT) {
      wire.remove("thinking");
      wire.remove("reasoning_effort");
      wire.remove("effort");
      return new ThinkingContract(EffectiveThinking.DISABLED, false, false);
    }
    if (profile.kind() == ProviderCapabilities.Kind.DEEPSEEK_LEGACY_REASONER) {
      wire.remove("thinking");
      wire.remove("reasoning_effort");
      wire.remove("effort");
      stripUnsupportedThinkingFields(wire);
      enforceAutoToolChoice(wire);
      return new ThinkingContract(EffectiveThinking.ENABLED, hasTools && !guestShortReply, true);
    }
    if (!profile.supportsExplicitThinking()) {
      return new ThinkingContract(
          EffectiveThinking.PROVIDER_DEFAULT, false, profile.replayReasoningInTools());
    }
    if (guestShortReply) {
      var thinking = new JsonObject();
      thinking.addProperty("type", "disabled");
      wire.add("thinking", thinking);
      wire.remove("reasoning_effort");
      wire.remove("effort");
      return new ThinkingContract(EffectiveThinking.DISABLED, false, true);
    }
    String mode = thinkingMode(thinkingMode);
    if ("DEFAULT".equals(mode)) {
      if (!legacyNativeReasoning) {
        wire.remove("thinking");
        wire.remove("reasoning_effort");
        wire.remove("effort");
        return new ThinkingContract(EffectiveThinking.PROVIDER_DEFAULT, false, true);
      }
      mode = "ENABLED";
    }
    if ("DISABLED".equals(mode)) {
      var thinking = new JsonObject();
      thinking.addProperty("type", "disabled");
      wire.add("thinking", thinking);
      wire.remove("reasoning_effort");
      wire.remove("effort");
      return new ThinkingContract(EffectiveThinking.DISABLED, false, true);
    }
    var thinking = new JsonObject();
    thinking.addProperty("type", "enabled");
    wire.add("thinking", thinking);
    wire.addProperty("reasoning_effort", resolvedDeepSeekEffort(thinkingEffort, planningEffort));
    wire.remove("effort");
    stripUnsupportedThinkingFields(wire);
    enforceAutoToolChoice(wire);
    return new ThinkingContract(EffectiveThinking.ENABLED, hasTools, true);
  }

  private static void stripUnsupportedThinkingFields(JsonObject wire) {
    for (String key : UNSUPPORTED_THINKING_SAMPLING) {
      wire.remove(key);
    }
  }

  private static void enforceAutoToolChoice(JsonObject wire) {
    if (wire.has("tools")
        && wire.get("tools").isJsonArray()
        && !wire.getAsJsonArray("tools").isEmpty()) {
      wire.addProperty("tool_choice", "auto");
    }
  }

  private PlanningPolicy() {}
}
