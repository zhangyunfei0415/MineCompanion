package dev.mibao.companion.neo.receiptmixins;

import dev.mibao.companion.InventoryEvidence;
import dev.mibao.companion.MenuContext;
import dev.mibao.companion.PlayerEvidence;
import dev.mibao.companion.neo.receipt.ChestEvidence;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetDataPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.world.inventory.AbstractContainerMenu;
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
            var stacks = packet.getItems().stream().map(ItemStack::copy).toList();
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
            boolean validTarget;
            if (cid == -1 && slot == -1) {
                validTarget = true;
            } else if (cid == -2) {
                validTarget = true;
            } else if (cid == 0) {
                validTarget = mc.player.inventoryMenu != null
                    && mc.player.inventoryMenu.getStateId() == packet.getStateId();
            } else {
                validTarget = mc.player.containerMenu != null
                    && mc.player.containerMenu.containerId == cid
                    && mc.player.containerMenu.getStateId() == packet.getStateId();
            }
            if (!validTarget) {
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
        if (mc != null && mc.isSameThread() && mc.player != null && mc.level != null
                && listener == mc.getConnection()
                && mc.player.containerMenu != null
                && packet.getContainerId() == mc.player.containerMenu.containerId) {
            MenuContext.data(packet.getContainerId(), packet.getId(), packet.getValue());
        }
    }
}
