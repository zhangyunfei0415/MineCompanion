# MineCompanion 0.9.3rc5（NeoForge 1.21.1 · NeoNavigator v2）

> 发布日期：2026-12-22 · GitHub Pre-release：[`v0.9.3rc5-neoforge-1.21.1-neonav`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.3rc5-neoforge-1.21.1-neonav)（公开 `Latest` 仍维持 [`v0.9.2`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.2)）  
> 源码分支：[`neoforge-1.21.1`](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-1.21.1)（附注标签 `v0.9.3rc5-neoforge-1.21.1-neonav`）  
> 运行环境：Minecraft **1.21.1** · NeoForge **`[21.1.0,21.2)`**（兼容 `21.1.249` 等较早 `21.1.x` 整合包） · Java 21 · **NeoNavigator v2**（零 Baritone）

本版集中修复空岛与大型工业整合包实测暴露的 11 项高优先级问题（P0×5、P1×5、P2×1 组 4 项），全部复用既有 228 个工具面，未新增顶层工具且保持 DeepSeek 工具菜单前缀缓存预算不变。`Forge 1.20.1`、`NeoForge 26.1.2` 与 `NeoForge 26.2` 线暂未同步本轮改动。

---

## 一、核心改动清单（P0 / P1 / P2 全量完成）

### P0（5 项）
1. **连锁破坏 `~`（`key.ftbultimine`）误判 `KEY_CONFLICT` 修复**（`PlayerControls` / `WhitelistPolicy` / `Store` / `Agent` / `MiningJob` / `AutoActionJob`）：
   - 在世界内（`screen == null`）检查按键冲突时自动忽略仅 GUI 生效的整理/任务书类绑定（如 `key.invtweaks_sort_inventory.desc`、`key.ftbquests.gui.*` 等）；保留原有上下文冲突检测回归兼容性。
   - 新增 `policy_whitelist` 分类 `ignore_key_conflict`（拒绝 `*` 与受保护原版按键）。
   - 为 `break_block` / `attack_block` 与 `auto_action(MINE_HOLD)` 补齐可选 `hold_key` 参数。
2. **新增 `SNEAK_PULSE` 蹲起催熟模式**（`GeneratorPolicy` / `AutoActionJob` / `Agent`）：
   - 在 `auto_action` 中支持按周期交替潜行/站起，配合 `stop_on_change=true` 检测方块变更为原木或作物 `age` 成熟自动停手。
   - 若玩家站在目标树苗正中心格，自动先挪至安全相邻格再开始催熟，防止长树窒息。
3. **`auto_action` 连筛 / 砸矿闭环增强**（`AutoActionJob`）：
   - `USE_CLICK` 与 `USE_HOLD` 均开启自动进食（可配 `eat_threshold`）；
   - `USE_CLICK` 耗尽主背包原料后进入收尾清空阶段（检测方块实体 `progress` / `contents` 并自动切空手补点至清空），并支持可选 `sweep_drops=true` 结束后自动回收附近掉落物；
   - `MINE_HOLD` 新增显式 `tool` 参数锁定工具类型（如石锤/压缩锤），避免被更快的普通镐子覆盖。
4. **放宽自动进食食物白名单**（`ControlPolicy` / `EatJob` / `AutoActionJob` / `DutyScheduler` / `HealthRecovery` / `MiningExpedition`）：
   - 自动进食改为接受所有具备正向 `FoodProperties` 且无负面 `MobEffect` 的安全 Mod 食物，同时保留危险原版食物黑名单（腐肉、毒马铃薯、河豚、蜘蛛眼、生鸡肉、紫颂果、谜之炖菜等）。
5. **非原版桶（瓷桶 / `IFluidHandlerItem`）与客户端 `BlockEntity` NBT 变化核验**（`MachineObservation` / `ItemOnBlockOperation`）：
   - `MachineObservation` 优先保留 `progress`、`mesh`、`contents`、`tank`、`fluid`、`amount`、`energy` 等关键字段并过滤 `tick`/`time`/`anim`/`last`/`cooldown`/`render`/`age` 等瞬态键，消除筛子/木桶/坩埚无谓的 38-tick 空等；
   - `ItemOnBlockOperation` 支持所有 `BucketItem` 子类与 `IFluidHandlerItem` 容器，按手部物品/流体变化与目标方块实体/流体变化联合核验。

### P1（5 项）
6. **`build_platform` / `build_bridge` 支持半砖（`SlabBlock`）**（`PlatformJob` / `Agent`）：新增 `half=bottom/top`（默认 `bottom`），适配 `0.5` 格站立高度、侧边放置命中、放置前朝向核验与服务器状态确认。
7. **`DismantleCatalog` 安全节点扩展与母岩永久保护**（`DismantleCatalog` / `BreakPolicy` / `MiningJob`）：
   - 内置放行 `exdeorum:infested_leaves`、`pipez:*_pipe`、`ae2:growth_accelerator`、`growthacceleratortiers:*`、`fluxnetworks:flux_plug`/`flux_point`、`laserio:laser_node`；
   - 允许批量 `mine_batch` 放行已登记为安全的 `#minecraft:leaves` 方块实体；
   - 将 `geore:budding_*` 与 `minecraft:budding_amethyst` 加入 `HARD_REFUSED` 永久防误拆列表（自定义 JSON 不可覆盖）。
