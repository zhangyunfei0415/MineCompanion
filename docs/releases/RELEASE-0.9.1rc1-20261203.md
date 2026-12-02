# MineCompanion 0.9.1rc1 (NeoForge 1.21.1 · ATM10 8.6 双引擎预览版)

本版本为面向 **Minecraft Java 1.21.1 · NeoForge 21.1.266 · Java 21 · All the Mods 10 (ATM10 8.6)** 的 **GitHub Pre-release 预览版**（纯客户端模组，服务端无需安装）。本版不会覆盖 Minecraft 1.20.1 Forge 正式版 [`v0.9.0`](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0)。

- 公开分支：[`neoforge-1.21.1`](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-1.21.1)
- 发布页：https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.1rc1

## 双寻路引擎变体（每次只装一个 JAR）

1. **`neonav` 版（推荐优先体验，无 Baritone 依赖）**
   - 安装包：`MineCompanion-0.9.1rc1-neoforge-1.21.1-neonav.zip` / `logistics-companion-neoforge-1.21.1-neonav-0.9.1rc1.jar`（`13,633,792 B`）
   - 内置净室自研 `NeoNavigator`（`neo/nav/core` 16 个纯 Java 21 核心类 + `neo/nav/client` 区块快照与控制器），不内嵌 Baritone Jar-in-Jar，原生支持可配 `STEP_HEIGHT`、门与梯子通过、以及创造/生存 `/fly`/模组飞行 3D 导航。
2. **`baritone` 版（内嵌 Baritone 1.11.3 NeoForge）**
   - 安装包：`MineCompanion-0.9.1rc1-neoforge-1.21.1-baritone.zip` / `logistics-companion-neoforge-1.21.1-baritone-0.9.1rc1.jar`（`18,409,708 B`）
   - 通过 NeoForge Jar-in-Jar 内嵌官方 `baritone-api-neoforge-1.11.3.jar`（LGPL-3.0-or-later），安装包随附许可证与 `v1.11.3` 上游源码归档。

## 核心迁移与新增内容（对比 `0.9.0` Forge）

1. **全量 `0.9.0` 核心能力迁移至 NeoForge 1.21.1 / Java 21 / `DataComponents`**：440 个主源码类完成零 Forge API / 零 SRG 迁移，保留多配置档、跨驱动账本、7 意图 `@` 裁决与免 `@` 续话、3D 飞行跟随、三维整地、蓝图建造与回滚、F8 工作台、5 套角色立绘与 11 项内置技能库模板。
2. **可插拔导航底座与 `NeoNavigator`**：统一 `NavigationEngine` 接口，支持 `-PnavEngine=neonav|baritone` 双变体编译，默认 `allowBreak = false`、`allowPlace = false`。
3. **ATM10 8.6 模组生态首批适配**：JEI `19.70.0.469`、SophisticatedCore `1.5.35.2473`（`CustomPacketPayload` + `@Pseudo SophisticatedContainerMixin`）、Applied Energistics 2 `19.2.19`、FTB Quests `2101.1.38`、Refined Storage `2.0.9`。

## 构建与自动化验证

由 `Gemini 4 Neon` 构建并由 `Codex` 独立复现两套变体（均为 0 失败、0 错误、0 跳过）：

- **`neonav` 变体**：`:test` **18 套件 / 88 项测试**；`:sharedCoreTest` **146 套件 / 778 项测试**；`python -X utf8 test-harness-neoforge.py` **4/4 通过**。
- **`baritone` 变体**：`:test` **18 套件 / 88 项测试**；`:sharedCoreTest` **146 套件 / 778 项测试**；`python -X utf8 test-harness-neoforge.py` **4/4 通过**。

## 重要公测提示与 RC1 已知问题

经 `Codex + 3× GPT-6.2-Sol` 联合审阅与复现验证，本版本当前定位为：**可在本地 ATM10 8.6 独立隔离存档中进行有人看护的实机试玩**；**暂不建议直接上正式多人目标服或交由外部 Agent 无人值守运行**。计划在 `0.9.1rc2` 修复的主要已知问题：

1. `[P0]` 生产端写入的 `harness-connection.json` 尚缺 `harness-neoforge.py` 强制校验的 `platform` 等字段。
2. `[P1]` 原版容器回执双路径重复确认、Sophisticated 上游拒绝误确认、切换驱动后 `STOPPED` 工单未自动续领。
3. `[P1]` `NeoNav` 控制器清理边界与空中落地判据待统一、观看模式偶发物理鼠标抬起释放问题；首次实机建议在平地验证停步、F9 急停与退服重进，暂避高空、虚空与贵重设备区。
4. `[P1]` `/give` 1.21.1 组件权限与变体指纹核对将在 RC2 补强。

## 附件校验（与 `SHA256SUMS.txt` 一致）

| 文件 | 字节 | SHA-256 |
|---|---:|---|
| `MineCompanion-0.9.1rc1-neoforge-1.21.1-neonav.zip` | 13,529,173 | `E04CED4E363F9DA19FA413A5FD59AA110C5AA123816EEC85140671F2E81E7098` |
| `MineCompanion-0.9.1rc1-neoforge-1.21.1-baritone.zip` | 18,972,839 | `ED0722019227FE532CC7645989FAE48F5BA76B6B68517769BA609BFECF2BFA8E` |
| `logistics-companion-neoforge-1.21.1-neonav-0.9.1rc1.jar` | 13,633,792 | `B1798B11DD6F49A3FB848ECAEF01E2716BB8425A5CFADF4E6790C7A790380E72` |
| `logistics-companion-neoforge-1.21.1-baritone-0.9.1rc1.jar` | 18,409,708 | `E78E5CEA039B39635E73CD24DE97760D30F4230CCEDD6E8732E96D9129C438F4` |
| `logistics-companion-neoforge-1.21.1-neonav-0.9.1rc1-sources.jar` | 11,655,587 | `84812382AFD62B8EFEC7DA2D85DEA7F84BD03BF157D024D67C01C557228F7284` |
| `logistics-companion-neoforge-1.21.1-baritone-0.9.1rc1-sources.jar` | 11,655,587 | `CFA4105AE58FC64B5272EB2987F3BDCDD9BFF0EB69B175DBA15A10401B07C990` |
| `SHA256SUMS.txt` | 742 | `4160FBD8A2E5AEE61B53C543FC7A42D6B164910C14AA93B14883015ED658C15E` |
