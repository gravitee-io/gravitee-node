package io.gravitee.node.vertx.client.tcp;

import static io.gravitee.node.vertx.client.tcp.VertxTcpClientFactory.TCP_SSL_OPENSSL_CONFIGURATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.gravitee.node.api.configuration.Configuration;
import io.gravitee.node.vertx.client.ssl.SslOptions;
import io.gravitee.node.vertx.client.ssl.jks.JKSKeyStore;
import io.gravitee.node.vertx.client.ssl.jks.JKSTrustStore;
import io.gravitee.node.vertx.client.ssl.pem.PEMKeyStore;
import io.gravitee.node.vertx.client.ssl.pem.PEMTrustStore;
import io.gravitee.node.vertx.client.ssl.pkcs12.PKCS12KeyStore;
import io.gravitee.node.vertx.client.ssl.pkcs12.PKCS12TrustStore;
import io.gravitee.node.vertx.server.tcp.TestPki;
import io.gravitee.node.vertx.ssl.GraviteeJdkSSLEngineOptions;
import io.gravitee.node.vertx.ssl.GraviteeOpenSSLEngineOptions;
import io.gravitee.node.vertx.ssl.HandshakeCapturingSslContext;
import io.gravitee.node.vertx.ssl.SslEngineOptionsFactory;
import io.gravitee.node.vertx.ssl.TlsHandshakeInfo;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.PfxOptions;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.rxjava3.core.net.NetClient;
import io.vertx.rxjava3.core.net.NetServer;
import io.vertx.rxjava3.core.net.NetSocket;
import java.io.IOException;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * @author Yann TAVERNIER (yann.tavernier at graviteesource.com)
 * @author GraviteeSource Team
 */
