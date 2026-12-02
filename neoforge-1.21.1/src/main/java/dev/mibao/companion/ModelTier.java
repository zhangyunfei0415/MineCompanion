package dev.mibao.companion;

import java.util.List;
import java.util.Locale;

/**
 * The three operating profiles DeepSeek work falls into, resolved from one setting.
 *
 * <p>Phase C7: a day of chores does not need a reasoning budget, and a planning task does not need
 * the full tool surface. A preset sets the model, thinking mode, tool menu size and observation
 * detail together, so the three costs — turns, context, tool space — move in the same direction
 * instead of one being tuned while the others drift.
 *
 * <p>A preset only proposes values; {@link #apply} writes them into {@code Store.config}, and
 * {@link #effectiveSummary} always reports what is actually in effect rather than what a preset
 * asked for.
 */
public final class ModelTier {
  /** Everyday logistics: cheap model, no thinking, smallest tool surface. */
  public static final String DAILY = "DAILY";
  /** Multi-step planning: same model with thinking on. */
  public static final String PLANNING = "PLANNING";
  /** Pure question answering: no tools needed, minimal observation. */
  public static final String QA = "QA";

  /** Presets in the order the workbench should show them. */
  public static final List<String> ALL = List.of(DAILY, PLANNING, QA);

  /**
   * One resolved preset.
   *
   * @param id one of {@link #DAILY}, {@link #PLANNING}, {@link #QA}
   * @param model the model id the preset asks for
   * @param thinkingMode {@code OFF} or {@code DEFAULT}
   * @param compactToolMenu whether the menu narrows to the active stage
   * @param compactObservation whether observation is compacted
   * @param label the Chinese label shown in the workbench
   * @param detail one line explaining the tradeoff
   */
  public record Preset(
      String id,
      String model,
      String thinkingMode,
      boolean compactToolMenu,
      boolean compactObservation,
      String label,
      String detail) {}

  /** The three presets. */
  public static final List<Preset> PRESETS =
      List.of(
          new Preset(
              DAILY,
              "deepseek-flash",
              "OFF",
              true,
              true,
              "日常后勤",
              "Flash · 思考关 · 菜单收缩到当前任务 · 观察精简：单轮最省，适合搬运、取放、补货、农作"),
          new Preset(
              PLANNING,
              "deepseek-flash",
              "DEFAULT",
              true,
              true,
              "复杂规划",
              "Flash · 思考开 · 菜单收缩但保留规划工具 · 观察精简：多步拆解与挖矿、施工、批量制作"),
          new Preset(
              QA,
              "deepseek-flash",
              "OFF",
              true,
              true,
              "纯问答",
              "Flash · 思考关 · 只回答问题，不接管游戏；观察精简"));

  /**
   * Looks a preset up by id.
   *
   * @param id the preset id, case-insensitive
   * @return the preset, or {@code null} when the id is unknown
   */
  public static Preset preset(String id) {
    if (id == null) return null;
    String want = id.trim().toUpperCase(Locale.ROOT);
    for (Preset p : PRESETS) if (p.id().equals(want)) return p;
    return null;
  }

  /**
   * Writes a preset into the live configuration.
   *
   * <p>A preset never changes the endpoint, protocol or credentials: those identify which service
   * the player pays for, not how much context a task needs. When the current route is not DeepSeek
   * Chat the call is refused and nothing is written.
   *
   * @param id the preset id
   * @return a note describing what was applied, or the reason nothing was
   */
  public static String apply(String id) {
    Preset p = preset(id);
    if (p == null) return "未知档位：" + id + "；可用 " + String.join("/", ALL);
    if (!ProviderCapabilities.resolve(
            Store.config.apiProtocol,
            Store.config.endpoint,
            Store.config.model,
            Store.config.providerProfile)
        .deepSeekChat())
      return "档位只对 DeepSeek Chat 协议生效；当前是 "
          + Store.config.apiProtocol
          + "/"
          + Store.config.model
          + "，未改动任何设置。";
    Store.config.model = p.model();
    Store.config.thinkingMode = p.thinkingMode();
    Store.config.compactToolMenu = p.compactToolMenu();
    Store.config.compactObservation = p.compactObservation();
    Store.saveSettingsOnly();
    return "已应用档位「" + p.label() + "」：" + p.detail();
  }

  /**
   * Reports what is actually in effect, not what a preset wanted.
   *
   * @return a short multi-field line for the workbench
   */
  public static String effectiveSummary() {
    var caps =
        ProviderCapabilities.resolve(
            Store.config.apiProtocol,
            Store.config.endpoint,
            Store.config.model,
            Store.config.providerProfile);
    String vision =
        switch (caps.visionSupport()) {
          case SUPPORTED -> "支持";
          case TEXT_ONLY -> "纯文本";
          default -> "未知(按需试一次)";
        };
    String thinking =
        Store.config.thinkingMode == null || Store.config.thinkingMode.isBlank()
            ? "默认"
            : Store.config.thinkingMode;
    String effort =
        Store.config.thinkingEffort == null || Store.config.thinkingEffort.isBlank()
            ? "默认"
            : Store.config.thinkingEffort;
    return "实际生效："
        + Store.config.model
        + " · 协议 "
        + Store.config.apiProtocol
        + " · 端点来源 "
        + caps.configuredProfile()
        + " · 思考 "
        + thinking
        + (effort.equals("默认") ? "" : "/" + effort)
        + " · 工具菜单 "
        + (Store.config.compactToolMenu ? "收缩" : "全量")
        + " · 观察 "
        + (Store.config.compactObservation ? "精简" : "完整")
        + " · 视觉 "
        + vision;
  }

  private ModelTier() {}
}
