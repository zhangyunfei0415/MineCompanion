package dev.mibao.companion.neo.ui;

/** Route descriptor mapping sub-editor IDs to Ledger/Settings pages in NeoWorkbenchScreen. */
public record NeoDeskRoute(boolean settings, int page, String title) {
  public static NeoDeskRoute of(int route, boolean controlSettings) {
    return switch (route) {
      case 1 -> new NeoDeskRoute(false, 1, "地点与仓库");
      case 2 -> new NeoDeskRoute(false, 1, "世界记忆与纠错");
      case 3 -> new NeoDeskRoute(false, 2, "技能导入与导出");
      case 4 -> new NeoDeskRoute(true, 0, "模型连接配置");
      case 5 -> new NeoDeskRoute(true, 3, "进阶行为策略");
      case 6 -> new NeoDeskRoute(true, 6, "备份与恢复");
      case 7 -> new NeoDeskRoute(true, 5, "侧栏与交流");
      case 8 -> new NeoDeskRoute(false, 1, "附近世界");
      case 9 -> new NeoDeskRoute(false, 0, "补给与搬运");
      case 10 -> new NeoDeskRoute(false, 2, "预制动作与农作");
      case 11 -> new NeoDeskRoute(true, 4, "视觉辅助与示范");
      case 12 ->
          new NeoDeskRoute(
              controlSettings, controlSettings ? 4 : 0, controlSettings ? "按键配置" : "背包操作");
      case 13 -> new NeoDeskRoute(false, 0, "制作与熔炼");
      case 14 -> new NeoDeskRoute(true, 1, "Harness与记录");
      case 15 -> new NeoDeskRoute(false, 4, "任务与交付历史");
      case 16 -> new NeoDeskRoute(true, 2, "人设与偏好");
      case 17 -> new NeoDeskRoute(true, 3, "主人与授权成员");
      case 18 -> new NeoDeskRoute(false, 7, "多人任务队列");
      case 19 -> new NeoDeskRoute(false, 0, "统一委托与交付");
      case 20 -> new NeoDeskRoute(false, 1, "常备背包");
      case 21 -> new NeoDeskRoute(false, 1, "持续库存维护");
      case 22 -> new NeoDeskRoute(false, 7, "委托结果与常用任务");
      default -> throw new IllegalArgumentException("未知工作台页面: " + route);
    };
  }
}
