# MineCompanion

**让 AI 在 Minecraft 里像另一位玩家一样，和你一起生存。**

MineCompanion 提供 **Minecraft Java 1.20.1 · Forge 47.4.x · Java 17** 正式版（`0.9.0`）以及 **Minecraft Java 1.21.1 · NeoForge 21.1.266 · Java 21** 预览版（`0.9.1rc2`，面向 ATM10 8.6 试玩，[`neoforge-1.21.1` 分支](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-1.21.1)），均为纯客户端模组。AI 操作安装模组的客户端账号，可以陪你探索，也能接手采矿、熔炼、补给、基地驻守与挂机生产。双人陪玩时，让主号和伙伴账号进入同一个世界，并支持同目录双开零串台与伴侣状态/地图实时联动。

[下载 0.9.0 正式版（1.20.1 Forge）](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0) · [下载 0.9.1rc2 预览版（1.21.1 NeoForge）](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.1rc2) · [游戏水平评估](#当前-ai-伙伴实际游戏水平评估) · [快速开始](#快速开始) · [Harness 接入](#接入外部-harness) · [版本与贡献](VERSION-HISTORY.md) · [发布档案](docs/releases/README.md) · [English](#english)

## 它能帮你做什么

| 玩法场景 | 就像多了一位真实队友在帮你干这些事 |
| --- | --- |
| **说人话就能指挥，还能有性格地陪聊** | 不用背 `#mine` 之类的冰冷脚本命令。公屏直接 `@小勤` 说人话——比如“帮我凑一组铁锭放门口木桶，不够就把箱子里的粗铁烧了”，它能分清闲聊、问进度、临时改单（“算了改半组就行”）和撤单，90 秒内免 `@` 自然续聊；内置多套 AI 娘 / 管家性格模板与立绘，会记事、会汇报卡点。 |
| **日常生存与基地后勤大管家** | 把最耗时间的杂活交给它：采矿、砍树、种收农田、烧矿熔炼、钓鱼、基础合成、开箱整理、按单送货与补库存。自带跨会话工单账本——交到一半掉线或换模型接手，会查清进度只补剩余数量；每步均以游戏内真实背包/箱子变化为凭据，拒绝“嘴上说做完了”。 |
| **一键整地开荒与照蓝图盖房** | 不用自己一格格垫土平山：支持一键平整场地、填平坑洼、规划农田格；给它 `.litematic` / `.nbt` 建筑蓝图，它能自己分批取料、逐层施工并自动搭拆脚手架；误拆支持最多 500 步一键回滚。 |
| **看懂大型整合包与模组机器** | 不只认原版木箱：会自己查 JEI 配方并填表、读写 AE2 / Refined Storage 终端库存与下单取货、翻找 Sophisticated 背包和储物箱、精准点击抽屉（Storage Drawers）、操作农夫乐事厨锅/砧板、翻阅并领取 FTB Quests 奖励；遇到冷门模组，你演示操作一次录成技能包就能反复复用。 |
| **地面探索、3D 飞行跟随与自主避险** | 陪你跑图、穿门、爬梯、渡水，兼容创造飞行、生存 `/fly` 与模组飞行装备的立体 3D 跟随；听到苦力怕嘶嘶声或遇到夜袭会立刻听声避险、持盾自卫与天黑回床。`1.21.1` 预览版更提供无 Baritone 依赖的自研 `NeoNavigator` 与传统 `Baritone` 双寻路引擎可选。 |
| **游戏内工作台与严格的玩家安全护栏** | 纯客户端模组（服务端无需安装），支持同目录双开零串台。按 **F8** 打开工作台即可切换大模型配置档、挑人设、看账本记忆与进度，按 **Home** 私聊，挂机按 **F4** 节能限帧，随时按 **F9** 一键急停收回控制权；多人服自动隔离未授权访客，严格守在普通玩家操作边界内（无透视、无杀戮光环、无非法发包）。 |

### 特色机制：快慢双系统，像真玩家一样反应快、不易翻车

很多人担心“大模型响应有延迟、玩游戏只会瞎点或烧 Token”。MineCompanion 采用的是**「本地快系统（毫秒级执行与反射）+ 云端慢系统（大模型规划与社交）」**分层设计：

- **0ms 听声避险，不等大模型思考直接跑**：客户端执行层内置实时声音与威胁反射——一旦听见**苦力怕“嘶嘶”引信声**、骷髅拉弓、TNT/爆炸前兆或遭遇背后突袭，**不需要等云端 LLM 回复，本地 0ms 立刻触发拉开距离、走位避险或举盾防御**；脱离危险后再把经过同步给大模型继续干活。同时持续监视昼夜交替与三天未睡刷幻翼风险，天黑主动寻床避险。
- **脑手分离，省 Token 且不瞎点**：寻路、采集、烧矿、理货、照蓝图放方块等高频机械动作由本地确定性执行层完成，大模型只在**接单、拆步骤、遇到异常改道和陪你聊天**时介入（还可外接低成本小模型判断层分流闲聊），彻底告别“每秒截屏狂烧 Token”。
- **服务端真证据校验，拒绝“幻觉装做完”**：所有开箱取放、合成、交付与搭建动作都必须校验客户端收到的真实槽位、库存增量或方块状态回执；没做成就会老实汇报缺啥材料或卡在哪，绝不胡说“已经放进去了”。
- **断线/换模型无缝接力**：跨驱动工单账本会持续记录真实交付进度（比如一单 8 件已交 5 件），中途切模型、重连或在 API 与外部 Harness 间切换，都不会失忆重交，只会查清账本补齐剩下 3 件。
- **教一次就能复用的技能录制 + 500 步防翻车回滚**：遇到未专门适配的冷门模组机器，玩家演示操作一次即可录成 `.mcskill.json` 技能包反复调用；建造与整地支持最多 **500 步破坏回滚**、五类防误伤白名单与随时生效的 **F9 一键急停**。

## 当前 AI 伙伴实际游戏水平评估

让下载前就能直观了解：**把 AI 接进这个模组后，它到底能帮玩家干多少活、有多聪明、懂多少 Minecraft 机制，以及边界在哪里。**

> **一句话定位**：当前的 MineCompanion 可以让 Agent 达到一名**「熟悉日常生存、物流后勤、基础工业操作、听得懂多人指挥、按游戏真实结果汇报的靠谱副手 / 基地工位搭档」**的水平。在目标明确、可拆解的常规生存与后勤任务上（搭配主流强模型或外部 Agent），大约能独立分担 **75%–85%** 的常见杂活与中长链工作；在高强度实时微操、陌生高危 Boss / PvP 或完全没有蓝图模板的大型创意建造中，仍需要真人主导或旁站看护。

### 1. 玩家常见任务完成度评估

| 任务维度 | 估算独立完成度 | 当前已能稳定完成的任务 | 当前能力边界（暂不擅长 / 需看护） |
| --- | :---: | --- | --- |
| **日常生存、采集与后勤补给** | **85%–90%** | 挖矿、砍树、种收农作物、烧矿熔炼、钓鱼、基础合成、开箱整理、按单送货/补库存、夜间回床、听声避苦力怕与基础吃喝回血 | 岩浆海深层开荒、复杂地形极限逃生需人类提前划定作业区与安全边界 |
| **多人陪玩、指令理解与交接** | **85%** | 听懂聊天里的 `@` 指挥（区分为闲聊、只读问答、下单、改单、撤单）、90s–1h 免 `@` 连续对话、按授权玩家隔离访客越权、跨驱动记录工单进度（如交完 5/8 件后换模型继续补齐 3 件） | 多人同时发出彼此矛盾的模糊要求时，仍依赖底层大模型理解并向玩家二次确认 |
| **基地整地与蓝图施工** | **75%–80%** | 按三档预设平整地面 / 填坑 / 规划农田格（`flatten` / `fill` / `farm_grid`）、读取 `.litematic` / `.nbt` 蓝图逐层搭建筑、自动搭拆 3D 脚手架、最多 500 条误破坏快速回滚 | **无蓝图时**的自由审美设计、大型复杂红石逻辑与高精度装饰结构原创能力较初级 |
| **整合包与模组精细交互** | **65%–75%** | 通过 JEI 查配方与填表、读取 AE2 / Refined Storage 终端库存并下单/提取、操作 Sophisticated 背包与箱子、Storage Drawers 局部点击、农夫乐事厨锅/砧板、翻阅与领取 FTB Quests | 强依赖具体整合包版本与服务端权限；未专门适配的冷门复杂 GUI 需靠通用语义槽位试探，或由玩家演示录制一次技能再复用 |
| **寻路、跟随与立体移动** | **75%–85%** | 地面远距寻路、门/梯子/水路通行、创造与生存 `/fly` / 模组飞行 3D 跟随；`1.21.1` 版额外提供 Baritone 与净室自研 `NeoNavigator` 双引擎 | 会动态坍塌的地形、复杂机关门与传送网络、以及 `1.21.1 RC1` 高空/虚空环境仍建议有人看护 |
| **实时战斗、Boss 攻坚与 PvP** | **25%–35%** | 遭遇常规怪物自卫清怪、持盾格挡反击、残血吃药撤离、听声闪避突袭 | **不是**全自动 PvP / 速通战斗外挂；面对高机制模组 Boss、多怪围攻与毫秒级走位博弈时远不如熟练人类玩家 |

### 2. 智能程度与游戏理解机制

- **不是“盲人截屏猜坐标”，而是结构化理解世界**：模组会把玩家/伙伴周边的方块材质与高低落差、实体与敌对威胁、声音事件、背包物品与组件指纹（`1.21.1 DataComponents`）、打开容器的实时槽位、以及 JEI/模组终端状态整理成结构化环境上下文，让 AI 像真玩家打开背包和看清地形一样作判断。
- **反“幻觉装做完”：强制以服务端真证据结案**：AI 不能仅靠“我觉得点击成功了”就汇报完成；拾取、开箱、合成、交货、建造等关键步骤都要求校验实际位置、槽位变化或库存增量等服务端同步回执，不成立就明确汇报失败或卡点。游戏内任何时候按 **F9** 都能一键急停回收控制权。
- **跨任务记忆与“教一次就会”的技能沉淀**：通过持久工作账本（`CompanionJournal`）、环境经验记录和可分享/录制的技能包（`.mcskill.json`），常规流程（如烧矿流水线、取料路线）录制或复用后，后续执行不必每次从零摸索。
- **大模型决定“脑力上限”，本模组提供“手脚、感官与护栏”**：
  - **接轻量 / 小参数模型**：适合跟随陪玩、单步采集整理、按固定模板/已有技能干活；面对复杂多步工业链容易绕远或卡住。
  - **接主流旗舰模型**（如 DeepSeek / Claude / GPT / Gemini）：可稳定完成多步后勤规划、整合包配方拆解、多人 `@` 改单与跨驱动交接，达到上表的主力预期水平。
  - **接外部 Agent / 本地 Harness**（Claude Code / Codex / OpenClaw 等）：可发挥外部长程编程与规划能力，把 Minecraft 当成真实沙盒环境开展长链建造或自动化实验（`1.20.1` 正式版可即插即用；`1.21.1` 外部 Harness 契约将在 `0.9.1rc2` 对齐）。

### 3. 版本选择建议

| 版本 | 适用游戏环境 | 当前成熟度 | 推荐给谁 |
| --- | --- | --- | --- |
| **[0.9.0 正式版](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0)** | **Minecraft 1.20.1 · Forge 47.4.x** | 正式版（184 套件 / 1003 测试通过） | 想稳定用于长期生存、多人陪玩或完整外部 Harness 联动的玩家（**主力推荐**） |
| **[0.9.1rc1 预览版](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.1rc1)** | **Minecraft 1.21.1 · NeoForge 21.1.266 · ATM10 8.6** | 预览版（双引擎各 88 平台 + 778 共享测试通过） | 想在 **1.21.1 / ATM10 8.6 独立隔离存档** 抢先体验 `NeoNavigator` / `Baritone 1.11.3` 双引擎并帮忙测 Bug 的玩家（暂不建议无人值守或直接上正式服） |

## 快速开始

1. 从发布页下载 **`MineCompanion-0.9.0.zip`**。关闭游戏，将其中的 `logistics-companion-0.9.0.jar` 放进对应实例的 `mods` 目录。升级时先在其他目录备份旧 JAR 和配置。
2. 进入世界，按 **F8** 打开工作台。配置多配置档模型 API，或启用本机 Harness（支持 `harness-wake-bridge.py` 回环唤醒）。开启 AI 接管后，按 **Home** 打开本地对话，或直接在「角色与人设」切换模板与 `@` 别名。
3. 可直接在 F8 工作台「蓝图与建造」「历史与回滚」「跟随与陪同」「记忆与对话」查看状态、启用蓝图施工、三档地形开垦预设或一键挂机，多人场景发 `@小勤 ...` 即可智能识别闲聊、只读问答、改单、撤单或新建工单。
4. 通过实际位置、菜单和库存变化确认结果。服务端权限与整合包变化会影响能够执行的操作。

## 接入外部 Harness

启用本机 Harness 后，使用 Python 3.10+ 运行仓库中的 `harness-client.py`。把路径换成伙伴的实际游戏实例，连接文件由模组生成，按本机凭据保管。

```powershell
$connection = '你的游戏目录/config/logistics-companion/harness-connection.json'
python -X utf8 harness-client.py --connection $connection status
python -X utf8 harness-client.py --connection $connection connect
python -X utf8 harness-client.py --connection $connection capabilities
```

根据当前 `capabilities` 和工具说明调用。网络超时后，先查询原请求回执。用 `list_library` 查可用技能，通过 `run_library_skill` 执行。共享包里的轨道 A 需要拿到生产成功回执，轨道 B 复用还会检查晋级状态及当前环境。

## 0.9.0 正式版与贡献

**0.9.0 在 `0.8.9` 协议与上下文工程底座上全面升级了多模型配置档、跨驱动 `CompanionJournal` 工作账本、主模型优先 7 意图 `@` 语义裁决与免 `@` 续话、本机回环主动唤醒合并、创造/生存 `/fly`/模组飞行 3D 跟随、统一「角色与人设」工坊及账本第 7 栏「记忆与对话」可观测视图。** 感谢项目维护者、Astra (`gpt-6.2-astra`)、Gemini、DeepSeek、Claude Opus、Muse 与 Hydrogen 等贡献者在多轮工程落地与对抗审阅中的协作。 [完整版本与贡献记录](VERSION-HISTORY.md) · [0.9.0 发布说明](docs/releases/RELEASE-0.9.0-20261201.md)

本版通过离线构建、**184 个测试套件 / 1003 项自动化测试**（0 失败 / 0 错误 / 0 跳过）以及 `test-harness-lease-client.py` (`28/28`) 与 `test-harness-wake-bridge.py` (`5/5`) 回归验证。

## 开发与反馈

需要 JDK 17、Python 3.10+ 和可下载构建依赖的环境。

```powershell
python setup-jei-api.py --download
.\gradlew.bat build
```

Linux 或 macOS 可运行 `bash gradlew build`。产物在 `build/libs`。离线构建已在现有 Windows 工具链验证。

反馈问题时，请附游戏、Forge 和模组版本、实际操作、预期结果以及脱敏日志。 [提交或查看 Issue](https://github.com/zhangyunfei0415/MineCompanion/issues) · [开发更新日志](CHANGELOG.md)

项目主体采用 MIT，内嵌 Baritone 采用 LGPL。对应源码与许可在 `vendor/baritone`，其他素材及引用来源见第三方声明。 [项目许可证](LICENSE) · [第三方声明](THIRD_PARTY.md)

## English

MineCompanion is a client-side AI player companion for **Minecraft Java 1.20.1 Forge** (`0.9.0` stable) and **Minecraft Java 1.21.1 NeoForge** (`0.9.1rc2` ATM10 8.6 pre-release preview on the [`neoforge-1.21.1`](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-1.21.1) branch).

**Agent Gameplay Level Assessment**: With a capable LLM or external agent attached, MineCompanion acts as a dependable survival & base-logistics teammate rather than a blind screenshot macro or PvP bot. It reliably handles **~85%–90%** of routine survival, mining, smelting, chest organization, and delivery chores, **~85%** of multiplayer `@` triage and cross-driver order handoffs, **~75%–80%** of preset terraforming and `.litematic`/`.nbt` blueprint construction (with 500-step rollback), **~65%–75%** of supported mod GUI workflows (JEI, AE2, Refined Storage, Sophisticated Storage/Backpacks, Farmer's Delight, FTB Quests), and **~75%–85%** of navigation/3D flying follow, while leaving free-form aesthetic architecture and intense boss/PvP combat (**~25%–35%**) under human lead. Structured world/inventory snapshots, server-synced receipt verification, reusable `.mcskill.json` skill bundles, and the **F9** instant kill-switch keep agent actions grounded and safe.

- **Stable (`1.20.1 Forge`)**: [Download 0.9.0](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0) — 184 test suites / 1003 JUnit tests + 28 & 5 Python integration tests passing.
- **Preview (`1.21.1 NeoForge · ATM10 8.6`)**: [Download 0.9.1rc2 (Pre-release)](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.1rc2) — Dual navigation editions (`neonav` clean-room 3D navigator without Baritone Jar-in-Jar, or `baritone` 1.11.3 Jar-in-Jar), each passing 103 platform tests + 778 shared core tests + 6/6 Python harness checks, and live-verified on ATM10 8.6 (Harness v2 handshake, vanilla + Sophisticated chest receipts, JEI precheck, creative/modded 3D flight).
- [Version history and credits](VERSION-HISTORY.md)
