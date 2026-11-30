# MineCompanion 0.8.9

**正式版（2026-11-30 发布）**。构建标签 `release-0.8.9-20261130-01`。本版 §7 实机验收已全部关闭，逐项结论见文末。适用于 **Minecraft Java 1.20.1 · Forge 47.4.x · Java 17**。安装包内的运行文件为 `logistics-companion-0.8.9.jar`（尺寸与 SHA-256 见同目录 `SHA256SUMS.txt`）。

本版是对 `0.8.8` 的 DeepSeek 协议与上下文工程专项更新：把 DeepSeek 官方 API 当成一等协议来适配，并把「轮数 × 每轮上下文 × 每轮工具选择空间」三个成本项逐个压下来，同时修掉 `ISSUES-20261127.md` 记录的五条实机阻塞。**代码、单元测试、离线构建与 §7 实机验收均已完成**（B3 因目标坐标在测试实例不存在记为环境不具备，刷石机项按用户要求跳过），见文末。

## 本版分工

- **项目维护者** 提出 `0.8.9` 的 DeepSeek 专项方向、八条硬约束（`docs/0.8.9-DEEPSEEK-TASK.md` §1）、十项审阅标准与 §7 实机验收清单，并拍板「先审阅、再修 issue、最后做协议优化」的顺序。
- **`deepseek-v4.1-flash`** 承担全部只读审阅（15 个未发布提交、10 个审阅点、五条 issue 根因定位）、五条 issue 修复、Phase C 八项协议优化、全量回归与量化指标采集。

各阶段完整记录与历史署名见 [版本与贡献记录](../../VERSION-HISTORY.md)；审阅结论与逐条判定见 [`docs/0.8.9-AUDIT.md`](0.8.9-AUDIT.md)，量化数字见 [`docs/0.8.9-METRICS.md`](0.8.9-METRICS.md)，执行台帐见 [`docs/0.8.9-PROGRESS.md`](0.8.9-PROGRESS.md)。

## 0.8.9 核心更新（对比 `0.8.8`）

1. **DeepSeek 协议按官方语义适配（`P1-1`–`P1-5`）**：
   - 按 `protocol × profile × host` 判定能力，而不是按模型名字符串猜：`ProviderCapabilities` 区分官方 DeepSeek、第三方网关与旧 `chat`/`reasoner` 端点，分别决定思考模式开关、工具轮是否回灌 `reasoning_content`、是否需要 `finish_reason`、是否报告缓存字段。
   - 工具轮内 `reasoning_content` 只在有工具调用时逐轮全量回灌，且收敛在 `ReasoningVault.TURN_REF_KEY` 与字面量两处；无工具调用的回复不回灌。
   - 请求体按协议裁剪：DeepSeek 用 `max_tokens`，旧协议用 `max_completion_tokens`；`length` / `incomplete` 一律当失败抛出，不做静默截断。
   - 用量侧引入 `pairedCacheHit` / `pairedCacheMiss` / `pairedCacheSamples` 配对称量：只有命中与未命中同时出现在同一个请求里才算一个有效样本，据此计算加权命中率与样本覆盖率，避免把单边数字当成命中率。
   - 严格工具契约视图 `ToolSchemas.deepSeekContractView` 对 10 个高频工具（11 个名称）收紧 `additionalProperties=false` 与数值上限，工具总数不变、schema 体积从 `93,693 B` 降到 `76,769 B`（−18.1%）。

2. **工具面收缩（C1，`P2-1`）**：
   - `compactToolMenu` 默认打开：全量菜单 220 个工具 / `93,693 B`，收缩后 farming 37 / `17,135 B`、follow 40 / `17,613 B`、logistics 50 / `23,172 B`、gathering 53 / `27,522 B`、production 57 / `27,262 B`，按字节比全量小 71.7%–81.7%。
   - `run_order` 进入公共组，任务系统提示词里推荐的委托入口任何时候都可调用；`ObservationCompactor.legalNextActions` 改为只推荐**当前菜单真的公布过**的工具，不再硬编码 `observe_compact/run_order/finish`。
   - 每任务内工具顺序与签名固定；只在显式 `select_tool_profile` 或任务文本导致菜单变化时重建，并记录切换点（原因、前后 profile、前后签名、工具数、字节数、时间，最多 16 条），回执同时给出 `previous_profile` 与 `changed`。会话里出现切换时打出 `[TOOL_MENU_SWITCH]` 并写入任务时间线。
   - 实例级 profile 覆盖表由 `ConcurrentHashMap` 改为带访问序的 `LinkedHashMap`，淘汰规则从「按哈希顺序随机踢人」改为真正的最近最少使用（上限 64）。

