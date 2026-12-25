# 0.9.3rc10 · 2026-12-25

- 四平台统一预发布版（Pre-release [`v0.9.3rc10`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.3rc10)，仍保留 `v0.9.2` 为公开 `Latest`），汇总 `0.9.3rc5 → 0.9.3rc10` 全部改动并同步至 **Forge 1.20.1（Baritone 1.10.1）** 与 **NeoForge 1.21.1 / 26.1.2 / 26.2（零 Baritone · NeoNavigator v2）**：
  - **虚空搭桥与半砖平台闭环（`rc6–rc7`）**：潜行探边回看侧面与防振荡物理模型、`WAIT_RECEIPT` 与 `SAFE_RETREAT` 解耦、单格硬超时诊断；修复 FastBench / 双箱 `QUICK_MOVE` 核验与瓷桶/木桶 `tank` 流体变化核验；`AutoActionJob` 豁免 `refillMove` 背包并完成筛底排空；新增破损工具 `[TOOL_BROKEN]` 保护。
  - **合成同步与大包标签配方（`rc8`）**：FastBench 中间配方与清格失配自动重同步；`RecipePlanner` 单配方直达快路径与循环剪枝（严格保留 `FEWEST_BATCHES` / `LEAST_INITIAL_STOCK`、`limits.maxStates()` 与零剩余键）；容器背包槽兜底 `slot.container instanceof Inventory` 与整理背包中键兼容。
  - **耐久、生存、管线与拆机补全（`rc9–rc10`）**：`status()` 透出 `damage/max_damage/remaining/durability_pct` 及 `day_time/is_night/can_sleep_now/ticks_since_rest/phantom_risk`（修复午夜判定）；双阈值防碎与压缩锤空转磨损检测；低血 `HEALTH_GUARD` 允许 `eat_food` 原子切槽进食；新增 `craft_grid` 与 `configure_pipe`（含遮挡面自动切换 `edge_<side>`），`inspect_block` 透出 `pipez.sides`；`craft_item` 满格优先快返 `[BAG_FULL]` 与精准缺料诊断；扩展科技方块空检拆机（含 `exmachinis:flux_hammer`/`flux_sieve`）与精妙堆叠箱 `>64` 兼容。
  - **离线验证（`0/0/0`）**：Forge 1.20.1 `216` 套件 / `1,201` 项；NeoForge 1.21.1 `63` 套件 / `369` 项；NeoForge 26.1.2 / 26.2 各 `64` 套件 / `373` 项。详见 [0.9.3rc10 发布说明](docs/releases/RELEASE-0.9.3rc10.md) 与 [版本与贡献记录](VERSION-HISTORY.md)。

# 0.9.3rc4 · 2026-12-21（NeoNavigator v2 & 26.1.2 / 26.2 增补）

- 在 `0.9.3rc4` Pre-release（仍保留 `v0.9.2` 为 `Latest`）中增补三个零 Baritone 的 **NeoNavigator v2** 构建：
  - **NeoForge 1.21.1 NeoNavigator v2**（`neoforge-1.21.1-0.9.3rc4-neonav-04`，标签 `v0.9.3rc4-neoforge-1.21.1-neonav`）：clean-room 零破坏（`allowBreak=false` / `allowPlace=false`）、3D 飞行可采纳垂直启发函数（`MIN_FLY_ASCEND_Y_COST=2.3` / `MIN_FLY_DESCEND_Y_COST=2.0`）、动态启发权重、垂直窗口对齐、脚手架顶层下降、熔岩/悬崖安全软代价、1–3 格跑酷扩展、对角线共线合并与微脱困升级。
  - **NeoForge 26.1.2（ATM11 预备）& 26.2 NeoNavigator v2**（`neoforge-26.1.2-0.9.3rc4-neonav-01` / `neoforge-26.2-0.9.3rc4-neonav-01`，分支与标签 `neoforge-26.1.2` / `v0.9.3rc4-neoforge-26.1.2-neonav`、`neoforge-26.2` / `v0.9.3rc4-neoforge-26.2-neonav`）：Java 25 + ModDevGradle 2.0.151 + NeoForge `26.1.2.130` / `26.2.0.95` + JEI `29.54.0.123` / `30.48.0.244`；`MinecraftInputMixin` 改挂 `Window#onFocus(JZ)V`，完成 12 个 Screen/EditBox Formatter/输入事件、`RecipesReceivedEvent` + `OnDatapackSyncEvent`、石切机与 GL/Vulkan 异步截图适配，修复 `BedRestJob` `BED_RULE` 与 `WorldMemory.Inventory.items` 误替换；7 个 Mixin / 21 个目标描述符均通过对应版本字节码核验。
  - **离线验证**：三个 NeoNavigator 版本均通过 `314/314` JUnit + `9/9` `test-harness-neoforge.py` + ZIP CRC 与零 Baritone 审计（实机客户端启动仍待在独立测试存档验证）。详见 [0.9.3rc4 发布说明](docs/releases/RELEASE-0.9.3rc4.md) 与 [版本与贡献记录](VERSION-HISTORY.md)。

# 0.9.3rc4 · 2026-12-18

