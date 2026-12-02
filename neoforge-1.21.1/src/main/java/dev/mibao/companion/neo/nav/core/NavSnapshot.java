package dev.mibao.companion.neo.nav.core;

/**
 * Immutable read-only world voxel snapshot used by {@link NavPlanner} and {@link NavMoveModel}.
 *
 * <p>Packed 16-bit cell encoding:
 * <ul>
 *   <li>Bits  0..4  (5 bits): {@link CellKind#ordinal()}
 *   <li>Bits  5..10 (6 bits): {@code surfaceTopQ} in {@code 1/32}-block increments ({@code 0..48} =
 *       {@code 0.0..1.5}, {@code 63} = none)
 *   <li>Bit  11: {@link #BIT_STANDABLE}
 *   <li>Bit  12: {@link #BIT_HEAD_CLEAR}
 *   <li>Bit  13: {@link #BIT_CLIMB_SUPPORT}
 *   <li>Bit  14: {@link #BIT_IRON_TRIGGER}
 *   <li>Bit  15: {@link #BIT_UNSAFE_BELOW}
 * </ul>
 */
public interface NavSnapshot {
  int KIND_MASK = 0x1F;
  int SURFACE_SHIFT = 5;
  int SURFACE_MASK = 0x3F;
  int SURFACE_NONE = 63;

  int BIT_STANDABLE = 1 << 11;
  int BIT_HEAD_CLEAR = 1 << 12;
  int BIT_CLIMB_SUPPORT = 1 << 13;
  int BIT_IRON_TRIGGER = 1 << 14;
  int BIT_UNSAFE_BELOW = 1 << 15;

  short DEFAULT_AIR_CELL =
      (short) ((SURFACE_NONE << SURFACE_SHIFT) | BIT_HEAD_CLEAR);

  static short encodeCell(CellKind kind, int surfaceTopQ, int flags) {
    int k = (kind == null ? CellKind.AIR_PASSABLE : kind).ordinal() & KIND_MASK;
    int q = Math.max(0, Math.min(SURFACE_NONE, surfaceTopQ)) & SURFACE_MASK;
    int f = flags & (BIT_STANDABLE | BIT_HEAD_CLEAR | BIT_CLIMB_SUPPORT | BIT_IRON_TRIGGER | BIT_UNSAFE_BELOW);
    return (short) (k | (q << SURFACE_SHIFT) | f);
  }

  static CellKind decodeKind(short encoded) {
    return CellKind.fromOrdinal(encoded & KIND_MASK);
  }

  static int decodeSurfaceTopQ(short encoded) {
    return (encoded >>> SURFACE_SHIFT) & SURFACE_MASK;
  }

  static double decodeSurfaceTop(short encoded) {
    int q = decodeSurfaceTopQ(encoded);
    return q == SURFACE_NONE ? Double.NaN : q / 32.0;
  }

  static boolean hasFlag(short encoded, int bit) {
    return ((encoded & 0xFFFF) & bit) != 0;
  }

  int minY();

  int maxY();

  int borderMinX();

  int borderMaxX();

  int borderMinZ();

  int borderMaxZ();

  default boolean isWithinWorldBorder(int x, int z) {
    return x >= borderMinX() && x <= borderMaxX() && z >= borderMinZ() && z <= borderMaxZ();
  }

  boolean isChunkLoaded(int cx, int cz);

  default boolean isPosLoaded(int x, int z) {
    return isChunkLoaded(x >> 4, z >> 4);
  }

  short encodedCell(int x, int y, int z);

  default CellKind cellKind(int x, int y, int z) {
    return decodeKind(encodedCell(x, y, z));
  }

  default int surfaceTopQ(int x, int y, int z) {
    return decodeSurfaceTopQ(encodedCell(x, y, z));
  }

  default double surfaceTop(int x, int y, int z) {
    return decodeSurfaceTop(encodedCell(x, y, z));
  }

  default boolean isStandable(int x, int y, int z) {
    return hasFlag(encodedCell(x, y, z), BIT_STANDABLE);
  }

  default boolean isHeadClear(int x, int y, int z) {
    return hasFlag(encodedCell(x, y, z), BIT_HEAD_CLEAR);
  }

  default boolean hasClimbSupport(int x, int y, int z) {
    return hasFlag(encodedCell(x, y, z), BIT_CLIMB_SUPPORT);
  }

  default boolean hasIronTrigger(int x, int y, int z) {
    return hasFlag(encodedCell(x, y, z), BIT_IRON_TRIGGER);
  }

  default boolean isUnsafeBelow(int x, int y, int z) {
    return hasFlag(encodedCell(x, y, z), BIT_UNSAFE_BELOW);
  }
}
