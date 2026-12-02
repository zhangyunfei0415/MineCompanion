package dev.mibao.companion.neo.ui;

import dev.mibao.companion.neo.contract.NeoSettingsPort;
import dev.mibao.companion.neo.contract.WorkJournalPort;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.client.Minecraft;

/**
 * G4Neon Settings Views for NeoForge 1.21.1: 7 tabs, live {@link NeoSettingsCatalog} search,
 * dirty-state tracking, and the unified「角色与人设」工坊 backed solely by {@link NeoSettingsPort}.
 */
final class NeoSettingsViews {
  private final NeoWorkbenchScreen ui;
  private int personaDocTab;
  private UUID selectedPlayer;

  NeoSettingsViews(NeoWorkbenchScreen ui) {
    this.ui = ui;
  }

  void render(int page) {
    String q = ui.settingsQuery().trim();
    if (!q.isEmpty()) {
      renderSearchResults(q);
      return;
    }
    switch (page) {
      case 0 -> modelsAndProfiles();
      case 1 -> connectionAndWakeup();
      case 2 -> personaAndCharacter();
      case 3 -> permissions();
      case 4 -> input();
      case 5 -> appearance();
      default -> maintenance();
    }
  }

  private void renderSearchResults(String query) {
    NeoUiTheme t = ui.theme();
    var hits = NeoSettingsCatalog.search(query);
    ui.card(
        "设置搜索结果",
        hits.size() + " 项",
        hits.isEmpty() ? t.warning() : t.accent(),
        () -> {
          if (hits.isEmpty()) {
            ui.mutedText("未找到与「" + query + "」匹配的设置项；可尝试：配置档、唤醒、人设、别名、模板、授权、主题、账本。");
          } else {
            ui.mutedText("点击下方条目直接跳转到对应设置页面：");
          }
          ui.button("清空搜索条件", ui::clearSettingsQuery);
        });
    for (var entry : hits) {
      ui.card(
          entry.title(),
          entry.category(),
          t.accent(),
          () -> {
            ui.mutedText(entry.summary());
            ui.primaryButton(
                "前往 · " + entry.category(),
                () -> {
                  ui.clearSettingsQueryOnly();
                  ui.go(true, entry.page());
                });
          });
    }
  }

  private void modelsAndProfiles() {
    NeoUiTheme t = ui.theme();
    NeoSettingsPort settings = ui.settingsPort();
    NeoSettingsPort.SettingsSnapshot snap = settings.snapshot();

    ui.card(
        "规划入口与模型配置档",
        "HARNESS".equals(snap.driver()) ? "Harness 驱动" : "API 驱动",
        t.accent(),
        () -> {
          ui.mutedText(
              "主模型配置档 ID："
                  + (snap.activeMainProfileId() == null || snap.activeMainProfileId().isBlank()
                      ? "默认"
                      : snap.activeMainProfileId()));
          ui.mutedText(
              "判断层配置档 ID："
                  + (snap.activeDecisionProfileId() == null
                          || snap.activeDecisionProfileId().isBlank()
                      ? "默认 / 关闭"
                      : snap.activeDecisionProfileId()));
          ui.field(
              "model/main_profile",
              "主模型配置档 ID",
              safe(snap.activeMainProfileId()),
              v -> {});
          ui.field(
              "model/decision_profile",
              "判断层配置档 ID",
              safe(snap.activeDecisionProfileId()),
              v -> {});
          ui.row(
              "保存配置档 ID",
              () -> {
                ui.saveDrafts();
                String mainId = NeoUiText.clean(ui.value("model/main_profile", safe(snap.activeMainProfileId())), 64).trim();
                String decId = NeoUiText.clean(ui.value("model/decision_profile", safe(snap.activeDecisionProfileId())), 64).trim();
                settings.update(
                    s -> {
                      s.activeMainProfileId = mainId;
                      s.activeDecisionProfileId = decId;
                    });
                ui.clearDrafts("model/");
                ui.setStatus("已保存模型配置档标识");
                ui.rebuild();
              },
              "前往接入与唤醒",
              () -> ui.go(true, 1));
        });
  }

