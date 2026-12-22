package dynamo.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.core.VectorClock;
import dynamo.core.Version;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StorageTest {
    @TempDir
    Path directory;

    private Storage open() throws IOException {
        return new Storage(directory, "node1", new EventLog("node1", false));
    }

    private static List<Version> put(Storage storage, String key, String value, VectorClock context) {
        return storage.write(key, value.getBytes(), context, UUID.randomUUID().toString()).versions();
    }

    private static String only(Storage storage, String key) {
        List<Version> versions = storage.get(key);
        assertEquals(1, versions.size());
        return new String(versions.get(0).value());
    }

    @Test
    void dataHintsAndIdentitySurviveReopening() throws IOException {
        String actor;
        try (Storage storage = open()) {
            List<Version> first = put(storage, "a", "1", VectorClock.EMPTY);
            put(storage, "a", "2", Version.combinedContext(first));
            storage.addHint("node2", "h", first);
            put(storage, "gone", "x", VectorClock.EMPTY);
            assertTrue(storage.drop("gone", storage.hashOf("gone")));
            actor = storage.actor();
        }
        try (Storage storage = open()) {
            assertEquals("2", only(storage, "a"));
            assertEquals(1, storage.hintsFor("node2").size());
            assertEquals(List.of(), storage.get("gone"));
            assertEquals(actor, storage.actor());
        }
    }

    @Test
    void countersAreNeverReused() throws IOException {
        long before;
        try (Storage storage = open()) {
            before = put(storage, "a", "1", VectorClock.EMPTY).get(0).dot().counter();
        }
        try (Storage storage = open()) {
            assertTrue(put(storage, "b", "1", VectorClock.EMPTY).get(0).dot().counter() > before);
        }
    }

    @Test
    void anUnfinishedLastLineIsDropped() throws IOException {
        try (Storage storage = open()) {
            put(storage, "a", "1", VectorClock.EMPTY);
        }
        Files.writeString(directory.resolve("data.log"), "0badc0de {\"kind\":\"KE", StandardOpenOption.APPEND);
        try (Storage storage = open()) {
            assertEquals("1", only(storage, "a"));
            put(storage, "b", "2", VectorClock.EMPTY);
        }
        try (Storage storage = open()) {
            assertEquals("2", only(storage, "b"));
        }
    }

    @Test
    void aDamagedLogLineIsSkippedAndTheNodeTakesANewName() throws IOException {
        String actor;
        try (Storage storage = open()) {
            put(storage, "a", "1", VectorClock.EMPTY);
            put(storage, "b", "2", VectorClock.EMPTY);
            actor = storage.actor();
        }
        byte[] log = Files.readAllBytes(directory.resolve("data.log"));
        log[20] ^= 1;
        Files.write(directory.resolve("data.log"), log);
        try (Storage storage = open()) {
            assertEquals(List.of(), storage.get("a"));
            assertEquals("2", only(storage, "b"));
            assertNotEquals(actor, storage.actor());
        }
    }

    @Test
    void aCorruptedValueIsTreatedAsMissingEvenAfterARestart() throws IOException {
        List<Version> good;
        try (Storage storage = open()) {
            good = put(storage, "a", "1", VectorClock.EMPTY);
            assertTrue(storage.corrupt("a"));
            assertFalse(storage.corrupt("unknown"));
        }
        try (Storage storage = open()) {
            String actor = storage.actor();
            assertEquals(List.of(), storage.get("a"));
            assertNotEquals(actor, storage.actor());
            storage.apply("a", good);
            assertEquals("1", only(storage, "a"));
        }
    }

    @Test
    void aRepeatedRequestIsNotAppliedTwice() throws IOException {
        try (Storage storage = open()) {
            String request = UUID.randomUUID().toString();
            List<Version> first = storage.write("a", "1".getBytes(), VectorClock.EMPTY, request).versions();
            put(storage, "a", "2", Version.combinedContext(first));
            assertTrue(storage.write("a", "1".getBytes(), VectorClock.EMPTY, request).duplicate());
            assertEquals("2", only(storage, "a"));
        }
    }

    @Test
    void compactionDoesNotRepeatWhenTheLiveDataIsLarge() throws IOException {
        EventLog events = new EventLog("node1", false);
        // Forty keys take far more than the 1000 bytes at which compaction may start.
        try (Storage storage = new Storage(directory, "node1", events, 1000)) {
            for (int i = 0; i < 40; i++) put(storage, "key" + i, "x".repeat(100), VectorClock.EMPTY);
            for (int i = 0; i < 80; i++) put(storage, "new" + i % 2, "y", Version.combinedContext(storage.get("new" + i % 2)));
            long compactions = events.events().stream().filter(e -> e.message().startsWith("Compacted")).count();
            assertTrue(compactions > 0 && compactions < 12, compactions + " compactions for 120 writes");
        }
    }

    @Test
    void compactionKeepsEverything() throws IOException {
        try (Storage storage = new Storage(directory, "node1", new EventLog("node1", false), 20_000)) {
            for (int round = 0; round < 50; round++) {
                for (int key = 0; key < 10; key++) {
                    VectorClock seen = Version.combinedContext(storage.get("k" + key));
                    put(storage, "k" + key, "value " + round, seen);
                }
            }
        }
        assertTrue(Files.size(directory.resolve("data.log")) < 40_000);
        try (Storage storage = open()) {
            for (int key = 0; key < 10; key++) assertEquals("value 49", only(storage, "k" + key));
        }
    }

    @Test
    void manyWritersToOneKeyLoseNothing() throws IOException {
        try (Storage storage = open()) {
            try (ExecutorService writers = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 100; i++) {
                    String value = "v" + i;
                    writers.execute(() -> put(storage, "a", value, VectorClock.EMPTY));
                }
            }
            assertEquals(100, storage.get("a").size());
        }
    }

    @Test
    void aHintIsRemovedOnlyIfUnchanged() throws IOException {
        try (Storage storage = open()) {
            List<Version> first = put(storage, "a", "1", VectorClock.EMPTY);
            storage.addHint("node2", "a", first);
            Storage.Hint delivered = storage.hintsFor("node2").get(0);
            storage.addHint("node2", "a", put(storage, "a", "2", Version.combinedContext(first)));
            storage.removeHint(delivered);
            assertEquals(1, storage.hintsFor("node2").size(), "The newer write still has to be delivered");
            storage.removeHint(storage.hintsFor("node2").get(0));
            assertEquals(0, storage.hintsFor("node2").size());
        }
    }

    @Test
    void aClosedStorageDoesNotAcknowledge() throws IOException {
        Storage storage = open();
        storage.close();
        assertThrows(UncheckedIOException.class, () -> put(storage, "a", "1", VectorClock.EMPTY));
    }
}
