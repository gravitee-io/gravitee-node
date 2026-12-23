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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.gravitee.node.vertx.server.tcp.TestPki;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class CapturingSslEngineTest {

    private static final String SERVER_NAME = "pqc.example.test";
    private static final char[] PASSWORD = "secret".toCharArray();

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    @BeforeAll
    static void createContexts() throws Exception {
        final TestPki.Ident ca = TestPki.ca("capturing-engine-ca");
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

    @Test
    void should_capture_tls13_post_quantum_handshake_on_client_and_invoke_callback_once() throws Exception {
        assumeTrue(Runtime.version().feature() >= 24, "X25519MLKEM768 requires JDK 24+");

        final AtomicInteger callbackCount = new AtomicInteger();
        final AtomicReference<SSLSession> callbackSession = new AtomicReference<>();

        final SSLEngine rawClient = clientContext.createSSLEngine(SERVER_NAME, 443);
        rawClient.setUseClientMode(true);
        configureEngine(rawClient, "TLSv1.3", List.of("X25519MLKEM768", "x25519"), SERVER_NAME);
        final CapturingSslEngine client = new CapturingSslEngine(rawClient, session -> {
            callbackCount.incrementAndGet();
            callbackSession.set(session);
        });

        final SSLEngine server = serverContext.createSSLEngine();
        server.setUseClientMode(false);
        configureEngine(server, "TLSv1.3", List.of("X25519MLKEM768", "x25519"), null);

        runHandshake(client, server, false);

        final TlsHandshakeInfo info = TlsHandshakeInfo.from(client.getSession()).orElseThrow();
        assertThat(client.getSession().getValue(TlsHandshakeInfo.SESSION_KEY)).isSameAs(info);
        assertThat(info.offeredGroups()).containsExactly("X25519MLKEM768", "x25519");
        assertThat(info.negotiatedGroup()).isEqualTo("X25519MLKEM768");
        assertThat(info.offeredPostQuantum()).isTrue();
        assertThat(info.negotiatedPostQuantum()).isTrue();
        assertThat(info.helloRetryRequest()).isFalse();
        assertThat(info.serverName()).isEqualTo(SERVER_NAME);

        assertThat(callbackCount.get()).isEqualTo(1);
        assertThat(callbackSession.get()).isNotNull();
        assertThat(TlsHandshakeInfo.from(callbackSession.get())).contains(info);

        // Exchange application data and trigger a TLS 1.3 post-handshake key update; captured info and callback count must stay stable.
        final String roundTripped = exchangeAppData(client, server, "hello-pqc-payload", false);
        assertThat(roundTripped).isEqualTo("hello-pqc-payload");

        client.beginHandshake();
        runHandshake(client, server, false);

        assertThat(callbackCount.get()).isEqualTo(1);
        assertThat(TlsHandshakeInfo.from(client.getSession())).contains(info);
    }

    @Test
    void should_capture_tls12_classical_handshake_on_client() throws Exception {
        final AtomicInteger callbackCount = new AtomicInteger();

        final SSLEngine rawClient = clientContext.createSSLEngine(SERVER_NAME, 443);
        rawClient.setUseClientMode(true);
        configureEngine(rawClient, "TLSv1.2", List.of("secp256r1"), SERVER_NAME);
        final CapturingSslEngine client = new CapturingSslEngine(rawClient, session -> callbackCount.incrementAndGet());

        final SSLEngine server = serverContext.createSSLEngine();
        server.setUseClientMode(false);
        configureEngine(server, "TLSv1.2", List.of("secp256r1"), null);

        runHandshake(client, server, false);

        final TlsHandshakeInfo info = TlsHandshakeInfo.from(client.getSession()).orElseThrow();
        assertThat(info.offeredGroups()).containsExactly("secp256r1");
        assertThat(info.negotiatedGroup()).isEqualTo("secp256r1");
        assertThat(info.offeredPostQuantum()).isFalse();
        assertThat(info.negotiatedPostQuantum()).isFalse();
        assertThat(info.helloRetryRequest()).isFalse();
        assertThat(info.serverName()).isEqualTo(SERVER_NAME);
        assertThat(callbackCount.get()).isEqualTo(1);
    }

    @Test
    void should_capture_sni_and_groups_on_server_side_engine() throws Exception {
        final AtomicInteger serverCallbacks = new AtomicInteger();

        final SSLEngine client = clientContext.createSSLEngine(SERVER_NAME, 443);
        client.setUseClientMode(true);
        configureEngine(client, "TLSv1.3", List.of("x25519", "secp256r1"), SERVER_NAME);

        final SSLEngine rawServer = serverContext.createSSLEngine();
        rawServer.setUseClientMode(false);
        configureEngine(rawServer, "TLSv1.3", List.of("x25519", "secp256r1"), null);
        final CapturingSslEngine server = new CapturingSslEngine(rawServer, session -> serverCallbacks.incrementAndGet());

        runHandshake(client, server, false);

        final TlsHandshakeInfo info = TlsHandshakeInfo.from(server.getSession()).orElseThrow();
        assertThat(info.serverName()).isEqualTo(SERVER_NAME);
        assertThat(info.offeredGroups()).containsExactly("x25519", "secp256r1");
        assertThat(info.negotiatedGroup()).isEqualTo("x25519");
        assertThat(serverCallbacks.get()).isEqualTo(1);
    }

    @Test
    void should_capture_hello_retry_request_on_both_sides() throws Exception {
        final CapturingSslEngine client = new CapturingSslEngine(clientContext.createSSLEngine(SERVER_NAME, 443));
        client.setUseClientMode(true);
        configureEngine(client, "TLSv1.3", List.of("secp384r1", "secp256r1"), SERVER_NAME);

        final CapturingSslEngine server = new CapturingSslEngine(serverContext.createSSLEngine());
        server.setUseClientMode(false);
        configureEngine(server, "TLSv1.3", List.of("secp256r1"), null);

        runHandshake(client, server, false);

        final TlsHandshakeInfo clientInfo = TlsHandshakeInfo.from(client.getSession()).orElseThrow();
        final TlsHandshakeInfo serverInfo = TlsHandshakeInfo.from(server.getSession()).orElseThrow();
        assertThat(clientInfo.offeredGroups()).containsExactly("secp384r1", "secp256r1");
        assertThat(clientInfo.keyShareGroups()).containsExactly("secp384r1");
        assertThat(clientInfo.negotiatedGroup()).isEqualTo("secp256r1");
        assertThat(clientInfo.helloRetryRequest()).isTrue();
        assertThat(serverInfo).isEqualTo(clientInfo);
    }

    @Test
    void should_resolve_client_mode_lazily_when_set_after_construction() throws Exception {
        final AtomicInteger callbackCount = new AtomicInteger();

        // Kafka pattern: create engine first, wrap it, then call setUseClientMode(true) afterwards.
        final SSLEngine rawClient = clientContext.createSSLEngine(SERVER_NAME, 443);
        rawClient.setUseClientMode(false);
        final CapturingSslEngine client = new CapturingSslEngine(rawClient, session -> callbackCount.incrementAndGet());
        client.setUseClientMode(true);
        configureEngine(client, "TLSv1.3", List.of("x25519", "secp256r1"), SERVER_NAME);

        final SSLEngine server = serverContext.createSSLEngine();
        server.setUseClientMode(false);
        configureEngine(server, "TLSv1.3", List.of("x25519", "secp256r1"), null);

        runHandshake(client, server, false);

        final TlsHandshakeInfo info = TlsHandshakeInfo.from(client.getSession()).orElseThrow();
        assertThat(info.offeredGroups()).containsExactly("x25519", "secp256r1");
        assertThat(info.negotiatedGroup()).isEqualTo("x25519");
        assertThat(info.serverName()).isEqualTo(SERVER_NAME);
        assertThat(callbackCount.get()).isEqualTo(1);
    }

    @ParameterizedTest(name = "directBuffers={0}")
    @ValueSource(booleans = { false, true })
    void should_preserve_payload_and_capture_with_multi_buffer_array_overloads(boolean direct) throws Exception {
        final AtomicInteger clientCallbacks = new AtomicInteger();
        final AtomicInteger serverCallbacks = new AtomicInteger();

        final CapturingSslEngine client = new CapturingSslEngine(clientContext.createSSLEngine(SERVER_NAME, 443), session ->
            clientCallbacks.incrementAndGet()
        );
        client.setUseClientMode(true);
        configureEngine(client, "TLSv1.3", List.of("x25519", "secp256r1"), SERVER_NAME);

        final CapturingSslEngine server = new CapturingSslEngine(serverContext.createSSLEngine(), session ->
            serverCallbacks.incrementAndGet()
        );
        server.setUseClientMode(false);
        configureEngine(server, "TLSv1.3", List.of("x25519", "secp256r1"), null);

        runHandshake(client, server, direct);

        assertThat(TlsHandshakeInfo.from(client.getSession()).orElseThrow().negotiatedGroup()).isEqualTo("x25519");
        assertThat(TlsHandshakeInfo.from(server.getSession()).orElseThrow().negotiatedGroup()).isEqualTo("x25519");
        assertThat(clientCallbacks.get()).isEqualTo(1);
        assertThat(serverCallbacks.get()).isEqualTo(1);

        final String payload = "chunk-one|chunk-two|chunk-three|" + "0123456789abcdef".repeat(64);
        final String received = exchangeMultiBufferAppData(client, server, payload, direct);
        assertThat(received).isEqualTo(payload);
    }

    @Test
    void should_not_break_tls_traffic_when_completion_listener_throws() throws Exception {
        final CapturingSslEngine client = new CapturingSslEngine(clientContext.createSSLEngine(SERVER_NAME, 443), session -> {
            throw new IllegalStateException("listener boom");
        });
        client.setUseClientMode(true);
        configureEngine(client, "TLSv1.3", List.of("x25519"), SERVER_NAME);

        final SSLEngine server = serverContext.createSSLEngine();
        server.setUseClientMode(false);
        configureEngine(server, "TLSv1.3", List.of("x25519"), null);

        runHandshake(client, server, false);

        assertThat(TlsHandshakeInfo.from(client.getSession()).orElseThrow().negotiatedGroup()).isEqualTo("x25519");
        assertThat(exchangeAppData(client, server, "still-working", false)).isEqualTo("still-working");
    }

    @Test
    void should_isolate_session_publish_failure_and_reject_null_delegate() throws Exception {
        assertThatThrownBy(() -> new CapturingSslEngine(null)).isInstanceOf(NullPointerException.class);

        final SSLEngine delegate = mock(SSLEngine.class);
        final SSLSession brokenSession = mock(SSLSession.class);
        when(delegate.getPeerHost()).thenReturn(SERVER_NAME);
        when(delegate.getPeerPort()).thenReturn(8443);
        when(delegate.getSession()).thenReturn(brokenSession);
        doThrow(new IllegalStateException("session write failed")).when(brokenSession).putValue(any(), any());
        when(delegate.wrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenReturn(
            new SSLEngineResult(SSLEngineResult.Status.OK, HandshakeStatus.FINISHED, 0, 0)
        );

        final CapturingSslEngine engine = new CapturingSslEngine(delegate);
        assertThat(engine.getPeerHost()).isEqualTo(SERVER_NAME);
        assertThat(engine.getPeerPort()).isEqualTo(8443);

        final SSLEngineResult result = engine.wrap(ByteBuffer.allocate(0), ByteBuffer.allocate(16));
        assertThat(result.getHandshakeStatus()).isEqualTo(HandshakeStatus.FINISHED);
    }

    @Test
    void should_publish_after_delegated_task_even_when_capture_flights_are_not_complete() throws Exception {
        // Produce a real ClientHello record from a JDK client engine so offered groups and SNI are populated,
        // while no ServerKeyExchange/ServerHelloDone is ever fed (simulating a resumed TLS 1.2 handshake that
        // finishes inside a delegated task).
        final SSLEngine realClient = clientContext.createSSLEngine(SERVER_NAME, 443);
        realClient.setUseClientMode(true);
        configureEngine(realClient, "TLSv1.2", List.of("secp256r1"), SERVER_NAME);
        realClient.beginHandshake();
        final ByteBuffer clientHelloBuf = ByteBuffer.allocate(realClient.getSession().getPacketBufferSize());
        realClient.wrap(ByteBuffer.allocate(0), clientHelloBuf);
        clientHelloBuf.flip();
        final byte[] clientHelloRecord = new byte[clientHelloBuf.remaining()];
        clientHelloBuf.get(clientHelloRecord);

        final AtomicReference<HandshakeStatus> handshakeStatus = new AtomicReference<>(HandshakeStatus.NEED_TASK);
        final AtomicReference<Object> publishedInfo = new AtomicReference<>();
        final SSLSession validSession = mock(SSLSession.class);
        when(validSession.isValid()).thenReturn(true);
        when(validSession.getCipherSuite()).thenReturn("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");
        doAnswer(inv -> {
            publishedInfo.set(inv.getArgument(1));
            return null;
        })
            .when(validSession)
            .putValue(eq(TlsHandshakeInfo.SESSION_KEY), any());
        when(validSession.getValue(TlsHandshakeInfo.SESSION_KEY)).thenAnswer(inv -> publishedInfo.get());

        final SSLEngine delegate = mock(SSLEngine.class);
        when(delegate.getPeerHost()).thenReturn(null);
        when(delegate.getPeerPort()).thenReturn(-1);
        when(delegate.getUseClientMode()).thenReturn(true);
        when(delegate.getHandshakeStatus()).thenAnswer(inv -> handshakeStatus.get());
        when(delegate.getSession()).thenAnswer(inv -> handshakeStatus.get() == HandshakeStatus.NOT_HANDSHAKING ? validSession : null);
        when(delegate.wrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(inv -> {
            final ByteBuffer dst = inv.getArgument(1);
            dst.put(clientHelloRecord);
            return new SSLEngineResult(SSLEngineResult.Status.OK, HandshakeStatus.NEED_TASK, 0, clientHelloRecord.length);
        });
        when(delegate.getDelegatedTask()).thenReturn(() -> handshakeStatus.set(HandshakeStatus.NOT_HANDSHAKING));

        final AtomicInteger callbackCount = new AtomicInteger();
        final CapturingSslEngine engine = new CapturingSslEngine(delegate, session -> callbackCount.incrementAndGet());

        engine.wrap(ByteBuffer.allocate(0), ByteBuffer.allocate(clientHelloRecord.length + 64));
        assertThat(publishedInfo.get()).isNull();
        assertThat(callbackCount.get()).isZero();

        final Runnable task = engine.getDelegatedTask();
        assertThat(task).isNotNull();
        task.run();

        assertThat(callbackCount.get()).isEqualTo(1);
        final TlsHandshakeInfo info = TlsHandshakeInfo.from(validSession).orElseThrow();
        assertThat(info.offeredGroups()).containsExactly("secp256r1");
        assertThat(info.serverName()).isEqualTo(SERVER_NAME);
    }

    private static void configureEngine(SSLEngine engine, String protocol, List<String> groups, String sni) {
        final SSLParameters params = engine.getSSLParameters();
        params.setProtocols(new String[] { protocol });
        params.setNamedGroups(groups.toArray(String[]::new));
        if (sni != null) {
            params.setServerNames(List.of(new SNIHostName(sni)));
        }
        engine.setSSLParameters(params);
    }

    private static ByteBuffer alloc(int capacity, boolean direct) {
        return direct ? ByteBuffer.allocateDirect(capacity) : ByteBuffer.allocate(capacity);
    }

    private static void runHandshake(SSLEngine client, SSLEngine server, boolean direct) throws Exception {
        final int packetSize = Math.max(client.getSession().getPacketBufferSize(), server.getSession().getPacketBufferSize()) * 2;
        final int appSize = Math.max(client.getSession().getApplicationBufferSize(), server.getSession().getApplicationBufferSize());

        final ByteBuffer empty = alloc(0, direct);
        final ByteBuffer appIn = alloc(appSize, direct);
        ByteBuffer clientToServer = alloc(packetSize, direct);
        ByteBuffer serverToClient = alloc(packetSize, direct);

        client.beginHandshake();
        server.beginHandshake();

        for (int round = 0; round < 100 && !(isDone(client) && isDone(server)); round++) {
            clientToServer = wrapAll(client, empty, clientToServer, direct);
            serverToClient = wrapAll(server, empty, serverToClient, direct);
            unwrapAll(server, clientToServer, appIn, direct);
            unwrapAll(client, serverToClient, appIn, direct);
        }
        assertThat(isDone(client) && isDone(server)).as("handshake completed").isTrue();
    }

    private static boolean isDone(SSLEngine engine) {
        final HandshakeStatus status = engine.getHandshakeStatus();
        return status == HandshakeStatus.NOT_HANDSHAKING || status == HandshakeStatus.FINISHED;
    }

    private static ByteBuffer wrapAll(SSLEngine engine, ByteBuffer empty, ByteBuffer out, boolean direct) throws Exception {
        runTasks(engine);
        while (engine.getHandshakeStatus() == HandshakeStatus.NEED_WRAP) {
            if (out.remaining() < engine.getSession().getPacketBufferSize()) {
                final ByteBuffer grown = alloc(out.capacity() + engine.getSession().getPacketBufferSize(), direct);
                out.flip();
                grown.put(out);
                out = grown;
            }
            final int posBefore = out.position();
            final ByteBuffer[] srcs = new ByteBuffer[] { alloc(0, direct), empty, alloc(0, direct) };
            final SSLEngineResult result = engine.wrap(srcs, 1, 1, out);
            assertThat(out.position()).isEqualTo(posBefore + result.bytesProduced());
            runTasks(engine);
        }
        return out;
    }

    private static void unwrapAll(SSLEngine engine, ByteBuffer in, ByteBuffer appIn, boolean direct) throws Exception {
        in.flip();
        while (in.hasRemaining() && engine.getHandshakeStatus() == HandshakeStatus.NEED_UNWRAP) {
            appIn.clear();
            final int posBefore = in.position();
            final ByteBuffer[] dsts = new ByteBuffer[] { alloc(16, direct), appIn, alloc(16, direct) };
            final SSLEngineResult result = engine.unwrap(in, dsts, 1, 1);
            assertThat(in.position()).isEqualTo(posBefore + result.bytesConsumed());
            runTasks(engine);
            if (result.bytesConsumed() == 0 && result.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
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

    private static String exchangeAppData(SSLEngine sender, SSLEngine receiver, String payload, boolean direct) throws Exception {
        final byte[] data = payload.getBytes(StandardCharsets.UTF_8);
        final ByteBuffer src = alloc(data.length, direct);
        src.put(data).flip();

        final ByteBuffer wire = alloc(sender.getSession().getPacketBufferSize() * 2, direct);
        while (src.hasRemaining()) {
            final SSLEngineResult wrapRes = sender.wrap(src, wire);
            assertThat(wrapRes.getStatus()).isEqualTo(SSLEngineResult.Status.OK);
        }

        wire.flip();
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final ByteBuffer dst = alloc(receiver.getSession().getApplicationBufferSize(), direct);
        while (wire.hasRemaining()) {
            dst.clear();
            final SSLEngineResult unwrapRes = receiver.unwrap(wire, dst);
            assertThat(unwrapRes.getStatus()).isEqualTo(SSLEngineResult.Status.OK);
            dst.flip();
            final byte[] chunk = new byte[dst.remaining()];
            dst.get(chunk);
            received.writeBytes(chunk);
        }
        return received.toString(StandardCharsets.UTF_8);
    }

    private static String exchangeMultiBufferAppData(SSLEngine sender, SSLEngine receiver, String payload, boolean direct)
        throws Exception {
        final byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        final int split1 = bytes.length / 3;
        final int split2 = (bytes.length * 2) / 3;

        final ByteBuffer guardPrefix = alloc(8, direct);
        final ByteBuffer part1 = alloc(split1, direct).put(bytes, 0, split1).flip();
        final ByteBuffer part2 = alloc(split2 - split1, direct).put(bytes, split1, split2 - split1).flip();
        final ByteBuffer part3 = alloc(bytes.length - split2, direct).put(bytes, split2, bytes.length - split2).flip();
        final ByteBuffer guardSuffix = alloc(8, direct);

        final ByteBuffer[] srcs = new ByteBuffer[] { guardPrefix, part1, part2, part3, guardSuffix };
        // Start with a non-zero offset in wire buffer to ensure non-zero positions are never corrupted.
        final ByteBuffer wire = alloc(sender.getSession().getPacketBufferSize() * 4, direct);
        wire.put((byte) 0x7f).put((byte) 0x7e);
        final int tlsStart = wire.position();

        while (part1.hasRemaining() || part2.hasRemaining() || part3.hasRemaining()) {
            final SSLEngineResult wrapRes = sender.wrap(srcs, 1, 3, wire);
            assertThat(wrapRes.getStatus()).isEqualTo(SSLEngineResult.Status.OK);
        }

        assertThat(wire.get(0)).isEqualTo((byte) 0x7f);
        assertThat(wire.get(1)).isEqualTo((byte) 0x7e);
        wire.flip();
        wire.position(tlsStart);

        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final ByteBuffer d1 = alloc(64, direct);
        final ByteBuffer d2 = alloc(receiver.getSession().getApplicationBufferSize(), direct);
        final ByteBuffer[] dsts = new ByteBuffer[] { alloc(8, direct), d1, d2, alloc(8, direct) };

        while (wire.hasRemaining()) {
            d1.clear();
            d2.clear();
            final SSLEngineResult unwrapRes = receiver.unwrap(wire, dsts, 1, 2);
            assertThat(unwrapRes.getStatus()).isEqualTo(SSLEngineResult.Status.OK);
            for (ByteBuffer d : new ByteBuffer[] { d1, d2 }) {
                d.flip();
                final byte[] chunk = new byte[d.remaining()];
                d.get(chunk);
                received.writeBytes(chunk);
            }
        }
        return received.toString(StandardCharsets.UTF_8);
    }
}
