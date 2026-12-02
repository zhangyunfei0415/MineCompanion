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
            var stacks = packet.getItems().stream().map(ItemStack::copy).toList();
            var cursor = packet.getCarriedItem().copy();
            MenuContext.content(packet.getContainerId(), packet.getStateId(), stacks, cursor);
            PlayerEvidence.content(packet.getContainerId(), stacks);
            if (packet.getContainerId() == mc.player.containerMenu.containerId) {
                PlayerEvidence.cursor(cursor);
            }
            InventoryEvidence.content(packet.getContainerId(), stacks, cursor);
        }
    }

    @Inject(method = "handleContainerSetSlot", at = @At("RETURN"), require = 1)
    private void companion$slot(ClientboundContainerSetSlotPacket packet, CallbackInfo ci) {
        ClientPacketListener listener = (ClientPacketListener) (Object) this;
        ChestEvidence.slot(listener, packet);
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isSameThread() && mc.player != null && mc.level != null
                && listener == mc.getConnection()) {
            var stack = packet.getItem().copy();
            MenuContext.slot(packet.getContainerId(), packet.getStateId(), packet.getSlot(), stack);
            PlayerEvidence.slot(packet.getContainerId(), packet.getSlot(), stack);
            InventoryEvidence.slot(packet.getContainerId(), packet.getSlot(), stack);
        }
    }

    @Inject(method = "handleContainerSetData", at = @At("RETURN"), require = 1)
    private void companion$data(ClientboundContainerSetDataPacket packet, CallbackInfo ci) {
        ClientPacketListener listener = (ClientPacketListener) (Object) this;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isSameThread() && mc.player != null && mc.level != null
                && listener == mc.getConnection()) {
            MenuContext.data(packet.getContainerId(), packet.getId(), packet.getValue());
        }
    }
}
