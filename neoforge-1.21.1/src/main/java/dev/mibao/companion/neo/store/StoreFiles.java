package dev.mibao.companion.neo.store;

import com.google.gson.Gson;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.Objects;

final class StoreFiles {
    static final Gson JSON = new Gson();
    private StoreFiles() {}

    static void write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Path tmp = Files.createTempFile(path.getParent(), ".pending-", ".tmp");
        try {
            Files.writeString(tmp, content);
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void backup(Path path) throws IOException {
        long stamp = System.currentTimeMillis();
        while (true) {
            try {
                Files.copy(path, path.resolveSibling(path.getFileName() + ".backup-" + stamp));
                return;
            } catch (FileAlreadyExistsException collision) {
                stamp++;
            }
        }
    }

    static <T> T read(Path path, Class<T> type, T initial) {
        try {
            if (Files.notExists(path)) return initial;
            String source = Files.readString(path);
            try {
                return Objects.requireNonNull(JSON.fromJson(source, type));
            } catch (RuntimeException malformed) {
                backup(path);
                throw new IllegalStateException("Corrupt store preserved: " + path.getFileName(), malformed);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    static void save(Path path, Object value) {
        try {
            write(path, JSON.toJson(value));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