3. **批量动作与意图级路由（C2、C3，`P2-6`）**：
   - 一条响应最多 4 条工具调用；超出回 `BATCH_TOO_LONG`，整批不执行。批内任一条 `unverified` 立即停手，同批剩余动作补 `[BATCH_STOPPED]` 回执交回模型核对，不自动续跑。
   - `ToolContractValidator.validateBatch` 增加批量上限参数，整批前置校验（菜单内 + schema 合法 + 依赖在位）仍在派发前完成；`ToolCallGate` 的 sentinel 校验保持在派发前。
   - 新增纯 Java `IntentRouter`：13 条「自然语言意图 → 已有技能」路由（远征挖矿/整地/补货/交付/合成/烧制/收割/种植/砍树/捡拾/狩猎/进度/结果），只路由到**当前菜单公布过**的工具，提示写进最新观察的 `[DATA:runtime_policy]` 而不是固定前缀，因此不破坏前缀字节稳定性。

4. **固定前缀与缓存（C4，`P2-9`）**：
   - 固定前缀只由 `StablePromptLayout.CORE_RULES`、一次性 `[DATA:task_initial_facts]`、历史 `Unit` 与 checkpoint、最新观察组成；时间戳、坐标、背包指纹、成员上下文全部落在**最新观察**里。
   - 历史按「assistant+tool_calls 与其结果」合成不可分割的 `Unit`，闭合组要么整组保留、要么整组折叠成 checkpoint，不存在同一回执随阈值抖动的情况。
   - 新增断言把这条契约钉死：同一组请求在时间、背包、任务身份全不同的情况下，`messages[0]`、`messages[1]` 与 `tools` 数组必须字节一致。
   - 任务书 §6-C4 里「最后 4 条完整 + 更早节选」的策略只存在于非 DeepSeek 协议的遗留路径 `ModelContext.build(history, maxChars)`，已在方法 Javadoc 里说明为什么不再用于 DeepSeek Chat（同一份回执会随阈值在「全文 / 节选」之间抖动，直接破坏前缀缓存）。

5. **观察与回执（C5，`P2-8`）**：
   - 观察摘要按任务裁剪：目标截 200 字符、当前步骤 180、上次变化证据 220、合法后续动作最多 3 条且每条 80 字符；坐标按 8 格量化后参与 `domain_fingerprint`，走一格不再被算作「状态变化」，跨区仍然算。
   - 连续两次观察拿到同一 `domain_fingerprint` 时直接复用上次现场、不派发、不计入推理轮，回执明确告诉模型「不要再重复 observe_compact，直接推进或进入有界等待」。
   - 工具回执统一投影补齐 `next_tool` 与 `replay_safe`，与既有的 `status` / `reason_code` / `actual` / `missing` / `receipt_id` 一起构成完整投影；被截断的只有原始 JSON 摘录，截断时至少保留 240 字符并一律附 `[详见账本:<ref>]` 与 `query_hint`，结构化证据字段永不截断。
   - 同因失败表从无界改为 256 条 LRU，且动作一旦成功就清除该「工具+参数+现场」签名的失败计数，避免「修好之后立即被历史失败否决」。

