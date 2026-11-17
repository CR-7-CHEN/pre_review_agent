package dev.prreview.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.util.Optional;

public final class JsonStore {
    private final ObjectMapper mapper;

    public JsonStore(ObjectMapper mapper) { this.mapper = mapper; }

    public synchronized <T> Optional<T> read(Path path, Class<T> type) throws IOException {
        if (!Files.exists(path)) return Optional.empty();
        return Optional.of(mapper.readValue(path.toFile(), type));
    }

    public synchronized void write(Path path, Object value) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        Path temporary = Files.createTempFile(path.toAbsolutePath().getParent(), ".state-", ".tmp");
        try {
            mapper.writeValue(temporary.toFile(), value);
            try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }
}
