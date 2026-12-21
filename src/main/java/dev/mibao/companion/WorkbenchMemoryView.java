package dev.mibao.companion;

import com.google.gson.JsonObject;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import net.minecraft.client.Minecraft;

/**
 * Player-observable Memory, Dialogue, Work Ledger & Identity Snapshot tab (Ledger Tab 7).
 * Read-only observational view with bounded slices so large logs never freeze the UI thread.
 */
final class WorkbenchMemoryView {
  private static final DateTimeFormatter TIME_FMT =
      DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

  private final WorkbenchScreen ui;
  private int subTab;

  WorkbenchMemoryView(WorkbenchScreen ui) {
    this.ui = ui;
  }

  void render() {
    UiTheme t = ui.theme();
    ui.segmentRow(
        List.of(
            new WorkbenchScreen.SegmentOption("本世界对话", subTab == 0, () -> selectSub(0)),
            new WorkbenchScreen.SegmentOption("多人工作账本", subTab == 1, () -> selectSub(1)),
            new WorkbenchScreen.SegmentOption("事实与运行日志", subTab == 2, () -> selectSub(2)),
            new WorkbenchScreen.SegmentOption("生效人设快照", subTab == 3, () -> selectSub(3))));

    switch (subTab) {
      case 1 -> renderWorkJournal(t);
      case 2 -> renderFactsAndLogs(t);
      case 3 -> renderIdentitySnapshot(t);
      default -> renderDialogue(t);
    }
  }

  private void selectSub(int next) {
    subTab = next;
    ui.resetScroll();
    ui.rebuild();
  }

  private void renderDialogue(UiTheme t) {
    var mc = Minecraft.getInstance();
    var historyLoad = CompanionIdentity.recentHistoryDiagnostic(30);
    var events = historyLoad.events();
    String botName =
        Store.config.name == null || Store.config.name.isBlank() ? "小勤" : Store.config.name;
    String apiKey = Store.config.apiKey == null ? "" : Store.config.apiKey;
    ui.card(
        "本世界对话记忆（仅作背景参考）",
        events.size() + " 条",
        t.accent(),
        () -> {
          ui.toggleRow(
              "启用本世界对话上下文记忆（重连/切换世界不重放旧动作）",
              () -> Store.config.conversationMemory,
              v -> Store.config.conversationMemory = v,
              false,
              Store.config.conversationMemory ? "开启" : "关闭",
              t.accent());
          if (!historyLoad.error().isBlank()) {
            ui.mutedText("警告：对话记录文件读取异常（原文件保留）：" + historyLoad.error());
          } else if (historyLoad.skippedMalformed() > 0) {
            ui.mutedText("提示：已自动跳过 " + historyLoad.skippedMalformed() + " 条损坏记录行，原文件保留未修改。");
          }
          ui.row(
              "打开完整伙伴手记窗口",
              () -> mc.gui.setScreen(new CompanionHistoryScreen(ui)),
              "导出对话与人设 JSON",
              () -> {
                try {
                  var path = CompanionIdentity.export();
                  ui.setStatus("已导出至：" + path.getFileName());
                } catch (Exception e) {
                  ui.setStatus("导出失败：" + Rules.clean(e.getMessage(), 120));
                }
                ui.rebuild();
              });
        });

    ui.card(
        "最近交流记录（倒序显示最近 30 条）",
        botName,
        t.accentAlt(),
        () -> {
          if (events.isEmpty()) {
            ui.mutedText(
                historyLoad.error().isBlank()
                    ? "当前世界暂无持久化对话记忆；开启接管并与伙伴交流后会自动记录于此。"
                    : "对话文件当前无法解析，请检查文件状态后重试。");
            return;
          }
          for (int i = events.size() - 1; i >= 0; i--) {
            var ev = events.get(i);
            if (ev == null) continue;
            String kind = ev.kind() == null ? "" : ev.kind();
            String speaker =
                switch (kind) {
                  case "user" -> "你";
                  case "assistant" -> botName;
                  case "halt" -> "中断";
                  default -> "任务回执";
                };
            String ts = TIME_FMT.format(Instant.ofEpochMilli(ev.at()));
            String dim = ev.dimension() == null || ev.dimension().isBlank() ? "" : " · " + ev.dimension();
            ui.mutedText("[" + speaker + "] " + ts + dim);
            ui.text(Rules.clean(TaskTimeline.clean(ev.text(), apiKey), 220));
          }
        });
  }