8. **`inspect_gui` 通用 `data_slots[]` / `fluids[]` / `energy` 只读摘要**（`GuiContext`）：读取 `ContainerData` 槽位，并通过 NeoForge 能力与软反射/SNBT 摘要读取常见流体槽（`mB`）与能量（`FE`），无外部 Mod 硬依赖。
9. **AE2 动态入库防锁死与历史待核实安全解锁**（`TransferAttribution` / `MaterialTransferOperation` / `AeTransferJob`）：
   - 在并发入库下，`ae_fetch` 只要服务端背包精确核验新增 `step` 件且无串物/多扣，不再无限挂死或提前中断后续批量提取；
   - 历史遗留 `ae_fetch` 记录支持只读核验解锁（保有目标增量记为 `settled_dynamic_unattributed`，双侧无变化记为 `auto_reconciled`，歧义仍保持硬锁待人工 F8 处理；`ae_deposit` 仍严守原核验）。
10. **管道边缘子面与抽屉象限左键稳定性**（`FaceHitMath` / `ItemOnBlockOperation` / `TargetedInteractionJob`）：新增 `edge_north/south/east/west/up/down` 子面坐标并按面校验平行边；`left + sneak` 保持潜行 2 tick 以确保服务端识别 Shift+左键整组取物。

### P2（1 组 4 项）
11. **四项体验与稳定性修补**：
    - `JeiTransferJob` 在 `craft_output_ready` 时返回 `business_success: true` 与 `status: "verified"`（修复成功仍报 `state: "blocked"`）；
    - `RecipePlanner` 改用 O(1) `IndexedRecipe.index`、增加 2 秒超时保护、单配方原版直达快路径以及压缩/解压环形配方家族剪枝；
    - `QuestBookBridge` / `Agent` 支持未开书且 `mc.screen == null` 时自动尝试打开 FTB 任务书界面再执行查询/打开；
    - `SkillCatalog.boundedFloor` + `Actions.target` 接受浮点坐标并向下取整；`NeoNavController.sanitizeGroundFlightInput` 在地面路径下抑制双击跳跃误触起飞与飞行态持续攀升。

---

## 二、离线自动化验证与发布附件（0 失败 / 0 错误 / 0 跳过）

- **Gradle `:test --rerun`（`NeoForge 1.21.1 · neonav`）**：**`57` 套件 / `328/328` 通过**（含新增 `Rc5Atm10TtsFixesTest` 13/13、`ModsTomlRangeTest`、`DeepSeekCacheTest`、`ToolSchemasTest`、`NextUpdateTest`、`NeoNavV2UpgradeTest` 等全部套件）；
- **Python**：`test-harness-neoforge.py` **`9/9` 通过**；
- **JAR 审计**：ZIP CRC 正常；`version=0.9.3rc5`、`build=neoforge-1.21.1-0.9.3rc5-neonav-01`、`navEngine=neonav`；`neoforge` 范围 `[21.1.0,21.2)`；零 `baritone/` 包、零嵌入 Baritone JAR、零 `META-INF/jarjar/`、零 GPL 许可文件、桩类零 `baritone/api` 字节码引用。

| 文件名 | 大小（字节） | SHA-256 |
| :--- | ---: | :--- |
| `logistics-companion-neoforge-1.21.1-neonav-0.9.3rc5.jar` | 14,437,221 | `ceb2a1f50f817b898348dab1d717bf840934b74f6d0b9168dc8d04894066f8eb` |
| `logistics-companion-neoforge-1.21.1-neonav-0.9.3rc5-sources.jar` | 11,965,525 | `7e4d61d5a39280b934677d9c9f8c61d8eb384a74b98b91cd888baa152d25a3e3` |
| `SHA256SUMS.txt` | — | 见发布页校验文件 |

---

## 三、待实机验收范围

以上验证均基于离线编译、单元测试与确定性仿真完成，以下内容待真实客户端整合包环境实测：
- 连锁破坏 `~`（`key.ftbultimine`）、`SNEAK_PULSE` 蹲起催熟、筛网自动进食与清空筛底；
- 瓷桶与木桶/坩埚/铸造炉储罐交互、`inspect_gui` 流体/能量读数；
- 半砖平台/桥铺设、`Pipez` 边缘扳手操作与 `Functional Storage` 2×2 抽屉 Shift+左键；
- 动态入库 AE2 网络下连续 `ae_fetch`、任务书自动打开以及穿戴飞行装备的地面寻路。
