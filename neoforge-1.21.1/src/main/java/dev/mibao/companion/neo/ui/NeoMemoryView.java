package dev.mibao.companion.neo.ui;

import dev.mibao.companion.neo.contract.NeoCapabilityRegistry;
import dev.mibao.companion.neo.contract.NeoSettingsPort;
import dev.mibao.companion.neo.contract.WorkJournalPort;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;

/**
 * Ledger Tab 7（「记忆与对话」）: 本世界对话 (tolerant/redacted), 多人工作账本 (WorkJournalPort),
 * 生效人设快照, and honest M3模组能力状态 (NeoCapabilityRegistry).
 */
final class NeoMemoryView {
  private static final DateTimeFormatter TIME_FMT =
      DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

  private final NeoWorkbenchScreen ui;
  private int subTab;

  NeoMemoryView(NeoWorkbenchScreen ui) {
    this.ui = ui;
  }

  void render() {
    NeoUiTheme t = ui.theme();
    ui.segmentRow(
        List.of(
            new NeoWorkbenchScreen.SegmentOption("本世界对话", subTab == 0, () -> selectSub(0)),
            new NeoWorkbenchScreen.SegmentOption("多人工作账本", subTab == 1, () -> selectSub(1)),
            new NeoWorkbenchScreen.SegmentOption("生效人设快照", subTab == 2, () -> selectSub(2)),
            new NeoWorkbenchScreen.SegmentOption("模组能力状态", subTab == 3, () -> selectSub(3))));

    switch (subTab) {
      case 1 -> renderWorkJournal(t);
      case 2 -> renderIdentitySnapshot(t);
      case 3 -> renderCapabilityStatus(t);
      default -> renderDialogue(t);
    }
  }

  private void selectSub(int next) {
    subTab = next;
    ui.resetScroll();
    ui.rebuild();
  }

  private void renderDialogue(NeoUiTheme t) {
    NeoSettingsPort settings = ui.settingsPort();
    NeoSettingsPort.SettingsSnapshot snap = settings.snapshot();
    NeoSettingsPort.HistoryView history = settings.recentDialogue(30);
    NeoMemoryModels.DialogueViewModel model =
        NeoMemoryModels.buildDialogueView(history, snap.name(), "");
    String botName =
        snap.name() == null || snap.name().isBlank() ? "小勤" : snap.name().strip();

    ui.card(
        "本世界对话记忆（仅作背景参考）",
        model.entries().size() + " 条",
        t.accent(),
        () -> {
          ui.toggleRow(
              "启用本世界对话上下文记忆（重连/切换世界不重放旧动作）",
              () -> settings.snapshot().conversationMemory(),
              v -> settings.update(s -> s.conversationMemory = v),
              false,
              snap.conversationMemory() ? "开启" : "关闭",
              t.accent());
          if (!model.error().isBlank()) {
            ui.coloredText("警告：对话记录文件读取异常（原文件保留）：" + model.error(), t.warning());
          } else if (model.skippedMalformed() > 0) {
            ui.coloredText(
                "提示：已自动跳过 " + model.skippedMalformed() + " 条损坏记录行，原文件保留未修改。",
                t.warning());
          }
          ui.row(
              "前往设置「角色与人设」",
              () -> ui.go(true, 2),
              "查看原始状态摘要",
              () ->
                  ui.openNotice(
                      "伙伴名称："
                          + botName
                          + "\n记忆条目："
                          + model.entries().size()
                          + "\n跳过损坏行："
                          + model.skippedMalformed()
                          + (model.error().isBlank() ? "" : "\n错误：" + model.error())));
        });

    ui.card(
        "最近交流记录（倒序显示最近 30 条 · 已脱敏）",
        botName,
        t.accentAlt(),
        () -> {
          if (model.empty()) {
            ui.mutedText(
                model.error().isBlank()
                    ? "当前世界暂无持久化对话记忆；开启接管并与伙伴交流后会自动记录于此。"
                    : "对话文件当前无法解析，请检查文件状态后重试。");
            return;
          }
          for (var entry : model.entries()) {
            String ts = entry.at() > 0 ? TIME_FMT.format(Instant.ofEpochMilli(entry.at())) : "";
            String dim = entry.dimension().isBlank() ? "" : " · " + entry.dimension();
            ui.mutedText("[" + entry.speaker() + "] " + ts + dim);
            ui.text(entry.text());
          }
        });
  }

  private void renderWorkJournal(NeoUiTheme t) {
    WorkJournalPort journal = ui.journalPort();
    String scope = ui.host().worldScope();
    List<WorkJournalPort.WorkOrder> orders =
        journal == null ? List.of() : journal.list(scope, "", "", 0, 20);
    List<NeoMemoryModels.WorkOrderRow> rows = NeoMemoryModels.buildWorkOrderRows(orders, journal);
    WorkJournalPort.WorkOrder active = journal == null ? null : journal.active(scope);

    ui.card(
        "多人工作账本（跨驱动持久可观测）",
        rows.size() + " 条记录",
        active != null ? t.success() : t.accent(),
        () -> {
          ui.mutedText("支持 API 与 Harness 跨驱动交接，按世界隔离，真实交付数量严格绑定服务端槽位回执。");
          if (active != null) {
            var p = journal.progressOf(active);
            ui.text(
                "当前活动工单 · "
                    + active.workId()
                    + " ["
                    + active.state()
                    + "] · "
                    + active.senderName()
                    + (p != null && p.target() > 0
                        ? " · 已核实 " + p.verifiedDelivered() + "/" + p.target()
                        : ""));
          } else {
            ui.mutedText("当前世界暂无活动中的多人派工工单。");
          }
        });

    ui.card(
        "工单明细（最新 20 条）",
        Integer.toString(rows.size()),
        t.accentAlt(),
        () -> {
          if (rows.isEmpty()) {
            ui.mutedText("当前世界暂无多人或 @ 派工账本记录。");
            return;
          }
          for (var row : rows) {
            String progressLine =
                (row.target() > 0 || row.verifiedDelivered() > 0)
                    ? " · 已核实交付 "
                        + row.verifiedDelivered()
                        + "/"
                        + row.target()
                        + (row.uncertain() ? " (待复核)" : "")
                    : "";
            ui.mutedText(
                row.workId()
                    + " · "
                    + row.senderName()
                    + " · ["
                    + row.state()
                    + "]"
                    + (row.claimOwner().isBlank() ? "" : " · 持有=" + row.claimOwner())
                    + progressLine);
            ui.text(row.text());
            if (!row.note().isBlank()) ui.mutedText("备注：" + row.note());
          }
        });
  }

