package dev.mibao.companion;

/**
 * Pure aerial safety policy. It may release our own path and virtual inputs, but it never changes
 * the player's flight state, equipment, sneaking or manual input.
 */
public final class FlightProtectionPolicy {
  public record Observation(
      boolean flying,
      boolean fallFlying,
      boolean onGround,
      boolean startedAirborne,
      boolean aiNavigationActive,
      double altitudeRise,
      int airborneTicks,
      boolean inWaterOrClimbable) {}

  public record Decision(
      boolean releaseOwnInputs,
      boolean cancelPath,
      boolean changeFlightState,
      String reason) {
    public static final Decision NONE = new Decision(false, false, false, "");
  }

  private FlightProtectionPolicy() {}

  public static Decision evaluate(Observation o) {
    if (o == null || !o.aiNavigationActive() || o.startedAirborne()) return Decision.NONE;
    if (o.onGround()) return Decision.NONE;
    if (o.flying()) {
      return new Decision(true, true, false, "unexpected_flight_mode");
    }
    if (o.fallFlying()) {
      return new Decision(true, true, false, "unexpected_elytra_glide");
    }
    if (!o.inWaterOrClimbable() && o.altitudeRise() > 3.0 && o.airborneTicks() >= 20) {
      return new Decision(true, true, false, "sustained_unexpected_ascent");
    }
    return Decision.NONE;
  }
}
