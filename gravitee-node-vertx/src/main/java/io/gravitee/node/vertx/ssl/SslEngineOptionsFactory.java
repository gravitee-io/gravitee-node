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
import io.vertx.core.net.SSLEngineOptions;
import java.util.List;

/**
 * Picks the Vert.x TLS engine of a server or a client from its OpenSSL flag and its key exchange groups.
 */
public final class SslEngineOptionsFactory {

    private SslEngineOptionsFactory() {}

    /**
     * @param namedGroups the TLS key exchange groups to restrict the engine to, {@code null} for the JVM default.
     * @return the engine options, or {@code null} for the Vert.x default: the JDK engine with the JVM groups.
     */
    public static SSLEngineOptions create(boolean openssl, List<String> namedGroups) {
        if (namedGroups != null) {
            return openssl ? new NamedGroupsOpenSSLEngineOptions(namedGroups) : new NamedGroupsJdkSSLEngineOptions(namedGroups);
        }
        return openssl ? new OpenSSLEngineOptions() : null;
    }
}
