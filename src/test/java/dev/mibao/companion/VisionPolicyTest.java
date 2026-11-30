package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import org.junit.jupiter.api.Test;

class VisionPolicyTest {
  @Test
  void legacyMigrationKeepsOffAndNewModes() {
    assertEquals("OFF", VisionPolicy.mode("", false));
    assertEquals("AUTO", VisionPolicy.mode("", true));
    assertEquals("DEMO", VisionPolicy.mode("DEMO", true));
  }

  @Test
  void offDemoKnownLayoutAndNoReasonCannotUpload() {
    for (String mode : new String[] {"OFF", "DEMO"})
      assertFalse(VisionPolicy.allowed(mode, "execution_failed", false, 0, 100, 0));
    assertFalse(VisionPolicy.allowed("AUTO", "", false, 0, 100, 0));
    assertFalse(VisionPolicy.allowed("AUTO", "unknown_menu", true, 0, 100, 0));
    assertTrue(VisionPolicy.allowed("AUTO", "target_ambiguous", true, 0, 100, 0));
  }

  @Test
  void boundsFrequencyAndPerTaskBudget() {
    assertFalse(VisionPolicy.allowed("AUTO", "execution_failed", false, 2, 100000, 0));
    assertFalse(VisionPolicy.allowed("AUTO", "unknown_menu", false, 1, 20000, 10000));
    assertTrue(VisionPolicy.allowed("AUTO", "unknown_menu", false, 1, 25000, 10000));
  }

  @Test
  void imageRejectionOnlyNotQuotaOrAuth() {
    assertTrue(VisionPolicy.unsupported(400, "This model does not support image input"));
    assertTrue(VisionPolicy.unsupported(422, "Invalid image_url: unsupported"));
    assertFalse(VisionPolicy.unsupported(401, "invalid image authentication"));
    assertFalse(VisionPolicy.unsupported(429, "image quota exceeded"));
    assertFalse(VisionPolicy.unsupported(400, "invalid tool schema"));
  }

  @Test
  void fallbackPreservesTextAndToolsWithoutMutatingOriginal() {
    var request =
        JsonParser.parseString(
                "{\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"real"
                    + " inventory"
                    + " 32\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,FAKE\"}}]}],\"tools\":[{\"type\":\"function\"}]}")
            .getAsJsonObject();
    var fallback = VisionPolicy.textOnly(request);
    assertTrue(fallback.toString().contains("real inventory 32"));
    assertFalse(fallback.toString().contains("base64"));
    assertEquals(request.get("tools"), fallback.get("tools"));
    assertTrue(request.toString().contains("base64"));
  }

