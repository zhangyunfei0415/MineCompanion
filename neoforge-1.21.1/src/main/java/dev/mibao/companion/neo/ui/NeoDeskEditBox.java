package dev.mibao.companion.neo.ui;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * Theme-adaptive text input for MC 1.21.1 with {@code dropShadow = false} across text, selection,
 * placeholder, and caret so numerals and text stay razor-sharp under light themes.
 */
public final class NeoDeskEditBox extends EditBox {
  private final Font boxFont;
  private final Supplier<NeoUiTheme> themeSupplier;
  private String placeholder = "";
  private boolean dirty;
  private boolean masked;
  private int viewOffset;
  private int clipTop = -1, clipBottom = -1;

  public NeoDeskEditBox(
      Font font,
      int x,
      int y,
      int width,
      int height,
      Component message,
      Supplier<NeoUiTheme> themeSupplier) {
    super(font, x, y, width, height, message);
    this.boxFont = font;
    this.themeSupplier = Objects.requireNonNull(themeSupplier, "themeSupplier");
    setBordered(false);
    setTextShadow(false);
  }

  public NeoDeskEditBox placeholder(String text) {
    this.placeholder = text == null ? "" : text;
    return this;
  }

  public NeoDeskEditBox dirty(boolean dirty) {
    this.dirty = dirty;
    return this;
  }

  public NeoDeskEditBox masked(boolean masked) {
    this.masked = masked;
    return this;
  }

  public NeoDeskEditBox clip(int top, int bottom) {
    this.clipTop = top;
    this.clipBottom = bottom;
    return this;
  }

  @Override
  public void setFormatter(BiFunction<String, Integer, FormattedCharSequence> formatter) {
    this.masked = true;
    super.setFormatter(formatter);
  }

  private boolean inClip(double my) {
    return clipBottom <= clipTop || (my >= clipTop && my <= clipBottom);
  }

  @Override
  public boolean isMouseOver(double mx, double my) {
    return inClip(my) && super.isMouseOver(mx, my);
  }

  @Override
  protected boolean clicked(double mx, double my) {
    return inClip(my) && super.clicked(mx, my);
  }

  @Override
  public void onClick(double mx, double my) {
    int ox = getX(), ow = getWidth();
    int padX = ow > 20 ? 6 : 2;
    setX(ox + padX);
    setWidth(Math.max(8, ow - padX * 2));
    try {
      super.onClick(mx, my);
    } finally {
      setX(ox);
      setWidth(ow);
    }
  }

  @Override
  public void renderWidget(GuiGraphics g, int mx, int my, float delta) {
    if (!visible) return;
    NeoUiTheme t = themeSupplier.get();
    setTextColor(t.text());
    setTextColorUneditable(t.textMuted());

    int ox = getX(), oy = getY(), ow = getWidth(), oh = getHeight();
    boolean hovered = active && isHovered() && inClip(my);
    int fill = isFocused() ? t.cardBg() : hovered ? t.cardHover() : t.inputBg();
    int border =
        dirty
            ? t.warning()
            : isFocused() ? t.accent() : hovered ? t.borderStrong() : t.border();
    NeoUiDraw.fillRounded(g, ox, oy, ow, oh, fill, border);
    if (oh >= 8 && (dirty || isFocused())) {
      g.fill(ox, oy + 3, ox + 2, oy + oh - 3, dirty ? t.warning() : t.accent());
    }

    int padX = ow > 20 ? 6 : 2;
    int padY = Math.max(2, (oh - 8) / 2);
    int innerW = Math.max(8, ow - padX * 2);

    String raw = getValue();
    String fullDisplay = masked ? "•".repeat(raw.length()) : raw;

    if (fullDisplay.isEmpty() && !placeholder.isEmpty()) {
      String hint = boxFont.plainSubstrByWidth(placeholder, innerW);
      g.drawString(boxFont, hint, ox + padX, oy + padY, t.textMuted(), false);
    }

    int len = fullDisplay.length();
    int cursor = Math.max(0, Math.min(getCursorPosition(), len));
    viewOffset = Math.max(0, Math.min(viewOffset, len));
    if (cursor < viewOffset) viewOffset = cursor;
    while (viewOffset < cursor
        && boxFont.width(fullDisplay.substring(viewOffset, cursor)) > innerW - 2) {
      viewOffset++;
    }

    String visibleText = boxFont.plainSubstrByWidth(fullDisplay.substring(viewOffset), innerW);
    int textX = ox + padX;
    int textY = oy + padY;

    if (isFocused()) {
      String highlighted = getHighlighted();
      if (highlighted != null && !highlighted.isEmpty()) {
        int selLen = highlighted.length();
        int selStart = -1;
        int selEnd = -1;
        if (cursor + selLen <= raw.length()
            && raw.regionMatches(cursor, highlighted, 0, selLen)) {
          selStart = cursor;
          selEnd = cursor + selLen;
        } else if (cursor >= selLen
            && raw.regionMatches(cursor - selLen, highlighted, 0, selLen)) {
          selStart = cursor - selLen;
          selEnd = cursor;
        }
        if (selStart >= 0 && selEnd > selStart) {
          int drawStart = Math.max(viewOffset, selStart);
          int drawEnd = Math.min(viewOffset + visibleText.length(), selEnd);
          if (drawEnd > drawStart) {
            int sx0 = textX + boxFont.width(fullDisplay.substring(viewOffset, drawStart));
            int sx1 = textX + boxFont.width(fullDisplay.substring(viewOffset, drawEnd));
            g.fill(
                sx0,
                textY - 1,
                Math.min(ox + padX + innerW, sx1),
                textY + 9,
                NeoUiTheme.withAlpha(t.accent(), t.light() ? 68 : 88));
          }
        }
      }
    }

    if (!visibleText.isEmpty()) {
      int textColor = this.active ? t.text() : t.textMuted();
      g.drawString(boxFont, visibleText, textX, textY, textColor, false);
    }

    if (isFocused() && this.active && ((System.currentTimeMillis() / 500L) & 1L) == 0L) {
      int cx = textX + boxFont.width(fullDisplay.substring(viewOffset, Math.min(len, cursor)));
      if (cx >= textX && cx <= ox + padX + innerW + 1) {
        g.fill(cx, textY - 1, cx + 1, textY + 9, t.accent());
      }
    }
  }
}
