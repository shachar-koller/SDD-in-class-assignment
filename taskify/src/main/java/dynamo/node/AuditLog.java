package dynamo.node;

import dynamo.core.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** An append-only record of operator actions: who did what, when, and what happened. */
public final class AuditLog {
    public record Entry(String time, String user, String action, Object parameters, String result, String recordedBy) {}

    private final Path file;
    private final String recordedBy;
    private final List<Entry> entries = new ArrayList<>();

    public AuditLog(Path file, String recordedBy) throws IOException {
        this.file = file;
        this.recordedBy = recordedBy;
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        if (!Files.exists(file)) return;
        for (String line : Files.readAllLines(file)) {
            try {
                entries.add(Json.MAPPER.readValue(line, Entry.class));
            } catch (IOException e) {
                // A crash can leave an unfinished last line. The other entries are still useful.
            }
        }
    }

    public synchronized void record(String user, String action, Object parameters, String result) {
        Entry entry = new Entry(Instant.now().toString(), user, action, parameters, result, recordedBy);
        entries.add(entry);
        try {
            Files.writeString(file, new String(Json.bytes(entry)) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public synchronized List<Entry> entries() {
        return List.copyOf(entries);
    }
}
