package dev.mibao.companion.neo.store;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class NeoStoreTest {
    @TempDir Path root;
    NeoSettingsStore settings(NeoWorldStore world) {
        var armed = new AtomicBoolean();
        return new NeoSettingsStore(root, world, armed::get, () -> armed.set(!armed.get()), () -> armed.set(false));
    }
    @Test void configAndBothDocumentsRoundTripWithBackups() throws Exception {
        var world = new NeoWorldStore(root, "local|overworld");
        var s = settings(world);
        s.update(m -> { m.name = "米宝"; m.mentionFollowupSeconds = 42; });
        s.savePersona("first");
        s.savePersona("second");
        s.savePreferences("original");
        s.savePreferences("new");
        var reloaded = settings(world);
        assertEquals("米宝", reloaded.snapshot().name());
        assertEquals(42, reloaded.snapshot().mentionFollowupSeconds());
        assertEquals("second", reloaded.personaText());
        assertEquals("new", reloaded.preferencesText());
        assertEquals("first", backupText("persona.md"));
        assertEquals("original", backupText("preferences.md"));
    }
    String backupText(String name) throws Exception {
        try (var paths = Files.newDirectoryStream(root, name + ".backup-*")) {
            return Files.readString(paths.iterator().next());
        }
    }
    @Test void dialogueSkipsDamagedRowsAndRedactsOnWriteAndRead() throws Exception {
        var w = new NeoWorldStore(root, "world");
        var s = settings(w);
        s.appendDialogue("nether", "user", "before");
        Path file = root.resolve("world-" + w.worldHash() + ".jsonl");
        Files.writeString(file, "truncated{\n{}\n", StandardOpenOption.APPEND);
        s.appendDialogue("nether", "user", "Authorization: Bearer test-credential");
        assertFalse(Files.readString(file).contains("test-credential"));
        Files.writeString(file, "{\"at\":1,\"dimension\":\"end\",\"kind\":\"user\",\"text\":\"api_key=legacy\"}\n",
            StandardOpenOption.APPEND);
        s.appendDialogue("end", "user", "after");
        var history = s.recentDialogue(10);
        assertEquals("", history.error());
        assertEquals(2, history.skippedMalformed());
        assertEquals(List.of("before","[REDACTED]","[REDACTED]","after"),
            history.lines().stream().map(line -> line.text()).toList());
        assertTrue(settings(new NeoWorldStore(root, "world2")).recentDialogue(10).lines().isEmpty());
    }
    @Test void worldIsolationAndCorruptFilePreservation() throws Exception {
        var w = new NeoWorldStore(root, " hello |overworld");
        w.putFact("base", "1,2,3");
        UUID member = UUID.randomUUID();
        w.authorize(member, NeoWorldStore.Role.ADMIN);
        var dimension = new NeoWorldStore(root, "hello|nether");
        assertEquals("1,2,3", dimension.read(s -> s.facts.get("base")));
        assertEquals(NeoWorldStore.Role.ADMIN, dimension.read(s -> s.members.get(member)));
        var other = new NeoWorldStore(root, "other|nether");
        assertTrue(other.read(s -> s.facts.isEmpty() && s.members.isEmpty()).booleanValue());
        String filename = "world-" + w.worldHash() + ".json";
        Files.writeString(root.resolve(filename), "{broken");
        assertThrows(IllegalStateException.class, () -> w.putFact("new", "x"));
        assertEquals("{broken", backupText(filename));
        assertEquals("{broken", Files.readString(root.resolve(filename)));
    }
}
