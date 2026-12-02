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
package io.gravitee.node.vertx.client.http;

import io.gravitee.node.api.configuration.Configuration;
import io.gravitee.node.vertx.client.ssl.KeyStore;
import io.gravitee.node.vertx.client.ssl.SslOptions;
import io.gravitee.node.vertx.client.ssl.TrustAllTrustOptions;
import io.gravitee.node.vertx.client.ssl.TrustStore;
import io.gravitee.node.vertx.proxy.VertxProxyOptionsUtils;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.OpenSSLEngineOptions;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.ProxyType;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.rxjava3.core.http.HttpClient;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lombok.Builder;
import lombok.CustomLog;
import lombok.NonNull;

@CustomLog
@Builder
public class VertxHttpClientFactory {

    public static final int UNSECURE_PORT = 80;
    public static final int SECURE_PORT = 443;

    // Dummy {@link URLStreamHandler} implementation to avoid unknown protocol issue with default implementation (which knows how to handle only http and https protocol).
    public static final URLStreamHandler URL_HANDLER = new URLStreamHandler() {
        @Override
        protected URLConnection openConnection(URL u) {
            return null;
        }
    };
    protected static final String HTTP_SSL_OPENSSL_CONFIGURATION = "http.ssl.openssl";
    protected static final String HTTP_CLIENT_MAX_HEADER_SIZE_CONFIGURATION = "http.client.maxHeaderSize";
    protected static final String HTTP_CLIENT_MAX_CHUNK_SIZE_CONFIGURATION = "http.client.maxChunkSize";

    @NonNull
    private final Vertx vertx;

    @NonNull
    private final Configuration nodeConfiguration;

    private String name;
    private boolean shared;
    private String defaultTarget;
    private VertxHttpProxyOptions proxyOptions;
    private VertxHttpClientOptions httpOptions;
    private SslOptions sslOptions;

    public HttpClient createHttpClient() {
        if (httpOptions == null) {
            httpOptions = new VertxHttpClientOptions();
        }
        return vertx.createHttpClient(createHttpClientOptions(), createPoolOptions());
    }

    /**
     * Every client is created as a Vert.x shared client: Vert.x 5.0 keeps a non-shared client registered on the close
     * future of the context that created it even after {@code close()}, so clients built on each API deployment pile up
     * until the node stops. A shared client is registered through a nested close future that unregisters itself on close.
     * Callers that did not ask for sharing get a unique name, so they never share a pool with another client.
     * <p>
     * Fixed upstream in Vert.x 5.2: go back to plain non-shared clients when upgrading.
     */
    static String sharedClientName(boolean shared, String name) {
        if (shared) {
            return name;
        }
        return (name != null ? name : "gio-client") + "-" + UUID.randomUUID();
    }

    public static boolean isSecureProtocol(String protocol) {
        return protocol.charAt(protocol.length() - 1) == 's' && protocol.length() > 2;
    }

    public static URL buildUrl(String uri) {
        try {
            return new URL(null, uri, URL_HANDLER);
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("Target [" + uri + "] is not valid");
        }
    }

    public static int getPort(URL target, boolean isSecured) {
        final int defaultPort = isSecured ? SECURE_PORT : UNSECURE_PORT;
        return target.getPort() != -1 ? target.getPort() : defaultPort;
    }

    public static String toAbsoluteUri(RequestOptions requestOptions, String defaultHost, int defaultPort) {
        return (
            (Boolean.TRUE.equals(requestOptions.isSsl()) ? "https://" : "http://") +
            ((requestOptions.getHost() != null ? requestOptions.getHost() : defaultHost) +
                (requestOptions.getPort() != null ? ":" + requestOptions.getPort() : (defaultPort != -1 ? ":" + defaultPort : "")) +
                requestOptions.getURI())
        );
    }

    private PoolOptions createPoolOptions() {
        PoolOptions poolOptions = new PoolOptions();
        poolOptions.setHttp1MaxSize(httpOptions.getMaxConcurrentConnections());
        if (httpOptions.getVersion() == VertxHttpProtocolVersion.HTTP_2) {
            poolOptions.setHttp2MaxSize(httpOptions.getMaxConcurrentConnections());
        }
        poolOptions
            .setMaxWaitQueueSize(httpOptions.getMaxWaitQueueSize())
            .setMaxLifetime((int) httpOptions.getMaxConnectionLifetime())
            .setMaxLifetimeUnit(TimeUnit.MILLISECONDS);
        return poolOptions;
    }

