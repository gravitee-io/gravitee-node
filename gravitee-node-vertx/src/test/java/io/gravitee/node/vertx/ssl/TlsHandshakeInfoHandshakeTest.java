/**
 * Copyright (C) 2015 The Gravitee team (http://gravitee.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.gravitee.node.vertx.ssl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;

import io.gravitee.node.api.configuration.Configuration;
import io.gravitee.node.vertx.client.http.VertxHttpClientFactory;
import io.gravitee.node.vertx.client.ssl.SslOptions;
import io.netty.handler.ssl.OpenSsl;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.rxjava3.core.http.HttpClient;
import io.vertx.rxjava3.core.http.HttpServer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Real Vert.x servers and clients built with {@link SslEngineOptionsFactory}: both ends must find the
 * {@link TlsHandshakeInfo} of the handshake on their session, whatever the engine and with or without SNI.
 */
@ExtendWith(MockitoExtension.class)
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TlsHandshakeInfoHandshakeTest {

    private static final String NONE = "none";

    private final Vertx vertx = Vertx.vertx();
    private final List<HttpServer> servers = new ArrayList<>();

    @Mock
    private Configuration nodeConfiguration;

    @AfterEach
    void stopServers() {
        servers.forEach(server -> server.rxClose().blockingAwait(10, TimeUnit.SECONDS));
        servers.clear();
    }

    @AfterAll
    void stopVertx() {
        vertx.close().blockingAwait(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest(name = "openssl={0}, sni={1}")
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void both_ends_record_the_offered_and_negotiated_groups(boolean openssl, boolean sni) {
        useOpenssl(openssl);
        final HttpServer server = startServer(openssl, sni, List.of("x25519"));

        final Exchange exchange = get(server, List.of("secp384r1", "x25519"));

        assertThat(exchange.server()).startsWith("[secp384r1, x25519];x25519;");
        assertThat(exchange.client()).startsWith("[secp384r1, x25519];x25519;");
    }

    @Test
    void both_ends_record_a_hello_retry_request() {
        useOpenssl(false);
        final HttpServer server = startServer(false, false, List.of("secp256r1"));

        // The JDK sends one key share per family: none for secp256r1, so the server must ask for it.
        final Exchange exchange = get(server, List.of("secp384r1", "secp256r1"));

        assertThat(exchange.server()).isEqualTo("[secp384r1, secp256r1];secp256r1;true");
        assertThat(exchange.client()).isEqualTo("[secp384r1, secp256r1];secp256r1;true");
    }

    @ParameterizedTest(name = "openssl={0}")
    @ValueSource(booleans = { false, true })
    void both_ends_record_the_engine_default_groups(boolean openssl) {
        useOpenssl(openssl);
        final HttpServer server = startServer(openssl, false, null);

        final Exchange exchange = get(server, null);

        assertThat(exchange.server()).isNotEqualTo(NONE).isEqualTo(exchange.client());
        assertThat(exchange.server()).doesNotStartWith("[];");
    }

    @Test
    void both_ends_record_a_post_quantum_key_exchange() {
        assumeTrue(OpenSsl.isAvailable(), "OpenSSL is not available");
        useOpenssl(true);
        final List<String> hybridFirst = List.of("X25519MLKEM768", "x25519");
        final HttpServer server;
        try {
            server = startServer(true, false, hybridFirst);
        } catch (RuntimeException unsupported) {
            assumeTrue(false, "this OpenSSL does not support X25519MLKEM768: " + unsupported.getMessage());
            return;
        }

        final Exchange exchange = get(server, hybridFirst);

        assertThat(exchange.server()).isEqualTo("[X25519MLKEM768, x25519];X25519MLKEM768;false");
        assertThat(exchange.client()).isEqualTo(exchange.server());
    }

    private record Exchange(String server, String client) {}

    private HttpServer startServer(boolean openssl, boolean sni, List<String> namedGroups) {
        final HttpServerOptions options = new HttpServerOptions()
            .setSsl(true)
            .setSni(sni)
            .setKeyCertOptions(
                new PemKeyCertOptions().setCertPath(sslFile("server-localhost.crt")).setKeyPath(sslFile("server-localhost.key"))
            )
            .setSslEngineOptions(SslEngineOptionsFactory.create(openssl, namedGroups))
            .setEnabledSecureTransportProtocols(Set.of("TLSv1.3"));
        final HttpServer server = vertx
            .createHttpServer(options)
            .requestHandler(request -> request.response().rxEnd(describe(request.connection().sslSession())).subscribe())
            .rxListen(0, "127.0.0.1")
            .blockingGet();
        servers.add(server);
        return server;
    }

    private Exchange get(HttpServer server, List<String> namedGroups) {
        final int port = server.actualPort();
        final HttpClient client = VertxHttpClientFactory.builder()
            .vertx(vertx)
            .nodeConfiguration(nodeConfiguration)
            .defaultTarget("https://127.0.0.1:" + port)
            .sslOptions(SslOptions.builder().trustAll(true).namedGroups(namedGroups).build())
            .build()
            .createHttpClient();
        try {
            return client
                .rxRequest(HttpMethod.GET, port, "127.0.0.1", "/")
                .flatMap(request -> request.rxSend())
                .flatMap(response -> {
                    final String clientSide = describe(response.request().connection().sslSession());
                    return response.rxBody().map(body -> new Exchange(body.toString(), clientSide));
                })
                .blockingGet();
        } finally {
            client.rxClose().blockingAwait(10, TimeUnit.SECONDS);
        }
    }

    private static String describe(SSLSession session) {
        return TlsHandshakeInfo.from(session)
            .map(info -> info.offeredGroups() + ";" + info.negotiatedGroup() + ";" + info.helloRetryRequest())
            .orElse(NONE);
    }

    private void useOpenssl(boolean openssl) {
        assumeTrue(!openssl || OpenSsl.isAvailable(), "OpenSSL is not available");
        lenient().when(nodeConfiguration.getProperty(anyString(), eq(Boolean.class), any())).thenReturn(openssl);
    }

    private static String sslFile(String file) {
        return Objects.requireNonNull(TlsHandshakeInfoHandshakeTest.class.getResource("/ssl/" + file)).getPath();
    }
}
