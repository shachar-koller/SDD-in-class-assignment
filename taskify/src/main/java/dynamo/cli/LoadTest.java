package dynamo.cli;

import dynamo.client.DynamoClient;
import dynamo.client.DynamoClient.Result;
import dynamo.client.DynamoClient.Status;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Sends a steady stream of gets and puts, and checks the results against the targets in the spec. */
final class LoadTest {
    private static final int KEYS = 2000;
    private static final int WARM_UP_SECONDS = 15;

    /** @param availabilityOnly skip the speed targets, for runs in which nodes are being killed */
    record Options(int rps, int seconds, int readPercent, int valueBytes, boolean availabilityOnly) {}

    private static final class Results {
        final List<Double> latenciesMs = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger succeeded = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();

        double percentile(double p) {
            List<Double> sorted = new ArrayList<>(latenciesMs);
            Collections.sort(sorted);
            return sorted.isEmpty() ? 0 : sorted.get((int) Math.min(sorted.size() - 1, Math.floor(sorted.size() * p / 100)));
        }

        int total() {
            return succeeded.get() + failed.get();
        }

        double successPercent() {
            return total() == 0 ? 0 : 100.0 * succeeded.get() / total();
        }
    }

    private LoadTest() {}

    /** Returns true if every target was met. */
    static boolean run(DynamoClient client, Options options) throws InterruptedException {
        Random random = new Random(1);
        byte[] value = new byte[options.valueBytes()];
        random.nextBytes(value);
        // Each write continues from the latest known context, as a real client would.
        AtomicReferenceArray<String> contexts = new AtomicReferenceArray<>(KEYS);
        Results reads = new Results();
        Results writes = new Results();
        AtomicInteger retries = new AtomicInteger();

        System.out.println("Preparing " + KEYS + " keys...");
        try (ExecutorService setup = Executors.newFixedThreadPool(32)) {
            for (int i = 0; i < KEYS; i++) {
                int key = i;
                setup.execute(() -> {
                    client.spreadLoad();
                    // The same keys are used in every run, so repeated runs do not fill up the nodes.
                    String name = "load:" + options.valueBytes() + ":" + key;
                    contexts.set(key, client.put(name, value, client.get(name).context()).context());
                });
            }
        }

        // Java speeds up while it runs, so the first seconds say little about normal operation.
        // The rate builds up in steps, because a cold cluster cannot take the full load at once.
        System.out.println("Warming up for " + WARM_UP_SECONDS + " s (not measured)...");
        for (int step = 1; step <= WARM_UP_SECONDS / 3; step++) {
            Options slower = new Options(Math.max(1, options.rps() * step * 3 / WARM_UP_SECONDS), 0, options.readPercent(), options.valueBytes(), true);
            send(client, slower, 3, value, contexts, random, new Results(), new Results(), new AtomicInteger());
        }

        System.out.printf("Sending %d requests/s for %d s (%d%% reads, %d-byte values)...%n",
                options.rps(), options.seconds(), options.readPercent(), options.valueBytes());
        double seconds = send(client, options, options.seconds(), value, contexts, random, reads, writes, retries);
        int total = options.rps() * options.seconds();

        List<Double> all = new ArrayList<>(reads.latenciesMs);
        all.addAll(writes.latenciesMs);
        Results combined = new Results();
        combined.latenciesMs.addAll(all);
        double achieved = total / seconds;
        print("Reads", reads);
        print("Writes", writes);
        System.out.printf("Rate: %.0f requests/s. Retries on other nodes: %d%n%n", achieved, retries.get());

        boolean passed = target("At least 99.99% of reads succeed", reads.successPercent() >= 99.99);
        passed &= target("At least 99.99% of writes succeed", writes.successPercent() >= 99.99);
        if (!options.availabilityOnly()) {
            passed &= target("95% of reads take under 50 ms", reads.percentile(95) < 50);
            passed &= target("95% of writes take under 100 ms", writes.percentile(95) < 100);
            passed &= target("99% of all requests take under 250 ms", combined.percentile(99) < 250);
            passed &= target("The requested rate was sustained", achieved >= options.rps() * 0.98);
            passed &= target("There were no errors", reads.failed.get() + writes.failed.get() == 0);
        }
        return passed;
    }

    /** Sends requests at a steady rate, waits for all answers, and returns the seconds taken. */
    private static double send(DynamoClient client, Options options, int duration, byte[] value,
            AtomicReferenceArray<String> contexts, Random random, Results reads, Results writes, AtomicInteger retries)
            throws InterruptedException {
        long start = System.nanoTime();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < options.rps() * duration; i++) {
                long due = start + (long) (i * 1e9 / options.rps());
                long wait = due - System.nanoTime();
                if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
                int key = random.nextInt(KEYS);
                boolean isRead = random.nextInt(100) < options.readPercent();
                executor.execute(() -> {
                    client.spreadLoad();
                    String name = "load:" + options.valueBytes() + ":" + key;
                    Result result = isRead ? client.get(name) : client.put(name, value, contexts.get(key));
                    // Measured from when the request was due, so a slow cluster cannot hide its delays.
                    double ms = (System.nanoTime() - due) / 1e6;
                    Results target = isRead ? reads : writes;
                    target.latenciesMs.add(ms);
                    // Every key was written during preparation, so "not found" would be a wrong answer.
                    (result.status() == Status.OK ? target.succeeded : target.failed).incrementAndGet();
                    if (result.ok()) contexts.set(key, result.context());
                    retries.addAndGet(result.attempts() - 1);
                });
            }
        }
        return (System.nanoTime() - start) / 1e9;
    }

    private static void print(String name, Results r) {
        System.out.printf("%-6s %d, %.4f%% succeeded (%d failed), p50 %.1f ms, p95 %.1f ms, p99 %.1f ms%n",
                name, r.total(), r.successPercent(), r.failed.get(), r.percentile(50), r.percentile(95), r.percentile(99));
    }

    private static boolean target(String description, boolean met) {
        System.out.println((met ? "PASS  " : "FAIL  ") + description);
        return met;
    }
}