- 双平台 Baritone 预发布版（Forge 1.20.1 `forge-1.20.1-0.9.3rc4-03` + NeoForge 1.21.1 `neoforge-1.21.1-0.9.3rc4-baritone-03`，仍保留 `v0.9.2` 为 `Latest` 正式版；暂不打包 NeoNavigator）：
  - **零硬编码通用机器执行器与跨模型技能复用（`0.9.3rc4-03`）**：五层架构（`GenericMachineSpec` / `GenericMachineLayoutResolver` / `GenericMachineEngine` / `MachineSkillStore` / `GenericMachineJob`），模组数据隔离至 `GenericMachineCatalog`（核心 5 类 0 硬编码）；支持坐标+`container_slot` 布局解析防偏移与 `LAYOUT_UNVERIFIED` 零点击拦截、Type 1 网格与 Type 2 多输入/燃料/按钮触发/延时消耗/副产物/`QUICK_MOVE -> PICKUP` 兜底取物及光标优先收回、5/8 热恢复与实时撤权、`CANDIDATE -> VERIFIED -> INVALIDATED` 脱敏跨模型复用，QED 默认经通用引擎执行（`legacyQedFallback=false`），工具数维持 228 未破 36K 前缀缓存上限。
  - **精确手势、多批合成、容量预测与三阶段酿造/JEI（`0.9.3rc3` + `0.9.3rc4`）**：`GridFillPlanner` / `CraftBatchJob` 精确整堆/半堆/均分拖拽与主背包 `0..35` 请求/实核批数分离；`InventoryCapacityPlanner` 修复 `STAGE_TO_CONTAINER` 计数与配方 DAG 保护；`BrewRecipePlan` / `BrewJob` / `BottleFillPolicy` 打通强效药水三阶段酿造、装瓶前空格检查与水锅补水、烈焰粉放行、半壶热恢复；`JeiTransferJob` 补齐模组菜单同步等待与 Forge `ResourceLocation.tryParse` 容错。
  - **任务账本、双边部分核销与 F8 恢复解锁（`0.9.3rc2` + `0.9.3rc4`）**：`ProductionCheckpoint` + `OperationLedger` 支持 `transfer_partial` / `VERIFIED_PARTIAL` 双边半数/增量结案、零写入拒绝记 `"cancelled"` 与 ≤2,048 字符 `PrepTaskSummary`；`RecoveryReview` 停止屏蔽 `auto_isolated` 硬锁并支持 F8 `commit()` 逐条核销解锁；`AeTransferJob` 修正单/批量并发增益检测，Forge 1.20.1 `Store.initialRoot()` 改用直接 SRG 字节码重映射（`javap` 验证 `m_91087_` / `f_91069_`）。
  - **三档审批、站台票据与导航安全（`0.9.3rc4`）**：`ApprovalPresetPolicy`（`request_each`/`smart_custody`/`full_custody`，`REQUEST_EACH` 不可被 `askApproved` 绕过）与 `ApprovalBindingPolicy`（嵌套坐标/`epoch`/120s 绑定）；F8 权限开关即时撤权；`Actions.Job.childJob` 暂停延迟回调；`BaritoneNavigation` `[AERIAL_GUARD]`、营火/有害流体防护与 `TemporaryFacilityRecord` 临设账本。
  - **离线验证基线**：Forge `test --rerun` `211` 套件 / `1,160` 项 + Python `28/28` & `5/5`；NeoForge `:test --rerun` `54` 套件 / `304` 项 + `:sharedCoreTest --rerun` `164` 套件 / `884` 项 + Python `9/9` & `28/28` & `5/5` 全部通过（0 失败 / 0 错误 / 0 跳过；真实整合包实机尚待验收）。详见 [0.9.3rc4 发布说明](docs/releases/RELEASE-0.9.3rc4.md) 与 [版本与贡献记录](VERSION-HISTORY.md)。

# 0.9.2 · 2026-12-12

- 双平台预发布版（Forge 1.20.1 `baritone` + NeoForge 1.21.1 `baritone` / `neonav` 三构建，仍保留 `v0.9.0` 为 `Latest` 正式版），收口整合 `0.9.2rc1`、`0.9.2rc2`、`0.9.2-deepseek` 与 GPT-6.3 Astra 终审 Codex 加固及 Forge 回移：
  - **协议边界、批次回执与恢复安全**：统一 `ReasoningVault` / `ToolCallPairing` / `ModelContext` 连续工具组边界并在修补前核验回放完整性，线前修复对缺失证据标 `UNKNOWN_STATE` 不再谎称未执行；修复 `[C2_BATCH_REFUSED]` 漏回兄弟 `tool_call_id` 与 `onSettled=false` 丢回执并阻断同批续写；主模型切档关闭旧请求并核对逻辑会话与提供商绑定；受袭中断保留已发出动作状态；部分交付只认可最近可信结算并按差额续接。
  - **全模型减负、DeepSeek 专项优化与虚空钓鱼竿**：纳入 `0.9.2rc1`（`StablePromptLayout` 规则瘦身 `<3.5KB`、`ToolMenu` 界面路由、AE2 计算等待与摘要、`GuiProfileActions` 旁路假成功修复、IME 按键粘滞自愈）与 `0.9.2rc2`（`VoidFishingCompat` 虚空钓鱼竿无水抛竿兼容）；落地 `StageToolSnapshot` 会话冻结与并集保前缀 / `explicit_shrink`、`ApiWire` / `ProviderStream` `length` 截断优先归类并与 429/5xx/去图共享 3 次请求预算、`ProviderCapabilities` 恢复 `deepseek-flash` 视觉、`ToolResultSummary` 过滤空槽并保留 JEI/蓝图/世界对象关键投影与 `receipt_ref`、`ToolSchemas.deepSeekContractView` 对齐真实执行器参数、`IntentRouter` 解除“采矿委托”抢词。
  - **验证基线**：Forge 1.20.1 JUnit `186` 套件 / `1,018` 项通过（Python `5/5`）；NeoForge 双变体各自 `:test` `30` 套件 / `201` 项 + `:sharedCoreTest` `778/778` + Python `7/7` 通过。详见 [0.9.2 发布说明](docs/releases/RELEASE-0.9.2.md) 与 [版本与贡献记录](VERSION-HISTORY.md)。

# 0.9.1rc3 · 2026-12-04

