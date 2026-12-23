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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.util.ReferenceCounted;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class HandshakeCapturingSslContextTest {

    @Test
    void wrap_captures_tls_handshake_info_and_notifies_callback_on_non_executor_newHandler() throws Exception {
        final SslContext serverCtx = buildServerContext();
        final SslContext rawClientCtx = buildClientContext();

        final AtomicReference<SSLSession> captured = new AtomicReference<>();
        final SslContext wrappedClientCtx = HandshakeCapturingSslContext.wrap(rawClientCtx, captured::set);

        final EmbeddedChannel client = new EmbeddedChannel();
        final EmbeddedChannel server = new EmbeddedChannel();
        try {
            final SslHandler clientHandler = wrappedClientCtx.newHandler(client.alloc(), "localhost", 8883);
            final SslHandler serverHandler = serverCtx.newHandler(server.alloc());
            assertThat(clientHandler).isInstanceOf(HandshakeCapturingSslHandler.class);

            client.pipeline().addLast("ssl", clientHandler);
            server.pipeline().addLast("ssl", serverHandler);

            pumpHandshake(client, server, clientHandler, serverHandler);

            assertThat(clientHandler.handshakeFuture().isSuccess()).isTrue();
            assertThat(captured.get()).isNotNull();

            final TlsHandshakeInfo info = TlsHandshakeInfo.from(captured.get()).orElseThrow();
            assertThat(info.offeredGroups()).isNotEmpty();
            assertThat(info.negotiatedGroup()).isNotBlank();
            assertThat(client.pipeline().names()).doesNotContain("ssl-handshake-capture");
        } finally {
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }

    @Test
    void wrap_captures_post_quantum_offer_on_jdk24_plus() throws Exception {
        assumeTrue(Runtime.version().feature() >= 24, "Hybrid PQC named groups require JDK 24+");

        final SslContext serverCtx = buildServerContext();
        final SslContext rawClientCtx = buildClientContext();

        final AtomicReference<SSLSession> captured = new AtomicReference<>();
        final SslContext wrappedClientCtx = HandshakeCapturingSslContext.wrap(rawClientCtx, captured::set);

        final EmbeddedChannel client = new EmbeddedChannel();
        final EmbeddedChannel server = new EmbeddedChannel();
        try {
            final SslHandler clientHandler = wrappedClientCtx.newHandler(client.alloc(), "localhost", 8883);
            final SslHandler serverHandler = serverCtx.newHandler(server.alloc());

            client.pipeline().addLast("ssl", clientHandler);
            server.pipeline().addLast("ssl", serverHandler);

            pumpHandshake(client, server, clientHandler, serverHandler);

            assertThat(clientHandler.handshakeFuture().isSuccess()).isTrue();
            final TlsHandshakeInfo info = TlsHandshakeInfo.from(captured.get()).orElseThrow();
            assertThat(info.offeredPostQuantum()).isTrue();
        } finally {
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }

    @Test
    void wrap_cleans_up_pipeline_and_preserves_traffic_when_callback_throws() throws Exception {
        final SslContext serverCtx = buildServerContext();
        final SslContext rawClientCtx = buildClientContext();

        final SslContext wrappedClientCtx = HandshakeCapturingSslContext.wrap(rawClientCtx, session -> {
            throw new IllegalStateException("callback boom");
        });

        final EmbeddedChannel client = new EmbeddedChannel();
        final EmbeddedChannel server = new EmbeddedChannel();
        try {
            final SslHandler clientHandler = wrappedClientCtx.newHandler(client.alloc(), "localhost", 8883);
            final SslHandler serverHandler = serverCtx.newHandler(server.alloc());

            client.pipeline().addLast("ssl", clientHandler);
            server.pipeline().addLast("ssl", serverHandler);

            pumpHandshake(client, server, clientHandler, serverHandler);

            assertThat(clientHandler.handshakeFuture().isSuccess()).isTrue();
            assertThat(TlsHandshakeInfo.from(clientHandler.engine().getSession())).isPresent();
            assertThat(client.pipeline().names()).doesNotContain("ssl-handshake-capture");

            client.writeOutbound(Unpooled.copiedBuffer("hello-after-throw", StandardCharsets.UTF_8));
            client.runPendingTasks();
            transfer(client, server);
            server.runPendingTasks();

            final ByteBuf received = server.readInbound();
            assertThat(received).isNotNull();
            try {
                assertThat(received.toString(StandardCharsets.UTF_8)).isEqualTo("hello-after-throw");
            } finally {
                received.release();
            }
        } finally {
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }

    @Test
    void wrap_single_arg_captures_handshake_info_and_rejects_null_delegate() throws Exception {
        assertThatThrownBy(() -> HandshakeCapturingSslContext.wrap(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> HandshakeCapturingSslContext.wrap(null, null)).isInstanceOf(NullPointerException.class);

        final SslContext serverCtx = buildServerContext();
        final SslContext wrappedClientCtx = HandshakeCapturingSslContext.wrap(buildClientContext());

        final EmbeddedChannel client = new EmbeddedChannel();
        final EmbeddedChannel server = new EmbeddedChannel();
        try {
            final SslHandler clientHandler = wrappedClientCtx.newHandler(client.alloc(), "localhost", 8883);
            final SslHandler serverHandler = serverCtx.newHandler(server.alloc());
            assertThat(clientHandler).isInstanceOf(HandshakeCapturingSslHandler.class);

            client.pipeline().addLast("ssl", clientHandler);
            server.pipeline().addLast("ssl", serverHandler);

            pumpHandshake(client, server, clientHandler, serverHandler);

            assertThat(clientHandler.handshakeFuture().isSuccess()).isTrue();
            final TlsHandshakeInfo info = TlsHandshakeInfo.from(clientHandler.engine().getSession()).orElseThrow();
            assertThat(info.offeredGroups()).isNotEmpty();
            assertThat(info.negotiatedGroup()).isNotBlank();
        } finally {
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }

    @Test
    void copies_handler_timeouts_forwards_reference_counting_and_releases_engine_on_init_failure() {
        final SSLEngine okEngine = mock(SSLEngine.class);
        final SslHandler builtHandler = new SslHandler(okEngine, false);
        builtHandler.setHandshakeTimeoutMillis(12_345L);
        builtHandler.setCloseNotifyFlushTimeoutMillis(2_345L);
        builtHandler.setCloseNotifyReadTimeoutMillis(3_456L);

        final SslContext delegate = mock(SslContext.class, withSettings().extraInterfaces(ReferenceCounted.class));
        when(delegate.newHandler(any(ByteBufAllocator.class))).thenReturn(builtHandler);
        when(((ReferenceCounted) delegate).refCnt()).thenReturn(1);
        when(((ReferenceCounted) delegate).release()).thenReturn(true);
        when(((ReferenceCounted) delegate).release(2)).thenReturn(true);

        final SslContext wrapped = HandshakeCapturingSslContext.wrap(delegate);
        assertThat(wrapped).isInstanceOf(ReferenceCounted.class);
        final ReferenceCounted rcWrapped = (ReferenceCounted) wrapped;
        assertThat(rcWrapped.refCnt()).isEqualTo(1);
        assertThat(rcWrapped.retain()).isSameAs(wrapped);
        assertThat(rcWrapped.retain(2)).isSameAs(wrapped);
        assertThat(rcWrapped.touch()).isSameAs(wrapped);
        assertThat(rcWrapped.touch("hint")).isSameAs(wrapped);
        verify((ReferenceCounted) delegate).retain();
        verify((ReferenceCounted) delegate).retain(2);
        verify((ReferenceCounted) delegate).touch();
        verify((ReferenceCounted) delegate).touch("hint");

        final SslHandler capturing = wrapped.newHandler(ByteBufAllocator.DEFAULT);
        assertThat(capturing).isInstanceOf(HandshakeCapturingSslHandler.class);
        assertThat(capturing.getHandshakeTimeoutMillis()).isEqualTo(12_345L);
        assertThat(capturing.getCloseNotifyFlushTimeoutMillis()).isEqualTo(2_345L);
        assertThat(capturing.getCloseNotifyReadTimeoutMillis()).isEqualTo(3_456L);
        assertThat(rcWrapped.release()).isTrue();
        assertThat(rcWrapped.release(2)).isTrue();
        verify((ReferenceCounted) delegate).release();
        verify((ReferenceCounted) delegate).release(2);

        final SSLEngine failingEngine = mock(SSLEngine.class, withSettings().extraInterfaces(ReferenceCounted.class));
        when(failingEngine.getSSLParameters()).thenThrow(new IllegalStateException("named groups unsupported"));
        final SslContext failingDelegate = mock(SslContext.class);
        when(failingDelegate.newEngine(any(ByteBufAllocator.class))).thenReturn(failingEngine);

        final SslContext failingCtx = HandshakeCapturingSslContext.create(failingDelegate, new String[] { "X25519MLKEM768" });
        assertThatThrownBy(() -> failingCtx.newEngine(ByteBufAllocator.DEFAULT))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("named groups unsupported");
        verify((ReferenceCounted) failingEngine).release();

        final SSLEngine failingHandlerEngine = mock(SSLEngine.class, withSettings().extraInterfaces(ReferenceCounted.class));
        when(failingHandlerEngine.getSSLParameters()).thenThrow(new IllegalStateException("handler named groups unsupported"));
        final SslHandler failingBuiltHandler = new SslHandler(failingHandlerEngine, false);
        when(failingDelegate.newHandler(any(ByteBufAllocator.class))).thenReturn(failingBuiltHandler);

        assertThatThrownBy(() -> failingCtx.newHandler(ByteBufAllocator.DEFAULT))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("handler named groups unsupported");
        verify((ReferenceCounted) failingHandlerEngine).release();
    }

    private SslContext buildServerContext() throws Exception {
        try (
            InputStream cert = getClass().getResourceAsStream("/ssl/server-localhost.crt");
            InputStream key = getClass().getResourceAsStream("/ssl/server-localhost.key")
        ) {
            return SslContextBuilder.forServer(cert, key).sslProvider(SslProvider.JDK).protocols("TLSv1.3").build();
        }
    }

    private SslContext buildClientContext() throws Exception {
        try (InputStream trust = getClass().getResourceAsStream("/ssl/server-localhost.crt")) {
            return SslContextBuilder.forClient().sslProvider(SslProvider.JDK).trustManager(trust).protocols("TLSv1.3").build();
        }
    }

    private static void pumpHandshake(EmbeddedChannel client, EmbeddedChannel server, SslHandler clientHandler, SslHandler serverHandler) {
        for (
            int round = 0;
            round < 64 && !(clientHandler.handshakeFuture().isDone() && serverHandler.handshakeFuture().isDone());
            round++
        ) {
            client.runPendingTasks();
            server.runPendingTasks();
            transfer(client, server);
            transfer(server, client);
        }
    }

    private static void transfer(EmbeddedChannel from, EmbeddedChannel to) {
        ByteBuf msg;
        while ((msg = from.readOutbound()) != null) {
            to.writeInbound(msg);
        }
    }
}
