# MineCompanion 0.9.1rc3 · NeoForge 1.21.1 预览版

面向 Minecraft Java 1.21.1、NeoForge 21.1.266、Java 21 和 ATM10 8.6。两种导航构建任选其一。退出游戏后，把对应安装包里的 JAR 放进实例的 `mods` 文件夹。

## API 模式的改进

- 在 F8 工作台配置模型并选择 API 驱动后，内置模型可以直接接单和操作。切换驱动时保留工单和已有回执。仍有未确认动作的订单会等待核对，API 不会直接自动领回重做。
- 受击时可以先由客户端停手，再按玩家选择撤离、举盾、反击或上报。回执会带上已确认的进度，模型可以依据现场决定是否继续。Harness 也能从状态和事件流看到中断原因。
- 改善观看模式下的人机切换。修正 Shift 粘滞和中文输入法干扰，打开界面时释放世界按键。ATM10 的 FTB Ultimine 和背包整理可以继续共用默认键位，冲突按实际按键上下文判定。
- F8 的“调整 HUD 位置”支持拖动状态框和头像、调缩放和宽度，并提供小地图下方的布局预设。

RC3 还收紧了容器与物品回执、退服清理和导航抢占。Baritone 版内嵌 Baritone 1.11.3，NeoNav 版使用内置导航引擎。

## 验证范围

两个构建各通过 139 项平台测试和 778 项共享测试，Python Harness 7/7。ATM10 8.6 的联机默认键位连锁采集、开包时的释放、受击后的进度核对仍待本构建实机验收。建议先在独立测试区使用预览版。

RC3 基础修复由 Neon 团队实施，Codex 完成审阅复核并补上本轮的自保、Ultimine 键位与 HUD 改动。构建标识为 `atm10-0.9.1rc3-baritone-02` 与 `atm10-0.9.1rc3-neonav-02`。

[NeoForge 源码分支](https://github.com/zhangyunfei0415/MineCompanion/tree/neoforge-1.21.1) · [1.20.1 Forge 正式版](https://github.com/zhangyunfei0415/MineCompanion/releases/tag/v0.9.0)
