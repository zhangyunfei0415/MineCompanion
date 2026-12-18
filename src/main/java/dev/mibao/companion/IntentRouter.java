package dev.mibao.companion;

import java.util.List;
import java.util.Locale;

/**
 * Maps a natural-language request onto the one high-level tool that already implements it.
 *
 * <p>Phase C3 rests on the observation that most daily work is one intent, not a plan: the model
 * should pick "把这箱铁搬过去" and let {@code run_order} do the planning, instead of issuing fifteen
 * slot clicks. The router therefore only ever returns a tool that already exists in the announced
 * menu; it never invents capability.
 *
 * <p>Scoring is deliberately simple and explainable: each intent declares the keywords that
 * identify it, and a request scores by how many of them appear as substrings. Ties resolve by
 * declaration order, so a fixed request always routes to the same tool.
 */
public final class IntentRouter {
  /** A request matched no intent. */
  public static final String NONE = "";

  /**
   * One routable intent.
   *
   * @param id stable identifier used in logs
   * @param tool the tool that performs it
   * @param keywords substrings that identify the intent, in Chinese and English
   */
  public record Intent(String id, String tool, List<String> keywords) {}

  /** Every routable intent, most specific first. */
  public static final List<Intent> INTENTS =
      List.of(
          // Before "deliver": a mining commission contains 委托 but is not a delivery order, and
          // routing it to run_order contradicted ToolMenu's own gathering route for the same text.
          new Intent(
              "mining_order",
              "plan_mining",
              List.of("采矿委托", "挖矿委托", "矿石委托", "mining commission")),
          new Intent(
              "mining_expedition",
              "mine_expedition",
              List.of("远征挖矿", "远途采矿", "挖矿远征", "expedition")),
          new Intent(
              "terraform",
              "terraform_run",
              List.of("整地", "平整地面", "填坑", "铺地", "地形改造", "flatten", "terraform")),
          new Intent(
              "blueprint_prepare", "blueprint_prepare",
              List.of("蓝图备料", "蓝图补料", "为蓝图准备材料", "prepare blueprint materials")),
          new Intent(
              "restock", "restock", List.of("补货", "补料", "补满", "缺料补齐", "restock", "top up")),
          new Intent(
              "deliver",
              "run_order",
              List.of("交付", "送达", "搬运", "运过去", "送到", "给主人", "运输委托", "deliver", "bring")),
          new Intent(
              "ae_craft",
              "ae_craft_plan",
              List.of("ae下单", "ae2下单", "ae自动合成", "ae2自动合成", "ae craft", "ae2 craft",
                  "ae 下单", "ae2 下单", "ae 自动合成", "ae2 自动合成")),
          new Intent(
              "blueprint_capture", "blueprint_capture",
              List.of("采集蓝图", "扫描蓝图", "导出蓝图", "capture blueprint", "scan schematic")),
          new Intent(
              "blueprint",
              "blueprint_build",
              List.of("蓝图建造", "按蓝图", "照蓝图", "litematic", "schematic", "blueprint")),
          new Intent(
              "recipe_lookup", "lookup_client_recipes",
              List.of("查配方", "配方查询", "查询配方", "recipe lookup", "look up recipe")),
          new Intent("craft", "craft_item", List.of("合成", "制作", "craft", "make")),
          new Intent("smelt", "smelt_item", List.of("烧制", "烧炼", "冶炼", "熔炼", "smelt", "furnace")),
          new Intent(
              "harvest", "harvest_replant", List.of("收割", "收菜", "收庄稼", "补种", "harvest", "replant")),
          new Intent("plant", "plant_crops", List.of("种植", "种地", "播种", "栽种", "plant", "sow")),
          new Intent("chop", "chop_wood", List.of("砍树", "伐木", "砍木头", "chop", "lumber")),
          new Intent(
              "collect", "collect_items", List.of("捡东西", "收集掉落", "拾取", "捡起", "collect", "pick up")),
          new Intent("fish", "fish", List.of("钓鱼", "鱼竿", "fishing", "fish")),
          new Intent("hunt", "hunt_mobs", List.of("打怪", "击杀", "狩猎", "清怪", "hunt", "kill")),
          new Intent(
              "quest", "quest_book_state", List.of("任务书", "ftb任务", "任务进度", "quest book", "ftbquests")),
          new Intent("status", "task_status", List.of("进度", "怎么样了", "到哪一步", "status", "progress")),
          new Intent("report", "task_result", List.of("结果", "回执", "账本", "result", "receipt")));

  /**
   * One routing decision.
   *
   * @param intentId the matched intent, or {@link #NONE}
   * @param tool the tool to call, or an empty string
   * @param score how many keywords matched
   * @param alternatives other intents that also matched, for the receipt
   */
  public record Route(String intentId, String tool, int score, List<String> alternatives) {
    /**
     * Whether anything matched.
     *
     * @return true when an intent was selected
     */
    public boolean matched() {
      return !NONE.equals(intentId);
    }
  }

  /**
   * Routes one request.
   *
   * @param request the user's or the task's text
   * @param announced tools the current menu actually offers; the router never proposes others
   * @return the best match whose tool is announced, otherwise an unmatched route
   */
  public static Route route(String request, java.util.Set<String> announced) {
    String text = request == null ? "" : request.toLowerCase(Locale.ROOT);
    Intent best = null;
    int bestScore = 0;
    var runners = new java.util.ArrayList<String>();
    if (!text.isBlank())
      for (var intent : INTENTS) {
        if (announced != null && !announced.contains(intent.tool())) continue;
        int score = 0;
        for (var word : intent.keywords())
          if (!word.isBlank() && text.contains(word.toLowerCase(Locale.ROOT))) score++;
        if (score == 0) continue;
        if (intent.id().equals("blueprint_capture") || intent.id().equals("blueprint_prepare")) score += 3;
        if (score > bestScore) {
          if (best != null) runners.add(best.id());
          best = intent;
          bestScore = score;
        } else {
          runners.add(intent.id());
        }
      }
    if (best == null) return new Route(NONE, "", 0, List.of());
    return new Route(best.id(), best.tool(), bestScore, List.copyOf(runners));
  }

  /**
   * Model-facing suggestion appended to the task prompt.
   *
   * @param route the routing decision
   * @return an empty string when nothing matched, otherwise one sentence naming the single tool
   */
  public static String hint(Route route) {
    if (!route.matched()) return "";
    String line =
        "意图「" + route.intentId() + "」已由 " + route.tool() + " 覆盖；直接调用它，不必拆成逐格操作。";
    if (route.alternatives().isEmpty()) return line;
    return line + "其他可能：" + String.join("/", route.alternatives()) + "。";
  }

  private IntentRouter() {}
}
