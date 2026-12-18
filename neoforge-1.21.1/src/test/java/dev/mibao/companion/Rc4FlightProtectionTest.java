package dev.mibao.companion;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** W5 rc4 ground-navigation aerial guard. It yields our inputs but never changes flight state. */
class Rc4FlightProtectionTest {
  private static FlightProtectionPolicy.Observation observation(
      boolean flying,
      boolean fallFlying,
      boolean onGround,
      boolean startedAirborne,
      double rise,
      int airborneTicks,
      boolean waterOrClimbable) {
    return new FlightProtectionPolicy.Observation(
        flying, fallFlying, onGround, startedAirborne, true, rise, airborneTicks, waterOrClimbable);
  }

  @Test
  void groundModeDoesNotCreateOrCancelFlightByItself() {
    assertFalse(
        FlightProtectionPolicy.evaluate(observation(false, false, true, false, 0, 0, false))
            .releaseOwnInputs());
    assertFalse(
        FlightProtectionPolicy.evaluate(observation(false, false, true, true, 0, 0, false))
            .releaseOwnInputs());
  }

  @Test
  void anUnrequestedFlightModeReleasesOwnPathWithoutDisablingFlight() {
    var decision =
        FlightProtectionPolicy.evaluate(observation(true, false, false, false, 2, 2, false));
    assertTrue(decision.releaseOwnInputs());
    assertTrue(decision.cancelPath());
    assertFalse(decision.changeFlightState(), "must not toggle creative flight off");
    assertEquals("unexpected_flight_mode", decision.reason());
  }

  @Test
  void unexpectedElytraGlideIsCancelledWithoutDroppingEquipment() {
    var decision =
        FlightProtectionPolicy.evaluate(observation(false, true, false, false, 1, 3, false));
    assertTrue(decision.releaseOwnInputs());
    assertTrue(decision.cancelPath());
    assertFalse(decision.changeFlightState());
    assertEquals("unexpected_elytra_glide", decision.reason());
  }

  @Test
  void sustainedRiseRequiresEnoughAirborneTicksAndIsSafeInWaterOrOnClimbables() {
    assertFalse(
        FlightProtectionPolicy.evaluate(observation(false, false, false, false, 4, 19, false))
            .releaseOwnInputs());
    assertTrue(
        FlightProtectionPolicy.evaluate(observation(false, false, false, false, 4, 20, false))
            .releaseOwnInputs());
    assertFalse(
        FlightProtectionPolicy.evaluate(observation(false, false, false, false, 20, 40, true))
            .releaseOwnInputs());
    assertFalse(
        FlightProtectionPolicy.evaluate(observation(false, false, false, true, 20, 40, false))
            .releaseOwnInputs(),
        "a path started airborne is an explicitly authorized flight session");
    assertFalse(
        FlightProtectionPolicy.evaluate(observation(false, false, false, false, 2.5, 40, false))
            .releaseOwnInputs());
  }

  @Test
  void guardNeverClaimsAbilityToChangeFlightOrEquipmentState() {
    var decision =
        FlightProtectionPolicy.evaluate(observation(true, true, false, false, 100, 100, false));
    assertTrue(decision.releaseOwnInputs());
    assertFalse(decision.changeFlightState());
    assertNotNull(decision.reason());
  }
}