- NeoForge 1.21.1 预览版（`baritone` / `neonav` 双变体）：打通 F8 API 驱动直连与跨驱动 `HANDOFF` 续接、受袭先停手护进度再自保、Shift/IME 与 ATM10 FTB Ultimine 键位冲突修复，以及 F8 HUD 位置与缩放自由拖拽布局；两版均通过 139 项平台测试、778 项共享测试与 Python `7/7`。详见 [0.9.1rc3 发布说明](docs/releases/RELEASE-0.9.1rc3-20261204.md)。

# 0.9.1rc2 · 2026-12-03

- NeoForge 1.21.1 预览版：完成 Codex 17 项审阅修复（Harness `contract_version=2` 与 `HANDOFF`、失焦/退服全释放、`DataComponents` 组件指纹与容器双侧回执、`NeoNavigator` 生命周期锁、1.21.1 `/give [...]` 与 JEI 缺料提取）并升级 3D 创造/模组飞行起降与悬停；双变体各自 `:test` `103` 项 + `:sharedCoreTest` `778` 项 + Python `6/6` 通过。详见 [0.9.1rc2 发布说明](docs/releases/RELEASE-0.9.1rc2-20261203.md)。

# 0.9.1rc1 · 2026-12-03

- NeoForge 1.21.1 预览版：将 `0.9.0` 核心能力全量迁移至 MC `1.21.1` / NeoForge `21.1.266` / Java 21 / `DataComponents`，新增净室自研 `NeoNavigator` 与内嵌 Baritone 1.11.3 双后端可选，并完成 JEI、SophisticatedCore、AE2、FTB Quests、Refined Storage 首批客户端适配；双变体各自 `:test` `88` 项 + `:sharedCoreTest` `778` 项 + Python `4/4` 通过。详见 [0.9.1rc1 发布说明](docs/releases/RELEASE-0.9.1rc1-20261203.md)。

# 0.9.0 · release-0.9.0-20261201-01 · 2026-12-01

- 正式发布版：在 `0.8.9` 基础上完成多配置档管理（`ModelProfileStore` 主模型/判断层切换与 origin 隔离凭据）、跨驱动持久工作账本与真实交付结案（`CompanionJournal` / `CommunityTasks` / MCP `work_journal` & `claim_work`）、主模型优先 7 意图 `@` 语义裁决与 90s–1h 可配免 `@` 续话（`MentionTriageService` / `MentionDialogueTracker`）、本机 `127.0.0.1` 回环主动唤醒合并（`HarnessWakeupService` / `harness-wake-bridge.py`）、创造/生存 `/fly`/模组飞行 3D 跟随（`FollowPolicy` / `FollowControl`）、统一「角色与人设」工坊（4 套模板、`DeskMultiLineBox` 多行编辑、共享 `@` 别名与 `SESSION_DRAFTS` 白名单暂存），以及账本第 7 栏 `记忆与对话`（`WorkbenchMemoryView` + `ConversationBook.readTolerant` 凭据脱敏查看）。
- 见 [0.9.0 正式版发布说明](docs/releases/RELEASE-0.9.0-20261201.md) 与 [版本与贡献记录](VERSION-HISTORY.md)。

# 0.8.9 · release-0.8.9-20261130-01 · 2026-11-30

- 正式发布版：DeepSeek 官方协议与上下文工程专项更新（`compactToolMenu` 使单次输入下降 50.9%、整批动作先全审再执行、`IntentRouter`、稳定固定前缀与配对缓存计量、`DismantleCatalog`、双源光标权威化、动态交互站位窗口、AE2/RS 终端直达、Harness 4096+32768 防重放窗口与实机验收闭环）。
- 见 [0.8.9 正式版发布说明](docs/releases/RELEASE-0.8.9-20261130.md) 与 [版本与贡献记录](VERSION-HISTORY.md)。

# 0.8.8 · release-0.8.8-20261127-01 · 2026-11-27

- 正式发布版：整合统一三维整地/筑造/大规模灌溉农田引擎（`flatten` / `fill` / `farm_grid`，支持创造与 `/fly` 安全落地、9×9 分段水格+含水上半砖、`pool_2x2` 自动打水、防踩踏退后开垦即播与 `pause`/`resume` 断点重采样）、纯 Java `.nbt`/`.litematic` 蓝图建造与 3D 脚手架 LIFO 退拆清落物、500 条诚实版破坏回滚日志、声音感知与 0ms 客户端避险、昼夜/幻翼监视、`policy_whitelist` 五类自维护白名单、Storage Drawers 局部 UV 精确命中与 `CountUpdateMessage` 感知、核心算法升级（弹道双弧求解/最大流防爆炸合成/3D 聚类采矿/零 GC 寻路/竖井立体探索图与爬梯跑酷加固）、工作台方案 A 亮暗重构、`GoalBoard` 长程目标板，以及多人 `@` 收件箱/`wait_events` 长轮询/`GUEST` 只读硬沙箱。
- 见 [0.8.8 正式版发布说明](docs/releases/RELEASE-0.8.8-20261127.md) 与 [版本与贡献记录](VERSION-HISTORY.md)。

# 0.8.7 · release-0.8.7-20261124-01 · 2026-11-24

- 正式发布版：整合主动探图开图与「带玩家回家」引路（`rc1`）、室内 `go_to` 同高度安全回退与 AE/背包/待命自理进食升级（`rc2`）、全仓 379 个 Java 类审阅 79 项 P0/P1/P2 安全与稳健性加固（`rc3`），以及收口阶段 `ExplorationRoamPolicy` / `RoamExplorationJob` 迷宫走廊优先寻路与精确统计重构。
- 核心改进：`explore_roam` 开阔地前置校验 + 迷宫 `openExplorationStep` 走廊 BFS、±45°/±90° 侧向绕墙防逆向 `FRONTIER` 折返与真实 `stuck_ms`、`explore_return(guide_player=true)`「带玩家回家」、`sophisticatedbackpacks:backpack` 潜行放置/安全挖起与标准 `ChestMenu` 放行、`ae_deposit` 按 `item` 自动找槽、`move_inventory` 回传 `hotbar_slot` 与 `select=true`、`STANDBY` 饥饿阈值自理进食、`query_world` 256 上限、以及全仓 P0/P1/P2 防崩溃/防丢装备/防越权加固。
- 见 [0.8.7 正式版发布说明](docs/releases/RELEASE-0.8.7-20261124.md) 与 [版本与贡献记录](VERSION-HISTORY.md)。