  private void renderIdentitySnapshot(NeoUiTheme t) {
    NeoSettingsPort settings = ui.settingsPort();
    NeoSettingsPort.SettingsSnapshot snap = settings.snapshot();
    var mc = Minecraft.getInstance();
    String botName = snap.name() == null || snap.name().isBlank() ? "小勤" : snap.name();
    String ownerName = snap.owner() == null ? "" : snap.owner();
    String goalText = snap.goal() == null ? "" : snap.goal();
    String avatarKey = snap.avatar() == null ? "DEEPSEEK" : snap.avatar();
    String avatarStyle = snap.avatarStyle() == null ? "MOE" : snap.avatarStyle();
    String gameName = mc.player == null ? "" : mc.player.getGameProfile().getName();
    var triggers =
        NeoPersonaPresets.activeMentionTriggers(botName, gameName, snap.mentionAliases());
    var badges = new ArrayList<NeoWorkbenchScreen.BadgeItem>();
    for (int i = 0; i < triggers.size(); i++) {
      String label =
          (i == 0
                  ? "主称呼 @"
                  : !gameName.isBlank() && triggers.get(i).equalsIgnoreCase(gameName)
                      ? "游戏ID @"
                      : "别名 @")
              + triggers.get(i);
      badges.add(new NeoWorkbenchScreen.BadgeItem(label, i == 0 ? t.accent() : t.accentAlt()));
    }

    String avatarLabel =
        "OFF".equals(avatarStyle)
            ? "立绘关闭"
            : switch (avatarKey) {
              case "CHATGPT" -> "ChatGPT龙娘";
              case "GEMINI" -> "Gemini星灵";
              default -> "DeepSeek鲸娘";
            };
    ui.card(
        "当前生效身份与 @ 呼唤词",
        avatarLabel,
        t.accent(),
        () -> {
          ui.mutedText(
              "伙伴昵称：" + botName + " · 主人 ID：" + (ownerName.isBlank() ? "未指定" : ownerName));
          if (!badges.isEmpty()) ui.badgeGrid(badges);
          ui.primaryButton("前往设置「角色与人设」编辑", () -> ui.go(true, 2));
        });

    ui.card(
        "当前生效人设与偏好（跨世界共享）",
        snap.conversationMemory() ? "记忆开" : "记忆关",
        t.accentAlt(),
        () -> {
          ui.mutedText("长期成长目标：");
          ui.text(goalText.isBlank() ? "（未设置）" : NeoUiText.clean(goalText, 400));
          ui.mutedText("人设正文 (persona.md)：");
          String persona = settings.personaText();
          ui.text(persona == null || persona.isBlank() ? NeoPersonaPresets.DEFAULT_PERSONA : persona);
          ui.mutedText("跨世界偏好 (preferences.md)：");
          String prefs = settings.preferencesText();
          ui.text(prefs == null || prefs.isBlank() ? "（尚未填写跨世界偏好）" : prefs);
        });
  }

  private void renderCapabilityStatus(NeoUiTheme t) {
    NeoCapabilityRegistry registry = ui.capabilityRegistry();
    List<NeoMemoryModels.IntegrationRow> rows = NeoMemoryModels.buildIntegrationRows(registry);
    long verifiedCount = rows.stream().filter(r -> r.available() && r.verified()).count();

    ui.card(
        "M3 模组能力与接口核验状态（诚实报告）",
        verifiedCount + "/" + rows.size() + " 已核验",
        verifiedCount > 0 ? t.success() : t.warning(),
        () -> {
          ui.mutedText("仅在 M3 实机核验通过后才标记为可用，未适配或未验证能力均诚实展示原因，不虚报支持。");
          ui.button(
              "查看能力矩阵 JSON",
              () ->
                  ui.openNotice(
                      registry == null ? "{}" : registry.toJson().toString()));
        });

    ui.card(
        "已登记扩展集成列表",
        rows.size() + " 项",
        t.accent(),
        () -> {
          if (rows.isEmpty()) {
            ui.mutedText("暂无已登记能力项。");
            return;
          }
          for (var row : rows) {
            int color =
                row.verified() && row.available()
                    ? t.success()
                    : row.available() ? t.warning() : t.textSecondary();
            String ver = row.version().isBlank() ? "" : " · v" + row.version();
            ui.coloredText(
                row.displayName() + " [" + row.id() + "] · " + row.statusLabel() + ver, color);
            if (!row.detail().isBlank()) ui.mutedText(row.detail());
          }
        });
  }
}
