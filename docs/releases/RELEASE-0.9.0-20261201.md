# MineCompanion 0.9.0

**正式版（2026-12-01 发布）**。构建标识 `release-0.9.0-20261201-01`，适用于 **Minecraft Java 1.20.1 · Forge 47.4.x · Java 17**（纯客户端模组，服务端无需安装）。

- **主包 JAR**：`logistics-companion-0.9.0.jar`（`17,227,253` 字节，SHA-256 `82DAA1518DB389E5D7CFCDAD0F297335E7B2D9D0745898F2773FFA0534E7C30A`）
- **源码包**：`logistics-companion-0.9.0-sources.jar`（`15,035,673` 字节，SHA-256 `07F01ACA1EEC62E7BB7499CDA37E236329722C126853DE8BB3123B63D6A74D91`）
- **完整开发脉络**：见 [版本与贡献记录](../../VERSION-HISTORY.md)。

---

## 核心特性（汇总 `0.9.0rc1` – `0.9.0rc4` 及定版终审）

1. **主模型与判断层多配置档管理（`ModelProfileStore`）**
   - 支持在设置首页快速保存、切换、重命名、删除主模型配置档（`modelProfiles`）与局部判断层配置档（`decisionProfiles`），凭据独立存放在 `localCredentials` 并按站点 origin 绑定。
   - 修改配置时采用原子回滚护栏；切换模型配置档不改动游戏权限、自主档位、租约或自动提交策略。
2. **跨驱动持久工作账本、原子认领与证据结案（`CompanionJournal` / `CommunityTasks`）**
   - 以 `CommunityBoard.Task.id` 为单一真源 `work_id`，统一 `canonicalWorldScope` / `scopesMatch` 世界隔离规则并兼容迁移旧格式作用域，按 `continuedBy` 链做防环累计真实交付量。
   - MCP 新增暴露 `work_journal` 与 `claim_work`；同一持有者活跃重领保持代次，结案与 `finish` 校验真实物流/补给证据（支持 `stock` 0 交付合规结案，缺失记录 `missingOrderCount > 0` 强制降级），对 `PARTIAL`/`FAILED` 降级记录保存 `requestedOutcome` 以保障幂等重放。
3. **主模型优先 7 意图 `@` 裁决、免 `@` 续话与主动唤醒合并**
   - `MentionPolicy` 保留前置约束与尾置 `@` 整句，避让在线更长玩家名冲突，支持自定义额外呼唤别名与插件服只读隔离（`READ_ONLY_QUERY` / `GUEST` 禁止通过 `action` 与 `claim_work` 越权写入）。
   - `MentionTriageService` 支持 `MAIN_FIRST`（主模型关思考短 JSON 优先）/ `DECISION_FIRST` / `RULES_ONLY`；`MentionDialogueTracker` 实现 1 秒短连发合单、可配 `0..3600` 秒（默认 90 秒）免 `@` 追问续话窗口，以及 `playerSeq` 异步竞态守卫。
   - `HarnessWakeupService` + `harness-wake-bridge.py` 仅绑定 `127.0.0.1` 回环传递元数据与唤醒合并（冷却期 429 后由合并调度送达后续玩家来单，不在本地丢单）。
4. **3D 飞行跟随（`FollowPolicy` / `FollowControl`）**
   - 兼容创造飞行、生存 `/fly`（`abilities.mayfly`/`flying`）及模组飞行属性，基于四脚角离地间隙识别远端玩家滞空，支持立体追随与安全落地判定。
5. **统一「角色与人设」工坊、减负首页与「记忆与对话」账本页**
   - 设置第 2 栏整合身份昵称、`mention/aliases` 共享别名草稿与实时 `@` 徽章、`DeskMultiLineBox` 主题自适应多行编辑（选区锚点、`Font.getSplitter().splitLines` 换行、滚动条拖拽、载入/粘贴前单步撤回、`SESSION_DRAFTS` 白名单跨关闭暂存）、4 套 AI 娘/管家模板（`DeepSeek鲸娘`、`ChatGPT龙娘`、`Gemini星灵`、`经典管家`）。
   - 账本第 0 栏移除冗余操作卡，可选库存规则收拢至 `基地与库存`；账本第 7 栏 `记忆与对话`（`WorkbenchMemoryView`）支持容错读取（`readTolerant` 跳过损坏行不丢失有效对话）、凭据脱敏与只读观察。

---

## 测试与构建验证（定版构建实测）

- **Gradle 离线构建与测试**：`BUILD SUCCESSFUL`。
- **JUnit 5**：`184` 个测试套件 / `1003` 项测试，`0` 失败、`0` 错误、`0` 跳过（未新增 `@Disabled`，未使用 `--continue`）。
- **Python 联调回归**：
  - `test-harness-lease-client.py`：`28/28` 通过；
  - `test-harness-wake-bridge.py`：`5/5` 通过。
- **Coremod 校验**：`coremods/companion_input.js` SHA-256 保持 `0D70D197D7179F380139A9310A652C9D62A8918A204AC359B11E33C7D0F29CD4` 未修改；MCP 暴露工具保持 `21` 项。

---

## 安装与验证说明

1. 下载 **`MineCompanion-0.9.0.zip`**，关闭游戏后将 `logistics-companion-0.9.0.jar` 放入 **1.20.1 Forge 47.4.x** 客户端 `mods/` 目录（更新前请备份旧 JAR 与配置）。
2. 进入世界，按 **F8** 打开工作台配置多配置档 API 或启用本机 Harness（含 127.0.0.1 主动唤醒）；开启 AI 接管后，按 **Home** 打开本地对话，或在设置「角色与人设」一键切换人设与 `@` 别名。
3. 附件里的 `SHA256SUMS.txt` 覆盖全部下载项，安装前建议核对。