# 0.8.6 · release-0.8.6-20261122-02 · 2026-11-22

- 正式发布版：整合三维探索记忆（`rc1`）、通用科技模组菜单重同步与全主题 `DeskEditBox`（`rc2`）、G9/G10 易变 NBT 修复与女仆式值守系统（`rc3`）、涉水/爬梯/跑酷与 F4 一键限帧静音节能（`rc4`）。
- 0.8.6 收口与最终审阅加固：驻守基地持续清场拾取（`CollectionJob` + 45 秒卡死过滤）、双开同目录防公屏串台与伴侣只读联动（`ClientRolePolicy` + `ExplorationMemory`）、AI 自主切档与 `MANUAL_LOCK` 保护（`DutyAutonomyPolicy`）、主人视线感知与安全递物（`observe_owner_focus` / `handoff_to_owner`）、木活板门防坠坑与按钮/拉杆铁门可达开关优先（`NavigationPassage`）、前台工作零 `[BUSY]` 抢占、刷石机水平流体与底部收集水流安全放行（`GeneratorPolicy`）、内置智能挂机连点引擎（`AutoActionJob` / `auto_action`）及「Gemini 星灵」双画风 8 态透明立绘。
- 见 [0.8.6 正式版发布说明](docs/releases/RELEASE-0.8.6-20261122.md) 与 [版本与贡献记录](VERSION-HISTORY.md)。

# 0.8.5rc1 · g4neon-track-validation-20261121-02 · 2026-11-21

- 轨道 A 的验证绑定实际生产回执、技能、环境和内容。历史适配文件保留可编辑内容，旧验证需要复验。
- 轨道 B 在技能派发时检查当前验证证据与晋级状态，等待审批期间有变化时重新校验。
- 见 [候选版用法与验收](docs/releases/RELEASE-0.8.5-RC1-G4NEON-20261121.md)。
- 发布名与 JAR 文件名统一使用 `0.8.5rc1`。本版沿用 0.8.5 G4Neon，贡献见 [版本与贡献记录](VERSION-HISTORY.md)。

# 0.8.5-G4Neon · g4neon-open-memory-20261121-01 · 2026-11-21

- `Gemini` 分支：新增开放技能记忆生态（`ModSkillBundle schema=2` / `*.mcskill.json`），保留 `SkillPackage (schema=1)` 完全向后兼容。
- 通用 GUI 感知与交互元能力：`UiSignature` 跨包双级界面签名、`inspect_tooltip` 只读悬停探测、`gui_relative_point` 容器相对坐标点击、`ClientboundContainerSetDataPacket` 服务端进度监听、未知 `BlockEntity` 脱敏摘要，以及接入 `SessionPlan` 的 4 个语义 GUI 技能原语（`gui_put_role`、`gui_take_role`、`gui_trigger_control`、`gui_wait_output`）。
- 嵌套双轨与本地适配：`track_b_promotion`（AE2 委派）嵌套于轨道 A 内，轨道 A 实机核验通过且前置满足后晋级持久复用，环境漂移自动降级复核；新增 `BundleAdaptation` + `bundle_adapt` 本地适配叠加层与 `bundle_pack` 脱敏二次分享。
- 前端与交付：G4Neon 工作台「技能库」升级为「开放技能记忆中心 (Bundle Hub)」，附带零依赖 `builtin-vanilla-furnace-demo.mcskill.json` 与社区模板 `examples/bundles/mekanism-enrichment-sample.mcskill.json`。离线构建（`logistics-companion-0.8.5-G4Neon.jar`）与 129 个测试套件 / 673 项 JUnit 测试通过。详见 [0.8.5-G4Neon 交付报告](docs/releases/RELEASE-0.8.5-G4NEON-OPEN-MEMORY-20261121.md)。

# 0.8.4-G4Neon · g4neon-20261120-01 · 2026-11-20

- `Gemini` 分支：基于 0.8.4 完成全库源码审阅、10 项核心性能优化与前端 G4Neon 设计体系彻底重构。
- 核心优化：`Store.saveSettingsOnly()` 轻量落盘与增量跳过、`ActionTrace` 后台合并写盘、`Rules.clean()` 零正则单遍清洗、`BaritoneNavigation` 反射句柄缓存、`Agent` 低血/会话清理统一、`BagPolicy.copy()` 深拷贝、`LocalDialogue` 折行缓存、`WorldMemory` 与 `WorldSense` 防护清理。
- 前端重构：新增 `UiTheme`（默认 `霓虹` G4Neon Studio 与 5 套重调主题）、`UiDraw`、`SettingsCatalog`（中英文实时检索）与 `WorkbenchSettingsViews`（五大设置页与实时生效权限矩阵）；`WorkbenchScreen` 改为原地平滑滚动与拖拽滚动条；统一 HUD、本地对话与 6 个二级窗口视觉风格。
- 输出产物命名带 `-G4Neon` 后缀（`logistics-companion-0.8.4-G4Neon.jar`），离线构建与 122 个测试套件 / 651 项 JUnit 测试通过，游戏内实机界面待验收。详见 [0.8.4-G4Neon 审阅与界面重构说明](docs/releases/RELEASE-0.8.4-G4NEON-20261120.md)。

