package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.mibao.companion.AutoActionVerdict.Step;
import org.junit.jupiter.api.Test;

class AutoActionVerdictTest {

  @Test
  void aFastBlockIsCreditedBeforeTheReachSearchRunsAgain() {
    // Dirt in front of a standing player: the swing lands, the cell empties, and the same
    // coordinates are still the target. Reach must not be asked about an empty cell, because a
    // player several blocks away can no longer see anything there.
    assertEquals(Step.BROKEN, AutoActionVerdict.classify(true, true, true));
  }

  @Test
  void anEmptyGeneratorCellWaitsInsteadOfFailing() {
    assertEquals(Step.WAITING, AutoActionVerdict.classify(true, false, true));
    assertEquals(Step.PRESENT, AutoActionVerdict.classify(false, false, true));
    assertEquals(Step.PRESENT, AutoActionVerdict.classify(false, true, true));
  }

  @Test
  void anEmptyTargetOnTheFirstTickNamesTheMissingBlock() {
    assertEquals(Step.NO_TARGET, AutoActionVerdict.classify(true, false, false));
  }

  @Test
  void aSwingThatLandingsOnFluidIsStillABreak() {
    // Lava and water read as air by isAir() but not by the fluid check, so a cobblestone generator
    // whose source was replaced reads as empty and must credit the block that was there.
    assertEquals(Step.BROKEN, AutoActionVerdict.classify(true, true, true));
  }
}