  private void connectionAndWakeup() {
    NeoUiTheme t = ui.theme();
    NeoSettingsPort settings = ui.settingsPort();
    NeoSettingsPort.SettingsSnapshot snap = settings.snapshot();
    String driver = snap.driver() == null || snap.driver().isBlank() ? "HARNESS" : snap.driver();
    String judgeMode =
        snap.mentionJudgeMode() == null || snap.mentionJudgeMode().isBlank()
            ? "MAIN_FIRST"
            : snap.mentionJudgeMode();
    int followupSec = Math.max(0, Math.min(3600, snap.mentionFollowupSeconds()));

    ui.card(
        "规划入口（API 模型 / 本地 Harness）",
        "HARNESS".equals(driver) ? "Harness (MCP)" : "API 模型",
        "HARNESS".equals(driver) ? t.success() : t.accent(),
        () -> {
          ui.segmentRow(
              List.of(
                  new NeoWorkbenchScreen.SegmentOption(
                      "API 模型",
                      "API".equals(driver),
                      () -> {
                        settings.update(s -> s.driver = "API");
                        ui.setStatus("已切换规划入口为 API 模型");
                        ui.rebuild();
                      }),
                  new NeoWorkbenchScreen.SegmentOption(
                      "本地 Harness (MCP)",
                      "HARNESS".equals(driver),
                      () -> {
                        settings.update(s -> s.driver = "HARNESS");
                        ui.setStatus("已切换规划入口为本地 Harness (MCP)");
                        ui.rebuild();
                      })));
          ui.mutedText(ui.host().harnessSummary());
        });

    ui.card(
        "多人 @ 识别、模型裁决与续话",
        ("DECISION_FIRST".equals(judgeMode)
                ? "判断层优先"
                : "RULES_ONLY".equals(judgeMode) ? "仅本地规则" : "主模型优先")
            + " · 续话 "
            + formatDurationLabel(followupSec),
        t.accent(),
        () -> {
          ui.segmentRow(
              List.of(
                  new NeoWorkbenchScreen.SegmentOption(
                      "优先主模型 (推荐)",
                      "MAIN_FIRST".equals(judgeMode),
                      () -> {
                        settings.update(s -> s.mentionJudgeMode = "MAIN_FIRST");
                        ui.setStatus("已设为优先主模型做 @ 语义裁决");
                        ui.rebuild();
                      }),
                  new NeoWorkbenchScreen.SegmentOption(
                      "优先判断层",
                      "DECISION_FIRST".equals(judgeMode),
                      () -> {
                        settings.update(s -> s.mentionJudgeMode = "DECISION_FIRST");
                        ui.setStatus("已设为优先判断层做 @ 语义裁决");
                        ui.rebuild();
                      }),
                  new NeoWorkbenchScreen.SegmentOption(
                      "仅本地规则",
                      "RULES_ONLY".equals(judgeMode),
                      () -> {
                        settings.update(s -> s.mentionJudgeMode = "RULES_ONLY");
                        ui.setStatus("已切换为纯本地确定性规则路由");
                        ui.rebuild();
                      })));

          ui.segmentRow(
              List.of(
                  followupPresetOption("关闭 (0秒)", 0, followupSec),
                  followupPresetOption("90秒 (默认)", 90, followupSec),
                  followupPresetOption("5分钟", 300, followupSec),
                  followupPresetOption("30分钟", 1800, followupSec)));
          ui.field(
              "mention/followup_sec",
              "自定义续话秒数（0 关闭，或 15..3600 秒）",
              Integer.toString(followupSec),
              v -> {});
          ui.row(
              "应用续话时长",
              () -> {
                ui.saveDrafts();
                int sec;
                try {
                  sec =
                      Integer.parseInt(
                          ui.value("mention/followup_sec", Integer.toString(followupSec)).trim());
                } catch (NumberFormatException e) {
                  ui.setStatus("续话秒数须为整数（0 或 15..3600）");
                  ui.rebuild();
                  return;
                }
                if (sec != 0 && (sec < 15 || sec > 3600)) {
                  ui.setStatus("续话秒数范围须为 0 或 15..3600");
                  ui.rebuild();
                  return;
                }
                settings.update(s -> s.mentionFollowupSeconds = sec);
                ui.clearDrafts("mention/followup_sec");
                ui.setStatus("免 @ 续话窗口已设为：" + formatDurationLabel(sec));
                ui.rebuild();
              },
              "恢复默认 90秒",
              () -> {
                settings.update(s -> s.mentionFollowupSeconds = 90);
                ui.clearDrafts("mention/followup_sec");
                ui.setStatus("已恢复默认 90 秒免 @ 续话窗口");
                ui.rebuild();
              });

          ui.toggleRow(
              "连续补句短窗口合并（1 秒内同一玩家连发自动合单）",
              () -> settings.snapshot().mentionBurstMerge(),
              v -> settings.update(s -> s.mentionBurstMerge = v),
              false,
              snap.mentionBurstMerge() ? "开启" : "关闭",
              t.accent());

          ui.field(
              "mention/aliases",
              "额外 @ 呼唤别名（与「角色与人设」共享草稿，逗号分隔）",
              safe(snap.mentionAliases()),
              v -> {});
          ui.row(
              "保存呼唤别名",
              () -> {
                ui.saveDrafts();
                String aliases =
                    NeoUiText.clean(ui.value("mention/aliases", safe(snap.mentionAliases())), 120)
                        .trim();
                settings.update(s -> s.mentionAliases = aliases);
                ui.clearDrafts("mention/aliases");
                ui.setStatus(aliases.isEmpty() ? "已清空额外呼唤别名" : "已保存额外呼唤别名：" + aliases);
                ui.rebuild();
              },
              "前往「角色与人设」",
              () -> ui.go(true, 2));
        });

    ui.card(
        "Harness 主动唤醒（仅本机 127.0.0.1 回环）",
        snap.harnessWakeEnabled() ? "唤醒开启" : "仅轮询",
        snap.harnessWakeEnabled() ? t.success() : t.textMuted(),
        () -> {
          ui.toggleRow(
              "收到多人派工/只读@时主动唤醒本机 Harness 桥接",
              () -> settings.snapshot().harnessWakeEnabled(),
              v -> settings.update(s -> s.harnessWakeEnabled = v),
              false,
              snap.harnessWakeEnabled() ? "开启" : "关闭",
              t.accent());
          ui.field(
              "wakeup/endpoint",
              "回环唤醒 URL（仅允许 127.0.0.1 / localhost / [::1]）",
              safe(snap.harnessWakeUrl()),
              v -> {});
          ui.primaryButton(
              "保存唤醒 URL",
              () -> {
                ui.saveDrafts();
                String ep =
                    NeoUiText.clean(ui.value("wakeup/endpoint", safe(snap.harnessWakeUrl())), 256)
                        .trim();
                settings.update(s -> s.harnessWakeUrl = ep);
                ui.clearDrafts("wakeup/endpoint");
                ui.setStatus("已保存本机唤醒 URL");
                ui.rebuild();
              });
        });
  }