# 0.8.4 Alpha · vanilla-survival-20261120-01 · 2026-11-20

- 扩展授权跟随口令、跨维度门口接近和同一玩家会合。
- 加入开局工具、采铁归仓返矿、临时营地三套原版生存技能。
- 补充非耕地作物、采蜜、短程船与鞘翅、睡眠和死亡点拾取。
- 改善工作站复用、六类原版工作站产物取出及采矿异维交付回执。
- 离线构建和 645 项自动化测试通过。新增流程的实机验收范围见 [0.8.4 功能与验收说明](docs/releases/RELEASE-0.8.4-VANILLA-SURVIVAL-20261120.md)。

# 0.7.8.2 · permissions-20261103-03 · 2026-11-03

按权限缺口报告及水槽新增项补齐执行通道与诊断；定点拆除/拾取、指定面墙牌、1..4行、木门开门证据、有限水中恢复、Esc人工暂停保留租约、默认一小时游戏端租约、只读事件按世界隔离、资源动物显式ID、受限测试恢复、只读能力预检与数据式机器入口；明确失败搬运退货，单坏配方异常隔离。实机待测，逐项范围见PERMISSION-GAP-REPAIR-20261103.md。

# 0.7.8.2 · streaming-20261103-02 · 2026-11-03

四协议原生SSE、完整工具组装与终止检查、可取消读取、最终用量一次统计；50ms合并预览更新单事件；前台简洁/详细、Home操作、阅读快照锁定与展开；旧记录不再被缓存成首段文字。API流式与显示详细程度独立开关，无新运行依赖。离线模拟测试通过；真实API与游戏待测。见REVIEW-0.7.8.2.md。

# 0.7.8.2 · 2026-11-03

workspace-20261103-01：成员稳定ID编辑删除、阻止旧名单复活、在线选择；全角@/标点/名称边界、本号接单与回声过滤；原生任务过程页、公开工作说明与工具事实分离、事件分页；普通统一委托剩余目标续接及重复续单保护。原生SSE和不确定事务自动结清未实现，详见REVIEW-0.7.8.2.md。

# 0.7.8.1 · 2026-11-03

cooperative-20261102-01：修复两份Harness实测报告，新增协同模式与手势槽位分配、直接摆料合成、M&S回包监听、满包交互、连锁修饰键、搬运预检与256目标分批、告示牌编辑/退出、水桶射线与燃料复用、JEI变体/回退、心跳健康及历史回执。具体边界与未实测项见REVIEW-0.7.8.1.md。

# 0.7.8 / logistics-20261102-05 · 2026-11-02

新增 run_order / prepare_bag / logistics_status：准备、普通制作/熔炼、实际交付和唯一数量回执；常备模板含必要/期望、固定保护、归仓与保留量；库存维护含低位触发、分批补足、人工任务让出、失败退避/三次暂停、停止后手动启用。修复等待材料任务被历史清理、同份材料重复分配、会话结案被当业务成功。统一工作台加入四个入口与常用任务，Harness忙碌只读查询与摘要分页。见LOGISTICS-DAILY-20261102.md；新构建实机待测。

# 0.7.8 / community-20261102-04 · 2026-11-02

两条主线：显式玩家式FULL预设、自主准备提示与空闲近处补给拾取；多个管理者/成员及UUID接单、待办权限、FIFO与限额、停止/重连不重放、个人交付、条件补给后重新规划。添加team_tasks/team_task_done/team_task_wait及Harness状态。汇报默认简短，支持全局/成员覆盖，公屏独立授权、指向实际发起人。见COMMUNITY-AND-AUTONOMY-20261102.md。

# 0.7.8 / desk-20261101-03 · 2026-11-01

移除独立旧Panel Screen与跳转，观看键盘钩子统一Workbench；旧领域页面作为同一框架中的组件，响应式流式布局与导航归属。统一技能目录，重新归类人设/知识与高级选项；连接/身份/按键草稿保存、原子校验、密钥遮罩及端口应用。修复新面板人工保存入口与原写入锁协作。战斗仅增加边界诊断入口，职业适配未扩展。见DESK-INTEGRATION-20261101.md。

# 0.7.8 / strategy-20261031-02 · 2026-10-31

三档规划策略与基于maxTurns的预算、快速/严谨独立选择、四个预设、30秒有范围的异常加强检查；F8和Home对话快捷设置、侧栏策略显示、Harness只读策略字段。原生推理参数显式开启，Chat/Responses映射，其他协议保持策略实现；不自动换模型/提高权限/重发动作。详见PLANNING-AND-EXECUTION-20261031.md。

# 0.7.8 / universal-20261031-01 · 2026-10-31

原版与通用操作主体：新账本/设置工作台、四主题与观看布局编辑；schema1共享技能和知识目录及五个示例；能力目录、兼容结果分类、视觉/请求计数；GUI布局与语义操作、快捷栏交换、实体右键、明确丢弃；集中权限及本流程批准；流畅模式优先复用服务器同步，严谨模式保留重开核对；Harness显式24小时心跳和有检查点测试队列。保留旧适配器和API协议，不新增服务端依赖。详见REVIEW-0.7.8-universal-20261031.md，游戏/服务器仍待实测。

# 0.7.8 · 2026-10-29

interaction-20261029-03：人工交互单次按下去重、Esc交还时正常关物品菜单、自定义菜单退出及玩家槽位同步、农夫乐事锅完整刷新/槽位角色与砧板实体证据、告示牌文字检索、创造快捷栏建造及相邻支撑面、AE2真实客户端库存/定量取出/整组存入/打开合成申请、原创白龙娘八状态图。离线检查不等于实机通过，详见REVIEW-0.7.8.md。

# 0.7.7 · 2026-10-29

