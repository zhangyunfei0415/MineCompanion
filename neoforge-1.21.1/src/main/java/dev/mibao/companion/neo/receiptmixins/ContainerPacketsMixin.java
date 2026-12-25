package dev.mibao.companion.neo.receiptmixins;

import dev.mibao.companion.InventoryEvidence;
import dev.mibao.companion.MenuContext;
import dev.mibao.companion.ModMenuReceipts;
import dev.mibao.companion.PlayerEvidence;
import dev.mibao.companion.StackSyncMatcher;
import dev.mibao.companion.WorldTimeTracker;
import dev.mibao.companion.neo.receipt.ChestEvidence;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundAwardStatsPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetDataPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
abstract class ContainerPacketsMixin {
    @Inject(method = "handleContainerContent", at = @At("RETURN"), require = 1)
    private void companion$full(ClientboundContainerSetContentPacket packet, CallbackInfo ci) {
        ClientPacketListener listener = (ClientPacketListener) (Object) this;
        ChestEvidence.full(listener, packet);
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isSameThread() && mc.player != null && mc.level != null
                && listener == mc.getConnection()) {
            int cid = packet.getContainerId();
            AbstractContainerMenu targetMenu =
                cid == 0
                    ? mc.player.inventoryMenu
                    : (mc.player.containerMenu != null && mc.player.containerMenu.containerId == cid
                        ? mc.player.containerMenu
                        : null);
            if (targetMenu == null || targetMenu.getStateId() != packet.getStateId()) {
                return;
            }
            // initializeContents writes every slot, the cursor and the state id: verify the real
            // post-state of the bound menu reproduces the packet before registering a receipt.
            var items = packet.getItems();
            if (items.size() > targetMenu.slots.size()
                    || !StackSyncMatcher.appliedMatches(targetMenu.getCarried(), packet.getCarriedItem())) {
                return;
            }
            for (int i = 0; i < items.size(); i++) {
                if (ModMenuReceipts.isFastBenchNoOpResultSlot(targetMenu.getSlot(i))) {
                    continue;
                }
                if (!StackSyncMatcher.appliedMatches(targetMenu.getSlot(i).getItem(), items.get(i))) {
                    return;
                }
            }
            var stacks = items.stream().map(ItemStack::copy).toList();
            var cursor = packet.getCarriedItem().copy();
            MenuContext.content(cid, packet.getStateId(), stacks, cursor);
            PlayerEvidence.content(cid, stacks);
            if (mc.player.containerMenu != null && cid == mc.player.containerMenu.containerId) {
                PlayerEvidence.cursor(cursor);
            }
            InventoryEvidence.content(cid, stacks, cursor);
        }
    }

    @Inject(method = "handleContainerSetSlot", at = @At("RETURN"), require = 1)
    private void companion$slot(ClientboundContainerSetSlotPacket packet, CallbackInfo ci) {
        ClientPacketListener listener = (ClientPacketListener) (Object) this;
        ChestEvidence.slot(listener, packet);
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isSameThread() && mc.player != null && mc.level != null
                && listener == mc.getConnection()) {
            int cid = packet.getContainerId();
            int slot = packet.getSlot();
            if (!companion$slotApplied(mc, cid, slot, packet.getStateId(), packet.getItem())) {
                return;
            }
            var stack = packet.getItem().copy();
            MenuContext.slot(cid, packet.getStateId(), slot, stack);
            PlayerEvidence.slot(cid, slot, stack);
            InventoryEvidence.slot(cid, slot, stack);
        }
    }

    @Inject(method = "handleContainerSetData", at = @At("RETURN"), require = 1)
    private void companion$data(ClientboundContainerSetDataPacket packet, CallbackInfo ci) {
        ClientPacketListener listener = (ClientPacketListener) (Object) this;
        Minecraft mc = Minecraft.getInstance();
        // Vanilla applies set-data only to the active menu with the same container id (ids are >= 0).
        if (mc != null && mc.isSameThread() && mc.player != null && mc.level != null
                && listener == mc.getConnection()
                && mc.player.containerMenu != null
                && packet.getContainerId() >= 0
                && packet.getContainerId() == mc.player.containerMenu.containerId) {
            MenuContext.data(packet.getContainerId(), packet.getId(), packet.getValue());
        }
    }

    @Inject(method = "handleAwardStats", at = @At("RETURN"), require = 1)
    private void companion$stats(ClientboundAwardStatsPacket packet, CallbackInfo ci) {
        ClientPacketListener listener = (ClientPacketListener) (Object) this;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isSameThread() && mc.player != null && mc.level != null
                && listener == mc.getConnection()) {
            WorldTimeTracker.onStatsPacketReceived();
        }
    }

    /**
     * Mirrors vanilla handleContainerSetSlot routing and checks the real post-state:
     * -1 = carried cursor (skipped by vanilla inside the creative screen), -2 = player inventory,
     * otherwise the inventory-menu hotbar or the active menu with a matching container id.
     */
    private static boolean companion$slotApplied(
            Minecraft mc, int cid, int slot, int stateId, ItemStack packetItem) {
        if (cid == -1) {
            return !(mc.screen instanceof CreativeModeInventoryScreen)
                && mc.player.containerMenu != null
                && StackSyncMatcher.appliedMatches(mc.player.containerMenu.getCarried(), packetItem);
        }
        if (cid == -2) {
            var inventory = mc.player.getInventory();
            return slot >= 0
                && slot < inventory.getContainerSize()
                && StackSyncMatcher.appliedMatches(inventory.getItem(slot), packetItem);
        }
        AbstractContainerMenu menu = null;
        boolean creativeNonInventoryTab =
            mc.screen instanceof CreativeModeInventoryScreen creative && !creative.isInventoryOpen();
        if (cid == 0 && InventoryMenu.isHotbarSlot(slot)) {
            menu = mc.player.inventoryMenu;
        } else if (mc.player.containerMenu != null
                && mc.player.containerMenu.containerId == cid
                && (cid != 0 || !creativeNonInventoryTab)) {
            menu = mc.player.containerMenu;
        }
        return menu != null
            && slot >= 0
            && slot < menu.slots.size()
            && menu.getStateId() == stateId
            && StackSyncMatcher.appliedMatches(menu.getSlot(slot).getItem(), packetItem);
    }
}
