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

import io.vertx.core.net.OpenSSLEngineOptions;
import io.vertx.core.spi.tls.SslContextFactory;
import java.util.List;

/**
 * OpenSSL engine restricted to the given TLS key exchange groups. It extends {@link OpenSSLEngineOptions} so that
 * Vert.x keeps checking that OpenSSL and its ALPN support are available.
 */
public class NamedGroupsOpenSSLEngineOptions extends OpenSSLEngineOptions {

    private final String[] namedGroups;

    public NamedGroupsOpenSSLEngineOptions(List<String> namedGroups) {
        this.namedGroups = NamedGroupsSslContextFactory.requireNamedGroups(namedGroups);
    }

    private NamedGroupsOpenSSLEngineOptions(NamedGroupsOpenSSLEngineOptions other) {
        super(other);
        this.namedGroups = other.namedGroups;
    }

    @Override
    public SslContextFactory sslContextFactory() {
        return new NamedGroupsSslContextFactory(super.sslContextFactory(), namedGroups);
    }

    // Vert.x copies the server options, engine included: a copy that lost the groups would silently drop them.
    @Override
    public NamedGroupsOpenSSLEngineOptions copy() {
        return new NamedGroupsOpenSSLEngineOptions(this);
    }
}
