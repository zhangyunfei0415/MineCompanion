# MineCompanion 0.9.2

Forge 1.20.1 与 NeoForge 1.21.1 统一使用 0.9.2。Forge 继续使用 Baritone。NeoForge 的导航变体以对应构建附件为准。

## 本版改进

- DeepSeek 工具轮校验统一了历史、推理与回执边界。存在未决回执时保留原引用，避免把历史修补误作实际执行结果。
- 主模型切档使旧响应失效。受袭中断保留已经发出的动作状态，结算无法登记时停止同批余下动作。
- 部分交付只接受最近一笔可信回执，按差额续接。输出截断、限流、瞬时错误和去图回退共享逻辑请求预算。
- 工具菜单在换会话或契约时重新冻结，DeepSeek 的高频工具 schema 和结构化回执优化同步到 Forge。

## 贡献

- DeepSeek 完成首轮 NeoForge 专项优化与离线测试。
- GPT‑6.3 Astra 完成独立审阅、修复方案和 README 初稿。
- Codex 完成双平台修复、回移、测试核对和发布集成。历史贡献见 [VERSION-HISTORY.md](../../VERSION-HISTORY.md)。

## 验证范围

Forge 1,018 项 JUnit 通过。NeoForge 的 Baritone 和 NeoNavigator 分别通过 201 项 JUnit。共享的 Forge 核心回归通过 778 项。NeoForge Harness Python 7/7，Forge 唤醒 Python 5/5。三个运行包的版本和导航依赖已解包核对。本版作为 GitHub 预发布，ATM10 实机、真实多人交接和长时间无人值守仍待验收。
