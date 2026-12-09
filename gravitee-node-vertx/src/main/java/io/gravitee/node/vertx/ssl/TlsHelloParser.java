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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads the key exchange of the hello messages (RFC 8446 section 4.1) and of the TLS 1.2 ECDHE server key exchange
 * (RFC 8422 section 5.4). Malformed input throws a {@link RuntimeException}, which the reader turns into "stop".
 */
final class TlsHelloParser {

    static final int CLIENT_HELLO = 1;
    static final int SERVER_HELLO = 2;
    static final int SERVER_KEY_EXCHANGE = 12;
    static final int SERVER_HELLO_DONE = 14;

    private static final int SERVER_NAME = 0;
    private static final int SUPPORTED_GROUPS = 10;
    private static final int SUPPORTED_VERSIONS = 43;
    private static final int KEY_SHARE = 51;
    private static final int TLS13 = 0x0304;
    private static final int NAMED_CURVE = 3;

    /** RFC 8446 section 4.1.3: the random of a ServerHello that is a HelloRetryRequest. */
    private static final byte[] HELLO_RETRY_REQUEST_RANDOM = {
        (byte) 0xcf,
        0x21,
        (byte) 0xad,
        0x74,
        (byte) 0xe5,
        (byte) 0x9a,
        0x61,
        0x11,
        (byte) 0xbe,
        0x1d,
        (byte) 0x8c,
        0x02,
        0x1e,
        0x65,
        (byte) 0xb8,
        (byte) 0x91,
        (byte) 0xc2,
        (byte) 0xa2,
        0x11,
        0x16,
        0x7a,
        (byte) 0xbb,
        (byte) 0x8c,
        0x5e,
        0x07,
        (byte) 0x9e,
        0x09,
        (byte) 0xe2,
        (byte) 0xc8,
        (byte) 0xa8,
        0x33,
        (byte) 0x9c,
    };

    record ClientHello(List<Integer> supportedGroups, List<Integer> keyShareGroups, String serverName) {}

    /**
     * @param group the group of the key share, {@code -1} when absent (TLS 1.2)
     */
    record ServerHello(boolean helloRetryRequest, boolean tls13, int group) {}

    private TlsHelloParser() {}

    static ClientHello clientHello(ByteBuffer body) {
        skip(body, 2 + 32);
        skip(body, u8(body));
        skip(body, u16(body));
        skip(body, u8(body));
        List<Integer> groups = List.of();
        List<Integer> keyShares = List.of();
        String serverName = null;
        if (body.hasRemaining()) {
            final ByteBuffer extensions = vector16(body);
            while (extensions.hasRemaining()) {
                final int type = u16(extensions);
                final ByteBuffer extension = vector16(extensions);
                switch (type) {
                    case SUPPORTED_GROUPS -> groups = u16List(vector16(extension));
                    case KEY_SHARE -> keyShares = keyShareGroups(vector16(extension));
                    case SERVER_NAME -> serverName = hostName(vector16(extension));
                    default -> {}
                }
            }
        }
        return new ClientHello(groups, keyShares, serverName);
    }

    static ServerHello serverHello(ByteBuffer body) {
        skip(body, 2);
        final byte[] random = new byte[32];
        body.get(random);
        skip(body, u8(body));
        skip(body, 2 + 1);
        boolean tls13 = false;
        int group = -1;
        if (body.hasRemaining()) {
            final ByteBuffer extensions = vector16(body);
            while (extensions.hasRemaining()) {
                final int type = u16(extensions);
                final ByteBuffer extension = vector16(extensions);
                switch (type) {
                    case SUPPORTED_VERSIONS -> tls13 = u16(extension) == TLS13;
                    case KEY_SHARE -> group = u16(extension);
                    default -> {}
                }
            }
        }
        return new ServerHello(Arrays.equals(random, HELLO_RETRY_REQUEST_RANDOM), tls13, group);
    }

    /**
     * @return the named curve of an ECDHE key exchange, {@code -1} for any other key exchange
     */
    static int serverKeyExchangeGroup(ByteBuffer body) {
        return body.remaining() >= 3 && u8(body) == NAMED_CURVE ? u16(body) : -1;
    }

    private static List<Integer> keyShareGroups(ByteBuffer shares) {
        final List<Integer> groups = new ArrayList<>();
        while (shares.hasRemaining()) {
            groups.add(u16(shares));
            skip(shares, u16(shares));
        }
        return groups;
    }

    private static String hostName(ByteBuffer names) {
        while (names.hasRemaining()) {
            final int type = u8(names);
            final ByteBuffer name = vector16(names);
            if (type == 0) {
                return StandardCharsets.US_ASCII.decode(name).toString();
            }
        }
        return null;
    }

    private static List<Integer> u16List(ByteBuffer buffer) {
        final List<Integer> values = new ArrayList<>();
        while (buffer.hasRemaining()) {
            values.add(u16(buffer));
        }
        return values;
    }

    private static ByteBuffer vector16(ByteBuffer buffer) {
        final int length = u16(buffer);
        final ByteBuffer vector = buffer.slice(buffer.position(), length);
        skip(buffer, length);
        return vector;
    }

    private static void skip(ByteBuffer buffer, int length) {
        buffer.position(buffer.position() + length);
    }

    private static int u8(ByteBuffer buffer) {
        return buffer.get() & 0xff;
    }

    private static int u16(ByteBuffer buffer) {
        return buffer.getShort() & 0xffff;
    }
}
