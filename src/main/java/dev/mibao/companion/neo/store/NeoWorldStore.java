package dev.mibao.companion.neo.store;

import dev.mibao.companion.neo.contract.WorkJournalPort.WorkOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.*;
import java.util.*;
import java.util.function.Function;

/** One instance addresses one world. Dimension suffixes share its journal. */
public final class NeoWorldStore {
    public enum Role { OWNER, ADMIN, MEMBER, GUEST }
    public record PacketProof(String fingerprint, long view, int menuId, int stateBefore, int stateAfter,
                              long revisionBefore, long revisionAfter, Map<Integer,Integer> slotDeltas) {}
    public record LogisticsRecord(String id, String workId, String item, int verifiedDelta,
                                  boolean stockCompleted, String driver, long generation, PacketProof proof) {
        public LogisticsRecord(String id, String workId, String item, int verifiedDelta,
                               boolean stockCompleted, String driver, long generation) {
            this(id, workId, item, verifiedDelta, stockCompleted, driver, generation, null);
        }
    }
    public static final class State {
        public Map<String, WorkOrder> orders = new LinkedHashMap<>();
        public Map<String, LogisticsRecord> records = new LinkedHashMap<>();
        public Map<String, String> facts = new LinkedHashMap<>();
        public Map<UUID, Role> members = new LinkedHashMap<>();
        public Set<UUID> revoked = new LinkedHashSet<>();
    }
    private final Path file;
    private final String scope;
    public NeoWorldStore(Path root, String worldScope) {
        scope = canonicalWorldScope(worldScope);
        if (scope.isEmpty()) throw new IllegalArgumentException("World scope required");
        file = root.resolve("world-" + worldHash() + ".json");
    }
    public String scope() { return scope; }
    public String worldHash() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(scope.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    public static String canonicalWorldScope(String scope) {
        return scope == null ? "" : scope.split("\\|", 2)[0].trim();
    }
    public static boolean scopesMatch(String a, String b) {
        String x = canonicalWorldScope(a), y = canonicalWorldScope(b);
        return x.isEmpty() || y.isEmpty() || x.equals(y);
    }
    public <T> T read(Function<State,T> reader) {
        synchronized (StoreFiles.class) { return reader.apply(StoreFiles.read(file, State.class, new State())); }
    }
    public <T> T update(Function<State,T> edit) {
        synchronized (StoreFiles.class) {
            State state = StoreFiles.read(file, State.class, new State());
            T result = edit.apply(state);
            StoreFiles.save(file, state);
            return result;
        }
    }
    public boolean authorize(UUID id, Role role) {
        Objects.requireNonNull(id);
        Objects.requireNonNull(role);
        return update(s -> { s.revoked.remove(id); return s.members.put(id, role) != role; });
    }
    public boolean revoke(UUID id) {
        Objects.requireNonNull(id);
        return update(s -> { s.members.remove(id); return s.revoked.add(id); });
    }
    public void putFact(String key, String value) {
        update(s -> s.facts.put(Objects.requireNonNull(key), Objects.requireNonNull(value)));
    }
}
