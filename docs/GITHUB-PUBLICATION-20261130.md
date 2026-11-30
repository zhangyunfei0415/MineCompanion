# MineCompanion 0.8.9 公开更新记录

用户于本轮明确授权更新 GitHub（「版本号定为0.8.9吧，放在main里，推送到Github为更新」）。2026-11-30 已更新公开仓库 `main` 与 `v0.8.9` 正式版 Release。

- 仓库为 https://github.com/zhangyunfei0415/MineCompanion 。
- 发布页为 https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.8.9 。
- 本地实现提交为 `844ee90`（`Release MineCompanion 0.8.9 (release-0.8.9-20261130-01)`），公开源码提交与发布标签为 `48a65b71870fe308df727c3b37742842b0756623`；注解标签对象为 `6eba4f6e2ebd9642c69f8e8049523f9a0eabec33`。
- 构建为 `release-0.8.9-20261130-01`，版本号按用户决定从 `0.8.9-deepseek` 收定为 `0.8.9`，`build.gradle`、`META-INF/mods.toml`、`META-INF/MANIFEST.MF` 三处一致。
- 公开工作副本沿用 `delivery/github-MineCompanion-0.8.1`，目录名属于首次发布历史；本次已同步 0.8.9 源码（`src` 644 个文件逐文件核对一致）。
- `harness-client.py` 保留公开通用版（本地版把连接文件路径写死为私有机器的 `D:\123\...`），其余根文件与本地一致。
- 构建成功，179 个 JUnit 类、980 项测试通过；`coremods/companion_input.js` 的 SHA-256 保持 `0D70D197D7179F380139A9310A652C9D62A8918A204AC359B11E33C7D0F29CD4` 未改。
- 发布附件包括安装 ZIP、运行 JAR、sources JAR、公开源码 ZIP 与 SHA256SUMS.txt。安装 ZIP 附项目/第三方许可与 Baritone 对应源码。
- 发布页已公开（`draft:false`、`prerelease:false`），五个附件的字节数与服务端 SHA-256 摘要均与本地 `SHA256SUMS.txt` 逐项一致：

| 附件 | 字节 | SHA-256 |
|---|---:|---|
| `MineCompanion-0.8.9.zip` | 18,052,664 | `66CE405E110DA96A2A2C9D777BCBBCFF6E77E43C92150158CEC677D9A60A717A` |
| `MineCompanion-0.8.9-source.zip` | 16,511,932 | `415895F4A967D69F955C7BA1E5D651AB203E7BD23E250BB87FDE9B6AC8572CF5` |
| `logistics-companion-0.8.9.jar` | 17,064,298 | `FD1ED14AC7F2C52D19CF2BD4FF1FCBF7CF2B9D1968184AE893DDE02A5AEF4B92` |
| `logistics-companion-0.8.9-sources.jar` | 14,968,302 | `7B4CBB56528FF52DCE696D819DB4F9586ECCF085DF5632AF829A47EA40D7BB0D` |
| `SHA256SUMS.txt` | 570 | `F37A7C69FAB531440B209CCBD237973C29D132C4C032A9DD6630CFC71E79193C` |

- 具体链接记录在交付目录 `delivery/0.8.9-release-20261130-01/github-publication.json`。
- 本地完整源码备份仍在 `delivery/0.8.9-release-20261130-01`；公开源码附件使用公开工作副本导出。
- 发布说明正文保存在 `delivery/0.8.9-release-20261130-01/release-body.md`，与发布页 `body` 逐字一致（4,885 字符）。
