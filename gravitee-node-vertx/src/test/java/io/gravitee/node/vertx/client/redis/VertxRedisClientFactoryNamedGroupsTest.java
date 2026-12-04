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
package io.gravitee.node.vertx.client.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.gravitee.node.vertx.client.ssl.SslOptions;
import io.gravitee.node.vertx.ssl.NamedGroupsJdkSSLEngineOptions;
import io.netty.handler.ssl.OpenSsl;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.rxjava3.core.Vertx;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The plugin Redis options cannot carry named groups yet, so this drives the TLS options the factory derives from the
 * node {@link SslOptions} they are mapped to, against a real server that only accepts {@code x25519} over TLS 1.3.
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VertxRedisClientFactoryNamedGroupsTest {

    private final Vertx vertx = Vertx.vertx();
    private NetServer server;

    @BeforeAll
    void startServer() {
        server = vertx
            .createNetServer(
                new NetServerOptions()
                    .setSsl(true)
                    .setKeyCertOptions(
                        new PemKeyCertOptions().setCertPath(sslFile("server-localhost.crt")).setKeyPath(sslFile("server-localhost.key"))
                    )
                    .setSslEngineOptions(new NamedGroupsJdkSSLEngineOptions(List.of("x25519")))
                    .setEnabledSecureTransportProtocols(Set.of("TLSv1.3"))
            )
            .connectHandler(socket -> socket.write("ok"))
            .rxListen(0, "127.0.0.1")
            .blockingGet();
    }

    @AfterAll
    void stopServer() {
        server.rxClose().blockingAwait(10, TimeUnit.SECONDS);
        vertx.close().blockingAwait(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest(name = "openssl={0}")
    @ValueSource(booleans = { false, true })
    void redis_client_offers_only_its_named_groups(boolean openssl) {
        assumeTrue(!openssl || OpenSsl.isAvailable(), "OpenSSL is not available");

        assertThatThrownBy(() -> connect(openssl, List.of("secp384r1"))).hasRootCauseInstanceOf(SSLException.class);
        assertThat(connect(openssl, List.of("secp384r1", "x25519"))).isTrue();
        assertThat(connect(openssl, null)).isTrue();
    }

    private boolean connect(boolean openssl, List<String> namedGroups) {
        final NetClientOptions options = new NetClientOptions().setSsl(true);
        VertxRedisClientFactory.configureSsl(
            options,
            SslOptions.builder().trustAll(true).openSsl(openssl).namedGroups(namedGroups).build()
        );

        final NetClient client = vertx.createNetClient(options);
        try {
            return client.rxConnect(server.actualPort(), "127.0.0.1").blockingGet().isSsl();
        } finally {
            client.rxClose().blockingAwait(10, TimeUnit.SECONDS);
        }
    }

    private static String sslFile(String file) {
        return Objects.requireNonNull(VertxRedisClientFactoryNamedGroupsTest.class.getResource("/ssl/" + file)).getPath();
    }
}
