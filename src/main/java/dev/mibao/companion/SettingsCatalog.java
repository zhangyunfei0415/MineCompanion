package dev.mibao.companion;

import java.util.*;

/** Searchable index of every settings option and sub-editor across the 7-tab Workbench settings. */
public final class SettingsCatalog {
  public record Entry(
      String id,
      String title,
      String summary,
      String keywords,
      int page,
      int section,
      String category,
      String collapseKey,
      boolean opensRecovery) {
    public Entry(
        String id,
        String title,
        String summary,
        String keywords,
        int page,
        int section,
        String category) {
      this(id, title, summary, keywords, page, section, category, "", false);
    }
  }

  public static final List<Entry> ALL =
      List.of(
          // Page 0: 模型与配置档
          new Entry(
              "model_profiles",
              "主模型多配置档与密钥隔离",
              "在多个 API 模型/端点间一键切换、另存为、更新、重命名或删除，凭据严格按来源锁定",
              "model profile 配置档 切换 保存 密钥 deepseek openai anthropic gemini",
              0,
              -1,
              "模型与配置档"),
          new Entry(
              "planning_effort",
              "模型推理强度与执行风格",
              "独立调整低/中/高思考深度、快速/严谨核对风格与常用预设",
              "推理 思考 强度 执行风格 fluent strict 预算 原生",
              0,
              -1,
              "模型与配置档"),
          new Entry(
              "compact_context",
              "精简工具菜单与现场观察",
              "面向小模型的精简工具集、现场槽位折叠与历史请求字符预算",
              "工具 精简 现场 context 上下文 预算 token",
              0,
              -1,
              "模型与配置档"),
          new Entry(
              "goal_board",
              "长程目标板（GoalBoard 断点持久化）",
              "通过 report_plan 按世界持久保存多步清单与检查点（API 模式核心断点工具，Harness 零强迫）",
              "目标板 长程 拆解 清单 断点 report_plan goal api harness",
              0,
              -1,
              "模型与配置档"),
          new Entry(
              "decision_layer",
              "局部判断层与配置档（OFF / CLOUD / LOCAL）",
              "管理多套本地或云端 GOOGLE / JEV / OPENAI 决策选优端点，独立于自动提交开关",
              "判断 decision cloud local google jev openai 自动提交 配置档",
              0,
              -1,
              "模型与配置档",
              "model/decision",
              false),
          new Entry(
              "api_connection",
              "独立 API 参数与密钥表单",
              "编辑协议(CHAT/RESPONSES/ANTHROPIC/GEMINI)、Endpoint、API Key、输出上限与端口",
              "endpoint model key api protocol chat responses anthropic gemini 端口",
              0,
              4,
              "模型与配置档"),

          // Page 1: 接入与唤醒
          new Entry(
              "planner_driver",
              "规划入口（API 模型 / 本地 Harness）",
              "安全移交状态并切换由内置 API 模型或外部 MCP Harness 控制器规划",
              "driver api harness mcp 规划 入口 连接 切换",
              1,
              -1,
              "接入与唤醒"),
          new Entry(
              "mention_triage",
              "多人 @ 识别、模型裁决与免 @ 续话",
              "设置优先主模型/判断层做意图裁决、配置 0~3600 秒免 @ 澄清续话、1秒连发合并与呼唤别名",
              "@ mention 提及 识别 下单 裁决 意图 主模型 判断层 续话 追问 澄清 90秒 3600 别名 合并 多人 插件服",
              1,
              -1,
              "接入与唤醒"),
          new Entry(
              "harness_wakeup",
              "Harness 主动唤醒与 /probe 探测",
              "配置本机回环 HTTP 唤醒桥（127.0.0.1），零模型消耗探测唤醒能力与阶段计数",
              "wakeup 唤醒 bridge probe loopback mcp harness 推送 冷却",
              1,
              -1,
              "接入与唤醒",
              "conn/wakeup",
              false),
          new Entry(
              "harness_recording",
              "Harness 本地接口与观察录制",
              "开关本机 MCP 服务、启停 JSONL 观察记录、复制 MCP 连接凭据",
              "mcp harness 录制 record token port 凭据",
              1,
              14,
              "接入与唤醒"),
          new Entry(
              "harness_lease",
              "Harness 控制租约时长（连接超时与保活）",
              "预设 5分钟~24小时 / 手动停止租约，或应用自定义分钟数",
              "租约 lease 超时 心跳 分钟 保活",
              1,
              -1,
              "接入与唤醒"),

          // Page 2: 角色与人设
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
              "内置多行编辑器直接修改人设正文与跨世界偏好、一键载入 AI 娘模板、管理对话记忆开关",
              "人设 偏好 编辑 ai娘 鲸娘 龙娘 星灵 模板 上下文 记忆 对话 persona preferences",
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

          // Page 3: 权限与安全
          new Entry(
              "permission_mode",
              "游戏授权模式（LIMITED / ASK / FULL）",
              "切换有限权限、逐次审批或完全放权，并实时查看生效权限矩阵",
              "permission limited ask full 权限 模式 放权 审批",
              3,
              -1,
              "权限与安全"),
          new Entry(
              "approval_preset",
              "审批预设（请求批准 / 智能托管 / 完全托管）",
              "只改变审批策略，保留显式细项授权；旧配置仍显示为自定义/旧版权限，不会默认扩权",
              "approval preset 审批 预设 请求批准 智能托管 完全托管 权限",
              3,
              -1,
              "权限与安全"),
          new Entry(
              "full_game_control",
              "完全游戏控制与玩家放权预设",
              "一键应用 FULL + 自主准备 + 附近补给，或开关通用键鼠完全控制",
              "full game control 预设 自主 补给 放权",
              3,
              -1,
              "权限与安全"),
          new Entry(
              "external_channels",
              "外部通道与安全护栏（公屏 / 访客聊天 / 截图 / 联网）",
              "独立控制回复公屏、未授权玩家仅安全聊天、Harness 截图、联网资料、聊天提交及传送/关键方块保护",
              "公屏 访客 安全聊天 guest 截图 联网 聊天 打字 提交 安全 传送 方块 confirm",
              3,
              -1,
              "权限与安全"),
          new Entry(
              "limited_subgrants",
              "有限模式细分权限",
              "分别授权容器、GUI、丢弃、实体交互、采集、种植放置、通用输入与主动清怪",
              "容器 gui 丢弃 实体 采集 放置 种植 输入 清怪 limited",
              3,
              -1,
              "权限与安全"),
          new Entry(
              "navigation_terrain",
              "导航地形策略（仅绕行 / 破坏开路 / 搭路）",
              "设置寻路时是否允许破坏方块开路或垫脚搭路，以及仅绕行保护",
              "导航 地形 绕行 开路 挖路 破坏 搭路 垫脚 baritone",
              3,
              -1,
              "权限与安全"),
          new Entry(
              "movement_parkour",
              "跟随疾跑、涉水过坑、爬梯与助跑跑酷",
              "在账本「跟随与陪同」控制自动疾跑、1格浅水涉水、爬梯子藤蔓及安全/完整助跑跑酷模式",
              "疾跑 跑步 跑酷 梯子 藤蔓 涉水 水坑 跳跃 跟随 parkour sprint climb water",
              3,
              -1,
              "权限与安全"),
          new Entry(
              "duty_companion",
              "女仆式值守、防爆苦力怕与 Lootr 容器搜刮",
              "配置驻守基地围栏、跟随守护防爆服开关、自主切档权限、野生容器与刷石机/后台连点挂机",
              "女仆 值守 驻守 守护 陪同 自主切档 苦力怕 防爆 lootr 搜刮 探索 重同步 刷石机 连点 挂机",
              3,
              -1,
              "权限与安全"),
          new Entry(
              "world_commands",
              "当前世界指令策略与创造 NBT / 配频授权",
              "玩家常用指令白名单、创造方块 NBT（setblock/fill）、自用物品 NBT(/give @s)、自定义指令及坐标上限",
              "nbt 组件 配频 无线 创造 setblock fill give 指令 command 自定义 半径 方块 选择器 @a @e",
              3,
              -1,
              "权限与安全",
              "perm/commands",
              false),
          new Entry(
              "members_directory",
              "主人与授权成员管理",
              "添加/搜索/停用多人玩家授权、绑定 UUID、设置个人默认交付箱与汇报详情",
              "成员 member admin uuid 授权 交付 汇报",
              3,
              17,
              "权限与安全"),
          new Entry(
              "advanced_combat_death",
              "进阶行为、自卫与死亡处理策略",
              "死亡后暂停/重生待命/重评、狩猎资源动物、主动防卫、测试低血不停工",
              "死亡 恢复 狩猎 防卫 玩家 攻击 低血",
              3,
              5,
              "权限与安全"),

          // Page 4: 输入与感知
          new Entry(
              "sound_sense",
              "声音事件感知与 0ms 本地避险",
              "通过客户端声音监听器实时识别苦力怕引燃/岩浆/恶魂（关字幕与 F4 静音下仍生效）并快速撤离",
              "声音 听觉 避险 反射 苦力怕 岩浆 恶魂 静音 f4 sound reflex",
              4,
              -1,
              "输入与感知"),
          new Entry(
              "environment_watch",
              "昼夜、天气与幻翼监视",
              "按维度天空光照门控监测黄昏/入夜/雷暴/未睡眠幻翼风险（后室与下界自动静默）",
              "昼夜 天气 雷暴 幻翼 天空 日落 环境 监视 environment weather phantom",
              4,
              -1,
              "输入与感知"),
          new Entry(
              "policy_whitelist",
              "模组兼容白名单（抽屉 / 刷石机 / 音效）",
              "查看与编辑 left_tap（Storage Drawers等）、generator_blocks 与自定义音效分级白名单",
              "白名单 抽屉 刷石机 音效 兼容 storagedrawers left_tap whitelist policy",
              4,
              -1,
              "输入与感知",
              "input/whitelist",
              false),
          new Entry(
              "input_behavior",
              "开门导航、后台输入与诊断显示",
              "自动开关木门/栅栏门、失焦后台按键、目标碰撞框诊断及脱手观看",
              "门 后台 输入 碰撞 诊断 观看 watch",
              4,
              -1,
              "输入与感知"),
          new Entry(
              "keybindings_overview",
              "模组快捷键总览",
              "查看工作台、一键启动、观看模式、本地对话、协同、侧栏与急停按键",
              "快捷键 面板 急停 热键 key f4 f6 f7 f8 f9 f10 home",
              4,
              -1,
              "输入与感知",
              "input/keys",
              false),
          new Entry(
              "keys_whitelist",
              "LIMITED 模组按键白名单与导航后端",
              "配置有限模式下允许的按键白名单，检查输入能力与 Baritone 后端状态",
              "按键 白名单 模组 baritone 导航 后端",
              4,
              12,
              "输入与感知"),
          new Entry(
              "visual_assist",
              "视觉辅助与人工示范记录",
              "切换 OFF/AUTO/DEMO 视觉辅助模式、录制本地菜单示范与导出经验",
              "视觉 示范 demo auto 截图 经验 布局",
              4,
              11,
              "输入与感知"),

          // Page 5: 外观与显示
          new Entry(
              "visual_themes",
              "视觉主题工坊（6 套明暗主题）",
              "在 Gemini 暗/亮、DeepSeek 深海蓝、纸白、终端、原版 6 套实时调色板间切换",
              "主题 gemini deepseek 霓虹 霓虹亮 深海 纸白 终端 原版 明暗 亮色 暗色 颜色 皮肤 theme",
              5,
              -1,
              "外观与显示",
              "appear/themes",
              false),
          new Entry(
              "streaming_process_hud",
              "原生流式接收与前台工作过程",
              "控制 API SSE 流式推送、侧栏详细过程模式、侧栏及本地对话显隐",
              "流式 stream 详细 简洁 过程 hud 侧栏 对话",
              5,
              -1,
              "外观与显示"),
          new Entry(
              "hud_layout_editor",
              "拖动编辑观看布局与缩放",
              "可视化拖拽侧栏与角色立绘位置、滚轮调节尺寸及一键复位",
              "布局 拖动 缩放 复位 头像 侧栏 editor",
              5,
              -1,
              "外观与显示"),
          new Entry(
              "sidebar_avatar_channels",
              "侧栏参数与详细显示设置",
              "调整侧栏宽度/透明度/消息数与展示细节",
              "侧栏 宽度 透明度 消息 显示",
              5,
              7,
              "外观与显示"),
          new Entry(
              "watch_power_saver",
              "F4 观看节能降占（一键限帧与静音）",
              "开启 F4 脱手观看或手动省电时自动限制 FPS（15/20/30）并关闭主音量，退出无损还原",
              "f4 帧率 fps 音量 静音 省电 挂机 占用 watch power eco",
              5,
              -1,
              "外观与显示"),

          // Page 6: 数据与维护
          new Entry(
              "pending_recovery_review",
              "待核实订单与物料（AE / 备料 / 原单核验与解锁）",
              "查看并解除卡住的 AE2 订单、物料搬运或备料未决核实记录；支持安全暂停后本机人工确认",
              "解锁 点不掉 核验 待核实 ae ae2 原单 订单 恢复记录 阻塞 解除 recovery",
              6,
              -1,
              "数据与维护",
              "",
              true),
          new Entry(
              "work_journal_overview",
              "跨驱动持久化工作账本摘要",
              "查看当前世界多天/跨驱动工作核实进度、交付回执与未核实移交状态",
              "账本 journal 交接 核实 交付 记录",
              6,
              -1,
              "数据与维护"),
          new Entry(
              "shared_library_dir",
              "共享技能库目录",
              "指定跨实例共享技能包目录并立即刷新目录校验",
              "技能 目录 共享 刷新 library",
              6,
              -1,
              "数据与维护"),
          new Entry(
              "backup_restore",
              "世界记忆备份、恢复与数据目录",
              "一键导出本世界记忆快照、恢复最近备份、打开 config 数据目录",
              "备份 恢复 导出 目录 统计 backup",
              6,
              6,
              "数据与维护"),
          new Entry(
              "blueprint_and_rollback",
              "蓝图建造与破坏回滚说明",
              "蓝图 (.nbt / .litematic) 施工位于账本「蓝图与建造」；破坏回滚日志位于账本「历史与回滚」",
              "蓝图 建造 施工 litematic nbt create bom 回滚 日志 撤销 误拆 恢复 blueprint rollback",
              6,
              -1,
              "数据与维护"));