  private void renderWorkJournal(UiTheme t) {
    JsonObject journal =
        Store.data == null
            ? new JsonObject()
            : CompanionJournal.query(Store.data.workJournal, Store.scope(), "", "", "", "", 0, 20);
    int total = journal.has("total") ? journal.get("total").getAsInt() : 0;
    var entries = journal.has("entries") ? journal.getAsJsonArray("entries") : null;

    ui.card(
        "多人工作账本（跨驱动持久可观测）",
        total + " 条记录",
        t.accent(),
        () -> {
          ui.mutedText("支持 API 与 Harness 跨驱动交接，按世界隔离，真实交付数量严格绑定物流回执。");
          ui.row(
              "多人任务队列详情",
              () -> ui.section(18, false),
              "委托结果与恢复记录",
              () -> ui.section(22, false));
        });

    ui.card(
        "工单明细（最新 20 条）",
        entries == null ? "0" : Integer.toString(entries.size()),
        t.accentAlt(),
        () -> {
          if (entries == null || entries.isEmpty()) {
            ui.mutedText("当前世界暂无多人或 @ 派工账本记录。");
            return;
          }
          for (var el : entries) {
            if (!el.isJsonObject()) continue;
            var e = el.getAsJsonObject();
            String id = Agent.str(e, "work_id", "");
            String player = Agent.str(e, "player_name", "");
            String state = Agent.str(e, "state", "");
            String owner = Agent.str(e, "claim_owner", "");
            String raw = Rules.clean(Agent.str(e, "raw_request", ""), 140);
            String note = Rules.clean(Agent.str(e, "note", ""), 120);
            String progressLine = "";
            if (e.has("progress") && e.get("progress").isJsonObject()) {
              var p = e.getAsJsonObject("progress");
              int target = Agent.number(p, "target", 0);
              int delivered = Agent.number(p, "verified_delivered", 0);
              if (target > 0 || delivered > 0) {
                progressLine = " · 已核实交付 " + delivered + "/" + target;
              }
            }
            ui.mutedText(
                id
                    + " · "
                    + player
                    + " · ["
                    + state
                    + "]"
                    + (owner.isBlank() ? "" : " · 持有=" + owner)
                    + progressLine);
            ui.text(raw);
            if (!note.isBlank()) ui.mutedText("备注：" + note);
          }
        });
  }