@ExtendWith(MockitoExtension.class)
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class VertxTcpClientFactoryTest {

    protected static final String PASSWORD = "gravitee";

    private static Vertx vertx;

    @Mock
    private Configuration nodeConfiguration;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeAll
    static void initVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() {
        if (vertx != null) {
            vertx.rxClose().blockingAwait(10, TimeUnit.SECONDS);
        }
    }

    private VertxTcpClientFactory.VertxTcpClientFactoryBuilder builder() throws Exception {
        final VertxTcpClientOptions tcpOptions = mapper.readValue(TCP_CONFIG, VertxTcpClientOptions.class);
        final VertxTcpProxyOptions proxyOptions = mapper.readValue(PROXY_CONFIG, VertxTcpProxyOptions.class);

        when(nodeConfiguration.getProperty(TCP_SSL_OPENSSL_CONFIGURATION, Boolean.class, false)).thenReturn(false);

        return VertxTcpClientFactory.builder()
            .vertx(vertx)
            .nodeConfiguration(nodeConfiguration)
            .tcpTarget(VertxTcpTarget.builder().host("localhost").port(8080).build())
            .tcpOptions(tcpOptions)
            .proxyOptions(proxyOptions);
    }

    @Test
    void should_build_client_with_system_proxy() throws Exception {
        final VertxTcpProxyOptions proxyOptions = mapper.readValue(PROXY_CONFIG, VertxTcpProxyOptions.class);
        proxyOptions.setUseSystemProxy(true);

        final var vertxTcpClientFactoryBuilder = builder().proxyOptions(proxyOptions);
        final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

        assertThat(tcpClient).isNotNull();
    }

    @Test
    void should_build_client_when_hostnameVerificationAlgorithm_is_null() throws Exception {
        // Reproduces the regression from apim TCP proxy endpoint tests: SslOptions
        // populated via mapper/setter ends up with hostnameVerificationAlgorithm=null
        // (Lombok's @Builder.Default does not apply to @NoArgsConstructor + setter
        // population). The factory must treat null/NONE as verification-disabled
        // instead of passing null straight to Vert.x.
        final SslOptions sslOptions = new SslOptions();
        sslOptions.setHostnameVerificationAlgorithm(null);

        final var factory = builder().sslOptions(sslOptions).build();

        assertThat(factory.createNetClientOptions().getHostnameVerificationAlgorithm()).isEmpty();
        assertThat(factory.createTcpClient()).isNotNull();
    }

    @Test
    void should_disable_hostname_verification_when_hostnameVerificationAlgorithm_is_none() throws Exception {
        final SslOptions sslOptions = new SslOptions();
        sslOptions.setHostnameVerifier(true);
        sslOptions.setHostnameVerificationAlgorithm("NONE");

        final var factory = builder().sslOptions(sslOptions).build();
        assertThat(factory.createNetClientOptions().getHostnameVerificationAlgorithm()).isEmpty();

        final NetClientOptions staticOptions = new NetClientOptions();
        VertxTcpClientFactory.configureSslClientOption(staticOptions, sslOptions);
        assertThat(staticOptions.getHostnameVerificationAlgorithm()).isEmpty();

        sslOptions.setHostnameVerificationAlgorithm("HTTPS");
        VertxTcpClientFactory.configureSslClientOption(staticOptions, sslOptions);
        assertThat(staticOptions.getHostnameVerificationAlgorithm()).isEqualTo("HTTPS");
    }

    @Test
    void should_install_capturing_ssl_engine_options_when_secured_with_null_ssl_options() throws Exception {
        // Omit tcpOptions to also verify createNetClientOptions() guards null tcpOptions.
        final VertxTcpClientFactory factory = VertxTcpClientFactory.builder()
            .vertx(vertx)
            .nodeConfiguration(nodeConfiguration)
            .tcpTarget(VertxTcpTarget.builder().host("localhost").port(8443).secured(true).build())
            .build();

        when(nodeConfiguration.getProperty(TCP_SSL_OPENSSL_CONFIGURATION, Boolean.class, false)).thenReturn(false);

        final NetClientOptions options = factory.createNetClientOptions();

        assertThat(options.isSsl()).isTrue();
        assertThat(options.getSslEngineOptions()).isInstanceOf(GraviteeJdkSSLEngineOptions.class);
        assertThat(options.getSslEngineOptions().sslContextFactory().forClient(true).create()).isInstanceOf(
            HandshakeCapturingSslContext.class
        );
        assertThat(options.isTrustAll()).isFalse();
        assertThat(options.getTrustOptions()).isNull();
        assertThat(options.getKeyCertOptions()).isNull();
        assertThat(options.getHostnameVerificationAlgorithm()).isEmpty();
    }

    @Test
    void should_install_openssl_capturing_engine_when_secured_with_null_ssl_options_and_openssl_enabled() {
        final VertxTcpClientFactory factory = VertxTcpClientFactory.builder()
            .vertx(vertx)
            .nodeConfiguration(nodeConfiguration)
            .tcpTarget(VertxTcpTarget.builder().host("localhost").port(8443).secured(true).build())
            .tcpOptions(new VertxTcpClientOptions())
            .build();

        when(nodeConfiguration.getProperty(TCP_SSL_OPENSSL_CONFIGURATION, Boolean.class, false)).thenReturn(true);

        final NetClientOptions options = factory.createNetClientOptions();

        assertThat(options.isSsl()).isTrue();
        assertThat(options.getSslEngineOptions()).isInstanceOf(GraviteeOpenSSLEngineOptions.class);
    }

    @Test
    void should_not_install_ssl_engine_options_when_not_secured_and_ssl_options_is_null() {
        final VertxTcpClientFactory factory = VertxTcpClientFactory.builder()
            .vertx(vertx)
            .nodeConfiguration(nodeConfiguration)
            .tcpTarget(VertxTcpTarget.builder().host("localhost").port(8080).secured(false).build())
            .tcpOptions(new VertxTcpClientOptions())
            .build();

        final NetClientOptions options = factory.createNetClientOptions();

        assertThat(options.isSsl()).isFalse();
        assertThat(options.getSslEngineOptions()).isNull();
    }

    @Test
    void should_capture_tls_handshake_info_and_respect_hostname_verification_algorithm(@TempDir Path tempDir) throws Exception {
        final TestPki.Ident ca = TestPki.ca("tcp-ssl-verify-ca");
        final TestPki.Ident leaf = TestPki.leaf(ca, "localhost", "localhost");
        final Path serverKeyStore = tempDir.resolve("server.p12");
        final Path clientTrustStore = tempDir.resolve("trust.p12");
        TestPki.writeKeyStore(serverKeyStore, ca, leaf);
        TestPki.writeTrustStore(clientTrustStore, ca);

        final NetServer server = vertx
            .createNetServer(
                new NetServerOptions()
                    .setSsl(true)
                    .setKeyCertOptions(new PfxOptions().setPath(serverKeyStore.toString()).setPassword("secret"))
                    .setSslEngineOptions(SslEngineOptionsFactory.create(false, List.of("x25519")))
                    .setEnabledSecureTransportProtocols(Set.of("TLSv1.3"))
            )
            .connectHandler(socket -> socket.write("ok"))
            .rxListen(0)
            .blockingGet();

        final PKCS12TrustStore trustStore = new PKCS12TrustStore();
        trustStore.setPath(clientTrustStore.toString());
        trustStore.setPassword("secret");

        NetClient nullSslOptionsClient = null;
        NetClient verifiedClient = null;
        NetClient noneAlgorithmClient = null;
        NetSocket nullSslOptionsSocket = null;
        NetSocket verifiedSocket = null;
        NetSocket noneAlgorithmSocket = null;
        try {
            lenient().when(nodeConfiguration.getProperty(TCP_SSL_OPENSSL_CONFIGURATION, Boolean.class, false)).thenReturn(false);

            final int port = server.actualPort();

            // secured=true with sslOptions == null still installs handshake capture engine options.
            final NetClientOptions nullSslOptions = VertxTcpClientFactory.builder()
                .vertx(vertx)
                .nodeConfiguration(nodeConfiguration)
                .tcpTarget(VertxTcpTarget.builder().host("127.0.0.1").port(port).secured(true).build())
                .build()
                .createNetClientOptions();
            assertThat(nullSslOptions.getSslEngineOptions()).isInstanceOf(GraviteeJdkSSLEngineOptions.class);
            assertThat(nullSslOptions.getHostnameVerificationAlgorithm()).isEmpty();
            // Supply only the ephemeral test CA truststore without touching the installed sslEngineOptions.
            nullSslOptions.setTrustOptions(new PfxOptions().setPath(clientTrustStore.toString()).setPassword("secret"));
            nullSslOptionsClient = vertx.createNetClient(nullSslOptions);
            nullSslOptionsSocket = nullSslOptionsClient.rxConnect(port, "127.0.0.1").blockingGet();
            assertThat(nullSslOptionsSocket.isSsl()).isTrue();
            final TlsHandshakeInfo nullSslInfo = TlsHandshakeInfo.from(nullSslOptionsSocket.sslSession()).orElseThrow();
            assertThat(nullSslInfo.offeredGroups()).isNotEmpty();
            assertThat(nullSslInfo.negotiatedGroup()).isEqualTo("x25519");

            // Explicit HTTPS hostname verification succeeds on certified host and rejects mismatched host.
            final SslOptions httpsVerifySsl = SslOptions.builder().hostnameVerificationAlgorithm("HTTPS").trustStore(trustStore).build();
            verifiedClient = VertxTcpClientFactory.builder()
                .vertx(vertx)
                .nodeConfiguration(nodeConfiguration)
                .tcpTarget(VertxTcpTarget.builder().host("localhost").port(port).secured(true).build())
                .sslOptions(httpsVerifySsl)
                .build()
                .createTcpClient();

            verifiedSocket = verifiedClient.rxConnect(port, "localhost").blockingGet();
            assertThat(verifiedSocket.isSsl()).isTrue();
            final TlsHandshakeInfo info = TlsHandshakeInfo.from(verifiedSocket.sslSession()).orElseThrow();
            assertThat(info.offeredGroups()).isNotEmpty();
            assertThat(info.negotiatedGroup()).isEqualTo("x25519");

            final NetClient clientForMismatch = verifiedClient;
            assertThatThrownBy(() -> clientForMismatch.rxConnect(port, "127.0.0.1").blockingGet())
                .rootCause()
                .isInstanceOf(CertificateException.class);

            // Explicit NONE (and default SslOptions) disables hostname verification even with hostnameVerifier=true.
            final SslOptions noneAlgorithmSsl = SslOptions.builder()
                .hostnameVerifier(true)
                .hostnameVerificationAlgorithm("NONE")
                .trustStore(trustStore)
                .build();
            final VertxTcpClientFactory noneAlgorithmFactory = VertxTcpClientFactory.builder()
                .vertx(vertx)
                .nodeConfiguration(nodeConfiguration)
                .tcpTarget(VertxTcpTarget.builder().host("127.0.0.1").port(port).secured(true).build())
                .sslOptions(noneAlgorithmSsl)
                .build();
            assertThat(noneAlgorithmFactory.createNetClientOptions().getHostnameVerificationAlgorithm()).isEmpty();

            noneAlgorithmClient = noneAlgorithmFactory.createTcpClient();
            noneAlgorithmSocket = noneAlgorithmClient.rxConnect(port, "127.0.0.1").blockingGet();
            assertThat(noneAlgorithmSocket.isSsl()).isTrue();
            assertThat(TlsHandshakeInfo.from(noneAlgorithmSocket.sslSession()).orElseThrow().negotiatedGroup()).isEqualTo("x25519");
        } finally {
            if (nullSslOptionsSocket != null) {
                nullSslOptionsSocket.rxClose().blockingAwait(10, TimeUnit.SECONDS);
            }
            if (verifiedSocket != null) {
                verifiedSocket.rxClose().blockingAwait(10, TimeUnit.SECONDS);
            }
            if (noneAlgorithmSocket != null) {
                noneAlgorithmSocket.rxClose().blockingAwait(10, TimeUnit.SECONDS);
            }
            if (nullSslOptionsClient != null) {
                nullSslOptionsClient.rxClose().blockingAwait(10, TimeUnit.SECONDS);
            }
            if (verifiedClient != null) {
                verifiedClient.rxClose().blockingAwait(10, TimeUnit.SECONDS);
            }
            if (noneAlgorithmClient != null) {
                noneAlgorithmClient.rxClose().blockingAwait(10, TimeUnit.SECONDS);
            }
            server.rxClose().blockingAwait(10, TimeUnit.SECONDS);
        }
    }

    @Nested
    class PEM {

        @Test
        void should_throw_illegal_argument_exception_with_PEM_trustStore_missing_path_or_content() throws Exception {
            final SslOptions sslOptions = new SslOptions();
            final PEMTrustStore trustStore = new PEMTrustStore();
            sslOptions.setTrustStore(trustStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);

            assertThrows(IllegalArgumentException.class, () -> vertxTcpClientFactoryBuilder.build().createTcpClient());
        }

        @Test
        void should_build_client_with_PEM_trustStore_path() throws Exception {
            final String location = getSslFilePath("truststore.pem");

            final SslOptions sslOptions = new SslOptions();
            final PEMTrustStore trustStore = new PEMTrustStore();
            trustStore.setPath(location);

            sslOptions.setTrustStore(trustStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }

        @Test
        void should_build_client_with_PEM_trustStore_content() throws Exception {
            final String content = getSslFileContent("truststore.pem");

            final SslOptions sslOptions = new SslOptions();
            final PEMTrustStore trustStore = new PEMTrustStore();
            trustStore.setContent(content);

            sslOptions.setTrustStore(trustStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }

        @Test
        void should_throw_illegal_argument_exception_with_PEM_cert_missing_path_or_content() throws Exception {
            final SslOptions sslOptions = new SslOptions();
            final PEMKeyStore keystore = new PEMKeyStore();
            sslOptions.setKeyStore(keystore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);

            assertThrows(IllegalArgumentException.class, () -> vertxTcpClientFactoryBuilder.build().createTcpClient());
        }

        @Test
        void should_throw_illegal_argument_exception_with_pem_key_missing_path_or_content() throws Exception {
            final String certLocation = getSslFilePath("client.cer");

            final SslOptions sslOptions = new SslOptions();
            final PEMKeyStore keyStore = new PEMKeyStore();
            sslOptions.setKeyStore(keyStore);
            keyStore.setCertPath(certLocation);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);

            assertThrows(IllegalArgumentException.class, () -> vertxTcpClientFactoryBuilder.build().createTcpClient());
        }

        @Test
        void should_build_client_with_pem_key_store_path() throws Exception {
            final String keyLocation = getSslFilePath("client.key");
            final String certLocation = getSslFilePath("client.cer");

            final SslOptions sslOptions = new SslOptions();
            final PEMKeyStore keyStore = new PEMKeyStore();
            keyStore.setKeyPath(keyLocation);
            keyStore.setCertPath(certLocation);

            sslOptions.setKeyStore(keyStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }

        @Test
        void should_build_client_with_pem_keystore_content() throws Exception {
            final String keyContent = getSslFileContent("client.key");
            final String certContent = getSslFileContent("client.cer");

            final SslOptions sslOptions = new SslOptions();
            final PEMKeyStore keystore = new PEMKeyStore();
            keystore.setKeyContent(keyContent);
            keystore.setCertContent(certContent);

            sslOptions.setKeyStore(keystore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }
    }

    @Nested
    class PKCS12 {

        @Test
        void should_throw_illegal_argument_exception_with_pkcs12_trust_store_missing_path_or_content() throws Exception {
            final SslOptions sslOptions = new SslOptions();
            final PKCS12TrustStore trustStore = new PKCS12TrustStore();
            sslOptions.setTrustStore(trustStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);

            assertThrows(IllegalArgumentException.class, () -> vertxTcpClientFactoryBuilder.build().createTcpClient());
        }

        @Test
        void should_build_client_with_pkcs12_trust_store_path() throws Exception {
            final String location = getSslFilePath("truststore.p12");

            final SslOptions sslOptions = new SslOptions();
            final PKCS12TrustStore trustStore = new PKCS12TrustStore();
            trustStore.setPath(location);

            sslOptions.setTrustStore(trustStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }

        @Test
        void should_build_client_with_pkcs12_trust_store_content() throws Exception {
            final String content = getContentAsBase64("truststore.p12");

            final SslOptions sslOptions = new SslOptions();
            final PKCS12TrustStore trustStore = new PKCS12TrustStore();
            trustStore.setContent(content);

            sslOptions.setTrustStore(trustStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }

        @Test
        void should_throw_illegal_argument_exception_with_pkcs12_key_store_missing_path_or_content() throws Exception {
            final SslOptions sslOptions = new SslOptions();
            final PKCS12KeyStore keyStore = new PKCS12KeyStore();
            sslOptions.setKeyStore(keyStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);

            assertThrows(IllegalArgumentException.class, () -> vertxTcpClientFactoryBuilder.build().createTcpClient());
        }

        @Test
        void should_build_client_with_pkcs12_key_store_path() throws Exception {
            final String location = getSslFilePath("client.p12");

            final SslOptions sslOptions = new SslOptions();
            final PKCS12KeyStore keyStore = new PKCS12KeyStore();
            keyStore.setPath(location);
            keyStore.setPassword(PASSWORD);

            sslOptions.setKeyStore(keyStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }

        @Test
        void should_build_client_with_pkcs12_keystore_content() throws Exception {
            final String content = getContentAsBase64("client.p12");

            final SslOptions sslOptions = new SslOptions();
            final PKCS12KeyStore keystore = new PKCS12KeyStore();
            keystore.setContent(content);
            keystore.setPassword(PASSWORD);

            sslOptions.setKeyStore(keystore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }
    }

    @Nested
    class JKS {

        @Test
        void should_throw_illegal_argument_exception_with_jks_trust_store_missing_path_or_content() throws Exception {
            final SslOptions sslOptions = new SslOptions();
            final JKSTrustStore trustStore = new JKSTrustStore();
            sslOptions.setTrustStore(trustStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);

            assertThrows(IllegalArgumentException.class, () -> vertxTcpClientFactoryBuilder.build().createTcpClient());
        }

        @Test
        void should_build_client_with_jks_trust_store_path() throws Exception {
            final String location = getSslFilePath("truststore.jks");

            final SslOptions sslOptions = new SslOptions();
            final JKSTrustStore trustStore = new JKSTrustStore();
            trustStore.setPath(location);

            sslOptions.setTrustStore(trustStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }

        @Test
        void should_build_client_with_jks_trust_store_content() throws Exception {
            final String content = getContentAsBase64("truststore.jks");

            final SslOptions sslOptions = new SslOptions();
            final JKSTrustStore trustStore = new JKSTrustStore();
            trustStore.setContent(content);

            sslOptions.setTrustStore(trustStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }

        @Test
        void should_throw_illegal_argument_exception_with_jks_key_store_missing_path_or_content() throws Exception {
            final SslOptions sslOptions = new SslOptions();
            final JKSKeyStore keyStore = new JKSKeyStore();
            sslOptions.setKeyStore(keyStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);

            assertThrows(IllegalArgumentException.class, () -> vertxTcpClientFactoryBuilder.build().createTcpClient());
        }

        @Test
        void should_build_client_with_jks_key_store_path() throws Exception {
            final String location = getSslFilePath("client.jks");

            final SslOptions sslOptions = new SslOptions();
            final JKSKeyStore keyStore = new JKSKeyStore();
            keyStore.setPath(location);
            keyStore.setPassword(PASSWORD);

            sslOptions.setKeyStore(keyStore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }

        @Test
        void should_build_client_with_jks_keystore_content() throws Exception {
            final String content = getContentAsBase64("client.jks");

            final SslOptions sslOptions = new SslOptions();
            final JKSKeyStore keystore = new JKSKeyStore();
            keystore.setContent(content);
            keystore.setPassword(PASSWORD);

            sslOptions.setKeyStore(keystore);

            final var vertxTcpClientFactoryBuilder = builder().sslOptions(sslOptions);
            final var tcpClient = vertxTcpClientFactoryBuilder.build().createTcpClient();

            assertThat(tcpClient).isNotNull();
        }
    }

    private static String getSslFilePath(String file) {
        return Objects.requireNonNull(
            VertxTcpClientFactoryTest.class.getResource("/ssl/" + file),
            "File /ssl/" + file + " not found"
        ).getPath();
    }

    private static String getSslFileContent(String file) throws IOException {
        return new String(
            Objects.requireNonNull(
                VertxTcpClientFactoryTest.class.getResourceAsStream("/ssl/" + file),
                "File /ssl/" + file + " not found"
            ).readAllBytes()
        );
    }

    private static String getContentAsBase64(String file) throws IOException {
        return new String(
            Base64.getEncoder().encode(
                Objects.requireNonNull(
                    VertxTcpClientFactoryTest.class.getResourceAsStream("/ssl/" + file),
                    "File /ssl/" + file + " not found"
                ).readAllBytes()
            )
        );
    }

    private static final String TCP_CONFIG = """
        {
            "connectTimeout": 5000,
            "reconnectAttempts": 5,
            "reconnectInterval": 1000,
            "idleTimeout": 100,
            "readIdleTimeout": "150",
            "writeIdleTimeout": 250
        }""";

    private static final String PROXY_CONFIG = """
        {
            "enabled": true,
            "useSystemProxy": false,
            "host": "localhost",
            "port": 8080,
            "username": "user",
            "password": "pwd",
            "type": "SOCKS5"
        }""";
}
