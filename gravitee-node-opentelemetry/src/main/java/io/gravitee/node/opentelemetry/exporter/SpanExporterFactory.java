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
package io.gravitee.node.opentelemetry.exporter;

import io.gravitee.common.service.AbstractService;
import io.gravitee.node.opentelemetry.configuration.CompressionType;
import io.gravitee.node.opentelemetry.configuration.OpenTelemetryConfiguration;
import io.gravitee.node.opentelemetry.configuration.Protocol;
import io.gravitee.node.opentelemetry.exporter.sender.VertxGrpcSender;
import io.gravitee.node.opentelemetry.exporter.sender.VertxHttpSender;
import io.gravitee.node.opentelemetry.exporter.tracing.VertxGrpcSpanExporter;
import io.gravitee.node.opentelemetry.exporter.tracing.VertxHttpSpanExporter;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.exporter.internal.ExporterBuilderUtil;
import io.opentelemetry.exporter.internal.grpc.GrpcExporter;
import io.opentelemetry.exporter.internal.http.HttpExporter;
import io.opentelemetry.exporter.internal.otlp.traces.TraceRequestMarshaler;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.vertx.core.Vertx;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;

/**
 * @author Guillaume LAMIRAND (guillaume.lamirand at graviteesource.com)
 * @author GraviteeSource Team
 * @see <a href="https://github.com/quarkusio/quarkus/blob/main/extensions/opentelemetry/runtime/src/main/java/io/quarkus/opentelemetry/runtime/exporter/otlp/OTelExporterRecorder.java">OTelExporterRecorder.java</a>
 */
@RequiredArgsConstructor
@CustomLog
public class SpanExporterFactory extends AbstractService<SpanExporterFactory> {

    private static final String OTLP_VALUE = "otlp";
    private final OpenTelemetryConfiguration openTelemetryConfiguration;
    private final Vertx vertx;
    private SharedSpanExporter sharedExporter;

    @Override
    public SpanExporterFactory postStop() {
        if (sharedExporter != null) {
            CompletableResultCode completableResultCode = this.sharedExporter.globalShutdown();
            completableResultCode.whenComplete(() -> {
                if (!completableResultCode.isSuccess()) {
                    log.warn("Unable to shutdown underlying span exporter");
                }
            });
        }
        return this;
    }

    public SpanExporter getSpanExporter() {
        if (sharedExporter == null) {
            this.sharedExporter = new SharedSpanExporter(createSpanExporter());
        }
        return this.sharedExporter;
    }

    private SpanExporter createSpanExporter() {
        URI tracesUri = getTracesUri();
        Protocol protocol = getProtocol();
        if (protocol == Protocol.HTTP_PROTOBUF || protocol == Protocol.HTTP) {
            return createHttpSpanExporter(tracesUri, protocol);
        } else {
            return createGrpcSpanExporter(tracesUri);
        }
    }

    private SpanExporter createGrpcSpanExporter(final URI tracesUri) {
        return new VertxGrpcSpanExporter(
            new GrpcExporter<TraceRequestMarshaler>(
                OTLP_VALUE, // use the same as OTel does
                "span", // use the same as OTel does
                new VertxGrpcSender(
                    tracesUri,
                    VertxGrpcSender.GRPC_TRACE_SERVICE_NAME,
                    determineCompression(),
                    openTelemetryConfiguration.getTimeout(),
                    populateTracingExportHttpHeaders(),
                    new OTelHttpClientOptionsConsumer(openTelemetryConfiguration, tracesUri),
                    vertx
                ),
                MeterProvider::noop
            )
        );
    }

    private SpanExporter createHttpSpanExporter(URI baseUri, final Protocol protocol) {
        boolean exportAsJson = protocol == Protocol.HTTP;

        return new VertxHttpSpanExporter(
            new HttpExporter<>(
                OTLP_VALUE, // use the same as OTel does
                "span", // use the same as OTel does
                new VertxHttpSender(
                    baseUri,
                    VertxHttpSender.TRACES_PATH,
                    determineCompression(),
                    openTelemetryConfiguration.getTimeout(),
                    populateTracingExportHttpHeaders(),
                    exportAsJson ? "application/json" : "application/x-protobuf",
                    new OTelHttpClientOptionsConsumer(openTelemetryConfiguration, baseUri),
                    vertx
                ),
                MeterProvider::noop,
                exportAsJson
            )
        );
    }

    private Protocol getProtocol() {
        Protocol protocol = openTelemetryConfiguration.getProtocol();
        if (Protocol.UNKNOWN == protocol) {
            log.warn("OpenTelemetry protocol unsupported, fallback to GRPC.");
            protocol = Protocol.GRPC;
        }
        return protocol;
    }

    private URI getTracesUri() {
        String endpoint = openTelemetryConfiguration.getEndpoint();
        // Replace grpc to http to handle backward compatibilty
        if (endpoint.startsWith("grpc://")) {
            endpoint = endpoint.replace("grpc://", "http://");
        } else if (endpoint.startsWith("grpcs://")) {
            endpoint = endpoint.replace("grpcs://", "https://");
        }
        return ExporterBuilderUtil.validateEndpoint(endpoint);
    }

    private boolean determineCompression() {
        return openTelemetryConfiguration.getCompressionType() == CompressionType.GZIP;
    }

    private Map<String, String> populateTracingExportHttpHeaders() {
        Map<String, String> headersMap = new HashMap<>();

        if (openTelemetryConfiguration.getCustomHeaders() != null) {
            headersMap.putAll(openTelemetryConfiguration.getCustomHeaders());
        }

        return headersMap;
    }
}
