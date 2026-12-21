package dev.mibao.companion.neo.receipt;

import com.google.gson.JsonObject;
import dev.mibao.companion.neo.input.InputControl;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** A normal, empty-hand use on the closest visible and reachable vanilla storage block. */
public final class StorageInteraction {
    private static final AtomicLong CORRELATION_SEQ = new AtomicLong();
    private static long pendingUntil;
    private static long pendingEpoch;
    private StorageInteraction() {}

    public static JsonObject open(JsonObject args) {
        var mc = Minecraft.getInstance();
        boolean authorized = InputControl.isArmed() || dev.mibao.companion.Agent.enabled;
        if (!authorized || mc.player == null || mc.level == null || mc.gameMode == null)
            return result("refused", "NO_LOCAL_AUTHORITY");
        if (mc.gui.screen() != null || mc.player.containerMenu != mc.player.inventoryMenu)
            return result("refused", "MENU_ALREADY_OPEN");
        long currentEpoch = InputControl.isArmed() ? InputControl.epoch() : dev.mibao.companion.Agent.epoch;
        if (pendingEpoch == currentEpoch && pendingUntil - System.nanoTime() > 0)
            return result("refused", "AWAIT_OPEN_RESPONSE");
        var inventory = mc.player.getInventory();
        int original = inventory.getSelectedSlot();
        int empty = emptyHotbarSlot(original, slot -> inventory.getItem(slot).isEmpty());
        if (empty < 0 || mc.player.isShiftKeyDown() || mc.player.isSpectator() || mc.player.isUsingItem())
            return result("refused", "NORMAL_EMPTY_HAND_REQUIRED");
        var eye = mc.player.getEyePosition();
        double reach = Math.min(6.0, mc.player.blockInteractionRange());
        var origin = BlockPos.containing(eye);
        int radius = (int) Math.ceil(reach);
        double best = reach * reach;
        BlockHitResult hit = null;
        for (var pos : BlockPos.betweenClosed(origin.offset(-radius,-radius,-radius), origin.offset(radius,radius,radius))) {
            if (!mc.level.hasChunkAt(pos)) continue;
            var block = mc.level.getBlockState(pos).getBlock();
            if (block != Blocks.CHEST && block != Blocks.BARREL) continue;
            for (Direction face : Direction.values()) {
                var aim = Vec3.atCenterOf(pos).relative(face, 0.43);
                if (eye.distanceToSqr(aim) > (reach + 0.25) * (reach + 0.25)) continue;
                var trace = mc.level.clip(new ClipContext(eye, aim, ClipContext.Block.OUTLINE,
                        ClipContext.Fluid.NONE, mc.player));
                double distance = eye.distanceToSqr(trace.getLocation());
                if (trace.getType() == HitResult.Type.BLOCK && trace.getBlockPos().equals(pos) && distance <= best) {
                    best = distance;
                    hit = trace;
                }
            }
        }
        if (hit == null) return result("refused", "NO_REACHABLE_VISIBLE_STORAGE");
        pendingEpoch = InputControl.isArmed() ? InputControl.epoch() : dev.mibao.companion.Agent.epoch;
        pendingUntil = System.nanoTime() + 2_000_000_000L;
        // useItemOn synchronizes the selected slot before sending the interaction. The normal
        // game-mode tick synchronizes the restored selection. Neither path rearranges items.
        inventory.setSelectedSlot(empty);
        try {
            var interaction = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
            if (interaction instanceof net.minecraft.world.InteractionResult.Success succ
                && succ.swingSource() == net.minecraft.world.InteractionResult.SwingSource.CLIENT)
              mc.player.swing(InteractionHand.MAIN_HAND);
        } finally {
            inventory.setSelectedSlot(original);
        }
        return dispatchedOpenResult(
                hit.getBlockPos().getX(), hit.getBlockPos().getY(), hit.getBlockPos().getZ());
    }

    public static JsonObject dispatchedOpenResult(int x, int y, int z) {
        var out = result("dispatched", "AWAIT_CHEST_RECEIPT");
        out.addProperty("x", x);
        out.addProperty("y", y);
        out.addProperty("z", z);
        out.addProperty("next_tool", "chest_receipt");
        out.addProperty("correlation_id", nextCorrelationId("open"));
        out.addProperty("block_position_verified", false);
        return out;
    }

    static int emptyHotbarSlot(int selected, java.util.function.IntPredicate empty) {
        if (empty.test(selected)) return selected;
        for (int slot = 0; slot < 9; slot++) if (empty.test(slot)) return slot;
        return -1;
    }

    public static JsonObject close(JsonObject args) {
        var mc = Minecraft.getInstance();
        boolean authorized = InputControl.isArmed() || dev.mibao.companion.Agent.enabled;
        if (!authorized || mc.player == null || !(mc.gui.screen() instanceof ContainerScreen))
            return result("refused", "NO_OPEN_VANILLA_STORAGE");
        if (!mc.player.containerMenu.getCarried().isEmpty())
            return result("refused", "CURSOR_NOT_EMPTY");
        if (!"observed".equals(ChestEvidence.snapshot().get("status").getAsString()))
            return result("refused", "AWAIT_CHEST_RECEIPT");
        mc.player.closeContainer();
        return dispatchedCloseResult();
    }

    public static JsonObject dispatchedCloseResult() {
        var out = result("dispatched", "CLOSE_REQUESTED");
        out.addProperty("next_tool", "observe");
        out.addProperty("correlation_id", nextCorrelationId("close"));
        out.addProperty("await_world_state", true);
        return out;
    }

    private static String nextCorrelationId(String op) {
        return "storage-" + op + "-" + CORRELATION_SEQ.incrementAndGet();
    }

    private static JsonObject result(String status, String reason) {
        var result = new JsonObject();
        result.addProperty("status", status);
        result.addProperty("reason", reason);
        return result;
    }
}