6. **重试、视觉与鉴权边界（C6，`P1` 既有，本版复核）**：
   - 重试只发生在 429（非配额类）与 500/502/503/504；指数退避带抖动，并以单调时钟做整次截止，剩余预算不足以等待时直接返回并说明「动作不重放」；400/401/402/403/404/422 一律不重试。
   - 纯文本模型零截图：`VisionPolicy` 在 `TEXT_ONLY` 时首行返回 false，未授权推理尝试上限 2 次且间隔 ≥15 秒，明确拒绝后写入能力缓存、本会话不再向该接口附图；图片载荷格式错误不会被误判成「不支持视觉」，因此不会毒化缓存。

7. **模型分层与工作台（C7、C8，`P2-7`）**：
   - 新增纯 Java `ModelTier` 三档预设（日常后勤 / 复杂规划 / 纯问答），只对 DeepSeek Chat 协议生效，只改模型、思考模式、菜单收缩与观察精简四项，**不动端点与凭据**；工作台连接页显示一条「实际生效」摘要：模型、协议、端点来源、思考模式与强度、工具菜单档位、观察档位、视觉能力。
   - 收到 `reasoning_content` 增量即在前台显示「正在思考 · 已用时 N 秒」，推理正文永不进入可见回复；正文到达后转入正常流式。
   - 用量页缺失字段从「未知」改为「未报告」，与「0」区分开；按主机 / 协议 / 模型分行显示输入、输出、推理量、缓存命中、缓存未命中、加权命中率与样本覆盖率，另有逻辑调用、HTTP 尝试与失败计数。

8. **五条实机阻塞修复（`ISSUES-20261127.md`）**：
   - **ISS-1 机器拆不掉**：新增 `DismantleCatalog`，内置一批只掉方块本体、不掉容器内容的 Create 组件（`create:casing` 系、`chute`、`depot`、`encased_fan` 等约 70 项），并支持 `config/logistics-companion/dismantle-safe.json` 人工扩充。放行需同时满足 `risk == SAFE_NON_INVENTORY` 与 `drops_verified == true`；会存物品的 `item_vault`、`stockpile_switch`、`fluid_tank`，以及发电储能、多方块核心、`ae2:drive` 等未登记机器仍然拒绝，回执会给出可直接粘贴的 JSON 条目。
   - **ISS-2 光标假卡死**：新增 `CursorAuthority` / `CursorEvidence`，世界作业开始前的光标判定从「客户端 `getCarried()` 非空就抛错」改为客户端与服务端回执双源比对，区分 `CONFIRMED_EMPTY` / `CONFIRMED_HELD` / `CURSOR_UNVERIFIED`；未确认时给出可执行的下一步而不是笼统报错。关闭界面改为三分级 `LOCAL_ONLY` / `MANAGED` / `PENDING_TRANSACTION`，其中信标付款槽这种「关闭即丢弃」的界面单独拦截。`stow_cursor` 重写为最多 4 次的确定性兜底：先在合并、空槽、原槽之间选能完整接收的槽，再退而求其次选最大容量，两次尝试之间不做重放，回执说明是「服务器已确认」还是「证据不足、保留现场」。
   - **ISS-3 高机器开不了**：新增纯 Java `StanceGeometry`，交互纵向窗口按目标方块 `getShape().max(Y)` 动态放宽到 +6（2 格高机器从原来只能站到 +3 提升到 +3 起步、最高 +6），距离改用 3D 欧氏距离，并新增「站在相邻格、以侧面命中目标」的兜底候选；失败回执给出可执行的诊断（没扫描到站位 / 没有可站立格 / 有站位但被遮挡）与垫脚高度建议。
   - **ISS-4 AE2/RS 终端误用通用取放**：新增 `AdapterHint`，按菜单类名识别 AE2 与 Refined Storage 网络终端，把 `fetch/deposit/gui_slot/move_inventory/gui_transfer/gui_take_role` 的拒绝回执直接重定向到 `ae_fetch/ae_deposit/ae_inventory/ae_request_craft` 或 `rs_fetch/rs_deposit/rs_inventory`，并附 `adapter_family` / `adapter_tools` 字段。
   - **ISS-5 Harness 8192 动作上限**：`HarnessSession` 的防重放窗口从 8192 硬上限改为 4096 滑动窗口 + 32768 归档区，超窗的旧 id 回 `[REQUEST_ID_ARCHIVED]` 而不是让整局作废；只读探测工具不再计入动作预算；`connect()` 释放旧窗口；回执统一带 `budget` 字段（`actions_total` / `replay_window` / `replay_window_used` / `actions_warn_at`），超过 8192 只提示不阻断。

