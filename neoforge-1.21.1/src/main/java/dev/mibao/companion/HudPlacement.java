package dev.mibao.companion;

/** Sidebar geometry in GUI units, shared by the editor and both runtime overlays. */
public record HudPlacement(String anchor, int offsetX, int offsetY, int width, int percent) {
  public static final HudPlacement DEFAULT = new HudPlacement("TOP_RIGHT", -1, 42, 190, 100);

  public static HudPlacement current() {
    var c = Store.config;
    return new HudPlacement(
        c.hudAnchor == null || c.hudAnchor.isBlank() ? (c.hudLeft ? "TOP_LEFT" : "TOP_RIGHT") : c.hudAnchor,
        c.hudX, c.hudY, c.hudWidth, c.hudScale);
  }

  public void save() {
    var c = Store.config;
    c.hudAnchor = anchor;
    c.hudX = offsetX;
    c.hudY = offsetY;
    c.hudWidth = width;
    c.hudScale = percent;
    c.hudLeft = anchor.endsWith("LEFT");
  }

  public float scale() {
    return clamp(percent, 60, 160) / 100f;
  }

  public int contentWidth(int screenWidth) {
    return Math.max(1, Math.min(clamp(width, 110, 300), (int) ((screenWidth - 16) / scale())));
  }

  public int heightBudget(int bottom) {
    int top = anchor.startsWith("BOTTOM") ? 8 : clamp(offsetY, 8, Math.max(8, bottom - Math.round(80 * scale())));
    return Math.max(1, (int) ((bottom - top - 4) / scale()));
  }

  public OverlayLayout.Rect bounds(int screenWidth, int bottom, int contentHeight) {
    int w = Math.round(contentWidth(screenWidth) * scale());
    int h = Math.round(contentHeight * scale());
    int x = anchor.endsWith("RIGHT") || anchor.equals("UNDER_MINIMAP")
        ? screenWidth - w - 8 : anchor.equals("CUSTOM") ? offsetX : 8;
    int maxY = Math.max(0, bottom - h - 4);
    int y = anchor.startsWith("BOTTOM") ? maxY
        : clamp(offsetY, 0, Math.max(0, bottom - Math.round(80 * scale())));
    return new OverlayLayout.Rect(clamp(x, 0, Math.max(0, screenWidth - w - 4)),
        clamp(y, 0, maxY), w, h);
  }

  public static int snap(int v, int max) {
    int value = clamp(v, 0, Math.max(0, max));
    if (value < 6) return 0;
    return max - value < 6 ? max : value;
  }

  private static int clamp(int value, int min, int max) {
    return Math.min(max, Math.max(min, value));
  }
}
