# Baritone 1.11.3 for NeoForge 1.21.1

本目录保留官方发行的 `baritone-api-neoforge-1.11.3.jar` 与 `v1.11.3` 对应源码归档，采用 **LGPL-3.0-or-later**。当前 `-PnavEngine=baritone` 变体的内嵌二进制保持原样（SHA-256 `7f9f40952c49e78388e4e9ceaa6fd91a5b662238e06c997b3de5438177f99d8d`），伙伴的控制与策略适配独立位于 `BaritoneNavigation.java`。

- 官方发行资产：https://github.com/cabaletta/baritone/releases/tag/v1.11.3
- 上游源码归档：https://github.com/cabaletta/baritone/archive/refs/tags/v1.11.3.zip
- `LICENSE` 为上游源码许可证，`GPL-3.0.txt` 为其引用的 GPL 全文。

`processResources` 在 `-PnavEngine=baritone` 构建时将原 JAR 放入 `META-INF/jarjar/`，并附带 `metadata.json`（由 `jarjar-metadata.json` 复制）。上游声明的模组 ID 为 `baritoe`，与客户端 `@Mod` 注解一致，已保持原样。若需以无 Baritone 依赖的方式运行，请改用 `-PnavEngine=neonav` 变体（即 `NeoNavigator` 净室自研导航器）。
