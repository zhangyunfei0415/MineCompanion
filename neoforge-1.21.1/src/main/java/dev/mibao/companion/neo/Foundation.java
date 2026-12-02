package dev.mibao.companion.neo;

import com.mojang.blaze3d.platform.InputConstants;
import dev.mibao.companion.neo.harness.NeoHarness;
import dev.mibao.companion.neo.input.InputControl;
import dev.mibao.companion.neo.receipt.ChestEvidence;
import dev.mibao.companion.neo.receipt.StorageInteraction;
import dev.mibao.companion.neo.ui.NeoHudOverlay;
import dev.mibao.companion.neo.ui.NeoNoticeScreen;
import dev.mibao.companion.neo.ui.NeoWorkbenchScreen;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientChatReceivedEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;

public final class Foundation {
    public static final String BUILD = "atm10-wave1-0.9.0-03";
    private final KeyMapping panel = key("panel", GLFW.GLFW_KEY_F8);
    private final KeyMapping halt = key("stop", GLFW.GLFW_KEY_F9);
    final NeoHarness harness;
    final FoundationRuntime runtime;
    private String scope = "";
    private ClientPacketListener connection;
    private long watchUntil;
    private boolean startWatch;
    String notice = "";

    public Foundation(IEventBus modBus) {
        Path configDir = FMLPaths.CONFIGDIR.get().resolve("logistics-companion");
        harness = new NeoHarness(configDir, BUILD,
                command -> Minecraft.getInstance().execute(command),
                () -> InputControl.stop("Harness emergency stop"));
        runtime = FoundationRuntime.createForClient(
                configDir,
                harness,
                command -> Minecraft.getInstance().execute(command),
                this::toggle,
                this::halt,
                this::watch,
                () -> watchUntil != 0,
                () -> notice,
                () -> scope);
        InputControl.configure(halt, () -> {
            notice = "已暂停接管。";
            watchUntil = 0;
            startWatch = false;
            runtime.onEmergencyStop();
            if (harness.enabled()) harness.stop();
        }, screen -> screen instanceof NeoWorkbenchScreen
                || screen instanceof NeoNoticeScreen
                || screen instanceof FoundationScreen);
        harness.registerReadOnly("chest_receipt", "读取当前原版箱子或木桶的服务端同步槽位", args -> ChestEvidence.snapshot());
        harness.registerInteraction("open_nearby_storage", "空手打开触及范围内可见的原版箱子或木桶", StorageInteraction::open);
        harness.registerInteraction("close_storage", "关闭已打开的原版储物容器", StorageInteraction::close);
        modBus.addListener((RegisterKeyMappingsEvent e) -> { e.register(panel); e.register(halt); });
        NeoForge.EVENT_BUS.addListener(this::tick);
        NeoForge.EVENT_BUS.addListener(this::logout);
        NeoForge.EVENT_BUS.addListener(this::chat);
        NeoForge.EVENT_BUS.addListener(this::renderHud);
    }

    private static KeyMapping key(String name, int code) {
        return new KeyMapping("key.logistics_companion." + name, InputConstants.Type.KEYSYM, code,
                "key.categories.logistics_companion");
    }

    private void updateScope(Minecraft mc) {
        var listener = mc.getConnection();
        if (mc.level == null || mc.player == null || listener == null) {
            if (connection != null) clearWorld();
            return;
        }
        boolean scopeChanged = false;
        if (connection != listener) {
            clearWorld();
            connection = listener;
            var server = mc.getCurrentServer();
            // Singleplayer has no server address on the normal client API. Isolate grants per visit.
            scope = server == null ? "local-session/" + UUID.randomUUID() : "server/" + server.ip;
            scopeChanged = true;
        }
        String dimension = mc.level.dimension().location().toString();
        harness.tick(scope, dimension);
        if (scopeChanged) {
            runtime.bindWorld(scope + "|" + dimension);
        }
        runtime.tick(System.currentTimeMillis(), harness.enabled() ? "ACTIVE" : "POLL_ONLY", mc.isPaused());
    }

    private void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        clearWorld();
    }

    private void clearWorld() {
        InputControl.disconnect();
        runtime.clearWorld();
        harness.tick(null, null);
        ChestEvidence.invalidate();
        connection = null;
        scope = "";
    }

    private void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        updateScope(mc);
        InputControl.tick();
        while (panel.consumeClick()) {
            if (mc.player != null && mc.screen == null) {
                mc.setScreen(new NeoWorkbenchScreen(
                        runtime.settings(),
                        runtime.journal(),
                        runtime.capabilities(),
                        runtime.workbenchHost(),
                        mc.screen));
            }
        }
        while (halt.consumeClick()) halt();
        if (startWatch) {
            startWatch = false;
            if (mc.screen == null && harness.enabled() && InputControl.isArmed())
                watchUntil = System.nanoTime() + 5_000_000_000L;
        }
        if (watchUntil != 0) {
            if (mc.screen != null || !harness.enabled() || System.nanoTime() - watchUntil >= 0
                    || !InputControl.beginLease(InputControl.epoch(), Set.of(), 400, false)) {
                InputControl.endLease(InputControl.epoch());
                watchUntil = 0;
            } else InputControl.setWatching(true);
        }
    }

    void halt() {
        runtime.onEmergencyStop();
        InputControl.stop("local stop");
        if (harness.enabled()) harness.stop();
        notice = "已急停。";
    }

    void toggle() {
        if (harness.enabled()) { halt(); return; }
        updateScope(Minecraft.getInstance());
        if (!InputControl.arm()) { notice = "请先进入世界并聚焦游戏窗口。"; return; }
        try {
            harness.enable();
            notice = "本机 Harness 已启用。";
        } catch (IOException | RuntimeException e) {
            halt();
            notice = "本机 Harness 未能启用，请检查实例配置与目录权限。";
        }
    }

    void watch() {
        if (!harness.enabled() || !InputControl.isArmed()) return;
        Minecraft.getInstance().setScreen(null);
        startWatch = true;
    }

    private void chat(ClientChatReceivedEvent event) {
        var mc = Minecraft.getInstance();
        var conn = mc.getConnection();
        if (!harness.enabled() || conn == null || conn != connection || mc.player == null) return;
        if (event instanceof ClientChatReceivedEvent.Player playerChat) {
            var msg = playerChat.getPlayerChatMessage();
            var sender = event.getSender();
            var info = sender == null ? null : conn.getPlayerInfo(sender);
            var session = info == null ? null : info.getChatSession();
            if (session != null && sender.equals(msg.sender()) && !sender.equals(mc.player.getUUID())
                    && session.sessionId().equals(msg.link().sessionId())
                    && !session.hasExpired() && !msg.hasExpiredClient(Instant.now()) && msg.hasSignature()
                    && msg.verify(session.profilePublicKey().createSignatureValidator())) {
                harness.playerChat(sender, info.getProfile().getName(), msg.signedContent(),
                        mc.player.getGameProfile().getName(),
                        conn.getOnlinePlayers().stream().map(p -> p.getProfile().getName()).toList());
                return;
            }
        }
        harness.systemChat(event.getMessage().getString(), mc.player.getGameProfile().getName());
    }

    private void renderHud(RenderGuiLayerEvent.Post event) {
        if (scope.isBlank()) return;
        NeoHudOverlay.onRenderGuiLayer(
                event,
                runtime.settings(),
                runtime.journal(),
                runtime.hudState(watchUntil != 0, notice));
    }
}
