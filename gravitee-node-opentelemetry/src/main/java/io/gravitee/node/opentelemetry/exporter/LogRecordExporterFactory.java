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

import io.gravitee.node.opentelemetry.configuration.CompressionType;
import io.gravitee.node.opentelemetry.configuration.OpenTelemetryConfiguration;
import io.gravitee.node.opentelemetry.exporter.logs.DisabledLogRecordExporter;
import io.gravitee.node.opentelemetry.exporter.logs.PartialSuccessHttpSender;
import io.gravitee.node.opentelemetry.exporter.logs.VertxHttpLogRecordExporter;
import io.gravitee.node.opentelemetry.exporter.sender.VertxHttpSender;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.exporter.internal.ExporterBuilderUtil;
import io.opentelemetry.exporter.internal.http.HttpExporter;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.vertx.core.Vertx;
import java.net.URI;
import java.util.Map;
import lombok.RequiredArgsConstructor;

/**
 * Creates log exporters that follow the same TLS and proxy settings as the span exporter.
 *
 * @author GraviteeSource Team
 */
@RequiredArgsConstructor
public class LogRecordExporterFactory {

    private final OpenTelemetryConfiguration configuration;
    private final Vertx vertx;

    public LogRecordExporter createLogRecordExporter() {
        if (!configuration.isTracesEnabled()) {
            return new DisabledLogRecordExporter();
        }
        URI logsUri = ExporterBuilderUtil.validateEndpoint(configuration.getLogsEndpoint());
        return new VertxHttpLogRecordExporter(
            new HttpExporter<>(
                "otlp", // use the same as OTel does
                "log", // use the same as OTel does
                new PartialSuccessHttpSender(
                    new VertxHttpSender(
                        logsUri,
                        "", // the endpoint already holds the path of the logs
                        configuration.getCompressionType() == CompressionType.GZIP,
                        configuration.getTimeout(),
                        Map.copyOf(configuration.getCustomHeaders()),
                        "application/x-protobuf",
                        new OTelHttpClientOptionsConsumer(configuration, logsUri),
                        vertx,
                        true
                    )
                ),
                MeterProvider::noop,
                false
            )
        );
    }
}
