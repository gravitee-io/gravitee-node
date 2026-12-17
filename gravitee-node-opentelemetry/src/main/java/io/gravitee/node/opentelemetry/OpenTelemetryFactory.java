/*
 * Copyright © 2015 The Gravitee team (http://gravitee.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.gravitee.node.opentelemetry;

import io.gravitee.node.api.opentelemetry.InstrumenterTracerFactory;
import io.gravitee.node.api.opentelemetry.Logger;
import io.gravitee.node.api.opentelemetry.LoggerFactory;
import io.gravitee.node.api.opentelemetry.Tracer;
import io.gravitee.node.api.opentelemetry.TracerFactory;
import io.gravitee.node.api.opentelemetry.redaction.RedactionConfig;
import io.gravitee.node.api.opentelemetry.redaction.Redactor;
import io.gravitee.node.opentelemetry.configuration.OpenTelemetryConfiguration;
import io.gravitee.node.opentelemetry.exporter.LogRecordExporterFactory;
import io.gravitee.node.opentelemetry.exporter.SpanExporterFactory;
import io.gravitee.node.opentelemetry.exporter.redact.RedactSpanExporter;
import io.gravitee.node.opentelemetry.exporter.redact.SpanAttributeRedactor;
import io.gravitee.node.opentelemetry.logger.OpenTelemetryLogger;
import io.gravitee.node.opentelemetry.tracer.OpenTelemetryTracer;
import io.gravitee.node.opentelemetry.tracer.noop.NoOpTracer;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.OpenTelemetrySdkBuilder;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.resources.ResourceBuilder;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.semconv.ResourceAttributes;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;

/**
 * @author Guillaume LAMIRAND (guillaume.lamirand at graviteesource.com)
 * @author GraviteeSource Team
 */
@CustomLog
@RequiredArgsConstructor
public class OpenTelemetryFactory implements TracerFactory, LoggerFactory {

    private static final String DEFAULT_HOST_NAME = "unknown";
    private static final String DEFAULT_IP = "0.0.0.0";
    private static final AttributeKey<String> ATTRIBUTE_KEY_HOSTNAME = AttributeKey.stringKey("hostname");
    private static final AttributeKey<String> ATTRIBUTE_KEY_IP = AttributeKey.stringKey("ip");
    private static final AttributeKey<String> ATTRIBUTE_KEY_SERVICE_NAMESPACE = AttributeKey.stringKey("service.namespace");

    private final OpenTelemetryConfiguration configuration;
    private final SpanExporterFactory spanExporterFactory;
    private final LogRecordExporterFactory logRecordExporterFactory;

    @Override
    public Tracer createTracer(
        final String serviceInstanceId,
        final String serviceName,
        final String serviceNamespace,
        final String serviceVersion,
        final List<InstrumenterTracerFactory> instrumenterTracerFactories
    ) {
        return createTracer(
            serviceInstanceId,
            serviceName,
            serviceNamespace,
            serviceVersion,
            instrumenterTracerFactories,
            null,
            RedactionConfig.EMPTY
        );
    }

    @Override
    public Tracer createTracer(
        final String serviceInstanceId,
        final String serviceName,
        final String serviceNamespace,
        final String serviceVersion,
        final List<InstrumenterTracerFactory> instrumenterTracerFactories,
        final Map<String, String> additionalResourceAttributes
    ) {
        return createTracer(
            serviceInstanceId,
            serviceName,
            serviceNamespace,
            serviceVersion,
            instrumenterTracerFactories,
            additionalResourceAttributes,
            RedactionConfig.EMPTY
        );
    }

    @Override
    public Tracer createTracer(
        final String serviceInstanceId,
        final String serviceName,
        final String serviceNamespace,
        final String serviceVersion,
        final List<InstrumenterTracerFactory> instrumenterTracerFactories,
        final Map<String, String> additionalResourceAttributes,
        final RedactionConfig redactionConfig
    ) {
        return createTracer(
            serviceInstanceId,
            serviceName,
            serviceNamespace,
            serviceVersion,
            instrumenterTracerFactories,
            additionalResourceAttributes,
            redactionConfig,
            UnaryOperator.identity()
        );
    }

