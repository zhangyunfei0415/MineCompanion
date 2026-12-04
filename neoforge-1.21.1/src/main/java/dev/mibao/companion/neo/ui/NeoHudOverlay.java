package dev.mibao.companion.neo.ui;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.mibao.companion.neo.contract.NeoSettingsPort;
import dev.mibao.companion.neo.contract.WorkJournalPort;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;

/**
 * Pure render helper for the G4Neon sidebar HUD & character avatar overlay, ready to be wired into
 * {@link RenderGuiLayerEvent.Post} during Wave 1 integration.
 */
public final class NeoHudOverlay {
  public record HudState(
      boolean visible,
      boolean watching,
      boolean leftSide,
      int sidebarWidth,
      int topY,
      int opacityPercent,
      String worldScope,
      String statusDetail,
      int avatarColumn) {
    public static HudState compact(String worldScope, boolean watching, String detail) {
      return new HudState(true, watching, false, 184, 42, 85, worldScope, detail, 0);
    }
  }

  private static final Gson GSON = new Gson();
  private static final ResourceLocation ATLAS =
      ResourceLocation.fromNamespaceAndPath("logistics_companion", "textures/gui/watch_states.png");
  private static final ResourceLocation ATLAS_META =
      ResourceLocation.fromNamespaceAndPath("logistics_companion", "textures/gui/watch_states.json");
  private static final ResourceLocation DRAGON =
      ResourceLocation.fromNamespaceAndPath(
          "logistics_companion", "textures/gui/dragon_states_client04.png");
  private static final ResourceLocation GEMINI_MOE =
      ResourceLocation.fromNamespaceAndPath(
          "logistics_companion", "textures/gui/gemini_states_moe.png");
  private static final ResourceLocation GEMINI_MC =
      ResourceLocation.fromNamespaceAndPath(
          "logistics_companion", "textures/gui/gemini_states_mc.png");

  private static int atlasWidth, atlasHeight;
  private static int dragonWidth, dragonHeight;
  private static int geminiMoeWidth, geminiMoeHeight, geminiMcWidth, geminiMcHeight;
  private static int[] columns;
  private static int[][] rows;

  private NeoHudOverlay() {}

  /** Convenience entry point for {@link RenderGuiLayerEvent.Post} listeners. */
  public static void onRenderGuiLayer(
      RenderGuiLayerEvent.Post event,
      NeoSettingsPort settingsPort,
      WorkJournalPort journalPort,
      HudState state) {
    if (!VanillaGuiLayers.HOTBAR.equals(event.getName())) return;
    var mc = Minecraft.getInstance();
    int w = mc.getWindow().getGuiScaledWidth();
    int h = mc.getWindow().getGuiScaledHeight();
    render(event.getGuiGraphics(), w, h, settingsPort, journalPort, state);
  }

