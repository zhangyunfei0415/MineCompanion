package dev.mibao.companion;

import java.util.function.Consumer;

/** Inert mining backend stub for the NeoNavigator-only NeoForge 26.2 build. */
final class BaritoneMiningJob extends Actions.Job {
  BaritoneMiningJob(MiningExpedition expedition, int wanted, Consumer<String> done) {
    super(done);
  }

  @Override
  void tick() {
    finish("失败：[BARITONE_UNAVAILABLE] 当前 NeoForge 26.2 版本仅内置 NeoNavigator，未打包 Baritone");
  }

  void interruptedBy(String why) {
    finish("失败：[BARITONE_UNAVAILABLE] 当前 NeoForge 26.2 版本仅内置 NeoNavigator，未打包 Baritone");
  }
}