  private void personaAndCharacter() {
    NeoUiTheme t = ui.theme();
    NeoSettingsPort settings = ui.settingsPort();
    NeoSettingsPort.SettingsSnapshot snap = settings.snapshot();
    var mc = Minecraft.getInstance();
    String gamePlayerName = mc.player == null ? "" : mc.player.getGameProfile().getName();

    String savedName = safe(snap.name()).isBlank() ? "小勤" : snap.name();
    String savedAliases = safe(snap.mentionAliases());
    String draftBotName = ui.value("persona/name", savedName);
    String draftAliases = ui.value("mention/aliases", savedAliases);
    var activeTriggers =
        NeoPersonaPresets.activeMentionTriggers(draftBotName, gamePlayerName, draftAliases);
    var triggerBadges = new ArrayList<NeoWorkbenchScreen.BadgeItem>();
    for (int i = 0; i < activeTriggers.size(); i++) {
      String tok = activeTriggers.get(i);
      String prefix =
          i == 0
              ? "主称呼 @"
              : (!gamePlayerName.isBlank() && tok.equalsIgnoreCase(gamePlayerName))
                  ? "游戏ID @"
                  : "别名 @";
      triggerBadges.add(
          new NeoWorkbenchScreen.BadgeItem(prefix + tok, i == 0 ? t.accent() : t.accentAlt()));
    }

    ui.card(
        "伙伴名片与 @ 呼唤身份",
        "@" + (draftBotName.isBlank() ? savedName : draftBotName.strip()),
        t.accent(),
        () -> {
          ui.field("persona/name", "伙伴昵称（同时作为主 @ 呼唤词与唤醒名）", savedName, v -> {});
          ui.field(
              "mention/aliases",
              "额外 @ 呼唤别名（可选，逗号分隔，如：小勤,勤宝；改名后旧称呼可留在这里）",
              savedAliases,
              v -> {});
          if (!triggerBadges.isEmpty()) {
            ui.mutedText("当前生效的多人 @ 唤醒词（点击下方保存后生效）：");
            ui.badgeGrid(triggerBadges);
          }
          ui.field("persona/owner", "主人玩家 ID", safe(snap.owner()), v -> {});
          ui.flowField("persona/goal", "长期成长目标", safe(snap.goal()), 2000, v -> {});
          ui.primaryButton(
              "保存身份、别名与目标",
              () -> {
                ui.saveDrafts();
                String nm = NeoUiText.clean(ui.value("persona/name", savedName), 32).trim();
                if (nm.isBlank()) {
                  ui.setStatus("伙伴昵称不能为空");
                  ui.rebuild();
                  return;
                }
                String aliases =
                    NeoUiText.clean(ui.value("mention/aliases", savedAliases), 120).trim();
                String owner =
                    NeoUiText.clean(ui.value("persona/owner", safe(snap.owner())), 32).trim();
                String goal = NeoUiText.clean(ui.value("persona/goal", safe(snap.goal())), 2000);
                try {
                  settings.update(
                      s -> {
                        s.name = nm;
                        s.mentionAliases = aliases;
                        s.owner = owner;
                        s.goal = goal;
                      });
                  ui.clearDrafts("persona/name");
                  ui.clearDrafts("persona/owner");
                  ui.clearDrafts("persona/goal");
                  ui.clearDrafts("mention/aliases");
                  ui.setStatus("已保存身份与目标；当前主 @ 呼唤词为 @" + nm);
                } catch (Exception e) {
                  ui.setStatus("保存身份失败：" + NeoUiText.clean(e.getMessage(), 120));
                }
                ui.rebuild();
              });
        });

    String savedPersona =
        settings.personaText() == null || settings.personaText().isBlank()
            ? NeoPersonaPresets.DEFAULT_PERSONA
            : settings.personaText();
    String savedPrefs = safe(settings.preferencesText());
    boolean docDirty =
        ui.hasDraftPrefix("persona/doc_persona") || ui.hasDraftPrefix("persona/doc_prefs");

    ui.card(
        "人设与偏好工坊（跨世界共享）",
        (snap.conversationMemory() ? "记忆开" : "记忆关") + (docDirty ? " · 未保存" : ""),
        docDirty ? t.warning() : t.accent(),
        () -> {
          ui.segmentRow(
              List.of(
                  new NeoWorkbenchScreen.SegmentOption(
                      "人设正文 (persona.md)",
                      personaDocTab == 0,
                      () -> {
                        ui.saveDrafts();
                        personaDocTab = 0;
                        ui.rebuild();
                      }),
                  new NeoWorkbenchScreen.SegmentOption(
                      "跨世界偏好 (preferences.md)",
                      personaDocTab == 1,
                      () -> {
                        ui.saveDrafts();
                        personaDocTab = 1;
                        ui.rebuild();
                      }),
                  new NeoWorkbenchScreen.SegmentOption(
                      "生效上下文预览",
                      personaDocTab == 2,
                      () -> {
                        ui.saveDrafts();
                        personaDocTab = 2;
                        ui.rebuild();
                      })));

          if (personaDocTab == 0) {
            ui.mutedText("一键载入 AI 娘人设模板（仅填入下方草稿，点「保存人设文档」后正式生效）：");
            var presetOpts = new ArrayList<NeoWorkbenchScreen.SegmentOption>();
            String curText = ui.value("persona/doc_persona", savedPersona).trim();
            for (var preset : NeoPersonaPresets.all()) {
              presetOpts.add(
                  new NeoWorkbenchScreen.SegmentOption(
                      preset.label(),
                      curText.equals(preset.content().trim()),
                      () -> {
                        ui.saveDrafts();
                        ui.draftStore()
                            .stageDocWithUndo(
                                "persona/doc_persona",
                                "persona/prev_persona",
                                preset.content(),
                                savedPersona);
                        ui.setStatus(
                            "已载入「" + preset.label() + "」模板草稿（" + preset.tagline() + "），确认后请点保存");
                        ui.rebuild();
                      }));
            }
            ui.segmentRow(presetOpts);

            ui.multiLineField(
                "persona/doc_persona",
                "人设正文（可直接编辑或粘贴，跨世界共享）",
                savedPersona,
                6000,
                118,
                v -> {});
            String curPersona = ui.value("persona/doc_persona", savedPersona);
            ui.mutedText("字数：" + curPersona.length() + " / 6000 · 保存时会自动备份上一版本");
            ui.row(
                "保存人设文档",
                () -> {
                  ui.saveDrafts();
                  String text = ui.value("persona/doc_persona", savedPersona);
                  try {
                    settings.savePersona(text);
                    ui.clearDrafts("persona/doc_persona");
                    ui.clearDrafts("persona/prev_persona");
                    ui.setStatus("已保存人设文档 persona.md（旧文件已自动备份）");
                  } catch (Exception e) {
                    ui.setStatus("保存人设失败：" + NeoUiText.clean(e.getMessage(), 120));
                  }
                  ui.rebuild();
                },
                "撤销未保存改动",
                () -> {
                  ui.clearDrafts("persona/doc_persona");
                  ui.clearDrafts("persona/prev_persona");
                  ui.setStatus("已撤销未保存的人设草稿");
                  ui.rebuild();
                });
            if (ui.hasDraftKey("persona/prev_persona")) {
              ui.button(
                  "恢复载入/粘贴前草稿",
                  () -> {
                    ui.draftStore()
                        .undoDoc("persona/doc_persona", "persona/prev_persona", savedPersona);
                    ui.setStatus("已退回上一步人设草稿");
                    ui.rebuild();
                  });
            }
            ui.row(
                "从剪贴板导入",
                () -> {
                  ui.saveDrafts();
                  String clip = NeoUiText.clean(mc.keyboardHandler.getClipboard(), 6000);
                  if (clip.isBlank()) {
                    ui.setStatus("剪贴板为空");
                  } else {
                    ui.draftStore()
                        .stageDocWithUndo(
                            "persona/doc_persona", "persona/prev_persona", clip, savedPersona);
                    ui.setStatus("已将剪贴板内容填入人设草稿，检查无误后请点保存");
                  }
                  ui.rebuild();
                },
                "复制到剪贴板",
                () -> {
                  ui.saveDrafts();
                  mc.keyboardHandler.setClipboard(ui.value("persona/doc_persona", savedPersona));
                  ui.setStatus("已复制人设正文到剪贴板");
                  ui.rebuild();
                });
            ui.row(
                "打开人设文件夹",
                () -> {
                  ui.host().openPersonaFolder();
                  ui.setStatus("已尝试打开 companion 人设目录，可直接编辑后点右侧重载");
                  ui.rebuild();
                },
                "从磁盘重新读取",
                () -> {
                  ui.clearDrafts("persona/doc_persona");
                  ui.clearDrafts("persona/prev_persona");
                  ui.setStatus("已从磁盘重新读取 persona.md");
                  ui.rebuild();
                });
          } else if (personaDocTab == 1) {
            ui.multiLineField(
                "persona/doc_prefs",
                "跨世界偏好（称呼习惯、汇报详略、工作禁忌；不写入坐标与库存）",
                savedPrefs,
                4000,
                118,
                v -> {});
            String curPrefs = ui.value("persona/doc_prefs", savedPrefs);
            ui.mutedText("字数：" + curPrefs.length() + " / 4000 · 保存时会自动备份上一版本");
            ui.row(
                "保存偏好文档",
                () -> {
                  ui.saveDrafts();
                  String text = ui.value("persona/doc_prefs", savedPrefs);
                  try {
                    settings.savePreferences(text);
                    ui.clearDrafts("persona/doc_prefs");
                    ui.clearDrafts("persona/prev_prefs");
                    ui.setStatus("已保存跨世界偏好 preferences.md（旧文件已自动备份）");
                  } catch (Exception e) {
                    ui.setStatus("保存偏好失败：" + NeoUiText.clean(e.getMessage(), 120));
                  }
                  ui.rebuild();
                },
                "撤销未保存改动",
                () -> {
                  ui.clearDrafts("persona/doc_prefs");
                  ui.clearDrafts("persona/prev_prefs");
                  ui.setStatus("已撤销未保存的偏好草稿");
                  ui.rebuild();
                });
            if (ui.hasDraftKey("persona/prev_prefs")) {
              ui.button(
                  "恢复粘贴前偏好草稿",
                  () -> {
                    ui.draftStore()
                        .undoDoc("persona/doc_prefs", "persona/prev_prefs", savedPrefs);
                    ui.setStatus("已退回上一步偏好草稿");
                    ui.rebuild();
                  });
            }
            ui.row(
                "从剪贴板导入",
                () -> {
                  ui.saveDrafts();
                  String clip = NeoUiText.clean(mc.keyboardHandler.getClipboard(), 4000);
                  if (clip.isBlank()) {
                    ui.setStatus("剪贴板为空");
                  } else {
                    ui.draftStore()
                        .stageDocWithUndo(
                            "persona/doc_prefs", "persona/prev_prefs", clip, savedPrefs);
                    ui.setStatus("已将剪贴板内容填入偏好草稿，请点保存使其生效");
                  }
                  ui.rebuild();
                },
                "复制到剪贴板",
                () -> {
                  ui.saveDrafts();
                  mc.keyboardHandler.setClipboard(ui.value("persona/doc_prefs", savedPrefs));
                  ui.setStatus("已复制偏好文档到剪贴板");
                  ui.rebuild();
                });
            ui.row(
                "打开人设文件夹",
                () -> {
                  ui.host().openPersonaFolder();
                  ui.setStatus("已尝试打开 companion 人设目录");
                  ui.rebuild();
                },
                "从磁盘重新读取",
                () -> {
                  ui.clearDrafts("persona/doc_prefs");
                  ui.clearDrafts("persona/prev_prefs");
                  ui.setStatus("已从磁盘重新读取 preferences.md");
                  ui.rebuild();
                });
          } else {
            ui.mutedText("当前生效 @ 称呼：" + String.join(" / ", activeTriggers));
            ui.mutedText(
                "当前草稿/编辑预览 (persona.md"
                    + (ui.hasDraftPrefix("persona/doc_persona") ? " · 含未保存草稿" : "")
                    + ")：");
            ui.text(NeoUiText.clean(ui.value("persona/doc_persona", savedPersona), 600));
            ui.mutedText(
                "当前草稿/编辑预览 (preferences.md"
                    + (ui.hasDraftPrefix("persona/doc_prefs") ? " · 含未保存草稿" : "")
                    + ")：");
            String pPreview = ui.value("persona/doc_prefs", savedPrefs);
            ui.text(pPreview.isBlank() ? "（尚未设置跨世界偏好）" : NeoUiText.clean(pPreview, 400));
            ui.button(
                "复制已保存完整人设上下文",
                () -> {
                  ui.saveDrafts();
                  String fullCtx =
                      "伙伴名称："
                          + savedName
                          + "\n@呼唤词："
                          + String.join(", ", activeTriggers)
                          + "\n成长目标："
                          + safe(snap.goal())
                          + "\n\n[persona.md]\n"
                          + savedPersona
                          + (savedPrefs.isBlank() ? "" : "\n\n[preferences.md]\n" + savedPrefs);
                  mc.keyboardHandler.setClipboard(fullCtx);
                  ui.setStatus(
                      docDirty
                          ? "已复制磁盘已保存上下文（未保存草稿尚未写入，请先点保存）"
                          : "已复制已保存人设+偏好上下文摘要");
                  ui.rebuild();
                });
          }

          ui.toggleRow(
              "启用本世界对话上下文记忆（仅作背景参考，不重放旧动作）",
              () -> settings.snapshot().conversationMemory(),
              v -> settings.update(s -> s.conversationMemory = v),
              false,
              snap.conversationMemory() ? "开启" : "关闭",
              t.accent());
          ui.button("前往账本「记忆与对话」查看记录", () -> ui.go(false, 7));
        });

    String avatar = snap.avatar() == null || snap.avatar().isBlank() ? "DEEPSEEK" : snap.avatar();
    String avatarStyle =
        snap.avatarStyle() == null || snap.avatarStyle().isBlank() ? "MOE" : snap.avatarStyle();
    ui.card(
        "角色立绘形象与公屏通道",
        "OFF".equals(avatarStyle)
            ? "立绘关闭"
            : switch (avatar) {
              case "CHATGPT" -> "ChatGPT龙娘";
              case "GEMINI" -> "Gemini星灵";
              default -> "DeepSeek鲸娘";
            },
        t.accentAlt(),
        () -> {
          ui.segmentRow(
              List.of(
                  new NeoWorkbenchScreen.SegmentOption(
                      "DeepSeek鲸娘",
                      "DEEPSEEK".equals(avatar),
                      () -> {
                        settings.update(s -> s.avatar = "DEEPSEEK");
                        ui.rebuild();
                      }),
                  new NeoWorkbenchScreen.SegmentOption(
                      "ChatGPT龙娘",
                      "CHATGPT".equals(avatar),
                      () -> {
                        settings.update(s -> s.avatar = "CHATGPT");
                        ui.rebuild();
                      }),
                  new NeoWorkbenchScreen.SegmentOption(
                      "Gemini星灵",
                      "GEMINI".equals(avatar),
                      () -> {
                        settings.update(s -> s.avatar = "GEMINI");
                        ui.rebuild();
                      })));
          ui.segmentRow(
              List.of(
                  new NeoWorkbenchScreen.SegmentOption(
                      "二次元立绘 (MOE)",
                      "MOE".equals(avatarStyle),
                      () -> {
                        settings.update(s -> s.avatarStyle = "MOE");
                        ui.rebuild();
                      }),
                  new NeoWorkbenchScreen.SegmentOption(
                      "方块像素 (MC)",
                      "MC".equals(avatarStyle),
                      () -> {
                        settings.update(s -> s.avatarStyle = "MC");
                        ui.rebuild();
                      }),
                  new NeoWorkbenchScreen.SegmentOption(
                      "关闭立绘 (OFF)",
                      "OFF".equals(avatarStyle),
                      () -> {
                        settings.update(s -> s.avatarStyle = "OFF");
                        ui.rebuild();
                      })));
          ui.mutedText("提示：上方「人设与偏好工坊」已内置与这三位角色对应的 AI 娘性格模板，可按需一键填入。");
          ui.toggleRow(
              "AI 回复同步到公屏（关闭则仅显示在本地侧栏）",
              () -> settings.snapshot().publicReply(),
              v -> settings.update(s -> s.publicReply = v),
              true,
              "对外可见",
              t.warning());
          ui.toggleRow(
              "允许未授权访客 @ 仅安全聊天（只读隔离）",
              () -> settings.snapshot().allowGuestChat(),
              v -> settings.update(s -> s.allowGuestChat = v),
              true,
              "访客隔离",
              t.warning());
        });
  }

