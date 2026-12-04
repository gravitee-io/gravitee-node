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

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.DelegatingSslContext;
import io.netty.handler.ssl.SslContext;
import io.vertx.core.spi.tls.SslContextFactory;
import java.util.List;
import java.util.Set;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;

/**
 * Sets the TLS key exchange groups on every engine of the contexts built by the Vert.x factory it decorates. Both
 * the JDK and the OpenSSL engines read them from {@link SSLParameters#getNamedGroups()}.
 * <p>
 * Every setter is forwarded: one that Vert.x adds to {@link SslContextFactory} in a later version is not, until it
 * is forwarded here too.
 */
final class NamedGroupsSslContextFactory implements SslContextFactory {

    private final SslContextFactory delegate;
    private final String[] namedGroups;

    NamedGroupsSslContextFactory(SslContextFactory delegate, String[] namedGroups) {
        this.delegate = delegate;
        this.namedGroups = namedGroups;
    }

    static String[] requireNamedGroups(List<String> namedGroups) {
        if (namedGroups == null || namedGroups.isEmpty()) {
            throw new IllegalArgumentException("ssl.namedGroups must list at least one TLS key exchange group");
        }
        return namedGroups.toArray(String[]::new);
    }

    @Override
    public SslContextFactory useAlpn(boolean useAlpn) {
        delegate.useAlpn(useAlpn);
        return this;
    }

    @Override
    public SslContextFactory clientAuth(ClientAuth clientAuth) {
        delegate.clientAuth(clientAuth);
        return this;
    }

    @Override
    public SslContextFactory forClient(boolean forClient) {
        delegate.forClient(forClient);
        return this;
    }

    @Override
    public SslContextFactory keyMananagerFactory(KeyManagerFactory keyManagerFactory) {
        delegate.keyMananagerFactory(keyManagerFactory);
        return this;
    }

    @Override
    public SslContextFactory trustManagerFactory(TrustManagerFactory trustManagerFactory) {
        delegate.trustManagerFactory(trustManagerFactory);
        return this;
    }

    @Override
    public SslContextFactory enabledCipherSuites(Set<String> enabledCipherSuites) {
        delegate.enabledCipherSuites(enabledCipherSuites);
        return this;
    }

    @Override
    public SslContextFactory applicationProtocols(List<String> applicationProtocols) {
        delegate.applicationProtocols(applicationProtocols);
        return this;
    }

    @Override
    public SslContextFactory serverName(String serverName) {
        delegate.serverName(serverName);
        return this;
    }

    @Override
    public SslContext create() throws SSLException {
        return new DelegatingSslContext(delegate.create()) {
            @Override
            protected void initEngine(SSLEngine engine) {
                final SSLParameters parameters = engine.getSSLParameters();
                parameters.setNamedGroups(namedGroups);
                engine.setSSLParameters(parameters);
            }
        };
    }
}
