package dev.mibao.companion.neo.receipt;

import static org.junit.jupiter.api.Assertions.assertTrue;
import java.lang.reflect.Modifier;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import org.junit.jupiter.api.Test;

class ContainerHookAccessTest {
    @Test void transformedMinecraftClassCanInvokeBothReceiptHandlers() throws Exception {
        // At runtime the caller belongs to ClientPacketListener's package, not the mixin's.
        assertTrue(Modifier.isPublic(ChestEvidence.class.getModifiers()));
        assertTrue(Modifier.isStatic(ChestEvidence.class.getMethod("full", ClientPacketListener.class,
                ClientboundContainerSetContentPacket.class).getModifiers()));
        assertTrue(Modifier.isStatic(ChestEvidence.class.getMethod("slot", ClientPacketListener.class,
                ClientboundContainerSetSlotPacket.class).getModifiers()));
    }
}
