package dev.mibao.companion.neo.receipt;

import com.google.gson.JsonObject;
import dev.mibao.companion.neo.identity.ItemIdentity;
import dev.mibao.companion.neo.input.InputControl;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.core.HolderLookup;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;

/** Client-thread, single source stack. Counted pickup clicks allow exact partial transfers. */
public final class ContainerTransfer {
    public enum Direction { TAKE, DEPOSIT }
    public record Ticket(String id, Direction direction, String item, String fingerprint,
                         int count, long epoch, JsonObject before, Map<Integer,Integer> changes) {}
    record Placement(int slot, int count) {}
    private ContainerTransfer() {}

    public static Ticket dispatch(Direction direction, int source, int count, String requiredItem) {
        var mc = Minecraft.getInstance();
        if (!InputControl.isArmed() || mc.gameMode == null || !(mc.gui.screen() instanceof ContainerScreen screen)
                || !(mc.player.containerMenu instanceof ChestMenu menu) || screen.getMenu() != menu
                || mc.player.isSpectator()) throw refused("NO_LOCAL_AUTHORITY");
        if (!menu.getCarried().isEmpty()) throw refused("CURSOR_NOT_EMPTY");
        var before = ChestEvidence.snapshot();
        if (!observed(before)) throw refused("AWAITING_SERVER_CONTENT");
        int size = menu.getRowCount() * 9;
        boolean take = direction == Direction.TAKE;
        if (source < 0 || source >= menu.slots.size() || (source < size) != take)
            throw refused("WRONG_SOURCE_SLOT");
        var slot = menu.getSlot(source);
        var stack = slot.getItem();
        var registries = mc.level.registryAccess();
        var key = ItemIdentity.strict(stack, registries).orElseThrow(() -> refused("IDENTITY_UNVERIFIED"));
        if (requiredItem != null && !requiredItem.equals(key.itemId().toString())) throw refused("ITEM_MISMATCH");
        if (count <= 0 || count > stack.getCount() || !slot.mayPickup(mc.player)) throw refused("INVALID_COUNT");

        var placements = plan(menu, direction, stack, count, key, registries);
        var changes = new HashMap<Integer,Integer>();
        if (take) changes.put(source, -count);
        else for (var placement : placements) changes.put(placement.slot(), placement.count());
        var ticket = new Ticket(UUID.randomUUID().toString(), direction, key.itemId().toString(),
            key.fingerprint(), count, InputControl.epoch(), before, Map.copyOf(changes));
        if (!InputControl.beginLease(ticket.epoch(), Set.of(), 500, false)) throw refused("INPUT_LEASE_REFUSED");
        try {
            if (take && count == stack.getCount()) {
                mc.gameMode.handleContainerInput(menu.containerId, source, 0, ContainerInput.QUICK_MOVE, mc.player);
                return ticket;
            }
            click(mc, menu, source, 0);
            for (var p : placements) {
                if (menu.getCarried().getCount() == p.count()) click(mc, menu, p.slot(), 0);
                else for (int n = 0; n < p.count(); n++) click(mc, menu, p.slot(), 1);
            }
            if (!menu.getCarried().isEmpty()) click(mc, menu, source, 0);
        } finally { InputControl.endLease(ticket.epoch()); }
        return ticket;
    }

    private static void click(Minecraft mc, ChestMenu menu, int slot, int button) {
        mc.gameMode.handleContainerInput(menu.containerId, slot, button, ContainerInput.PICKUP, mc.player);
    }
    static List<Placement> plan(ChestMenu menu, Direction direction, ItemStack stack, int count,
                                ItemIdentity.Key key, HolderLookup.Provider registries) {
        int size = menu.getRowCount() * 9;
        boolean take = direction == Direction.TAKE;
        var placements = new ArrayList<Placement>();
        int remaining = count;
        for (int i = take ? size : 0; i < (take ? menu.slots.size() : size) && remaining > 0; i++) {
            var dest = menu.getSlot(i);
            var existing = dest.getItem();
            if (!dest.mayPlace(stack) || !existing.isEmpty()
                    && ItemIdentity.strict(existing, registries).filter(key::equals).isEmpty()) continue;
            int capacity = Math.min(stack.getMaxStackSize(), dest.getMaxStackSize(stack)) - existing.getCount();
            if (capacity <= 0) continue;
            int n = Math.min(remaining, capacity);
            placements.add(new Placement(i, n));
            remaining -= n;
        }
        if (remaining > 0) throw refused(take ? "INVENTORY_FULL" : "STORAGE_FULL");
        return placements;
    }
    private static IllegalStateException refused(String code) { return new IllegalStateException(code); }
    private static boolean observed(JsonObject snapshot) {
        return "observed".equals(snapshot.get("status").getAsString())
            && "server_menu_packet".equals(snapshot.get("source").getAsString());
    }

    public static boolean confirms(Ticket ticket, JsonObject after) {
        var before = ticket.before();
        if (!observed(before) || !observed(after)
                || !before.get("view").equals(after.get("view"))
                || !before.get("menu_id").equals(after.get("menu_id"))
                || before.get("server_state").equals(after.get("server_state"))
                || after.get("sync_revision").getAsLong() <= before.get("sync_revision").getAsLong()) return false;
        var old = slots(before);
        var now = slots(after);
        for (int i = 0; i < before.get("slot_count").getAsInt(); i++) {
            var a = old.get(i);
            var b = now.get(i);
            Integer change = ticket.changes().get(i);
            if (change == null) {
                if (!Objects.equals(a, b)) return false;
                continue;
            }
            if (!matches(a, ticket.fingerprint()) || !matches(b, ticket.fingerprint())
                    || count(b) - count(a) != change) return false;
        }
        return true;
    }
    private static Map<Integer,JsonObject> slots(JsonObject snapshot) {
        var result = new HashMap<Integer,JsonObject>();
        for (var element : snapshot.getAsJsonArray("items")) {
            var slot = element.getAsJsonObject();
            result.put(slot.get("slot").getAsInt(), slot);
        }
        return result;
    }
    private static boolean matches(JsonObject slot, String fingerprint) {
        return slot == null || slot.has("fingerprint") && fingerprint.equals(slot.get("fingerprint").getAsString());
    }
    private static int count(JsonObject slot) { return slot == null ? 0 : slot.get("count").getAsInt(); }
}
