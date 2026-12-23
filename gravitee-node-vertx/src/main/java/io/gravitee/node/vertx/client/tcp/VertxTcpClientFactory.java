package io.gravitee.node.vertx.client.tcp;

import io.gravitee.node.api.configuration.Configuration;
import io.gravitee.node.vertx.client.ssl.KeyStore;
import io.gravitee.node.vertx.client.ssl.SslOptions;
import io.gravitee.node.vertx.client.ssl.TrustAllTrustOptions;
import io.gravitee.node.vertx.client.ssl.TrustStore;
import io.gravitee.node.vertx.proxy.VertxProxyOptionsUtils;
import io.gravitee.node.vertx.ssl.SslEngineOptionsFactory;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.ProxyType;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.rxjava3.core.net.NetClient;
import java.util.concurrent.TimeUnit;
import lombok.Builder;
import lombok.CustomLog;
import lombok.NonNull;

@CustomLog
@Builder
public class VertxTcpClientFactory {

    protected static final String TCP_SSL_OPENSSL_CONFIGURATION = "tcp.ssl.openssl";

    @NonNull
    private final Vertx vertx;

    @NonNull
    private final Configuration nodeConfiguration;

    private final VertxTcpTarget tcpTarget;
    private VertxTcpClientOptions tcpOptions;
    private SslOptions sslOptions;
    private VertxTcpProxyOptions proxyOptions;

    public NetClient createTcpClient() {
        return vertx.createNetClient(createNetClientOptions());
    }

    NetClientOptions createNetClientOptions() {
        if (tcpOptions == null) {
            tcpOptions = new VertxTcpClientOptions();
        }
        var clientOptions = new NetClientOptions().setMetricsName("tcp-client");
        clientOptions
            .setConnectTimeout(tcpOptions.getConnectTimeout())
            .setReconnectAttempts(tcpOptions.getReconnectAttempts())
            .setReconnectInterval(tcpOptions.getReconnectInterval())
            .setIdleTimeout(tcpOptions.getIdleTimeout())
            .setIdleTimeoutUnit(TimeUnit.MILLISECONDS)
            .setReadIdleTimeout(tcpOptions.getIdleTimeout())
            .setWriteIdleTimeout(tcpOptions.getWriteIdleTimeout())
            .setTcpKeepAlive(tcpOptions.isTcpKeepAlive())
            .setTcpCork(tcpOptions.isTcpCork())
            .setTcpFastOpen(tcpOptions.isTcpFastOpen())
            .setTcpNoDelay(tcpOptions.isTcpNoDelay())
            .setTcpQuickAck(tcpOptions.isTcpQuickAck())
            .setReuseAddress(tcpOptions.isReuseAddress())
            .setReusePort(tcpOptions.isReusePort())
            .setSoLinger(tcpOptions.getSoLinger())
            .setSendBufferSize(tcpOptions.getSendBufferSize())
            .setReceiveBufferSize(tcpOptions.getReceiveBufferSize());

        configureSsl(clientOptions);
        configureTcpProxy(clientOptions);

        return clientOptions;
    }

    private void configureTcpProxy(NetClientOptions clientOptions) {
        if (proxyOptions != null && proxyOptions.isEnabled()) {
            if (proxyOptions.isUseSystemProxy()) {
                setSystemProxy(clientOptions);
            } else {
                ProxyOptions newProxyOptions = new ProxyOptions();
                newProxyOptions.setHost(proxyOptions.getHost());
                newProxyOptions.setPort(proxyOptions.getPort());
                newProxyOptions.setUsername(proxyOptions.getUsername());
                newProxyOptions.setPassword(proxyOptions.getPassword());
                newProxyOptions.setType(ProxyType.valueOf(this.proxyOptions.getType().name()));
                clientOptions.setProxyOptions(newProxyOptions);
            }
        }
    }

    private void setSystemProxy(NetClientOptions clientOptions) {
        try {
            clientOptions.setProxyOptions(VertxProxyOptionsUtils.buildProxyOptions(nodeConfiguration));
        } catch (Exception e) {
            log.warn(
                "TcpClient (target[{}]) requires a system proxy to be defined but some configurations are missing or not well defined: {}",
                tcpTarget,
                e.getMessage()
            );
            log.warn("Ignoring system proxy");
        }
    }

    private void configureSsl(final NetClientOptions clientOptions) {
        final boolean secured = tcpTarget != null && tcpTarget.isSecured();
        clientOptions.setSsl(secured);
        if (sslOptions != null) {
            // FIXME: we should avoid using APIM property at node level.
            sslOptions.setOpenSsl(
                Boolean.TRUE.equals(nodeConfiguration.getProperty(TCP_SSL_OPENSSL_CONFIGURATION, Boolean.class, sslOptions.isOpenSsl()))
            );
            try {
                configureSslClientOption(clientOptions, sslOptions);
            } catch (KeyStore.KeyStoreCertOptionsException | TrustStore.TrustOptionsException e) {
                throw new IllegalArgumentException(e.getMessage() + " for " + tcpTarget);
            }
        } else if (secured) {
            // FIXME: we should avoid using APIM property at node level.
            final boolean openSsl = Boolean.TRUE.equals(nodeConfiguration.getProperty(TCP_SSL_OPENSSL_CONFIGURATION, Boolean.class, false));
            clientOptions.setSslEngineOptions(SslEngineOptionsFactory.create(openSsl, null));
            // Vert.x 5 NetClient requires initialized ClientSSLOptions with a non-null hostnameVerificationAlgorithm.
            clientOptions.setHostnameVerificationAlgorithm("");
        }
    }

    public static void configureSslClientOption(NetClientOptions clientOptions, SslOptions sslOptions)
        throws KeyStore.KeyStoreCertOptionsException, TrustStore.TrustOptionsException {
        if (sslOptions == null) {
            clientOptions.setSslEngineOptions(SslEngineOptionsFactory.create(false, null));
            clientOptions.setHostnameVerificationAlgorithm("");
            return;
        }
        clientOptions.setSslEngineOptions(SslEngineOptionsFactory.create(sslOptions.isOpenSsl(), sslOptions.getNamedGroups()));

        final String hostnameVerificationAlgorithm = sslOptions.getHostnameVerificationAlgorithm();
        if (sslOptions.isTrustAll() || hostnameVerificationAlgorithm == null || "NONE".equalsIgnoreCase(hostnameVerificationAlgorithm)) {
            clientOptions.setHostnameVerificationAlgorithm("");
        } else {
            clientOptions.setHostnameVerificationAlgorithm(hostnameVerificationAlgorithm);
        }

        if (sslOptions.isTrustAll()) {
            TrustAllTrustOptions.applyTo(clientOptions);
        } else {
            // Client truststore configuration (trust server certificate).
            sslOptions.trustStore().flatMap(TrustStore::trustOptions).ifPresent(clientOptions::setTrustOptions);
        }

        // Client keystore configuration (client certificate for mtls).
        sslOptions.keyStore().flatMap(KeyStore::keyCertOptions).ifPresent(clientOptions::setKeyCertOptions);
    }
}
