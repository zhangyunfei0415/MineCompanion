# MineCompanion

**让 AI 在 Minecraft 里像另一位玩家一样，和你一起生存。**

MineCompanion 是面向 **Minecraft Java 1.20.1 · Forge 47.4.x · Java 17** 的客户端模组。AI 操作安装模组的客户端账号，可以陪你探索，也能接手采矿、熔炼、补给、基地驻守与挂机生产。双人陪玩时，让主号和伙伴账号进入同一个世界，并支持同目录双开零串台与伴侣状态/地图实时联动。

[下载 0.9.0 正式版](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0) · [快速开始](#快速开始) · [Harness 接入](#接入外部-harness) · [版本与贡献](VERSION-HISTORY.md) · [发布档案](docs/releases/README.md) · [English](#english)

## 它能帮你做什么

| 玩法 | 示例 |
| --- | --- |
| **多配置档与统一「角色与人设」工坊** | `ModelProfileStore` 一键保存/切换主模型与判断层配置档，凭据按站点 origin 隔离并支持原子回滚；设置页内置 4 套 AI 娘/管家模板、`DeskMultiLineBox` 多行编辑、共享 `@` 别名徽章与单步撤回；账本第 7 栏「记忆与对话」支持跨驱动工单、事实日志与本世界对话脱敏查看。 |
| **多人 `@` 语义裁决、免 `@` 续话与跨驱动账本** | 主模型优先 7 意图 `@` 裁决、1 秒短连发合单与 90s–1h 可配免 `@` 澄清续话；`CompanionJournal` + MCP `work_journal`/`claim_work` 实现 API 与外部 Harness 跨驱动交接与真实物流交付核验；支持仅限本机 `127.0.0.1` 回环的 `harness-wake-bridge.py` 主动唤醒合并，并对只读查询与未授权访客强制沙盒隔离。 |
| **3D 飞行跟随、三维整地与蓝图建造** | 兼容创造、生存 `/fly` 与模组飞行的 3D 立体跟随；`terraform_preview` / `terraform_run` / `terraform_control` 支持 `flatten` / `fill` / `farm_grid`；纯 Java `.litematic` / `.nbt` 蓝图建造、3D 脚手架 LIFO 退拆与 500 条破坏回滚日志 `RollbackJob`。 |
| **模组精细交互、声影避险与工作台** | 声音感知 0ms 避险与昼夜/幻翼监视、`policy_whitelist` 五类自维护白名单、Storage Drawers 局部 UV 精确命中、`sophisticatedbackpacks` 与 AE2 自动找槽；F8 自适应亮/暗工作台、F4 节能限帧与 F9 急停。 |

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

MineCompanion is a client-side AI player companion for **Minecraft Java 1.20.1 on Forge**, running on Java 17. **0.9.0** is the official release introducing multi-profile main/decision model stores (`ModelProfileStore`), persistent cross-driver work ledgers (`CompanionJournal` with atomic `claim_work` and verified delivery completion), Main-Model-first 7-intent `@` triage with configurable 90s–1h no-`@` follow-up and localhost-only coalesced Harness wakeup (`harness-wake-bridge.py`), creative/survival `/fly`/modded 3D flying follow, a unified Persona & `@` Identity Studio with theme-adaptive `DeskMultiLineBox` and AI-girl presets, and the observable Ledger Tab 7 (`WorkbenchMemoryView`), passing **184 test suites / 1003 JUnit tests** plus **28 + 5 Python integration tests** with zero failures. [Download 0.9.0](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0) · [Version history and credits](VERSION-HISTORY.md)
