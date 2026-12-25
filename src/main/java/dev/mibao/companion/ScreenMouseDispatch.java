package dev.mibao.companion;

import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.neoforged.neoforge.client.ClientHooks;

/** Dispatches synthetic GUI mouse events through NeoForge's standard pre/post screen hooks. */
public final class ScreenMouseDispatch {
  public record ClickResult(boolean preCanceled, boolean handled) {}

  private ScreenMouseDispatch() {}

  static boolean allowMiddleClick(
      boolean creativeMode, boolean slotHasItem, boolean cursorEmpty) {
    return cursorEmpty && !(creativeMode && slotHasItem);
  }

  public static ClickResult click(Screen screen, double x, double y, int button) {
    boolean previous = GameInputJob.injecting;
    GameInputJob.injecting = true;
    try {
      MouseButtonEvent evt = new MouseButtonEvent(x, y, new MouseButtonInfo(button, 0));
      boolean pre = ClientHooks.onScreenMouseClickedPre(screen, evt, false);
      if (pre) {
        return new ClickResult(true, true);
      }
      boolean raw = screen.mouseClicked(evt, false);
      boolean post = ClientHooks.onScreenMouseClickedPost(screen, evt, false, raw);
      return new ClickResult(false, post);
    } finally {
      GameInputJob.injecting = previous;
    }
  }

  public static boolean release(Screen screen, double x, double y, int button) {
    boolean previous = GameInputJob.injecting;
    GameInputJob.injecting = true;
    try {
      MouseButtonEvent evt = new MouseButtonEvent(x, y, new MouseButtonInfo(button, 0));
      boolean pre = ClientHooks.onScreenMouseReleasedPre(screen, evt);
      if (pre) {
        return true;
      }
      boolean raw = screen.mouseReleased(evt);
      return ClientHooks.onScreenMouseReleasedPost(screen, evt, raw);
    } finally {
      GameInputJob.injecting = previous;
    }
  }
}