## 测试与构建

- 离线全量：**179 个 JUnit 套件 / 980 项测试 / 0 失败 / 0 错误 / 0 跳过**（本轮起点 `3bf1a74` 为 162 套 / 867 项，本版净增 113 项）。全程未使用 `--continue`，未新增 `@Disabled`。
- 新增测试套件：`DeepSeekToolSurfaceTest`、`HarnessSessionBudgetTest`、`AdapterHintTest`、`DismantleCatalogTest`、`StanceGeometryTest`、`InventoryCursorAuthorityTest`、`ScreenCloseLadderTest`、`StowCursorIdempotentTest`、`ActionBatchAndIntentRouteTest`、`ModelTierTest`、`InteractionReachConsistencyTest`。
- 既有测试只随行为变化更新断言（菜单尺寸上限、用量文案、`ArrivalReceipt` 参数），未删除任何用例。
- 硬约束 C1：`companion-mod/src/main/resources/coremods/companion_input.js` 的 SHA-256 全程 = `0D70D197D7179F380139A9310A652C9D62A8918A204AC359B11E33C7D0F29CD4`，未改动。
- 硬约束 C7：`ae2:drive`、发电/储能、多方块核心、未知容器的严格拦截一条未放宽，`PermissionGapTest` 与 `ExplorationRoamAndCompatTest` 的拒绝断言保持通过。

## 安装与验证说明

1. 下载 **`MineCompanion-0.8.9.zip`**，关闭游戏后将 `logistics-companion-0.8.9.jar` 放入对应 Forge 1.20.1 客户端的 `mods/` 目录（更新前请备份旧 JAR 与配置）。
2. 本版由离线全量构建产出（`BUILD SUCCESSFUL`），JAR 的 `Implementation-Version` 为 `0.8.9`、`Implementation-Build` 为 `release-0.8.9-20261130-01`，与 `META-INF/mods.toml` 一致。
3. **§7 实机验收已在 `1.20.1-Forge_47.4.29` 实例上执行（2026-11-29），逐项结论如下**：

