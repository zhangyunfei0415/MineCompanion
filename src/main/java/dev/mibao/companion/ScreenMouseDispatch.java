package dev.mibao.companion;

import net.minecraft.client.gui.screens.Screen;
import net.minecraftforge.client.ForgeHooksClient;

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
      boolean pre = ForgeHooksClient.onScreenMouseClickedPre(screen, x, y, button);
      if (pre) {
        return new ClickResult(true, true);
      }
      boolean raw = screen.mouseClicked(x, y, button);
      boolean post = ForgeHooksClient.onScreenMouseClickedPost(screen, x, y, button, raw);
      return new ClickResult(false, post);
    } finally {
      GameInputJob.injecting = previous;
    }
  }

  public static boolean release(Screen screen, double x, double y, int button) {
    boolean previous = GameInputJob.injecting;
    GameInputJob.injecting = true;
    try {
      boolean pre = ForgeHooksClient.onScreenMouseReleasedPre(screen, x, y, button);
      if (pre) {
        return true;
      }
      boolean raw = screen.mouseReleased(x, y, button);
      return ForgeHooksClient.onScreenMouseReleasedPost(screen, x, y, button, raw);
    } finally {
      GameInputJob.injecting = previous;
    }
  }
}
