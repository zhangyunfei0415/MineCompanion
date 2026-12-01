package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import org.junit.jupiter.api.Test;

class ModelProfileStoreTest {

  @Test
  void autoMigratesDefaultProfilesWithHostBoundCredentials() {
    Store.Config cfg = new Store.Config();
    cfg.endpoint = "https://api.deepseek.com";
    cfg.model = "deepseek-flash";
    cfg.apiKey = "sk-main-secret-123";
    cfg.decisionMode = "CLOUD";
    cfg.decisionCloudProvider = "GOOGLE";
    cfg.decisionCloudEndpoint = "https://generativelanguage.googleapis.com/v1beta/decisions";
    cfg.decisionCloudModel = "gemini-decision-1";
    cfg.decisionCloudKey = "AIza-decision-secret";

    ModelProfileStore.ensureInitialized(cfg);

    assertEquals("default", cfg.activeMainProfileId);
    assertEquals("default-decision", cfg.activeDecisionProfileId);
    ModelProfileStore.MainProfile main = ModelProfileStore.activeMain(cfg);
    assertNotNull(main);
    assertFalse(main.credentialId.isEmpty());
    assertEquals("sk-main-secret-123",
        ModelProfileStore.resolveCredential(cfg, main.credentialId, cfg.endpoint));

    ModelProfileStore.DecisionProfile dec = ModelProfileStore.activeDecision(cfg);
    assertNotNull(dec);
    assertFalse(dec.credentialId.isEmpty());
    assertEquals("AIza-decision-secret",
        ModelProfileStore.resolveCredential(cfg, dec.credentialId, cfg.decisionCloudEndpoint));
  }

  @Test
  void crudAndKeylessLocalDecisionWorkWithoutLeakingOriginCredentials() {
    Store.Config cfg = new Store.Config();
    ModelProfileStore.ensureInitialized(cfg);

    ModelProfileStore.MainProfile draft = new ModelProfileStore.MainProfile();
    draft.displayName = "DeepSeek Reasoner";
    draft.endpoint = "https://api.deepseek.com";
    draft.model = "deepseek-v4-pro";
    draft.apiProtocol = "CHAT";
    draft.thinkingMode = "ENABLED";
    draft.thinkingEffort = "max";

    ModelProfileStore.MainProfile saved =
        ModelProfileStore.saveAsMain(cfg, draft, "sk-ds-999", true);
    assertEquals(saved.id, cfg.activeMainProfileId);
    assertEquals("deepseek-v4-pro", cfg.model);
    assertEquals("sk-ds-999", cfg.apiKey);

    // Changing endpoint origin without providing a replacement key clears the old credential binding.
    ModelProfileStore.MainProfile changedHost = new ModelProfileStore.MainProfile();
    changedHost.displayName = saved.displayName;
    changedHost.endpoint = "https://other-gateway.example.com/v1";
    changedHost.model = "custom-model";
    changedHost.apiProtocol = "CHAT";
    ModelProfileStore.updateMain(cfg, saved.id, changedHost, "", false);
    assertEquals("", cfg.apiKey);
    assertEquals("", cfg.modelProfiles.get(saved.id).credentialId);

    // Original credential ID must also refuse to resolve against a mismatched origin.
    assertEquals("",
        ModelProfileStore.resolveCredential(cfg, saved.credentialId, "https://evil.example.com"));

    // Rename and save a keyless local decision profile.
    ModelProfileStore.renameMain(cfg, saved.id, "Gateway Profile");
    assertEquals("Gateway Profile", cfg.modelProfiles.get(saved.id).displayName);

    ModelProfileStore.DecisionProfile localDraft = new ModelProfileStore.DecisionProfile();
    localDraft.displayName = "Local Ollama";
    localDraft.mode = "LOCAL";
    localDraft.protocol = "OPENAI";
    localDraft.endpoint = "http://127.0.0.1:11434/v1/chat/completions";
    localDraft.model = "qwen2.5:7b";
    ModelProfileStore.DecisionProfile localSaved =
        ModelProfileStore.saveAsDecision(cfg, localDraft, "", true);
    assertEquals("LOCAL", cfg.decisionMode);
    assertEquals("qwen2.5:7b", cfg.decisionLocalModel);
    assertEquals("", cfg.decisionLocalKey);
    assertFalse(ModelProfileStore.sanitizedSummary(cfg).toString().contains("sk-ds-999"));

    // Delete newly added profiles restores default active cleanly.
    ModelProfileStore.deleteMain(cfg, saved.id);
    ModelProfileStore.deleteDecision(cfg, localSaved.id);
    assertEquals("default", cfg.activeMainProfileId);
    assertEquals("default-decision", cfg.activeDecisionProfileId);
  }

  @Test
  void profileSwitchPreservesPermissionsAndRollsBackOnErrorOrDiskFailure() {
    Store.Config cfg = new Store.Config();
    cfg.driver = "HARNESS";
    cfg.allowContainers = false;
    cfg.allowDrop = true;
    cfg.allowMine = false;
    cfg.fullGameControl = false;
    cfg.decisionAutoSubmit = true;
    cfg.harnessLeaseSeconds = 1800;
    cfg.endpoint = "https://api.deepseek.com";
    cfg.model = "deepseek-flash";
    cfg.apiKey = "sk-keep-me";
    ModelProfileStore.ensureInitialized(cfg);

    ModelProfileStore.MainProfile alt = new ModelProfileStore.MainProfile();
    alt.displayName = "Local LMStudio";
    alt.endpoint = "http://127.0.0.1:1234/v1";
    alt.model = "local-coder";
    alt.apiProtocol = "CHAT";
    ModelProfileStore.MainProfile savedAlt = ModelProfileStore.saveAsMain(cfg, alt, "", false);

    // Switch back and forth must not touch autonomy, permissions, or decisionAutoSubmit.
    ModelProfileStore.applyMain(cfg, savedAlt.id);
    assertEquals("local-coder", cfg.model);
    assertEquals("", cfg.apiKey);
    assertEquals("HARNESS", cfg.driver);
    assertFalse(cfg.allowContainers);
    assertTrue(cfg.allowDrop);
    assertTrue(cfg.decisionAutoSubmit);
    assertEquals(1800, cfg.harnessLeaseSeconds);

    // Simulated disk failure must roll back in-memory mutation completely.
    assertThrows(
        IOException.class,
        () ->
            ModelProfileStore.runWithRollback(
                cfg,
                () -> ModelProfileStore.applyMain(cfg, "default"),
                () -> {
                  throw new IOException("disk full");
                }));
    assertEquals(savedAlt.id, cfg.activeMainProfileId);
    assertEquals("local-coder", cfg.model);

    // Invalid endpoint mutation must also leave config unchanged.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ModelProfileStore.runWithRollback(
                cfg,
                () -> {
                  ModelProfileStore.MainProfile bad = new ModelProfileStore.MainProfile();
                  bad.displayName = "Bad Plaintext Remote";
                  bad.endpoint = "http://remote.insecure.example.com/v1";
                  bad.model = "m";
                  ModelProfileStore.saveAsMain(cfg, bad, "sk-bad", true);
                },
                () -> {}));
    assertEquals(savedAlt.id, cfg.activeMainProfileId);
    assertFalse(cfg.modelProfiles.values().stream().anyMatch(p -> "Bad Plaintext Remote".equals(p.displayName)));
  }
}
