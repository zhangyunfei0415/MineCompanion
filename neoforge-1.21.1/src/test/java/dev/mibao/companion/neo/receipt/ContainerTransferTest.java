package dev.mibao.companion.neo.receipt;

import dev.mibao.companion.neo.identity.ItemIdentity;
import net.minecraft.SharedConstants;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ContainerTransferTest {
    @Test void takePreflightRefusesFullBagBeforeChangingAnySlot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = VanillaRegistries.createLookup();
        var menu = ChestMenu.threeRows(1, new Inventory(null));
        var stone = new ItemStack(Items.STONE, 20);
        menu.getSlot(0).set(stone);
        for (int i = 27; i < 63; i++) menu.getSlot(i).set(new ItemStack(Items.STONE, 64));
        var key = ItemIdentity.strict(stone, registries).orElseThrow();
        assertEquals("INVENTORY_FULL", assertThrows(IllegalStateException.class, () ->
            ContainerTransfer.plan(menu, ContainerTransfer.Direction.TAKE, stone, 8, key, registries)).getMessage());
        assertEquals(20, menu.getSlot(0).getItem().getCount());
        for (int i = 27; i < 63; i++) assertEquals(64, menu.getSlot(i).getItem().getCount());
        assertTrue(menu.getCarried().isEmpty());
    }
}
