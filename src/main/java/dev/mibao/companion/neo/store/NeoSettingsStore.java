package dev.mibao.companion.neo.store;

import dev.mibao.companion.neo.contract.NeoSettingsPort;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

public final class NeoSettingsStore implements NeoSettingsPort {
    private static final SettingsSnapshot DEFAULTS = new SettingsSnapshot("小勤", "", "", "",
        "HARNESS", "霓虹", "DEEPSEEK", "MOE", true, "MAIN_FIRST", 90, true, false, false, false, "", "", "");
    private final Path root;
    private final Supplier<NeoWorldStore> world;
    private final BooleanSupplier enabled;
    private final Runnable toggle, stop;

    public NeoSettingsStore(Path root, NeoWorldStore world, BooleanSupplier enabled, Runnable toggle, Runnable stop) {
        this(root, () -> Objects.requireNonNull(world), enabled, toggle, stop);
    }
    public NeoSettingsStore(Path root, Supplier<NeoWorldStore> world, BooleanSupplier enabled, Runnable toggle, Runnable stop) {
        this.root = root.toAbsolutePath();
        this.world = Objects.requireNonNull(world);
        this.enabled = Objects.requireNonNull(enabled);
        this.toggle = Objects.requireNonNull(toggle);
        this.stop = Objects.requireNonNull(stop);
    }
    private NeoWorldStore worldStore() { return Objects.requireNonNull(world.get(), "World store unavailable"); }
    public SettingsSnapshot snapshot() {
        synchronized (StoreFiles.class) {
            return StoreFiles.read(root.resolve("config.json"), SettingsSnapshot.class, DEFAULTS);
        }
    }
    public SettingsSnapshot update(Consumer<MutableSettings> mutator) {
        synchronized (StoreFiles.class) {
            var next = new MutableSettings(snapshot());
            mutator.accept(next);
            var result = next.toSnapshot();
            StoreFiles.save(root.resolve("config.json"), result);
            return result;
        }
    }
    private String document(String name) {
        try { return Files.readString(root.resolve(name)); }
        catch (NoSuchFileException absent) { return ""; }
        catch (IOException ex) { throw new UncheckedIOException(ex); }
    }
    private void saveDocument(String name, String text) throws IOException {
        synchronized (StoreFiles.class) {
            var path = root.resolve(name);
            if (Files.exists(path)) StoreFiles.backup(path);
            StoreFiles.write(path, Objects.requireNonNull(text));
        }
    }
    public String personaText() { return document("persona.md"); }
    public void savePersona(String text) throws IOException { saveDocument("persona.md", text); }
    public String preferencesText() { return document("preferences.md"); }
    public void savePreferences(String text) throws IOException { saveDocument("preferences.md", text); }

    private Path dialogue() { return root.resolve("world-" + worldStore().worldHash() + ".jsonl"); }
    private static String redact(String value) {
        return value.matches("(?is).*(authorization|bearer\\s+|api[ _-]?key|sk-[a-z0-9]|password|secret|token).*")
            ? "[REDACTED]" : value;
    }
    private static DialogueLine redact(DialogueLine line) {
        return new DialogueLine(line.at(), redact(line.dimension()), redact(line.kind()), redact(line.text()));
    }
    public void appendDialogue(String dimension, String kind, String text) throws IOException {
        synchronized (StoreFiles.class) {
            Files.createDirectories(root);
            var line = redact(new DialogueLine(System.currentTimeMillis(), dimension, kind, text));
            Files.writeString(dialogue(), StoreFiles.JSON.toJson(line) + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }
    public HistoryView recentDialogue(int limit) {
        synchronized (StoreFiles.class) {
            var lines = new ArrayDeque<DialogueLine>();
            int skipped = 0;
            try (var in = Files.newBufferedReader(dialogue())) {
                for (String row; (row = in.readLine()) != null;) {
                    try {
                        var line = StoreFiles.JSON.fromJson(row, DialogueLine.class);
                        if (line == null || line.at() <= 0) throw new IllegalArgumentException();
                        lines.addLast(redact(line));
                        if (lines.size() > Math.max(limit, 0)) lines.removeFirst();
                    } catch (RuntimeException malformed) { skipped++; }
                }
            } catch (NoSuchFileException absent) {
                return new HistoryView(List.of(), 0, "");
            } catch (IOException ex) {
                return new HistoryView(List.copyOf(lines), skipped, ex.getMessage());
            }
            return new HistoryView(List.copyOf(lines), skipped, "");
        }
    }
    public Set<UUID> authorizedPlayers() { return worldStore().read(s -> Set.copyOf(s.members.keySet())); }
    public boolean authorizePlayer(UUID id) {
        return worldStore().update(s -> {
            s.revoked.remove(id);
            return s.members.putIfAbsent(id, NeoWorldStore.Role.MEMBER) == null;
        });
    }
    public boolean revokePlayer(UUID id) { return worldStore().revoke(id); }
    public boolean harnessEnabled() { return enabled.getAsBoolean(); }
    public void toggleHarness() { toggle.run(); }
    public void emergencyStop() { stop.run(); }
}
