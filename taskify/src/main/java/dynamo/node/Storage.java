package dynamo.node;

import dynamo.core.Json;
import dynamo.core.VectorClock;
import dynamo.core.VectorClock.Dot;
import dynamo.core.Version;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A node's local storage (Dynamo paper, section 5): an append-only log plus an in-memory index.
 *
 * <p>Each log line is a checksum followed by the full new state of one key or hint, so the last
 * line for a key wins. A write returns only after its line is on disk; writes that arrive together
 * share one disk flush.
 */
public final class Storage implements AutoCloseable {
    private static final long COMPACT_AT_BYTES = 64L * 1024 * 1024;
    private static final int COUNTER_BLOCK = 1_000_000;
    private static final int REMEMBERED_REQUESTS = 20;

    /** The current versions of a key, the last requests applied to it, and a hash for anti-entropy. */
    public record KeyRecord(List<Version> versions, List<String> recentRequestIds, String hash) {}

    /** A write held for a node that could not be reached. */
    public record Hint(String targetNode, String key, List<Version> versions, int attempts, long nextAttemptAt) {}

    /** Result of a write coordinated by this node. */
    public record LocalWrite(List<Version> versions, boolean duplicate) {}

    private enum Kind { KEY, DROP_KEY, HINT, DROP_HINT }

    private record Line(Kind kind, String key, String target, List<Version> versions, List<String> requestIds) {}

    private record Meta(String storageId, long counterCeiling) {}

    private record Pending(byte[] bytes, CompletableFuture<Void> done) {}

    private final Path logFile;
    private final Path metaFile;
    private final String nodeId;
    private final EventLog events;
    private long nextCompaction;
    private final ConcurrentHashMap<String, KeyRecord> index = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Map<String, Hint>> hints = new ConcurrentHashMap<>();
    private final Object[] locks = new Object[256];
    private final LinkedBlockingQueue<Pending> queue = new LinkedBlockingQueue<>();
    private final AtomicLong counter = new AtomicLong();
    private volatile Meta meta;
    private volatile boolean open = true;
    private volatile FileChannel log;
    private final Thread writer;

    public Storage(Path directory, String nodeId, EventLog events) throws IOException {
        this(directory, nodeId, events, COMPACT_AT_BYTES);
    }

