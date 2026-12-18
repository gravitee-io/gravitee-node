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
package io.gravitee.node.vertx.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;

import io.gravitee.node.api.configuration.Configuration;
import io.gravitee.node.vertx.client.http.VertxHttpClientFactory;
import io.gravitee.node.vertx.client.http.VertxWebSocketClientFactory;
import io.gravitee.node.vertx.client.ssl.SslOptions;
import io.gravitee.node.vertx.client.tcp.VertxTcpClientFactory;
import io.gravitee.node.vertx.client.tcp.VertxTcpTarget;
import io.gravitee.node.vertx.ssl.NamedGroupsJdkSSLEngineOptions;
import io.netty.handler.ssl.OpenSsl;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.TCPSSLOptions;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.rxjava3.core.http.HttpClient;
import io.vertx.rxjava3.core.http.HttpClientResponse;
import io.vertx.rxjava3.core.http.HttpServer;
import io.vertx.rxjava3.core.http.WebSocketClient;
import io.vertx.rxjava3.core.net.NetClient;
import io.vertx.rxjava3.core.net.NetServer;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Real clients against real servers that only accept {@code x25519} over TLS 1.3. A client restricted to
 * {@code secp384r1} has no group in common with them and must fail; adding {@code x25519} to its list, or not
 * restricting it, must connect. Classical groups only, so the tests do not depend on the JDK's post-quantum groups.
 */
@ExtendWith(MockitoExtension.class)
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NamedGroupsClientHandshakeTest {

    private static final List<String> NO_COMMON_GROUP = List.of("secp384r1");
    private static final List<String> ONE_COMMON_GROUP = List.of("secp384r1", "x25519");

    private final Vertx vertx = Vertx.vertx();

    @Mock
    private Configuration nodeConfiguration;

    private HttpServer httpServer;
    private NetServer netServer;

    @BeforeAll
    void startServers() {
        httpServer = vertx
            .createHttpServer(onlyX25519(new HttpServerOptions()))
            .requestHandler(request -> request.response().rxEnd("ok").subscribe())
            .webSocketHandler(webSocket -> webSocket.rxWriteTextMessage("ok").subscribe())
            .rxListen(0, "127.0.0.1")
            .blockingGet();
        netServer = vertx
            .createNetServer(onlyX25519(new NetServerOptions()))
            .connectHandler(socket -> socket.write("ok"))
            .rxListen(0, "127.0.0.1")
            .blockingGet();
    }

    @AfterAll
    void stopServers() {
        httpServer.rxClose().blockingAwait(10, TimeUnit.SECONDS);
        netServer.rxClose().blockingAwait(10, TimeUnit.SECONDS);
        vertx.close().blockingAwait(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest(name = "openssl={0}")
    @ValueSource(booleans = { false, true })
    void http_client_offers_only_its_named_groups(boolean openssl) {
        useOpenssl(openssl);

        assertThatThrownBy(() -> httpGet(NO_COMMON_GROUP)).hasRootCauseInstanceOf(SSLException.class);
        assertThat(httpGet(ONE_COMMON_GROUP)).isEqualTo("ok");
        assertThat(httpGet(null)).isEqualTo("ok");
    }

    @ParameterizedTest(name = "openssl={0}")
    @ValueSource(booleans = { false, true })
    void websocket_client_offers_only_its_named_groups(boolean openssl) {
        useOpenssl(openssl);

        assertThatThrownBy(() -> webSocketConnect(NO_COMMON_GROUP)).hasRootCauseInstanceOf(SSLException.class);
        assertThat(webSocketConnect(ONE_COMMON_GROUP)).isTrue();
        assertThat(webSocketConnect(null)).isTrue();
    }

    @ParameterizedTest(name = "openssl={0}")
    @ValueSource(booleans = { false, true })
    void tcp_client_offers_only_its_named_groups(boolean openssl) {
        useOpenssl(openssl);

        assertThatThrownBy(() -> tcpConnect(NO_COMMON_GROUP)).hasRootCauseInstanceOf(SSLException.class);
        assertThat(tcpConnect(ONE_COMMON_GROUP)).isTrue();
        assertThat(tcpConnect(null)).isTrue();
    }

    private void useOpenssl(boolean openssl) {
        assumeTrue(!openssl || OpenSsl.isAvailable(), "OpenSSL is not available");
        lenient().when(nodeConfiguration.getProperty(anyString(), eq(Boolean.class), any())).thenReturn(openssl);
    }

    private String httpGet(List<String> namedGroups) {
        final int port = httpServer.actualPort();
        final HttpClient client = VertxHttpClientFactory.builder()
            .vertx(vertx)
            .nodeConfiguration(nodeConfiguration)
            .defaultTarget("https://127.0.0.1:" + port)
            .sslOptions(trustAll(namedGroups))
            .build()
            .createHttpClient();
        try {
            return client
                .rxRequest(HttpMethod.GET, port, "127.0.0.1", "/")
                .flatMap(request -> request.rxSend())
                .flatMap(HttpClientResponse::rxBody)
                .blockingGet()
                .toString();
        } finally {
            client.rxClose().blockingAwait(10, TimeUnit.SECONDS);
        }
    }

    private boolean webSocketConnect(List<String> namedGroups) {
        final int port = httpServer.actualPort();
        final WebSocketClient client = VertxWebSocketClientFactory.builder()
            .vertx(vertx)
            .nodeConfiguration(nodeConfiguration)
            .defaultTarget("wss://127.0.0.1:" + port)
            .sslOptions(trustAll(namedGroups))
            .build()
            .createWebSocketClient();
        try {
            return client.rxConnect(port, "127.0.0.1", "/").blockingGet().isSsl();
        } finally {
            client.rxClose().blockingAwait(10, TimeUnit.SECONDS);
        }
    }

    private boolean tcpConnect(List<String> namedGroups) {
        final int port = netServer.actualPort();
        final NetClient client = VertxTcpClientFactory.builder()
            .vertx(vertx)
            .nodeConfiguration(nodeConfiguration)
            .tcpTarget(VertxTcpTarget.builder().host("127.0.0.1").port(port).secured(true).build())
            .sslOptions(trustAll(namedGroups))
            .build()
            .createTcpClient();
        try {
            return client.rxConnect(port, "127.0.0.1").blockingGet().isSsl();
        } finally {
            client.rxClose().blockingAwait(10, TimeUnit.SECONDS);
        }
    }

    private static SslOptions trustAll(List<String> namedGroups) {
        return SslOptions.builder().trustAll(true).namedGroups(namedGroups).build();
    }

    private static <T extends TCPSSLOptions> T onlyX25519(T options) {
        options
            .setSsl(true)
            .setKeyCertOptions(
                new PemKeyCertOptions().setCertPath(sslFile("server-localhost.crt")).setKeyPath(sslFile("server-localhost.key"))
            )
            .setSslEngineOptions(new NamedGroupsJdkSSLEngineOptions(List.of("x25519")))
            .setEnabledSecureTransportProtocols(Set.of("TLSv1.3"));
        return options;
    }

    private static String sslFile(String file) {
        return Objects.requireNonNull(NamedGroupsClientHandshakeTest.class.getResource("/ssl/" + file)).getPath();
    }
}
