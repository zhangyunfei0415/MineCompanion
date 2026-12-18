package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** W7 rc4 telemetry retains cumulative totals after its bounded 512-segment detail window expires. */
class Rc4TelemetryWindowTest {
  private static void add(PrepTelemetry t, String key, long wallMs, int clicks, int resyncs) {
    t.recordOp("run", key, "task", "op-" + key, "1", "request-" + key, wallMs, 1L, clicks, resyncs, 0, 0);
  }

  @Test
  void windowEvictsOldestDetailsButCumulativeCountsSurvive() {
    var telemetry = new PrepTelemetry();
    for (int i = 0; i < 520; i++) add(telemetry, "seg-" + i, 10L, 1, i % 2 == 0 ? 1 : 0);
    var summary = telemetry.summarize();
    assertEquals(520, summary.uniqueSegments());
    assertEquals(5_200L, summary.wallMs());
    assertEquals(520, summary.menuClicks());
    assertEquals(260, summary.resyncs());
    assertEquals(200, telemetry.exportSegments(1000).size(), "export remains bounded to 200 rows");
    var json = telemetry.toJson();
    assertEquals(512, json.get("window_segments").getAsInt());
    assertEquals(8, json.get("evicted_segments").getAsInt());
    assertEquals(520, json.get("menu_clicks").getAsInt());

    // Updating an active key replaces its contribution instead of double-counting it.
    add(telemetry, "seg-519", 30L, 2, 1);
    var updated = telemetry.summarize();
    assertEquals(520, updated.uniqueSegments());
    assertEquals(5_220L, updated.wallMs());
    assertEquals(521, updated.menuClicks());
    assertEquals(261, updated.resyncs());
  }

  @Test
  void duplicateUpdatesNeverDoubleCountAndClearResetsEverything() {
    var telemetry = new PrepTelemetry();
    add(telemetry, "same", 100L, 3, 2);
    add(telemetry, "same", 100L, 3, 2);
    assertEquals(1, telemetry.summarize().uniqueSegments());
    assertEquals(100L, telemetry.summarize().wallMs());
    assertEquals(3, telemetry.summarize().menuClicks());
    telemetry.clear();
    assertEquals(0, telemetry.summarize().uniqueSegments());
    assertEquals(0, telemetry.toJson().get("evicted_segments").getAsInt());
    assertEquals(0, telemetry.exportSegments(10).size());
  }
}
