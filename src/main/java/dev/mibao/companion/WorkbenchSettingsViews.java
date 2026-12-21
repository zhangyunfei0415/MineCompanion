package dev.mibao.companion;

import java.util.*;
import net.minecraft.client.Minecraft;

/** Redesigned G4Neon Settings Views: card-based, live permission overview, search, dirty-state. */
final class WorkbenchSettingsViews {
  private final WorkbenchScreen ui;
  private String whitelistCategory = "left_tap";
  private String mainDraftProtocol = "";
  private int personaDocTab;

  WorkbenchSettingsViews(WorkbenchScreen ui) {
    this.ui = ui;
  }

  void render(int page) {
    String q = ui.settingsQuery().trim();
    if (!q.isEmpty()) {
      renderSearchResults(q);
      return;
    }
    renderQuickSettingsBar(ui.theme());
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

  private void renderQuickSettingsBar(UiTheme t) {
    var recSnap =
        RecoveryReview.inspect(Store.scope(), Store.data == null ? null : Store.data.checkpoints);
    int recCount = recSnap.actionable().size();
    String badge =
        recCount > 0
            ? "待核实 " + recCount + " 项"
            : ("HARNESS".equals(Store.config.driver) ? "Harness" : "API");
    int badgeColor = recCount > 0 ? t.danger() : t.accent();
    ui.collapsibleCard(
        "settings/quick",
        "高频快捷操作",
        badge,
        badgeColor,
        recCount > 0,
        () -> {
          Runnable draftCheck =
              () -> {
                ui.setStatus("当前页面存在未保存草稿，请先保存或取消草稿后再执行快捷切换。");
                ui.rebuild();
              };
          ui.row(
              "HARNESS".equals(Store.config.driver) ? "切回 API 模型" : "切换本地 Harness",
              () -> {
                if (ui.hasAnyDirtyDraft()) {
                  draftCheck.run();
                  return;
                }
                String next = "HARNESS".equals(Store.config.driver) ? "API" : "HARNESS";
                Agent.switchDriver(next);
                ui.setStatus("已安全移交并切换规划入口为：" + next);
                ui.rebuild();
              },
              "待核实订单与物料 (" + recCount + ")",
              () -> {
                if (recCount > 0) {
                  Minecraft.getInstance().gui
                      .setScreen(
                          new WorkbenchRecoveryScreen(
                              ui, recSnap.actionable().get(0).review().operation(), true));
                } else {
                  Minecraft.getInstance().gui.setScreen(new WorkbenchRecoveryScreen(ui));
                }
              });
          var cmdProf = CommandSettings.profile();
          boolean hasCreative = cmdProf.creativeBlockNbt || cmdProf.creativeItemComponents;
          ui.row(
              Store.config.navigationDetourOnly ? "导航：仅绕行（点此允许开路）" : "导航：可开路（点此切回仅绕行）",
              () -> {
                if (ui.hasAnyDirtyDraft()) {
                  draftCheck.run();
                  return;
                }
                Store.config.navigationDetourOnly = !Store.config.navigationDetourOnly;
                if (Store.config.navigationDetourOnly) Store.config.navigationBreak = false;
                Store.saveSettingsOnly();
                ui.setStatus(
                    Store.config.navigationDetourOnly
                        ? "已开启导航仅绕行（禁止破坏方块和搭路）"
                        : "已关闭仅绕行；仍受下方破坏/搭路开关与权限模式约束");
                ui.rebuild();
              },
              hasCreative ? "一键撤销创造 NBT/组件" : "指令与创造授权",
              () -> {
                if (ui.hasAnyDirtyDraft()) {
                  draftCheck.run();
                  return;
                }
                if (hasCreative) {
                  cmdProf.creativeBlockNbt = false;
                  cmdProf.creativeItemComponents = false;
                  Store.save();
                  ui.setStatus("已撤销本世界创造方块 NBT 与自用物品组件授权");
                  ui.rebuild();
                } else {
                  ui.openSettingsTarget(
                      SettingsCatalog.ALL.stream()
                          .filter(e -> "world_commands".equals(e.id()))
                          .findFirst()
                          .orElse(null));
                }
              });
        });
  }

  private void renderSearchResults(String query) {
    UiTheme t = ui.theme();
    var hits = SettingsCatalog.search(query);
    ui.card(
        "设置搜索结果",
        hits.size() + " 项",
        hits.isEmpty() ? t.warning() : t.accent(),
        () -> {
          if (hits.isEmpty()) {
            ui.mutedText("未找到与「" + query + "」匹配的设置项；可尝试：解锁、核验、租约、配频、NBT、开路、唤醒、主题。");
          } else {
            ui.mutedText("点击下方条目直接跳转到对应设置卡片、核验弹窗或编辑页：");
          }
          ui.button("清空搜索条件", ui::clearSettingsQuery);
        });
    for (var entry : hits) {
      ui.card(
          entry.title(),
          entry.category(),
          entry.opensRecovery() ? t.danger() : t.accent(),
          () -> {
            ui.mutedText(entry.summary());
            String btnLabel =
                entry.opensRecovery()
                    ? "打开待核实订单与物料"
                    : (entry.section() >= 0
                        ? "打开子页面 · " + entry.title()
                        : "前往 · " + entry.category());
            ui.primaryButton(btnLabel, () -> ui.openSettingsTarget(entry));
          });
    }
  }

  private void modelsAndProfiles() {
    UiTheme t = ui.theme();
    ModelProfileStore.ensureInitialized(Store.config);
    var activeMain = ModelProfileStore.activeMain(Store.config);
    String mainPrefix = "profile/main/";
    boolean mainDirty = ui.hasDraftPrefix(mainPrefix);

    ui.card(
        "主模型配置档（多档切换 · 凭据隔离）",
        mainDirty ? "未保存草稿" : (activeMain != null ? activeMain.displayName : Store.config.model),
        mainDirty ? t.warning() : t.accent(),
        () -> {
          ui.segmentRow(
              Store.config.modelProfiles.values().stream()
                  .map(
                      p ->
                          new WorkbenchScreen.SegmentOption(
                              p.displayName,
                              p.id.equals(Store.config.activeMainProfileId),
                              () -> {
                                try {
                                  Store.applyMainProfile(p.id);
                                  mainDraftProtocol = "";
                                  ui.clearDrafts(mainPrefix);
                                  ui.setStatus("已切换主模型配置档：" + p.displayName + "（未改权限与驱动）");
                                  ui.rebuild();
                                } catch (Exception e) {
                                  ui.setStatus("切换失败（已回滚）：" + Rules.clean(e.getMessage(), 120));
                                  ui.rebuild();
                                }
                              }))
                  .toList());

          String draftProto =
              mainDraftProtocol.isEmpty() ? Store.config.apiProtocol : mainDraftProtocol;
          ui.segmentRow(
              ProviderWire.PROTOCOLS.stream()
                  .map(
                      proto ->
                          new WorkbenchScreen.SegmentOption(
                              proto,
                              proto.equals(draftProto),
                              () -> {
                                ui.saveDrafts();
                                mainDraftProtocol = proto;
                                ui.setStatus("已选择草稿协议 " + proto + "（请点击更新或另存以持久化）");
                                ui.rebuild();
                              }))
                  .toList());

          String activeName = activeMain != null ? activeMain.displayName : "默认主模型";
          ui.field(mainPrefix + "name", "配置档名称", activeName, v -> {});
          ui.field(mainPrefix + "endpoint", "API 地址（远程 HTTPS / 本机回环 HTTP）", Store.config.endpoint, v -> {});
          ui.field(mainPrefix + "model", "模型名", Store.config.model, v -> {});
          var mainKeyBox = ui.field(mainPrefix + "key", "API Key（按站点绑定，变更站点自动隔离）", Store.config.apiKey, v -> {});
          mainKeyBox.addFormatter(
              (s, i) ->
                  net.minecraft.util.FormattedCharSequence.forward(
                      "•".repeat(s.length()), net.minecraft.network.chat.Style.EMPTY));
          ui.field(
              mainPrefix + "context_chars",
              "历史请求字符预算（12000..200000，非模型窗口）",
              Integer.toString(Store.config.contextChars),
              v -> {});
          ui.field(
              mainPrefix + "max_output",
              "输出 token 上限（256..12000）",
              Integer.toString(Store.config.maxOutput),
              v -> {});

          ui.row(
              "更新当前配置档",
              () -> saveMainProfile(false, mainPrefix, activeMain),
              "另存为新配置档",
              () -> saveMainProfile(true, mainPrefix, activeMain));
          ui.row(
              "重命名当前配置档",
              () -> {
                ui.saveDrafts();
                String newName = ui.value(mainPrefix + "name", "").trim();
                try {
                  Store.mutateSettingsChecked(
                      () -> ModelProfileStore.renameMain(Store.config, Store.config.activeMainProfileId, newName));
                  ui.clearDrafts(mainPrefix);
                  ui.setStatus("已重命名配置档为：" + newName);
                } catch (Exception e) {
                  ui.setStatus("重命名失败（已回滚）：" + Rules.clean(e.getMessage(), 120));
                }
                ui.rebuild();
              },
              "删除当前配置档",
              () -> {
                try {
                  String dead = Store.config.activeMainProfileId;
                  Store.mutateSettingsChecked(() -> ModelProfileStore.deleteMain(Store.config, dead));
                  Agent.onModelProfileApplied();
                  mainDraftProtocol = "";
                  ui.clearDrafts(mainPrefix);
                  ui.setStatus("已删除配置档并切回当前可用档位");
                } catch (Exception e) {
                  ui.setStatus("删除失败：" + Rules.clean(e.getMessage(), 120));
                }
                ui.rebuild();
              });
          ui.mutedText(ModelTier.effectiveSummary());
          ui.segmentRow(
              ModelTier.PRESETS.stream()
                  .map(
                      p ->
                          new WorkbenchScreen.SegmentOption(
                              p.label(),
                              Store.config.model.equals(p.model())
                                  && Store.config.thinkingMode.equals(p.thinkingMode()),
                              () -> ui.openNotice(ModelTier.apply(p.id()))))
                  .toList());
          ui.row(
              "打开独立连接子页",
              () -> ui.section(4, true),
              "接口兼容说明",
              () -> ui.openNotice(ApiWire.help()));
        });

    ui.card(
        "推理强度与执行风格",
        PlanningPolicy.title(Store.config.planningEffort)
            + " · "
            + (ExecutionStyle.fluent(Store.config.executionStyle) ? "快速" : "严谨"),
        t.accentAlt(),
        () -> {
          ui.strategyControls(true);
          ui.toggleRow(
              "精简模型工具菜单（按任务动态筛选）",
              () -> Store.config.compactToolMenu,
              v -> Store.config.compactToolMenu = v,
              false,
              "小模型推荐",
              t.accent());
          ui.toggleRow(
              "精简现场观察（完整槽位/NBT按需读取）",
              () -> Store.config.compactObservation,
              v -> Store.config.compactObservation = v,
              false,
              "",
              0);
        });

    // Local / Cloud Decision Layer Profiles
    var activeDec = ModelProfileStore.activeDecision(Store.config);
    boolean local = "LOCAL".equals(Store.config.decisionMode);
    boolean off = "OFF".equals(Store.config.decisionMode);
    String decPrefix = "profile/dec/";
    boolean decDirty = ui.hasDraftPrefix(decPrefix);
    ui.collapsibleCard(
        "model/decision",
        "局部判断层与配置档（候选优选）",
        decDirty ? "未保存修改" : Store.config.decisionMode,
        decDirty ? t.warning() : (off ? t.textMuted() : t.success()),
        !off || decDirty,
        () -> {
          ui.segmentRow(
              Store.config.decisionProfiles.values().stream()
                  .map(
                      p ->
                          new WorkbenchScreen.SegmentOption(
                              p.displayName,
                              p.id.equals(Store.config.activeDecisionProfileId),
                              () -> {
                                try {
                                  Store.applyDecisionProfile(p.id);
                                  ui.clearDrafts(decPrefix);
                                  ui.setStatus("已切换判断配置档：" + p.displayName + "（不改自动提交开关）");
                                } catch (Exception e) {
                                  ui.setStatus("切换失败（已回滚）：" + Rules.clean(e.getMessage(), 120));
                                }
                                ui.rebuild();
                              }))
                  .toList());
          ui.segmentRow(
              List.of(
                  decisionModeOption("关闭 OFF", "OFF"),
                  decisionModeOption("云端 CLOUD", "CLOUD"),
                  decisionModeOption("本地 LOCAL", "LOCAL")));
          ui.toggleRow(
              "允许判断后自动提交候选任务（独立开关，仍检查游戏权限）",
              () -> Store.config.decisionAutoSubmit,
              Store::setDecisionAutoSubmit,
              false,
              "",
              0);
          if (off) {
            ui.mutedText("判断层当前关闭；切换到 CLOUD 或 LOCAL 后可配置端点与多套配置档，本地服务可无密钥。");
          } else {
            String activeProto =
                local ? Store.config.decisionLocalProtocol : Store.config.decisionCloudProvider;
            ui.segmentRow(
                List.of(
                    decisionProtocolOption("GOOGLE", activeProto, local, decPrefix),
                    decisionProtocolOption("JEV", activeProto, local, decPrefix),
                    decisionProtocolOption("OPENAI", activeProto, local, decPrefix)));
            ui.field(
                decPrefix + "name",
                "判断配置档名称",
                activeDec != null ? activeDec.displayName : "判断配置档",
                v -> {});
            ui.field(
                decPrefix + "endpoint",
                "判断接口完整 URL",
                local ? Store.config.decisionLocalEndpoint : Store.config.decisionCloudEndpoint,
                v -> {});
            ui.field(
                decPrefix + "model",
                "判断模型 ID",
                local ? Store.config.decisionLocalModel : Store.config.decisionCloudModel,
                v -> {});
            var key =
                ui.field(
                    decPrefix + "key",
                    "判断 API Key（本地回环服务可留空）",
                    local ? Store.config.decisionLocalKey : Store.config.decisionCloudKey,
                    v -> {});
            key.addFormatter(
                (s, i) ->
                    net.minecraft.util.FormattedCharSequence.forward(
                        "•".repeat(s.length()), net.minecraft.network.chat.Style.EMPTY));
            ui.row(
                "更新当前判断档",
                () -> saveDecisionProfile(false, decPrefix, activeDec, local),
                "另存为新判断档",
                () -> saveDecisionProfile(true, decPrefix, activeDec, local));
            ui.row(
                "取消判断草稿",
                () -> {
                  ui.clearDrafts(decPrefix);
                  ui.setStatus("已还原判断层未保存的草稿");
                  ui.rebuild();
                },
                "删除当前判断档",
                () -> {
                  try {
                    String dead = Store.config.activeDecisionProfileId;
                    Store.mutateSettingsChecked(
                        () -> ModelProfileStore.deleteDecision(Store.config, dead));
                    DecisionService.invalidate();
                    ui.clearDrafts(decPrefix);
                    ui.setStatus("已删除判断配置档");
                  } catch (Exception e) {
                    ui.setStatus("删除失败：" + Rules.clean(e.getMessage(), 120));
                  }
                  ui.rebuild();
                });
          }
          ui.row(
              "从磁盘重载判断配置",
              () -> {
                try {
                  Store.reloadDecisionConfig();
                  ui.clearDrafts(decPrefix);
                  ui.setStatus("判断配置已从 settings.json 重载");
                } catch (Exception e) {
                  ui.setStatus("判断配置读取失败，保留现有配置");
                }
                ui.rebuild();
              },
              "判断层状态与最近结果",
              () -> ui.openNotice(DecisionService.status().toString()));
        });
  }

  private void saveMainProfile(
      boolean saveAsNew, String prefix, ModelProfileStore.MainProfile activeMain) {
    ui.saveDrafts();
    ModelProfileStore.MainProfile draft = new ModelProfileStore.MainProfile();
    draft.displayName =
        ui.value(prefix + "name", activeMain != null ? activeMain.displayName : "主模型配置").trim();
    draft.endpoint = ui.value(prefix + "endpoint", Store.config.endpoint).trim();
    draft.model = ui.value(prefix + "model", Store.config.model).trim();
    draft.apiProtocol =
        mainDraftProtocol.isEmpty() ? Store.config.apiProtocol : mainDraftProtocol;
    draft.providerProfile = Store.config.providerProfile;
    draft.planningEffort = Store.config.planningEffort;
    draft.thinkingMode = Store.config.thinkingMode;
    draft.thinkingEffort = Store.config.thinkingEffort;
    draft.nativeReasoning = Store.config.nativeReasoning;
    draft.adaptiveVerification = Store.config.adaptiveVerification;
    try {
      draft.contextChars =
          Integer.parseInt(
              ui.value(prefix + "context_chars", Integer.toString(Store.config.contextChars)).trim());
      draft.maxOutput =
          Integer.parseInt(
              ui.value(prefix + "max_output", Integer.toString(Store.config.maxOutput)).trim());
    } catch (NumberFormatException e) {
      ui.setStatus("保存失败：请求预算与输出上限须为整数（当前运行配置未改动）");
      ui.rebuild();
      return;
    }
    draft.maxTurns = Store.config.maxTurns;
    String rawKey = ui.value(prefix + "key", Store.config.apiKey).trim();
    boolean replaceSecret = !rawKey.equals(Store.config.apiKey == null ? "" : Store.config.apiKey);
    try {
      Store.mutateSettingsChecked(
          () -> {
            if (saveAsNew) {
              ModelProfileStore.saveAsMain(Store.config, draft, rawKey, true);
            } else {
              ModelProfileStore.updateMain(
                  Store.config, Store.config.activeMainProfileId, draft, rawKey, replaceSecret);
            }
          });
      Agent.onModelProfileApplied();
      mainDraftProtocol = "";
      ui.clearDrafts(prefix);
      ui.setStatus((saveAsNew ? "已另存并应用配置档：" : "已更新并应用配置档：") + draft.displayName);
    } catch (Exception e) {
      ui.setStatus("保存失败（已原子回滚）：" + Rules.clean(e.getMessage(), 140));
    }
    ui.rebuild();
  }

  private void saveDecisionProfile(
      boolean saveAsNew, String prefix, ModelProfileStore.DecisionProfile activeDec, boolean local) {
    ui.saveDrafts();
    ModelProfileStore.DecisionProfile draft = new ModelProfileStore.DecisionProfile();
    draft.displayName =
        ui.value(prefix + "name", activeDec != null ? activeDec.displayName : "判断配置档").trim();
    draft.mode = Store.config.decisionMode;
    draft.protocol = local ? Store.config.decisionLocalProtocol : Store.config.decisionCloudProvider;
    draft.endpoint =
        ui.value(
                prefix + "endpoint",
                local ? Store.config.decisionLocalEndpoint : Store.config.decisionCloudEndpoint)
            .trim();
    draft.model =
        ui.value(
                prefix + "model",
                local ? Store.config.decisionLocalModel : Store.config.decisionCloudModel)
            .trim();
    String curKey = local ? Store.config.decisionLocalKey : Store.config.decisionCloudKey;
    String rawKey = ui.value(prefix + "key", curKey == null ? "" : curKey).trim();
    boolean replaceSecret = !rawKey.equals(curKey == null ? "" : curKey);
    try {
      Store.mutateSettingsChecked(
          () -> {
            if (saveAsNew) {
              ModelProfileStore.saveAsDecision(Store.config, draft, rawKey, true);
            } else {
              ModelProfileStore.updateDecision(
                  Store.config, Store.config.activeDecisionProfileId, draft, rawKey, replaceSecret);
            }
          });
      DecisionService.invalidate();
      ui.clearDrafts(prefix);
      ui.setStatus((saveAsNew ? "已另存判断档：" : "已更新判断档：") + draft.displayName);
    } catch (Exception e) {
      ui.setStatus("保存判断档失败（已回滚）：" + Rules.clean(e.getMessage(), 140));
    }
    ui.rebuild();
  }

  private void connectionAndWakeup() {
    UiTheme t = ui.theme();
    var hs = HarnessController.status();
    boolean leaseActive = hs.get("lease_active").getAsBoolean();
    long leaseSec = hs.get("lease_remaining_ms").getAsLong() / 1000;
    var wakeStatus = HarnessWakeupService.shared().statusJson();
    String wakeCap = wakeStatus.get("capability").getAsString();

    ui.card(
        "规划入口与连接（API / 本地 Harness 移交屏障）",
        "HARNESS".equals(Store.config.driver)
            ? (leaseActive ? "Harness 在线 " + leaseSec + "s" : "Harness 待连接")
            : "API · " + Store.config.apiProtocol,
        "HARNESS".equals(Store.config.driver) ? (leaseActive ? t.success() : t.warning()) : t.accent(),
        () -> {
          ui.segmentRow(
              List.of(
                  new WorkbenchScreen.SegmentOption(
                      "API 模型",
                      "API".equals(Store.config.driver),
                      () -> {
                        Agent.switchDriver("API");
                        ui.setStatus("已移交交接摘要并切回 API 规划入口");
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "本地 Harness (MCP)",
                      "HARNESS".equals(Store.config.driver),
                      () -> {
                        Agent.switchDriver("HARNESS");
                        ui.setStatus("已移交交接摘要并切换为本地 Harness (MCP)");
                        ui.rebuild();
                      })));
          ui.mutedText(
              "当前模型："
                  + Store.config.model
                  + " ("
                  + Store.config.apiProtocol
                  + ") · 控制状态："
                  + (Agent.enabled ? (Agent.paused ? "已暂停" : "AI 接管中") : "人工控制"));
          ui.row(
              "Harness 接口与录制",
              () -> ui.section(14, true),
              "复制无凭据接入说明",
              () -> {
                Minecraft.getInstance()
                    .keyboardHandler
                    .setClipboard(
                        "Minecraft后勤伙伴 "
                            + BuildInfo.ID
                            + "；使用harness-client.py读取本机连接配置。先status、capabilities、tools，游戏中选择HARNESS并明确AI接管后connect。跨驱动交接可调用 work_journal / claim_work。");
                ui.setStatus("已复制不含令牌的接入说明");
                ui.rebuild();
              });
        });

    renderLeaseCard(t);

    String judgeMode = ModelProfileStore.normalizeMentionJudgeMode(Store.config.mentionJudgeMode);
    int followupSec =
        ModelProfileStore.normalizeMentionFollowupSeconds(Store.config.mentionFollowupSeconds);
    int mentionTtlSec = Rules.bounded(Store.config.mentionTtlSeconds, 60, 3600);
    ui.card(
        "多人 @ 识别、模型裁决与续话",
        ("DECISION_FIRST".equals(judgeMode)
                ? "判断层优先"
                : "RULES_ONLY".equals(judgeMode) ? "仅本地规则" : "主模型优先")
            + " · 续话 "
            + formatDurationLabel(followupSec),
        t.accent(),
        () -> {
          ui.mutedText("语义裁决引擎（将 @ 消息识别为 闲聊 / 只读查询 / 下单 / 改单 / 撤单 / 追问澄清）：");
          ui.segmentRow(
              List.of(
                  new WorkbenchScreen.SegmentOption(
                      "优先主模型 (推荐)",
                      "MAIN_FIRST".equals(judgeMode),
                      () -> {
                        Store.config.mentionJudgeMode = "MAIN_FIRST";
                        Store.saveSettingsOnly();
                        ui.setStatus("已设为优先主模型做 @ 语义裁决（关闭深度思考，快速短 JSON）");
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "优先判断层",
                      "DECISION_FIRST".equals(judgeMode),
                      () -> {
                        Store.config.mentionJudgeMode = "DECISION_FIRST";
                        Store.saveSettingsOnly();
                        ui.setStatus("已设为优先判断层做 @ 语义裁决");
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "仅本地规则",
                      "RULES_ONLY".equals(judgeMode),
                      () -> {
                        Store.config.mentionJudgeMode = "RULES_ONLY";
                        Store.saveSettingsOnly();
                        ui.setStatus("已切换为纯本地确定性规则路由");
                        ui.rebuild();
                      })));

          ui.mutedText("追问澄清后免 @ 续话窗口（原玩家同世界回话免重复 @；默认 90 秒，最长 1 小时）：");
          ui.segmentRow(
              List.of(
                  followupPresetOption("关闭 (0秒)", 0, followupSec),
                  followupPresetOption("90秒 (默认)", 90, followupSec),
                  followupPresetOption("5分钟", 300, followupSec)));
          ui.segmentRow(
              List.of(
                  followupPresetOption("15分钟", 900, followupSec),
                  followupPresetOption("30分钟", 1800, followupSec),
                  followupPresetOption("1小时 (上限)", 3600, followupSec)));
          ui.field(
              "mention/followup_sec",
              "自定义续话秒数（0 关闭，或 15..3600 秒）",
              Integer.toString(followupSec),
              v -> {});
          ui.row(
              "应用自定义续话时长",
              () -> {
                ui.saveDrafts();
                int sec;
                try {
                  sec =
                      Integer.parseInt(
                          ui.value("mention/followup_sec", Integer.toString(followupSec)).trim());
                } catch (NumberFormatException e) {
                  ui.setStatus("续话秒数须为整数（0 关闭，或 15..3600）");
                  ui.rebuild();
                  return;
                }
                if (sec != 0 && (sec < 15 || sec > 3600)) {
                  ui.setStatus("续话秒数范围须为 0（关闭）或 15..3600（最长 1 小时）");
                  ui.rebuild();
                  return;
                }
                Store.config.mentionFollowupSeconds = sec;
                Store.saveSettingsOnly();
                ui.clearDrafts("mention/followup_sec");
                ui.setStatus("免 @ 续话窗口已设为：" + formatDurationLabel(sec));
                ui.rebuild();
              },
              "恢复默认 90秒",
              () -> {
                Store.config.mentionFollowupSeconds = 90;
                Store.saveSettingsOnly();
                ui.clearDrafts("mention/followup_sec");
                ui.setStatus("已恢复默认 90 秒免 @ 续话窗口");
                ui.rebuild();
              });

          ui.toggleRow(
              "连续补句短窗口合并（1 秒内同一玩家连发自动合单）",
              () -> Store.config.mentionBurstMerge,
              v -> Store.config.mentionBurstMerge = v,
              false,
              Store.config.mentionBurstMerge ? "减少重复模型调用" : "关闭",
              t.accent());
          ui.toggleRow(
              "回复公屏（关闭则仅显示在本地侧栏）",
              () -> Store.config.publicReply,
              v -> Store.config.publicReply = v,
              true,
              "对外可见",
              t.warning());
          ui.toggleRow(
              "允许未授权访客 @ 仅安全聊天（只读隔离）",
              () -> Store.config.allowGuestChat,
              v -> Store.config.allowGuestChat = v,
              true,
              "访客隔离",
              t.warning());
          ui.field(
              "mention/aliases",
              "额外呼唤别名（逗号分隔，如：勤宝,管家；默认已含伙伴名和游戏ID）",
              Store.config.mentionAliases,
              v -> {});
          ui.row(
              "保存呼唤别名",
              () -> {
                ui.saveDrafts();
                String aliases =
                    Rules.clean(ui.value("mention/aliases", Store.config.mentionAliases), 120).trim();
                try {
                  Store.mutateSettingsChecked(() -> Store.config.mentionAliases = aliases);
                  ui.clearDrafts("mention/aliases");
                  ui.setStatus(aliases.isEmpty() ? "已清空额外呼唤别名" : "已保存额外呼唤别名：" + aliases);
                } catch (Exception e) {
                  ui.setStatus("呼唤别名保存失败（已回滚）：" + Rules.clean(e.getMessage(), 120));
                }
                ui.rebuild();
              },
              "管理授权成员名单",
              () -> ui.section(17, true));
          ui.mutedText(
              MentionTriageService.statusSummary()
                  + " · 进行中澄清槽位 "
                  + CommunityTasks.activeFollowupCount());
        });

    String wakePrefix = "wakeup/";
    ui.collapsibleCard(
        "conn/wakeup",
        "Harness 主动唤醒（仅本机 127.0.0.1 回环）",
        Store.config.harnessWakeEnabled ? wakeCap : "轮询 (POLL_ONLY)",
        Store.config.harnessWakeEnabled
            ? ("ACTIVE_WAKE".equals(wakeCap) ? t.success() : t.warning())
            : t.textMuted(),
        Store.config.harnessWakeEnabled || ui.hasDraftPrefix(wakePrefix),
        () -> {
          ui.toggleRow(
              "收到多人派工/只读@时主动唤醒本机 Harness 桥接",
              () -> Store.config.harnessWakeEnabled,
              v -> {
                Store.config.harnessWakeEnabled = v;
                if (v && "POLL_ONLY".equals(Store.config.harnessWakeMode)) {
                  Store.config.harnessWakeMode = "UNVERIFIED";
                } else if (!v) {
                  Store.config.harnessWakeMode = "POLL_ONLY";
                }
              },
              false,
              Store.config.harnessWakeEnabled ? Store.config.harnessWakeMode : "仅轮询",
              t.accent());
          ui.field(
              wakePrefix + "endpoint",
              "回环唤醒 URL（仅允许 127.0.0.1 / localhost / [::1]）",
              Store.config.harnessWakeEndpoint,
              v -> {});
          var wakeTok =
              ui.field(
                  wakePrefix + "token",
                  "唤醒 Bearer Token（可选，仅本机）",
                  Store.config.harnessWakeToken,
                  v -> {});
          wakeTok.addFormatter(
              (s, i) ->
                  net.minecraft.util.FormattedCharSequence.forward(
                      "•".repeat(s.length()), net.minecraft.network.chat.Style.EMPTY));
          ui.field(
              wakePrefix + "cooldown",
              "冷却时间秒（2..120，防限流连发）",
              Integer.toString(Store.config.harnessWakeCooldownSec),
              v -> {});
          ui.mutedText("提及会话内存保留快捷选择（默认 10 分钟；派工另有持久账本不受此过期影响）：");
          ui.segmentRow(
              List.of(
                  mentionTtlPresetOption("5分钟", 300, mentionTtlSec),
                  mentionTtlPresetOption("10分钟 (默认)", 600, mentionTtlSec),
                  mentionTtlPresetOption("30分钟", 1800, mentionTtlSec),
                  mentionTtlPresetOption("1小时", 3600, mentionTtlSec)));
          ui.field(
              wakePrefix + "mention_ttl",
              "提及会话有效期秒（60..3600）",
              Integer.toString(mentionTtlSec),
              v -> {});
          ui.row(
              "保存唤醒配置",
              () -> {
                ui.saveDrafts();
                String ep = ui.value(wakePrefix + "endpoint", Store.config.harnessWakeEndpoint).trim();
                String tok = ui.value(wakePrefix + "token", Store.config.harnessWakeToken).trim();
                int cd;
                int ttl;
                try {
                  cd =
                      Integer.parseInt(
                          ui.value(
                                  wakePrefix + "cooldown",
                                  Integer.toString(Store.config.harnessWakeCooldownSec))
                              .trim());
                  ttl =
                      Integer.parseInt(
                          ui.value(
                                  wakePrefix + "mention_ttl",
                                  Integer.toString(Store.config.mentionTtlSeconds))
                              .trim());
                } catch (NumberFormatException e) {
                  ui.setStatus("冷却时间与提及有效期必须是整数");
                  ui.rebuild();
                  return;
                }
                try {
                  HarnessWakeupPolicy.validateLoopbackUrl(ep);
                  Store.mutateSettingsChecked(
                      () -> {
                        Store.config.harnessWakeEndpoint = ep;
                        Store.config.harnessWakeToken = tok;
                        Store.config.harnessWakeCooldownSec = Rules.bounded(cd, 2, 120);
                        Store.config.mentionTtlSeconds = Rules.bounded(ttl, 60, 3600);
                      });
                  ui.clearDrafts(wakePrefix);
                  ui.setStatus("已保存本机唤醒与提及有效期配置");
                } catch (Exception e) {
                  ui.setStatus("唤醒配置无效（已回滚）：" + Rules.clean(e.getMessage(), 130));
                }
                ui.rebuild();
              },
              "探测唤醒桥 (/probe · 零模型调用)",
              () -> {
                ui.saveDrafts();
                String ep = ui.value(wakePrefix + "endpoint", Store.config.harnessWakeEndpoint).trim();
                String tok = ui.value(wakePrefix + "token", Store.config.harnessWakeToken).trim();
                ui.setStatus("正在后台探测本机唤醒桥 /probe ...");
                ui.rebuild();
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> HarnessWakeupService.shared().probeConnection(ep, tok))
                    .whenComplete(
                        (res, err) ->
                            Minecraft.getInstance()
                                .execute(
                                    () -> {
                                      if (err != null) {
                                        ui.setStatus(
                                            "探测失败：" + Rules.clean(err.getMessage(), 120));
                                      } else {
                                        Store.config.harnessWakeMode =
                                            res.get("capability").getAsString();
                                        Store.saveSettingsOnly();
                                        ui.setStatus(
                                            "探测结果："
                                                + res.get("status").getAsString()
                                                + "（model_calls=0）");
                                      }
                                      ui.rebuild();
                                    }));
              });
          ui.mutedText(
              "阶段计数：投递 "
                  + wakeStatus.get("delivered").getAsLong()
                  + " · 开轮 "
                  + wakeStatus.get("turn_started").getAsLong()
                  + " · 认领 "
                  + wakeStatus.get("claimed").getAsLong()
                  + " · 结案 "
                  + wakeStatus.get("completed").getAsLong()
                  + " · 429限流 "
                  + wakeStatus.get("rate_limited").getAsLong());
          ui.mutedText("可使用仓库内 harness-wake-bridge.py 启动本机 127.0.0.1:25580 唤醒桥（dsh --profile headless）。");
        });

    ui.collapsibleCard(
        "conn/diag",
        "诊断与统计",
        "",
        0,
        false,
        () ->
            ui.row(
                "查看能力目录",
                () -> ui.openNotice(ui.capabilities()),
                "模型用量统计",
                () -> ui.openNotice(UsageStats.human(Store.data.usageStats))));
  }

  private void renderLeaseCard(UiTheme t) {
    ui.card(
        "Harness 控制租约时长",
        HarnessLeasePolicy.label(Store.config.harnessLeaseSeconds),
        t.accent(),
        () -> {
          ui.row("5 分钟", () -> leaseSetting(300), "1 小时", () -> leaseSetting(3600));
          ui.row("6 小时", () -> leaseSetting(21600), "12 小时", () -> leaseSetting(43200));
          ui.row("24 小时", () -> leaseSetting(86400), "直到手动停止", () -> leaseSetting(0));
          ui.field(
              "lease/minutes",
              "自定义时长（分钟，1..43200）",
              Integer.toString(Math.max(1, Store.config.harnessLeaseSeconds / 60)),
              v -> {});
          ui.button(
              "应用自定义租约时长",
              () -> leaseSetting(HarnessLeasePolicy.customMinutes(ui.value("lease/minutes", "60"))));
          ui.mutedText("有限时长为空闲超时（心跳/请求自动续期）；急停键、主动释放与退出世界仍立即撤销控制。");
        });
  }

  private void stageDocWithUndo(String key, String prevKey, String nextValue, String savedBaseline) {
    String cur = ui.value(key, savedBaseline);
    if (!Objects.equals(cur, nextValue)) {
      ui.putDraft(prevKey, cur);
    }
    ui.putDraftDirty(key, nextValue, savedBaseline);
  }

  private void personaAndCharacter() {
    UiTheme t = ui.theme();
    var mc = Minecraft.getInstance();
    String gamePlayerName = mc.player == null ? "" : mc.player.getGameProfile().name();

    String draftBotName = ui.value("persona/name", Store.config.name);
    String draftAliases = ui.value("mention/aliases", Store.config.mentionAliases);
    var activeTriggers = PersonaPresets.activeMentionTriggers(draftBotName, gamePlayerName, draftAliases);
    var triggerBadges = new ArrayList<WorkbenchScreen.BadgeItem>();
    for (int i = 0; i < activeTriggers.size(); i++) {
      String tok = activeTriggers.get(i);
      String prefix =
          i == 0
              ? "主称呼 @"
              : (!gamePlayerName.isBlank() && tok.equalsIgnoreCase(gamePlayerName))
                  ? "游戏ID @"
                  : "别名 @";
      triggerBadges.add(new WorkbenchScreen.BadgeItem(prefix + tok, i == 0 ? t.accent() : t.accentAlt()));
    }

    ui.card(
        "伙伴名片与 @ 呼唤身份",
        "@" + (draftBotName.isBlank() ? Store.config.name : draftBotName.strip()),
        t.accent(),
        () -> {
          ui.field("persona/name", "伙伴昵称（同时作为主 @ 呼唤词与唤醒名）", Store.config.name, v -> {});
          ui.field(
              "mention/aliases",
              "额外 @ 呼唤别名（可选，逗号分隔，如：小勤,勤宝；改名后旧称呼可留在这里）",
              Store.config.mentionAliases,
              v -> {});
          if (!triggerBadges.isEmpty()) {
            ui.mutedText("当前生效的多人 @ 唤醒词（点击下方保存后生效）：");
            ui.badgeGrid(triggerBadges);
          }
          ui.field("persona/owner", "主人玩家 ID", Store.config.owner, v -> {});
          ui.flowField("persona/goal", "长期成长目标", Store.config.goal, 2000, v -> {});
          ui.primaryButton(
              "保存身份、别名与目标",
              () -> {
                ui.saveDrafts();
                String nm = Rules.clean(ui.value("persona/name", Store.config.name), 32).trim();
                if (nm.isBlank()) {
                  ui.setStatus("伙伴昵称不能为空");
                  ui.rebuild();
                  return;
                }
                String aliases =
                    Rules.clean(ui.value("mention/aliases", Store.config.mentionAliases), 120).trim();
                String owner =
                    Rules.clean(ui.value("persona/owner", Store.config.owner), 32).trim();
                String goal = Rules.clean(ui.value("persona/goal", Store.config.goal), 2000);
                try {
                  Store.mutateSettingsChecked(
                      () -> {
                        Store.config.name = nm;
                        Store.config.mentionAliases = aliases;
                        Store.config.owner = owner;
                        Store.config.goal = goal;
                      });
                  ui.clearDrafts("persona/name");
                  ui.clearDrafts("persona/owner");
                  ui.clearDrafts("persona/goal");
                  ui.clearDrafts("mention/aliases");
                  ui.setStatus("已保存身份与目标；当前主 @ 呼唤词为 @" + nm);
                } catch (Exception e) {
                  ui.setStatus("保存身份失败（已回滚）：" + Rules.clean(e.getMessage(), 120));
                }
                ui.rebuild();
              });
        });

    String savedPersona = CompanionIdentity.persona();
    String savedPrefs = CompanionIdentity.preferences();
    boolean docDirty =
        ui.hasDraftPrefix("persona/doc_persona") || ui.hasDraftPrefix("persona/doc_prefs");
    ui.card(
        "人设与偏好工坊（跨世界共享）",
        (Store.config.conversationMemory ? "记忆开" : "记忆关") + (docDirty ? " · 未保存" : ""),
        docDirty ? t.warning() : t.accent(),
        () -> {
          ui.segmentRow(
              List.of(
                  new WorkbenchScreen.SegmentOption(
                      "人设正文 (persona.md)",
                      personaDocTab == 0,
                      () -> {
                        ui.saveDrafts();
                        personaDocTab = 0;
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "跨世界偏好 (preferences.md)",
                      personaDocTab == 1,
                      () -> {
                        ui.saveDrafts();
                        personaDocTab = 1;
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "生效上下文预览",
                      personaDocTab == 2,
                      () -> {
                        ui.saveDrafts();
                        personaDocTab = 2;
                        ui.rebuild();
                      })));

          if (personaDocTab == 0) {
            ui.mutedText("一键载入 AI 娘人设模板（仅填入下方草稿，点「保存人设文档」后正式生效）：");
            var presetOpts = new ArrayList<WorkbenchScreen.SegmentOption>();
            String curText = ui.value("persona/doc_persona", savedPersona).trim();
            for (var preset : PersonaPresets.all()) {
              presetOpts.add(
                  new WorkbenchScreen.SegmentOption(
                      preset.label(),
                      curText.equals(preset.content().trim()),
                      () -> {
                        ui.saveDrafts();
                        stageDocWithUndo(
                            "persona/doc_persona", "persona/prev_persona", preset.content(), savedPersona);
                        ui.setStatus("已载入「" + preset.label() + "」模板草稿（" + preset.tagline() + "），确认后请点保存");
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
                    CompanionIdentity.set("persona.md", text);
                    ui.clearDrafts("persona/doc_persona");
                    ui.clearDrafts("persona/prev_persona");
                    ui.setStatus("已保存人设文档 persona.md（旧文件已自动备份）");
                  } catch (Exception e) {
                    ui.setStatus("保存人设失败：" + Rules.clean(e.getMessage(), 120));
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
                    String prev = ui.value("persona/prev_persona", savedPersona);
                    ui.putDraftDirty("persona/doc_persona", prev, savedPersona);
                    ui.clearDrafts("persona/prev_persona");
                    ui.setStatus("已退回上一步人设草稿");
                    ui.rebuild();
                  });
            }
            ui.row(
                "从剪贴板导入",
                () -> {
                  ui.saveDrafts();
                  String clip = Rules.clean(mc.keyboardHandler.getClipboard(), 6000);
                  if (clip.isBlank()) {
                    ui.setStatus("剪贴板为空");
                  } else {
                    stageDocWithUndo("persona/doc_persona", "persona/prev_persona", clip, savedPersona);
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
                  net.minecraft.util.Util.getPlatform().openFile(CompanionIdentity.directory().toFile());
                  ui.setStatus("已打开 companion 人设目录，可直接编辑后点右侧重载");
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
            ui.mutedText("字数：" + curPrefs.length() + " / 4000");
            ui.row(
                "保存偏好文档",
                () -> {
                  ui.saveDrafts();
                  String text = ui.value("persona/doc_prefs", savedPrefs);
                  try {
                    CompanionIdentity.set("preferences.md", text);
                    ui.clearDrafts("persona/doc_prefs");
                    ui.clearDrafts("persona/prev_prefs");
                    ui.setStatus("已保存跨世界偏好 preferences.md");
                  } catch (Exception e) {
                    ui.setStatus("保存偏好失败：" + Rules.clean(e.getMessage(), 120));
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
                    String prev = ui.value("persona/prev_prefs", savedPrefs);
                    ui.putDraftDirty("persona/doc_prefs", prev, savedPrefs);
                    ui.clearDrafts("persona/prev_prefs");
                    ui.setStatus("已退回上一步偏好草稿");
                    ui.rebuild();
                  });
            }
            ui.row(
                "从剪贴板导入",
                () -> {
                  ui.saveDrafts();
                  String clip = Rules.clean(mc.keyboardHandler.getClipboard(), 4000);
                  if (clip.isBlank()) {
                    ui.setStatus("剪贴板为空");
                  } else {
                    stageDocWithUndo("persona/doc_prefs", "persona/prev_prefs", clip, savedPrefs);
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
                  net.minecraft.util.Util.getPlatform().openFile(CompanionIdentity.directory().toFile());
                  ui.setStatus("已打开 companion 人设目录");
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
            ui.mutedText("当前草稿/编辑预览 (persona.md" + (ui.hasDraftPrefix("persona/doc_persona") ? " · 含未保存草稿" : "") + ")：");
            ui.text(Rules.clean(ui.value("persona/doc_persona", savedPersona), 600));
            ui.mutedText("当前草稿/编辑预览 (preferences.md" + (ui.hasDraftPrefix("persona/doc_prefs") ? " · 含未保存草稿" : "") + ")：");
            String pPreview = ui.value("persona/doc_prefs", savedPrefs);
            ui.text(pPreview.isBlank() ? "（尚未设置跨世界偏好）" : Rules.clean(pPreview, 400));
            ui.button(
                "复制已保存完整模型上下文",
                () -> {
                  mc.keyboardHandler.setClipboard(CompanionIdentity.context());
                  ui.setStatus(
                      docDirty
                          ? "已复制磁盘已保存上下文（未保存草稿尚未写入，请先点保存）"
                          : "已复制已保存人设+偏好+本世界上下文摘要");
                  ui.rebuild();
                });
          }

          ui.toggleRow(
              "启用本世界对话上下文记忆（仅作背景参考，不重放旧动作）",
              () -> Store.config.conversationMemory,
              v -> Store.config.conversationMemory = v,
              false,
              Store.config.conversationMemory ? "开启" : "关闭",
              t.accent());
          ui.row(
              "前往账本「记忆与对话」查看记录",
              () -> ui.go(false, 7),
              "导出对话与人设",
              () -> {
                try {
                  ui.setStatus("已导出：" + CompanionIdentity.export().getFileName());
                } catch (Exception e) {
                  ui.setStatus("导出失败：" + Rules.clean(e.getMessage(), 120));
                }
                ui.rebuild();
              });
        });

    ui.card(
        "角色立绘形象与本地交流浮层",
        Store.config.avatarStyle.equals("OFF")
            ? "立绘关闭"
            : switch (Store.config.avatar) {
              case "CHATGPT" -> "ChatGPT龙娘";
              case "GEMINI" -> "Gemini星灵";
              default -> "DeepSeek鲸娘";
            },
        t.accentAlt(),
        () -> {
          ui.segmentRow(
              List.of(
                  new WorkbenchScreen.SegmentOption(
                      "DeepSeek鲸娘",
                      "DEEPSEEK".equals(Store.config.avatar),
                      () -> {
                        Store.config.avatar = "DEEPSEEK";
                        Store.saveSettingsOnly();
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "ChatGPT龙娘",
                      "CHATGPT".equals(Store.config.avatar),
                      () -> {
                        Store.config.avatar = "CHATGPT";
                        Store.saveSettingsOnly();
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "Gemini星灵",
                      "GEMINI".equals(Store.config.avatar),
                      () -> {
                        Store.config.avatar = "GEMINI";
                        Store.saveSettingsOnly();
                        ui.rebuild();
                      })));
          ui.segmentRow(
              List.of(
                  new WorkbenchScreen.SegmentOption(
                      "二次元立绘 (MOE)",
                      "MOE".equals(Store.config.avatarStyle),
                      () -> {
                        Store.config.avatarStyle = "MOE";
                        Store.saveSettingsOnly();
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "方块像素 (MC)",
                      "MC".equals(Store.config.avatarStyle),
                      () -> {
                        Store.config.avatarStyle = "MC";
                        Store.saveSettingsOnly();
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "关闭立绘 (OFF)",
                      "OFF".equals(Store.config.avatarStyle),
                      () -> {
                        Store.config.avatarStyle = "OFF";
                        Store.saveSettingsOnly();
                        ui.rebuild();
                      })));
          ui.mutedText("提示：上方「人设与偏好工坊」已内置与这三位角色对应的 AI 娘性格模板，可按需一键填入。");
          ui.toggleRow(
              "启用左下角本地对话浮层（Home 键唤醒，不发公屏）",
              () -> Store.config.localDialogue,
              v -> Store.config.localDialogue = v,
              false,
              "",
              0);
        });

    ui.card(
        "公屏回复与多人身份管理",
        Store.config.publicReply ? "侧栏+公屏" : "仅侧栏",
        t.accent(),
        () -> {
          ui.toggleRow(
              "AI 回复同步到公屏（限频摘要）",
              () -> Store.config.publicReply,
              v -> Store.config.publicReply = v,
              false,
              "",
              0);
          ui.toggleRow(
              "异常与审批提醒发送到公屏",
              () -> Store.config.publicAlerts,
              v -> Store.config.publicAlerts = v,
              false,
              "",
              0);
          ui.toggleRow(
              "工具回执发送到公屏",
              () -> Store.config.publicReceipts,
              v -> Store.config.publicReceipts = v,
              false,
              "",
              0);
          ui.row(
              "主人与授权成员名单",
              () -> ui.section(17, true),
              "前往 @ 识别、裁决与唤醒设置",
              () -> ui.go(true, 1));
        });
  }

  private WorkbenchScreen.SegmentOption followupPresetOption(String label, int seconds, int current) {
    return new WorkbenchScreen.SegmentOption(
        label,
        current == seconds,
        () -> {
          Store.config.mentionFollowupSeconds = seconds;
          Store.saveSettingsOnly();
          ui.clearDrafts("mention/followup_sec");
          ui.setStatus("免 @ 续话窗口已设为：" + formatDurationLabel(seconds));
          ui.rebuild();
        });
  }

  private WorkbenchScreen.SegmentOption mentionTtlPresetOption(String label, int seconds, int current) {
    return new WorkbenchScreen.SegmentOption(
        label,
        current == seconds,
        () -> {
          Store.config.mentionTtlSeconds = Rules.bounded(seconds, 60, 3600);
          Store.saveSettingsOnly();
          ui.clearDrafts("wakeup/mention_ttl");
          ui.setStatus("提及会话有效期已设为：" + formatDurationLabel(Store.config.mentionTtlSeconds));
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

  private WorkbenchScreen.SegmentOption decisionModeOption(String label, String mode) {
    return new WorkbenchScreen.SegmentOption(
        label,
        mode.equals(Store.config.decisionMode),
        () -> {
          Store.config.decisionMode = mode;
          DecisionService.invalidate();
          Store.saveSettingsOnly();
          ui.rebuild();
        });
  }

  private WorkbenchScreen.SegmentOption decisionProtocolOption(
      String protocol, String active, boolean local, String prefix) {
    return new WorkbenchScreen.SegmentOption(
        protocol,
        protocol.equals(active),
        () -> {
          if (local) Store.config.decisionLocalProtocol = protocol;
          else {
            boolean switched = !protocol.equals(Store.config.decisionCloudProvider);
            Store.config.decisionCloudProvider = protocol;
            // A key belongs to the provider it was issued for; never carry it to another host.
            if (switched && !Store.config.decisionCloudKey.isBlank()) {
              Store.config.decisionCloudKey = "";
              ui.setStatus("已切换判断服务商并清除旧密钥，请填写 " + protocol + " 的密钥后保存");
            }
            if ("GOOGLE".equals(protocol)) {
              Store.config.decisionCloudEndpoint =
                  "https://generativelanguage.googleapis.com/v1beta/decisions";
              Store.config.decisionCloudModel = "gemini-decision-1";
            } else if ("JEV".equals(protocol)) {
              Store.config.decisionCloudEndpoint = "https://api.typesafe.ai/v1/systemone";
              Store.config.decisionCloudModel = "jev-latest";
            }
          }
          ui.clearDrafts(prefix);
          DecisionService.invalidate();
          Store.saveSettingsOnly();
          ui.rebuild();
        });
  }

  private void permissions() {
    UiTheme t = ui.theme();
    var perm = PermissionView.current();
    boolean full = perm.get("game_freedom").getAsBoolean();
    String effMode = perm.get("mode").getAsString();

    // Conditional pending approval alert card
    if (!Agent.pendingTool.isBlank()) {
      ui.alertCard(
          "待人工审批操作 · " + Agent.pendingTool,
          "阻塞中",
          t.warning(),
          () -> {
            ui.mutedText("请确认是否允许执行当前高风险工具请求：");
            ui.row(
                "批准一次",
                () -> {
                  ui.onClose();
                  Agent.approve(true);
                },
                "批准本次连续流程",
                () -> {
                  ui.onClose();
                  Agent.approveTask();
                });
            ui.dangerButton(
                "拒绝本次操作",
                () -> {
                  Agent.approve(false);
                  ui.rebuild();
                });
          });
    }

    // 1. Authorization Mode + Live Effective Matrix
    ui.card(
        "游戏授权模式与生效总览",
        "FULL".equals(effMode) ? "完全放权" : ("ASK".equals(effMode) ? "逐次批准" : "有限权限"),
        "FULL".equals(effMode) ? t.warning() : ("ASK".equals(effMode) ? t.accent() : t.success()),
        () -> {
          ui.segmentRow(
              List.of(
                  new WorkbenchScreen.SegmentOption(
                      "LIMITED 有限",
                      "LIMITED".equals(Store.config.permission) && !Store.config.fullGameControl,
                      () -> ui.mode("LIMITED")),
                  new WorkbenchScreen.SegmentOption(
                      "ASK 逐次批准",
                      "ASK".equals(Store.config.permission) && !Store.config.fullGameControl,
                      () -> ui.mode("ASK")),
                  new WorkbenchScreen.SegmentOption(
                      "FULL 完全放权",
                      "FULL".equals(Store.config.permission) || Store.config.fullGameControl,
                      () -> ui.mode("FULL"))));
          ui.segmentRow(
              List.of(
                  new WorkbenchScreen.SegmentOption(
                      "请求批准",
                      "request_each".equals(ApprovalPresetPolicy.canonical(Store.config.approvalPreset)),
                      () -> ui.approvalPreset("request_each")),
                  new WorkbenchScreen.SegmentOption(
                      "智能托管",
                      "smart_custody".equals(ApprovalPresetPolicy.canonical(Store.config.approvalPreset)),
                      () -> ui.approvalPreset("smart_custody")),
                  new WorkbenchScreen.SegmentOption(
                      "完全托管",
                      "full_custody".equals(ApprovalPresetPolicy.canonical(Store.config.approvalPreset)),
                      () -> ui.approvalPreset("full_custody"))));
          ui.mutedText(
              "当前审批预设："
                  + ApprovalPresetPolicy.displayLabel(
                      Store.config.approvalPreset,
                      Store.config.permission,
                      Store.config.fullGameControl)
                  + "。预设只改变审批策略，不能开启已禁用细项；旧配置保持原权限。");
          ui.toggleRow(
              "完全游戏控制（免游戏操作审批，允许通用键鼠）",
              () -> Store.config.fullGameControl,
              v -> {
                Store.config.fullGameControl = v;
                Store.config.approvalPreset = "";
                Agent.revokeTaskApproval();
              },
              true,
              "高权限",
              t.warning());
          ui.primaryButton(
              "应用玩家式放权预设（FULL + 自主准备 + 附近补给）",
              () -> {
                Agent.stop("玩家应用放权预设，旧作业结束");
                Store.config.permission = "FULL";
                Store.config.approvalPreset = "";
                Agent.revokeTaskApproval();
                Store.config.playerAutonomy = true;
                Store.config.nearbySupplyPickup = true;
                Store.config.executionStyle = "FLUENT";
                Store.config.interruptImmediately = false;
                Store.saveSettingsOnly();
                ui.setStatus("已应用玩家式放权；联网、截图、公屏与模型未改动");
                ui.rebuild();
              });
          ui.mutedText("实时生效权限矩阵（权限不授予服务器 OP 或未适配的能力）：");
          ui.badgeGrid(
              List.of(
                  permBadge("采集", perm.get("mine").getAsBoolean(), t),
                  permBadge("放置", perm.get("plant_and_place").getAsBoolean(), t),
                  permBadge("清怪", perm.get("hunt").getAsBoolean(), t),
                  permBadge("容器", perm.get("containers").getAsBoolean(), t),
                  permBadge("GUI", perm.get("gui").getAsBoolean(), t),
                  permBadge("丢弃", perm.get("drop").getAsBoolean(), t),
                  permBadge("实体", perm.get("entity_use").getAsBoolean(), t),
                  permBadge("键鼠", perm.get("generic_input").getAsBoolean(), t),
                  permBadge("导航破块", perm.get("navigation_break").getAsBoolean(), t),
                  permBadge("导航搭路", perm.get("navigation_place").getAsBoolean(), t),
                  permBadge("联网", perm.get("network_learning").getAsBoolean(), t),
                  permBadge("截图", perm.get("screenshots").getAsBoolean(), t),
                  permBadge("公屏", perm.get("public_replies").getAsBoolean(), t),
                  permBadge("聊天发送", perm.get("chat_submit").getAsBoolean(), t)));
        });

    // 2. Independent External Channels & Safety Guards
    ui.card(
        "外部通道与安全护栏（独立于 FULL）",
        "高敏隔离",
        t.danger(),
        () -> {
          ui.toggleRow(
              "回复公屏（关闭则仅显示在本地侧栏）",
              () -> Store.config.publicReply,
              v -> Store.config.publicReply = v,
              true,
              "对外可见",
              t.warning());
          ui.toggleRow(
              "允许未授权玩家 @ 仅安全聊天（只读，严禁任何写操作）",
              () -> Store.config.allowGuestChat,
              v -> Store.config.allowGuestChat = v,
              true,
              "访客隔离",
              t.warning());
          ui.toggleRow(
              "Harness 截图授权",
              () -> Store.config.harnessImages,
              v -> Store.config.harnessImages = v,
              false,
              "",
              0);
          ui.toggleRow(
              "联网参考资料",
              () -> Store.config.web,
              v -> Store.config.web = v,
              false,
              "",
              0);
          ui.toggleRow(
              "允许 Agent 打开聊天框自由打字",
              () -> Store.config.allowChatTyping,
              v -> Store.config.allowChatTyping = v,
              true,
              "敏感",
              t.warning());
          ui.toggleRow(
              "允许 Agent 提交聊天框（发公屏或插件指令）",
              () -> Store.config.allowChatSubmit,
              v -> Store.config.allowChatSubmit = v,
              true,
              "高危",
              t.danger());
          ui.toggleRow(
              "fill / setblock 覆盖关键方块需 confirm",
              () -> Store.config.protectCriticalCommandBlocks,
              v -> Store.config.protectCriticalCommandBlocks = v,
              false,
              "保护",
              t.success());
          ui.toggleRow(
              "传送落点预检（未加载区块按未知拒绝）",
              () -> Store.config.safeTeleport,
              v -> Store.config.safeTeleport = v,
              false,
              "",
              0);
          ui.toggleRow(
              "允许 Harness 恢复人工暂停（急停仍需重授权）",
              () -> Store.config.harnessResumeHumanPause,
              v -> Store.config.harnessResumeHumanPause = v,
              false,
              "",
              0);
        });

    // 3. Limited-mode granular grants (auto-collapsed when FULL overrides them)
    ui.collapsibleCard(
        "perm/limited",
        "有限模式细分权限",
        full ? "已被 FULL 覆盖" : "当前生效",
        full ? t.textMuted() : t.accent(),
        !full,
        () -> {
          if (full) {
            ui.mutedText("提示：当前处于 FULL 或完全游戏控制模式，下列开关仅在切回 LIMITED / ASK 后生效。");
          }
          ui.toggle(
              "容器与仓储",
              () -> Store.config.allowContainers,
              v -> {
                Store.config.allowContainers = v;
                Agent.revokeTaskApproval();
              });
          ui.toggle(
              "GUI 界面操作",
              () -> Store.config.allowGui,
              v -> {
                Store.config.allowGui = v;
                Agent.revokeTaskApproval();
              });
          ui.toggle(
              "丢弃物品",
              () -> Store.config.allowDrop,
              v -> {
                Store.config.allowDrop = v;
                Agent.revokeTaskApproval();
              });
          ui.toggle(
              "实体交互",
              () -> Store.config.allowEntityUse,
              v -> {
                Store.config.allowEntityUse = v;
                Agent.revokeTaskApproval();
              });
          ui.toggle(
              "采集挖掘",
              () -> Store.config.allowMine,
              v -> {
                Store.config.allowMine = v;
                Agent.revokeTaskApproval();
              });
          ui.toggle(
              "种植与放置",
              () -> Store.config.allowPlace,
              v -> {
                Store.config.allowPlace = v;
                Agent.revokeTaskApproval();
              });
          ui.toggle(
              "通用键鼠输入",
              () -> Store.config.allowInput,
              v -> {
                Store.config.allowInput = v;
                Agent.revokeTaskApproval();
              });
          ui.toggle(
              "主动清怪",
              () -> Store.config.allowHunt,
              v -> {
                Store.config.allowHunt = v;
                Agent.revokeTaskApproval();
              });
        });

    // 4. Navigation Terrain & Autonomy
    ui.card(
        "导航地形与自主行为",
        NavigationPermissions.canBreak() ? "可开路" : "仅绕行",
        NavigationPermissions.canBreak() ? t.warning() : t.success(),
        () -> {
          ui.toggleRow(
              "导航仅绕行（禁止破坏和搭路）",
              () -> Store.config.navigationDetourOnly,
              v -> {
                Store.config.navigationDetourOnly = v;
                if (v) Store.config.navigationBreak = false;
              },
              false,
              Store.config.navigationDetourOnly ? "优先生效" : "",
              t.success());
          ui.toggle(
              "有限权限：允许导航破坏地形",
              () -> Store.config.navigationBreak,
              v -> {
                Store.config.navigationBreak = v;
                if (v) Store.config.navigationDetourOnly = false;
              });
          ui.toggle(
              "有限权限：允许垫脚与搭路",
              () -> Store.config.navigationPlace,
              v -> Store.config.navigationPlace = v);
          ui.toggle(
              "玩家式：自主准备与有界恢复策略",
              () -> Store.config.playerAutonomy,
              v -> Store.config.playerAutonomy = v);
          ui.toggle(
              "玩家式：空闲时拾取身边补给（仅 FULL/API）",
              () -> Store.config.nearbySupplyPickup,
              v -> Store.config.nearbySupplyPickup = v);
          ui.toggle("本地自卫", () -> Store.config.selfDefense, v -> Store.config.selfDefense = v);
          ui.toggle("求助通知", () -> Store.config.helpNotifications, v -> Store.config.helpNotifications = v);
          ui.toggle(
              "显示 Agent 虚拟指针（不移动系统鼠标）",
              () -> Store.config.agentPointerVisible,
              v -> Store.config.agentPointerVisible = v);
        });

    // 5. World Command Policy (fixed: explicit draft + Save/Cancel instead of saving per keystroke!)
    var commands = CommandSettings.profile();
    boolean cmdDirty = ui.hasDraftPrefix("cmd/");
    boolean creativeOn = commands.creativeBlockNbt || commands.creativeItemComponents;
    ui.collapsibleCard(
        "perm/commands",
        "当前世界 / 服务器指令策略",
        cmdDirty ? "未保存修改" : (creativeOn ? "创造NBT已开" : "不授予 OP"),
        (cmdDirty || creativeOn) ? t.warning() : t.textMuted(),
        cmdDirty || creativeOn,
        () -> {
          ui.field("cmd/player", "普通玩家指令与别名（逗号分隔）", commands.playerCommands, v -> {});
          ui.field("cmd/radius", "坐标命令最大半径（1..1024）", Integer.toString(commands.radius), v -> {});
          ui.field(
              "cmd/volume", "区域命令最大方块数（1..32768）", Integer.toString(commands.maxBlocks), v -> {});
          ui.row(
              "保存指令策略",
              () -> {
                ui.saveDrafts();
                int r, vol;
                try {
                  r =
                      Integer.parseInt(
                          ui.value("cmd/radius", Integer.toString(commands.radius)).trim());
                  vol =
                      Integer.parseInt(
                          ui.value("cmd/volume", Integer.toString(commands.maxBlocks)).trim());
                } catch (NumberFormatException e) {
                  throw new IllegalArgumentException("坐标半径和区域方块数必须是整数");
                }
                commands.playerCommands = ui.value("cmd/player", commands.playerCommands).trim();
                commands.radius = Rules.bounded(r, 1, 1024);
                commands.maxBlocks = Rules.bounded(vol, 1, 32768);
                Store.save();
                ui.clearDrafts("cmd/");
                ui.setStatus("当前世界指令策略已保存");
                ui.rebuild();
              },
              "取消草稿",
              () -> {
                ui.clearDrafts("cmd/");
                ui.rebuild();
              });
          ui.worldToggleRow(
              "允许自定义单行指令（仍须 Agent 授权）",
              () -> commands.customCommands,
              v -> commands.customCommands = v,
              false,
              "",
              0);
          ui.worldToggleRow(
              "允许 clone / summon 测试指令",
              () -> commands.advancedCommands,
              v -> commands.advancedCommands = v,
              false,
              "",
              0);
          ui.worldToggleRow(
              "允许广泛对象选择器（@a / @e 等）",
              () -> commands.broadSelectors,
              v -> commands.broadSelectors = v,
              false,
              "",
              0);
          ui.worldToggleRow(
              "允许创造方块 NBT（仅 setblock / fill，不开启宽选择器）",
              () -> commands.creativeBlockNbt,
              v -> commands.creativeBlockNbt = v,
              true,
              commands.creativeBlockNbt ? "限定生效" : "",
              t.warning());
          ui.worldToggleRow(
              "允许创造自用物品组件（仅 /give @s，不授予 OP）",
              () -> commands.creativeItemComponents,
              v -> commands.creativeItemComponents = v,
              true,
              commands.creativeItemComponents ? "限定生效" : "",
              t.warning());
          ui.row(
              "一键撤销创造 NBT/组件授权",
              () -> {
                commands.creativeBlockNbt = false;
                commands.creativeItemComponents = false;
                Store.save();
                ui.setStatus("已撤销本世界创造方块 NBT 与自用物品组件授权");
                ui.rebuild();
              },
              "查看创造权限清单",
              () -> ui.openNotice(Store.GSON.toJson(CommandSettings.creativeChecklist())));
          ui.button(
              "查看已检测模组与接口能力",
              () -> ui.openNotice(Store.GSON.toJson(IntegrationStatus.view())));
        });

    // 6. Members & Advanced
    ui.card(
        "成员授权与进阶策略",
        Store.data.members.size() + " 位成员",
        t.accent(),
        () ->
            ui.row(
                "主人与授权成员管理",
                () -> ui.section(17, true),
                "进阶战斗与死亡处理",
                () -> ui.section(5, true)));
  }

  private WorkbenchScreen.BadgeItem permBadge(String name, boolean on, UiTheme t) {
    return new WorkbenchScreen.BadgeItem(
        name + (on ? " ✓" : " ✗"), on ? t.success() : t.textMuted());
  }

  private void input() {
    UiTheme t = ui.theme();
    ui.card(
        "输入隔离与感知开关",
        WatchMode.active() ? "脱手观看中" : "正常控制",
        WatchMode.active() ? t.accent() : t.textMuted(),
        () -> {
          ui.toggle(
              "导航自动打开木门 / 栅栏门",
              () -> Store.config.autoOpenDoors,
              v -> Store.config.autoOpenDoors = v);
          ui.toggle(
              "后台游戏输入（失焦时继续）",
              () -> Store.config.backgroundInput,
              v -> Store.config.backgroundInput = v);
          ui.toggle(
              "目标与碰撞诊断渲染",
              () -> Store.config.debugScene,
              v -> Store.config.debugScene = v);
          ui.mutedText("仅作用于当前游戏窗口，停止时只释放本模组虚拟键，不打断玩家人工长按。");
          ui.row(
              "按键白名单与导航后端",
              () -> ui.section(12, true),
              "视觉辅助与人工示范",
              () -> ui.section(11, true));
          ui.row(
              WatchMode.active() ? "退出脱手观看" : "开启脱手观看",
              () -> {
                WatchMode.toggle();
                ui.rebuild();
              },
              "查看战斗认知边界",
              () -> {
                var p = Minecraft.getInstance().player;
                String weapon =
                    p == null
                        ? "未进入世界"
                        : MeleeOps.weapon(p.getMainHandItem())
                            ? "当前主手可被普通近战识别"
                            : "当前主手不符合普通近战武器规则";
                ui.openNotice(
                    weapon
                        + "\n索敌使用已加载客户端实体与射线；通用清怪仍有目标白名单。\n"
                        + "装备选择目前主要看普通攻击属性，不代表 Mine and Slash 实际 DPS 排名。\n"
                        + (p == null ? "" : DynamicScene.inspect()));
              });
        });

    ui.card(
        "声音事件感知、0ms 避险与昼夜监视",
        SoundReflex.active() ? "避险触发中" : (Store.config.soundSense ? "监听中" : "已关闭"),
        SoundReflex.active() ? t.danger() : (Store.config.soundSense ? t.success() : t.textMuted()),
        () -> {
          ui.toggleRow(
              "声音事件感知（关闭字幕 / F4 静音下仍生效）",
              () -> Store.config.soundSense,
              v -> {
                Store.config.soundSense = v;
                if (!v) SoundSense.reset();
                else SoundSense.attach();
              },
              false,
              "SoundEventListener",
              t.accent());
          ui.toggleRow(
              "0ms 本地致命避险（苦力怕/TNT 冲刺撤离、挖矿近岩浆停镐）",
              () -> Store.config.soundReflex,
              v -> {
                Store.config.soundReflex = v;
                if (!v) SoundReflex.reset();
              },
              false,
              "高优保命",
              t.warning());
          ui.toggleRow(
              "昼夜、天气与幻翼监视（无天空光照维度自动静默）",
              () -> Store.config.environmentWatch,
              v -> Store.config.environmentWatch = v,
              false,
              "hasSkyLight 门控",
              t.accentAlt());
          ui.row(
              "受击策略 · " + switch (String.valueOf(Store.config.damageResponse)) {
                case "SHIELD" -> "转身举盾";
                case "COUNTER" -> "反击";
                case "REPORT" -> "停手并上报";
                default -> "安全撤离";
              },
              () -> {
                Store.config.damageResponse = switch (String.valueOf(Store.config.damageResponse)) {
                  case "RETREAT" -> "SHIELD";
                  case "SHIELD" -> "COUNTER";
                  case "COUNTER" -> "REPORT";
                  default -> "RETREAT";
                };
                Store.saveSettingsOnly();
                ui.rebuild();
              },
              "调整 HUD 位置",
              () -> Minecraft.getInstance().gui.setScreen(new HudLayoutEditor(ui)));

          var env = EnvironmentWatch.observe();
          if (env.size() > 0) {
            ui.text(
                "当前环境 · "
                    + env.get("phase").getAsString()
                    + " / "
                    + env.get("weather").getAsString()
                    + " · 未睡眠 "
                    + env.get("days_since_sleep").getAsInt()
                    + " 日"
                    + (env.has("alert") ? " · " + env.get("alert").getAsString() : ""));
          } else {
            ui.mutedText(
                Minecraft.getInstance().level == null
                    ? "当前环境 · 未进入世界"
                    : "当前环境 · 无天空光照维度 / 监视关闭（保持静默）");
          }
          var sounds = SoundSense.recentJson();
          if (sounds.size() == 0) {
            ui.mutedText("最近 10 秒声音缓冲：暂无外部警觉音效（已过滤 1.5 格内自身挖放步声）。");
          } else {
            for (int i = 0; i < Math.min(3, sounds.size()); i++) {
              var s = sounds.get(i).getAsJsonObject();
              ui.mutedText(
                  "["
                      + s.get("tier").getAsString()
                      + "] "
                      + s.get("id").getAsString()
                      + " · 方位 "
                      + s.get("bearing").getAsString()
                      + " · ×"
                      + s.get("count").getAsInt());
            }
          }
        });

    List<String> wlList =
        switch (whitelistCategory) {
          case "generator_blocks" -> Store.config.customGeneratorBlocks;
          case "sound_warn" -> Store.config.customSoundWarn;
          case "sound_info" -> Store.config.customSoundInfo;
          case "sound_ignore" -> Store.config.customSoundIgnore;
          default -> Store.config.customLeftTapPrefixes;
        };
    String wlTitle =
        switch (whitelistCategory) {
          case "generator_blocks" -> "刷石机再生白名单";
          case "sound_warn" -> "自定义 WARN 音效";
          case "sound_info" -> "自定义 INFO 音效";
          case "sound_ignore" -> "自定义 IGNORE 音效";
          default -> "非破坏左键抽屉白名单";
        };
    ui.collapsibleCard(
        "input/whitelist",
        "模组兼容白名单（Agent 可通过 policy_whitelist 自维护）",
        wlList.size() + " 条自定义",
        t.accent(),
        ui.hasDraftPrefix("wl/"),
        () -> {
          ui.segmentRow(
              List.of(
                  wlOption("左键抽屉", "left_tap"),
                  wlOption("刷石机", "generator_blocks"),
                  wlOption("警告音", "sound_warn"),
                  wlOption("提示音", "sound_info"),
                  wlOption("忽略音", "sound_ignore")));
          if (whitelistCategory.equals("left_tap")) {
            ui.mutedText("内置放行：functionalstorage: 、storagedrawers:（含压缩抽屉/多格抽屉）");
          } else if (whitelistCategory.equals("generator_blocks")) {
            ui.mutedText("内置放行：原石/石头/玄武岩/黑曜石/机械动力六种造石矿石等");
          } else {
            ui.mutedText("支持精确 ID（如 mod:sound.event）或前缀（如 mod:），严禁 * 通配符。");
          }
          if (wlList.isEmpty()) {
            ui.mutedText("「" + wlTitle + "」暂无自定义条目。");
          } else {
            int shown = 0;
            for (String entry : new ArrayList<>(wlList)) {
              if (++shown > 12) {
                ui.mutedText("其余 " + (wlList.size() - 12) + " 项省略，可用 policy_whitelist list 查看。");
                break;
              }
              String targetEntry = entry;
              ui.button(
                  "移除 · " + targetEntry,
                  () -> {
                    WhitelistPolicy.mutate(wlList, whitelistCategory, "remove", targetEntry);
                    Store.saveSettingsOnly();
                    ui.setStatus("已从「" + wlTitle + "」移除：" + targetEntry);
                    ui.rebuild();
                  });
            }
          }
          ui.field("wl/entry", "添加条目（精确 ID 或 namespace: 前缀）", "", v -> {});
          ui.row(
              "添加到「" + wlTitle + "」",
              () -> {
                ui.saveDrafts();
                String entry = ui.value("wl/entry", "");
                boolean added = WhitelistPolicy.mutate(wlList, whitelistCategory, "add", entry);
                Store.saveSettingsOnly();
                ui.clearDrafts("wl/");
                ui.setStatus(added ? "已添加到「" + wlTitle + "」：" + entry.trim() : "条目已存在");
                ui.rebuild();
              },
              "清空本类自定义",
              () -> {
                WhitelistPolicy.mutate(wlList, whitelistCategory, "reset", "");
                Store.saveSettingsOnly();
                ui.setStatus("已清空「" + wlTitle + "」自定义条目");
                ui.rebuild();
              });
        });

    ui.collapsibleCard(
        "input/keys",
        "模组快捷键总览",
        "7 项",
        t.accentAlt(),
        false,
        () -> {
          ui.keybindRow("打开工作台面板", Companion.PANEL.getTranslatedKeyMessage().getString());
          ui.keybindRow("一键开启 AI 接管与观看", Companion.QUICK_START.getTranslatedKeyMessage().getString());
          ui.keybindRow("脱手观看 / 交还输入", Companion.WATCH.getTranslatedKeyMessage().getString());
          ui.keybindRow("本地伙伴对话浮层", Companion.DIALOGUE.getTranslatedKeyMessage().getString());
          ui.keybindRow("切换人工协同模式", Companion.COOP.getTranslatedKeyMessage().getString());
          ui.keybindRow("显示 / 隐藏伙伴侧栏", Companion.HUD.getTranslatedKeyMessage().getString());
          ui.keybindRow("紧急停止 AI（含界面内）", Companion.STOP.getTranslatedKeyMessage().getString());
        });
  }

  private void appearance() {
    UiTheme t = ui.theme();
    ui.card(
        "前台过程与流式展示",
        Store.config.processDetailed ? "详细过程" : "简洁侧栏",
        t.accentAlt(),
        () -> {
          ui.toggleRow(
              "原生 API 流式接收（SSE）",
              () -> Store.config.apiStreaming,
              v -> Store.config.apiStreaming = v,
              false,
              "实时工作说明",
              t.accent());
          ui.toggleRow(
              "前台侧栏：详细过程模式（关=简洁）",
              () -> Store.config.processDetailed,
              v -> Store.config.processDetailed = v,
              false,
              "",
              0);
          ui.toggle(
              "显示伙伴侧栏 (HUD)",
              () -> Store.config.hud,
              v -> Store.config.hud = v);
          ui.toggle(
              "显示本地对话浮层",
              () -> Store.config.localDialogue,
              v -> Store.config.localDialogue = v);
          ui.mutedText("Home 进入本地输入后可点击侧栏切换简洁/详细，滚轮翻阅历史；工作说明不作为执行证明。");
        });

    ui.card(
        "F4 观看节能降占（一键限帧 · 静音）",
        WatchPowerSaver.active() ? WatchPowerSaver.badgeText() : "未激活",
        WatchPowerSaver.active() ? t.success() : t.textMuted(),
        () -> {
          ui.toggleRow(
              "F4 脱手观看时自动限制窗口帧率（不改 options.txt）",
              () -> Store.config.watchLimitFps,
              v -> {
                Store.config.watchLimitFps = v;
                WatchPowerSaver.sync();
              },
              false,
              Store.config.watchLimitFps ? Store.config.watchFpsCap + " FPS" : "",
              t.accent());
          ui.segmentRow(
              List.of(
                  new WorkbenchScreen.SegmentOption(
                      "限帧 15 FPS",
                      Store.config.watchFpsCap == 15,
                      () -> {
                        Store.config.watchFpsCap = 15;
                        Store.saveSettingsOnly();
                        WatchPowerSaver.sync();
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "推荐 20 FPS",
                      Store.config.watchFpsCap == 20,
                      () -> {
                        Store.config.watchFpsCap = 20;
                        Store.saveSettingsOnly();
                        WatchPowerSaver.sync();
                        ui.rebuild();
                      }),
                  new WorkbenchScreen.SegmentOption(
                      "流畅 30 FPS",
                      Store.config.watchFpsCap == 30,
                      () -> {
                        Store.config.watchFpsCap = 30;
                        Store.saveSettingsOnly();
                        WatchPowerSaver.sync();
                        ui.rebuild();
                      })));
          ui.toggleRow(
              "F4 脱手观看时自动静音主音量（退出 F4 无损还原）",
              () -> Store.config.watchMuteAudio,
              v -> {
                Store.config.watchMuteAudio = v;
                WatchPowerSaver.sync();
              },
              false,
              Store.config.watchMuteAudio ? "静音待命" : "",
              t.accentAlt());
          ui.button(
              WatchPowerSaver.manualActive() ? "关闭当前手动省电模式" : "立即开启手动省电降占",
              () -> {
                WatchPowerSaver.toggleManual();
                ui.rebuild();
              });
          ui.mutedText("建议至少保持 20 FPS 以稳住客户端寻路、画面观察与点击同步；退出观看/急停/断开会自动还原原设置。");
        });

    ui.card(
        "布局、角色形象与人设",
        Store.config.avatarStyle.equals("OFF")
            ? "立绘关闭"
            : switch (Store.config.avatar) {
              case "CHATGPT" -> "ChatGPT龙娘";
              case "GEMINI" -> "Gemini星灵";
              default -> "DeepSeek鲸娘";
            },
        t.accent(),
        () -> {
          ui.row(
              "拖动编辑观看布局 / 缩放",
              () -> Minecraft.getInstance().gui.setScreen(new HudLayoutEditor(ui)),
              "恢复默认侧栏布局",
              () -> {
                HudPlacement.DEFAULT.save();
                Store.config.hudOpacity = 85;
                Store.saveSettingsOnly();
                ui.setStatus("已恢复默认侧栏位置与宽度");
                ui.rebuild();
              });
          ui.row(
              "侧栏参数设置",
              () -> ui.section(7, true),
              "前往「角色与人设」独立设置",
              () -> ui.go(true, 2));
        });

    ui.collapsibleCard(
        "appear/themes",
        "视觉主题工坊（6 套明暗主题）",
        t.shortBadge(),
        t.accent(),
        false,
        () -> {
          ui.mutedText(
              "含 Gemini 暗夜极光 / 晨曦亮色、DeepSeek 深海蓝、纸白、终端与原版橡木 6 套主题，点选即时换肤。");
          ui.swatchRow(UiTheme.ALL);
        });
  }

  private void maintenance() {
    UiTheme t = ui.theme();
    var recSnap =
        RecoveryReview.inspect(Store.scope(), Store.data == null ? null : Store.data.checkpoints);
    ui.card(
        "待核实订单与物料 · 诊断入口",
        recSnap.actionable().isEmpty()
            ? (recSnap.anomalies().isEmpty() ? "无阻塞" : "异常 " + recSnap.anomalies().size())
            : "待核实 " + recSnap.actionable().size(),
        recSnap.actionable().isEmpty() ? t.success() : t.danger(),
        () -> {
          ui.mutedText(
              recSnap.actionable().isEmpty()
                  ? "当前世界没有阻塞后续 AE2 合成/备料的待人工核实原单。"
                  : "当前存在 "
                      + recSnap.actionable().size()
                      + " 条待人工核实原单；点击下方按钮查看并安全解除。");
          ui.row(
              "打开待核实订单与物料",
              () -> Minecraft.getInstance().gui.setScreen(new WorkbenchRecoveryScreen(ui)),
              "查看恢复摘要",
              () ->
                  ui.openNotice(RecoveryReview.humanSummary(recSnap)));
        });
    var journal = CompanionJournal.query(Store.data.workJournal, Store.scope(), "", "", "", "", 0, 5);
    int jTotal = journal.get("total").getAsInt();
    String handoff = journal.get("handoff_summary").getAsString();
    ui.card(
        "跨驱动持久化工作账本",
        jTotal + " 条记录",
        jTotal > 0 ? t.accent() : t.textMuted(),
        () -> {
          ui.mutedText(
              handoff.isBlank()
                  ? "当前世界暂无待续接或未核实动作；所有交付进度以已核实物流回执为准。"
                  : handoff);
          ui.row(
              "查看完整工作账本 JSON",
              () -> ui.openNotice(Store.GSON.toJson(journal)),
              "前往接入与租约配置",
              () -> ui.go(true, 1));
        });

    ui.card(
        "共享技能库与数据维护",
        Store.config.libraryFolder.isBlank() ? "当前实例目录" : "自定义目录",
        t.accentAlt(),
        () -> {
          ui.field(
              "library-root",
              "共享库目录（留空使用本实例；修改后保存）",
              Store.config.libraryFolder,
              v -> {});
          ui.button(
              "保存目录并刷新技能库",
              () -> {
                ui.saveDrafts();
                Store.config.libraryFolder = ui.value("library-root", "").trim();
                Store.saveSettingsOnly();
                SkillLibrary.refresh();
                ui.setStatus(
                    SkillLibrary.errors.isEmpty()
                        ? "共享技能库目录已刷新"
                        : String.join("；", SkillLibrary.errors));
                ui.rebuild();
              });
          ui.row(
              "备份 / 恢复 / 打开数据目录",
              () -> ui.section(6, true),
              "查看本次运行统计",
              () -> ui.openNotice(Store.GSON.toJson(RuntimeStats.snapshot())));
          ui.mutedText("技能定义跨世界共享；世界库存、坐标与当前任务按服务器独立保存。备份不含 API Key、配置档凭据或令牌。");
        });
  }

  private void leaseSetting(int seconds) {
    HarnessController.configureLease(seconds);
    ui.setStatus("Harness 租约已应用：" + HarnessLeasePolicy.label(seconds));
    ui.rebuild();
  }

  private WorkbenchScreen.SegmentOption wlOption(String label, String category) {
    return new WorkbenchScreen.SegmentOption(
        label,
        whitelistCategory.equals(category),
        () -> {
          whitelistCategory = category;
          ui.clearDrafts("wl/");
          ui.rebuild();
        });
  }
}
