package dynamo.node;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import java.time.Duration;
import java.util.List;
import java.util.function.LongSupplier;

/** Sends metrics to the OpenTelemetry collector in the background. The store works the same without it. */
public final class Telemetry implements AutoCloseable {
    private static final AttributeKey<String> NODE = AttributeKey.stringKey("node");
    private static final AttributeKey<String> OPERATION = AttributeKey.stringKey("operation");
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("outcome");
    /** Includes the targets from SC-004: 50, 100 and 250 ms. */
    private static final List<Double> LATENCY_BUCKETS =
            List.of(0.001, 0.0025, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5);

    private final String nodeId;
    private final SdkMeterProvider provider;
    private final Meter meter;
    private final LongCounter requests;
    private final DoubleHistogram duration;
    private final LongCounter clientRequests;
    private final LongCounter clientRetries;
    private final LongCounter siblings;
    private final LongCounter repairs;

    /** @param endpoint address of the collector, or null to collect nothing */
    public Telemetry(String nodeId, String endpoint) {
        this.nodeId = nodeId;
        var builder = SdkMeterProvider.builder().setResource(Resource.create(Attributes.of(
                AttributeKey.stringKey("service.name"), "dynamo", AttributeKey.stringKey("service.instance.id"), nodeId)));
        if (endpoint != null && !endpoint.isBlank()) {
            var exporter = OtlpHttpMetricExporter.builder().setEndpoint(endpoint + "/v1/metrics").build();
            builder.registerMetricReader(PeriodicMetricReader.builder(exporter).setInterval(Duration.ofSeconds(5)).build());
        }
        provider = builder.build();
        meter = provider.get("dynamo");
        requests = meter.counterBuilder("dynamo.requests").build();
        duration = meter.histogramBuilder("dynamo.request.duration").setUnit("s")
                .setExplicitBucketBoundariesAdvice(LATENCY_BUCKETS).build();
        clientRequests = meter.counterBuilder("dynamo.client.requests").build();
        clientRetries = meter.counterBuilder("dynamo.client.retries").build();
        siblings = meter.counterBuilder("dynamo.siblings").build();
        repairs = meter.counterBuilder("dynamo.repairs").build();
    }

    public void gauge(String name, LongSupplier value) {
        meter.gaugeBuilder(name).ofLongs()
                .buildWithCallback(m -> m.record(value.getAsLong(), Attributes.of(NODE, nodeId)));
    }

    public void request(String operation, int status, double seconds) {
        String outcome = status == 200 || status == 404 ? "success" : status == 400 ? "invalid" : "failure";
        requests.add(1, Attributes.of(NODE, nodeId, OPERATION, operation, OUTCOME, outcome));
        duration.record(seconds, Attributes.of(NODE, nodeId, OPERATION, operation));
    }

    /** The final result of a client request, after any retries on other nodes. */
    public void clientOutcome(String operation, boolean success, int attempts) {
        clientRequests.add(1, Attributes.of(OPERATION, operation, OUTCOME, success ? "success" : "failure", NODE, nodeId));
        if (attempts > 1) clientRetries.add(attempts - 1, Attributes.of(OPERATION, operation, NODE, nodeId));
    }

    public void siblingsReturned() {
        siblings.add(1, Attributes.of(NODE, nodeId));
    }

    /** @param kind "read" for read repair or "anti_entropy" */
    public void repaired(String kind, long keys) {
        repairs.add(keys, Attributes.of(NODE, nodeId, AttributeKey.stringKey("kind"), kind));
    }

    @Override
    public void close() {
        provider.shutdown();
    }
}