  public static void render(
      GuiGraphics g,
      int width,
      int height,
      NeoSettingsPort settingsPort,
      WorkJournalPort journalPort,
      HudState state) {
    var mc = Minecraft.getInstance();
    if (mc.player == null
        || mc.options.hideGui
        || mc.screen instanceof NeoWorkbenchScreen
        || state == null
        || !state.visible()) {
      return;
    }

    var snap = settingsPort.snapshot();
    NeoUiTheme t = NeoUiTheme.of(snap.theme());
    String botName = snap.name() == null || snap.name().isBlank() ? "小勤" : snap.name();
    boolean harnessOn = settingsPort.harnessEnabled();
    var activeOrder = journalPort == null ? null : journalPort.active(state.worldScope());

    var placement = dev.mibao.companion.HudPlacement.current();
    int w = placement.contentWidth(width);
    int x = 0;
    int bottomLimit = Math.max(72, height - 64);
    int y = 0;
    int h = activeOrder != null ? 74 : 58;
    if (w < 75 || placement.heightBudget(bottomLimit) < h) return;
    var rect = placement.bounds(width, bottomLimit, h);
    g.pose().pushPose();
    g.pose().translate(rect.x(), rect.y(), 0);
    g.pose().scale(placement.scale(), placement.scale(), 1);
    int bg = t.hudBg(state.opacityPercent());
    int accent = harnessOn ? t.accent() : t.textMuted();

    g.fill(x + 2, y + 3, x + w + 2, y + h + 3, 0x36000000);
    NeoUiDraw.fillRounded(g, x, y, w, h, bg, t.border());
    NeoUiDraw.fillHGradient(g, x + 1, y, w - 2, 2, accent, t.accentAlt());
    g.fill(x, y + 3, x + 3, y + h - 3, accent);

    String title = botName + " · " + (harnessOn ? "Harness 在线" : "人工待命");
    g.drawString(mc.font, mc.font.plainSubstrByWidth(title, w - 18), x + 9, y + 8, accent, false);
    String modeLine =
        ("HARNESS".equals(snap.driver()) ? "Harness MCP" : "API 模型")
            + " · 授权 "
            + settingsPort.authorizedPlayers().size()
            + " 人";
    g.drawString(
        mc.font,
        mc.font.plainSubstrByWidth(modeLine, w - 18),
        x + 9,
        y + 20,
        t.textSecondary(),
        false);
    String detail =
        state.statusDetail() == null || state.statusDetail().isBlank()
            ? (harnessOn ? "等待 @ 呼唤或工单" : "F8 工作台 · F9 急停")
            : state.statusDetail();
    g.drawString(
        mc.font, mc.font.plainSubstrByWidth(detail, w - 18), x + 9, y + 33, t.text(), false);

    if (activeOrder != null) {
      var prog = journalPort.progressOf(activeOrder);
      String orderLine =
          activeOrder.workId()
              + " ["
              + activeOrder.state()
              + "] "
              + (prog != null && prog.target() > 0
                  ? prog.verifiedDelivered() + "/" + prog.target()
                  : "");
      g.drawString(
          mc.font,
          mc.font.plainSubstrByWidth(orderLine, w - 18),
          x + 9,
          y + 46,
          t.success(),
          false);
    }

    g.drawString(
        mc.font,
        mc.font.plainSubstrByWidth("F8 面板 · F9 急停", w - 18),
        x + 9,
        y + h - 11,
        t.textMuted(),
        false);

    g.pose().popPose();
    if (state.watching() && !"OFF".equals(snap.avatarStyle())) {
      renderAvatar(g, width, height, snap, state.avatarColumn(), t);
    }
  }