  private SettingsCatalog() {}

  public static List<Entry> search(String query) {
    if (query == null) return List.of();
    String trimmed = query.trim().toLowerCase(Locale.ROOT);
    if (trimmed.isEmpty()) return List.of();
    String[] tokens = trimmed.split("\\s+");
    record Ranked(Entry entry, int score, int index) {}
    var ranked = new ArrayList<Ranked>();
    for (int idx = 0; idx < ALL.size(); idx++) {
      var e = ALL.get(idx);
      String title = e.title().toLowerCase(Locale.ROOT);
      String summary = e.summary().toLowerCase(Locale.ROOT);
      String kw = e.keywords().toLowerCase(Locale.ROOT);
      String cat = e.category().toLowerCase(Locale.ROOT);
      String haystack = title + " " + summary + " " + kw + " " + cat;
      boolean allMatch = true;
      int score = 0;
      Set<String> kwTokens = new HashSet<>(Arrays.asList(kw.split("[\\s/()（）、·]+")));
      Set<String> titleTokens = new HashSet<>(Arrays.asList(title.split("[\\s/()（）、·]+")));
      for (String token : tokens) {
        if (!haystack.contains(token)) {
          allMatch = false;
          break;
        }
        if (kwTokens.contains(token)) score += 100;
        if (titleTokens.contains(token)) score += 80;
        if (title.contains(token)) score += 40;
        if (kw.contains(token)) score += 25;
        if (summary.contains(token)) score += 10;
        if (cat.contains(token)) score += 5;
      }
      if (allMatch) ranked.add(new Ranked(e, score, idx));
    }
    ranked.sort(
        Comparator.comparingInt(Ranked::score)
            .reversed()
            .thenComparingInt(Ranked::index));
    return ranked.stream().map(Ranked::entry).toList();
  }
}