    private io.vertx.core.http.HttpClientOptions createHttpClientOptions() {
        io.vertx.core.http.HttpClientOptions options = new io.vertx.core.http.HttpClientOptions();

        options
            .setPipelining(httpOptions.isPipelining())
            .setKeepAlive(httpOptions.isKeepAlive())
            .setIdleTimeout((int) (httpOptions.getIdleTimeout() / 1000))
            .setKeepAliveTimeout((int) (httpOptions.getKeepAliveTimeout() / 1000))
            .setConnectTimeout((int) httpOptions.getConnectTimeout())
            .setDecompressionSupported(httpOptions.isUseCompression())
            .setMaxHeaderSize(
                nodeConfiguration.getProperty(
                    HTTP_CLIENT_MAX_HEADER_SIZE_CONFIGURATION,
                    Integer.class,
                    httpOptions.getMaxHeaderSize()
                )
            )
            .setMaxChunkSize(
                nodeConfiguration.getProperty(HTTP_CLIENT_MAX_CHUNK_SIZE_CONFIGURATION, Integer.class, httpOptions.getMaxChunkSize())
            );

        if (httpOptions.getVersion() == VertxHttpProtocolVersion.HTTP_2) {
            options
                .setProtocolVersion(HttpVersion.HTTP_2)
                .setHttp2ClearTextUpgrade(httpOptions.isClearTextUpgrade())
                .setHttp2KeepAliveTimeout((int) (httpOptions.getKeepAliveTimeout() / 1000));

            if (httpOptions.getHttp2MultiplexingLimit() != VertxHttpClientOptions.DEFAULT_HTTP2_MULTIPLEXING_LIMIT) {
                options.setHttp2MultiplexingLimit(httpOptions.getHttp2MultiplexingLimit());
                options.getInitialSettings().setMaxConcurrentStreams(httpOptions.getHttp2MultiplexingLimit());
            }

            if (httpOptions.getHttp2ConnectionWindowSize() != VertxHttpClientOptions.DEFAULT_HTTP2_CONNECTION_WINDOW_SIZE) {
                // Http2 connection window size for flow control with the data received from the server.
                options.setHttp2ConnectionWindowSize(httpOptions.getHttp2ConnectionWindowSize());
            }

            // Http2 stream window size for flow control with the data received from the server.
            if (httpOptions.getHttp2StreamWindowSize() != VertxHttpClientOptions.DEFAULT_HTTP2_STREAM_WINDOW_SIZE) {
                options.getInitialSettings().setInitialWindowSize(httpOptions.getHttp2StreamWindowSize());
            }

            // Http2 stream max frame size for the data frames received from the server.
            if (httpOptions.getHttp2MaxFrameSize() != VertxHttpClientOptions.DEFAULT_MAX_FRAME_SIZE) {
                options.getInitialSettings().setMaxFrameSize(httpOptions.getHttp2MaxFrameSize());
            }
        }

        final URL target = buildUrl(defaultTarget);

        configureHttpProxy(options);
        configureSsl(options, target);

        final String clientName = sharedClientName(shared, name);
        if (clientName != null) {
            options.setName(clientName);
        }

        return options
            .setShared(true)
            .setDefaultPort(getPort(target, isSecureProtocol(target.getProtocol())))
            .setDefaultHost(target.getHost());
    }

    private void configureHttpProxy(final io.vertx.core.http.HttpClientOptions options) {
        if (proxyOptions != null && proxyOptions.isEnabled()) {
            if (proxyOptions.isUseSystemProxy()) {
                setSystemProxy(options);
            } else {
                ProxyOptions vertxProxyOptions;
                vertxProxyOptions = new ProxyOptions();
                vertxProxyOptions.setHost(this.proxyOptions.getHost());
                vertxProxyOptions.setPort(this.proxyOptions.getPort());
                vertxProxyOptions.setUsername(this.proxyOptions.getUsername());
                vertxProxyOptions.setPassword(this.proxyOptions.getPassword());
                vertxProxyOptions.setType(ProxyType.valueOf(this.proxyOptions.getType().name()));
                options.setProxyOptions(vertxProxyOptions);
            }
        }
    }

    private void configureSsl(final io.vertx.core.http.HttpClientOptions options, final URL target) {
        if (isSecureProtocol(target.getProtocol())) {
            // Configure SSL.
            options.setSsl(true);

            if (Boolean.TRUE.equals(nodeConfiguration.getProperty(HTTP_SSL_OPENSSL_CONFIGURATION, Boolean.class, false))) {
                options.setSslEngineOptions(new OpenSSLEngineOptions());
            }

            if (sslOptions != null) {
                options.setVerifyHost(sslOptions.effectiveVerifyHost());

                try {
                    // Client truststore configuration (trust server certificate).
                    sslOptions.trustStore().flatMap(TrustStore::trustOptions).ifPresent(options::setTrustOptions);

                    // Client keystore configuration (client certificate for mtls).
                    sslOptions.keyStore().flatMap(KeyStore::keyCertOptions).ifPresent(options::setKeyCertOptions);
                } catch (KeyStore.KeyStoreCertOptionsException | TrustStore.TrustOptionsException e) {
                    throw new IllegalArgumentException(e.getMessage() + " for " + target);
                }

                if (sslOptions.isTrustAll()) {
                    TrustAllTrustOptions.applyTo(options);
                }
            }
        }

        options.setUseAlpn(true);
    }

    private void setSystemProxy(final io.vertx.core.http.HttpClientOptions options) {
        try {
            options.setProxyOptions(VertxProxyOptionsUtils.buildProxyOptions(nodeConfiguration));
        } catch (Exception e) {
            log.warn(
                "HttpClient (name[{}] target[{}]) requires a system proxy to be defined but some configurations are missing or not well defined: {}",
                name,
                defaultTarget,
                e.getMessage()
            );
            log.warn("Ignoring system proxy");
        }
    }
}
