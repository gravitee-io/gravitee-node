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

import java.util.List;
import java.util.Optional;
import javax.net.ssl.SSLSession;

/**
 * The key exchange of a TLS handshake, as read from its ClientHello and ServerHello. Neither the JDK nor Netty expose
 * what the client offered, and the JDK does not expose the negotiated group either.
 * <p>
 * The servers and clients of this module attach it to their {@link SSLSession} once the handshake succeeds; read it
 * with {@link #from(SSLSession)}. A resumed session carries the facts of its latest handshake.
 *
 * @param offeredGroups the groups the client supports, in its order of preference, GREASE values removed
 * @param keyShareGroups the groups the client sent a key share for in its first ClientHello
 * @param negotiatedGroup the group the server picked, {@code null} when unknown (e.g. TLS 1.2 session resumption)
 * @param helloRetryRequest whether the server asked the client for another key share
 * @param serverName the SNI host name the client asked for, {@code null} when none
 */
public record TlsHandshakeInfo(
    List<String> offeredGroups,
    List<String> keyShareGroups,
    String negotiatedGroup,
    boolean helloRetryRequest,
    String serverName
) {
    public static final String SESSION_KEY = "io.gravitee.node.vertx.ssl.TlsHandshakeInfo";

    public TlsHandshakeInfo {
        offeredGroups = List.copyOf(offeredGroups);
        keyShareGroups = List.copyOf(keyShareGroups);
    }

    public static Optional<TlsHandshakeInfo> from(SSLSession session) {
        if (session == null) {
            return Optional.empty();
        }
        return session.getValue(SESSION_KEY) instanceof TlsHandshakeInfo info ? Optional.of(info) : Optional.empty();
    }

    /** Whether the client offered at least one post-quantum or hybrid group, e.g. {@code X25519MLKEM768}. */
    public boolean offeredPostQuantum() {
        return offeredGroups.stream().anyMatch(TlsNamedGroups::isPostQuantum);
    }

    /** Whether the handshake agreed on a post-quantum or hybrid group. */
    public boolean negotiatedPostQuantum() {
        return TlsNamedGroups.isPostQuantum(negotiatedGroup);
    }
}
