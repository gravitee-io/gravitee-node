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

import io.vertx.core.net.OpenSSLEngineOptions;
import io.vertx.core.spi.tls.SslContextFactory;
import java.util.List;

/**
 * OpenSSL engine that records the key exchange of every handshake (see {@link TlsHandshakeInfo}), optionally
 * restricted to the given TLS key exchange groups. It extends {@link OpenSSLEngineOptions} so that Vert.x keeps
 * checking that OpenSSL is available for it.
 */
public class GraviteeOpenSSLEngineOptions extends OpenSSLEngineOptions {

    private final String[] namedGroups;

    /**
     * @param namedGroups the TLS key exchange groups to restrict the engine to, {@code null} for the OpenSSL default
     */
    public GraviteeOpenSSLEngineOptions(List<String> namedGroups) {
        this.namedGroups = GraviteeSslContextFactory.toNamedGroups(namedGroups);
    }

    private GraviteeOpenSSLEngineOptions(GraviteeOpenSSLEngineOptions other) {
        super(other);
        this.namedGroups = other.namedGroups;
    }

    @Override
    public SslContextFactory sslContextFactory() {
        return new GraviteeSslContextFactory(super.sslContextFactory(), namedGroups);
    }

    // Vert.x copies the server options, engine included: a copy that lost the groups would silently drop them.
    @Override
    public GraviteeOpenSSLEngineOptions copy() {
        return new GraviteeOpenSSLEngineOptions(this);
    }
}
