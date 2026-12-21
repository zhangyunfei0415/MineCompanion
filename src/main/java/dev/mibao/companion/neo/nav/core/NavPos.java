package dev.mibao.companion.neo.nav.core;

/**
 * 64-bit packed integer voxel coordinate using a 21/22/21 bit layout:
 * <ul>
 *   <li>Bits 43..63 (21 bits signed): X in [{@link #MIN_X}, {@link #MAX_X}]
 *   <li>Bits 22..42 (21 bits signed): Z in [{@link #MIN_Z}, {@link #MAX_Z}]
 *   <li>Bits  0..21 (22 bits signed): Y in [{@link #MIN_Y}, {@link #MAX_Y}]
 * </ul>
 */
public final class NavPos {
  public static final int X_BITS = 21;
  public static final int Y_BITS = 22;
  public static final int Z_BITS = 21;

  public static final int MIN_X = -(1 << (X_BITS - 1));
  public static final int MAX_X = (1 << (X_BITS - 1)) - 1;
  public static final int MIN_Y = -(1 << (Y_BITS - 1));
  public static final int MAX_Y = (1 << (Y_BITS - 1)) - 1;
  public static final int MIN_Z = -(1 << (Z_BITS - 1));
  public static final int MAX_Z = (1 << (Z_BITS - 1)) - 1;

  private static final long X_MASK = (1L << X_BITS) - 1L;
  private static final long Y_MASK = (1L << Y_BITS) - 1L;
  private static final long Z_MASK = (1L << Z_BITS) - 1L;

  private static final int Z_SHIFT = Y_BITS;
  private static final int X_SHIFT = Y_BITS + Z_BITS;

  private static final double SQRT_2 = Math.sqrt(2.0);

  private NavPos() {}

  public static boolean isRepresentable(int x, int y, int z) {
    return x >= MIN_X && x <= MAX_X && y >= MIN_Y && y <= MAX_Y && z >= MIN_Z && z <= MAX_Z;
  }

  public static long pack(int x, int y, int z) {
    if (!isRepresentable(x, y, z)) {
      throw new IllegalArgumentException(
          "Coordinates out of 21/22/21 packed range: (" + x + ", " + y + ", " + z + ")");
    }
    return (((long) x & X_MASK) << X_SHIFT)
        | (((long) z & Z_MASK) << Z_SHIFT)
        | ((long) y & Y_MASK);
  }

  public static int x(long key) {
    return (int) (key >> X_SHIFT);
  }

  public static int y(long key) {
    return (int) ((key << (64 - Y_BITS)) >> (64 - Y_BITS));
  }

  public static int z(long key) {
    return (int) ((key << X_BITS) >> X_SHIFT);
  }

  public static long offset(long key, int dx, int dy, int dz) {
    return pack(x(key) + dx, y(key) + dy, z(key) + dz);
  }

  public static long chunkKey(int cx, int cz) {
    return (((long) cx) << 32) | (cz & 0xFFFF_FFFFL);
  }

  public static int chunkX(long chunkKey) {
    return (int) (chunkKey >> 32);
  }

  public static int chunkZ(long chunkKey) {
    return (int) chunkKey;
  }

  public static double distanceSq(long a, long b) {
    return distanceSq(x(a), y(a), z(a), x(b), y(b), z(b));
  }

  public static double distanceSq(int ax, int ay, int az, int bx, int by, int bz) {
    double dx = (double) ax - bx;
    double dy = (double) ay - by;
    double dz = (double) az - bz;
    return dx * dx + dy * dy + dz * dz;
  }

  public static double distance(long a, long b) {
    return Math.sqrt(distanceSq(a, b));
  }

  public static double horizontalDistanceSq(long a, long b) {
    double dx = (double) x(a) - x(b);
    double dz = (double) z(a) - z(b);
    return dx * dx + dz * dz;
  }

  public static int manhattan(long a, long b) {
    return Math.abs(x(a) - x(b)) + Math.abs(y(a) - y(b)) + Math.abs(z(a) - z(b));
  }

  public static double octileXZ(int dx, int dz) {
    double adx = Math.abs((double) dx);
    double adz = Math.abs((double) dz);
    double min = Math.min(adx, adz);
    double max = Math.max(adx, adz);
    return (max - min) + SQRT_2 * min;
  }

  public static double octileXZ(long a, long b) {
    return octileXZ(x(a) - x(b), z(a) - z(b));
  }

  public static String format(long key) {
    return "(" + x(key) + ", " + y(key) + ", " + z(key) + ")";
  }
}
