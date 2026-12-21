package dev.mibao.companion.neo.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import dev.mibao.companion.neo.harness.NeoHarness;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NeoContractTest {
  @TempDir Path config;

  @Test
  void capabilityRegistryDefaultsToHonestUnverifiedEntries() {
    var registry = new NeoCapabilityRegistry();
    for (String id : new String[] {"baritone", "sophisticated_core", "jei", "ae2", "rs2"}) {
      var cap = registry.get(id);
      assertNotNull(cap, id);
      assertFalse(cap.available());
      assertFalse(cap.verified());
    }
    assertTrue(registry.toJson().getAsJsonArray("integrations").size() >= 7);
    assertTrue(WorkJournalPort.isTerminal("COMPLETED"));
    assertFalse(WorkJournalPort.isTerminal("ACTIVE"));
  }

  @Test
  void neoHarnessImplementsToolRegistryAndValidatesActionRegistration() {
    try (var executor = Executors.newSingleThreadExecutor();
         var harness = new NeoHarness(config, "contract-test", executor, () -> {})) {
      NeoToolRegistry reg = harness;
      reg.registerReadOnly("work_journal", "Read work journal", args -> new JsonObject());
      reg.registerAction("claim_work", "Claim a work order", args -> new JsonObject());
      assertThrows(
          IllegalArgumentException.class,
          () -> reg.registerAction("open_nearby_storage", "Reserved", args -> new JsonObject()));
      assertThrows(
          IllegalArgumentException.class,
          () -> reg.registerAction("work_journal", "Duplicate", args -> new JsonObject()));
      assertThrows(
          IllegalArgumentException.class,
          () -> reg.registerAction("InvalidName", "Bad format", args -> new JsonObject()));
      assertEquals(0, harness.status().get("authorized_players").getAsInt());
    }
  }
}
