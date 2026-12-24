package state;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;

/**
 * Atomic JSON persistence for ClauseState so Ctrl+C or crashes never corrupt state.json.
 */
public final class StateStore {

    private final Path statePath;

    public StateStore(Path statePath) {
        this.statePath = statePath.toAbsolutePath().normalize();
    }

    public Path getStatePath() {
        return statePath;
    }

    public synchronized boolean exists() {
        return Files.exists(statePath);
    }

    public synchronized Optional<ClauseState> load() throws IOException {
        if (!Files.exists(statePath)) {
            return Optional.empty();
        }
        String raw = Files.readString(statePath, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(ClauseState.fromJson(raw));
    }

    public synchronized void save(ClauseState state) throws IOException {
        Path parent = statePath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = statePath.resolveSibling(statePath.getFileName().toString() + ".tmp");
        Files.writeString(tmp, state.toJson(), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, statePath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, statePath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public synchronized void deleteIfExists() throws IOException {
        Files.deleteIfExists(statePath);
        Files.deleteIfExists(statePath.resolveSibling(statePath.getFileName().toString() + ".tmp"));
    }
}