  private void permissions() {
    NeoUiTheme t = ui.theme();
    NeoSettingsPort settings = ui.settingsPort();
    NeoSettingsPort.SettingsSnapshot snap = settings.snapshot();
    var authPlayers = settings.authorizedPlayers();

    ui.card(
        "外部通道与安全护栏",
        authPlayers.size() + " 位已授权",
        t.danger(),
        () -> {
          ui.toggleRow(
              "回复公屏（关闭则仅显示在本地侧栏）",
              () -> settings.snapshot().publicReply(),
              v -> settings.update(s -> s.publicReply = v),
              true,
              "对外可见",
              t.warning());
          ui.toggleRow(
              "允许未授权访客 @ 仅安全聊天（只读，严禁任何写操作）",
              () -> settings.snapshot().allowGuestChat(),
              v -> settings.update(s -> s.allowGuestChat = v),
              true,
              "访客隔离",
              t.warning());
          ui.mutedText("1.21.1 Phase 1/2 严格隔离外部指令与储物交互，所有动作仍由本地 Harness/合约门控。");
        });

    var others = ui.onlinePlayers();
    var chosen =
        others.stream()
            .filter(p -> p.uuid().equals(selectedPlayer))
            .findFirst()
            .orElse(others.isEmpty() ? null : others.getFirst());
    selectedPlayer = chosen == null ? null : chosen.uuid();

    ui.card(
        "多人 @ 权限授权管理",
        settings.harnessEnabled() ? "Harness 已开启" : "未开启 Harness",
        settings.harnessEnabled() ? t.success() : t.textMuted(),
        () -> {
          if (chosen == null) {
            ui.mutedText("当前服务器/世界暂无其他在线玩家。");
          } else {
            boolean granted = authPlayers.contains(chosen.uuid());
            ui.button(
                "切换选中玩家 · " + chosen.name() + (others.size() > 1 ? " (点击切换)" : ""),
                () -> {
                  int idx = others.indexOf(chosen);
                  selectedPlayer = others.get((idx + 1) % others.size()).uuid();
                  ui.rebuild();
                });
            ui.primaryButton(
                granted ? "撤销 " + chosen.name() + " 的 @ 权限" : "允许 " + chosen.name() + " @ 伙伴",
                () -> {
                  boolean ok =
                      granted
                          ? settings.revokePlayer(chosen.uuid())
                          : settings.authorizePlayer(chosen.uuid());
                  ui.setStatus(ok ? "已更新玩家授权状态" : "请先进入世界并启用 Harness");
                  ui.rebuild();
                });
          }
          if (!authPlayers.isEmpty()) {
            ui.mutedText("当前世界已授权 UUID 数量：" + authPlayers.size());
          }
        });
  }

