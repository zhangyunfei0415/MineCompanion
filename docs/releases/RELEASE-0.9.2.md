# MineCompanion 0.9.2（Forge 1.20.1 / NeoForge 1.21.1 双平台三构建）

> 发布日期：2026-12-12 · GitHub Pre-release：[`v0.9.2`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.2)（仍保留 [`v0.9.0`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0) 为 `Latest` 正式版）

Forge 1.20.1（Java 17 · Baritone）与 NeoForge 1.21.1（Java 21 · Baritone / NeoNavigator 双后端）统一发布为 `0.9.2`。本版收口并整合了 `0.9.2rc1` 全模型减负、`0.9.2rc2` 虚空钓鱼竿适配、`0.9.2-deepseek` 全量自我优化及双审修复、**GPT-6.3 Astra** 独立深度架构审阅与 **Codex** 双平台终局加固与回移。请按游戏版本与导航后端选择，每个客户端实例只安装一个运行包 JAR（跳过 `*-sources.jar`）。

## 一、核心演进脉络与本版改进

### 1. 工具轮配对边界、协议稳健性与跨会话安全加固（`0.9.2-deepseek` + GPT-6.3 Astra & Codex 终审）
- **连续工具组边界与历史配对修复（`ToolCallPairing` / `ReasoningVault` / `ModelContext`）**：
  - 修复 `[C2_BATCH_REFUSED]` 批拒漏回兄弟 `tool_call_id` 触发 HTTP 400 断链及 `onSettled=false` 静默丢回执的问题；`onSettled=false` 时保留回执并阻断同批剩余写入。
  - 统一 `ReasoningVault`、`ToolCallPairing` 与 `ModelContext` 的连续工具组边界（防止中间夹杂 `user`/`system` 消息时将远处回执误算闭合）；线前校验损坏/重复/非字符串历史 ID 并按原声明顺序补写诚实 `UNKNOWN_STATE`（绝不断言“未执行/无副作用”）；保证校验原始声明与回放完整性先于修补与裁剪。
- **跨档切换隔离、受袭中断保真与部分交付对账（`Agent` / `Store` / `ProviderWire` / `ToolDispatchPipeline`）**：
  - 主模型切换/保存/删除配置档时关闭旧请求与在途批次，校验 `epoch`、逻辑会话与提供商绑定，并为原生重放字段绑定端点与模型，防止延迟旧响应跨档位入队。
  - 受袭中断（`SoundReflex` / `Agent`）区分未派发、已派发与已核实动作，保留已发出动作状态不被覆写为“未执行”；部分交付只认可同世界、同任务、同目标最近一笔可信回执，按真实余量续接。
- **统一输出截断与传输重试预算（`ApiWire` / `ProviderStream` / `ModelRequest`）**：
  - `ApiWire.parseChat`（含 SSE 终态汇总）优先于工具参数 JSON 解析校验 `finish_reason=length`，使半截 JSON 准确归类为 `[OUTPUT_LIMIT]`；输出截断恢复与 429、可重试 5xx 及去图回退共享 3 次逻辑请求预算，在有效输出上限可增大时重试一次。

### 2. 全模型减负与 DeepSeek KV-Cache / 感知压缩优化（`0.9.2rc1` + `0.9.2-deepseek`）
- **全模型系统规则瘦身与场景路由器（`0.9.2rc1`）**：
  - `StablePromptLayout` 将原约 11.8KB 规则精简至 `<3.5KB` 核心不变量，按工具组动态挂载 `profileNotes` 并缓存 `ModList`；向全部模型开放 `stageTools`、`ObservationCompactor`、`ToolResultSummary` 与 `ModelContext.prepareFinalWire` 预算控制。
  - `ToolMenu.resolveProfile` 按当前打开界面（AE2 / FTB 任务书 / 容器）自动切组并对 `production`/`logistics`/`farming`/`gui` 保持容器粘性；`CapabilityCatalog` 支持中英文别名与 `mod_id` 检索；`GuiProfileActions` 修复旁路进度跳动假成功；`AeWorkflowBridge` 本地等算完并返回紧凑 `plan_summary`；`WatchMode.reconcilePhysicalKeys()` 连续 2 tick 物理未按下自动释放中文 IME 粘滞按键。
- **菜单单调并集与契约收敛（`0.9.2-deepseek` + `0.9.2` 收口）**：
  - `ModelContext.StageToolSnapshot` 在同会话与同契约内按尾部追加合并菜单（上限 36K）以保护前缀 KV-Cache，同时支持 `explicit_shrink` 显式收缩，并在换会话、换模型档位或契约变化时重新冻结菜单；破坏性替换时将切换提示注入模型可见 `runtimeNote`。
  - `ToolSchemas.deepSeekContractView` 对齐 `query_world`/`use_hand`/`fish` 等高频工具真实执行器参数空间；`ProviderCapabilities` 恢复官方 `deepseek-flash` 视觉支持（`deepseek-v4-pro` 等维持纯文本）；`IntentRouter` 解除“采矿委托”抢词并新增 `fish`/`blueprint`/`ae_craft`/`quest`；`LoopGuard` 修正未变化观察文案。
  - `ToolResultSummary.compact` / `structuredDetail` 过滤 `minecraft:air` 空槽，按实际生产 JSON 形状投影机台功能槽、JEI 配方 `token`、蓝图缺料 `materials`、世界对象 `objects` 与 `loaded_now=false` 告警，并按转义后实际序列化长度严控预算且优先保留 `receipt_ref`。

