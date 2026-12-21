package dev.mibao.companion.neo.nav.core;

/** Physical movement primitive associated with each edge in a {@link NavPath}. */
public enum MoveAction {
  WALK,
  SPRINT,
  DIAGONAL,
  STEP_UP_WALK,
  JUMP_ASCEND,
  DESCEND,
  FALL,
  WATER_FALL,
  PARKOUR_SHORT,
  PARKOUR_LONG,
  CLIMB_UP,
  CLIMB_DOWN,
  SWIM_HORIZ,
  SWIM_UP,
  SWIM_DOWN,
  OPEN_PASSAGE,
  FLY_TAKEOFF,
  FLY_HORIZ,
  FLY_DIAGONAL,
  FLY_UP,
  FLY_DOWN,
  FLY_LAND;

  private static final MoveAction[] VALUES = values();

  public static MoveAction fromOrdinal(int ordinal) {
    return VALUES[ordinal];
  }

  public boolean isFlight() {
    return switch (this) {
      case FLY_TAKEOFF, FLY_HORIZ, FLY_DIAGONAL, FLY_UP, FLY_DOWN, FLY_LAND -> true;
      default -> false;
    };
  }

  public boolean isAirborneOrParkour() {
    return switch (this) {
      case JUMP_ASCEND, FALL, WATER_FALL, PARKOUR_SHORT, PARKOUR_LONG -> true;
      default -> false;
    };
  }

  public boolean isCollinearSkippable() {
    return this == WALK
        || this == SPRINT
        || this == DIAGONAL
        || this == FLY_HORIZ
        || this == FLY_DIAGONAL;
  }

  public boolean isClimb() {
    return this == CLIMB_UP || this == CLIMB_DOWN;
  }

  public boolean isSwim() {
    return this == SWIM_HORIZ || this == SWIM_UP || this == SWIM_DOWN;
  }
}