  private static void renderAvatar(
      GuiGraphics g,
      int width,
      int height,
      NeoSettingsPort.SettingsSnapshot snap,
      int rawColumn,
      NeoUiTheme t) {
    var mc = Minecraft.getInstance();
    if (atlasWidth == 0) {
      try (var stream = mc.getResourceManager().open(ATLAS);
          var image = NativeImage.read(stream);
          var metaReader =
              new InputStreamReader(
                  mc.getResourceManager().open(ATLAS_META), StandardCharsets.UTF_8)) {
        atlasWidth = image.getWidth();
        atlasHeight = image.getHeight();
        var meta = JsonParser.parseReader(metaReader).getAsJsonObject();
        columns = GSON.fromJson(meta.get("columns"), int[].class);
        rows = GSON.fromJson(meta.get("rows"), int[][].class);
      } catch (Exception e) {
        atlasWidth = -1;
        return;
      }
    }
    if (atlasWidth < 0 || columns == null || rows == null) return;

    int column = NeoUiTheme.bounded(rawColumn, 0, 7);
    String avatarKey = snap.avatar() == null ? "DEEPSEEK" : snap.avatar();
    boolean mcStyle = "MC".equals(snap.avatarStyle());
    var config = dev.mibao.companion.Store.config;
    int size = Math.min(dev.mibao.companion.Rules.bounded(config.avatarSize, 32, 100),
        Math.min(width, Math.max(0, height - 78)));
    if (size < 32 || height < 140) return;

    int x = config.avatarX < 0 ? 10 : Math.max(0, Math.min(width - size, config.avatarX));
    int y = config.avatarY < 0 ? 36 : Math.max(0, Math.min(height - 78 - size, config.avatarY));
    if ("GEMINI".equals(avatarKey)) {
      ensureGeminiSize(mc, mcStyle);
    } else if ("CHATGPT".equals(avatarKey) && !mcStyle) {
      ensureDragonSize(mc);
    }

    RenderSystem.enableBlend();
    RenderSystem.defaultBlendFunc();
    g.enableScissor(x, y, x + size, y + size);
    int gW = mcStyle ? geminiMcWidth : geminiMoeWidth;
    int gH = mcStyle ? geminiMcHeight : geminiMoeHeight;
    if ("GEMINI".equals(avatarKey) && gW > 0 && gH > 0) {
      ResourceLocation tex = mcStyle ? GEMINI_MC : GEMINI_MOE;
      int sx = (column % 4) * gW / 4;
      int sy = (column / 4) * gH / 2;
      int sw = ((column % 4) + 1) * gW / 4 - sx;
      int sh = ((column / 4) + 1) * gH / 2 - sy;
      g.blit(tex, x, y, size, size, (float) sx, (float) sy, sw, sh, gW, gH);
    } else if ("CHATGPT".equals(avatarKey) && !mcStyle && dragonWidth > 0 && dragonHeight > 0) {
      int sx = (column % 4) * dragonWidth / 4;
      int sy = (column / 4) * dragonHeight / 2;
      int sw = ((column % 4) + 1) * dragonWidth / 4 - sx;
      int sh = ((column / 4) + 1) * dragonHeight / 2 - sy;
      g.blit(
          DRAGON,
          x,
          y,
          size,
          size,
          (float) sx,
          (float) sy,
          sw,
          sh,
          dragonWidth,
          dragonHeight);
    } else {
      int row = ("CHATGPT".equals(avatarKey) ? 1 : 0) + (mcStyle ? 2 : 0);
      int cellW = columns[column + 1] - columns[column];
      int cellH = rows[row][1];
      g.blit(
          ATLAS,
          x,
          y,
          size,
          size,
          (float) columns[column],
          (float) rows[row][0],
          cellW,
          cellH,
          atlasWidth,
          atlasHeight);
    }
    g.disableScissor();
    RenderSystem.disableBlend();
    String label =
        switch (avatarKey) {
          case "CHATGPT" -> "ChatGPT 龙娘";
          case "GEMINI" -> "Gemini 星灵";
          default -> "DeepSeek 鲸娘";
        };
    g.drawString(mc.font, mc.font.plainSubstrByWidth(label, size + 10), x, y + size + 2, t.text(), false);
  }

  private static void ensureGeminiSize(Minecraft mc, boolean mcStyle) {
    if (mcStyle && geminiMcWidth == 0) {
      try (var stream = mc.getResourceManager().open(GEMINI_MC);
          var image = NativeImage.read(stream)) {
        geminiMcWidth = image.getWidth();
        geminiMcHeight = image.getHeight();
      } catch (Exception e) {
        geminiMcWidth = -1;
      }
    } else if (!mcStyle && geminiMoeWidth == 0) {
      try (var stream = mc.getResourceManager().open(GEMINI_MOE);
          var image = NativeImage.read(stream)) {
        geminiMoeWidth = image.getWidth();
        geminiMoeHeight = image.getHeight();
      } catch (Exception e) {
        geminiMoeWidth = -1;
      }
    }
  }

  private static void ensureDragonSize(Minecraft mc) {
    if (dragonWidth != 0) return;
    try (var stream = mc.getResourceManager().open(DRAGON);
        var image = NativeImage.read(stream)) {
      dragonWidth = image.getWidth();
      dragonHeight = image.getHeight();
    } catch (Exception e) {
      dragonWidth = -1;
    }
  }
}
