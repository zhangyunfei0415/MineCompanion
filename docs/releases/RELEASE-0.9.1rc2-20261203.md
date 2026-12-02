# MineCompanion 0.9.1rc2 (NeoForge 1.21.1 · ATM10 8.6 双引擎预览版)

本版本为面向 **Minecraft Java 1.21.1 · NeoForge 21.1.266 · Java 21 · All the Mods 10 (ATM10 8.6)** 的 **GitHub Pre-release 预览版**（纯客户端模组，服务端无需安装）。本版修复了 `Codex` 独立审阅指出的全部 **17 项问题（1 P0 / 10 P1 / 6 P2）** 并升级了 **3D 创造/模组飞行（`CREATIVE_FLIGHT` / `mayFly`）**，仍不覆盖 1.20.1 Forge 正式版 [`v0.9.0`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0)。

## 双寻路引擎变体（每次只装一个 JAR）

1. **`neonav` 版（推荐优先体验，无 Baritone 依赖）**
   - 文件：`MineCompanion-0.9.1rc2-neoforge-1.21.1-neonav.zip` / `logistics-companion-neoforge-1.21.1-neonav-0.9.1rc2.jar`
   - 内置净室自研 **`NeoNavigator`**（体素快照 + 异步 A* + 电机状态机），支持 1.21.1 `STEP_HEIGHT`、木门/铁门开关、默认不破坏方块安全锁，以及完整 3D 创造/模组飞行起降与精确悬停。
2. **`baritone` 版（内嵌 Baritone 1.11.3 NeoForge）**
   - 文件：`MineCompanion-0.9.1rc2-neoforge-1.21.1-baritone.zip` / `logistics-companion-neoforge-1.21.1-baritone-0.9.1rc2.jar`
   - 通过 NeoForge Jar-in-Jar 内嵌 `baritone-api-neoforge-1.11.3.jar`（LGPL-3.0-or-later），同时共用 `NeoNavigator` 3D 飞行路由。压缩包随附 Baritone 许可与 `v1.11.3` 上游源码归档。

## RC2 核心修复与改进（对照 RC1 审阅）

1. **`[A1 P0 / A2 / A3]` 生产端 Harness 契约与跨驱动工单续接**
   - `McpBridge` / `HarnessController` / `HarnessWakeupPolicy` 原子写入并校验 `platform="neoforge-1.21.1"`、`contract_version=2`、`server_instance`（UUID）与 `sophisticated_mixin_applied`；`harness-neoforge.py` 修复顶层 MCP 工具与 `action` 封包路由及 `open_nearby_storage` / `chest_receipt` / `close_storage` 权限暴露。
   - 切驱动与 Harness 断开时工单进入非终态 **`HANDOFF`**，API 通过统一 `claimWork(...)` 与权限校验无缝续单（`F9` 急停仍保留全停）。
   - `PlayerMentionInbox` / `MentionPolicy` 细分玩家签名可信等级：`SIGNED_PLAYER_CHAT` / `SESSION_PLAYER_CHAT` / `UNVERIFIED_SYSTEM_CHAT`。
2. **`[B1–B3]` 焦点安全释放与键鼠单所有权**
   - 窗口失焦（未开后台输入）与退服时同步清除导航、跟随、`InputControl` 租约、`VirtualInput` 与 `AgentPointer`；观看模式永不吞掉 `GLFW_RELEASE` 抬起事件；键鼠指针严格按 `InputControl -> AgentPointer -> 原版` 单所有权仲裁。
3. **`[C1–C4]` 1.21.1 `DataComponents` 严格指纹与双端容器回执**
   - 去重原版容器重复回执路径，统一收口到带当前连接/菜单/`stateId` 校验的数据包应用后发射；`NeoItemCompat` / `WorldSense` / `StackSyncMatcher` 改用严格组件编码（缺失注册表 fail-closed 返回 `unverifiable:...`，仅剥离显式易变标签）。
   - `SophisticatedContainerMixin` + `CompatMixinPlugin` 校验包应用后玩家/容器/槽位一致再确认回执；`BrewJob` 记录实际产出增量。
4. **`[D1–D5]` `NeoNavigator` 生命周期、防卡死与 3D 创造/模组飞行全面升级**
   - 单例复用与无副作用 `currentStatus()`，`close()` 不覆盖 `cancelled` / `arrived` 终态；重规划立即停步、绑定 `(sessionSeq, planSeq)` 原子提交、每步前核验实时已加载区块与落脚安全；支持铁门邻接压力板/开关通行；`available_mining_modes` 在 `neonav` 下安全收拢为 `["surface", "vein"]`。
   - **3D 创造与模组飞行（ATM10 `CREATIVE_FLIGHT` / `mayFly`）**：统一 `ChunkNavSnapshotBuilder.hasFlightCapability(Player)`（同步覆盖 `Navigator`、`NeoNavController`、`FollowControl`、`NeoFollowController`、`ClientDebug`）；悬空起步直接走 3D 飞行不再报 `[INVALID_START_STANCE]`；新增原地 `FLY_LAND` 与 `GroundedExactBlock`、独立垂直容差 `radiusY`（`1, 0`）、末段减速与 `0.08` 格垂直悬停死区、以及 `Navigator.tick()` `flightNav` 到达直返收口。
5. **`[E1–E2]` 1.21.1 `/give` 组件核算与 JEI 缺料提示**
   - 支持 `/give` `[...]` 1.21.1 组件解析与实物指纹核对，明确拒绝 `{...}` 旧语法；补全 JEI `IRecipeTransferError.getTooltip(ITooltipBuilder)` 缺料提取。

## 自动化测试与实机验证基线

- **`neonav` 变体**：`:test` **21 套件 / 103 项测试通过**；`:sharedCoreTest` **146 套件 / 778 项测试通过**；`python -X utf8 test-harness-neoforge.py` **6/6 通过**（0 失败 / 0 错误 / 0 跳过）。
- **`baritone` 变体**：`:test` **21 套件 / 103 项测试通过**；`:sharedCoreTest` **146 套件 / 778 项测试通过**；`python -X utf8 test-harness-neoforge.py` **6/6 通过**（0 失败 / 0 错误 / 0 跳过）。
- **本机 ATM10 8.6 与 `1.21.11` 实机已验证**：
  - `contract_version=2` 真机 Harness 建链、`mentions` / `work_journal` / `chest_receipt`、原版箱与 **Sophisticated Storage** 数据包后核验、1.21.1 组件指纹、JEI `ITooltipBuilder` 缺料提取、创造放置与瞬破；
  - `neonav` 全套 3D 创造飞行与飞行跟随实机闭环（地面起飞悬停垂直偏差 `0.02` 格、空中 3D 精确飞行垂直偏差 `0.05` 格、空中直降落地垂直偏差 `0.00` 格并自动退出飞行）。
- **待正式服后验收项（摘 `rc` 标签前最后一步）**：真实多人 ATM10 线上服的签名 `@` 与跨驱动部分交付接续、以及生存模式飞行道具长距离实飞。
