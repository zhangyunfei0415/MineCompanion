package dev.mibao.companion;

import java.net.URI;
import java.util.List;

/**
 * Resolves explicit provider protocol & endpoint capabilities without guessing backend behavior from
 * model display names.
 */
public final class ProviderCapabilities {
  public enum VisionSupport {
    SUPPORTED,
    TEXT_ONLY,
    UNKNOWN
  }

  public enum Kind {
    GENERIC_CHAT,
    DEEPSEEK_OFFICIAL,
    DEEPSEEK_COMPAT,
    DEEPSEEK_LEGACY_CHAT,
    DEEPSEEK_LEGACY_REASONER,
    RESPONSES,
    ANTHROPIC,
    GEMINI
  }

  public static final List<String> PROFILES =
      List.of(
          "AUTO",
          "GENERIC",
          "DEEPSEEK_COMPAT",
          "DEEPSEEK_LEGACY_CHAT",
          "DEEPSEEK_LEGACY_REASONER");

  /**
   * Official DeepSeek models that accept image input.
   *
   * <p>The current official model table lists {@code deepseek-flash} as the multimodal model and
   * {@code deepseek-v4-pro} as text only (see {@code docs/ASTRA-OPT-DEEPSEEK.md:48,110}); the old
   * {@code deepseek-chat}/{@code deepseek-reasoner} aliases are text only as well. Anything else on
   * the official host is treated as text only, because attaching a screenshot to a text-only model
   * is rejected with HTTP 400 and burns the whole turn. Third-party gateways stay
   * {@code UNKNOWN} — their routing is not ours to infer.
   */
  private static final java.util.Set<String> VISION_CAPABLE_OFFICIAL =
      java.util.Set.of(
          "deepseek-flash", "deepseek-v4.1-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp",
          "deepseek-vl2", "deepseek-vl2-small", "deepseek-vl2-tiny");

  private static boolean officialVisionModel(String model) {
    String name = model == null ? "" : model.trim().toLowerCase(java.util.Locale.ROOT);
    if (name.isBlank()) return false;
    return VISION_CAPABLE_OFFICIAL.contains(name);
  }

  public record Profile(
      Kind kind,
      String protocol,
      String host,
      int port,
      String endpointPath,
      String model,
      String configuredProfile,
      boolean deepSeekChat,
      boolean supportsExplicitThinking,
      boolean replayReasoningInTools,
      boolean strictFinishReason,
      boolean deepSeekCacheFields,
      boolean supportsSamplingInThinking) {
    public String bindingKey() {
      String hostPort = host + (port > 0 ? ":" + port : "");
      return protocol + "|" + kind.name() + "|" + hostPort + endpointPath + "|" + model;
    }

    public boolean isNativeProtocol() {
      return kind == Kind.RESPONSES || kind == Kind.ANTHROPIC || kind == Kind.GEMINI;
    }

    public VisionSupport visionSupport() {
      if (kind == Kind.DEEPSEEK_OFFICIAL) {
        return officialVisionModel(model) ? VisionSupport.SUPPORTED : VisionSupport.TEXT_ONLY;
      }
      if (kind == Kind.DEEPSEEK_LEGACY_CHAT || kind == Kind.DEEPSEEK_LEGACY_REASONER) {
        return VisionSupport.TEXT_ONLY;
      }
      return VisionSupport.UNKNOWN;
    }
  }

  public static String normalizeProfile(String configured) {
    if (configured == null || configured.isBlank()) return "AUTO";
    String upper = configured.trim().toUpperCase(java.util.Locale.ROOT);
    return PROFILES.contains(upper) ? upper : "AUTO";
  }

  public static Profile resolve(
      String protocol, String endpoint, String model, String configuredProfile) {
    String proto = ProviderWire.protocol(protocol);
    String cleanModel = model == null ? "" : model.trim();
    String profileMode = normalizeProfile(configuredProfile);

    String scheme = "";
    String host = "";
    int port = -1;
    String endpointPath = "";
    boolean cleanUri = false;
    if (endpoint != null && !endpoint.isBlank()) {
      try {
        URI uri = URI.create(endpoint.trim());
        scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(java.util.Locale.ROOT);
        port = uri.getPort();
        String rawPath = uri.getPath() == null ? "" : uri.getPath().replaceAll("/+$", "");
        endpointPath = rawPath;
        cleanUri = uri.getUserInfo() == null && uri.getFragment() == null;
      } catch (Exception ignored) {
      }
    }

    if ("RESPONSES".equals(proto)) {
      return new Profile(
          Kind.RESPONSES,
          proto,
          host,
          port,
          endpointPath,
          cleanModel,
          profileMode,
          false,
          false,
          false,
          true,
          false,
          false);
    }
    if ("ANTHROPIC".equals(proto)) {
      return new Profile(
          Kind.ANTHROPIC,
          proto,
          host,
          port,
          endpointPath,
          cleanModel,
          profileMode,
          false,
          false,
          false,
          true,
          false,
          false);
    }
    if ("GEMINI".equals(proto)) {
      return new Profile(
          Kind.GEMINI,
          proto,
          host,
          port,
          endpointPath,
          cleanModel,
          profileMode,
          false,
          false,
          false,
          true,
          false,
          false);
    }

    boolean officialHost =
        cleanUri && "https".equals(scheme) && "api.deepseek.com".equalsIgnoreCase(host);
    Kind kind =
        switch (profileMode) {
          case "DEEPSEEK_COMPAT" -> Kind.DEEPSEEK_COMPAT;
          case "DEEPSEEK_LEGACY_CHAT" -> Kind.DEEPSEEK_LEGACY_CHAT;
          case "DEEPSEEK_LEGACY_REASONER" -> Kind.DEEPSEEK_LEGACY_REASONER;
          case "GENERIC" -> Kind.GENERIC_CHAT;
          default -> officialHost ? Kind.DEEPSEEK_OFFICIAL : Kind.GENERIC_CHAT;
        };

    return switch (kind) {
      case DEEPSEEK_OFFICIAL, DEEPSEEK_COMPAT ->
          new Profile(
              kind,
              proto,
              host,
              port,
              endpointPath,
              cleanModel,
              profileMode,
              true,
              true,
              true,
              true,
              true,
              false);
      case DEEPSEEK_LEGACY_CHAT ->
          new Profile(
              kind,
              proto,
              host,
              port,
              endpointPath,
              cleanModel,
              profileMode,
              true,
              false,
              false,
              true,
              true,
              true);
      case DEEPSEEK_LEGACY_REASONER ->
          new Profile(
              kind,
              proto,
              host,
              port,
              endpointPath,
              cleanModel,
              profileMode,
              true,
              false,
              true,
              true,
              true,
              false);
      default ->
          new Profile(
              Kind.GENERIC_CHAT,
              proto,
              host,
              port,
              endpointPath,
              cleanModel,
              profileMode,
              false,
              false,
              false,
              false,
              false,
              true);
    };
  }

  private ProviderCapabilities() {}
}
