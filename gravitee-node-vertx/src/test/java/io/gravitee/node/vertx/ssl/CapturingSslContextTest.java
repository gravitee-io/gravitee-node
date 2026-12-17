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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import io.gravitee.node.vertx.server.tcp.TestPki;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class CapturingSslContextTest {

    private static final char[] PASSWORD = "secret".toCharArray();

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    @BeforeAll
    static void createContexts() throws Exception {
        final TestPki.Ident ca = TestPki.ca("capturing-context-ca");
        final TestPki.Ident leaf = TestPki.leaf(ca, "localhost", "localhost");

        final KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("leaf", leaf.keys().getPrivate(), PASSWORD, new Certificate[] { leaf.cert(), ca.cert() });
        final KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, PASSWORD);
        serverContext = SSLContext.getInstance("TLS");
        serverContext.init(kmf.getKeyManagers(), null, null);

        final TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(TestPki.trustOf(ca));
        clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, tmf.getTrustManagers(), null);
    }

    @Test
    void should_capture_classical_handshake_with_jdk_http_client() throws Exception {
        final TlsHandshakeInfo info = executeJdkHttpClientHandshake(new String[] { "x25519" });
        assertThat(info.offeredGroups()).contains("x25519");
        assertThat(info.negotiatedGroup()).isEqualTo("x25519");
        assertThat(info.negotiatedPostQuantum()).isFalse();
        assertThat(info.serverName()).isEqualTo("localhost");
    }

    @Test
    void should_capture_pqc_handshake_with_jdk_http_client() throws Exception {
        assumeTrue(Runtime.version().feature() >= 24, "X25519MLKEM768 requires JDK 24+");

        final TlsHandshakeInfo info = executeJdkHttpClientHandshake(new String[] { "X25519MLKEM768", "x25519" });
        assertThat(info.offeredGroups()).contains("X25519MLKEM768", "x25519");
        assertThat(info.negotiatedGroup()).isEqualTo("X25519MLKEM768");
        assertThat(info.offeredPostQuantum()).isTrue();
        assertThat(info.negotiatedPostQuantum()).isTrue();
        assertThat(info.serverName()).isEqualTo("localhost");
    }

    @Test
    void should_wrap_created_engines_and_reject_null_delegate() {
        assertThatThrownBy(() -> CapturingSslContext.wrap(null)).isInstanceOf(NullPointerException.class);

        final SSLContext wrapped = CapturingSslContext.wrap(clientContext);

        assertThat(wrapped.createSSLEngine()).isInstanceOf(CapturingSslEngine.class);

        final SSLEngine peerEngine = wrapped.createSSLEngine("example.test", 8443);
        assertThat(peerEngine).isInstanceOf(CapturingSslEngine.class);
        assertThat(peerEngine.getPeerHost()).isEqualTo("example.test");
        assertThat(peerEngine.getPeerPort()).isEqualTo(8443);
    }

    private TlsHandshakeInfo executeJdkHttpClientHandshake(String[] namedGroups) throws Exception {
        final HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(
            new HttpsConfigurator(serverContext) {
                @Override
                public void configure(HttpsParameters params) {
                    final SSLParameters sslParams = getSSLContext().getDefaultSSLParameters();
                    sslParams.setProtocols(new String[] { "TLSv1.3" });
                    sslParams.setNamedGroups(namedGroups);
                    params.setSSLParameters(sslParams);
                }
            }
        );
        server.createContext("/hello", exchange -> {
            final byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        final var executor = Executors.newSingleThreadExecutor();
        server.setExecutor(executor);
        server.start();

        final AtomicInteger callbacks = new AtomicInteger();
        final AtomicReference<SSLSession> callbackSession = new AtomicReference<>();

        final SSLParameters clientParams = clientContext.getDefaultSSLParameters();
        clientParams.setProtocols(new String[] { "TLSv1.3" });
        clientParams.setNamedGroups(namedGroups);

        final SSLContext wrappedContext = CapturingSslContext.wrap(clientContext, session -> {
            callbacks.incrementAndGet();
            callbackSession.set(session);
        });

        try (HttpClient httpClient = HttpClient.newBuilder().sslContext(wrappedContext).sslParameters(clientParams).build()) {
            final int port = server.getAddress().getPort();
            final HttpRequest request = HttpRequest.newBuilder(URI.create("https://localhost:" + port + "/hello")).GET().build();
            final HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("ok");

            final SSLSession responseSession = response.sslSession().orElseThrow();
            final TlsHandshakeInfo info = TlsHandshakeInfo.from(responseSession).orElseThrow();
            assertThat(responseSession.getValue(TlsHandshakeInfo.SESSION_KEY)).isSameAs(info);
            assertThat(callbacks.get()).isEqualTo(1);
            assertThat(callbackSession.get()).isNotNull();
            assertThat(TlsHandshakeInfo.from(callbackSession.get())).contains(info);
            return info;
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