  @Test
  void p1PreScreenshotCapabilityMatrixZeroCapturesForTextOnlyAndRejectedEndpoints() {
    var cache = new VisionPolicy.CapabilityCache();
    var captures = new java.util.concurrent.atomic.AtomicInteger();
    java.util.function.Supplier<String> fakeCapture =
        () -> {
          captures.incrementAndGet();
          return "ZmFrZS1wbmd=";
        };

    // 1. Official deepseek-v4-pro is known TEXT_ONLY -> 0 captures even in AUTO unknown_menu
    var v4Pro =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.deepseek.com", "deepseek-v4-pro", "AUTO");
    assertEquals(ProviderCapabilities.VisionSupport.TEXT_ONLY, cache.effectiveSupport(v4Pro));
    assertNull(
        VisionPolicy.captureBase64IfAllowed(
            "AUTO", "unknown_menu", false, 0, 50_000L, 0L, v4Pro, cache, false, false, fakeCapture));
    assertEquals(0, captures.get());

    // Legacy deepseek-reasoner alias is also TEXT_ONLY -> 0 captures
    var legacyReasoner =
        ProviderCapabilities.resolve(
            "CHAT", "https://proxy.example.com/v1", "deepseek-reasoner", "DEEPSEEK_LEGACY_REASONER");
    assertEquals(ProviderCapabilities.VisionSupport.TEXT_ONLY, cache.effectiveSupport(legacyReasoner));
    assertNull(
        VisionPolicy.captureBase64IfAllowed(
            "AUTO", "target_ambiguous", false, 0, 50_000L, 0L, legacyReasoner, cache, false, false, fakeCapture));
    assertEquals(0, captures.get());

    // 2. Unknown third-party gateway hosting deepseek-flash -> UNKNOWN, tries once, caches rejection!
    var proxyFlash =
        ProviderCapabilities.resolve(
            "CHAT", "https://proxy.example.com/v1", "deepseek-flash", "DEEPSEEK_COMPAT");
    assertEquals(ProviderCapabilities.VisionSupport.UNKNOWN, cache.effectiveSupport(proxyFlash));
    assertNotNull(
        VisionPolicy.captureBase64IfAllowed(
            "AUTO", "unknown_menu", false, 0, 50_000L, 0L, proxyFlash, cache, false, false, fakeCapture));
    assertEquals(1, captures.get());

    // Remote rejects image -> markUnsupported on bindingKey -> subsequent calls make 0 captures
    cache.markUnsupported(proxyFlash.bindingKey());
    assertEquals(ProviderCapabilities.VisionSupport.TEXT_ONLY, cache.effectiveSupport(proxyFlash));
    assertNull(
        VisionPolicy.captureBase64IfAllowed(
            "AUTO", "execution_failed", false, 0, 90_000L, 0L, proxyFlash, cache, false, false, fakeCapture));
    assertEquals(1, captures.get());

    // Switching to another model produces a different bindingKey and re-evaluates cleanly
    var proxyOther =
        ProviderCapabilities.resolve(
            "CHAT", "https://proxy.example.com/v1", "custom-vl", "DEEPSEEK_COMPAT");
    assertEquals(ProviderCapabilities.VisionSupport.UNKNOWN, cache.effectiveSupport(proxyOther));

    // 3. Official deepseek-flash is SUPPORTED: guestReply / normalSuccess => 0 captures; authorized => captures!
    var officialFlash =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.deepseek.com", "deepseek-flash", "AUTO");
    assertEquals(ProviderCapabilities.VisionSupport.SUPPORTED, cache.effectiveSupport(officialFlash));
    assertNull(
        VisionPolicy.captureBase64IfAllowed(
            "AUTO", "unknown_menu", false, 0, 120_000L, 0L, officialFlash, cache, true, false, fakeCapture));
    assertNull(
        VisionPolicy.captureBase64IfAllowed(
            "AUTO", "unknown_menu", false, 0, 120_000L, 0L, officialFlash, cache, false, true, fakeCapture));
    assertEquals(1, captures.get());
    assertNotNull(
        VisionPolicy.captureBase64IfAllowed(
            "AUTO", "execution_failed", true, 0, 120_000L, 0L, officialFlash, cache, false, false, fakeCapture));
    assertEquals(2, captures.get());
  }

  @Test
  void p1BadImagePayloadDoesNotPoisonCapabilityCache() {
    assertFalse(VisionPolicy.unsupported(400, "invalid image data"));
    assertFalse(VisionPolicy.unsupported(400, "corrupt base64 image payload"));
    assertFalse(VisionPolicy.unsupported(422, "image size too large / invalid dimensions"));
    assertFalse(VisionPolicy.unsupported(400, "unsupported image format: webp"));
    assertFalse(VisionPolicy.unsupported(400, "this image format is not supported"));
    assertFalse(VisionPolicy.unsupported(400, "This model does not support image format WebP"));
    assertFalse(VisionPolicy.unsupported(415, "unsupported media type for image format"));

    // Explicit capability rejections STILL match cleanly
    assertTrue(VisionPolicy.unsupported(400, "This model does not support image input"));
    assertTrue(VisionPolicy.unsupported(400, "This model does not support vision"));
    assertTrue(VisionPolicy.unsupported(422, "Invalid image_url: unsupported for text-only model"));
    assertTrue(VisionPolicy.unsupported(415, "vision multimodal not allowed"));
  }
}
