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

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.gravitee.node.api.opentelemetry.Span;
import io.gravitee.node.api.opentelemetry.Tracer;
import io.gravitee.node.api.opentelemetry.internal.InternalRequest;
import io.gravitee.node.api.opentelemetry.redaction.RedactionConfig;
import io.gravitee.node.api.opentelemetry.redaction.RedactionRule;
import io.gravitee.node.api.opentelemetry.redaction.Redactor;
import io.gravitee.node.opentelemetry.configuration.OpenTelemetryConfiguration;
import io.gravitee.node.opentelemetry.exporter.LogRecordExporterFactory;
import io.gravitee.node.opentelemetry.exporter.SharedSpanExporter;
import io.gravitee.node.opentelemetry.exporter.SpanExporterFactory;
import io.gravitee.node.opentelemetry.tracer.instrumentation.internal.InternalInstrumenterTracerFactory;
import io.gravitee.node.opentelemetry.tracer.noop.NoOpTracer;
import io.gravitee.node.opentelemetry.tracer.vertx.VertxContext;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.testing.logs.TestLogRecordData;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.junit5.VertxExtension;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.env.MockEnvironment;

@ExtendWith(VertxExtension.class)
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class OpenTelemetryFactoryTest {

    private final List<Tracer> startedTracers = new ArrayList<>();
    private InMemorySpanExporter exporter;
    private OpenTelemetryFactory factory;

    @BeforeEach
    void setUp() {
        exporter = InMemorySpanExporter.create();
        factory = factory(true);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (Tracer tracer : startedTracers) {
            tracer.stop();
        }
    }

    @Nested
    class ExportProcessorDecorator {

        @Test
        void should_receive_the_export_processor_and_route_spans_through_what_it_returns(Vertx vertx) throws Exception {
            // Given
            AtomicReference<SpanProcessor> received = new AtomicReference<>();
            List<String> seenByDecorated = new CopyOnWriteArrayList<>();
            Tracer tracer = start(
                createTracer(factory, exportProcessor -> {
                    received.set(exportProcessor);
                    return new RecordingSpanProcessor(exportProcessor, seenByDecorated, new AtomicBoolean());
                })
            );

            // When
            emitSpan(vertx, tracer, "my-span");
            tracer.forceFlush();

            // Then
            assertThat(received.get()).isInstanceOf(BatchSpanProcessor.class);
            assertThat(seenByDecorated).containsExactly("my-span");
            assertThat(exporter.getFinishedSpanItems()).extracting(SpanData::getName).containsExactly("my-span");
        }

        @Test
        void should_redact_the_spans_going_through_the_decorated_processor(Vertx vertx) throws Exception {
            // Given
            List<String> seenByDecorated = new CopyOnWriteArrayList<>();
            Tracer tracer = start(
                createTracer(factory, new RedactionConfig(List.of(new RedactionRule("secret"))), exportProcessor ->
                    new RecordingSpanProcessor(exportProcessor, seenByDecorated, new AtomicBoolean())
                )
            );

            // When
            emitSpan(vertx, tracer, "my-span", Map.of("secret", "s3cr3t"));
            tracer.forceFlush();

            // Then
            assertThat(seenByDecorated).containsExactly("my-span");
            assertThat(exporter.getFinishedSpanItems())
                .singleElement()
                .satisfies(span ->
                    assertThat(span.getAttributes().get(AttributeKey.stringKey("secret"))).isEqualTo(RedactionRule.DEFAULT_REPLACEMENT)
                );
        }

        @Test
        void should_not_export_spans_the_decorated_processor_does_not_forward(Vertx vertx) throws Exception {
            // Given
            Tracer tracer = start(createTracer(factory, DroppingSpanProcessor::new));

            // When
            emitSpan(vertx, tracer, "my-span");
            tracer.forceFlush();

            // Then
            assertThat(exporter.getFinishedSpanItems()).isEmpty();
        }

        @Test
        void should_shut_down_the_decorated_processor_when_the_tracer_stops() throws Exception {
            // Given
            AtomicBoolean shutdown = new AtomicBoolean();
            Tracer tracer = createTracer(factory, exportProcessor ->
                new RecordingSpanProcessor(exportProcessor, new CopyOnWriteArrayList<>(), shutdown)
            );
            tracer.start();

            // When
            tracer.stop();

            // Then
            assertThat(shutdown).isTrue();
        }

        @Test
        void should_reject_a_null_decorator_even_when_traces_are_disabled() {
            // Given
            OpenTelemetryFactory tracesDisabledFactory = factory(false);

            // When / Then
            assertThatThrownBy(() -> createTracer(tracesDisabledFactory, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("exportProcessorDecorator must not be null");
        }

        @Test
        void should_not_call_the_decorator_when_traces_are_disabled() {
            // Given
            OpenTelemetryFactory tracesDisabledFactory = factory(false);
            AtomicBoolean decoratorCalled = new AtomicBoolean();

            // When
            Tracer tracer = createTracer(tracesDisabledFactory, exportProcessor -> {
                decoratorCalled.set(true);
                return exportProcessor;
            });

            // Then
            assertThat(tracer).isInstanceOf(NoOpTracer.class);
            assertThat(decoratorCalled).isFalse();
        }

        @ParameterizedTest
        @MethodSource("failingDecorators")
        void should_shut_down_the_export_processor_when_the_decorator_fails(
            Class<? extends Throwable> expectedFailure,
            String expectedMessage,
            UnaryOperator<SpanProcessor> failingDecorator
        ) {
            // Given
            ShutdownRecordingSpanExporter recordingExporter = new ShutdownRecordingSpanExporter();
            OpenTelemetryFactory recordingFactory = factory(true, recordingExporter);

            // When / Then
            assertThatThrownBy(() -> createTracer(recordingFactory, failingDecorator))
                .isInstanceOf(expectedFailure)
                .hasMessage(expectedMessage);
            await()
                .atMost(5, SECONDS)
                .untilAsserted(() -> assertThat(recordingExporter.shutdown).isTrue());
        }

        @Test
        void should_keep_exporting_from_other_tracers_after_a_decorator_failure(Vertx vertx) throws Exception {
            // Given
            OpenTelemetryFactory sharedExporterFactory = factory(true, new SharedSpanExporter(exporter));
            assertThatThrownBy(() ->
                createTracer(sharedExporterFactory, exportProcessor -> {
                    throw new IllegalStateException("decorator failure");
                })
            ).isInstanceOf(IllegalStateException.class);
            Tracer otherTracer = start(createTracer(sharedExporterFactory, UnaryOperator.identity()));

            // When
            emitSpan(vertx, otherTracer, "my-span");
            otherTracer.forceFlush();

            // Then
            assertThat(exporter.getFinishedSpanItems()).extracting(SpanData::getName).containsExactly("my-span");
        }

        static Stream<Arguments> failingDecorators() {
            UnaryOperator<SpanProcessor> throwingRuntimeException = exportProcessor -> {
                throw new IllegalStateException("decorator failure");
            };
            UnaryOperator<SpanProcessor> throwingError = exportProcessor -> {
                throw new AssertionError("decorator failure");
            };
            UnaryOperator<SpanProcessor> returningNull = exportProcessor -> null;
            return Stream.of(
                Arguments.of(IllegalStateException.class, "decorator failure", throwingRuntimeException),
                Arguments.of(AssertionError.class, "decorator failure", throwingError),
                Arguments.of(NullPointerException.class, "exportProcessorDecorator must not return null", returningNull)
            );
        }
    }

    @Nested
    class RedactionOutsideASpan {

        @Test
        void should_apply_the_rules_of_the_configuration_and_those_of_the_caller() {
            // Given
            OpenTelemetryFactory configuredFactory = factory(
                new MockEnvironment().withProperty("services.opentelemetry.redactionRules[0].attributeNamePattern", "http.request.body")
            );

            // When
            Redactor redactor = configuredFactory.createRedactor(
                new RedactionConfig(List.of(new RedactionRule("http.response.body", "***")))
            );

            // Then
            assertThat(redactor.redact("http.request.body", "made-up")).isEqualTo(RedactionRule.DEFAULT_REPLACEMENT);
            assertThat(redactor.redact("http.response.body", "made-up")).isEqualTo("***");
            assertThat(redactor.redact("http.route", "/made-up")).isEqualTo("/made-up");
        }

        @Test
        void should_apply_the_rules_of_the_configuration_before_those_of_the_caller() {
            // Given
            OpenTelemetryFactory configuredFactory = factory(
                new MockEnvironment().withProperty("services.opentelemetry.redactionRules[0].attributeNamePattern", "http.request.body")
            );

            // When
            Redactor redactor = configuredFactory.createRedactor(
                new RedactionConfig(List.of(new RedactionRule("http.request.body", "***")))
            );

            // Then
            assertThat(redactor.redact("http.request.body", "made-up")).isEqualTo(RedactionRule.DEFAULT_REPLACEMENT);
        }

        @Test
        void should_apply_the_rules_of_the_configuration_when_the_caller_has_none() {
            // Given
            OpenTelemetryFactory configuredFactory = factory(
                new MockEnvironment().withProperty("services.opentelemetry.redactionRules[0].attributeNamePattern", "http.request.body")
            );

            // When
            Redactor redactor = configuredFactory.createRedactor(RedactionConfig.EMPTY);

            // Then
            assertThat(redactor.redact("http.request.body", "made-up")).isEqualTo(RedactionRule.DEFAULT_REPLACEMENT);
        }
    }

    @Test
    void should_create_the_resource_the_spans_carry(Vertx vertx) throws Exception {
        // Given
        OpenTelemetryFactory configuredFactory = factory(
            new MockEnvironment().withProperty("services.opentelemetry.redactionRules[0].attributeNamePattern", "hostname")
        );
        RedactionConfig rules = new RedactionConfig(List.of(new RedactionRule("custom.secret")));
        Map<String, String> attributes = Map.of("custom.secret", "made-up", "custom.public", "visible");
        Tracer tracer = start(
            configuredFactory.createTracer(
                "id",
                "name",
                "namespace",
                "version",
                List.of(new InternalInstrumenterTracerFactory()),
                attributes,
                rules
            )
        );

        // When
        Resource resource = configuredFactory.createResource("id", "name", "namespace", "version", attributes, rules);

        // Then
        emitSpan(vertx, tracer, "my-span");
        tracer.forceFlush();
        assertThat(exporter.getFinishedSpanItems()).singleElement().extracting(SpanData::getResource).isEqualTo(resource);
        assertThat(resource.getAttribute(AttributeKey.stringKey("hostname"))).isEqualTo(RedactionRule.DEFAULT_REPLACEMENT);
        assertThat(resource.getAttribute(AttributeKey.stringKey("custom.secret"))).isEqualTo(RedactionRule.DEFAULT_REPLACEMENT);
        assertThat(resource.getAttribute(AttributeKey.stringKey("custom.public"))).isEqualTo("visible");
        assertThat(resource.getAttribute(AttributeKey.stringKey("service.name"))).isEqualTo("name");
    }

    @Test
    void should_export_spans_unchanged_without_decorator(Vertx vertx) throws Exception {
        // Given
        Tracer tracer = start(
            factory.createTracer(
                "serviceInstanceId",
                "serviceName",
                "serviceNamespace",
                "serviceVersion",
                List.of(new InternalInstrumenterTracerFactory()),
                Map.of(),
                RedactionConfig.EMPTY
            )
        );

        // When
        emitSpan(vertx, tracer, "my-span");
        tracer.forceFlush();

        // Then
        assertThat(exporter.getFinishedSpanItems()).extracting(SpanData::getName).containsExactly("my-span");
    }

    @Test
    void should_export_logs(Vertx vertx) throws Exception {
        // Given
        List<String> received = new CopyOnWriteArrayList<>();
        LogRecordExporter logExporter = logExporter(vertx, received, true);

        // When
        CompletableResultCode result = logExporter
            .export(List.of(TestLogRecordData.builder().setBody("made-up body").build()))
            .join(5, SECONDS);

        // Then
        assertThat(result.isSuccess()).isTrue();
        assertThat(received)
            .singleElement()
            .satisfies(request -> assertThat(request).startsWith("gzip ").contains("made-up body"));
        logExporter.shutdown();
    }

    @Test
    void should_refuse_the_logs_when_traces_are_disabled(Vertx vertx) throws Exception {
        // Given
        List<String> received = new CopyOnWriteArrayList<>();
        LogRecordExporter logExporter = logExporter(vertx, received, false);

        // When
        CompletableResultCode result = logExporter
            .export(List.of(TestLogRecordData.builder().setBody("made-up body").build()))
            .join(5, SECONDS);

        // Then
        assertThat(result.isDone()).isTrue();
        assertThat(result.isSuccess()).isFalse();
        assertThat(received).isEmpty();
        logExporter.shutdown();
    }

    private LogRecordExporter logExporter(Vertx vertx, List<String> received, boolean tracesEnabled) throws Exception {
        HttpServer collector = vertx
            .createHttpServer()
            .requestHandler(request ->
                request.bodyHandler(body -> {
                    received.add(request.getHeader("Content-Encoding") + " " + gunzip(body));
                    request.response().end();
                })
            )
            .listen(0)
            .toCompletionStage()
            .toCompletableFuture()
            .get(5, SECONDS);
        var configuration = OpenTelemetryConfiguration.builder()
            .tracesEnabled(tracesEnabled)
            .environment(new MockEnvironment())
            .logsEndpoint("http://localhost:" + collector.actualPort() + "/v1/logs")
            .compression("gzip")
            .timeout(2_000)
            .build();
        return new OpenTelemetryFactory(
            configuration,
            new InMemorySpanExporterFactory(configuration, exporter),
            new LogRecordExporterFactory(configuration, vertx)
        ).createLogRecordExporter();
    }

    private static String gunzip(Buffer body) {
        try (var content = new GZIPInputStream(new ByteArrayInputStream(body.getBytes()))) {
            return new String(content.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private OpenTelemetryFactory factory(boolean tracesEnabled) {
        return factory(tracesEnabled, exporter);
    }

    private static OpenTelemetryFactory factory(boolean tracesEnabled, SpanExporter spanExporter) {
        var configuration = OpenTelemetryConfiguration.builder().tracesEnabled(tracesEnabled).environment(new MockEnvironment()).build();
        return new OpenTelemetryFactory(configuration, new InMemorySpanExporterFactory(configuration, spanExporter), null);
    }

    private OpenTelemetryFactory factory(MockEnvironment environment) {
        var configuration = OpenTelemetryConfiguration.builder().tracesEnabled(true).environment(environment).build();
        return new OpenTelemetryFactory(configuration, new InMemorySpanExporterFactory(configuration, exporter), null);
    }

    private Tracer start(Tracer tracer) throws Exception {
        tracer.start();
        startedTracers.add(tracer);
        return tracer;
    }

    private static Tracer createTracer(OpenTelemetryFactory factory, UnaryOperator<SpanProcessor> exportProcessorDecorator) {
        return createTracer(factory, RedactionConfig.EMPTY, exportProcessorDecorator);
    }

    private static Tracer createTracer(
        OpenTelemetryFactory factory,
        RedactionConfig redactionConfig,
        UnaryOperator<SpanProcessor> exportProcessorDecorator
    ) {
        return factory.createTracer(
            "serviceInstanceId",
            "serviceName",
            "serviceNamespace",
            "serviceVersion",
            List.of(new InternalInstrumenterTracerFactory()),
            Map.of(),
            redactionConfig,
            exportProcessorDecorator
        );
    }

    private static void emitSpan(Vertx vertx, Tracer tracer, String name) throws InterruptedException {
        emitSpan(vertx, tracer, name, Map.of());
    }

    private static void emitSpan(Vertx vertx, Tracer tracer, String name, Map<String, String> attributes) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        var duplicatedContext = VertxContext.createNewDuplicatedContext(vertx.getOrCreateContext());
        duplicatedContext.runOnContext(v -> {
            try {
                Span span = tracer.startRootSpanFrom(duplicatedContext, new InternalRequest(name, attributes));
                tracer.end(duplicatedContext, span);
            } finally {
                done.countDown();
            }
        });
        if (!done.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Span work did not complete within 5 seconds");
        }
    }

    private static class InMemorySpanExporterFactory extends SpanExporterFactory {

        private final SpanExporter exporter;

        InMemorySpanExporterFactory(OpenTelemetryConfiguration configuration, SpanExporter exporter) {
            super(configuration, null);
            this.exporter = exporter;
        }

        @Override
        public SpanExporter getSpanExporter() {
            return exporter;
        }
    }

    private record RecordingSpanProcessor(SpanProcessor delegate, List<String> ended, AtomicBoolean shutdownCalled) implements
        SpanProcessor {
        @Override
        public void onStart(Context parentContext, ReadWriteSpan span) {
            delegate.onStart(parentContext, span);
        }

        @Override
        public boolean isStartRequired() {
            return delegate.isStartRequired();
        }

        @Override
        public void onEnd(ReadableSpan span) {
            ended.add(span.getName());
            delegate.onEnd(span);
        }

        @Override
        public boolean isEndRequired() {
            return true;
        }

        @Override
        public CompletableResultCode forceFlush() {
            return delegate.forceFlush();
        }

        @Override
        public CompletableResultCode shutdown() {
            shutdownCalled.set(true);
            return delegate.shutdown();
        }
    }

    private static class ShutdownRecordingSpanExporter implements SpanExporter {

        private final AtomicBoolean shutdown = new AtomicBoolean();

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            shutdown.set(true);
            return CompletableResultCode.ofSuccess();
        }
    }

    private record DroppingSpanProcessor(SpanProcessor exportProcessor) implements SpanProcessor {
        @Override
        public void onStart(Context parentContext, ReadWriteSpan span) {}

        @Override
        public boolean isStartRequired() {
            return false;
        }

        @Override
        public void onEnd(ReadableSpan span) {}

        @Override
        public boolean isEndRequired() {
            return true;
        }

        @Override
        public CompletableResultCode shutdown() {
            return exportProcessor.shutdown();
        }
    }
}
