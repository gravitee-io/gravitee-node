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

import java.nio.ByteBuffer;
import java.util.List;

/**
 * Follows both directions of one TLS handshake and builds its {@link TlsHandshakeInfo}. Not thread-safe: a channel
 * feeds it from its event loop.
 */
final class TlsHandshakeCapture {

    private final TlsHandshakeMessageReader clientFlight = new TlsHandshakeMessageReader(this::onClientMessage);
    private final TlsHandshakeMessageReader serverFlight = new TlsHandshakeMessageReader(this::onServerMessage);

    private List<Integer> offeredGroups = List.of();
    private List<Integer> keyShareGroups;
    private String serverName;
    private int negotiatedGroup = -1;
    private boolean helloRetryRequest;

    void clientBytes(byte[] bytes) {
        clientFlight.read(bytes);
    }

    void clientBytes(ByteBuffer buffer, int index, int length) {
        readFromBuffer(clientFlight, buffer, index, length);
    }

    void serverBytes(byte[] bytes) {
        serverFlight.read(bytes);
    }

    void serverBytes(ByteBuffer buffer, int index, int length) {
        readFromBuffer(serverFlight, buffer, index, length);
    }

    private static void readFromBuffer(TlsHandshakeMessageReader flight, ByteBuffer buffer, int index, int length) {
        int offset = index;
        int remaining = length;
        while (remaining > 0 && !flight.isDone()) {
            final int capacity = flight.remainingCapacity();
            if (capacity <= 0) {
                flight.stop();
                return;
            }
            final int toCopy = Math.min(remaining, capacity);
            final byte[] bytes = new byte[toCopy];
            buffer.get(offset, bytes);
            flight.read(bytes);
            offset += toCopy;
            remaining -= toCopy;
        }
    }

    boolean isClientFlightDone() {
        return clientFlight.isDone();
    }

    boolean isServerFlightDone() {
        return serverFlight.isDone();
    }

    boolean isComplete() {
        return isClientFlightDone() && isServerFlightDone();
    }

    TlsHandshakeInfo info() {
        return new TlsHandshakeInfo(
            names(offeredGroups),
            keyShareGroups == null ? List.of() : names(keyShareGroups),
            negotiatedGroup >= 0 ? TlsNamedGroups.name(negotiatedGroup) : null,
            helloRetryRequest,
            serverName
        );
    }

    private boolean onClientMessage(int type, ByteBuffer body) {
        if (type != TlsHelloParser.CLIENT_HELLO) {
            return false;
        }
        final TlsHelloParser.ClientHello hello = TlsHelloParser.clientHello(body);
        offeredGroups = hello.supportedGroups();
        if (keyShareGroups == null) {
            keyShareGroups = hello.keyShareGroups();
        }
        serverName = hello.serverName();
        // A second ClientHello follows a HelloRetryRequest.
        return true;
    }

    private boolean onServerMessage(int type, ByteBuffer body) {
        switch (type) {
            case TlsHelloParser.SERVER_HELLO -> {
                final TlsHelloParser.ServerHello hello = TlsHelloParser.serverHello(body);
                if (hello.group() >= 0) {
                    negotiatedGroup = hello.group();
                }
                if (hello.helloRetryRequest()) {
                    helloRetryRequest = true;
                    return true;
                }
                // TLS 1.3 encrypts everything after the ServerHello; TLS 1.2 sends its key exchange in clear.
                return !hello.tls13();
            }
            case TlsHelloParser.SERVER_KEY_EXCHANGE -> {
                final int group = TlsHelloParser.serverKeyExchangeGroup(body);
                if (group >= 0) {
                    negotiatedGroup = group;
                }
                return false;
            }
            case TlsHelloParser.SERVER_HELLO_DONE -> {
                return false;
            }
            default -> {
                return true;
            }
        }
    }

    private static List<String> names(List<Integer> codes) {
        return codes
            .stream()
            .filter(code -> !TlsNamedGroups.isGrease(code))
            .map(TlsNamedGroups::name)
            .toList();
    }
}
