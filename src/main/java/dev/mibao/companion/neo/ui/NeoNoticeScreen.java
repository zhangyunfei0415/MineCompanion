package dev.mibao.companion.neo.ui;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/** Scrollable full-text notice viewer themed with G4Neon surfaces for NeoForge 1.21.1. */
public final class NeoNoticeScreen extends Screen
    implements dev.mibao.companion.Panel.ManagedScreen {
  private final Screen parent;
  private final String text;
  private final Supplier<NeoUiTheme> themeSupplier;
  private List<FormattedCharSequence> lines = List.of();
  private int scroll;

  public NeoNoticeScreen(Screen parent, String text, Supplier<NeoUiTheme> themeSupplier) {
    super(Component.literal("伙伴消息"));
    this.parent = parent;
    this.text = text == null ? "" : text;
    this.themeSupplier = Objects.requireNonNull(themeSupplier, "themeSupplier");
  }

  @Override
  protected void init() {
    lines = font.split(Component.literal(text), Math.max(80, width - 56));
    addRenderableWidget(
        new NeoDeskButton("返回面板", 20, height - 30, 110, 22, this::onClose, themeSupplier));
    addRenderableWidget(
        new NeoDeskButton(
                "复制全文",
                138,
                height - 30,
                96,
                22,
                () -> minecraft.keyboardHandler.setClipboard(text),
                themeSupplier)
            .variant(NeoDeskButton.Variant.PRIMARY));
  }

  @Override
  public boolean mouseScrolled(double mx, double my, double scrollX, double scrollY) {
    int maxLines = Math.max(1, (height - 96) / 12);
    scroll =
        Math.max(0, Math.min(Math.max(0, lines.size() - maxLines), scroll - (int) (scrollY * 3)));
    return true;
  }

  @Override
  public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float partial) {}

  @Override
  public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float partial) {
    NeoUiTheme t = themeSupplier.get();
    g.fill(0, 0, width, height, t.backdrop());
    NeoUiDraw.fillRounded(g, 12, 10, width - 24, height - 20, t.windowBg(), t.border());
    NeoUiDraw.fillAuroraBar(g, 13, 11, width - 26, 2, t);
    g.text(font, "伙伴详情与全文查看 · 滚轮翻阅", 22, 20, t.accent(), false);

    int cardY = 38;
    int cardH = Math.max(40, height - 76);
    NeoUiDraw.fillCard(g, 18, cardY, width - 36, cardH, t);
    g.enableScissor(22, cardY + 6, width - 28, cardY + cardH - 6);
    for (int i = scroll;
        i < lines.size() && cardY + 8 + (i - scroll) * 12 < cardY + cardH - 6;
        i++) {
      g.text(font, lines.get(i), 26, cardY + 8 + (i - scroll) * 12, t.text(), false);
    }
    g.disableScissor();

    int maxLines = Math.max(1, (cardH - 14) / 12);
    int maxScroll = Math.max(0, lines.size() - maxLines);
    if (maxScroll > 0) {
      NeoUiDraw.drawScrollbar(
          g, width - 25, cardY + 6, cardH - 12, scroll, maxScroll, maxLines, false, t);
    }

    super.extractRenderState(g, mx, my, partial);
  }

  @Override
  public boolean isPauseScreen() {
    return false;
  }

  @Override
  public void onClose() {
    minecraft.gui.setScreen(parent);
  }
}
