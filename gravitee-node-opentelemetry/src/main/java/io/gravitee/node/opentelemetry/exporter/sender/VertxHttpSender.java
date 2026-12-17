package io.gravitee.node.opentelemetry.exporter.sender;

import static io.gravitee.node.opentelemetry.exporter.OTelExporterUtil.getPort;

import io.opentelemetry.exporter.internal.http.HttpSender;
import io.opentelemetry.exporter.internal.marshal.Marshaler;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.internal.ThrottlingLogger;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.tracing.TracingPolicy;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.GZIPOutputStream;

/**
 * See <a href="https://github.com/quarkusio/quarkus/blob/main/extensions/opentelemetry/runtime/src/main/java/io/quarkus/opentelemetry/runtime/exporter/otlp/sender/VertxHttpSender.java">VertxHttpSender.java</a>
 */
public final class VertxHttpSender implements HttpSender {

    public static final String TRACES_PATH = "/v1/traces";
    public static final String METRICS_PATH = "/v1/metrics";
    public static final String LOGS_PATH = "/v1/logs";

    private static final Logger internalLogger = Logger.getLogger(VertxHttpSender.class.getName());
    private static final ThrottlingLogger logger = new ThrottlingLogger(internalLogger);

    private static final int MAX_ATTEMPTS = 3;

    private final String basePath;
    private final boolean compressionEnabled;
    private final Map<String, String> headers;
    private final String contentType;
    private final HttpClient client;
    private final String signalPath;
    private final boolean encodeOnCallingThread;

    public VertxHttpSender(
        URI baseUri,
        String signalPath,
        boolean compressionEnabled,
        Duration timeout,
        Map<String, String> headersMap,
        String contentType,
        Consumer<HttpClientOptions> clientOptionsCustomizer,
        Vertx vertx
    ) {
        this(baseUri, signalPath, compressionEnabled, timeout, headersMap, contentType, clientOptionsCustomizer, vertx, false);
    }

    /**
     * @param encodeOnCallingThread {@code true} to write and compress a message once, on the thread calling
     *     {@link #send(Marshaler, int, Consumer, Consumer)}, rather than at each attempt on an event loop: for large messages,
     *     sent from a thread that may block
     */
    public VertxHttpSender(
        URI baseUri,
        String signalPath,
        boolean compressionEnabled,
        Duration timeout,
        Map<String, String> headersMap,
        String contentType,
        Consumer<HttpClientOptions> clientOptionsCustomizer,
        Vertx vertx,
        boolean encodeOnCallingThread
    ) {
        this.encodeOnCallingThread = encodeOnCallingThread;
        this.basePath = determineBasePath(baseUri);
        this.signalPath = signalPath;
        this.compressionEnabled = compressionEnabled;
        this.headers = headersMap;
        this.contentType = contentType;
        var httpClientOptions = new HttpClientOptions()
            .setConnectTimeout((int) timeout.toMillis())
            .setIdleTimeoutUnit(TimeUnit.MILLISECONDS)
            .setReadIdleTimeout((int) timeout.toMillis())
            .setDefaultHost(baseUri.getHost())
            .setDefaultPort(getPort(baseUri))
            .setTracingPolicy(TracingPolicy.IGNORE); // needed to avoid tracing the calls from this http client
        clientOptionsCustomizer.accept(httpClientOptions);
        this.client = vertx.createHttpClient(httpClientOptions);
    }

    private final AtomicBoolean isShutdown = new AtomicBoolean();
    private final CompletableResultCode shutdownResult = new CompletableResultCode();

    private static String determineBasePath(URI baseUri) {
        String path = baseUri.getPath();
        if (path.isEmpty() || path.equals("/")) {
            return "";
        }
        if (path.endsWith("/")) {
            // strip ending slash
            path = path.substring(0, path.length() - 1);
        }
        if (!path.startsWith("/")) {
            // prepend leading slash
            path = "/" + path;
        }
        return path;
    }

    @Override
    public void send(Marshaler marshaler, int contentLength, Consumer<Response> onHttpResponseRead, Consumer<Throwable> onError) {
        if (isShutdown.get()) {
            onError.accept(new IllegalStateException("The sender is shut down"));
            return;
        }

        Supplier<Buffer> message = () -> encode(marshaler, contentLength, compressionEnabled);
        if (encodeOnCallingThread) {
            try {
                // Kept until the answer: once compressed, the copy drops the room taken for the uncompressed size
                Buffer encoded = compressionEnabled ? message.get().copy() : message.get();
                message = () -> encoded;
            } catch (RuntimeException e) {
                onError.accept(e);
                return;
            }
        }

        String requestURI = basePath + signalPath;
        var clientRequestSuccessHandler = new ClientRequestSuccessHandler(
            client,
            requestURI,
            headers,
            compressionEnabled,
            contentType,
            message,
            onHttpResponseRead,
            onError,
            1,
            isShutdown::get
        );
        initiateSend(client, requestURI, MAX_ATTEMPTS, clientRequestSuccessHandler, onError, isShutdown::get);
    }

