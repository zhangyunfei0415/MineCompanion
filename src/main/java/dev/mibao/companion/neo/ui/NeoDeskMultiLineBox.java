package dev.mibao.companion.neo.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.AbstractTextAreaWidget;
import net.minecraft.client.gui.components.MultilineTextField;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.StringUtil;

/**
 * Theme-adaptive scrollable multi-line text editor for NeoForge 1.21.1 wrapping {@link
 * MultilineTextField}. Preserves Astra P1 fixes: {@code selAnchor} selection tracking, {@code
 * boxFont.getSplitter().splitLines(...)}, explicit right-edge scrollbar hit/drag, 4-arg {@code
 * mouseScrolled} with top/bottom wheel fallthrough, and {@code visible && isFocused()} key guard.
 */
public final class NeoDeskMultiLineBox extends AbstractTextAreaWidget {
  private final Font boxFont;
  private final Component placeholder;
  private final MultilineTextField textField;
  private final Supplier<NeoUiTheme> themeSupplier;
  private boolean dirty;
  private int clipTop = -1, clipBottom = -1;
  private int frame;
  private int selAnchor = -1;
  private boolean draggingBar = false;
  private int dragBarStartY = 0;
  private double dragBarStartScroll = 0.0;

  public NeoDeskMultiLineBox(
      Font font,
      int x,
      int y,
      int width,
      int height,
      Component placeholder,
      Component message,
      Supplier<NeoUiTheme> themeSupplier) {
    super(x, y, width, height, message, AbstractScrollArea.defaultSettings(font.lineHeight));
    this.boxFont = font;
    this.placeholder = placeholder == null ? Component.empty() : placeholder;
    this.themeSupplier = Objects.requireNonNull(themeSupplier, "themeSupplier");
    int innerW = Math.max(20, width - totalInnerPadding() - 6);
    this.textField = new MultilineTextField(font, innerW);
    this.textField.setCursorListener(this::scrollToCursor);
  }

  public NeoDeskMultiLineBox dirty(boolean dirty) {
    this.dirty = dirty;
    return this;
  }

  public NeoDeskMultiLineBox clip(int top, int bottom) {
    this.clipTop = top;
    this.clipBottom = bottom;
    return this;
  }

  public void setCharacterLimit(int limit) {
    textField.setCharacterLimit(Math.max(1, limit));
  }

  public void setValueListener(Consumer<String> listener) {
    textField.setValueListener(listener);
  }

  public void setValue(String value) {
    textField.setValue(value == null ? "" : value);
    selAnchor = textField.cursor();
  }

  public String getValue() {
    return textField.value();
  }

  public void tick() {
    frame++;
  }

  private boolean inClip(double my) {
    return clipBottom <= clipTop || (my >= clipTop && my <= clipBottom);
  }

  @Override
  public boolean isMouseOver(double mx, double my) {
    return inClip(my) && super.isMouseOver(mx, my);
  }

  private boolean withinContentPoint(double mx, double my) {
    return mx >= getInnerLeft()
        && mx < getInnerLeft() + getWidth() - totalInnerPadding()
        && my >= getInnerTop()
        && my < getInnerTop() + getHeight() - totalInnerPadding();
  }

