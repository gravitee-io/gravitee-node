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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.ssl.SslHandler;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import lombok.CustomLog;

/**
 * A {@link SslHandler} that follows the plaintext part of its handshake, and attaches the resulting
 * {@link TlsHandshakeInfo} to the session as soon as the handshake succeeds, before anything after it in the
 * pipeline is told.
 * <p>
 * Inbound bytes are read here rather than by a handler in front: with SNI, Netty's {@code SniHandler} hands the
 * ClientHello it buffered straight to this handler when it replaces itself. Outbound bytes leave through the context
 * of this handler, so only a handler in front of it sees them.
 */
@CustomLog
final class HandshakeCapturingSslHandler extends SslHandler {

    private final boolean client;
    private final Consumer<SSLSession> onHandshakeSuccess;
    private final OutboundObserver outboundObserver = new OutboundObserver();
    private TlsHandshakeCapture capture = new TlsHandshakeCapture();

    HandshakeCapturingSslHandler(SSLEngine engine, boolean startTls, Executor executor) {
        this(engine, startTls, executor, null);
    }

    HandshakeCapturingSslHandler(SSLEngine engine, boolean startTls, Executor executor, Consumer<SSLSession> onHandshakeSuccess) {
        super(engine, startTls, executor);
        this.client = engine.getUseClientMode();
        this.onHandshakeSuccess = onHandshakeSuccess;
    }

    HandshakeCapturingSslHandler(SSLEngine engine, boolean startTls, Consumer<SSLSession> onHandshakeSuccess) {
        super(engine, startTls);
        this.client = engine.getUseClientMode();
        this.onHandshakeSuccess = onHandshakeSuccess;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        ctx.pipeline().addBefore(ctx.name(), ctx.name() + "-handshake-capture", outboundObserver);
        handshakeFuture().addListener(future -> onHandshakeDone(ctx, future.isSuccess()));
        // Last: a client writes its ClientHello right here when the channel is already active.
        super.handlerAdded(ctx);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (capture != null && msg instanceof ByteBuf bytes) {
            observe(bytes, !client);
        }
        super.channelRead(ctx, msg);
    }

    private void observe(ByteBuf bytes, boolean fromClient) {
        if (fromClient ? capture.isClientFlightDone() : capture.isServerFlightDone()) {
            return;
        }
        final byte[] array = ByteBufUtil.getBytes(bytes, bytes.readerIndex(), bytes.readableBytes(), false);
        if (fromClient) {
            capture.clientBytes(array);
        } else {
            capture.serverBytes(array);
        }
    }

    private void onHandshakeDone(ChannelHandlerContext ctx, boolean success) {
        try {
            if (success && capture != null) {
                final SSLSession session = engine().getSession();
                session.putValue(TlsHandshakeInfo.SESSION_KEY, capture.info());
                if (onHandshakeSuccess != null) {
                    onHandshakeSuccess.accept(session);
                }
            }
        } catch (Exception e) {
            log.warn("Failed to publish TLS handshake metadata", e);
        } finally {
            capture = null;
            // Vert.x clients strip the pipeline down to the SslHandler once connected, so the observer may be gone.
            if (ctx.pipeline().context(outboundObserver) != null) {
                ctx.pipeline().remove(outboundObserver);
            }
        }
    }

    private final class OutboundObserver extends ChannelOutboundHandlerAdapter {

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (capture != null && msg instanceof ByteBuf bytes) {
                observe(bytes, client);
            }
            ctx.write(msg, promise);
        }
    }
}