    private static Buffer encode(Marshaler marshaler, int contentLength, boolean compressionEnabled) {
        Buffer buffer = Buffer.buffer(contentLength);
        try (OutputStream os = compressionEnabled ? new GZIPOutputStream(new BufferOutputStream(buffer)) : new BufferOutputStream(buffer)) {
            marshaler.writeBinaryTo(os);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return buffer;
    }

    private static void initiateSend(
        HttpClient client,
        String requestURI,
        int numberOfAttempts,
        Handler<HttpClientRequest> clientRequestSuccessHandler,
        Consumer<Throwable> onError,
        Supplier<Boolean> isShutdown
    ) {
        Uni.createFrom()
            .completionStage(
                new Supplier<CompletionStage<HttpClientRequest>>() {
                    @Override
                    public CompletionStage<HttpClientRequest> get() {
                        return client.request(HttpMethod.POST, requestURI).toCompletionStage();
                    }
                }
            )
            .onFailure(
                new Predicate<Throwable>() {
                    @Override
                    public boolean test(Throwable t) {
                        // Will not retry on shutdown: the caller gets the error
                        return !(t instanceof IllegalStateException || t instanceof RejectedExecutionException || isShutdown.get());
                    }
                }
            )
            .retry()
            .withBackOff(Duration.ofMillis(100))
            .atMost(numberOfAttempts)
            .subscribe()
            .with(
                new Consumer<>() {
                    @Override
                    public void accept(HttpClientRequest request) {
                        clientRequestSuccessHandler.handle(request);
                    }
                },
                onError
            );
    }

    @Override
    public CompletableResultCode shutdown() {
        if (!isShutdown.compareAndSet(false, true)) {
            logger.log(Level.FINE, "Calling shutdown() multiple times.");
            return shutdownResult;
        }

        client
            .close()
            .onSuccess(
                new Handler<>() {
                    @Override
                    public void handle(Void event) {
                        shutdownResult.succeed();
                    }
                }
            )
            .onFailure(
                new Handler<>() {
                    @Override
                    public void handle(Throwable event) {
                        shutdownResult.fail();
                    }
                }
            );
        return shutdownResult;
    }

    private static class ClientRequestSuccessHandler implements Handler<HttpClientRequest> {

        private final HttpClient client;
        private final String requestURI;
        private final Map<String, String> headers;
        private final boolean compressionEnabled;
        private final String contentType;
        private final Supplier<Buffer> message;
        private final Consumer<Response> onHttpResponseRead;
        private final Consumer<Throwable> onError;

        private final int attemptNumber;
        private final Supplier<Boolean> isShutdown;

        public ClientRequestSuccessHandler(
            HttpClient client,
            String requestURI,
            Map<String, String> headers,
            boolean compressionEnabled,
            String contentType,
            Supplier<Buffer> message,
            Consumer<Response> onHttpResponseRead,
            Consumer<Throwable> onError,
            int attemptNumber,
            Supplier<Boolean> isShutdown
        ) {
            this.client = client;
            this.requestURI = requestURI;
            this.headers = headers;
            this.compressionEnabled = compressionEnabled;
            this.contentType = contentType;
            this.message = message;
            this.onHttpResponseRead = onHttpResponseRead;
            this.onError = onError;
            this.attemptNumber = attemptNumber;
            this.isShutdown = isShutdown;
        }

        @Override
        public void handle(HttpClientRequest clientRequest) {
            Buffer buffer;
            try {
                clientRequest.putHeader("Content-Type", contentType);

                buffer = message.get();
                if (compressionEnabled) {
                    clientRequest.putHeader("Content-Encoding", "gzip");
                }

                putCustomHeaders(clientRequest);
            } catch (RuntimeException e) {
                // Thrown from here, it would be dropped: the caller would wait for the timeouts
                clientRequest.reset();
                onError.accept(e);
                return;
            }

            clientRequest
                .response()
                .onComplete(callResult -> {
                    if (callResult.succeeded()) {
                        HttpClientResponse clientResponse = callResult.result();
                        clientResponse
                            .body()
                            .onComplete(bodyResult -> {
                                if (bodyResult.succeeded()) {
                                    if (clientResponse.statusCode() >= 500) {
                                        if (attemptNumber <= MAX_ATTEMPTS && !isShutdown.get()) {
                                            // we should retry for 5xx error as they might be recoverable
                                            initiateSend(
                                                client,
                                                requestURI,
                                                MAX_ATTEMPTS - attemptNumber,
                                                newAttempt(),
                                                onError,
                                                isShutdown
                                            );
                                            return;
                                        }
                                    }
                                    onHttpResponseRead.accept(
                                        new Response() {
                                            @Override
                                            public int statusCode() {
                                                return clientResponse.statusCode();
                                            }

                                            @Override
                                            public String statusMessage() {
                                                return clientResponse.statusMessage();
                                            }

                                            @Override
                                            public byte[] responseBody() {
                                                return bodyResult.result().getBytes();
                                            }
                                        }
                                    );
                                } else {
                                    if (attemptNumber <= MAX_ATTEMPTS && !isShutdown.get()) {
                                        // retry
                                        initiateSend(client, requestURI, MAX_ATTEMPTS - attemptNumber, newAttempt(), onError, isShutdown);
                                    } else {
                                        onError.accept(bodyResult.cause());
                                    }
                                }
                            });
                    } else {
                        if (attemptNumber <= MAX_ATTEMPTS && !isShutdown.get()) {
                            // retry
                            initiateSend(client, requestURI, MAX_ATTEMPTS - attemptNumber, newAttempt(), onError, isShutdown);
                        } else {
                            onError.accept(callResult.cause());
                        }
                    }
                });
            clientRequest.send(buffer);
        }

        private void putCustomHeaders(HttpClientRequest clientRequest) {
            headers.forEach((name, value) -> {
                try {
                    clientRequest.putHeader(name, value);
                } catch (IllegalArgumentException e) {
                    // Without its cause, which holds the value of the header: it may be a credential
                    throw new IllegalArgumentException("Invalid value for the header '" + name + "'");
                }
            });
        }

        public ClientRequestSuccessHandler newAttempt() {
            return new ClientRequestSuccessHandler(
                client,
                requestURI,
                headers,
                compressionEnabled,
                contentType,
                message,
                onHttpResponseRead,
                onError,
                attemptNumber + 1,
                isShutdown
            );
        }
    }
}
