package dev.mibao.companion;

import java.time.Instant;
import java.util.*;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Local review of pending material operations. Only real local clicks can confirm review. */
final class WorkbenchRecoveryScreen extends Screen implements Panel.ManagedScreen {
  private final Screen parent;
  private final String scope = Store.scope();
  private final Store.Data world = Store.data;
  private final String preselectOp;
  private final boolean autoSelectSingle;
  private RecoveryReview.Snapshot snapshot = RecoveryReview.inspect(scope, null);
  private RecoveryReview.Item selected;
  private boolean initializedSelection;
  private boolean waitingSafePause;
  private int page;
  private String bannerMessage = "";
  private String copyDiagnostic = "";
  private boolean bannerOk;

  WorkbenchRecoveryScreen(Screen parent) {
    this(parent, null, false);
  }

  WorkbenchRecoveryScreen(Screen parent, String preselectOperation, boolean autoSelectSingle) {
    super(Component.literal("待核实订单与物料"));
    this.parent = parent;
    this.preselectOp = preselectOperation == null ? "" : preselectOperation.trim();
    this.autoSelectSingle = autoSelectSingle;
  }

  @Override
  protected void init() {
    refreshSnapshot();
    int padX = width >= 460 ? 18 : 8;
    int padY = height >= 260 ? 12 : 6;
    int innerX = padX + 10;
    int innerW = Math.max(160, width - padX * 2 - 20);
    int footerY = height - padY - 26;

    addRenderableWidget(
        new DeskButton("返回面板", innerX, footerY, 72, 20, this::onClose)
            .variant(DeskButton.Variant.DEFAULT));
    addRenderableWidget(
        new DeskButton(
                "查看全部历史（只读）",
                innerX + 76,
                footerY,
                118,
                20,
                () -> minecraft.gui.setScreen(new NoticeScreen(this, RecoveryLedger.human())))
            .variant(DeskButton.Variant.DEFAULT));
    addRenderableWidget(
        new DeskButton(
                "刷新",
                innerX + 198,
                footerY,
                44,
                20,
                () -> {
                  refreshSelection();
                  rebuild();
                })
            .variant(DeskButton.Variant.DEFAULT));

    if (!bannerMessage.isBlank() && !copyDiagnostic.isBlank()) {
      int copyW = 86;
      addRenderableWidget(
          new DeskButton(
                  "复制脱敏原因",
                  innerX + innerW - copyW,
                  padY + 24,
                  copyW,
                  18,
                  () -> minecraft.keyboardHandler.setClipboard(copyDiagnostic))
              .variant(DeskButton.Variant.DEFAULT));
    }

    int bannerH = bannerMessage.isBlank() ? 0 : 22;
    int contentTop = padY + 26 + bannerH;

    if (!sameWorld()) return;

    if (selected == null) {
      int listTop = contentTop + 16;
      int rowStep = 24;
      int availH = Math.max(24, footerY - 8 - listTop - (snapshot.anomalies().isEmpty() ? 0 : 28));
      int perPage = Math.max(1, availH / rowStep);
      int maxPage = Math.max(0, (snapshot.actionable().size() - 1) / perPage);
      page = Math.max(0, Math.min(page, maxPage));

      if (page > 0) {
        addRenderableWidget(
            new DeskButton("上一页", innerX + innerW - 102, footerY, 48, 20, () -> changePage(-1)));
      }
      if ((page + 1) * perPage < snapshot.actionable().size()) {
        addRenderableWidget(
            new DeskButton("下一页", innerX + innerW - 50, footerY, 50, 20, () -> changePage(1)));
      }

      for (int i = 0; i < perPage && page * perPage + i < snapshot.actionable().size(); i++) {
        RecoveryReview.Item item = snapshot.actionable().get(page * perPage + i);
        String label =
            "[" + item.kindLabel() + "] " + item.targetSummary() + " · " + item.shortId();
        var btn =
            new DeskButton(
                    label,
                    innerX,
                    listTop + i * rowStep,
                    innerW,
                    21,
                    () -> {
                      if (GameInputJob.injecting) return;
                      selected = item;
                      copyDiagnostic = "";
                      waitingSafePause = false;
                      rebuild();
                    })
                .variant(DeskButton.Variant.DEFAULT)
                .badge(item.updatedAt().length() >= 10 ? item.updatedAt().substring(0, 10) : "待核", UiTheme.current().warning());
        addRenderableWidget(btn);
      }
    } else {
      int decisionY = footerY - 26;
      RecoveryReview.BusyState busy = currentBusy();
      if (busy.blocked() && !waitingSafePause) {
        int pauseY = Math.max(contentTop + 56, decisionY - 25);
        addRenderableWidget(
            new DeskButton(
                    "先安全暂停并等待在途完成",
                    innerX,
                    pauseY,
                    Math.min(200, innerW),
                    20,
                    this::safePauseAndWait)
                .variant(DeskButton.Variant.DEFAULT));
      }
      int halfW = Math.max(80, (innerW - 6) / 2);
      var confirmBtn =
          new DeskButton(
                  busy.blocked() ? "当前阻塞 · 点此查看原因" : "我已核实原单，解除阻塞",
                  innerX,
                  decisionY,
                  halfW,
                  21,
                  this::confirmReview)
              .variant(busy.blocked() ? DeskButton.Variant.DANGER : DeskButton.Variant.PRIMARY);
      addRenderableWidget(confirmBtn);
      addRenderableWidget(
          new DeskButton(
                  "依然未知，保留阻塞",
                  innerX + halfW + 6,
                  decisionY,
                  innerW - halfW - 6,
                  21,
                  () -> {
                    if (GameInputJob.injecting) return;
                    selected = null;
                    waitingSafePause = false;
                    copyDiagnostic = "";
                    bannerOk = true;
                    bannerMessage = "依然未知，保留原操作与阻塞。";
                    rebuild();
                  })
              .variant(DeskButton.Variant.DEFAULT));
    }
  }

