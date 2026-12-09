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

import java.util.Map;
import java.util.Set;

/**
 * IANA TLS supported groups, named as the JDK names them in {@code jdk.tls.namedGroups}.
 */
final class TlsNamedGroups {

    private static final Map<Integer, String> NAMES = Map.ofEntries(
        Map.entry(0x0017, "secp256r1"),
        Map.entry(0x0018, "secp384r1"),
        Map.entry(0x0019, "secp521r1"),
        Map.entry(0x001d, "x25519"),
        Map.entry(0x001e, "x448"),
        Map.entry(0x0100, "ffdhe2048"),
        Map.entry(0x0101, "ffdhe3072"),
        Map.entry(0x0102, "ffdhe4096"),
        Map.entry(0x0103, "ffdhe6144"),
        Map.entry(0x0104, "ffdhe8192"),
        Map.entry(0x0200, "MLKEM512"),
        Map.entry(0x0201, "MLKEM768"),
        Map.entry(0x0202, "MLKEM1024"),
        Map.entry(0x11eb, "SecP256r1MLKEM768"),
        Map.entry(0x11ec, "X25519MLKEM768"),
        Map.entry(0x11ed, "SecP384r1MLKEM1024")
    );

    private static final Set<String> POST_QUANTUM = Set.of(
        "MLKEM512",
        "MLKEM768",
        "MLKEM1024",
        "SecP256r1MLKEM768",
        "X25519MLKEM768",
        "SecP384r1MLKEM1024"
    );

    private TlsNamedGroups() {}

    static String name(int code) {
        final String name = NAMES.get(code);
        return name != null ? name : String.format("0x%04x", code);
    }

    /** RFC 8701 reserves these codes so that peers keep tolerating unknown values; they carry no information. */
    static boolean isGrease(int code) {
        return (code & 0x0f0f) == 0x0a0a && (code >> 8) == (code & 0xff);
    }

    static boolean isPostQuantum(String name) {
        return name != null && POST_QUANTUM.stream().anyMatch(name::equalsIgnoreCase);
    }
}