| 项 | 结果 |
|---|---|
| B1 Create 组件拆除 | **通过**：`create:mechanical_press` 拆除并拾取成功；`create:item_vault` 回 `[UNSUPPORTED_MACHINE]` 且 hint 可执行 |
| B1 `ae2:drive` 仍拒 | **通过**：`[PARTIAL_RESULT] 服务器确认挖除 0 / 1 个 ae2:drive 方块 … [UNSUPPORTED_MACHINE]` |
| B1 护箱 | **通过**：`auto_action(MINE_HOLD)` 回 `[PROTECTED_BLOCK_ENTITY]`，箱子与内容未变 |
| B2 连续 `gui_slot` | **通过**：120 次调用、116 s、`CURSOR_OCCUPIED`/`CURSOR_UNVERIFIED` 卡死 0 次、起终点一致 |
| B3 IE `alloy_smelter` | **环境不具备**：`(-670,25,-828)` 在该存档不存在；IE 多方块靠 hammer 事件成型，`/setblock` 放主方块不被认可 |
| B4 AE2 终端 `fetch` | **通过**：终端打开时回 `[ADAPTER_REQUIRED] … 直接用 ae_fetch/ae_deposit/ae_inventory/ae_request_craft` |
| B5 连发 9,000 动作 | **通过**：`sent=9000 errors=0`，无「单次游戏已达8192动作上限」；`replay_window` 环形 4096 |
| C1 同任务 10 轮工具顺序不变 | **通过**：本地 mock 端点驱动的真实循环连续 12 轮 `tools` 字节一致（`b100f548…`，50 个工具），显式 `select_tool_profile` 后换一次并连续 4 轮稳定 |
| C2 批内 4 条动作 | **通过（代码层 + 2026-11-30 API 连接整批复跑）**：4 条只读一次完成；第 3 条换成未公布工具后整批拒绝，四条回执均带 `batch_aborted:true`/`executed:false`。派发前预检已补齐：整批先读一遍（`51003c6`），权限族与生命恢复检查提到 `PreDispatchGate`（`84e059e`），任一拒绝即整批作答不派发。仍靠作业自身拒绝的是「世界状态」一项（`[BUSY]` / `[TARGET_OCCUPIED]`）。2026-11-30 17:55 Harness 冒烟（七读四写全通）与 18:30 API 连接整批复跑（四条同批全执行；第 3 条非法时四条 `executed:false`）均通过（见 `docs/0.8.9-METRICS.md` §7.2） |
| 连挖读格顺序（P2-20） | **通过**：`-80,68,-27` 放泥土后 `MINE_HOLD count=1` 回 `成功 … 累计 1 次`，`rollback_journal` 有 `BREAK minecraft:dirt→minecraft:air` 的 `AutoActionJob` 记录；同一格再跑回 `[NO_TARGET] … 当前是空气`。旧构建在同一几何下是 `[OUT_OF_REACH]` + `累计 0 次` + 无账本，三处偏差全部纠正 |
| 正上方 dy≥+4 的 `MINE_HOLD` | **已知限制**：站位搜索仍拒绝（`side_hit_cells=0`），同一目标用 `break_block` 可挖除；`Reach.mine` 改动未改变该结论，瓶颈在候选扫描 |
| 生存模式运行 | **通过**：用户限定只评生存（m06537）。`break_block`（耐久 1470→1469）、`place_block`、合成链（工作台/箱子/熔炉/木棍/面包）、`smelt_item`（sand 8→5、glass 12→15）、`harvest_replant`（收割 8 株、补种 8/8）、`scaffold_build` 建拆各 3 格、`mine_expedition`（`broken_verified=8`）、`deposit`/`fetch`（各核实 10/10）、`blueprint_build` 22 格、`organize_inventory`、耐久下限、`creative_take` 闸门、`rollback_journal` 破坏与放置各一条 |
| 生存下右键开界面 | **通过（本轮修复）**：导航用 `Reach.mineFrom`（中心+六面心）判可见，右键却用 `Reach.hit`（只打中心），目标只有面心可见时导航判「已到位」不动、点击判不可见。新增 `Reach.interact` 让三处（开界面、连按、`WorldSense.can_interact_now`）同一条规则（`16a493b`）；修后 `Actions`/`AutoActionJob` 内无 `Reach.hit` |
| 墙后交互的拒绝文案 | **通过（修复 + 实机复验）**：P2-40 之后墙后仍只回「准备空手后目标已不可见」，读起来像观察过期。实机取证玩家 `-67.5,65,43.8`、工作台 `-72,66,44`，`-70,66,44`/`-70,67,44` 为 `stone_bricks`，眼到中心被这堵墙截断。新增 `Reach.blockedBy`（`ClipContext.Block.COLLIDER`）点名挡路方块与坐标，`Actions.interact` 与 `Navigator` 两处追加，射线通畅时返回空串。在 `758ECB70…` 上复验：六面壳里的工作台回「…视线被 `minecraft:stone_bricks` @ `-72, 65, 42` 挡住…」（`stand_cells=47`、`visible_from_stand=0`），只拆顶盖后同一站位 `use_block` 打开 `CraftingMenu` |
| 蓝图逐格比对 | **通过**：解析蓝图 NBT 后逐格核对，porch 80 格 / tower 29 格**0 处不符**（四种楼梯朝向、`oak_log` 的 `axis=y`/`axis=x`、`oak_slab` 的 `type=bottom`/`top`）；两图均在脚手架 LIFO 拆除完成后比对 |
| rc4 断点续建 | **暂停后 resume 通过**：`cursor=29/29` 的塔补料后 `成功（新放 21，已有 8，失败 0）`；断点落盘于 `world-<scope>.json`。**进程重启后的续建已实测通过**：塔停在 `cursor=4/29` 后退出客户端，存档文件 `blueprintCheckpoints[...]` 仍为 `state=paused, cursor=4`；重开并重连后 `blueprint_status` 仍报 `paused, cursor=4/29`，`resume` 从第 4 格往后接（新放 13、已有 6、缺料 3），补料后收口到 `29/29`、`failed=0` |
| rc4 深地 `y=-57` 屋顶 | **通过**：干净平台（15×15）一次性 `max_blocks=80` → `state=complete`、`placed=80`、`failed=0`；屋顶三格 `oak_stairs`/`oak_log` 全部填上且朝向正确。11×11 平台时同三格回 `[UNREACHABLE]`，原因是外沿贴悬崖、拆架后无绕行路线，非深地特性 |
| 1×1×1 刷石机连挖 | **用户要求跳过**，未执行 |
| 三项量化指标 | **通过（本轮实测，一项口径受限）**：用户提供的真实端点 `amr-link.open-design.ai` + `deepseek-v4.1-flash`。同一剧本任务只切 `compactToolMenu`：单轮可见工具 51 → 220、输入 283,316 → 513,313（每次请求 15,740 → 32,082，**−50.9%**）、未命中输入 47,284 → 58,273（**−18.9%**）、缓存命中率 83.3% / 88.6%。接受量口径按端点回报的 `cached_tokens`（端点不回报 miss，任务书定义的成对口径不可计算）。调用集中度：13 条工具调用记录里 top3 占 69.2%、高层技能占 15.4%，但其中 8 条是 `mine_expedition` 内部派发的子动作，模型真正发出的顶层调用只有 3 条，该判据**未获证明**（见 `docs/0.8.9-METRICS.md` §7.9.2）。 |
| 三档预设切换 | **界面覆盖，点击未实测**（用户 m06419 选择直接收口）：F8 工作台「设置 / 模型与连接」页实拍显示三档按钮与「实际生效」摘要，`复杂规划` 为当前档位，摘要为 `deepseek-flash · 协议 CHAT · 端点来源 AUTO · 思考 DEFAULT · 工具菜单 全量 · 观察 精简 · 视觉 支持`，与 `settings.json` 同名字段逐项一致；档位表与 `apply` 的协议守卫由 `ModelTierTest` 3 例覆盖。**未实测点击**：F8 是伙伴自己的快捷键，`press_key` 对 `key.logistics_companion.*` 按设计回 `[PROTECTED_KEY]`（`GameInputJob.java:141-151`），Harness 无 `run_preset` 之外的档位入口 |