  private void refreshSnapshot() {
    snapshot = RecoveryReview.inspect(scope, world == null ? null : world.checkpoints);
    if (!initializedSelection) {
      initializedSelection = true;
      if (!preselectOp.isBlank()) {
        for (var item : snapshot.actionable()) {
          if (item.review().operation().equals(preselectOp)
              || item.shortId().equals(preselectOp)) {
            selected = item;
            break;
          }
        }
      } else if (autoSelectSingle && snapshot.actionable().size() == 1) {
        selected = snapshot.actionable().get(0);
      }
    } else if (selected != null) {
      RecoveryReview.Item updated = null;
      for (var item : snapshot.actionable()) {
        if (item.review().key().equals(selected.review().key())
            && item.review().operation().equals(selected.review().operation())) {
          updated = item;
          break;
        }
      }
      selected = updated;
    }
  }

  private void refreshSelection() {
    refreshSnapshot();
    if (selected == null && !bannerMessage.contains("已解除")) {
      copyDiagnostic = "";
    }
  }

  private RecoveryReview.BusyState currentBusy() {
    boolean hasPendingTool = Agent.pendingTool != null && !Agent.pendingTool.isBlank();
    boolean activeHarness =
        HarnessController.foregroundBusy() && (!Agent.paused || Actions.job != null);
    return RecoveryReview.classifyBusy(
        sameWorld(),
        Agent.paused,
        Actions.job != null,
        Actions.status,
        Agent.busy,
        Agent.production != null,
        Agent.routine != null,
        Agent.session != null,
        Agent.transport != null,
        Agent.restock != null,
        Agent.resource != null,
        hasPendingTool,
        activeHarness);
  }

  private boolean sameWorld() {
    return world == Store.data && scope.equals(Store.scope()) && !"disconnected".equals(scope);
  }

  private void changePage(int delta) {
    page = Math.max(0, page + delta);
    rebuild();
  }

  private void safePauseAndWait() {
    if (GameInputJob.injecting) return;
    if (Agent.enabled && !Agent.paused) {
      Agent.pause(true);
    }
    waitingSafePause = true;
    bannerOk = true;
    bannerMessage = "已安全暂停并等待在途作业结束；请同时复查原单后点击解除。";
    copyDiagnostic = "";
    rebuild();
  }

  private void confirmReview() {
    // Only real local clicks on this screen can verify an uncertain order/operation.
    if (GameInputJob.injecting || minecraft.gui.screen() != this || selected == null) return;
    var result =
        RecoveryReview.commit(
            selected.review(),
            Store.scope(),
            world == null ? null : world.checkpoints,
            currentBusy(),
            Store::claimControl,
            Store::saveWorld,
            Instant.now());
    bannerMessage = result.message();
    if (result.code() == RecoveryReview.CommitCode.CONFIRMED) {
      bannerOk = true;
      copyDiagnostic = "";
      waitingSafePause = false;
      selected = null;
      refreshSnapshot();
      rebuild();
      return;
    }
    bannerOk = false;
    copyDiagnostic = result.diagnostic();
    if (result.code() == RecoveryReview.CommitCode.STALE_REVISION
        || result.code() == RecoveryReview.CommitCode.ALREADY_REVIEWED
        || result.code() == RecoveryReview.CommitCode.WORLD_CHANGED) {
      selected = null;
      refreshSnapshot();
    }
    rebuild();
  }