  private void input() {
    NeoUiTheme t = ui.theme();
    ui.card(
        "NeoForge 1.21.1 快捷键与输入隔离",
        "Phase 1/2",
        t.accent(),
        () -> {
          ui.keybindRow("打开伙伴工作台面板", "F8");
          ui.keybindRow("紧急停止接管（含界面内）", "F9");
          ui.mutedText("所有虚拟键鼠输入均与真实玩家按键隔离，急停热键在打开本界面时仍即时生效。");
          ui.button(
              ui.host().watchActive() ? "退出脱手观看" : "观看模式 · 5 秒（F9 随时结束）",
              () -> {
                ui.host().toggleWatch();
                ui.rebuild();
              });
        });
  }

  private void appearance() {
    NeoUiTheme t = ui.theme();
    ui.card(
        "视觉主题工坊",
        t.shortBadge(),
        t.accent(),
        () -> {
          ui.mutedText("含 Gemini 暗夜极光 / 晨曦亮色、DeepSeek 深海蓝、纸白、终端与原版橡木 6 套主题，点选即时换肤。");
          ui.swatchRow(NeoUiTheme.ALL);
        });

    ui.card(
        "角色立绘与快捷跳转",
        safe(ui.settingsPort().snapshot().avatar()),
        t.accentAlt(),
        () ->
            ui.primaryButton("前往「角色与人设」配置立绘与模板", () -> ui.go(true, 2)));
  }

