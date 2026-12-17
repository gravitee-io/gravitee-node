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
package io.gravitee.node.opentelemetry.exporter.sender;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.exporter.internal.http.HttpSender;
import io.opentelemetry.exporter.internal.marshal.Marshaler;
import io.opentelemetry.exporter.internal.marshal.Serializer;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.junit5.VertxExtension;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * @author GraviteeSource Team
 */
@ExtendWith(VertxExtension.class)
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class VertxHttpSenderTest {

    @Nested
    class Answer {

        @Test
        void should_answer_with_an_error_when_already_shut_down(Vertx vertx) {
            // Given
            VertxHttpSender sender = sender(vertx, 4318, Duration.ofSeconds(2));
            sender.shutdown().join(5, TimeUnit.SECONDS);

            // When
            CompletableFuture<Integer> answer = send(sender);

            // Then
            assertThat(answer).failsWithin(Duration.ofSeconds(5)).withThrowableOfType(ExecutionException.class);
        }

        @Test
        void should_answer_with_an_error_when_vertx_is_closed() throws Exception {
            // Given
            Vertx closedVertx = Vertx.vertx();
            VertxHttpSender sender = sender(closedVertx, 4318, Duration.ofSeconds(2));
            closedVertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

            // When
            CompletableFuture<Integer> answer = send(sender);

            // Then
            assertThat(answer).failsWithin(Duration.ofSeconds(5)).withThrowableOfType(ExecutionException.class);
        }

        @Test
        void should_answer_with_an_error_when_the_timeout_is_below_one_second(Vertx vertx) throws Exception {
            // Given
            HttpServer silentServer = vertx
                .createHttpServer()
                .requestHandler(HttpServerRequest::pause)
                .listen(0)
                .toCompletionStage()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            VertxHttpSender sender = sender(vertx, silentServer.actualPort(), Duration.ofMillis(200));

            // When
            CompletableFuture<Integer> answer = send(sender);

            // Then
            assertThat(answer).failsWithin(Duration.ofSeconds(10)).withThrowableOfType(ExecutionException.class);
            sender.shutdown();
        }

        @Test
        void should_answer_with_an_error_when_the_collector_cannot_be_reached(Vertx vertx) {
            // Given
            // Non-routable: the connection is neither accepted nor refused
            VertxHttpSender sender = new VertxHttpSender(
                URI.create("http://10.255.255.1:4318"),
                VertxHttpSender.LOGS_PATH,
                false,
                Duration.ofMillis(200),
                Map.of(),
                "application/x-protobuf",
                options -> {},
                vertx
            );

            // When
            CompletableFuture<Integer> answer = send(sender);

            // Then
            assertThat(answer).failsWithin(Duration.ofSeconds(10)).withThrowableOfType(ExecutionException.class);
            sender.shutdown();
        }

        @Test
        void should_answer_with_an_error_when_shut_down_during_a_send(Vertx vertx) throws Exception {
            // Given
            CountDownLatch requestReceived = new CountDownLatch(1);
            HttpServer silentServer = vertx
                .createHttpServer()
                .requestHandler(request -> requestReceived.countDown())
                .listen(0)
                .toCompletionStage()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            VertxHttpSender sender = sender(vertx, silentServer.actualPort(), Duration.ofSeconds(30));
            // More than the connections of the pool: some are still waiting for one
            List<CompletableFuture<Integer>> answers = IntStream.range(0, 10)
                .mapToObj(i -> send(sender))
                .toList();
            assertThat(requestReceived.await(5, TimeUnit.SECONDS)).isTrue();

            // When
            sender.shutdown();

            // Then
            assertThat(answers).allSatisfy(answer ->
                assertThat(answer).failsWithin(Duration.ofSeconds(5)).withThrowableOfType(ExecutionException.class)
            );
        }

        @Test
        void should_connect_again_when_the_collector_comes_back(Vertx vertx) throws Exception {
            // Given
            int port;
            try (ServerSocket socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            VertxHttpSender sender = sender(vertx, port, Duration.ofSeconds(2));

            // When
            CompletableFuture<Integer> answer = send(sender);
            vertx
                .createHttpServer()
                .requestHandler(request -> request.response().end())
                .listen(port)
                .toCompletionStage()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

            // Then
            assertThat(answer).succeedsWithin(Duration.ofSeconds(5)).isEqualTo(200);
            sender.shutdown();
        }

        @Test
        void should_answer_at_once_without_the_value_of_an_invalid_header(Vertx vertx) throws Exception {
            // Given
            HttpServer server = vertx
                .createHttpServer()
                .requestHandler(request -> request.response().end())
                .listen(0)
                .toCompletionStage()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            VertxHttpSender sender = sender(
                vertx,
                server.actualPort(),
                Duration.ofSeconds(30),
                Map.of("Authorization", "made-up-secret\n")
            );

            // When
            // More than the connections of the pool: each one must be given back
            List<CompletableFuture<Integer>> answers = IntStream.range(0, 10)
                .mapToObj(i -> send(sender))
                .toList();

            // Then
            assertThat(answers).allSatisfy(answer ->
                assertThat(answer)
                    .failsWithin(Duration.ofSeconds(5))
                    .withThrowableOfType(ExecutionException.class)
                    .withMessageContaining("Invalid value for the header 'Authorization'")
                    .satisfies(failure -> assertThat(getStackTrace(failure)).doesNotContain("made-up-secret"))
            );
            sender.shutdown();
        }
    }

    @Nested
    class MessageWrittenOnTheCallingThread {

        @Test
        void should_write_the_message_once_on_the_calling_thread_when_asked(Vertx vertx) throws Exception {
            // Given
            List<Buffer> received = new CopyOnWriteArrayList<>();
            HttpServer busyServer = vertx
                .createHttpServer()
                .requestHandler(request ->
                    request.bodyHandler(body -> {
                        received.add(body);
                        request.response().setStatusCode(received.size() < 3 ? 503 : 200).end();
                    })
                )
                .listen(0)
                .toCompletionStage()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            VertxHttpSender sender = new VertxHttpSender(
                URI.create("http://localhost:" + busyServer.actualPort()),
                VertxHttpSender.LOGS_PATH,
                true,
                Duration.ofSeconds(2),
                Map.of(),
                "application/x-protobuf",
                options -> {},
                vertx,
                true
            );
            List<Thread> writers = new CopyOnWriteArrayList<>();

            // When
            CompletableFuture<Integer> answer = send(sender, new RecordingMarshaler(writers));

            // Then
            assertThat(answer).succeedsWithin(Duration.ofSeconds(5)).isEqualTo(200);
            assertThat(writers).containsExactly(Thread.currentThread());
            assertThat(received)
                .hasSize(3)
                .allSatisfy(body -> assertThat(body).isEqualTo(received.getFirst()));
            assertThat(received.getFirst().length()).isPositive();
            sender.shutdown();
        }

        @Test
        void should_answer_with_an_error_when_the_message_cannot_be_written(Vertx vertx) {
            // Given
            VertxHttpSender sender = new VertxHttpSender(
                URI.create("http://localhost:4318"),
                VertxHttpSender.LOGS_PATH,
                false,
                Duration.ofSeconds(2),
                Map.of(),
                "application/x-protobuf",
                options -> {},
                vertx,
                true
            );

            // When
            CompletableFuture<Integer> answer = send(
                sender,
                new Marshaler() {
                    @Override
                    public int getBinarySerializedSize() {
                        return 0;
                    }

                    @Override
                    protected void writeTo(Serializer output) throws IOException {
                        throw new IOException("made-up failure");
                    }
                }
            );

            // Then
            assertThat(answer)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .withMessage("made-up failure");
            sender.shutdown();
        }
    }

    private static String getStackTrace(Throwable failure) {
        StringWriter stackTrace = new StringWriter();
        failure.printStackTrace(new PrintWriter(stackTrace));
        return stackTrace.toString();
    }

    private static VertxHttpSender sender(Vertx vertx, int port, Duration timeout) {
        return sender(vertx, port, timeout, Map.of());
    }

    private static VertxHttpSender sender(Vertx vertx, int port, Duration timeout, Map<String, String> headers) {
        return new VertxHttpSender(
            URI.create("http://localhost:" + port),
            VertxHttpSender.LOGS_PATH,
            false,
            timeout,
            headers,
            "application/x-protobuf",
            options -> {},
            vertx
        );
    }

    private static CompletableFuture<Integer> send(HttpSender sender) {
        return send(sender, new RecordingMarshaler(new CopyOnWriteArrayList<>()));
    }

    private static CompletableFuture<Integer> send(HttpSender sender, Marshaler marshaler) {
        CompletableFuture<Integer> answer = new CompletableFuture<>();
        sender.send(
            marshaler,
            marshaler.getBinarySerializedSize(),
            response -> answer.complete(response.statusCode()),
            answer::completeExceptionally
        );
        return answer;
    }

    /** Writes a made-up message, and records the threads writing it. */
    private static class RecordingMarshaler extends Marshaler {

        private static final byte[] MESSAGE = "made-up".getBytes(StandardCharsets.UTF_8);
        private final List<Thread> writers;

        private RecordingMarshaler(List<Thread> writers) {
            this.writers = writers;
        }

        @Override
        public int getBinarySerializedSize() {
            return MESSAGE.length;
        }

        @Override
        protected void writeTo(Serializer output) throws IOException {
            writers.add(Thread.currentThread());
            output.writeSerializedMessage(MESSAGE, "");
        }
    }
}