JEI可选公开API查询、模组普通工作台配方、厨房条件读取、配方工坊；伙伴人设/偏好、世界隔离对话与资料导入；四模型协议和用量统计；原创插画与伙伴手记。AE2指南冲突通过单独备份停用Starlight处理，实机待复测。详见REVIEW-0.7.7.md。

# 0.7.5 — 2026-10-28

权限集中与FULL免审批；连接自动续租/断连续作可选；指定物品对方块使用、播种催熟与收获拾取闭环；空耕地索引；动态实体几何与可选诊断；导航转向、近战、自卫盾及原版弓模式。测试和限制见 REVIEW-0.7.5.md。

## 0.7.3 / worksession-20261027-06 — 2026-10-27

- 本地连续流程1..16步、前置物资等待、跨子任务进度与世界检查点；逐动作权限和回执核验保持。
- 制作前缺料可等待临时补给，库存变化后节流重算；农作缺种子短暂等待、不可达未收割目标有界换选。
- 战斗丢失目标不冒认击杀，继续有限索敌；无伤害目标暂避，完成目标后不再要求补武器。
- 主版本保持0.7.3；未自动启动游戏。

## 0.7.3 / localcycle-20261027-05 — 2026-10-27

- 普通导航终点候选保留接近余量，避免边界格中心成为空路径假终点；最后节点必须通过实际到达/交互/拾取条件。无效最终候选排除后有界重规划。
- 新增本地场景测试运行器：校验构建/世界/代次、续租、唯一动作意图、同ID回执查询、状态断言、失败证据、停止与松键核对。动作最多20步、600秒、20MB记录；不自动启用AI或权限，不重放不确定动作。
- 主版本仍0.7.3。构建/游戏启动和换包由当前代理按已有授权执行，脚本本身不启动进程、不改源码、不安装包。

## 0.7.3 / testcontrols-20261027-04 — 2026-10-27

- 设置→权限新增求助提醒开关；关闭后仍记录日志和Harness事件，状态保留原因，普通成功回执、主动对话和权限审批不静音。
- 新增显式测试低血不停工，统一覆盖恢复通道、动作、采集、制作、战斗与前检查的生命阈值；不跳过死亡、饥饿、超时、急停、权限、菜单同步和结果核验。默认关闭。
- 结构化恢复状态报告两个开关，主版本保持0.7.3。

## 0.7.3 / recovery-20261027-03 — 2026-10-27

- 低血中止旧作业、撤销旧模型请求和动作代次，保留控制与观察，进入有界恢复通道；恢复后不重放原任务。
- 同次恢复至多自动尝试一件普通食物，沿用FULL/LIMITED/ASK权限和服务器消耗核验；等待45秒、同次求助提醒一次，接收途中补给后可在预算内继续尝试。
- 恢复中拒绝采集、战斗、任意按键和生产，允许观察、进食、收好鼠标及正常退出菜单；未知界面保留现场。急停、暂停、换维度、租约到期仍优先。
- 失败建议区分需要玩家决策、需先重新观察的不确定结果和可先自行恢复的情况；API规划提示减少无意义求助，不自动重放不确定写动作。此提示不是跨工具重试引擎。
- 结构化观察增加max_health与local_execution.recovery。主版本号保持0.7.3。

## 0.7.3 / executor-20261027-02 — 2026-10-27

- 普通导航区分水平接近与目标高度，连续落地确认；用实际碰撞面计算站立高度与身体净空，支持简单半砖/台阶候选，保留有界搜索/重规划及不改地形限制。
- 拾取增加短期实体缓存、采样上限标记、ID/NBT容量判断、碰撞面站位与分阶段诊断；水中候选有界停止，结束仍核对完整服务器背包。
- 采集可显式指定当前世界普通交付箱，接近满包/容量不足时只交付本次已核实新增的受支持普通产物；计入交付后的总账并返回工作区，最多12次转移。常用原版矿石标签通过客户端注册表解析，未知模组掉落不猜。
- 普通制作可指定当前世界补料来源；先开箱核实库存，计算整份可行配方缺口，最多16次核实取料后用实际背包重新规划。工作站改变时至多两次准备恢复；不重放不确定投料/点击。
- 本地执行入口统一调度暂停、菜单事务、自卫、本地动作与规划；生存阈值适配模组提高的生命上限。
- 侧栏短状态与完整工具返回分离；补充只读check_task、失败建议、中文恢复记录、任务草稿保留和本世界默认来源/交付设置。9项预制技能契约更新为5，模组版本号仍0.7.3。
- 预制技能经验按客户端模组版本环境细分，旧经验保留；界面经验签名增加环境身份。世界地图/库存/检查点仍单独存储。
- Harness记录采用完整帧/差分与10秒完整检查点，切菜单/epoch/世界重新建基线；附离线重放工具并验证旧实测记录可读。
- 195项JUnit（43类）、2项Harness模拟与4项重放检查通过。ForgeGradle离线构建仅跳过其联网证书连通性预检查，保留HTTPS校验和全部既有缓存/依赖。

## 0.7.3 / executor-20261027-01 — 2026-10-27

- 研究并固定下载 LittleMaidSomeInstructions、TLM Sable Compat、JsMacros 源码，复读女仆/AltoClef/Baritone拾取执行；新增来源、许可与适配边界记录。没有新增运行前置或直接代码复制。
- 拾取改为安全邻近站位，允许已同步遮挡实体与范围内下落候选；跟踪移动目标，保留有界冷却、进展与总时长预算，结束时完整服务器背包核对。
- 采集从首批挖掘前到最后完整背包建立总增量，修复阶段间自然拾取漏记；不把耐久变化或外来补给认作指定矿物产量。
- 自动准备工具/工作台可在满快捷栏时交换未选中的无NBT普通原版材料，保留被交换物品；没有安全候选时停止，实际交换仍核对并记账。
- 挖掘有实际进展后最多两次分帧重扫新暴露方块；Harness结构化观察降低至动作2Hz、空闲0.2Hz，原有记录上限与逐事件回执保留。
- 同版本独立构建标识和哈希，保留旧JAR/完整源码基线。新候选不自动安装或启动游戏，实机效果待测试。

