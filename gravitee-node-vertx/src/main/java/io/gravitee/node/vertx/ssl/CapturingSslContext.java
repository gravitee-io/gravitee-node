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

import java.security.KeyManagementException;
import java.security.SecureRandom;
import java.util.Objects;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

/**
 * Decorates a standard JSSE {@link SSLContext} so every {@link SSLEngine} it creates is wrapped in a
 * {@link CapturingSslEngine} that records {@link TlsHandshakeInfo} on the negotiated {@link SSLSession}.
 * <p>
 * Only {@link SSLEngine}-based transports (such as {@code java.net.http.HttpClient}, Kafka, and RabbitMQ NIO) are
 * captured; {@link #getSocketFactory()} and {@link #getServerSocketFactory()} delegate unwrapped.
 */
public class CapturingSslContext extends SSLContext {

    private CapturingSslContext(SSLContext delegate, @Nullable Consumer<SSLSession> onHandshakeComplete) {
        super(new CapturingSslContextSpi(delegate, onHandshakeComplete), delegate.getProvider(), delegate.getProtocol());
    }

    public static SSLContext wrap(SSLContext delegate) {
        return wrap(delegate, null);
    }

    public static SSLContext wrap(SSLContext delegate, @Nullable Consumer<SSLSession> onHandshakeComplete) {
        Objects.requireNonNull(delegate, "delegate must not be null");
        return new CapturingSslContext(delegate, onHandshakeComplete);
    }

    private static final class CapturingSslContextSpi extends SSLContextSpi {

        private final SSLContext delegate;
        private final Consumer<SSLSession> onHandshakeComplete;

        private CapturingSslContextSpi(SSLContext delegate, @Nullable Consumer<SSLSession> onHandshakeComplete) {
            this.delegate = delegate;
            this.onHandshakeComplete = onHandshakeComplete;
        }

        @Override
        protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom random) throws KeyManagementException {
            delegate.init(km, tm, random);
        }

        @Override
        protected SSLSocketFactory engineGetSocketFactory() {
            return delegate.getSocketFactory();
        }

        @Override
        protected SSLServerSocketFactory engineGetServerSocketFactory() {
            return delegate.getServerSocketFactory();
        }

        @Override
        protected SSLEngine engineCreateSSLEngine() {
            return new CapturingSslEngine(delegate.createSSLEngine(), onHandshakeComplete);
        }

        @Override
        protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return new CapturingSslEngine(delegate.createSSLEngine(host, port), onHandshakeComplete);
        }

        @Override
        protected SSLSessionContext engineGetServerSessionContext() {
            return delegate.getServerSessionContext();
        }

        @Override
        protected SSLSessionContext engineGetClientSessionContext() {
            return delegate.getClientSessionContext();
        }

        @Override
        protected SSLParameters engineGetDefaultSSLParameters() {
            return delegate.getDefaultSSLParameters();
        }

        @Override
        protected SSLParameters engineGetSupportedSSLParameters() {
            return delegate.getSupportedSSLParameters();
        }
    }
}