    /**
     * Same as {@link #createTracer(String, String, String, String, List, Map, RedactionConfig)}, with a hook on the span
     * processor that exports the spans of this tracer.
     *
     * @param exportProcessorDecorator receives the export processor (a {@link BatchSpanProcessor} on the, possibly
     *     redacting, span exporter) and returns the processor registered on the tracer provider in its place. The returned
     *     processor owns the export processor: it must forward the spans to export and propagate
     *     {@link SpanProcessor#forceFlush()} and {@link SpanProcessor#shutdown()} to it. It receives the spans before
     *     redaction, which only happens in the exporter of the export processor: it must not log them, keep them beyond
     *     the export decision or send them anywhere but the export processor. Not called when traces are disabled: the
     *     method then returns a no-op tracer.
     */
    public Tracer createTracer(
        final String serviceInstanceId,
        final String serviceName,
        final String serviceNamespace,
        final String serviceVersion,
        final List<InstrumenterTracerFactory> instrumenterTracerFactories,
        final Map<String, String> additionalResourceAttributes,
        final RedactionConfig redactionConfig,
        final UnaryOperator<SpanProcessor> exportProcessorDecorator
    ) {
        Objects.requireNonNull(exportProcessorDecorator, "exportProcessorDecorator must not be null");
        if (configuration.isTracesEnabled()) {
            Resource resource = createResource(
                serviceInstanceId,
                serviceName,
                serviceNamespace,
                serviceVersion,
                additionalResourceAttributes
            );

            // YAML rules are the base; any product-supplied rules are merged on top.
            // Products that pass RedactionConfig.EMPTY (or nothing) automatically benefit
            // from operator-configured YAML rules without any code change in APIM or AM.
            RedactionConfig effectiveConfig = effectiveRules(redactionConfig);
            SpanExporter exporter = spanExporterFactory.getSpanExporter();
            if (effectiveConfig.hasRules()) {
                // Create the exporter once and reuse its compiled rules to redact resource
                // attributes (service.instance.id, hostname, ip, …) upfront so the already-clean
                // values are baked into the SdkTracerProvider. Resource attrs live in
                // SpanData.getResource(), not SpanData.getAttributes(), so they are invisible
                // to per-span redaction inside the exporter.
                // @SuppressWarnings: lifecycle is transferred to BatchSpanProcessor below.
                @SuppressWarnings("resource")
                RedactSpanExporter redactExporter = new RedactSpanExporter(exporter, effectiveConfig);
                resource = redactExporter.redactResource(resource);
                exporter = redactExporter;
            }

            BatchSpanProcessor batchProcessor = BatchSpanProcessor.builder(exporter).build();
            SpanProcessor exportProcessor;
            try {
                exportProcessor = Objects.requireNonNull(
                    exportProcessorDecorator.apply(batchProcessor),
                    "exportProcessorDecorator must not return null"
                );
            } catch (RuntimeException | Error e) {
                // Not registered on a tracer provider yet: nothing else would ever stop its worker thread
                batchProcessor.shutdown();
                throw e;
            }
            SdkTracerProvider tracerProvider = SdkTracerProvider.builder().addSpanProcessor(exportProcessor).setResource(resource).build();

            final OpenTelemetrySdkBuilder builder = OpenTelemetrySdk.builder().setPropagators(
                ContextPropagators.create(
                    TextMapPropagator.composite(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance())
                )
            );

            builder.setTracerProvider(tracerProvider);
            OpenTelemetrySdk openTelemetrySdk = builder.build();
            return new OpenTelemetryTracer(openTelemetrySdk, instrumenterTracerFactories);
        } else {
            return new NoOpTracer();
        }
    }

    /** The rules of the configuration first, then the given ones. */
    private RedactionConfig effectiveRules(final RedactionConfig redactionConfig) {
        return configuration.getRedactionConfig().mergeWith(redactionConfig);
    }

    /**
     * Creates a redactor for values exported outside the spans of a tracer, e.g. in a log. It applies the same rules as
     * {@link #createTracer(String, String, String, String, List, Map, RedactionConfig)}: those of the configuration first,
     * then the given ones. A call can take up to one second on the calling thread, which must not be an event loop.
     */
    public Redactor createRedactor(final RedactionConfig redactionConfig) {
        return new SpanAttributeRedactor(effectiveRules(redactionConfig));
    }

    /**
     * Creates the resource the spans of a tracer created with the same arguments carry, redacted with the same rules, for
     * logs that are exported without a {@link Logger}.
     */
    public Resource createResource(
        final String serviceInstanceId,
        final String serviceName,
        final String serviceNamespace,
        final String serviceVersion,
        final Map<String, String> additionalResourceAttributes,
        final RedactionConfig redactionConfig
    ) {
        Resource resource = createResource(serviceInstanceId, serviceName, serviceNamespace, serviceVersion, additionalResourceAttributes);
        return new SpanAttributeRedactor(effectiveRules(redactionConfig)).redactResource(resource);
    }