# 0.7.3 — 面板与账本、本地行为第一阶段

- 两个顶层入口：账本/设置；操作页归入当前任务，长页面滚轮保留草稿。
- 观看立绘、侧栏、本地对话共享避让布局；非输入交流两行、15秒收起，物品菜单隐藏立绘。
- 世界账本保存任务结果与库存变化；熔炼等待允许补给，补给不冒认产物，点击期间仍核验相关指纹。
- 拾取和清怪采用有界目标冷却/重选；砍树失败原因细分。管理详情暂停动作并允许观看模式正常返回。
- 保持纯客户端、原权限与同步证据边界。完整女仆Brain改造继续分阶段推进。实机步骤见REVIEW-0.7.3.md。

# 版本记录

## 0.7.2 — 2026-10-26

- 改进跳跃周期、近战备武器/索敌/攻击站位/伤害反馈，继续研究官方女仆MIT战斗系统，未移植服务端实体能力。
- 每4块主动拾取；NBT耐久变化不算新增；新增备斧砍树预制流程，共9项，契约版本4。
- F6脱手观看、Home底部本地对话；原始键盘/文本/视角门控，机器Screen保持，急停和审批保留。
- API/HARNESS驱动可选，认证HTTP接口、限时单控制器租约、幂等回执/墓碑、结构化数据和可选截图；标准库控制脚本及本机模拟测试。
- 32个观看角色状态图格，DeepSeek鲸娘/ChatGPT龙娘、萌系/MC像素；用户补充形象已纳入，来源与提示保留。
- 145项JUnit与2项Python模拟检查通过。按用户最后授权备份并更新指定实例、不启动游戏；保留0.7.1基线、完整源码、二进制资源和版本记录。

## 0.7.1 — 2026-10-26

- 按用户偏好继续0.7补丁系列。加入有界组合键/持续输入和客户端轮询/焦点租约桥，静态适配本实例Limitless Ctrl槽；FULL/ASK/LIMITED与能力回执一致，原版受保护键另走专用动作。
- 主副手单次使用与释放；普通主手方块放置，服务端方块更新及物品消耗共同验收。
- 原版普通配方有界递归制作、工作台/炉准备、精确炉投料燃料、有界等待、数量核对并退出。新增3项预制契约，共8项，契约版本3；不自动挖料，不处理NBT原料/返桶配方/未知机器生产。
- 生产工坊面板、侧栏阶段批次、实际改绑键提示；人工点击所有正在控制的容器界面交还控制权。
- 世界/维度检查点记录搬运货物与生产阶段；不确定步骤不可重放，恢复先观察。新增过滤后的有界动作追踪，记录物理焦点和结果来源。
- 133项检查通过，实际补丁JS经ASM分析及JVM加载执行验证。沿用离线构建环境；保留0.7.0基线、0.7.1完整源码与差异；按既有授权更新指定实例，未启动游戏，实机仍待验收。

## 0.7.0 — 2026-10-26

- 补齐界面认知、真实玩家背包、完整交换/装备/副手/鼠标归位；前后完整服务器快照核验，避免客户端预测假成功。
- 采矿/农作/清怪自动从主背包准备工具、种子与武器，契约版本2隔离经验定义；地图仍按世界隔离。
- 普通食物单件进食与服务器数量/饱食度双证据；有界移动/跳跃/潜行/冲刺和模组按键注册名白名单、冲突检查，F9等统一释放。
- 通用物品GUI槽位/按钮/文本框/滚动、原版工作台和炉子槽位角色/进度、有界等待产物、核验后退出；未知机器先观察，控件触发不宣称生产完成。
- F8物品GUI恢复、人工背包点击接管、侧栏界面/进食状态；保留旧GUI观察防重放。
- 离线构建与119项检查通过；0.6.0源码/JAR基线、0.7.0源码与差异保留。按授权部署指定实例并备份旧版，未启动游戏，实机验收待用户完成。

## 0.6.0 — 2026-10-26

- 下载并固定用户指定Maid Intelligence源码，核对代码MIT/资源CC许可；直接改编TaskPlan为WorkPlan，保留署名和MIT许可，其他客户端执行独立适配。
- 增加安全采矿与指定怪物清理，预制技能总数5；提供参数、前置、执行、核验和恢复说明，接入AI、本地口令、面板、共享经验与世界记录。
- 采矿分帧收集候选、固定范围、正确工具与风险检查，服务器空气回执才计方块数；旧采集工具同步升级。
- 清怪仅僵尸/骷髅/蜘蛛；攻击后服务器死亡事件及UUID去重，独立主动清怪权限默认关闭，追踪/攻击/时间有界。
- 自卫使用服务器伤害来源替代客户端未同步AI目标；近战最多8秒，低血或未知战术求助，期间暂停后勤步骤；侧栏显示战斗与撤离提醒。
- 离线构建与101项测试通过；保留0.5.0基线、源码、差异和研究快照。开发验证后按用户最新授权部署到指定Boosted FPS Forge实例，备份旧0.4.0并校验哈希；未启动游戏，真实玩法待验收。

## 0.5.0 — 2026-10-26

