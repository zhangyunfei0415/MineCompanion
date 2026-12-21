package dev.mibao.companion;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** World overlay preview. Dragging only changes local drafts until Save is clicked. */
public final class HudLayoutEditor extends Screen implements Panel.ManagedScreen {
  private final Screen parent;
  private HudPlacement placement;
  private int avatarX, avatarY, size;
  private int drag;
  private double dx, dy;

  public HudLayoutEditor(Screen parent) {
    super(Component.literal("观看布局"));
    this.parent = parent;
    placement = HudPlacement.current();
    avatarX = Store.config.avatarX;
    avatarY = Store.config.avatarY;
    size = Store.config.avatarSize;
  }

  @Override
  protected void init() {
    addRenderableWidget(
        new DeskButton(
            "保存布局",
            8,
            height - 28,
            85,
            () -> {
              placement.save();
              Store.config.avatarX = avatarX;
              Store.config.avatarY = avatarY;
              Store.config.avatarSize = size;
              Store.save();
              minecraft.gui.setScreen(parent);
            }));
    addRenderableWidget(
        new DeskButton(
            "复位预览",
            99,
            height - 28,
            85,
            () -> {
              placement = HudPlacement.DEFAULT;
              avatarX = avatarY = -1;
              size = 68;
            }));
    addRenderableWidget(
        new DeskButton("取消", 190, height - 28, 60, () -> minecraft.gui.setScreen(parent)));
    String[] labels = {"左上", "右上", "小地图下", "左下", "右下"};
    String[] anchors = {"TOP_LEFT", "TOP_RIGHT", "UNDER_MINIMAP", "BOTTOM_LEFT", "BOTTOM_RIGHT"};
    int buttonWidth = Math.min(80, Math.max(38, (width - 24) / labels.length - 4));
    for (int i = 0; i < labels.length; i++) {
      String anchor = anchors[i];
      addRenderableWidget(new DeskButton(labels[i], 8 + i * (buttonWidth + 4),
          height - 51, buttonWidth, () -> {
            placement = new HudPlacement(anchor, -1, "UNDER_MINIMAP".equals(anchor) ? 112 : 42,
                placement.width(), placement.percent());
          }));
    }
  }

  private OverlayLayout.Rect side() {
    int bottom = Hud.layout(width, height).hudBottom();
    int h = Store.config.processDetailed ? 235 : 85;
    return placement.bounds(width, bottom, Math.min(h, placement.heightBudget(bottom)));
  }

  private OverlayLayout.Rect avatar() {
    return new OverlayLayout.Rect(
        avatarX < 0 ? 8 : Rules.bounded(avatarX, 0, Math.max(0, width - size)),
        avatarY < 0 ? 36 : Rules.bounded(avatarY, 0, Math.max(0, Hud.layout(width, height).hudBottom() - size - 14)),
        size,
        size);
  }

  private boolean inside(OverlayLayout.Rect r, double x, double y) {
    return GuiGeometry.inside(x, y, r.x(), r.y(), r.width(), r.height());
  }

  @Override
  public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float partial) {}

  @Override
  public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float dt) {
    UiTheme t = UiTheme.current();
    g.fill(0, 0, width, height, t.backdrop());
    g.text(font, "拖动侧栏或头像 · 滚轮缩放 · Shift + 滚轮调宽", 12, 12, t.text(), false);
    var s = side();
    UiDraw.fillRounded(g, s.x(), s.y(), s.width(), s.height(), t.hudBg(Store.config.hudOpacity), t.border());
    UiDraw.fillHGradient(g, s.x() + 1, s.y(), s.width() - 2, 2, t.accent(), t.accentAlt());
    g.fill(s.x(), s.y() + 3, s.x() + 3, s.bottom() - 3, t.accent());
    g.pose().pushMatrix();
    g.pose().translate(s.x(), s.y());
    g.pose().scale(placement.scale(), placement.scale());
    g.text(font, "当前任务 / 实际动作", 9, 10, t.text(), false);
    g.text(font, "缩放 " + placement.percent() + "% · 宽 " + placement.width(), 9, 28, t.textSecondary(), false);
    g.pose().popMatrix();
    var a = avatar();
    UiDraw.fillRounded(
        g, a.x(), a.y(), a.width(), a.height(), UiTheme.withAlpha(t.accentAlt(), 180), t.accent());
    g.text(font, "伙伴形象", a.x() + 5, a.y() + size / 2, t.text(), false);
    UiDraw.fillRounded(
        g, 8, height - 78, width - 16, 18, UiTheme.withAlpha(t.cardBg(), 180), t.border());
    g.text(font, "底部对话与快捷栏保留区", 14, height - 73, t.textSecondary(), false);
    super.extractRenderState(g, mx, my, dt);
  }

  @Override
  public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean isDoubleClick) {
    double x = event.x(), y = event.y();
    int button = event.button();
    if (super.mouseClicked(event, isDoubleClick)) return true;
    if (button != 0) return false;
    var a = avatar();
    var s = side();
    if (inside(a, x, y)) {
      drag = 2;
      dx = x - a.x();
      dy = y - a.y();
      return true;
    }
    if (inside(s, x, y)) {
      drag = 1;
      dx = x - s.x();
      dy = y - s.y();
      return true;
    }
    return false;
  }

  @Override
  public boolean mouseDragged(net.minecraft.client.input.MouseButtonEvent event, double vx, double vy) {
    double x = event.x(), y = event.y();
    int button = event.button();
    if (button != 0 || drag == 0) return false;
    if (drag == 1) {
      var rect = side();
      placement = new HudPlacement("CUSTOM",
          HudPlacement.snap((int) (x - dx), Math.max(0, width - rect.width() - 4)),
          HudPlacement.snap((int) (y - dy), Math.max(0, Hud.layout(width, height).hudBottom() - rect.height() - 4)),
          placement.width(), placement.percent());
    } else {
      avatarX = HudPlacement.snap((int) (x - dx), Math.max(0, width - size));
      avatarY = HudPlacement.snap((int) (y - dy), Math.max(0, Hud.layout(width, height).hudBottom() - size - 14));
    }
    return true;
  }

  @Override
  public boolean mouseReleased(net.minecraft.client.input.MouseButtonEvent event) {
    drag = 0;
    return super.mouseReleased(event);
  }

  @Override
  public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
    int step = scrollY > 0 ? 1 : scrollY < 0 ? -1 : 0;
    if (inside(avatar(), x, y)) size = Rules.bounded(size + step * 4, 32, 100);
    else if (inside(side(), x, y)) {
      boolean shift = net.minecraft.client.Minecraft.getInstance().hasShiftDown();
      int w = shift ? Rules.bounded(placement.width() + step * 8, 110, 300) : placement.width();
      int scale = shift ? placement.percent() : Rules.bounded(placement.percent() + step * 5, 60, 160);
      placement = new HudPlacement(placement.anchor(), placement.offsetX(), placement.offsetY(), w, scale);
    } else return super.mouseScrolled(x, y, scrollX, scrollY);
    return true;
  }

  @Override
  public void onClose() {
    minecraft.gui.setScreen(parent);
  }

  @Override
  public boolean isPauseScreen() {
    return false;
  }
}
