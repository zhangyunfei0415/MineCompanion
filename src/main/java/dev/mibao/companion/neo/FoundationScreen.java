package dev.mibao.companion.neo;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.network.chat.Component;

final class FoundationScreen extends Screen implements dev.mibao.companion.Panel.ManagedScreen {
    private final Foundation mod;
    private UUID selected;
    private boolean displayedEnabled;

    FoundationScreen(Foundation mod) {
        super(Component.literal("MineCompanion · ATM10 8.6"));
        this.mod = mod;
    }

    private List<PlayerInfo> players() {
        var mc = Minecraft.getInstance();
        var conn = mc.getConnection();
        if (conn == null || mc.player == null) return List.of();
        return conn.getOnlinePlayers().stream().filter(p -> !p.getProfile().id().equals(mc.player.getUUID()))
                .sorted(Comparator.comparing(p -> p.getProfile().name())).toList();
    }

    private void button(String label, int y, boolean active, Runnable action) {
        var b = Button.builder(Component.literal(label), ignored -> action.run())
                .bounds(width / 2 - 105, y, 210, 20).build();
        b.active = active;
        addRenderableWidget(b);
    }

    @Override protected void init() {
        int top = Math.max(30, height / 2 - 64);
        boolean on = mod.harness.enabled();
        displayedEnabled = on;
        button(on ? "暂停 Harness 与接管（F9）" : "启用本机 Harness 与接管", top, true,
                () -> { mod.toggle(); rebuildWidgets(); });
        button("观看模式 · 5 秒（F9 随时结束）", top + 22, on, mod::watch);
        var others = players();
        var entry = others.stream().filter(p -> p.getProfile().id().equals(selected)).findFirst()
                .orElse(others.isEmpty() ? null : others.getFirst());
        selected = entry == null ? null : entry.getProfile().id();
        button(entry == null ? "暂无其他在线玩家" : "选择玩家　" + entry.getProfile().name(),
                top + 44, others.size() > 1, () -> {
                    selected = others.get((others.indexOf(entry) + 1) % others.size()).getProfile().id();
                    rebuildWidgets();
                });
        boolean granted = selected != null && mod.harness.authorizedPlayers().contains(selected);
        button(granted ? "撤销此玩家的 @ 权限" : "允许此玩家 @ 伙伴", top + 66, on && selected != null, () -> {
            if (granted) mod.harness.revoke(selected); else mod.harness.authorize(selected);
            rebuildWidgets();
        });
        button("返回游戏", top + 88, true, this::onClose);
    }

    @Override public void tick() {
        super.tick();
        if (displayedEnabled != mod.harness.enabled()) rebuildWidgets();
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void extractRenderState(GuiGraphicsExtractor g, int x, int y, float partial) {
        super.extractRenderState(g, x, y, partial);
        int top = Math.max(30, height / 2 - 64);
        g.centeredText(font, title, width / 2, top - 19, 0xffffff);
        if (!mod.notice.isEmpty()) g.centeredText(font, mod.notice, width / 2, top + 114, 0xbad7de);
    }
}
