# MineCompanion 0.9.0 公开更新记录

用户于本轮明确授权更新 GitHub（「然后你去更新github吧」）。2026-12-01 已更新公开仓库 `main` 与 `v0.9.0` 正式版 Release。

- 仓库为 https://github.com/zhangyunfei0415/MineCompanion 。
- 发布页为 https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0 。
- 本地实现提交为 `a54e877`（`codex/atm10-8.6-neoforge`，`Release MineCompanion 0.9.0 (release-0.9.0-20261201-01)`），公开源码提交与发布标签对应提交为 `1f1426cb90997bacbb35b322f9980bda6cb0b0da`；注解标签对象为 `e403b3922fb943f1c2147b78c9de98eca45be725`。
- 构建为 `release-0.9.0-20261201-01`，版本号为 `0.9.0`，`build.gradle`、`META-INF/mods.toml`、`META-INF/MANIFEST.MF` 三处一致。
- 公开工作副本沿用 `delivery/github-MineCompanion-0.8.1`，本次已同步 `0.9.0` 全部源码与测试（`src` 目录 `659` 个文件逐文件核对一致），`harness-client.py` 保留公开通用版。
- 构建成功，**184 个 JUnit 套件 / 1003 项自动化测试**通过（`0` 失败、`0` 错误、`0` 跳过），Python 联调回归 `test-harness-lease-client.py` (`28/28`) 与 `test-harness-wake-bridge.py` (`5/5`) 通过；`coremods/companion_input.js` 的 SHA-256 保持 `0D70D197D7179F380139A9310A652C9D62A8918A204AC359B11E33C7D0F29CD4` 未改；MCP 暴露工具保持 `21` 项。
- 发布附件包括安装 ZIP、公开源码 ZIP、运行 JAR、sources JAR 与 `SHA256SUMS.txt`。安装 ZIP 附项目/第三方许可与 Baritone 对应源码。
- 发布页已公开（`draft:false`、`prerelease:false`），五个附件的字节数与服务端 SHA-256 摘要均与本地 `SHA256SUMS.txt` 逐项一致：

| 附件 | 字节 | SHA-256 |
|---|---:|---|
| `MineCompanion-0.9.0.zip` | 18,203,033 | `2E0C5AE8BF52B04189870531B2AC4F2D0680E72D7B9E81A59421C22D70A9BBA9` |
| `MineCompanion-0.9.0-source.zip` | 16,639,769 | `4179CE253EC427929A48DC1B47398334D450D17C0D22B6351814FB041D1BE31D` |
| `logistics-companion-0.9.0.jar` | 17,227,253 | `82DAA1518DB389E5D7CFCDAD0F297335E7B2D9D0745898F2773FFA0534E7C30A` |
| `logistics-companion-0.9.0-sources.jar` | 15,035,673 | `07F01ACA1EEC62E7BB7499CDA37E236329722C126853DE8BB3123B63D6A74D91` |
| `SHA256SUMS.txt` | 564 | `762DBDB2AADB152ABFAD3D10ADE52A09BAA4C7530D6A5CB8C73AF56CB46A2AA4` |

- 具体链接记录在交付目录 `delivery/0.9.0-release-20261201-01/github-publication.json`。
- 发布说明正文保存在 `delivery/0.9.0-release-20261201-01/release-body.md`。
