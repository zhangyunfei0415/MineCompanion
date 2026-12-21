package dev.mibao.companion.neo.nav.core;

/** Immutable navigation capabilities & safety configuration for {@link NavPlanner}. */
public record NavContext(
    int minY,
    int maxY,
    float stepHeight,
    boolean canFly,
    boolean canSprint,
    boolean allowParkour,
    boolean allowFullParkour,
    boolean allowDoorInteract,
    boolean allowClimb,
    boolean allowSwim,
    boolean allowDiagonalAscend,
    boolean allowDiagonalDescend,
    int maxFallNoWater,
    int maxFallWithWater,
    int depthStriderLevel,
    int featherFallingLevel,
    boolean allowBreak,
    boolean allowPlace) {

  public NavContext {
    if (maxY < minY) {
      throw new IllegalArgumentException("maxY (" + maxY + ") < minY (" + minY + ")");
    }
    if (stepHeight < 0.0f) {
      throw new IllegalArgumentException("stepHeight must be >= 0");
    }
    if (maxFallNoWater < 0 || maxFallWithWater < 0) {
      throw new IllegalArgumentException("maxFall distances must be >= 0");
    }
    if (depthStriderLevel < 0 || featherFallingLevel < 0) {
      throw new IllegalArgumentException("enchantment levels must be >= 0");
    }
  }

  /**
   * Returns a base-safe navigation context where {@code allowBreak == false} and {@code allowPlace
   * == false} strictly.
   */
  public static NavContext safeDefault(
      int minY, int maxY, float stepHeight, boolean canFly, boolean canSprint) {
    return new NavContext(
        minY,
        maxY,
        stepHeight,
        canFly,
        canSprint,
        true,
        false,
        true,
        true,
        true,
        true,
        true,
        3,
        256,
        0,
        0,
        false,
        false);
  }

  public NavContext withCanFly(boolean fly) {
    return new NavContext(
        minY,
        maxY,
        stepHeight,
        fly,
        canSprint,
        allowParkour,
        allowFullParkour,
        allowDoorInteract,
        allowClimb,
        allowSwim,
        allowDiagonalAscend,
        allowDiagonalDescend,
        maxFallNoWater,
        maxFallWithWater,
        depthStriderLevel,
        featherFallingLevel,
        allowBreak,
        allowPlace);
  }

  public NavContext withCanSprint(boolean sprint) {
    return new NavContext(
        minY,
        maxY,
        stepHeight,
        canFly,
        sprint,
        allowParkour,
        allowFullParkour,
        allowDoorInteract,
        allowClimb,
        allowSwim,
        allowDiagonalAscend,
        allowDiagonalDescend,
        maxFallNoWater,
        maxFallWithWater,
        depthStriderLevel,
        featherFallingLevel,
        allowBreak,
        allowPlace);
  }

  public NavContext withStepHeight(float newStepHeight) {
    return new NavContext(
        minY,
        maxY,
        newStepHeight,
        canFly,
        canSprint,
        allowParkour,
        allowFullParkour,
        allowDoorInteract,
        allowClimb,
        allowSwim,
        allowDiagonalAscend,
        allowDiagonalDescend,
        maxFallNoWater,
        maxFallWithWater,
        depthStriderLevel,
        featherFallingLevel,
        allowBreak,
        allowPlace);
  }

  public NavContext withAllowParkour(boolean parkour) {
    return new NavContext(
        minY,
        maxY,
        stepHeight,
        canFly,
        canSprint,
        parkour,
        allowFullParkour,
        allowDoorInteract,
        allowClimb,
        allowSwim,
        allowDiagonalAscend,
        allowDiagonalDescend,
        maxFallNoWater,
        maxFallWithWater,
        depthStriderLevel,
        featherFallingLevel,
        allowBreak,
        allowPlace);
  }

  public NavContext withYBounds(int newMinY, int newMaxY) {
    return new NavContext(
        newMinY,
        newMaxY,
        stepHeight,
        canFly,
        canSprint,
        allowParkour,
        allowFullParkour,
        allowDoorInteract,
        allowClimb,
        allowSwim,
        allowDiagonalAscend,
        allowDiagonalDescend,
        maxFallNoWater,
        maxFallWithWater,
        depthStriderLevel,
        featherFallingLevel,
        allowBreak,
        allowPlace);
  }
}