  @Override
  public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
    double mx = event.x(), my = event.y();
    int button = event.button();
    if (!visible || !inClip(my)) return false;
    int sbLeft = getX() + getWidth() - 8;
    int sbRight = getX() + getWidth();
    if (scrollable()
        && button == 0
        && mx >= sbLeft
        && mx <= sbRight
        && my >= getY()
        && my <= getY() + getHeight()) {
      draggingBar = true;
      dragBarStartY = (int) my;
      dragBarStartScroll = scrollAmount();
      setFocused(true);
      return true;
    }
    if (super.mouseClicked(event, doubleClick)) {
      if (withinContentPoint(mx, my) && button == 0) {
        boolean shift = Minecraft.getInstance().hasShiftDown();
        if (shift && selAnchor < 0) selAnchor = textField.cursor();
        textField.setSelecting(shift);
        seekCursorScreen(mx, my);
        if (!shift) selAnchor = textField.cursor();
      }
      return true;
    }
    return false;
  }

  @Override
  public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
    double mx = event.x(), my = event.y();
    int button = event.button();
    if (button == 0 && draggingBar) {
      int ms = Math.max(1, maxScrollAmount());
      int trackH = Math.max(12, getHeight() - 6);
      int viewH = Math.max(1, getHeight() - totalInnerPadding());
      int thumbH =
          Math.max(12, Math.min(trackH, (int) ((long) trackH * viewH / Math.max(1L, viewH + ms))));
      int travel = Math.max(1, trackH - thumbH);
      double next = dragBarStartScroll + (my - dragBarStartY) * ms / (double) travel;
      setScrollAmount(Math.max(0.0, Math.min(ms, next)));
      return true;
    }
    if (super.mouseDragged(event, dx, dy)) return true;
    if (visible && isFocused() && withinContentPoint(mx, my) && button == 0) {
      if (selAnchor < 0) selAnchor = textField.cursor();
      textField.setSelecting(true);
      seekCursorScreen(mx, my);
      textField.setSelecting(Minecraft.getInstance().hasShiftDown());
      return true;
    }
    return false;
  }

  @Override
  public boolean mouseReleased(MouseButtonEvent event) {
    if (event.button() == 0 && draggingBar) {
      draggingBar = false;
      return true;
    }
    return super.mouseReleased(event);
  }

  @Override
  public boolean mouseScrolled(double mx, double my, double scrollX, double scrollY) {
    if (!inClip(my) || !isMouseOver(mx, my) || !scrollable()) return false;
    return super.mouseScrolled(mx, my, scrollX, scrollY);
  }

  public boolean tryScrollInside(double mx, double my, double scrollX, double scrollY) {
    if (!visible || !inClip(my) || !isMouseOver(mx, my) || !scrollable()) return false;
    if (scrollY > 0 && scrollAmount() <= 0.001) return false;
    if (scrollY < 0 && scrollAmount() >= maxScrollAmount() - 0.001) return false;
    return super.mouseScrolled(mx, my, scrollX, scrollY);
  }

  @Override
  public boolean keyPressed(KeyEvent event) {
    if (!visible || !isFocused()) return false;
    boolean shift = Minecraft.getInstance().hasShiftDown();
    if (shift && selAnchor < 0) selAnchor = textField.cursor();
    if (event.key() == 65 && Minecraft.getInstance().hasControlDown()) {
      selAnchor = 0;
    }
    boolean handled = textField.keyPressed(event);
    if (!textField.hasSelection()) {
      selAnchor = textField.cursor();
    }
    return handled;
  }

  @Override
  public boolean charTyped(CharacterEvent event) {
    if (visible && isFocused() && event.isAllowedChatCharacter()) {
      textField.insertText(event.codepointAsString());
      selAnchor = textField.cursor();
      return true;
    }
    return false;
  }

  @Override
  protected void extractBackground(GuiGraphicsExtractor g) {
    NeoUiTheme t = themeSupplier.get();
    int fill = isFocused() ? t.cardBg() : isHovered() ? t.cardHover() : t.inputBg();
    int border =
        dirty
            ? t.warning()
            : isFocused() ? t.accent() : isHovered() ? t.borderStrong() : t.border();
    NeoUiDraw.fillRounded(g, getX(), getY(), getWidth(), getHeight(), fill, border);
    if (getHeight() >= 8 && (dirty || isFocused())) {
      g.fill(
          getX(),
          getY() + 3,
          getX() + 2,
          getY() + getHeight() - 3,
          dirty ? t.warning() : t.accent());
    }
  }

  @Override
  protected void extractBorder(GuiGraphicsExtractor g, int x, int y, int w, int h) {
    // Border already rendered cleanly inside extractBackground.
  }

  @Override
  protected void extractDecorations(GuiGraphicsExtractor g) {
    if (scrollable()) {
      NeoUiTheme t = themeSupplier.get();
      int maxScr = Math.max(1, maxScrollAmount());
      int viewH = Math.max(1, getHeight() - totalInnerPadding());
      NeoUiDraw.drawScrollbar(
          g,
          getX() + getWidth() - 6,
          getY() + 3,
          Math.max(12, getHeight() - 6),
          (int) Math.round(scrollAmount()),
          maxScr,
          viewH,
          isHovered() || draggingBar,
          t);
    }
  }

  private record ViewLine(int begin, int end) {}

  private List<ViewLine> computeLines(String value) {
    int maxW = Math.max(20, getWidth() - totalInnerPadding() - 6);
    var out = new ArrayList<ViewLine>();
    if (value.isEmpty()) {
      out.add(new ViewLine(0, 0));
      return out;
    }
    boxFont
        .getSplitter()
        .splitLines(
            value,
            maxW,
            Style.EMPTY,
            true,
            (style, start, end) -> out.add(new ViewLine(start, end)));
    if (value.endsWith("\n")) {
      out.add(new ViewLine(value.length(), value.length()));
    }
    return out;
  }

  @Override
  protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
    NeoUiTheme t = themeSupplier.get();
    String value = textField.value();
    int pad = innerPadding();
    int startX = getX() + pad + 2;
    int lineY = getY() + pad;

    if (value.isEmpty() && !isFocused()) {
      int maxW = Math.max(20, getWidth() - totalInnerPadding() - 6);
      for (var wrapped : boxFont.split(placeholder, maxW)) {
        if (withinContentAreaTopBottom(lineY, lineY + boxFont.lineHeight)) {
          g.text(boxFont, wrapped, startX, lineY, t.textMuted(), false);
        }
        lineY += boxFont.lineHeight;
      }
      return;
    }

    int cursor = textField.cursor();
    boolean focused = isFocused();
    boolean showCursor = focused && (frame / 6) % 2 == 0;
    int selStartIdx = -1;
    int selEndIdx = -1;
    if (textField.hasSelection()) {
      if (selAnchor >= 0) {
        int clampedAnchor = Math.max(0, Math.min(value.length(), selAnchor));
        int a = Math.min(cursor, clampedAnchor);
        int b = Math.max(cursor, clampedAnchor);
        if (b > a) {
          selStartIdx = a;
          selEndIdx = b;
        }
      }
      if (selEndIdx <= selStartIdx) {
        String sel = textField.getSelectedText();
        int selLen = sel.length();
        if (selLen > 0) {
          if (cursor + selLen <= value.length() && value.regionMatches(cursor, sel, 0, selLen)) {
            selStartIdx = cursor;
            selEndIdx = cursor + selLen;
          } else if (cursor >= selLen && value.regionMatches(cursor - selLen, sel, 0, selLen)) {
            selStartIdx = cursor - selLen;
            selEndIdx = cursor;
          }
        }
      }
    }

    int cursorX = startX;
    int cursorY = lineY;
    boolean cursorDrawn = false;

    for (ViewLine line : computeLines(value)) {
      boolean lineVisible = withinContentAreaTopBottom(lineY, lineY + boxFont.lineHeight);
      String lineText = value.substring(line.begin(), line.end());
      if (lineVisible) {
        if (selStartIdx >= 0 && selEndIdx > line.begin() && selStartIdx < line.end()) {
          int s0 = Math.max(selStartIdx, line.begin());
          int s1 = Math.min(selEndIdx, line.end());
          int sx0 = startX + boxFont.width(value.substring(line.begin(), s0));
          int sx1 = startX + boxFont.width(value.substring(line.begin(), s1));
          if (sx1 <= sx0) sx1 = sx0 + 4;
          g.fill(
              sx0,
              lineY - 1,
              sx1,
              lineY + boxFont.lineHeight,
              NeoUiTheme.withAlpha(t.accent(), t.light() ? 68 : 88));
        }
        g.text(boxFont, lineText, startX, lineY, t.text(), false);
      }
      if (!cursorDrawn && cursor >= line.begin() && cursor <= line.end()) {
        cursorX = startX + boxFont.width(value.substring(line.begin(), cursor));
        cursorY = lineY;
        cursorDrawn = true;
      }
      lineY += boxFont.lineHeight;
    }

    if (value.isEmpty() && !placeholder.getString().isEmpty()) {
      g.text(
          boxFont,
          boxFont.plainSubstrByWidth(placeholder.getString(), Math.max(20, getWidth() - 16)),
          startX,
          getY() + pad,
          t.textMuted(),
          false);
    }

    if (showCursor && withinContentAreaTopBottom(cursorY, cursorY + boxFont.lineHeight)) {
      g.fill(cursorX, cursorY - 1, cursorX + 1, cursorY + boxFont.lineHeight, t.accent());
    }
  }

  @Override
  protected int getInnerHeight() {
    return Math.max(1, textField.getLineCount()) * boxFont.lineHeight;
  }

  @Override
  protected boolean scrollable() {
    return getInnerHeight() > Math.max(1, getHeight() - totalInnerPadding());
  }

  @Override
  protected double scrollRate() {
    return boxFont.lineHeight;
  }

  private void scrollToCursor() {
    double curTop = (double) textField.getLineAtCursor() * boxFont.lineHeight;
    double viewH = Math.max(boxFont.lineHeight, getHeight() - totalInnerPadding());
    if (scrollAmount() > curTop) {
      setScrollAmount(curTop);
    } else if (scrollAmount() + viewH - boxFont.lineHeight < curTop) {
      setScrollAmount(curTop - viewH + boxFont.lineHeight);
    }
  }

  private void seekCursorScreen(double mx, double my) {
    double relX = mx - getX() - innerPadding() - 2;
    double relY = my - getY() - innerPadding() + scrollAmount();
    textField.seekCursorToPoint(relX, relY);
  }

  @Override
  protected void updateWidgetNarration(NarrationElementOutput output) {
    output.add(NarratedElementType.TITLE, getMessage());
  }
}
