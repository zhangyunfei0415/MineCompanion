package dev.mibao.companion;

/**
 * How a held-action tick reads the target cell it is aiming at.
 *
 * <p>A fast block is gone on the tick after its swing lands, but the requested coordinates never
 * change. The loop used to test reach before testing the cell, so a player standing too far away to
 * see the target again finished with {@code [OUT_OF_REACH]} while reporting zero completed actions
 * for a block it had just broken. Both facts are decided here so the ordering can be tested without
 * a client.
 */
public final class AutoActionVerdict {
  /** What the next tick of a held mine should do. */
  public enum Step {
    /** The target cell emptied after a swing: count it, journal it, and wait for a refill. */
    BROKEN,
    /** The target cell is empty and no swing is in flight: keep waiting for the generator refill. */
    WAITING,
    /** The target cell is empty on the first tick, so there is nothing to hold onto. */
    NO_TARGET,
    /** There is still a block; decide reach and tooling from here. */
    PRESENT

  }

  private AutoActionVerdict() {}

  /**
   * Classifies one tick before any reach search runs.
   *
   * <p>The first tick of a job records the target cell, so an empty cell means either a swing that
   * finished early or a generator that has not refilled yet. Calling that "no target" would fail a
   * run that is working correctly, so the job seeds {@code sawBlock} by reading the cell once before
   * the loop starts.
   *
   * @param air whether the target cell now reads as air or as a fluid source
   * @param wasBreaking whether the previous tick already started breaking that cell
   * @param sawBlock whether any earlier tick in this job saw a block there
   * @return the step to take
   */
  public static Step classify(boolean air, boolean wasBreaking, boolean sawBlock) {
    if (!air) return Step.PRESENT;
    if (wasBreaking) return Step.BROKEN;
    if (!sawBlock) return Step.NO_TARGET;
    return Step.WAITING;
  }
}
