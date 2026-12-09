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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.gravitee.node.vertx.server.tcp.TestPki;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Feeds the capture the bytes of real JDK handshakes, and of hand-built hellos for what the JDK under test cannot
 * produce (post-quantum groups, GREASE, fragmented records, malformed input).
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class TlsHandshakeCaptureTest {

    private static final String SERVER_NAME = "a.example.test";
    private static final char[] PASSWORD = "secret".toCharArray();

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    @BeforeAll
    static void createContexts() throws Exception {
        final TestPki.Ident ca = TestPki.ca("ca");
        final TestPki.Ident leaf = TestPki.leaf(ca, SERVER_NAME, SERVER_NAME);

        final KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("leaf", leaf.keys().getPrivate(), PASSWORD, new Certificate[] { leaf.cert(), ca.cert() });
        final KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, PASSWORD);
        serverContext = SSLContext.getInstance("TLS");
        serverContext.init(kmf.getKeyManagers(), null, null);

        final TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(TestPki.trustOf(ca));
        clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, tmf.getTrustManagers(), null);
    }

    @Nested
    class Jdk_handshakes {

        @Test
        void should_record_the_offered_and_negotiated_groups_of_a_tls13_handshake() throws Exception {
            final TlsHandshakeCapture capture = handshake("TLSv1.3", List.of("x25519", "secp256r1"), List.of("x25519", "secp256r1"));

            final TlsHandshakeInfo info = capture.info();
            assertThat(info.offeredGroups()).containsExactly("x25519", "secp256r1");
            assertThat(info.keyShareGroups()).startsWith("x25519");
            assertThat(info.negotiatedGroup()).isEqualTo("x25519");
            assertThat(info.helloRetryRequest()).isFalse();
            assertThat(info.serverName()).isEqualTo(SERVER_NAME);
            assertThat(info.offeredPostQuantum()).isFalse();
            assertThat(info.negotiatedPostQuantum()).isFalse();
            assertThat(capture.isComplete()).isTrue();
        }

        @Test
        void should_record_a_hello_retry_request_when_the_server_rejects_every_key_share() throws Exception {
            // The JDK sends one key share per family (EC, XDH), so two EC groups leave the second without one.
            final TlsHandshakeCapture capture = handshake("TLSv1.3", List.of("secp384r1", "secp256r1"), List.of("secp256r1"));

            final TlsHandshakeInfo info = capture.info();
            assertThat(info.offeredGroups()).containsExactly("secp384r1", "secp256r1");
            assertThat(info.keyShareGroups()).containsExactly("secp384r1");
            assertThat(info.helloRetryRequest()).isTrue();
            assertThat(info.negotiatedGroup()).isEqualTo("secp256r1");
        }

        @Test
        void should_read_the_group_of_a_tls12_handshake_from_the_server_key_exchange() throws Exception {
            final TlsHandshakeCapture capture = handshake("TLSv1.2", List.of("secp384r1"), List.of("secp384r1"));

            final TlsHandshakeInfo info = capture.info();
            assertThat(info.offeredGroups()).containsExactly("secp384r1");
            assertThat(info.negotiatedGroup()).isEqualTo("secp384r1");
            assertThat(info.helloRetryRequest()).isFalse();
        }
    }

    @Nested
    class Hand_built_hellos {

        @Test
        void should_flag_a_post_quantum_offer_and_ignore_grease() {
            final TlsHandshakeCapture capture = new TlsHandshakeCapture();
            capture.clientBytes(record(clientHello(List.of(0x1a1a, 0x11ec, 0x001d), List.of(0x1a1a, 0x11ec), SERVER_NAME)));
            capture.serverBytes(record(serverHello(false, 0x11ec)));

            final TlsHandshakeInfo info = capture.info();
            assertThat(info.offeredGroups()).containsExactly("X25519MLKEM768", "x25519");
            assertThat(info.keyShareGroups()).containsExactly("X25519MLKEM768");
            assertThat(info.negotiatedGroup()).isEqualTo("X25519MLKEM768");
            assertThat(info.offeredPostQuantum()).isTrue();
            assertThat(info.negotiatedPostQuantum()).isTrue();
        }

        @Test
        void should_name_unknown_groups_by_their_code() {
            final TlsHandshakeCapture capture = new TlsHandshakeCapture();
            capture.clientBytes(record(clientHello(List.of(0x6399, 0x11eb, 0x11ed), List.of(0x6399), null)));

            final TlsHandshakeInfo info = capture.info();
            assertThat(info.offeredGroups()).containsExactly("0x6399", "SecP256r1MLKEM768", "SecP384r1MLKEM1024");
            assertThat(info.offeredPostQuantum()).isTrue();
            assertThat(info.serverName()).isNull();
        }

        @Test
        void should_reassemble_a_hello_split_across_records_and_reads() {
            final byte[] hello = clientHello(List.of(0x11ec, 0x001d), List.of(0x11ec), SERVER_NAME);
            final byte[] twoRecords = concat(record(Arrays.copyOfRange(hello, 0, 20)), record(Arrays.copyOfRange(hello, 20, hello.length)));

            final TlsHandshakeCapture capture = new TlsHandshakeCapture();
            for (byte b : twoRecords) {
                capture.clientBytes(new byte[] { b });
            }

            assertThat(capture.info().offeredGroups()).containsExactly("X25519MLKEM768", "x25519");
        }

        @Test
        void should_stop_reading_once_the_traffic_is_encrypted() {
            final TlsHandshakeCapture capture = new TlsHandshakeCapture();
            capture.clientBytes(concat(new byte[] { 23, 3, 3, 0, 1, 0 }, record(clientHello(List.of(0x001d), List.of(0x001d), null))));

            assertThat(capture.info().offeredGroups()).isEmpty();
        }
    }

    @Nested
    class Malformed_input {

        @Test
        void should_ignore_truncated_hellos() {
            final byte[] hello = clientHello(List.of(0x11ec), List.of(0x11ec), SERVER_NAME);
            final byte[] truncated = Arrays.copyOf(hello, hello.length - 7);
            // Lie about the length so the record and message look complete.
            truncated[1] = 0;
            truncated[2] = (byte) ((truncated.length - 4) >> 8);
            truncated[3] = (byte) (truncated.length - 4);

            final TlsHandshakeCapture capture = new TlsHandshakeCapture();
            assertThatCode(() -> capture.clientBytes(record(truncated))).doesNotThrowAnyException();
            assertThat(capture.info().offeredGroups()).isEmpty();
        }

        @Test
        void should_never_throw_on_random_bytes() {
            final Random random = new Random(42);
            for (int i = 0; i < 2_000; i++) {
                final byte[] garbage = new byte[random.nextInt(300)];
                random.nextBytes(garbage);
                if (garbage.length > 0 && random.nextBoolean()) {
                    garbage[0] = 22;
                }
                final TlsHandshakeCapture capture = new TlsHandshakeCapture();
                assertThatCode(() -> {
                    capture.clientBytes(garbage);
                    capture.serverBytes(garbage);
                    capture.info();
                }).doesNotThrowAnyException();
            }
        }

        @Test
        void should_give_up_on_records_larger_than_tls_allows() {
            final TlsHandshakeCapture capture = new TlsHandshakeCapture();
            capture.clientBytes(new byte[] { 22, 3, 1, (byte) 0xff, (byte) 0xff });

            assertThat(capture.isClientFlightDone()).isTrue();
        }
    }

    private static TlsHandshakeCapture handshake(String protocol, List<String> clientGroups, List<String> serverGroups) throws Exception {
        final SSLEngine client = clientContext.createSSLEngine(SERVER_NAME, 443);
        client.setUseClientMode(true);
        final SSLParameters clientParameters = client.getSSLParameters();
        clientParameters.setProtocols(new String[] { protocol });
        clientParameters.setNamedGroups(clientGroups.toArray(String[]::new));
        clientParameters.setServerNames(List.of(new SNIHostName(SERVER_NAME)));
        client.setSSLParameters(clientParameters);

        final SSLEngine server = serverContext.createSSLEngine();
        server.setUseClientMode(false);
        final SSLParameters serverParameters = server.getSSLParameters();
        serverParameters.setProtocols(new String[] { protocol });
        serverParameters.setNamedGroups(serverGroups.toArray(String[]::new));
        server.setSSLParameters(serverParameters);

        final TlsHandshakeCapture capture = new TlsHandshakeCapture();
        final int size = Math.max(client.getSession().getPacketBufferSize(), server.getSession().getPacketBufferSize());
        final ByteBuffer empty = ByteBuffer.allocate(0);
        final ByteBuffer appIn = ByteBuffer.allocate(client.getSession().getApplicationBufferSize());
        ByteBuffer toServer = ByteBuffer.allocate(size);
        ByteBuffer toClient = ByteBuffer.allocate(size);

        client.beginHandshake();
        server.beginHandshake();
        for (int round = 0; round < 100 && !(finished(client) && finished(server)); round++) {
            toServer = pump(client, empty, toServer, appIn, capture, true);
            toClient = pump(server, empty, toClient, appIn, capture, false);
            unwrapAll(server, toServer, appIn);
            unwrapAll(client, toClient, appIn);
        }
        assertThat(finished(client) && finished(server)).as("handshake finished").isTrue();
        return capture;
    }

    private static boolean finished(SSLEngine engine) {
        final HandshakeStatus status = engine.getHandshakeStatus();
        return status == HandshakeStatus.NOT_HANDSHAKING || status == HandshakeStatus.FINISHED;
    }

    private static ByteBuffer pump(
        SSLEngine engine,
        ByteBuffer empty,
        ByteBuffer out,
        ByteBuffer appIn,
        TlsHandshakeCapture capture,
        boolean fromClient
    ) throws Exception {
        runTasks(engine);
        while (engine.getHandshakeStatus() == HandshakeStatus.NEED_WRAP) {
            final ByteBuffer chunk = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
            engine.wrap(empty, chunk);
            chunk.flip();
            final byte[] bytes = new byte[chunk.remaining()];
            chunk.get(bytes);
            if (fromClient) {
                capture.clientBytes(bytes);
            } else {
                capture.serverBytes(bytes);
            }
            if (out.remaining() < bytes.length) {
                final ByteBuffer bigger = ByteBuffer.allocate(out.capacity() + bytes.length);
                out.flip();
                bigger.put(out);
                out = bigger;
            }
            out.put(bytes);
            runTasks(engine);
        }
        return out;
    }

    private static void unwrapAll(SSLEngine engine, ByteBuffer in, ByteBuffer appIn) throws Exception {
        in.flip();
        while (in.hasRemaining() && engine.getHandshakeStatus() == HandshakeStatus.NEED_UNWRAP) {
            appIn.clear();
            final int before = in.remaining();
            engine.unwrap(in, appIn);
            runTasks(engine);
            if (in.remaining() == before) {
                break;
            }
        }
        in.compact();
    }

    private static void runTasks(SSLEngine engine) {
        Runnable task;
        while ((task = engine.getDelegatedTask()) != null) {
            task.run();
        }
    }

    private static byte[] clientHello(List<Integer> groups, List<Integer> keyShares, String serverName) {
        final ByteArrayOutputStream extensions = new ByteArrayOutputStream();
        if (serverName != null) {
            final byte[] name = serverName.getBytes(StandardCharsets.US_ASCII);
            final ByteArrayOutputStream list = new ByteArrayOutputStream();
            list.write(0);
            u16(list, name.length);
            list.writeBytes(name);
            extension(extensions, 0, vector16(list.toByteArray()));
        }
        final ByteArrayOutputStream groupList = new ByteArrayOutputStream();
        groups.forEach(group -> u16(groupList, group));
        extension(extensions, 10, vector16(groupList.toByteArray()));
        final ByteArrayOutputStream shares = new ByteArrayOutputStream();
        keyShares.forEach(group -> {
            u16(shares, group);
            u16(shares, 32);
            shares.writeBytes(new byte[32]);
        });
        extension(extensions, 51, vector16(shares.toByteArray()));
        extension(extensions, 43, new byte[] { 2, 3, 4 });

        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        u16(body, 0x0303);
        body.writeBytes(new byte[32]);
        body.write(0);
        body.writeBytes(vector16(new byte[] { 0x13, 0x01 }));
        body.writeBytes(new byte[] { 1, 0 });
        body.writeBytes(vector16(extensions.toByteArray()));
        return handshakeMessage(1, body.toByteArray());
    }

    private static byte[] serverHello(boolean tls12, int group) {
        final ByteArrayOutputStream extensions = new ByteArrayOutputStream();
        if (!tls12) {
            extension(extensions, 43, new byte[] { 3, 4 });
            final ByteArrayOutputStream share = new ByteArrayOutputStream();
            u16(share, group);
            share.writeBytes(vector16(new byte[32]));
            extension(extensions, 51, share.toByteArray());
        }
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        u16(body, 0x0303);
        body.writeBytes(new byte[32]);
        body.write(0);
        u16(body, 0x1301);
        body.write(0);
        body.writeBytes(vector16(extensions.toByteArray()));
        return handshakeMessage(2, body.toByteArray());
    }

    private static byte[] handshakeMessage(int type, byte[] body) {
        final ByteArrayOutputStream message = new ByteArrayOutputStream();
        message.write(type);
        message.write(body.length >> 16);
        u16(message, body.length & 0xffff);
        message.writeBytes(body);
        return message.toByteArray();
    }

    private static byte[] record(byte[] fragment) {
        final ByteArrayOutputStream record = new ByteArrayOutputStream();
        record.writeBytes(new byte[] { 22, 3, 1 });
        u16(record, fragment.length);
        record.writeBytes(fragment);
        return record.toByteArray();
    }

    private static void extension(ByteArrayOutputStream out, int type, byte[] data) {
        u16(out, type);
        out.writeBytes(vector16(data));
    }

    private static byte[] vector16(byte[] data) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        u16(out, data.length);
        out.writeBytes(data);
        return out.toByteArray();
    }

    private static void u16(ByteArrayOutputStream out, int value) {
        out.write(value >> 8);
        out.write(value);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        final byte[] all = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, all, a.length, b.length);
        return all;
    }
}