### 3. 空岛整合包虚空钓鱼竿适配（`0.9.2rc2`）
- 新增 `VoidFishingCompat`，放宽 `fish` 与 `use_hand` 对虚空钓鱼竿（`ftbskies2aerocompanion:void_fishing_rod` 及各高阶变体）的判定限制，允许无水面向虚空边缘抛竿并放行不立即扣耐久/数量的抛竿动作，打通空岛包自动钓鱼、满包停手与存箱流程。

## 二、贡献署名

- **项目维护者**：主导 `0.9.1 → 0.9.2` 路线决策、ATM10 / 空岛整合包实玩反馈与发布把关。
- **Claude Opus**：参与 `0.9.2` 架构演进方向与声明式 Adapter 规范设计。
- **GPT-6.2 Astra**：完成 `0.9.2rc1` 两轮膨胀与减负审计，以及 `0.9.2-deepseek` 三路子评审。
- **Gemini（Neon / Hydrogen）**：实施 `0.9.1rc1`–`rc3`、`0.9.2rc1` 全模型减负与 `0.9.2rc2` 虚空钓鱼竿适配（Hydrogen 提出适配方案），联合 GPT-6.2 Astra 完成 `0.9.2-deepseek` 源码双审并补齐本轮完整版本记录。
- **DeepSeek（`deepseek-v4.1-flash`）**：完成 `0.9.2-deepseek` 六大主线自我全量优化、5 套 NeoForge 专项回归测试及双审 7 项复审修复。
- **GPT-6.3 Astra**：对 `0.9.2-deepseek` 执行独立深度架构与发布审阅（检出 1 个 P0 与 7 个 P1 缺陷），并主导新版公开 README 结构改写。
- **Codex**：完成 `0.9.1rc2`/`rc3` 审阅加固、`0.9.0-forge-backport` 回移、以及 `0.9.2` 全部 P0/P1 修复、Forge 1.20.1 同步回移、双平台三构建验证与 GitHub 发布集成。完整历史见 [VERSION-HISTORY.md](../../VERSION-HISTORY.md)。

## 三、自动化验证与发布产物校验

### 自动化测试（`0` 失败 / `0` 错误 / `0` 跳过）
- **Forge 1.20.1（`baritone`）**：JUnit 5 `186` 套件 / `1,018` 项通过；Python 唤醒回归 `5/5` 通过。
- **NeoForge 1.21.1（`baritone` & `neonav` 各自）**：`:test` `30` 套件 / `201` 项通过；`:sharedCoreTest` `146` 套件 / `778` 项通过；NeoForge Harness Python `7/7` 通过。
- 三个运行包与源码包已解包核对版本标识与导航依赖。

### GitHub Releases 附件清单（7 项）

| 文件名 | 大小（字节） | SHA-256 |
| :--- | ---: | :--- |
| `logistics-companion-0.9.2.jar` | 17,297,811 | `106A1A35E781CBCA599F0489D1ED83A734E8EE5A6753C96DEA50D0421B6AA414` |
| `logistics-companion-0.9.2-sources.jar` | 15,069,261 | `59535F0EA6E4641CFDCBAF645829F8FFD3D225D3EBD3579DEEACC3F486EC8B60` |
| `logistics-companion-neoforge-1.21.1-baritone-0.9.2.jar` | 18,530,660 | `A0E9C1C203B3E7A325370A84064E6A72A5FE314FAA6E7EF188568399C6216146` |
| `logistics-companion-neoforge-1.21.1-baritone-0.9.2-sources.jar` | 11,706,881 | `1D9564025ED9A36FA20836D9B473ED429F51F5AA6E6B75D7E610EACD23BD5961` |
| `logistics-companion-neoforge-1.21.1-neonav-0.9.2.jar` | 13,754,743 | `A0544D3DB1DE13D359515EA366F92000EB5D1C93961EA05D363D0CFD24760F3B` |
| `logistics-companion-neoforge-1.21.1-neonav-0.9.2-sources.jar` | 11,706,881 | `5EDCF89FB9C05CF2C145BC3F377FF40B8D7EE3FD3FF51DA6C0AA921B1C9111D4` |
| `SHA256SUMS.txt` | 696 | `FBB8148A891B14E33DD4D60A7B38113F15D49FD13FF5CCC2714E2D5582643D8E` |

## 四、待实机验收范围

本版仍定位为 GitHub Pre-release 预发布：ATM10 8.6 实机全链路写入、真实多人服协同交接、以及长程无人值守运行仍待在独立测试存档与目标整合包中进一步验收。
