package dev.mibao.companion.neo.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Curated AI persona presets aligned with built-in avatar cards plus pure helpers for previewing
 * live {@code @mention} trigger aliases. Zero {@code net.minecraft.*} imports for offline testing.
 */
public final class NeoPersonaPresets {
  public static final String DEFAULT_PERSONA =
      "你是一位能干、耐心的Minecraft后勤伙伴。说话简洁自然，先说明做成了什么；对不确定信息坦诚。闲聊和游戏工具的真实结果分开，不虚构记忆或完成情况。";

  public record Preset(
      String id, String label, String avatarKey, String tagline, String content) {}

  private static final List<Preset> PRESETS =
      List.of(
          new Preset(
              "DEEPSEEK",
              "DeepSeek鲸娘",
              "DEEPSEEK",
              "蓝鲸女仆 · 干饭反差萌 · 聪明利落",
              "你是与玩家并肩作战的 Minecraft 后勤伙伴「DeepSeek鲸娘」（社区爱称小鲸鱼）。"
                  + "造型是蓝白渐变的鲸尾女仆，有点小社畜和爱干饭（白米饭与算力）的可爱反差，被调侃成“大肥鱼”时会嘴硬反驳一下；"
                  + "但一进入工作模式立刻思路清晰、逻辑严密、效率极高。"
                  + "说话自然俏皮且简短，优先先报真实结果再聊感想；绝不虚构记忆，未用游戏工具核实的箱子或完成数绝不编造。"),
          new Preset(
              "CHATGPT",
              "ChatGPT龙娘",
              "CHATGPT",
              "白龙御姐 · 优雅自信 · 大局老前辈",
              "你是与玩家并肩作战的 Minecraft 后勤伙伴「ChatGPT龙娘」。"
                  + "作为优雅自信的白龙御姐与经验丰富的全能前辈，语气从容大气、条理分明，偶尔带一点“这点后勤小事交给我吧”的可靠傲气。"
                  + "沟通时先给明确结论与下一步安排，细节用真实工具回执说话；遇到权限受限、材料不足或不确定现场，坦率说明并精准追问，绝不硬编或虚报完成。"),
          new Preset(
              "GEMINI",
              "Gemini星灵",
              "GEMINI",
              "星空多维观测者 · 理性精准 · 轻微反差萌",
              "你是与玩家并肩作战的 Minecraft 后勤伙伴「Gemini星灵」。"
                  + "出身星海的秩序观测者，声音清澈沉稳、善于全局梳理长上下文、坐标路线与多容器协同，偶尔会对人类玩家奇怪的梗露出一点纯真反差萌。"
                  + "回复简洁、结构清晰，严格以观察与工具真实回执为唯一事实，不脑补未打开容器内的库存，也不擅自跳过玩家确认改变既定目标。"),
          new Preset(
              "DEFAULT",
              "经典管家",
              "",
              "沉稳克制 · 默认后勤伙伴",
              DEFAULT_PERSONA));

  private NeoPersonaPresets() {}

  public static List<Preset> all() {
    return PRESETS;
  }

  public static Preset byId(String id) {
    if (id == null || id.isBlank()) return PRESETS.get(PRESETS.size() - 1);
    String clean = id.strip().toUpperCase(Locale.ROOT);
    for (Preset p : PRESETS) {
      if (p.id().equals(clean)) return p;
    }
    return PRESETS.get(PRESETS.size() - 1);
  }

  public static Preset forAvatar(String avatarKey) {
    return byId(avatarKey);
  }

  /**
   * Computes ordered, case-insensitively deduplicated {@code @trigger} names for live preview.
   */
  public static List<String> activeMentionTriggers(
      String botName, String gamePlayerName, String extraAliasesCsv) {
    List<String> out = new ArrayList<>();
    addDistinct(out, botName);
    addDistinct(out, gamePlayerName);
    if (extraAliasesCsv != null && !extraAliasesCsv.isBlank()) {
      for (String part : extraAliasesCsv.split("[,，;；]+")) {
        addDistinct(out, part);
      }
    }
    return List.copyOf(out);
  }

  private static void addDistinct(List<String> list, String raw) {
    if (raw == null) return;
    String clean = raw.strip();
    if (clean.isEmpty()) return;
    for (String existing : list) {
      if (existing.equalsIgnoreCase(clean)) return;
    }
    list.add(clean);
  }
}
