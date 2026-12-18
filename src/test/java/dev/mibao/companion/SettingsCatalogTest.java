package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SettingsCatalogTest {
  @Test
  void twelveHighFrequencyKeywordsRankExpectedEntriesFirst() {
    Map<String, String> expectedTopIds = new LinkedHashMap<>();
    expectedTopIds.put("解锁", "pending_recovery_review");
    expectedTopIds.put("点不掉", "pending_recovery_review");
    expectedTopIds.put("核验", "pending_recovery_review");
    expectedTopIds.put("待核实", "pending_recovery_review");
    expectedTopIds.put("AE", "pending_recovery_review");
    expectedTopIds.put("原单", "pending_recovery_review");
    expectedTopIds.put("订单", "pending_recovery_review");
    expectedTopIds.put("恢复记录", "pending_recovery_review");
    expectedTopIds.put("配频", "world_commands");
    expectedTopIds.put("NBT", "world_commands");
    expectedTopIds.put("租约", "harness_lease");
    expectedTopIds.put("开路", "navigation_terrain");

    for (var entry : expectedTopIds.entrySet()) {
      var hits = SettingsCatalog.search(entry.getKey());
      assertFalse(hits.isEmpty(), "Expected hit for keyword: " + entry.getKey());
      assertEquals(
          entry.getValue(),
          hits.get(0).id(),
          "Expected top entry " + entry.getValue() + " for keyword " + entry.getKey());
    }
    assertTrue(SettingsCatalog.search("待核实").get(0).opensRecovery());
    assertEquals("perm/commands", SettingsCatalog.search("配频").get(0).collapseKey());
  }
}