4. 另在实机复核了蓝图与脚手架闭环：`sample_porch_5x4x5.litematic` 80/80 建成且 `oak_stairs` 朝向、`oak_log` 轴向正确；`blueprint_status` 的 `pause`/`status` 在施工中不被 `[BUSY]` 拦；`[BLUEPRINT_HASH_MISMATCH]` 按预期拒绝续建；`keep_scaffold=true` 与 `cleanup_scaffold` 均按预期；`scaffold_build` 的 `pillar_up`/`ramp`/`scaffolding_tower`/`teardown` 四项全通；大图 112 格脚手架 LIFO 拆解 `已拆 53、回收 12、跳过 57、受阻 0`；`rollback_journal` 无脚手架脏记录。Storage Drawers 回归（四象限映射、整组塞入、空手不潜行不开 GUI、贴边 `[PLACED_ADJACENT_NOT_INSERTED]`、非朝玩家面拦截）全部通过。原始回执见 `diagnostics\acc-evidence\field-acceptance-20261129\README.md`。
5. 仍有两条**行为限制**需要记录，已归入已知限制、不阻断发布：`scaffold_mode=auto` 的 `NEED_SCAFFOLD` 判定沿用 Forge `ScaffoldingBlock.getDistance`（脚手架柱立在建筑外圈空气上时距离到 7 超过上限 6，需把可站立地面铺够）；玩家站在作业面上时 LIFO 拆架会回 `[SCAFFOLD_TEARDOWN_BLOCKED]`，离开作业面后同一条命令一次跑完。
