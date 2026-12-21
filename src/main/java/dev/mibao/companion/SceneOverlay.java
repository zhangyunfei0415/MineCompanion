package dev.mibao.companion;

import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

/** Optional diagnostic HUD overlay. 3D debug boxes disabled on NeoForge 26.2 extracted pipeline. */
public final class SceneOverlay {
  private SceneOverlay() {}

  public static void render(RenderLevelStageEvent e) {
    // NeoForge 26.2 moved world rendering to RenderLevelStageEvent.AfterTranslucentBlocks with
    // extracted LevelRenderState (LevelRenderer.renderLineBox was removed). Keep HUD diagnostics active.
  }

  public static void hud(net.minecraft.client.gui.GuiGraphicsExtractor g) {
    var mc = Minecraft.getInstance();
    if (!Store.config.debugScene || mc.player == null || mc.gui.screen() != null) return;
    String text = "执行诊断 · " + ActionSummary.describe(Actions.status);
    int y = mc.getWindow().getGuiScaledHeight() / 2 + 18;
    g.fill(
        6,
        y - 3,
        Math.min(mc.getWindow().getGuiScaledWidth() - 6, mc.font.width(text) + 14),
        y + 13,
        0xA0101820);
    g.text(mc.font, text, 10, y, 0xBDEBFF, false);
  }
}
