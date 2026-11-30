package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Phase C7: the three presets stay distinct.
 *
 * <p>Only the preset table is asserted here. {@code apply} and {@code effectiveSummary} read
 * {@code Store.config}, whose static initializer needs a running client, so they are exercised on
 * device rather than in a pure JVM test.
 */
class ModelTierTest {
  @Test
  void everyPresetIsAddressableAndUnknownIdsAreRejected() {
    assertEquals(3, ModelTier.PRESETS.size());
    for (String id : ModelTier.ALL) assertTrue(ModelTier.preset(id) != null, id);
    assertEquals(ModelTier.DAILY, ModelTier.preset("daily").id(), "lookup is case-insensitive");
    assertEquals(ModelTier.PLANNING, ModelTier.preset(" Planning ").id(), "whitespace is trimmed");
    assertNull(ModelTier.preset("TURBO"));
    assertNull(ModelTier.preset(null));
    assertNull(ModelTier.preset(""));
  }

  @Test
  void presetsDifferInThinkingAndLabelsButShareTheCheapModel() {
    var daily = ModelTier.preset(ModelTier.DAILY);
    var planning = ModelTier.preset(ModelTier.PLANNING);
    var qa = ModelTier.preset(ModelTier.QA);
    assertEquals("OFF", daily.thinkingMode());
    assertEquals("DEFAULT", planning.thinkingMode(), "planning is the only preset with reasoning");
    assertEquals("OFF", qa.thinkingMode());
    assertEquals("deepseek-flash", daily.model());
    assertTrue(daily.compactObservation() && daily.compactToolMenu());

    long labels = ModelTier.PRESETS.stream().map(ModelTier.Preset::label).distinct().count();
    assertEquals(3, labels, "each preset needs its own label");
    long details = ModelTier.PRESETS.stream().map(ModelTier.Preset::detail).distinct().count();
    assertEquals(3, details, "each preset needs its own tradeoff line");
  }

  @Test
  void everyPresetKeepsTheToolMenuNarrowAndTheObservationSmall() {
    for (var p : ModelTier.PRESETS) {
      assertTrue(p.compactToolMenu(), p.id() + " keeps the tool surface narrow");
      assertTrue(p.compactObservation(), p.id() + " keeps the observation small");
      assertFalse(p.model().isBlank(), p.id() + " names a model");
    }
  }
}
