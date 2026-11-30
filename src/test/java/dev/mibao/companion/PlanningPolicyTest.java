package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import org.junit.jupiter.api.Test;

class PlanningPolicyTest {
  @Test
  void threeBudgetsRespectExplicitBaseAndBounds() {
    assertEquals(8, PlanningPolicy.rounds("LOW", 24));
    assertEquals(24, PlanningPolicy.rounds("MEDIUM", 24));
    assertEquals(48, PlanningPolicy.rounds("HIGH", 24));
    assertEquals(1, PlanningPolicy.rounds("LOW", 1));
    assertEquals(96, PlanningPolicy.rounds("HIGH", 96));
    assertEquals(24, PlanningPolicy.rounds("invalid", 24));
  }

  @Test
  void effortCycleAndHintsAreDistinct() {
    assertEquals("MEDIUM", PlanningPolicy.next("LOW"));
    assertEquals("HIGH", PlanningPolicy.next("MEDIUM"));
    assertEquals("LOW", PlanningPolicy.next("HIGH"));
    assertNotEquals(PlanningPolicy.instruction("LOW"), PlanningPolicy.instruction("HIGH"));
  }

  JsonObject body() {
    return JsonParser.parseString(
            "{\"model\":\"test\",\"max_tokens\":2400,\"messages\":[],\"tools\":[]}")
        .getAsJsonObject();
  }

  @Test
  void nativeOffLeavesCompatibleRequestsUntouched() {
    for (String protocol : ProviderWire.PROTOCOLS) {
      var b = body();
      var old = b.deepCopy();
      PlanningPolicy.applyNative(b, protocol, "HIGH", false);
      assertEquals(old, b);
    }
  }

  @Test
  void responsesUsesNestedEffortAndKeepsToolsAndBudget() {
    var b = body();
    PlanningPolicy.applyNative(b, "RESPONSES", "HIGH", true);
    assertEquals("high", b.getAsJsonObject("reasoning").get("effort").getAsString());
    assertFalse(b.has("reasoning_effort"));
    assertTrue(b.has("tools"));
    assertEquals(2400, b.get("max_tokens").getAsInt());
  }

  @Test
  void nativeChatUsesCompletionBudgetWithoutConflictingLegacyField() {
    var b = body();
    PlanningPolicy.applyNative(b, "CHAT", "LOW", true);
    assertEquals("low", b.get("reasoning_effort").getAsString());
    assertFalse(b.has("max_tokens"));
    assertEquals(2400, b.get("max_completion_tokens").getAsInt());
  }

  @Test
  void otherProtocolsNeverReceiveInventedNativeEffort() {
    for (String protocol : new String[] {"ANTHROPIC", "GEMINI"}) {
      var b = body();
      var old = b.deepCopy();
      PlanningPolicy.applyNative(b, protocol, "HIGH", true);
      assertEquals(old, b);
      assertFalse(PlanningPolicy.nativeSupportedProtocol(protocol));
    }
  }

  @Test
  void deepSeekRequestMatrixRespectsProviderDefaultExplicitModesAliasesAndGuest() {
    var official =
        ProviderCapabilities.resolve(
            "CHAT", "https://api.deepseek.com", "deepseek-flash", "AUTO");

    // Old-save provider default (nativeReasoning=false, thinkingMode=DEFAULT): omit params, keep max_tokens
    var defOff = body();
    PlanningPolicy.applyThinking(defOff, official, "DEFAULT", "", "MEDIUM", false, false);
    assertFalse(defOff.has("thinking"));
    assertFalse(defOff.has("reasoning_effort"));
    assertEquals(2400, defOff.get("max_tokens").getAsInt());

    // Old nativeReasoning=true migrated via DEFAULT -> enabled + mapped effort, keep max_tokens
    var defOn = body();
    PlanningPolicy.applyThinking(defOn, official, "DEFAULT", "", "LOW", true, false);
    assertEquals("enabled", defOn.getAsJsonObject("thinking").get("type").getAsString());
    assertEquals("low", defOn.get("reasoning_effort").getAsString());
    assertEquals(2400, defOn.get("max_tokens").getAsInt());
    assertFalse(defOn.has("max_completion_tokens"));

    // Explicit DISABLED -> thinking.type=disabled, no effort
    var disabled = body();
    PlanningPolicy.applyThinking(disabled, official, "DISABLED", "high", "HIGH", true, false);
    assertEquals("disabled", disabled.getAsJsonObject("thinking").get("type").getAsString());
    assertFalse(disabled.has("reasoning_effort"));
    assertEquals(2400, disabled.get("max_tokens").getAsInt());

    // Explicit ENABLED with low/high/max + tools + unsupported sampling stripped
    for (String eff : new String[] {"low", "high", "max"}) {
      var enabled = body();
      enabled.addProperty("temperature", 0.7);
      enabled.addProperty("presence_penalty", 0.2);
      enabled.addProperty("tool_choice", "required");
      enabled.getAsJsonArray("tools").add(new JsonObject());
      PlanningPolicy.applyThinking(enabled, official, "ENABLED", eff, "MEDIUM", false, false);
      assertEquals("enabled", enabled.getAsJsonObject("thinking").get("type").getAsString());
      assertEquals(eff, enabled.get("reasoning_effort").getAsString());
      assertFalse(enabled.has("temperature"));
      assertFalse(enabled.has("presence_penalty"));
      assertEquals("auto", enabled.get("tool_choice").getAsString());
      assertEquals(2400, enabled.get("max_tokens").getAsInt());
    }

    // Guest short reply (160 tokens) explicitly disables thinking
    var guest = body();
    guest.addProperty("max_tokens", 160);
    guest.remove("tools");
    PlanningPolicy.applyThinking(guest, official, "ENABLED", "max", "HIGH", true, true);
    assertEquals("disabled", guest.getAsJsonObject("thinking").get("type").getAsString());
    assertFalse(guest.has("reasoning_effort"));
    assertEquals(160, guest.get("max_tokens").getAsInt());

    // Legacy aliases keep model ID and omit toggle fields
    var legacyChat =
        ProviderCapabilities.resolve(
            "CHAT", "https://relay.example.com/v1", "deepseek-chat", "DEEPSEEK_LEGACY_CHAT");
    var lcBody = body();
    lcBody.addProperty("model", "deepseek-chat");
    PlanningPolicy.applyThinking(lcBody, legacyChat, "ENABLED", "high", "HIGH", true, false);
    assertEquals("deepseek-chat", lcBody.get("model").getAsString());
    assertFalse(lcBody.has("thinking"));
    assertFalse(lcBody.has("reasoning_effort"));

    var legacyReasoner =
        ProviderCapabilities.resolve(
            "CHAT",
            "https://relay.example.com/v1",
            "deepseek-reasoner",
            "DEEPSEEK_LEGACY_REASONER");
    var lrBody = body();
    lrBody.addProperty("model", "deepseek-reasoner");
    PlanningPolicy.applyThinking(lrBody, legacyReasoner, "DISABLED", "", "LOW", false, false);
    assertEquals("deepseek-reasoner", lrBody.get("model").getAsString());
    assertFalse(lrBody.has("thinking"));

    // Same model name on non-official host under AUTO uses generic CHAT contract
    var relayAuto =
        ProviderCapabilities.resolve(
            "CHAT", "https://relay.example.com/v1", "deepseek-flash", "AUTO");
    var relayBody = body();
    PlanningPolicy.applyThinking(relayBody, relayAuto, "ENABLED", "max", "HIGH", false, false);
    assertFalse(relayBody.has("thinking"));
    assertFalse(relayBody.has("reasoning_effort"));
  }
}
