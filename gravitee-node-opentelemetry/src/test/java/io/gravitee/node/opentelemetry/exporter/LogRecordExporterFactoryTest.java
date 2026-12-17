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

import static org.assertj.core.api.Assertions.assertThat;

import io.gravitee.node.opentelemetry.configuration.OpenTelemetryConfiguration;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.testing.logs.TestLogRecordData;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.junit5.VertxExtension;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * @author GraviteeSource Team
 */
@ExtendWith(VertxExtension.class)
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class LogRecordExporterFactoryTest {

    private static final String LOGS_PATH = "/otlp/v1/logs";

    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final List<LogRecordExporter> exporters = new ArrayList<>();
    private Vertx vertx;

    @BeforeEach
    void setUp(Vertx vertx) {
        this.vertx = vertx;
    }

    @AfterEach
    void tearDown() {
        exporters.forEach(LogRecordExporter::shutdown);
    }

    @Nested
    class Answer {

        @Test
        void should_succeed_when_the_collector_accepts_the_log() throws Exception {
            // Given
            int port = collector(200, new HttpServerOptions());
            LogRecordExporter exporter = exporter(
                configuration("http://localhost:" + port).environment(
                    new MockEnvironment().withProperty("services.opentelemetry.exporter.headers[0].X-Made-Up", "value")
                )
            );

            // When
            CompletableResultCode result = export(exporter);

            // Then
            assertThat(result.isDone()).isTrue();
            assertThat(result.isSuccess()).isTrue();
            assertThat(received)
                .singleElement()
                .satisfies(request -> {
                    assertThat(request.uri()).isEqualTo(LOGS_PATH);
                    assertThat(request.contentType()).isEqualTo("application/x-protobuf");
                    assertThat(request.header()).isEqualTo("value");
                    assertThat(request.body()).contains("made-up body");
                });
        }

        @ParameterizedTest
        @ValueSource(ints = { 400, 413, 503 })
        void should_fail_when_the_collector_refuses_the_log(int status) throws Exception {
            // Given
            int port = collector(status, new HttpServerOptions());
            LogRecordExporter exporter = exporter(configuration("http://localhost:" + port));

            // When
            CompletableResultCode result = export(exporter);

            // Then
            assertThat(result.isDone()).isTrue();
            assertThat(result.isSuccess()).isFalse();
        }

        @Test
        void should_fail_when_the_collector_rejects_the_log_in_a_success() throws Exception {
            // Given
            // partial_success { rejected_log_records: 1, error_message: "made-up" }
            byte[] rejection = { 0x0A, 0x0B, 0x08, 0x01, 0x12, 0x07, 'm', 'a', 'd', 'e', '-', 'u', 'p' };
            LogRecordExporter exporter = exporter(configuration("http://localhost:" + collector(Buffer.buffer(rejection))));

            // When
            CompletableResultCode result = export(exporter);

            // Then
            assertThat(result.isDone()).isTrue();
            assertThat(result.isSuccess()).isFalse();
        }

        @ParameterizedTest
        @MethodSource("acceptingAnswers")
        void should_succeed_when_a_success_rejects_nothing(Buffer answer) throws Exception {
            // Given
            LogRecordExporter exporter = exporter(configuration("http://localhost:" + collector(answer)));

            // When
            CompletableResultCode result = export(exporter);

            // Then
            assertThat(result.isSuccess()).isTrue();
        }

        static Stream<Buffer> acceptingAnswers() {
            return Stream.of(
                // partial_success { }
                Buffer.buffer(new byte[] { 0x0A, 0x00 }),
                // partial_success { error_message: "made-up" }: a warning
                Buffer.buffer(new byte[] { 0x0A, 0x09, 0x12, 0x07, 'm', 'a', 'd', 'e', '-', 'u', 'p' }),
                Buffer.buffer("{\"partialSuccess\":{}}"),
                Buffer.buffer("OK")
            );
        }

        @Test
        void should_fail_when_there_is_no_collector() throws Exception {
            // Given
            LogRecordExporter exporter = exporter(configuration("http://localhost:" + freePort()));

            // When
            CompletableResultCode result = export(exporter);

            // Then
            assertThat(result.isDone()).isTrue();
            assertThat(result.isSuccess()).isFalse();
        }

        @Test
        void should_fail_when_the_collector_stays_silent() throws Exception {
            // Given
            int port = vertx
                .createHttpServer()
                .requestHandler(HttpServerRequest::pause)
                .listen(0)
                .toCompletionStage()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS)
                .actualPort();
            LogRecordExporter exporter = exporter(configuration("http://localhost:" + port).timeout(200));

            // When
            CompletableResultCode result = export(exporter);

            // Then
            assertThat(result.isDone()).isTrue();
            assertThat(result.isSuccess()).isFalse();
        }

        @Test
        void should_fail_when_the_exporter_is_shut_down() throws Exception {
            // Given
            LogRecordExporter exporter = exporter(configuration("http://localhost:" + collector(200, new HttpServerOptions())));
            exporter.shutdown().join(5, TimeUnit.SECONDS);

            // When
            CompletableResultCode result = export(exporter);

            // Then
            assertThat(result.isDone()).isTrue();
            assertThat(result.isSuccess()).isFalse();
            assertThat(received).isEmpty();
        }
    }

    @Nested
    class Tls {

        @Test
        void should_send_to_a_collector_whose_certificate_is_trusted() throws Exception {
            // Given
            int port = collector(200, serverTls());
            LogRecordExporter exporter = exporter(
                configuration("https://localhost:" + port)
                    .truststoreType("PKCS12")
                    .truststorePath("src/test/resources/ssl/client-truststore.p12")
                    .truststorePassword("gravitee")
            );

            // When
            CompletableResultCode result = export(exporter);

            // Then
            assertThat(result.isSuccess()).isTrue();
            assertThat(received).hasSize(1);
        }

        @Test
        void should_not_send_to_a_collector_whose_certificate_is_not_trusted() throws Exception {
            // Given
            int port = collector(200, serverTls());
            LogRecordExporter exporter = exporter(configuration("https://localhost:" + port));

            // When
            CompletableResultCode result = export(exporter);

            // Then
            assertThat(result.isDone()).isTrue();
            assertThat(result.isSuccess()).isFalse();
            assertThat(received).isEmpty();
        }

        private static HttpServerOptions serverTls() {
            return new HttpServerOptions()
                .setSsl(true)
                .setKeyCertOptions(
                    new PemKeyCertOptions()
                        .setCertPath("src/test/resources/ssl/server.jaeger.crt")
                        .setKeyPath("src/test/resources/ssl/server.jaeger.key")
                );
        }
    }

    @Test
    void should_send_through_the_configured_proxy() throws Exception {
        // Given
        int proxyPort = collector(200, new HttpServerOptions());
        LogRecordExporter exporter = exporter(
            configuration("http://collector.invalid:4318").proxyEnabled(true).proxyHost("localhost").proxyPort(proxyPort)
        );

        // When
        CompletableResultCode result = export(exporter);

        // Then
        assertThat(result.isSuccess()).isTrue();
        assertThat(received).extracting(Received::uri).containsExactly("http://collector.invalid:4318" + LOGS_PATH);
    }

    private static OpenTelemetryConfiguration.OpenTelemetryConfigurationBuilder configuration(String collector) {
        return OpenTelemetryConfiguration.builder()
            .environment(new MockEnvironment())
            .tracesEnabled(true)
            .logsEndpoint(collector + LOGS_PATH)
            .compression("none")
            .verifyHost(true)
            .timeout(2_000);
    }

    private LogRecordExporter exporter(OpenTelemetryConfiguration.OpenTelemetryConfigurationBuilder configuration) {
        LogRecordExporter exporter = new LogRecordExporterFactory(configuration.build(), vertx).createLogRecordExporter();
        exporters.add(exporter);
        return exporter;
    }

    private static CompletableResultCode export(LogRecordExporter exporter) {
        return exporter.export(List.of(TestLogRecordData.builder().setBody("made-up body").build())).join(10, TimeUnit.SECONDS);
    }

    private int collector(Buffer answer) throws Exception {
        return collector(200, new HttpServerOptions(), answer);
    }

    private int collector(int status, HttpServerOptions options) throws Exception {
        return collector(status, options, Buffer.buffer());
    }

    private int collector(int status, HttpServerOptions options, Buffer answer) throws Exception {
        return vertx
            .createHttpServer(options)
            .requestHandler(request ->
                request.bodyHandler(body -> {
                    received.add(
                        new Received(
                            request.uri(),
                            request.getHeader("Content-Type"),
                            request.getHeader("X-Made-Up"),
                            body.toString(StandardCharsets.UTF_8)
                        )
                    );
                    request.response().setStatusCode(status).end(answer);
                })
            )
            .listen(0)
            .toCompletionStage()
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS)
            .actualPort();
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private record Received(String uri, String contentType, String header, String body) {}
}
