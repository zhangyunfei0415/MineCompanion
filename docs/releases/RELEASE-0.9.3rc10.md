# MineCompanion 0.9.3rc10（Forge 1.20.1 / NeoForge 1.21.1 · 26.1.2 · 26.2）

> 发布日期：2026-12-25 · GitHub Pre-release：[`v0.9.3rc10`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.3rc10)（公开 `Latest` 仍维持 [`v0.9.2`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.2)）

本版汇总 `0.9.3rc5 → 0.9.3rc10` 在空岛与大型工业整合包实机测验中发现并修复的高频问题，并将全部改进完整同步至 **4 条 Minecraft 平台分支**。请按游戏版本与加载器选择运行包，跳过 `sources.jar`，每个实例仅安装一个运行包。

| Minecraft | 加载器范围 | 运行环境 | 导航引擎 | 源码分支 | 附注标签 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **1.20.1** | Forge `[47.4.0,48)` | Java 17 | Baritone 1.10.1 | [`main`](https://github.com/zhangyunfei0415/MineCompanion/tree/main) | `v0.9.3rc10` |
| **1.21.1** | NeoForge `[21.1.0,21.2)` | Java 21 | NeoNavigator v2（零 Baritone） | [`neoforge-1.21.1`](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-1.21.1) | `v0.9.3rc10-neoforge-1.21.1-neonav` |
| **26.1.2** | NeoForge `[26.1.2,)` / `26.1.2.130+` | Java 25 | NeoNavigator v2（零 Baritone） | [`neoforge-26.1.2`](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-26.1.2) | `v0.9.3rc10-neoforge-26.1.2-neonav` |
| **26.2** | NeoForge `[26.2,)` / `26.2.0.95+` | Java 25 | NeoNavigator v2（零 Baritone） | [`neoforge-26.2`](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-26.2) | `v0.9.3rc10-neoforge-26.2-neonav` |

> 说明：本版 NeoForge 三条线（`1.21.1` / `26.1.2` / `26.2`）仅发布零 Baritone 的 **NeoNavigator v2** 构建（不附带 NeoForge Baritone JAR）；Forge 1.20.1 继续携带 **Baritone 1.10.1**，作为 1.0 规划统一迁移 `NeoNavigator` 之前的 Baritone 最终基线。

---

## 一、`0.9.3rc5 → 0.9.3rc10` 累计核心改动

### 1. 虚空搭桥、半砖平台与防坠物理闭环（`rc6–rc7`）
- **潜行探边与防振荡物理模型**（`PlatformJob` / `PlatformPhysics` / `PlayerControls`）：
  - 移除 `PlayerControls.applyMovementOverlay` 对潜行方向输入的覆盖缩放，支持原版潜行探边回看侧面放置完整方块与半砖（`half="bottom"/"top"`）；
  - 按安全停点区间与提前制动策略消除边缘往返振荡，为单格施工补齐硬超时与结构化诊断；
  - 将 `WAIT_RECEIPT` 交易核验与 `SAFE_RETREAT` 避险解耦（遇险立即回退并保留原交易核验、绝不重发）；支持完整方块向下半砖的受控过渡判定；
  - 新增 `PlatformPhysicsSimulationTest` 覆盖三维摩擦、连续支撑与虚空边缘回归用例。
- **容器 `QUICK_MOVE` 与桶核验修补**：
  - 修复 `CraftingMenu`（FastBench）输出槽与双箱 `QUICK_MOVE` 同步核验；满箱无变化时返回明确未变化提示，避免误判已存入；
  - 桶交互同时采信目标 `BlockEntity` 的 `tank` /流体能力变化，修复瓷桶与木桶/坩埚交互误报 `[BUCKET_UNCONFIRMED]`。
- **`AutoActionJob` 与破损工具保护**：
  - 豁免 `refillMove` 打开背包界面的瞬态 `InventoryScreen`，避免搬运原料时任务自停；
  - 原料归零后完成筛底 `contents` / `progress` 空手排空收尾；
  - 识别耐久见底留包（broken）工具，挖掘前自动切用可用工具或返回 `[TOOL_BROKEN]`。

### 2. 合成同步、大包标签配方与模组 GUI 兼容（`rc8`）
- **FastBench 中间配方自动重同步**：在 `CraftingMenu` 触发中间配方或逐格清格发生短时预测失配时自动重同步复核，避免等待超时后锁死在 `waiting_for_stable_server_contents`。
- **大包标签配方单步直达快路径**（`RecipePlanner`）：增加原版/单配方直达快路径与 `isCyclePrunedRecipe` 压缩解压循环剪枝，修复 `#minecraft:planks` 等多变种标签配方在 4096 步预算下误报上限；同时严格保留 `FEWEST_BATCHES` / `LEAST_INITIAL_STOCK` 目标语义、`limits.maxStates()` 约束与 `remaining` 零数量键。
- **模组菜单背包槽兜底与整理背包中键适配**：容器背包槽识别兜底 `slot.container instanceof Inventory`，解决部分科技模组菜单（如 Ex Machinis）收鼠标报错 `[INVENTORY_FULL]`；补齐鼠标中键整理背包类模组兼容路径。

### 3. 耐久保护、生存自救、管线工具与空检拆机（`rc9–rc10`）
- **耐久结构化暴露与双阈值拦截**（`ToolDurabilityPolicy` / `ToolNoProgressGuard`）：
  - `status().inventory` 对带耐久物品直接透出 `damage`、`max_damage`、`remaining`、`durability_pct`；
  - 统一 `low_durability_tools` 预警口径覆盖低耐久硬拦截线（`<=15%` 或 `remaining <= 5`），默认阻止继续挖掘防打碎（显式允许除外）；
  - 完善 `[NO_PROGRESS_DURABILITY_LOSS]`：连续消耗耐久但无有效产出的空转场景（含压缩锤砸未压缩方块掉回自身循环）触发及时拦截。
- **`HEALTH_GUARD` 低血 `eat_food` 解锁与天色/幻翼计时**（`WorldTimeTracker` / `HealthRecovery` / `EatJob`）：
  - 低血守卫期间允许原子切槽进食并轻微避开准星下的可交互方块，避免与守卫互相打断；
  - `status()` 补齐 `day_time`、`is_night`、`can_sleep_now`、`ticks_since_rest`、`phantom_risk` 字段，并在 `rc10` 修复午夜区间取模导致误报 `is_night=false` / `can_sleep_now=false` 的问题。
- **新增 2 个原子/语义工具（工具面 `228 -> 230` 架构演进；Forge 1.20.1 同步后 `225 -> 227`）**：
  - `craft_grid`：封装清格、摆料、结果校验与取物回执的原子化 3×3 合成工具；`rc10` 修复摆料后菜单同步与期望快照判定，避免材料齐全时误报 `[CRAFT_CHANGED]`。
  - `configure_pipe`：语义化配置管道连接模式（`connect` / `extract` / `disconnect`），并在 `inspect_block` 中透出 `pipez.sides`；`rc10` 修复目标面贴邻容器/管道被遮挡时的 `PIPE_FACE_OCCLUDED`，自动改选未遮挡垂直面及其 `edge_<side>` 命中区并核验状态变化。
- **`craft_item` 满包预检与精准缺料诊断**：
  - 背包满格时在打开界面前先快返 `[BAG_FULL]`（优先于缺料搜索）；
  - `RecipePlanner.diagnoseDirectNeeds` 严格匹配目标产物 ID 并偏好原版/同命名空间标准配方，避免误匹配其它模组拆解/无关配方。
- **科技方块空检安全拆机与大堆叠容器兼容**：
  - 扩展 `DismantleCatalog` / `BreakPolicy` 空检拆机支持（包含 `mekanism:basic_universal_cable`、实心底座热力机、`exmachinis:flux_hammer` / `flux_sieve` 等），`rc10` 修复空检缓存与白名单识别放行问题；岩浆上方等危险底座仍拦截 `[ABOVE_HAZARD]`；
  - 适配 `sophisticatedstorage` 堆叠升级容器单格 `>64` 的 `QUICK_MOVE` 核验与空槽数回显。

### 4. 四平台全量同步
- 将 `rc5–rc10` 全部改动同步至 **`NeoForge 26.1.2`** 与 **`NeoForge 26.2`**（保持 Java 25、零 Baritone 与 `pack.mcmeta` / Mixin 兼容）；
- 将 `rc5–rc10` 完整回移同步至 **`Forge 1.20.1`**（新增 `NeoItemCompat` 兼容层，完成 Forge Capabilities、`ClipContext`、`WorldTimeTracker` 轮询、`GuiContext` 懒初始化与 `build.gradle` Mojmap 测试类路径适配，打包产物仍经 `reobfJar` 执行 SRG 重混淆并内嵌 Baritone `1.10.1`）。

---

## 二、离线自动化验证与发布附件（0 失败 / 0 错误 / 0 跳过）

以下均为 `2026-12-25` 针对最终 `0.9.3rc10` 源码重新运行的离线 JUnit 结果：

| 平台构建 | Build ID | JUnit 结果 | 打包审计要点 |
| :--- | :--- | :--- | :--- |
| **Forge 1.20.1 · Baritone 1.10.1** | `forge-1.20.1-0.9.3rc10-01` | `216` 套件 / **`1,201`** 项通过（`0/0/0`） | `1,177` class；SRG 重混淆标记已验；内嵌 Baritone `1.10.1` 与许可 |
| **NeoForge 1.21.1 · NeoNavigator v2** | `neoforge-1.21.1-0.9.3rc10-neonav-01` | `63` 套件 / **`369`** 项通过（`0/0/0`） | 零 Baritone / 零 GPL 捆绑；`neoforge` 范围 `[21.1.0,21.2)` |
| **NeoForge 26.1.2 · NeoNavigator v2** | `neoforge-26.1.2-0.9.3rc10-neonav-01` | `64` 套件 / **`373`** 项通过（`0/0/0`） | Java 25；零 Baritone / 零 GPL 捆绑 |
| **NeoForge 26.2 · NeoNavigator v2** | `neoforge-26.2-0.9.3rc10-neonav-01` | `64` 套件 / **`373`** 项通过（`0/0/0`） | Java 25；零 Baritone / 零 GPL 捆绑 |

| 文件名 | 大小（字节） | SHA-256 |
| :--- | ---: | :--- |
| `logistics-companion-0.9.3rc10.jar` | 18,164,039 | `0b06a4b7339c974aed3d11e1e1e255c78515ebd55199c3a9cb0b56793ce8fede` |
| `logistics-companion-0.9.3rc10-sources.jar` | 15,392,928 | `b13557767480fa6dcd9ab05e8f852f23cf45675247600387898665b843683546` |
| `logistics-companion-neoforge-1.21.1-neonav-0.9.3rc10.jar` | 14,611,720 | `f3ee26f9265a23ae533d8341cbc24fc9989297f9d046f8366af35d59ce368d80` |
| `logistics-companion-neoforge-1.21.1-neonav-0.9.3rc10-sources.jar` | 12,031,211 | `7aed9f6a14c4a465ddaf9630115a95829c9654737068b078f130b075fd192a3f` |
| `logistics-companion-neoforge-26.1.2-neonav-0.9.3rc10.jar` | 14,618,570 | `c82fabcef64b80686c8ecd4a474c158337967ba221bffd49194b336cc96cd722` |
| `logistics-companion-neoforge-26.1.2-neonav-0.9.3rc10-sources.jar` | 12,035,101 | `4404795b83e46551271248221adb62f908856a77e256549ba495f42902eda462` |
| `logistics-companion-neoforge-26.2-neonav-0.9.3rc10.jar` | 14,623,477 | `d3e088abfa6b75f5f23225b4d3dc933187b5dd9bd707fa7d4a5e96eb272a63a0` |
| `logistics-companion-neoforge-26.2-neonav-0.9.3rc10-sources.jar` | 12,034,804 | `e5a8026e5dbfd168d7ffb7f66f56c54d76f59a6e2e8df0d5018e9889c2416c55` |
| `SHA256SUMS.txt` | — | 见发布页校验文件 |

---

## 三、实机验证状态与待测范围

- **已完成实机测验（NeoForge 1.21.1 · 空岛与大型工业整合包）**：
  - `rc6–rc8`：虚空搭桥与半砖平台连续施工（256/256）、双箱/FastBench `QUICK_MOVE`、陶瓷坩埚桶核验、FastBench 摆料与清格、常用工业自动化链条；
  - `rc9`：`status()` 基础天色/幻翼/耐久字段、`eat_food` 面向容器进食、`[TOOL_LOW_DURABILITY_STOP]` 拦截、满格有材料时 `craft_item` 快返 `[BAG_FULL]`、`inspect_block` 透出 `pipez.sides`、线缆与实心底座热力机空检拆机（岩浆上方 `[ABOVE_HAZARD]` 拦截）、以及精妙堆叠箱 `>64` 精确拉取。
- **待实机验证**：
  - **NeoForge 1.21.1 `rc10` 7 项热修**：午夜 `is_night` / `can_sleep_now`、`configure_pipe` 遮挡面自动切换 `edge_<side>`、`craft_grid` 同步、`exmachinis:flux_hammer` 空检拆除、`craft_item` 满格缺料快返与直达诊断、`NO_PROGRESS_DURABILITY_LOSS` 压缩锤循环拦截、`low_durability_tools` 口径对齐，以及低血浆果丛 `eat_food` 与真满箱 `CONTAINER_FULL`；
  - **Forge 1.20.1 / NeoForge 26.1.2 / NeoForge 26.2**：本轮均已完成离线编译、JUnit 与 JAR 审计，客户端实机启动与游戏内回归尚待测试存档验证。

---

## 四、协作分工

- **项目维护者**：提出 `rc5–rc10` 实机问题优先级与 1.0 规划方向（含后续 Forge 1.20.1 统一迁移 `NeoNavigator`），把关测试与发版节奏。
- **GPT-6.3 Astra & Codex**：主导 `rc6–rc7` 潜行振荡物理会诊、双轮方案签核与架构复核。
- **Gemini（Neon / Hydrogen / Helium）**：完成空岛与大型工业整合包实机问题复盘与回归报告、`rc5–rc10` 全部热修与功能施工、四平台代码同步、离线测试审计与 GitHub 发布集成。
