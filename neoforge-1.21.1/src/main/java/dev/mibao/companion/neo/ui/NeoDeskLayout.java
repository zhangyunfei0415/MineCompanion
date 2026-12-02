package dev.mibao.companion.neo.ui;

/** Logical GUI layout geometry, independent of framebuffer resolution. */
public record NeoDeskLayout(int nav, int left, int width, int top, int bottom) {
  public static NeoDeskLayout of(int width, int height) {
    int nav = width >= 560 ? 116 : 86;
    return new NeoDeskLayout(
        nav, nav + 16, Math.max(160, width - nav - 32), 70, Math.max(100, height - 34));
  }

  public int columns() {
    return width >= 310 ? 2 : 1;
  }

  public int columnWidth() {
    return columns() == 2 ? (width - 8) / 2 : width;
  }
}