  private void renderFactsAndLogs(UiTheme t) {
    int factCount = Store.data != null && Store.data.facts != null ? Store.data.facts.size() : 0;
    ui.card(
        "世界事实记忆（最多展示最近 20 条）",
        factCount + " 条",
        t.accent(),
        () -> {
          ui.row(
              "库存记忆与变化",
              () -> Minecraft.getInstance().gui.setScreen(new NoticeScreen(ui, InventoryMemory.human())),
              "世界记忆与纠错",
              () -> ui.section(2, false));
          if (factCount == 0) {
            ui.mutedText("当前世界暂无记录事实。");
            return;
          }
          var facts = Store.data.facts;
          int shown = 0;
          String apiKey = Store.config.apiKey == null ? "" : Store.config.apiKey;
          for (int i = facts.size() - 1; i >= 0 && shown < 20; i--, shown++) {
            var f = facts.get(i);
            if (f == null) continue;
            ui.mutedText(
                (f.at == null || f.at.isBlank() ? "" : f.at + " · ")
                    + (f.source == null ? "" : f.source));
            ui.text(Rules.clean(TaskTimeline.clean(f.text, apiKey), 180));
          }
        });

    var timeline = TaskTimeline.view(0, 16);
    var tlEvents = timeline.has("events") ? timeline.getAsJsonArray("events") : null;
    ui.card(
        "接单与执行事件轨迹（最近 16 条）",
        (timeline.has("total") ? timeline.get("total").getAsInt() : 0) + " 条",
        t.accentAlt(),
        () -> {
          ui.button(
              "打开全屏工作过程时间线",
              () -> Minecraft.getInstance().gui.setScreen(new TaskTimelineScreen(ui)));
          if (tlEvents == null || tlEvents.isEmpty()) {
            ui.mutedText("暂无事件轨迹。");
            return;
          }
          for (var el : tlEvents) {
            if (!el.isJsonObject()) continue;
            var obj = el.getAsJsonObject();
            String kind = TaskTimeline.label(Agent.str(obj, "kind", ""));
            String title = Rules.clean(Agent.str(obj, "title", ""), 140);
            String detail = Rules.clean(Agent.str(obj, "detail", ""), 120);
            long at = obj.has("at") ? obj.get("at").getAsLong() : 0L;
            ui.mutedText("[" + kind + "] " + (at > 0 ? TIME_FMT.format(Instant.ofEpochMilli(at)) : ""));
            ui.text(title);
            if (!detail.isBlank()) ui.mutedText(detail);
          }
        });

    int journalSize = Store.data != null && Store.data.journal != null ? Store.data.journal.size() : 0;
    ui.collapsibleCard(
        "memory/runtime_journal",
        "底层运行日志摘要（最新 20 条）",
        journalSize + " 条",
        t.textMuted(),
        false,
        () -> {
          if (journalSize == 0) {
            ui.mutedText("暂无运行日志。");
            return;
          }
          var logList = Store.data.journal;
          int shown = 0;
          for (int i = logList.size() - 1; i >= 0 && shown < 20; i--, shown++) {
            ui.mutedText(TaskTimeline.clean(logList.get(i)));
          }
        });
  }

  private void renderIdentitySnapshot(UiTheme t) {
    var mc = Minecraft.getInstance();
    String botName =
        Store.config.name == null || Store.config.name.isBlank() ? "小勤" : Store.config.name;
    String ownerName = Store.config.owner == null ? "" : Store.config.owner;
    String goalText = Store.config.goal == null ? "" : Store.config.goal;
    String avatarKey = Store.config.avatar == null ? "DEEPSEEK" : Store.config.avatar;
    String avatarStyle = Store.config.avatarStyle == null ? "MOE" : Store.config.avatarStyle;
    String gameName = mc.player == null ? "" : mc.player.getGameProfile().name();
    var triggers =
        PersonaPresets.activeMentionTriggers(botName, gameName, Store.config.mentionAliases);
    var badges = new ArrayList<WorkbenchScreen.BadgeItem>();
    for (int i = 0; i < triggers.size(); i++) {
      String label = (i == 0 ? "主称呼 @" : i == 1 && triggers.get(i).equalsIgnoreCase(gameName) ? "游戏ID @" : "别名 @") + triggers.get(i);
      badges.add(new WorkbenchScreen.BadgeItem(label, i == 0 ? t.accent() : t.accentAlt()));
    }

    String avatarLabel =
        avatarStyle.equals("OFF")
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
          ui.mutedText("伙伴昵称：" + botName + " · 主人 ID：" + (ownerName.isBlank() ? "未指定" : ownerName));
          if (!badges.isEmpty()) ui.badgeGrid(badges);
          ui.primaryButton("前往设置「角色与人设」编辑", () -> ui.go(true, 2));
        });

    ui.card(
        "当前生效人设与偏好（跨世界共享）",
        Store.config.conversationMemory ? "记忆开" : "记忆关",
        t.accentAlt(),
        () -> {
          ui.mutedText("长期成长目标：");
          ui.text(goalText.isBlank() ? "（未设置）" : Rules.clean(goalText, 400));
          ui.mutedText("人设正文 (persona.md)：");
          ui.text(CompanionIdentity.persona());
          ui.mutedText("跨世界偏好 (preferences.md)：");
          String prefs = CompanionIdentity.preferences();
          ui.text(prefs.isBlank() ? "（尚未填写跨世界偏好）" : prefs);
        });
  }
}