    /**
     * Creates an exporter sending logs to the logs endpoint of the configuration, over HTTP/protobuf, for callers that need
     * to know what became of each log: the result of {@link LogRecordExporter#export(java.util.Collection)} succeeds once the
     * endpoint has accepted all the logs, and fails when it refused some of them, could not be reached or when the exporter is
     * shut down. When OpenTelemetry is disabled, nothing is sent and every export fails.
     * <p>
     * Unlike {@link #createLogger(String, String, String, String, Map)}, it follows the TLS and proxy settings of the span
     * exporter.
     * <p>
     * <b>The logs are sent as they are</b>: unlike for the spans, the caller must redact them first, see
     * {@link #createRedactor(RedactionConfig)}.
     * <p>
     * The logs are written in memory on the calling thread, which must not be an event loop, then kept until the result is
     * known. Only a few exports run at a time, the others wait for a connection without any limit: the caller must bound
     * the exports it has in progress, in number and in bytes.
     * <p>
     * An export is tried 4 times at most. The timeout of the configuration applies to each attempt, once to connect and once to
     * the answer: with the default one, the result can take about 80 s, plus the wait for a connection.
     * <p>
     * The caller owns the exporter and must shut it down.
     */
    public LogRecordExporter createLogRecordExporter() {
        return logRecordExporterFactory.createLogRecordExporter();
    }

    @Override
    public Logger createLogger(
        final String serviceInstanceId,
        final String serviceName,
        final String serviceNamespace,
        final String serviceVersion,
        final Map<String, String> additionalResourceAttributes
    ) {
        if (!configuration.isTracesEnabled()) {
            return new io.gravitee.node.opentelemetry.logger.noop.NoOpLogger();
        }

        final Resource resource = createResource(
            serviceInstanceId,
            serviceName,
            serviceNamespace,
            serviceVersion,
            additionalResourceAttributes
        );

        final OpenTelemetrySdkBuilder builder = OpenTelemetrySdk.builder().setPropagators(
            ContextPropagators.create(
                TextMapPropagator.composite(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance())
            )
        );

        var exporterBuilder = OtlpHttpLogRecordExporter.builder()
            .setEndpoint(configuration.getLogsEndpoint())
            .setTimeout(configuration.getTimeout())
            .setCompression(configuration.getCompressionType().name().toLowerCase());

        if (configuration.getCustomHeaders() != null) {
            configuration.getCustomHeaders().forEach(exporterBuilder::addHeader);
        }

        SdkLoggerProvider loggerProvider = SdkLoggerProvider.builder()
            .addLogRecordProcessor(BatchLogRecordProcessor.builder(exporterBuilder.build()).build())
            .setResource(resource)
            .build();

        builder.setLoggerProvider(loggerProvider);
        return new OpenTelemetryLogger(builder.build());
    }

    private Resource createResource(
        final String serviceInstanceId,
        final String serviceName,
        final String serviceNameSpace,
        final String serviceVersion,
        final Map<String, String> additionalResourceAttributes
    ) {
        String hostname;
        String ipv4;

        try {
            InetAddress localHost = InetAddress.getLocalHost();
            hostname = localHost.getHostName();
            ipv4 = localHost.getHostAddress();
        } catch (UnknownHostException e) {
            log.warn("Unable to retrieve current host and ip for OpenTelemetry Tracer, fallback to default value");
            hostname = DEFAULT_HOST_NAME;
            ipv4 = DEFAULT_IP;
        }

        ResourceBuilder resourceBuilder = Resource.getDefault()
            .toBuilder()
            .put(ResourceAttributes.SERVICE_INSTANCE_ID, serviceInstanceId)
            .put(ResourceAttributes.SERVICE_NAME, serviceName)
            .put(ATTRIBUTE_KEY_SERVICE_NAMESPACE, serviceNameSpace)
            .put(ResourceAttributes.SERVICE_VERSION, serviceVersion)
            .put(ATTRIBUTE_KEY_IP, ipv4)
            .put(ATTRIBUTE_KEY_HOSTNAME, hostname)
            .putAll(configuration.getExtraAttributes());

        if (additionalResourceAttributes != null) {
            additionalResourceAttributes.forEach(resourceBuilder::put);
        }

        return resourceBuilder.build();
    }
}