  @Override
  public void tick() {
    super.tick();
    if (waitingSafePause && !currentBusy().blocked()) {
      waitingSafePause = false;
      bannerOk = true;
      bannerMessage = "在途作业已安全停稳；请核实原单后点击「我已核实原单，解除阻塞」。";
      copyDiagnostic = "";
      rebuild();
    }
  }

  @Override
  public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean isDoubleClick) {
    if (GameInputJob.injecting) return false;
    return super.mouseClicked(event, isDoubleClick);
  }

  @Override
  public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
    if (GameInputJob.injecting) return false;
    return super.keyPressed(event);
  }

  private void rebuild() {
    clearWidgets();
    init();
  }

  @Override
  public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float partialTick) {}

  @Override
  public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float partialTick) {
    UiTheme theme = UiTheme.current();
    int padX = width >= 460 ? 18 : 8;
    int padY = height >= 260 ? 12 : 6;
    int winW = width - padX * 2;
    int winH = height - padY * 2;
    int innerX = padX + 10;
    int innerW = Math.max(160, winW - 20);
    int footerY = height - padY - 26;

    g.fill(0, 0, width, height, theme.backdrop());
    UiDraw.fillRounded(g, padX, padY, winW, winH, theme.windowBg(), theme.border());
    UiDraw.fillAuroraBar(g, padX + 1, padY + 1, winW - 2, 2, theme);

    String title =
        "待核实订单与物料（本机玩家核验 · 共 "
            + snapshot.actionable().size()
            + " 项"
            + (snapshot.anomalies().isEmpty() ? "" : " / 异常 " + snapshot.anomalies().size())
            + "）";
    line(g, title, innerX, padY + 9, innerW, theme.accent());

    int contentTop = padY + 26;
    if (!bannerMessage.isBlank()) {
      int bannerW = copyDiagnostic.isBlank() ? innerW : Math.max(60, innerW - 92);
      int msgColor = bannerOk ? theme.success() : theme.warning();
      UiDraw.fillRounded(
          g,
          innerX - 2,
          padY + 23,
          innerW + 4,
          20,
          UiTheme.withAlpha(msgColor, theme.light() ? 22 : 28),
          msgColor);
      line(g, bannerMessage, innerX + 3, padY + 29, bannerW - 4, msgColor);
      contentTop += 22;
    }

    if (!sameWorld()) {
      line(g, "当前世界已变化，请返回面板后重新打开。", innerX, contentTop + 4, innerW, theme.warning());
    } else if (selected == null) {
      String header =
          snapshot.actionable().isEmpty()
              ? "没有待核实的订单或物料操作。（「查看全部历史（只读）」可浏览全部检查点）"
              : "选择一笔待核实原单查看详情并决定是否解除阻塞：";
      line(g, header, innerX, contentTop + 2, innerW, theme.textSecondary());
      if (!snapshot.anomalies().isEmpty()) {
        var first = snapshot.anomalies().get(0);
        line(
            g,
            "异常未决检查点 "
                + snapshot.anomalies().size()
                + " 项（未自动清除）："
                + first.key()
                + " · "
                + first.reason(),
            innerX,
            footerY - 16,
            innerW,
            theme.warning());
      }
    } else {
      int y = contentTop + 2;
      int step = height >= 220 ? 13 : 11;
      line(g, selected.kindLabel() + " · 原操作 UUID", innerX, y, innerW, theme.textSecondary());
      y += step;
      line(g, selected.review().operation(), innerX, y, innerW, theme.accent());
      y += step + 1;
      line(g, "目标：" + selected.targetSummary(), innerX, y, innerW, theme.text());
      y += step;
      line(g, "来源/上下文：" + selected.contextSummary(), innerX, y, innerW, theme.text());
      y += step;
      if (!selected.updatedAt().isBlank() && y + step < footerY - 56) {
        line(g, "记录时间：" + selected.updatedAt(), innerX, y, innerW, theme.textMuted());
        y += step;
      }
      var busy = currentBusy();
      if (busy.blocked()) {
        line(g, "阻塞原因：" + busy.summary(), innerX, y + 2, innerW, theme.warning());
      } else if (!busy.pausedTasks().isEmpty()) {
        line(g, busy.summary(), innerX, y + 2, innerW, theme.accent());
      } else {
        line(g, "仅记录本机玩家核实：不重发原单/取料，不计入产量。", innerX, y + 2, innerW, theme.textMuted());
      }
    }
    super.extractRenderState(g, mx, my, partialTick);
  }

  private void line(GuiGraphicsExtractor g, String text, int x, int y, int maxW, int color) {
    g.text(font, font.plainSubstrByWidth(text, Math.max(0, maxW)), x, y, color, false);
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
