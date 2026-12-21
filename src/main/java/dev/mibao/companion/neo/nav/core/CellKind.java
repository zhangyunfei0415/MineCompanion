package dev.mibao.companion.neo.nav.core;

/** Physical classification of a voxel cell for clean-room navigation planning. */
public enum CellKind {
  AIR_PASSABLE,
  SOLID_FULL,
  SOLID_PARTIAL,
  CLIMBABLE,
  WATER_STILL,
  WATER_FLOWING,
  LAVA,
  HAZARD,
  DOOR_WOOD_CLOSED,
  DOOR_WOOD_OPEN,
  DOOR_IRON_CLOSED,
  GATE_CLOSED,
  GATE_OPEN,
  TRAPDOOR_CLOSED,
  TRAPDOOR_OPEN,
  SCAFFOLDING,
  PORTAL_AVOID;

  private static final CellKind[] VALUES = values();

  public static CellKind fromOrdinal(int ordinal) {
    if (ordinal < 0 || ordinal >= VALUES.length) {
      return AIR_PASSABLE;
    }
    return VALUES[ordinal];
  }

  public boolean isDoorOrGate() {
    return switch (this) {
      case DOOR_WOOD_CLOSED,
          DOOR_WOOD_OPEN,
          DOOR_IRON_CLOSED,
          GATE_CLOSED,
          GATE_OPEN,
          TRAPDOOR_CLOSED,
          TRAPDOOR_OPEN -> true;
      default -> false;
    };
  }

  public boolean isClosedPassage() {
    return switch (this) {
      case DOOR_WOOD_CLOSED, DOOR_IRON_CLOSED, GATE_CLOSED, TRAPDOOR_CLOSED -> true;
      default -> false;
    };
  }

  public boolean isFluid() {
    return this == WATER_STILL || this == WATER_FLOWING || this == LAVA;
  }

  public boolean isWater() {
    return this == WATER_STILL || this == WATER_FLOWING;
  }

  public boolean isClimbable() {
    return this == CLIMBABLE || this == SCAFFOLDING;
  }

  public boolean isHazardous() {
    return this == LAVA || this == HAZARD || this == PORTAL_AVOID;
  }

  public boolean isSolid() {
    return this == SOLID_FULL || this == SOLID_PARTIAL;
  }
}