  private void maintenance() {
    NeoUiTheme t = ui.theme();
    WorkJournalPort journal = ui.journalPort();
    String scope = ui.host().worldScope();
    var list = journal == null ? List.<WorkJournalPort.WorkOrder>of() : journal.list(scope, "", "", 0, 20);
    var caps = ui.capabilityRegistry();

    ui.card(
        "跨驱动持久化工作账本摘要",
        list.size() + " 条",
        list.isEmpty() ? t.textMuted() : t.accent(),
        () -> {
          ui.mutedText("WorkJournal 按世界隔离保存工单状态、认领代际与服务端核实交付进度。");
          ui.row(
              "前往账本「记忆与对话」",
              () -> ui.go(false, 7),
              "查看模组能力矩阵",
              () -> ui.openNotice(caps == null ? "{}" : caps.toJson().toString()));
        });
  }

  private NeoWorkbenchScreen.SegmentOption followupPresetOption(
      String label, int seconds, int current) {
    return new NeoWorkbenchScreen.SegmentOption(
        label,
        current == seconds,
        () -> {
          ui.settingsPort().update(s -> s.mentionFollowupSeconds = seconds);
          ui.clearDrafts("mention/followup_sec");
          ui.setStatus("免 @ 续话窗口已设为：" + formatDurationLabel(seconds));
          ui.rebuild();
        });
  }

  private static String formatDurationLabel(int seconds) {
    if (seconds <= 0) return "关闭";
    if (seconds < 120) return seconds + " 秒";
    if (seconds == 3600) return "1 小时";
    if (seconds % 60 == 0) return (seconds / 60) + " 分钟";
    return seconds + " 秒";
  }

  private static String safe(String s) {
    return s == null ? "" : s;
  }
}
