package dev.mibao.companion.neo.logistics;

import com.google.gson.*;
import dev.mibao.companion.neo.contract.NeoToolRegistry;
import dev.mibao.companion.neo.contract.WorkJournalPort.WorkOrder;
import dev.mibao.companion.neo.receipt.ContainerTransfer.*;
import dev.mibao.companion.neo.store.NeoWorldStore;
import dev.mibao.companion.neo.store.NeoWorldStore.*;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkJournalTest {
    @TempDir Path root;
    final UUID user = UUID.randomUUID();
    NeoWorldStore store;
    NeoWorkJournalService journal;
    WorkOrder order;
    final String item = "minecraft:stone";
    @BeforeEach void setup() {
        store = new NeoWorldStore(root, "realm|overworld");
        store.authorize(user, Role.MEMBER);
        journal = new NeoWorkJournalService(store);
        order = journal.createOrder("realm", user.toString(), "Alex", "ADMIN", "deliver", item, 8, "API");
        order = journal.claim(order.workId(), "realm", "api-owner", "API");
    }
    WorkOrder receipt(String id, int n, boolean stock) {
        return journal.recordReceipt(new LogisticsRecord(id, order.workId(), item, n, stock,
            order.driver(), order.claimGeneration()));
    }
    WorkOrder finish() {
        return journal.complete(order.workId(), order.claimOwner(), order.claimGeneration(), "COMPLETED", "done");
    }
    @Test void overDeliveryRetainsExactVerifiedTotal() {
        receipt("a", 10, false);
        receipt("a", 10, false);
        var result = finish();
        assertEquals(10, result.deliveredCount());
        assertEquals("PARTIAL", result.state());
        assertEquals(result, finish());
        assertEquals(0, journal.progressOf(order).remaining());
    }
    @Test void missingRecordOverridesEnoughDeliveredAndPartialReplays() {
        receipt("a", 8, false);
        receipt("b", 1, false);
        store.update(s -> s.records.remove("b"));
        var result = finish();
        assertEquals("PARTIAL", result.state());
        assertEquals("COMPLETED", result.requestedOutcome());
        assertEquals(1, journal.progressOf(order).missingOrderCount());
        assertEquals(result, finish());
        assertNull(journal.active("realm"));
    }
    @Test void unprovenDeliveryRejectedAndFailureReplays() {
        assertThrows(IllegalArgumentException.class, () ->
            journal.recordVerifiedDelivery(order.workId(), "realm", "API", 8, "inventory increased"));
        var result = finish();
        assertEquals("FAILED", result.state());
        assertEquals(result, finish());
    }
    @Test void stockCompletionNeedsPositiveStockEvidence() {
        receipt("stock", 0, true);
        assertTrue(journal.progressOf(order).allStockCompleted());
        assertEquals("COMPLETED", finish().state());
    }
    @Test void revokePersistsAndAdminCanCancel() {
        assertEquals("MEMBER", order.role());
        store.revoke(user);
        assertEquals("[PERMISSION_DENIED]", assertThrows(SecurityException.class, this::finish).getMessage());
        assertThrows(SecurityException.class, () -> receipt("a", 1, false));
        assertTrue(store.read(s -> s.records.isEmpty()).booleanValue());
        var admin = UUID.randomUUID();
        store.authorize(admin, Role.ADMIN);
        var result = journal.cancel(order.workId(), admin.toString(), true, "manual");
        assertEquals("CANCELLED", result.state());
        assertEquals(result, journal.cancel(order.workId(), admin.toString(), true, "repeat"));
    }

    /** Packet fixture. Dispatch only stages an edit. A separate simulated server tick publishes it. */
    class Menu implements NeoLogisticsEngine.Menu {
        int view = 1, revision = 1, source = 20, destination, bag, staged;
        boolean atSource = true;
        public boolean armed() { return true; }
        public long epoch() { return 1; }
        void open(boolean sourceChest) { view++; atSource = sourceChest; }
        public JsonObject snapshot() {
            var out = new JsonObject();
            out.addProperty("source", "server_menu_packet");
            out.addProperty("status", "observed");
            out.addProperty("view", view);
            out.addProperty("menu_id", view);
            out.addProperty("slot_count", 27);
            out.addProperty("server_state", revision);
            out.addProperty("sync_revision", revision);
            int count = atSource ? source : destination;
            var items = new JsonArray();
            if (count > 0) {
                var slot = new JsonObject();
                slot.addProperty("slot", 0);
                slot.addProperty("fingerprint", "stone-key");
                slot.addProperty("count", count);
                items.add(slot);
            }
            out.add("items", items);
            return out;
        }
        public Ticket dispatch(Direction d, int slot, int count, String target) {
            assertEquals(item, target);
            assertEquals(atSource ? Direction.TAKE : Direction.DEPOSIT, d);
            assertTrue(atSource ? source >= count : bag >= count);
            staged = atSource ? -count : count;
            return new Ticket(UUID.randomUUID().toString(), d, target, "stone-key", count, epoch(),
                snapshot(), Map.of(0, staged));
        }
        void receive() {
            if (atSource) source += staged;
            else destination += staged;
            bag -= staged;
            staged = 0;
            revision++;
        }
    }
    final Map<String,Function<JsonObject,JsonObject>> handlers = new HashMap<>();
    void register(Menu menu) {
        NeoLogisticsEngine.registerTools(new NeoToolRegistry() {
            public void registerReadOnly(String name, String desc, Function<JsonObject,JsonObject> f) { handlers.put(name,f); }
            public void registerAction(String name, String desc, Function<JsonObject,JsonObject> f) { handlers.put(name,f); }
        }, new NeoLogisticsEngine(journal, () -> "realm", () -> order.driver(), menu));
    }
    void transfer(Menu menu, boolean take, int count) {
        var args = new JsonObject();
        args.addProperty("source_slot", take ? 0 : 27);
        args.addProperty("count", count);
        args.addProperty("work_id", order.workId());
        args.addProperty("claim_generation", order.claimGeneration());
        var dispatched = handlers.get(take ? "storage_take" : "storage_deposit").apply(args);
        assertEquals("pending", dispatched.get("status").getAsString());
        var verify = handlers.get("storage_verify");
        assertEquals("unverified", verify.apply(dispatched).get("status").getAsString());
        menu.receive();
        var verified = verify.apply(dispatched);
        assertEquals("verified", verified.get("status").getAsString());
        assertEquals(verified, verify.apply(dispatched));
    }
    @Test void transferAcrossMenuCloseRestartAndDriverHandoff() {
        Menu menu = new Menu();
        register(menu);
        transfer(menu, true, 8);
        assertEquals(0, journal.progressOf(order).verifiedDelivered());
        menu.open(false);
        transfer(menu, false, 5);
        menu.open(true);
        journal = new NeoWorkJournalService(new NeoWorldStore(root, "realm|nether"));
        var old = order;
        order = journal.claim(old.workId(), "realm", "harness-owner", "HARNESS");
        assertEquals(old.claimGeneration() + 1, order.claimGeneration());
        assertEquals(order, journal.claim(order.workId(), "realm", "harness-owner", "HARNESS"));
        assertEquals("[WORK_CLAIM_SUPERSEDED]", assertThrows(IllegalStateException.class, () ->
            journal.complete(old.workId(), old.claimOwner(), old.claimGeneration(), "COMPLETED", "")).getMessage());
        var progress = journal.progressOf(order);
        assertEquals(5, progress.verifiedDelivered());
        assertEquals(3, progress.remaining());
        register(menu);
        menu.open(false);
        transfer(menu, false, 3);
        var done = finish();
        assertEquals(8, done.deliveredCount());
        assertEquals("COMPLETED", done.state());
        assertEquals(12, menu.source);
        assertEquals(8, menu.destination);
        assertEquals(0, menu.bag);
    }
}
