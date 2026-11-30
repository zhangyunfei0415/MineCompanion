package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * The action budget must not be able to lock a client process out of itself: long tasks exceed any
 * fixed count of actions, and observation tools cost nothing.
 */
class HarnessSessionBudgetTest {
  @Test
  void nineThousandActionsNeverLockTheSessionAndStayDeduplicated() {
    var s = new HarnessSession();
    s.connect("world", 0);
    for (int i = 0; i < 9000; i++) {
      var r = s.begin("id" + i, "mine:" + i, 1, "mine");
      r.addProperty("state", "returned");
    }
    assertEquals(9000, s.actionsTotal());
    assertTrue(s.active(1));
    // The newest ids are still replay-protected...
    assertThrows(IllegalArgumentException.class, () -> s.begin("id8999", "mine:8999", 1, "mine"));
    // A receipt still held by the bounded window cannot be overwritten either.
    assertThrows(
        IllegalArgumentException.class, () -> s.begin("id8990", "mine:8990", 1, "mine"));
    // An aged-out id is refused explicitly instead of silently running twice.
    var err =
        assertThrows(IllegalArgumentException.class, () -> s.begin("id0", "mine:0", 1, "mine"));
    assertTrue(err.getMessage().contains("[REQUEST_ID_ARCHIVED]"));
  }

  @Test
  void readOnlyObservationToolsDoNotConsumeTheActionBudget() {
    var s = new HarnessSession();
    s.connect("world", 0);
    for (int i = 0; i < 2000; i++)
      s.begin("obs" + i, "observe_compact:" + i, 1, "observe_compact")
          .addProperty("state", "returned");
    assertEquals(0, s.actionsTotal());
    for (int i = 0; i < 10; i++)
      s.begin("w" + i, "mine:" + i, 1, "mine").addProperty("state", "returned");
    assertEquals(10, s.actionsTotal());
    assertTrue(
        HarnessSession.READ_ONLY_TOOLS.containsAll(
            java.util.Set.of(
                "inspect_block",
                "observe_compact",
                "inspect_gui",
                "inspect_client",
                "ae_inventory",
                "rs_inventory",
                "query_world",
                "column_probe",
                "capability_catalog",
                "permission_status",
                "task_status",
                "task_result",
                "logistics_status",
                "recovery_status",
                "inventory_memory")));
  }

  @Test
  void reconnectingReleasesOldRequestIdsForTheSameProcess() {
    var s = new HarnessSession();
    s.connect("world", 0);
    for (int i = 0; i < 300; i++)
      s.begin("a" + i, "mine:" + i, 1, "mine").addProperty("state", "returned");
    s.interrupt("stop");
    s.connect("world", 2);
    // A fresh lease is a fresh replay window; ids from the previous lease are accepted again.
    assertDoesNotThrow(() -> s.begin("a0", "mine:0", 2, "mine"));
    // The action budget survives the reconnect, so usage stays observable across leases.
    assertEquals(301, s.actionsTotal());
  }

  @Test
  void budgetNoteReportsTotalsWithoutBlockingAnyone() {
    var s = new HarnessSession();
    s.connect("world", 0);
    s.begin("one", "mine", 1, "mine");
    var note = s.budgetNote();
    assertEquals(1, note.get("actions_total").getAsLong());
    assertEquals(4096, note.get("replay_window").getAsInt());
    assertEquals(1, note.get("replay_window_used").getAsInt());
    assertFalse(note.has("warning"), "below the watermark there is nothing to warn about");
  }
}