- 下载并固定东方女仆官方1.20分支、核对Minecraft1.20.1和代码MIT/资源CC许可证；逐项研究任务、目标、条件、停止和库存剩余量处理；仅独立实现正常客户端玩家流程。
- 新增定量搬运、掉落物收集、原版成熟作物收割补种三项预制技能；每项提供参数、前置、步骤、核验与恢复说明，统一接入权限、面板和AI工具。
- 搬运按本次新增ID+NBT清单交付并重开核验；拾取要求服务器背包证据；补种要求服务器幼苗更新和种子消耗共同证明。
- 通用预制契约、自定义技能库、跨世界汇总经验和具体世界记录分文件；经验可查看、导出和备份后导入，未验证序列仅记步骤完成。
- 新增OFF/AUTO/DEMO视觉模式、每任务预算和冷却、模型图片拒绝后的单次文本降级、待验证界面线索与人工确认布局缓存。
- 人工示范由用户手动开始，限20步，记录前后数据与本地截图；不自动上传、训练或重放。侧栏显示记录进度。
- 新增规则和本机模拟接口测试；沿用离线构建环境；本轮不安装JAR、不改整合包配置、不启动游戏、不调用真实模型API。实际玩法验收仍待完成。

## 0.4.0 — 2026-10-26

- 增加一次性目标库存补给：目标确认、查源、分批取放、重开证明、最终数量与失败回执。
- 新增补给面板、本地口令和 AI restock 工具，复用原权限；排除同箱/双箱自搬自。
- 侧栏任务卡显示最近确认库存、已核实送达、账面携带、往返、下一步与不确定状态；异常/审批可置顶和已阅。
- AI 回复、异常/审批、完成回执可分别同步公屏，默认侧栏；公屏限频、去重与安全截断。
- 支持暂停/继续；@本地指令无需模型，审批拒绝不再让复合任务永久等待。箱子/配置界面通过独立 GUI 事件捕捉停止键。
- 共享技能和地图分离方案沿用；新增 restock 过程可作为受控技能步骤。
- 检查用户指定 Boosted FPS Forge 47.4.28 实例，备份调整三份其他 Mod 配置，并按授权安装验证后的运行 JAR。
- 保留 0.3.1 源码/JAR 基线、完整 0.4.0 源码与差异记录。未启动游戏或调用真实 API；实机验收待用户完成。

## 0.3.1 — 2026-10-26

- 复核现有 0.3.0，原地继续开发，保留修改前源码和原始构建 JAR。
- 普通容器观察和重开核对要求完整且稳定的客户端服务器同步证据。
- 增加被动数据包观察器；已知方块更新及时失效，未知对象更新按预算处理；扫描明确未知格子数。
- 箱子移除、同 ID 重放、双箱布局变化使旧库存失效；重新打开替换历史快照。
- 共享技能库与世界地图/库存/执行经历分开，增加迁移冲突保留、地点重绑和单独技能导出/导入。
- 保护损坏的地图/技能文件不被空白状态覆盖；覆盖技能前备份。
- 紧急停止不追加归还点击；具体报告缺货、背包/容器空间不足和可能部分转移；部分完成停止技能。
- 未知机器记录为未分类可见槽位，自动取放等待专用适配。
- 新增离线回归与本机离线构建入口，保留现有构建环境。
- 未安装整合包、未启动游戏、未调用真实 API；实际游戏结果待验收。

## 0.3.0 — 接手基线

已有分帧世界扫描、世界对象与历史库存、菜单观察令牌、可见交互站位、取放与重开数量核对。历史构建成功、25 项测试结果无失败；此前没有用户整合包实机验收证据。本轮基线离线构建成功，原测试任务使用已有缓存结果。
# 0.7.6 / inventory-20261028-02

- 修复farm_cycle不同阶段混用附近旧作物，按本批坐标与阶段确认推进。
- 新增主背包同完整指纹堆叠合并，每次点击与鼠标物品经完整服务器快照核验。
- 按世界和角色保存随身库存、时间、NBT、耐久、历史确认与有界变化记录；补给变化不冒认生产成果。
- 正常打开轮盘不再误报按键中止；原版无NBT刷怪蛋增加服务器新实体核验。
- 自卫近战阶段避免每刻释放举盾输入，结束清理旧自卫状态。仍待本版实机验证。

# 0.7.6 / input-20261028-03

- 修复人工接管时每刻清空真实移动按键；只释放AI持有的输入。
- 增加打开机器前的已核验空手准备、24格内已加载记忆工作站复用。
- 修正熔炼产物卡片和已确认缺货的零转移回执。
- Harness能力查询、急停后同世界只读回执；兼容API地址和响应规范化。

# 0.8.2 · 2026-11-17

smelt-recovery-20261117-01：R44–R47 熔炼预检与物品归属、燃料缺口及补料箱实际核对、菜单观察上下文统一、采矿阻挡坐标和恢复建议。 [R44–R47 修复与验收](docs/releases/RELEASE-0.8.2-R44-R47-20261117.md)

# 0.8.2 · 2026-11-15

decision-capabilities-20261115-01：按照 JAR 工程需求书补全日常动作候选、合法工具发现、死亡恢复阶段、暂停诊断、落点碰撞容差、HTTP/1.1及错误详情、任务状态实时投影、配置重载和自绘GUI语义入口。保留原接口并增加 contract_version=1。 [能力补全验收](docs/releases/RELEASE-0.8.2-CAPABILITIES-20261115.md)

# 0.8.2 · 2026-11-14

cloud-local-decision-20261114-01：可选关闭/云端/本地判断层，独立地址、模型与凭据，Google Decisions/Jev/OpenAI协议，候选任务选择及可选提交，旧判断失效与相同现场失败提示。统一导航破坏和搭路权限，显式仅绕行优先；补暂停诊断、授权恢复、落点预检、关键方块覆盖提示、item replace回读、实体ID转向、采矿超时原因与查询裁剪数量。真实模型服务和游戏闭环待测。 [判断层接入说明](docs/releases/RELEASE-0.8.2.md)

