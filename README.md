# MineCompanion · 让 AI 成为你的 Minecraft 搭档

MineCompanion 是 Minecraft Java 纯客户端模组。用自然语言安排任务，AI 会控制安装模组的游戏账号观察现场、整理物资、探索和生产。你可以暂停或接回控制。

MineCompanion is an AI companion for Minecraft that connects language models and external agents to in-game observation, planning, and actions.

[下载 Releases](https://github.com/zhangyunfei0415/MineCompanion/releases) · [反馈问题](https://github.com/zhangyunfei0415/MineCompanion/issues) · [参与贡献](https://github.com/zhangyunfei0415/MineCompanion/pulls)

## 它能帮你做什么

- **观察世界** — 查询周围环境、背包、容器和当前界面。
- **探索与移动** — 前往目标位置、跟随玩家，配合导航组件完成移动。
- **物资与生产** — 查找配方、规划材料、搬运物品和处理合成任务。
- **模组协作** — 在适用环境中与 JEI、AE2、FTB Quests 等模组交互。
- **任务管理** — 跟踪执行结果、核对完成数量，支持人工暂停与接管。

具体功能取决于加载器、已安装模组、模型能力和当前游戏状态。

## 版本兼容

| Minecraft | 加载器 | 当前最新预览版 | 稳定/历史版本 | 源码分支 | 导航 |
|---|---|---|---|---|---|
| 1.20.1 | Forge 47.4.x · Java 17 | [0.9.3rc4 (Pre-release)](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.3rc4) | [0.9.2](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.2) / [0.9.0](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0) | [main](https://github.com/zhangyunfei0415/MineCompanion/tree/main) | Baritone |
| 1.21.1 | NeoForge 21.1.266 · Java 21 | [0.9.3rc4 (Pre-release)](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.3rc4) | [0.9.2](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.2) | [neoforge-1.21.1](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-1.21.1) | Baritone / NeoNavigator v2 |
| 26.1.2 | NeoForge 26.1.2.130+ · Java 25（ATM11 预备） | [0.9.3rc4 (Pre-release)](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.3rc4) | — | [neoforge-26.1.2](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-26.1.2) | NeoNavigator v2（零 Baritone） |
| 26.2 | NeoForge 26.2.0.95+ · Java 25 | [0.9.3rc4 (Pre-release)](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.3rc4) | — | [neoforge-26.2](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-26.2) | NeoNavigator v2（零 Baritone） |

[0.9.3rc4 Pre-release 下载](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.3rc4)提供 Forge 1.20.1 / NeoForge 1.21.1（Baritone 与 NeoNavigator v2）、NeoForge 26.1.2（ATM11 预备 · NeoNavigator v2）及 NeoForge 26.2（NeoNavigator v2）运行包（正式版 `Latest` 仍保留 [v0.9.2](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.2)）。请按游戏版本、加载器与导航引擎选择，每个实例只装一个运行包。

## 快速安装

1. 安装与游戏版本匹配的 Forge 或 NeoForge。
2. 从 [Releases](https://github.com/zhangyunfei0415/MineCompanion/releases) 下载对应运行包，跳过 `sources.jar`。
3. 将运行包放入游戏实例的 `mods` 目录，按发布说明补齐依赖。
4. 进入世界后按默认 **F8** 打开 MineCompanion 工作台，选择接入方式。
5. 首次使用建议新建测试存档，先尝试查询背包或观察附近环境。

## 两种接入方式

### API｜在游戏内连接模型

从工作台的模型配置入口添加模型档位，填写服务端点、模型名称和 API Key，选择匹配的协议并应用配置。

适合直接在游戏内对话、规划任务和调用工具。模型服务可能产生费用，请妥善保管密钥。

### Harness｜连接外部 Agent

从 Harness 控制入口接入外部 Agent，按对应版本的连接配置建立会话，确认控制权后再执行任务。

Forge 使用仓库根目录的 [harness-client.py](harness-client.py)，NeoForge 使用 [NeoForge 接入脚本](https://github.com/zhangyunfei0415/MineCompanion/blob/neoforge-1.21.1/neoforge-1.21.1/harness-neoforge.py)。连接文件由模组在对应实例的 config/logistics-companion/ 下生成。首次接入先查询状态与能力，遇到请求超时则核对原请求回执。

适合外部任务编排、自动化测试和工具调用集成。切换控制方式前请确认当前任务及控制权状态。

## 如何判断任务是否完成

| 证据层 | 能说明什么 |
|---|---|
| 模型回复 | AI 给出的计划或判断 |
| 工具回执 | 工具报告的执行状态和结果 |
| 游戏核验 | 可观察到的物品数量、容器变化或世界状态 |

模型回复和请求成功都不能单独证明游戏操作已经完成。遇到待核对状态时，请先确认实际结果，避免重复操作。

## 版本记录与贡献

[更新日志](CHANGELOG.md) · [版本历史与署名](VERSION-HISTORY.md) · [发布档案](docs/releases/README.md)

建议在备份存档中测试自动操作。进入多人服务器前，请遵守服务器规则并取得相应许可。

欢迎提交 [Issue](https://github.com/zhangyunfei0415/MineCompanion/issues) 或 [Pull Request](https://github.com/zhangyunfei0415/MineCompanion/pulls)。请注明游戏版本、加载器、模组版本、复现步骤及脱敏日志，并选择对应平台分支。

## 许可与第三方组件

项目许可见 [LICENSE](LICENSE)。Baritone 等第三方组件的版权、许可及对应源码说明见 [THIRD_PARTY.md](THIRD_PARTY.md) 和发布包。

MineCompanion 是独立社区项目，与 Mojang Studios 或 Microsoft 无官方关联。
