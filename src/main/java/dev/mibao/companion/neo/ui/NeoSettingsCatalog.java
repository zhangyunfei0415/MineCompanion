package dev.mibao.companion.neo.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Searchable index of settings options across the 7-tab NeoForge Workbench settings. */
public final class NeoSettingsCatalog {
  public record Entry(
      String id,
      String title,
      String summary,
      String keywords,
      int page,
      int section,
      String category) {}

  public static final List<Entry> ALL =
      List.of(
          new Entry(
              "model_profiles",
              "主模型多配置档与驱动入口",
              "查看主模型配置档 ID、判断配置档 ID 及规划驱动（API / Harness）",
              "model profile 配置档 切换 deepseek openai anthropic gemini",
              0,
              -1,
              "模型与配置档"),
          new Entry(
              "decision_layer",
              "局部判断层与配置档（OFF / CLOUD / LOCAL）",
              "查看或切换激活的局部判断配置档与自动提交策略",
              "判断 decision cloud local google jev openai 配置档",
              0,
              -1,
              "模型与配置档"),
          new Entry(
              "planner_driver",
              "规划入口（API 模型 / 本地 Harness）",
              "在内置 API 模型与本地 MCP Harness 之间切换规划入口",
              "driver api harness mcp 规划 入口 连接 切换",
              1,
              -1,
              "接入与唤醒"),
          new Entry(
              "mention_triage",
              "多人 @ 识别、模型裁决与免 @ 续话",
              "配置主模型/判断层/纯规则裁决模式、免 @ 澄清续话秒数、1秒连发合并与呼唤别名",
              "@ mention 提及 识别 下单 裁决 意图 主模型 判断层 续话 追问 澄清 90秒 3600 别名 合并 多人",
              1,
              -1,
              "接入与唤醒"),
          new Entry(
              "harness_wakeup",
              "Harness 主动唤醒与本地回环",
              "开关 Harness 主动唤醒并配置本机回环 URL",
              "wakeup 唤醒 bridge probe loopback mcp harness 推送",
              1,
              -1,
              "接入与唤醒"),
          new Entry(
              "identity_persona",
              "伙伴名片、@ 呼唤别名与成长目标",
              "修改伙伴昵称与额外 @ 呼唤别名并实时预览唤醒词，编辑主人 ID 与长期成长目标",
              "人设 名字 昵称 别名 @ 唤醒 主人 目标",
              2,
              -1,
              "角色与人设"),
          new Entry(
              "persona_detail_section",
              "人设与偏好工坊（含 DeepSeek鲸娘 / ChatGPT龙娘 / Gemini星灵 预设）",
              "内置多行编辑器修改人设正文与跨世界偏好、一键载入 AI 娘模板、1步草稿撤销与剪贴板导入导出",
              "人设 偏好 编辑 ai娘 鲸娘 龙娘 星灵 模板 撤销 剪贴板 记忆 对话 persona preferences",
              2,
              -1,
              "角色与人设"),
          new Entry(
              "avatar_appearance",
              "角色立绘形象、画风与消息通道",
              "切换 DeepSeek鲸娘 / ChatGPT龙娘 / Gemini星灵 与 MOE/MC/OFF 风格及公屏回执策略",
              "头像 立绘 角色 龙娘 鲸娘 gemini 星灵 moe mc 公屏 回复",
              2,
              -1,
              "角色与人设"),
          new Entry(
              "members_directory",
              "授权玩家与外部通道安全护栏",
              "授权或撤销多人玩家 @ 权限，独立开关回复公屏与未授权访客安全聊天",
              "成员 member 授权 撤销 公屏 访客 guest 安全",
              3,
              -1,
              "权限与安全"),
          new Entry(
              "input_behavior",
              "快捷键总览与输入隔离说明",
              "查看面板与急停按键说明及 1.21.1 原生虚拟输入隔离边界",
              "快捷键 面板 急停 热键 key f8 f9 输入",
              4,
              -1,
              "输入与感知"),
          new Entry(
              "visual_themes",
              "视觉主题工坊（6 套明暗主题）",
              "在 Gemini 暗/亮、DeepSeek 深海蓝、纸白、终端、原版 6 套实时调色板间切换",
              "主题 gemini deepseek 霓虹 霓虹亮 深海 纸白 终端 原版 明暗 亮色 暗色 颜色 皮肤 theme",
              5,
              -1,
              "外观与显示"),
          new Entry(
              "work_journal_overview",
              "跨驱动持久化工作账本与模组能力核验",
              "查看当前世界 WorkJournal 进度与 M3 模组能力真实兼容状态",
              "账本 journal 交接 核实 交付 记录 baritone ae2 jei rs2",
              6,
              -1,
              "数据与维护"));

  private NeoSettingsCatalog() {}

  public static List<Entry> search(String query) {
    if (query == null) return List.of();
    String trimmed = query.trim().toLowerCase(Locale.ROOT);
    if (trimmed.isEmpty()) return List.of();
    String[] tokens = trimmed.split("\\s+");
    var results = new ArrayList<Entry>();
    for (var e : ALL) {
      String haystack =
          (e.title() + " " + e.summary() + " " + e.keywords() + " " + e.category())
              .toLowerCase(Locale.ROOT);
      boolean allMatch = true;
      for (String token : tokens) {
        if (!haystack.contains(token)) {
          allMatch = false;
          break;
        }
      }
      if (allMatch) results.add(e);
    }
    return results;
  }
}
