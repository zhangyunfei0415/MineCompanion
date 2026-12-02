package dev.mibao.companion;

import com.google.gson.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Testable image gating and text-only protocol fallback. Images never constitute action proof. */
public final class VisionPolicy {
  public static final Set<String> REASONS =
      Set.of("unknown_menu", "target_ambiguous", "execution_failed");

  /** Per-connection capability cache keyed by Profile.bindingKey(), invalidated cleanly on change. */
  public static final class CapabilityCache {
    private final Map<String, ProviderCapabilities.VisionSupport> rejected =
        new ConcurrentHashMap<>();

    public ProviderCapabilities.VisionSupport effectiveSupport(ProviderCapabilities.Profile profile) {
      if (profile == null) return ProviderCapabilities.VisionSupport.UNKNOWN;
      if (rejected.containsKey(profile.bindingKey())) {
        return ProviderCapabilities.VisionSupport.TEXT_ONLY;
      }
      return profile.visionSupport();
    }

    public void markUnsupported(String bindingKey) {
      if (bindingKey == null || bindingKey.isBlank()) return;
      if (rejected.size() >= 128 && !rejected.containsKey(bindingKey)) {
        String oldest = rejected.keySet().iterator().next();
        rejected.remove(oldest);
      }
      rejected.put(bindingKey, ProviderCapabilities.VisionSupport.TEXT_ONLY);
    }

    public void clear() {
      rejected.clear();
    }
  }

  public static String mode(String mode, boolean legacy) {
    return Set.of("OFF", "AUTO", "DEMO").contains(mode == null ? "" : mode)
        ? mode
        : legacy ? "AUTO" : "OFF";
  }

  public static boolean allowed(
      String mode, String reason, boolean known, int attempts, long now, long previous) {
    return mode.equals("AUTO")
        && REASONS.contains(reason)
        && !(reason.equals("unknown_menu") && known)
        && attempts < 2
        && (previous == 0 || now - previous >= 15000);
  }

  public static boolean shouldCapture(
      String mode,
      String reason,
      boolean knownLayout,
      int attempts,
      long now,
      long previous,
      ProviderCapabilities.VisionSupport support,
      boolean guestReply,
      boolean normalSuccess) {
    if (support == ProviderCapabilities.VisionSupport.TEXT_ONLY || guestReply || normalSuccess) {
      return false;
    }
    return allowed(mode, reason, knownLayout, attempts, now, previous);
  }

  public static String captureBase64IfAllowed(
      String mode,
      String reason,
      boolean knownLayout,
      int attempts,
      long now,
      long previous,
      ProviderCapabilities.Profile profile,
      CapabilityCache cache,
      boolean guestReply,
      boolean normalSuccess,
      Supplier<String> screenshotEncoder) {
    ProviderCapabilities.VisionSupport support =
        cache == null
            ? (profile == null
                ? ProviderCapabilities.VisionSupport.UNKNOWN
                : profile.visionSupport())
            : cache.effectiveSupport(profile);
    if (!shouldCapture(
        mode, reason, knownLayout, attempts, now, previous, support, guestReply, normalSuccess)) {
      return null;
    }
    return screenshotEncoder == null ? null : screenshotEncoder.get();
  }

  public static boolean unsupported(int status, String text) {
    String s = text == null ? "" : text.toLowerCase(Locale.ROOT);
    if (!Set.of(400, 415, 422).contains(status)) return false;
    if (!(s.contains("image") || s.contains("vision") || s.contains("multimodal"))) return false;
    boolean explicitModelTextOnly =
        s.contains("text only")
            || s.contains("text-only")
            || s.contains("no vision")
            || s.contains("does not support image input")
            || s.contains("does not support vision")
            || s.contains("cannot process image");
    if (explicitModelTextOnly) return true;
    boolean formatOrPayloadError =
        s.contains("format")
            || s.contains("media type")
            || s.contains("mime")
            || s.contains("corrupt")
            || s.contains("decode")
            || s.contains("too large")
            || s.contains("dimensions")
            || s.contains("resolution")
            || s.contains("base64")
            || s.contains("malformed");
    if (formatOrPayloadError) return false;
    return s.contains("not support")
        || s.contains("does not support")
        || s.contains("doesn't support")
        || s.contains("not allowed")
        || s.contains("unsupported");
  }

  public static JsonObject textOnly(JsonObject request) {
    JsonObject body = request.deepCopy();
    for (var el : body.getAsJsonArray("messages")) {
      var m = el.getAsJsonObject();
      if (m.has("content") && m.get("content").isJsonArray()) {
        StringBuilder t = new StringBuilder();
        for (var part : m.getAsJsonArray("content"))
          if (part.isJsonObject()
              && "text".equals(part.getAsJsonObject().get("type").getAsString()))
            t.append(part.getAsJsonObject().get("text").getAsString()).append('\n');
        m.addProperty("content", t.toString());
      }
    }
    return body;
  }
}