    Storage(Path directory, String nodeId, EventLog events, long compactAt) throws IOException {
        Files.createDirectories(directory);
        this.logFile = directory.resolve("data.log");
        this.metaFile = directory.resolve("meta.json");
        this.nodeId = nodeId;
        this.events = events;
        this.nextCompaction = compactAt;
        for (int i = 0; i < locks.length; i++) locks[i] = new Object();

        // Skipping ahead to the reserved ceiling means a counter is never reused after a crash.
        Meta old = Files.exists(metaFile) ? Json.read(Files.readAllBytes(metaFile), Meta.class) : new Meta(newId(), 0);
        counter.set(old.counterCeiling());
        saveMeta(new Meta(old.storageId(), old.counterCeiling() + COUNTER_BLOCK));

        boolean damaged = load();
        log = FileChannel.open(logFile, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        if (damaged) startNewIdentity("damaged records were found in the log");
        writer = Thread.ofPlatform().name(nodeId + "-storage").daemon().start(this::writeLoop);
    }

    // ---- Reading ----

    /** Current versions of a key. A key with any damaged version is treated as missing. */
    public List<Version> get(String key) {
        KeyRecord record = index.get(key);
        if (record == null) return List.of();
        if (record.versions().stream().allMatch(Version::isIntact)) return record.versions();
        synchronized (lockFor(key)) {
            return intact(key).versions();
        }
    }

    public Set<String> keys() {
        return index.keySet();
    }

    /** Hash of a key's current versions; equal on two nodes exactly when their versions are equal. */
    public String hashOf(String key) {
        KeyRecord record = index.get(key);
        return record == null ? "" : record.hash();
    }

    /** The name this node uses in vector clocks. */
    public String actor() {
        return nodeId + ":" + meta.storageId();
    }

    // ---- Writing ----

    /** Creates a new version as a descendant of {@code context}, unless this request was already applied. */
    public LocalWrite write(String key, byte[] value, VectorClock context, String requestId) {
        CompletableFuture<Void> saved;
        List<Version> versions;
        synchronized (lockFor(key)) {
            KeyRecord old = intact(key);
            if (old.recentRequestIds().contains(requestId)) return new LocalWrite(old.versions(), true);
            Version version = Version.create(value, context, new Dot(actor(), nextCounter()), requestId,
                    System.currentTimeMillis());
            KeyRecord updated = combine(old, List.of(version));
            versions = updated.versions();
            saved = save(key, updated);
        }
        await(saved);
        return new LocalWrite(versions, false);
    }

    /** Merges versions received from another node. */
    public void apply(String key, Collection<Version> incoming) {
        await(applyLater(key, incoming));
    }

    /** Merges many keys at once, sharing disk flushes. */
    public void applyAll(Map<String, List<Version>> records) {
        List<CompletableFuture<Void>> saves = new ArrayList<>();
        records.forEach((key, versions) -> saves.add(applyLater(key, versions)));
        saves.forEach(Storage::await);
    }

    private CompletableFuture<Void> applyLater(String key, Collection<Version> incoming) {
        for (Version v : incoming) if (!v.isIntact()) throw new IllegalArgumentException("Damaged version received");
        synchronized (lockFor(key)) {
            KeyRecord old = intact(key);
            KeyRecord updated = combine(old, incoming);
            if (updated.hash().equals(old.hash())) {
                // Nothing new, but the existing state may still be on its way to disk.
                return flushMarker();
            }
            return save(key, updated);
        }
    }

    /** Removes a key that now belongs to other nodes, unless it changed since {@code expectedHash}. */
    public boolean drop(String key, String expectedHash) {
        CompletableFuture<Void> saved;
        synchronized (lockFor(key)) {
            if (!hashOf(key).equals(expectedHash)) return false;
            index.remove(key);
            saved = append(new Line(Kind.DROP_KEY, key, null, null, null));
        }
        await(saved);
        return true;
    }

    private static KeyRecord combine(KeyRecord old, Collection<Version> incoming) {
        List<Version> all = new ArrayList<>(old.versions());
        all.addAll(incoming);
        List<Version> versions = Version.reconcile(all);
        List<String> requests = new ArrayList<>(old.recentRequestIds());
        for (Version v : incoming) if (!requests.contains(v.requestId())) requests.add(v.requestId());
        int extra = Math.max(0, requests.size() - REMEMBERED_REQUESTS);
        return new KeyRecord(versions, List.copyOf(requests.subList(extra, requests.size())), hash(versions));
    }

    private CompletableFuture<Void> save(String key, KeyRecord record) {
        index.put(key, record);
        return append(new Line(Kind.KEY, key, null, record.versions(), record.recentRequestIds()));
    }

    /** The key's record, after discarding it if damaged. Call while holding the key's lock. */
    private KeyRecord intact(String key) {
        KeyRecord record = index.get(key);
        if (record == null) return new KeyRecord(List.of(), List.of(), "");
        if (record.versions().stream().allMatch(Version::isIntact)) return record;
        index.remove(key);
        append(new Line(Kind.DROP_KEY, key, null, null, null));
        events.warn("Bad checksum: the local copy of " + key + " is damaged and will be repaired from other replicas");
        startNewIdentity("a damaged copy was discarded");
        return new KeyRecord(List.of(), List.of(), "");
    }

    static String hash(List<Version> versions) {
        StringBuilder text = new StringBuilder();
        for (Version v : versions) {
            text.append(v.dot()).append(v.checksum());
            v.context().entries().forEach((actor, e) -> text.append(actor).append('=').append(e.counter()).append(','));
        }
        return versions.isEmpty() ? "" : dynamo.core.Ring.hash(text.toString()).toString(16);
    }

    // ---- Hints ----

    public void addHint(String target, String key, Collection<Version> incoming) {
        CompletableFuture<Void> saved;
        synchronized (lockFor(key)) {
            Map<String, Hint> forTarget = hints.computeIfAbsent(target, t -> new ConcurrentHashMap<>());
            Hint old = forTarget.get(key);
            List<Version> all = new ArrayList<>(incoming);
            if (old != null) all.addAll(old.versions());
            Hint hint = new Hint(target, key, Version.reconcile(all), 0, 0);
            forTarget.put(key, hint);
            saved = append(new Line(Kind.HINT, key, target, hint.versions(), null));
        }
        await(saved);
    }

    /** Removes a delivered hint, unless newer versions were added to it meanwhile. */
    public void removeHint(Hint delivered) {
        CompletableFuture<Void> saved;
        synchronized (lockFor(delivered.key())) {
            Map<String, Hint> forTarget = hints.getOrDefault(delivered.targetNode(), Map.of());
            Hint current = forTarget.get(delivered.key());
            if (current == null || !hash(current.versions()).equals(hash(delivered.versions()))) return;
            forTarget.remove(delivered.key());
            saved = append(new Line(Kind.DROP_HINT, delivered.key(), delivered.targetNode(), null, null));
        }
        await(saved);
    }

    /** Records a failed delivery. Retry times are not saved: after a restart, hints are retried at once. */
    public void delayHint(Hint hint, long nextAttemptAt) {
        synchronized (lockFor(hint.key())) {
            hints.getOrDefault(hint.targetNode(), Map.of()).computeIfPresent(hint.key(), (key, h) ->
                    new Hint(h.targetNode(), key, h.versions(), h.attempts() + 1, nextAttemptAt));
        }
    }

    public int clearHints(String target) {
        List<Hint> removed = hintsFor(target);
        removed.forEach(this::removeHint);
        return removed.size();
    }

    public Set<String> hintTargets() {
        Set<String> targets = new HashSet<>();
        hints.forEach((target, forTarget) -> { if (!forTarget.isEmpty()) targets.add(target); });
        return targets;
    }

    public List<Hint> hintsFor(String target) {
        return List.copyOf(hints.getOrDefault(target, Map.of()).values());
    }

    /** Versions of a key held here on behalf of other nodes. */
    public List<Version> hintedVersions(String key) {
        List<Version> found = new ArrayList<>();
        for (Map<String, Hint> forTarget : hints.values()) {
            Hint hint = forTarget.get(key);
            if (hint != null) found.addAll(hint.versions());
        }
        return found;
    }

    // ---- Identity ----

    private static String newId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private long nextCounter() {
        long next = counter.incrementAndGet();
        if (next >= meta.counterCeiling()) {
            synchronized (this) {
                if (next >= meta.counterCeiling()) saveMeta(new Meta(meta.storageId(), next + COUNTER_BLOCK));
            }
        }
        return next;
    }

    /**
     * Changes the name used in vector clocks. Needed whenever this node may have lost versions: its old
     * name would wrongly suggest that new writes had seen them.
     */
    public synchronized void startNewIdentity(String reason) {
        saveMeta(new Meta(newId(), meta.counterCeiling()));
        events.info("Now using clock name " + actor() + " because " + reason);
    }

    private void saveMeta(Meta updated) {
        try {
            Path temp = metaFile.resolveSibling("meta.tmp");
            try (FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                out.write(ByteBuffer.wrap(Json.bytes(updated)));
                out.force(true);
            }
            Files.move(temp, metaFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            meta = updated;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---- The log ----

    private Object lockFor(String key) {
        return locks[Math.floorMod(key.hashCode(), locks.length)];
    }

    private static byte[] encode(Line line) {
        byte[] json = Json.bytes(line);
        ByteArrayOutputStream out = new ByteArrayOutputStream(json.length + 10);
        out.writeBytes(String.format("%08x ", Version.crc(json)).getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(json);
        out.write('\n');
        return out.toByteArray();
    }

    private CompletableFuture<Void> append(Line line) {
        return enqueue(encode(line));
    }

    /** Completes once everything queued before it is on disk. */
    private CompletableFuture<Void> flushMarker() {
        return enqueue(new byte[0]);
    }

    private CompletableFuture<Void> enqueue(byte[] bytes) {
        Pending pending = new Pending(bytes, new CompletableFuture<>());
        queue.add(pending);
        if (!open) failAll(new IOException("Storage is closed"));
        return pending.done();
    }

    private void writeLoop() {
        List<Pending> batch = new ArrayList<>();
        while (open) {
            try {
                Pending first = queue.take();
                batch.add(first);
                queue.drainTo(batch, 1000);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                for (Pending p : batch) bytes.writeBytes(p.bytes());
                if (bytes.size() > 0) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes.toByteArray());
                    while (buffer.hasRemaining()) log.write(buffer);
                    log.force(false);
                }
                for (Pending p : batch) p.done().complete(null);
                if (log.size() > nextCompaction) compact();
            } catch (InterruptedException e) {
                break;
            } catch (IOException e) {
                events.warn("Could not write to disk: " + e);
                for (Pending p : batch) p.done().completeExceptionally(e);
            } finally {
                batch.clear();
            }
        }
        failAll(new IOException("Storage is closed"));
    }

    private void failAll(IOException reason) {
        for (Pending p; (p = queue.poll()) != null; ) p.done().completeExceptionally(reason);
    }

    /** Rewrites the log with only the current state, then swaps it in. */
    private void compact() throws IOException {
        Path temp = logFile.resolveSibling("data.tmp");
        try (FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            for (Map.Entry<String, KeyRecord> e : index.entrySet()) {
                write(out, new Line(Kind.KEY, e.getKey(), null, e.getValue().versions(), e.getValue().recentRequestIds()));
            }
            for (Map<String, Hint> forTarget : hints.values()) {
                for (Hint h : forTarget.values()) write(out, new Line(Kind.HINT, h.key(), h.targetNode(), h.versions(), null));
            }
            out.force(true);
        }
        log.close();
        Files.move(temp, logFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        log = FileChannel.open(logFile, StandardOpenOption.APPEND);
        // Wait until the log has doubled. A fixed limit would compact on every write once the live data exceeds it.
        nextCompaction = Math.max(nextCompaction, 2 * log.size());
        events.info("Compacted the log to " + log.size() / 1024 + " KB");
    }

    private static void write(FileChannel out, Line line) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(encode(line));
        while (buffer.hasRemaining()) out.write(buffer);
    }

    /** Replays the log. Returns true if any record other than an unfinished last line was damaged. */
    private boolean load() throws IOException {
        if (!Files.exists(logFile)) return false;
        boolean damaged = false;
        long goodBytes = 0;
        try (var in = new java.io.BufferedInputStream(Files.newInputStream(logFile), 1 << 16)) {
            ByteArrayOutputStream lineBytes = new ByteArrayOutputStream();
            for (int b; (b = in.read()) != -1; ) {
                if (b != '\n') {
                    lineBytes.write(b);
                    continue;
                }
                goodBytes += lineBytes.size() + 1;
                Line line = decode(lineBytes.toByteArray());
                if (line == null) damaged = true;
                else replay(line);
                lineBytes.reset();
            }
        }
        // An unfinished last line was never acknowledged, so it is safe to cut off.
        if (Files.size(logFile) > goodBytes) {
            try (FileChannel file = FileChannel.open(logFile, StandardOpenOption.WRITE)) {
                file.truncate(goodBytes);
            }
        }
        return damaged;
    }

    private static Line decode(byte[] line) {
        try {
            if (line.length < 10) return null;
            long expected = Long.parseLong(new String(line, 0, 8, StandardCharsets.US_ASCII), 16);
            byte[] json = java.util.Arrays.copyOfRange(line, 9, line.length);
            return Version.crc(json) == expected ? Json.read(json, Line.class) : null;
        } catch (IOException | NumberFormatException e) {
            return null;
        }
    }

    private void replay(Line line) {
        switch (line.kind()) {
            case KEY -> index.put(line.key(), new KeyRecord(line.versions(), line.requestIds(), hash(line.versions())));
            case DROP_KEY -> index.remove(line.key());
            case HINT -> hints.computeIfAbsent(line.target(), t -> new ConcurrentHashMap<>())
                    .put(line.key(), new Hint(line.target(), line.key(), line.versions(), 0, 0));
            case DROP_HINT -> hints.getOrDefault(line.target(), new ConcurrentHashMap<>()).remove(line.key());
        }
    }

    // ---- Failure injection ----

    /** Damages the stored bytes without updating their checksum. Returns false if the key is not here. */
    public boolean corrupt(String key) {
        CompletableFuture<Void> saved;
        synchronized (lockFor(key)) {
            KeyRecord record = index.get(key);
            if (record == null) return false;
            List<Version> damaged = new ArrayList<>();
            for (Version v : record.versions()) {
                byte[] bytes = v.value().length == 0 ? new byte[] {1} : v.value().clone();
                bytes[0] ^= 0x55;
                damaged.add(new Version(bytes, v.context(), v.dot(), v.requestId(), v.timestamp(), v.checksum()));
            }
            saved = save(key, new KeyRecord(damaged, record.recentRequestIds(), record.hash()));
        }
        await(saved);
        return true;
    }

    private static void await(CompletableFuture<Void> saved) {
        try {
            saved.join();
        } catch (CompletionException e) {
            throw new UncheckedIOException(new IOException("The write could not be saved", e.getCause()));
        }
    }

    /** Stops at once, like a crash: queued writes fail and are not acknowledged. */
    @Override
    public void close() throws IOException {
        open = false;
        writer.interrupt();
        try {
            writer.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        failAll(new IOException("Storage is closed"));
        log.close();
    }
}
