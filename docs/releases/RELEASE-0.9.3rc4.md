# MineCompanion 0.9.3rc4（Forge 1.20.1 / NeoForge 1.21.1 · 26.1.2 · 26.2）

> 发布日期：2026-12-18（2026-12-21 增补 NeoNavigator v2 与 26.1.2 / 26.2 移植版） · GitHub Pre-release：[`v0.9.3rc4`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.3rc4)（仍保留 [`v0.9.2`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.2) 为公开 `Latest`；本版为离线编译与仿真验收通过后的预发布测试版，待实机联机验收）  
> 源码分支：
> - Forge 1.20.1 [`main`](https://github.com/zhangyunfei0415/MineCompanion/tree/main)（标签 `v0.9.3rc4`）
> - NeoForge 1.21.1 [`neoforge-1.21.1`](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-1.21.1)（标签 `v0.9.3rc4-neoforge` / `v0.9.3rc4-neoforge-1.21.1-neonav-05`）
> - NeoForge 26.1.2（ATM11 预备） [`neoforge-26.1.2`](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-26.1.2)（标签 `v0.9.3rc4-neoforge-26.1.2-neonav-02`）
> - NeoForge 26.2 [`neoforge-26.2`](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-26.2)（标签 `v0.9.3rc4-neoforge-26.2-neonav-02`）

Minecraft **1.20.1 Forge**（`forge-1.20.1-0.9.3rc4-03` · Java 17 · Baritone 1.10.1）与 **1.21.1 NeoForge**（`neoforge-1.21.1-0.9.3rc4-baritone-03` · Java 21 · Baritone 1.11.3）于 2026-12-18 首发 `0.9.3rc4` Pre-release；2026-12-21 增补三个 **NeoNavigator v2** 无 Baritone 版本，并于同日依据代码审阅将 26.x 线更新至 `-neonav-02`：**NeoForge 1.21.1**（`neoforge-1.21.1-0.9.3rc4-neonav-05` · Java 21 · NeoForge `[21.1.0,21.2)`）、**NeoForge 26.1.2 / ATM11 预备**（`neoforge-26.1.2-0.9.3rc4-neonav-02` · Java 25）与 **NeoForge 26.2**（`neoforge-26.2-0.9.3rc4-neonav-02` · Java 25）。每个客户端实例仅安装与游戏版本、加载器及导航引擎对应的单个运行包 JAR（跳过 `*-sources.jar`）。

---

## 一、核心改动一览（`0.9.3rc1 → 0.9.3rc4`）

### 1. 零硬编码通用机器执行器与跨模型技能复用（`0.9.3rc4-03`）
- **五层声明式通用架构**：
  - [GenericMachineSpec](../../src/main/java/dev/mibao/companion/GenericMachineSpec.java)（配方/机器模板 JSON 解析与 `BundleSanitizer` 严格清洗）、[GenericMachineLayoutResolver](../../src/main/java/dev/mibao/companion/GenericMachineLayoutResolver.java)（基于 GUI `(x, y)` 坐标、`container_slot` 容差与控件树绑定角色，拒绝脆弱绝对槽位下标）、[GenericMachineEngine](../../src/main/java/dev/mibao/companion/GenericMachineEngine.java)（纯 Java 状态机，驱动实机与离线仿真器）、[MachineSkillStore](../../src/main/java/dev/mibao/companion/MachineSkillStore.java) 与 [GenericMachineJob](../../src/main/java/dev/mibao/companion/GenericMachineJob.java)（运行期适配器）。
  - 经正则扫描上述 5 个核心类均含 **0 处** `qed|excessive_utilities|aaron|magnum_torch|chandelier` 模组硬编码；特定工位模板数据隔离在 `GenericMachineCatalog`。
- **强模型探测一次、轻量模型持续复用（`CANDIDATE → VERIFIED → INVALIDATED`）**：
  - 在打开非原版容器时由 `Actions` / `GuiContext` 注入 `machine_observation`；通过 `material_prep` 动作 `save_machine_skill`、`list_machine_skills`、`machine_process`、`machine_skill` 与 `stations[kind=machine]` 统一接入（工具总数保持 **228** 个，未触发 DeepSeek 工具菜单 36,000 字符前缀缓存退化）。
  - 支持 Type 1 变长自定义合成网格与 Type 2 异构多输入/燃料/按钮触发（`button_click`）/延时即时消费（`immediate_on_insert`）/主副产物/`QUICK_MOVE → PICKUP` 兜底取物及光标优先收回背包；支持损坏布局 `LAYOUT_UNVERIFIED` 零点击拦截、5/8 热恢复不重复投料与实时权限撤销拦截。
  - **QED 迁移与隔离开关**：双端默认关闭旧专用路径（`Store.config.legacyQedFallback = false`），由通用机器引擎按 `GenericMachineCatalog` 驱动 QED；在 Forge 1.20.1 中显式开启 `legacyQedFallback = true` 会按边界拒绝并返回 `[STATION_UNSUPPORTED]`，不伪称旧 1.21 专属循环可执行。

### 2. 精确鼠标手势、多批合成与容量/酿造/JEI 闭环（`0.9.3rc3` + `0.9.3rc4`）
- **精确摆料与连续多批合成（`GridFillPlanner` / `CraftBatchJob`）**：
  - 修复整堆转移与 `planGridBatches` 多材料槽位指纹相互覆盖问题，补全完整网格均匀拖拽（如 `G-28` 52 点击、`9×56` 取半、`9×1`）与禁用拖拽回退；`CraftBatchJob` 严格限定仅统计 `playerMainSlot(0..35)`、扣除预约与保护物料、记录 Phase-5 `PICKUP` 间同步并分离 `requestedBatches` 与 `confirmedBatches`。
- **容量预测、酿造装水与 JEI 修复（`InventoryCapacityPlanner` / `BrewJob` / `BottleFillPolicy` / `JeiTransferJob`）**：
  - 修正 `STAGE_TO_CONTAINER` `freed` 计数起点并保护在途配方 DAG 输入/输出栈不被暂存；
  - `BrewRecipePlan` 与 `BrewJob` 打通 `strong_regeneration` / `strong_healing` / `fire_resistance` / `healing` / `regeneration` 三阶段自动酿造、显式 `water_source` / 炼药锅水位及水桶补水校验、装瓶前主背包空位硬校验、烈焰粉放行、半壶续作热恢复与暂停安全计时；
  - `JeiTransferJob` 补齐模组菜单同步等待、前后快照核验与 Forge `ResourceLocation.tryParse(id)` 非法配方 ID 容错。

### 3. 持久任务账本、动态 AE 对账与 F8 恢复解锁（`0.9.3rc2` + `0.9.3rc4`）
- **双边部分确认与零写入取消（`ProductionCheckpoint` / `OperationLedger` / `PrepTaskSummary` / `MaterialTransferOperation` / `AeTransferJob`）**：
  - 修复 AE 混合型合成计划误拦截、精妙存储（Sophisticated Storage）实体槽位误识别与无线终端失效边界；补全单/批量 AE 提取并发增益校验并严格拒绝 `"unknown"` AE 网络身份；
  - 支持 `transfer_partial` / `VERIFIED_PARTIAL` 半数证明保留（如 5/8 交付后递增到 8/8 结案不重发、不漏锁），零写入拒绝记为 `"cancelled"` 并从待办列表剔除；`PrepTaskSummary` 输出 `≤2,048` 字符脱敏可分页摘要。
- **消除 `auto_isolated` 幽灵阻塞（`RecoveryReview`）**：
  - 解除对 `auto_isolated` 硬锁的列表屏蔽，允许后台 `autoReconcile` 在迟到精确证据（`transfer_started` / `transfer_partial`）抵达时自动结案，或由玩家按 **F8** 逐条核实提交（`commit()`）解除并同步扣减 `required_f8_clicks`。

### 4. 三档审批预设、站台票据、导航安全与 Forge 1.20.1 适配（`0.9.3rc4`）
- **审批与撤权一致性（`ApprovalPresetPolicy` / `ApprovalBindingPolicy` / `PreDispatchGate` / `PermissionPolicy` / `Agent` / `WorkbenchSettingsViews`）**：
  - 落地 `request_each` / `smart_custody` / `full_custody` 三档预设与旧自定义兼容；`REQUEST_EACH` 不再被任务级 `askApproved` 旁路；扩展 `HIGH_IMPACT`；将 `craft_batch`/`craft_recipe`/`smelt_batch`/`organize_inventory` 等纳入 GUI 权限检查，免除只读 `reconcile`/`save_machine_skill`/`policy_whitelist(list)` 误拦截；
  - 单次审批严格绑定规范化参数、嵌套 `destination`/`stations[0]` 坐标、`world|dimension|epoch` 与 120s TTL；F8 8 项权限切换即时调用 `revokeTaskApproval()` 并清理 `pendingApprovalParent`；`Actions.Job.childJob` 补齐暂停延迟子任务续接与 `MoveJob` 去重。
- **导航防空、现场防护与平台专项加固（`BaritoneNavigation` / `Navigator` / `ScaffoldJob` / `TemporaryFacilityRecord` / `Store` / `CommandSettings`）**：
  - 新增 `[AERIAL_GUARD]` 空中意外升空熔断与点燃营火/有害流体识别、分离直达站位与邻格危险排序、新建临设账本跟踪搭建与回收；
  - **Forge 1.20.1 `reobfJar` SRG 混淆修复**：[Store.initialRoot()](../../src/main/java/dev/mibao/companion/Store.java) 改用 `Class.forName` 仅探测类存在 + 直接字节码调用 `Minecraft.getInstance().gameDirectory`（经 `javap -c -p` 核验已重映射为 `Minecraft.m_91087_` / `f_91069_`，0 处脆弱字符串反射），保证无头 JUnit 与真实游戏双安全。

---

## 二、协作分工记录（`0.9.3rc1 → 0.9.3rc4`）

- **项目维护者**：确定 `0.9.3` 双平台保留 Baritone、暂缓自研 NeoNavigator、将复杂度沉淀进本地执行器而非设置页的核心产品路线；提供多轮实际测验反馈并主导各轮节奏与发版把关。
- **GPT-6.2 / 6.3 Astra & Codex**：
  - 编写 `0.9.3rc2` / `0.9.3rc3` / `0.9.3rc4` 工程规划与复审任务书；
  - 解决 Windows JDK Unix Domain Socket 回环故障（进程级 TCP 回退方案），修复 `0.9.3rc3` NeoForge 编译、精准摆料（G-28）/ 多材料合成 / 容器能力与 DeepSeek 缓存回归；
  - 主导 `0.9.3rc4-02` 第二轮双平台攻坚（5/8 热恢复、延迟双边回执、三阶段酿造与水锅补水、Navigator 交互站位危险过滤、NeoForge 旧 QED 执行器与 `-02` 双端打包）。
- **Gemini（Hydrogen / Neon）**：
  - **Hydrogen**：基于真实游戏备料基准复盘系统性暴露多批合成、动态 AE 归因与容量痛点，推动通用策略下沉至 Mod 本地执行器；
  - **Neon**：完成 `0.9.3rc2`、`0.9.3rc3` 核心施工；对 `0.9.3rc4-02` 进行第一阶段独立复审（冻结证据并定位 15 项 P0、14 项 P1、8 项 P2 与 5 项测试缺口）；主导 `0.9.3rc4-03` NeoForge 1.21.1 全部 P0/P1 修复与零硬编码通用机器执行器建设（通过 QED 与无特例 `acme:alloy_kiln` 异构泛化及跨模型技能复用测试）；编写 Forge 1.20.1 迁移指南、复审 DeepSeek Forge 迁移并检出 `Store.initialRoot` SRG 混淆反射 P0 与 2 项 P1；执行本次双平台 GitHub 发布与文档归档。
- **DeepSeek（`deepseek-v4.1-flash`）**：
  - 主导 `0.9.3rc4-01` 第一轮双平台施工，按矩阵回移 Forge 1.20.1 缺失能力并落地 W2–W7 账本、自动恢复、容量规划、防空保护、酿造装瓶、审批绑定、QED 只读合同及 Forge Harness 异步测试助手；
  - 根据迁移指南完成 `0.9.3rc4-03` Forge 1.20.1 全部 46 个源码与测试增量移植，按复审反馈修复 `Store.initialRoot` SRG 重映射、`JeiTransferJob` `ResourceLocation.tryParse` 与 `MaterialPrepJob` QED 预览分支，跑通 Forge 全套 1,160 项回归。

---

## 三、离线自动化验证与发布附件（0 失败 / 0 错误 / 0 跳过）

### 自动化测试结果
- **Forge 1.20.1（`forge-1.20.1-0.9.3rc4-03`）**：
  - Gradle `test --rerun --offline --no-daemon`：**`211` 套件 / `1,160` 项通过**（含 `Rc4Phase1ReviewFixesTest` 5/5、`Rc4GenericMachineExecutorTest` 5/5、`DeepSeekToolSurfaceTest` 13/13、`ToolSchemasTest` 8/8、`PreDispatchGateTest` 12/12、`Rc4ApprovalPresetTest` 6/6、`Rc4ApprovalBindingTest` 3/3、`Rc4RecoveryAutomationTest` 3/3、`Rc4StatusSummaryTest` 2/2）；
  - Python：`test-harness-lease-client.py` `28/28`、`test-harness-wake-bridge.py` `5/5` 通过；
  - 静态核查：5 个通用机器核心类 0 硬编码；`javap -c -p` 核验运行 JAR `Store.class` 存在 `Minecraft.m_91087_` / `f_91069_`；`companion_input.js` SHA-256 `fb7bd2194e0cffa9e06df93cf76d98b66e3489c40c36e532e62c2b6318550dfd` 未变；内嵌 `baritone-api-forge-1.10.1.jar`（511,024 B）与原件一致。
- **NeoForge 1.21.1（`neoforge-1.21.1-0.9.3rc4-baritone-03`）**：
  - Gradle `:test --rerun`：**`54` 套件 / `304` 项通过**（含 `DeepSeekCacheTest` 10/10、228 工具未破 36,000 字符上限、`Rc4GenericMachineExecutorTest` 5/5、`Rc4Phase1ReviewFixesTest` 5/5 等全部 16 套 RC4 测试）；
  - Gradle `:sharedCoreTest --rerun`：**`164` 套件 / `884` 项通过**；
  - Python：`test-harness-neoforge.py` `9/9`、`test-harness-lease-client.py` `28/28`、`test-harness-wake-bridge.py` `5/5` 通过；
  - 静态核查：5 个通用机器核心类 0 硬编码；内嵌 `baritone-api-neoforge-1.11.3.jar` SHA-256 `7f9f40952c49e78388e4e9ceaa6fd91a5b662238e06c997b3de5438177f99d8d` 与原件一致。

- **NeoForge 1.21.1 · NeoNavigator v2（`neoforge-1.21.1-0.9.3rc4-neonav-05`）**：
  - Gradle `test --rerun build -PnavEngine=neonav`：`56` 套件 / **`315/315`** 通过（0 失败 / 0 错误 / 0 跳过，新增 `ModsTomlRangeTest` 验证 `neoforge` 依赖范围 `[21.1.0,21.2)`，兼容如 `21.1.249` 等较早的 1.21.1 NeoForge 版本）；Python `test-harness-neoforge.py` `9/9` 通过；ZIP CRC 校验通过，零 Baritone JAR / JarJar / 包 / GPL 许可。
- **NeoForge 26.1.2 · ATM11 预备 · NeoNavigator v2（`neoforge-26.1.2-0.9.3rc4-neonav-02`）**：
  - Gradle `test --rerun build`：**`56` 套件 / `318/318`** 通过（0 失败 / 0 错误 / 0 跳过，新增 `ClientRecipesFallbackTest` 4/4）；Python `test-harness-neoforge.py` `9/9` 通过；7 个 Mixin / 21 个目标描述符与 MC 26.1.2 字节码一致，3 份 Mixin 配置均声明 `JAVA_25`；`pack.mcmeta` 采用 `[84, 0]..[101, 1]` 并通过客户端/服务端 codec 兼容性校验；ZIP CRC 校验通过，零 Baritone JAR / JarJar / GPL。
- **NeoForge 26.2 · NeoNavigator v2（`neoforge-26.2-0.9.3rc4-neonav-02`）**：
  - Gradle `test --rerun build`：**`56` 套件 / `318/318`** 通过（0 失败 / 0 错误 / 0 跳过，新增 `ClientRecipesFallbackTest` 4/4）；Python `test-harness-neoforge.py` `9/9` 通过；7 个 Mixin / 21 个目标描述符与 MC 26.2 字节码一致，3 份 Mixin 配置均声明 `JAVA_25`；`pack.mcmeta` 采用 `[88, 0]..[107, 1]` 并通过客户端/服务端 codec 兼容性校验；ZIP CRC 校验通过，零 Baritone JAR / JarJar / GPL。

### GitHub Release 附件清单（11 项）

| 文件名 | 大小（字节） | SHA-256 |
| :--- | ---: | :--- |
| `logistics-companion-0.9.3rc4.jar` | 17,955,900 | `e91f9eca7751269e3fb499c92639fd60aca8494e61e1ee5973e677411646ac9b` |
| `logistics-companion-0.9.3rc4-sources.jar` | 15,315,566 | `a596021186c53ea509b4a256428c1a82eeef60b189c436bfff98b7f52a807685` |
| `logistics-companion-neoforge-1.21.1-baritone-0.9.3rc4.jar` | 19,175,687 | `9cd893357363d6c4def9bf37e2cc903ad456b2271987dc45d6682c4a551e03af` |
| `logistics-companion-neoforge-1.21.1-baritone-0.9.3rc4-sources.jar` | 11,948,612 | `4abc7b95df72e2d85d748a4c2d8ed96b1dce1e01530e932e772f43d42da7d9c1` |
| `logistics-companion-neoforge-1.21.1-neonav-0.9.3rc4.jar` | 14,408,216 | `a68493cee0eeefa7e9f3250749471cc2448ba6e203f43d0203135532918f0b7a` |
| `logistics-companion-neoforge-1.21.1-neonav-0.9.3rc4-sources.jar` | 11,952,945 | `ef5640916d245cd25185a1b5b111a44b0ae071702925dd504fda1e37ffd8a7b3` |
| `logistics-companion-neoforge-26.1.2-neonav-0.9.3rc4.jar` | 14,413,861 | `94c02ed91e40fd45d38644fc72d065b204908c7af7f043d35907769d60e09111` |
| `logistics-companion-neoforge-26.1.2-neonav-0.9.3rc4-sources.jar` | 11,958,068 | `2563ca46c3f31deb1d196751555721309dab1260397bdfa8c6d7a389b8dbbb22` |
| `logistics-companion-neoforge-26.2-neonav-0.9.3rc4.jar` | 14,418,621 | `0f0ccf749c7dfd9ffdd8681260bba01c003a2c26a139ff624133854744f1eb8c` |
| `logistics-companion-neoforge-26.2-neonav-0.9.3rc4-sources.jar` | 11,955,859 | `ba11e5e931bfd6ae6b8e66f96bd5352ffb6ddbbed3333a2ca773e0f68da5e9cf` |
| `SHA256SUMS.txt` | — | 请见发布页校验文件（覆盖以上 10 个 JAR） |

---

## 四、待实机验收范围

本版当前为 **GitHub Pre-release**，目前全部自动化验证均在离线编译、单元测试与有状态确定性仿真器内完成，**尚未完成真实游戏整合包客户端联机实测**：
- 真实整合包内陌生模组容器 / QED / 合金炉界面与服务端 `revision` 同步延迟、JEI 跨模组转移与 AE2 无线终端真实环境表现；
- 5/8 任务中断 → `auto_isolated` → F8 核实解除 → `resume` 全链实机恢复与 Forge 客户端首次启动路径确认；
- `1.21.1` / `26.1.2`（ATM11） / `26.2` 三个 **NeoNavigator v2** 包在真实客户端中的启动加载、F8 面板、配方同步、窗口焦点/按键与移动路径实测。

请在独立备份测试存档中使用单一对应加载器运行包进行实机验证。

---

## 五、NeoNavigator v2 升级与 26.1.2 / 26.2 移植补充（2026-12-21）

### 1. NeoNavigator v2 升级（`neoforge-1.21.1-0.9.3rc4-neonav-05`）
- **兼容旧版 NeoForge 1.21.1（`-neonav-05`）**：将 `META-INF/neoforge.mods.toml` 的 `neoforge` 依赖范围由 `[21.1.266,21.2)` 放宽至 `[21.1.0,21.2)`（已核验全部 `net.neoforged.*` 调用均为 21.1.x 稳定接口），可正常加载于 `21.1.249` 等较早的 1.21.1 NeoForge 整合包，并新增 `ModsTomlRangeTest` 防止版本下限回归。
- **规划核心与 3D 飞行启发**：clean-room 零破坏（`allowBreak=false` / `allowPlace=false`）；`NavGoal` 修复 3D 飞行垂直启发值低估（`MIN_FLY_ASCEND_Y_COST=2.3`、`MIN_FLY_DESCEND_Y_COST=2.0` 及 `yHeuristic`/`yBandHeuristic` 重载，严格保持可采纳）；`NavPlanner` 新增动态启发权重 `selectHeuristicWeight(...)`（常规/避让区 `1.001`、长距地面 >60 或飞行 >24 为 `1.08`）；`NavContext` 新增 `withYBounds(minY, maxY)` 与快照垂直窗口对齐。
- **物理移动与地形感知**：`NavMoveModel` 支持脚手架顶层 `CLIMB_DOWN` 下降、O(1) 无分配安全软代价 `groundSafetyPenalty(...)`（熔岩/危险邻格 `+3.5`、跌落边缘 `+0.6`，不封死唯一通路）以及 1–3 格跑酷扩展（含 `FULL` 模式下带助跑格校验的 3 格冲刺跳）；`MoveAction.isCollinearSkippable()` 扩充支持 `DIAGONAL` 与 `FLY_DIAGONAL`；升级执行器控制与微脱困策略。
- **纯净零 Baritone 构建**：`navEngine=neonav` 构建不包含任何 Baritone JAR、JarJar、包或 GPL 许可文件。

### 2. Minecraft 26.2 与 26.1.2（ATM11 预备）移植
- **工具链与依赖**：Java 25 + ModDevGradle `2.0.151`；
  - `neoforge-26.2`：`NeoForge 26.2.0.95`（`[26.2,)`、`minecraft=[26.2,26.3)`）、`JEI 30.48.0.244`、`loaderVersion="[3,)"`；
  - `neoforge-26.1.2`：`NeoForge 26.1.2.130`（`[26.1.2,)`、`minecraft=[26.1.2,26.2)`，兼容 `26.1.2.93`+）、`JEI 29.54.0.123`、`loaderVersion="[3,)"`。
- **关键 API 与 Mixin 适配**：
  - `MinecraftInputMixin` 改挂 `Window#onFocus(JZ)V`（26.x 已移除 `Minecraft#setWindowActive`）；12 个 `Screen` 子类迁移至 `extractRenderState` / `extractBackground` / `MouseButtonEvent` / `KeyEvent` / `CharacterEvent`；`DeskEditBox` / `NeoDeskEditBox` 迁移至 `addFormatter(EditBox.TextFormatter)`；`InputHooksTest` 更新为校验实际 26.x 目标签名。
  - **GL/Vulkan 异步截图**：`HarnessController` 与 `VisualAssist.tick()` 改用异步回调直接 `writeToFile`；`VisualAssist.attach()` 改用非阻塞 `pendingPng` 缓存（不阻塞渲染线程）。
  - **配方 / JEI / 石切机**：`ClientRecipes` 缓存 `RecipesReceivedEvent` 的 `RecipeMap` 与代际计数（并在断线时 `clear()`），配套 `OnDatapackSyncEvent` 同步原版配方类型；`JeiCompanionPlugin` 适配 JEI `30.48` / `29.54`；`VanillaMenuModel` 适配 `StonecutterMenu.getVisibleRecipes()`。
  - **稳定性与差异修复**：修正 13 处 `WorldMemory.Inventory.items` 误替换；修复 `BedRestJob` `BED_RULE` 判定避免主世界被反向拒绝；迁移新实体/方块包名、`EnvironmentAttributes`、`Permissions.COMMANDS_GAMEMASTER`、`ServerboundMovePlayerPacket.Rot`（4 参数）、容器包记录、`FramerateLimitTracker`、`SoundManager#updateCategoryVolume` 与测试组件绑定。
  - **26.2 → 26.1.2 增量回退**（6 处）：`.gui.screen()` → `.screen`、`.gui.setScreen(` → `.setScreen(`、`.gui.hud.isHidden()` → `.options.hideGui`、`.gameRenderer.mainRenderTarget()` → `.getMainRenderTarget()`、`Items.BED.white()` → `Items.WHITE_BED`、`EntityTypes.*` → `EntityType.*`。
- **26.1.2 / 26.2 审阅修订（`-neonav-02`）**：
  - **原版/插件服配方书回退（`ClientRecipes`）**：当 `RecipesReceivedEvent` 未触发且 `cachedMap` 为空时，自动从 `mc.player.getRecipeBook().getCollections()` 合成真实 `RecipeMap`（覆盖 `ShapedRecipe`、`ShapelessRecipe`、`SmeltingRecipe`、`BlastingRecipe`、`SmokingRecipe`，跳过营火显示项，使用 `minecraft` 命名空间 ID 以兼容既有熔炼/物流过滤，并按 `(level, player, collections)` 签名缓存及同步递增代际计数）；服务端同步的 `RecipeMap` 始终优先，断线 `clear()` 同时清空两套缓存。
  - **资源包格式升级（`pack.mcmeta`）**：移除遗留 `pack_format: 34` 与 `ATM10` 描述，升级至 26.x 官方 `min_format` / `max_format`（`26.1.2`：`[84, 0]`–`[101, 1]`；`26.2`：`[88, 0]`–`[107, 1]`），通过 `PackMetadataSection.forPackType(...)` 对 `CLIENT_RESOURCES` 与 `SERVER_DATA` 双端 codec 兼容性校验。
  - **Mixin 兼容等级升级**：`minecompanion.input.mixins.json`、`minecompanion.receipts.mixins.json` 与 `minecompanion.compat.mixins.json` 全部由 `JAVA_21` 升级为 `JAVA_25`。
- **设置页规划**：按当前产品路线，F8 设置界面精简延后至 `1.0` 正式版进行。
