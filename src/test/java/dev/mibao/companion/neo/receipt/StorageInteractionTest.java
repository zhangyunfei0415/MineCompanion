package dev.mibao.companion.neo.receipt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;

class StorageInteractionTest {
    @Test void prefersCurrentEmptyHandAndHandlesStarterBookOrFullHotbar() {
        assertEquals(6, StorageInteraction.emptyHotbarSlot(6, slot -> true));
        assertEquals(2, StorageInteraction.emptyHotbarSlot(0, slot -> slot >= 2));
        assertEquals(-1, StorageInteraction.emptyHotbarSlot(0, slot -> false));
    }
}
