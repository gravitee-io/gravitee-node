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
package io.gravitee.node.vertx.server.ssl;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.gravitee.node.api.certificate.CRLLoaderOptions;
import io.gravitee.node.api.certificate.KeyStoreLoaderOptions;
import io.gravitee.node.api.certificate.TrustStoreLoaderOptions;
import io.gravitee.node.certificates.DefaultCRLLoaderFactoryRegistry;
import io.gravitee.node.certificates.DefaultKeyStoreLoaderFactoryRegistry;
import io.gravitee.node.certificates.crl.FileCRLLoaderFactory;
import io.gravitee.node.certificates.file.FileKeyStoreLoaderFactory;
import io.gravitee.node.certificates.file.FileTrustStoreLoaderFactory;
import io.gravitee.node.vertx.server.http.VertxHttpServerFactory;
import io.gravitee.node.vertx.server.http.VertxHttpServerOptions;
import io.gravitee.node.vertx.server.tcp.TestPki;
import io.gravitee.node.vertx.server.tcp.VertxTcpServerFactory;
import io.gravitee.node.vertx.server.tcp.VertxTcpServerOptions;
import io.netty.handler.ssl.OpenSsl;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.rxjava3.core.http.HttpServer;
import io.vertx.rxjava3.core.net.NetServer;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

/**
 * Real handshakes against real Vert.x listeners. The client offers a single key exchange group and TLS 1.3 only,
 * so a server that does not accept that group has no fallback and must fail the handshake. Classical groups only,
 * so the tests do not depend on the post-quantum groups of the running JDK.
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class NamedGroupsHandshakeTest {

    private static final String SERVER_NAME = "a.example.test";
    private static final List<String> ONLY_SECP384R1 = List.of("secp384r1");

    private final Vertx vertx = Vertx.vertx();
    private final List<HttpServer> httpServers = new ArrayList<>();
    private final List<NetServer> netServers = new ArrayList<>();

    @TempDir
    Path tmp;

    private Path keyStore;
    private Path trustStore;
    private SSLContext clientContext;

    @BeforeEach
    void createPki() throws Exception {
        final TestPki.Ident ca = TestPki.ca("test-ca");
        keyStore = tmp.resolve("server.p12");
        trustStore = tmp.resolve("trust.p12");
        TestPki.writeKeyStore(keyStore, ca, TestPki.leaf(ca, "server", SERVER_NAME));
        TestPki.writeTrustStore(trustStore, ca);

        final TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(TestPki.trustOf(ca));
        clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, tmf.getTrustManagers(), null);
    }

    @AfterEach
    void tearDown() {
        httpServers.forEach(server -> server.close().blockingAwait(5, TimeUnit.SECONDS));
        netServers.forEach(server -> server.close().blockingAwait(5, TimeUnit.SECONDS));
        vertx.close().blockingAwait(5, TimeUnit.SECONDS);
    }

    @Test
    void should_accept_a_client_offering_a_configured_group_on_an_http_listener() {
        final int port = listenHttp(false, ONLY_SECP384R1);

        assertThatCode(() -> handshake(port, "secp384r1")).doesNotThrowAnyException();
    }

    @Test
    void should_reject_a_client_offering_only_a_group_outside_the_configured_ones_on_an_http_listener() {
        final int port = listenHttp(false, ONLY_SECP384R1);

        assertRejected(port, "x25519");
    }

    @Test
    void should_keep_the_default_groups_of_an_http_listener_without_named_groups() {
        final int port = listenHttp(false, null);

        assertThatCode(() -> handshake(port, "x25519")).doesNotThrowAnyException();
    }

    @Test
    void should_restrict_the_groups_of_a_tcp_listener() {
        final int port = listenTcp(ONLY_SECP384R1);

        assertThatCode(() -> handshake(port, "secp384r1")).doesNotThrowAnyException();
        assertRejected(port, "x25519");
    }

    @Test
    void should_restrict_the_groups_of_an_http_listener_on_the_openssl_engine() {
        assumeTrue(OpenSsl.isAvailable(), "OpenSSL is not available on this platform");
        final int port = listenHttp(true, ONLY_SECP384R1);

        assertThatCode(() -> handshake(port, "secp384r1")).doesNotThrowAnyException();
        assertRejected(port, "x25519");
    }

    @Test
    void should_refuse_to_start_a_listener_configured_with_no_named_group() {
        assertThatThrownBy(() -> listenHttp(false, List.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("namedGroups");
    }

    // The JDK engine answers with an unexpected_message alert and BoringSSL with handshake_failure.
    private void assertRejected(int port, String group) {
        assertThatThrownBy(() -> handshake(port, group))
            .isInstanceOf(SSLException.class)
            .hasMessageContaining("Received fatal alert");
    }

    private void handshake(int port, String group) throws IOException {
        try (SSLSocket socket = (SSLSocket) clientContext.getSocketFactory().createSocket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            final SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(SERVER_NAME)));
            parameters.setProtocols(new String[] { "TLSv1.3" });
            parameters.setNamedGroups(new String[] { group });
            socket.setSSLParameters(parameters);
            socket.startHandshake();
        }
    }

    private int listenHttp(boolean openssl, List<String> namedGroups) {
        final VertxHttpServerOptions options = VertxHttpServerOptions.builder()
            .id("named-groups-http")
            .prefix("named-groups-http")
            .environment(new MockEnvironment())
            .host("127.0.0.1")
            .port(0)
            .secured(true)
            .sni(true)
            .openssl(openssl)
            .namedGroups(namedGroups)
            .keyStoreLoaderOptions(keyStoreLoaderOptions())
            .trustStoreLoaderOptions(trustStoreLoaderOptions())
            .crlLoaderOptions(CRLLoaderOptions.builder().watch(false).build())
            .build();

        final HttpServer server = new VertxHttpServerFactory(
            vertx,
            keyStoreLoaderFactoryRegistry(),
            trustStoreLoaderFactoryRegistry(),
            crlLoaderFactoryRegistry()
        )
            .create(options)
            .newInstance();
        server.requestHandler(request -> request.response().end("OK"));
        server.listen(0, "127.0.0.1").timeout(10, TimeUnit.SECONDS).blockingGet();
        httpServers.add(server);
        return server.actualPort();
    }

    private int listenTcp(List<String> namedGroups) {
        final VertxTcpServerOptions options = VertxTcpServerOptions.builder()
            .id("named-groups-tcp")
            .prefix("named-groups-tcp")
            .environment(new MockEnvironment())
            .host("127.0.0.1")
            .port(0)
            .secured(true)
            .sni(true)
            .namedGroups(namedGroups)
            .keyStoreLoaderOptions(keyStoreLoaderOptions())
            .trustStoreLoaderOptions(trustStoreLoaderOptions())
            .crlLoaderOptions(CRLLoaderOptions.builder().watch(false).build())
            .build();

        final NetServer server = new VertxTcpServerFactory(
            vertx,
            keyStoreLoaderFactoryRegistry(),
            trustStoreLoaderFactoryRegistry(),
            crlLoaderFactoryRegistry()
        )
            .create(options)
            .newInstance();
        server.connectHandler(socket -> socket.write("OK\n"));
        server.listen(0, "127.0.0.1").timeout(10, TimeUnit.SECONDS).blockingGet();
        netServers.add(server);
        return server.actualPort();
    }

    private KeyStoreLoaderOptions keyStoreLoaderOptions() {
        return KeyStoreLoaderOptions.builder()
            .type("PKCS12")
            .paths(List.of(keyStore.toString()))
            .password("secret")
            .watch(false)
            .defaultAlias("server")
            .build();
    }

    private TrustStoreLoaderOptions trustStoreLoaderOptions() {
        return TrustStoreLoaderOptions.builder()
            .type("PKCS12")
            .paths(List.of(trustStore.toString()))
            .password("secret")
            .watch(false)
            .build();
    }

    private static DefaultKeyStoreLoaderFactoryRegistry<KeyStoreLoaderOptions> keyStoreLoaderFactoryRegistry() {
        final var registry = new DefaultKeyStoreLoaderFactoryRegistry<KeyStoreLoaderOptions>();
        registry.registerFactory(new FileKeyStoreLoaderFactory());
        return registry;
    }

    private static DefaultKeyStoreLoaderFactoryRegistry<TrustStoreLoaderOptions> trustStoreLoaderFactoryRegistry() {
        final var registry = new DefaultKeyStoreLoaderFactoryRegistry<TrustStoreLoaderOptions>();
        registry.registerFactory(new FileTrustStoreLoaderFactory());
        return registry;
    }

    private static DefaultCRLLoaderFactoryRegistry crlLoaderFactoryRegistry() {
        final var registry = new DefaultCRLLoaderFactoryRegistry();
        registry.registerFactory(new FileCRLLoaderFactory());
        return registry;
    }
}
