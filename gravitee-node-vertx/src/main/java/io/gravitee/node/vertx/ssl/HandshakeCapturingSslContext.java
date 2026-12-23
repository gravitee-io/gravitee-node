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

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.ApplicationProtocolNegotiator;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ReferenceCounted;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;

/**
 * Builds {@link HandshakeCapturingSslHandler}s, and optionally restricts their engines to the given key exchange groups.
 * <p>
 * Extends {@link SslContext} directly rather than {@link io.netty.handler.ssl.DelegatingSslContext} so both the
 * {@code Executor} overloads (used by Vert.x) and the non-{@code Executor} overloads (used by Netty clients such as
 * HiveMQ) wrap the handler in {@link HandshakeCapturingSslHandler}.
 * <p>
 * Note on {@link #newHandler} vs {@link #newEngine}: handshake byte capture and {@code onHandshakeComplete} callbacks
 * are attached only to Netty handlers returned by {@code newHandler(...)}. Direct callers of {@link #newEngine} receive
 * the delegate's {@link SSLEngine} with configured named groups applied, without Netty pipeline capture or callback
 * invocation. When the wrapped {@link SslContext} implements {@link ReferenceCounted} (such as OpenSSL contexts), the
 * factory methods return a {@link ReferenceCounted} wrapper that forwards reference-count operations to the delegate.
 */
public class HandshakeCapturingSslContext extends SslContext {

    private final SslContext context;
    private final String[] namedGroups;
    private final Consumer<SSLSession> onHandshakeComplete;

    private HandshakeCapturingSslContext(SslContext context, String[] namedGroups, @Nullable Consumer<SSLSession> onHandshakeComplete) {
        this.context = Objects.requireNonNull(context, "context");
        this.namedGroups = namedGroups;
        this.onHandshakeComplete = onHandshakeComplete;
    }

    static SslContext create(SslContext context, String[] namedGroups) {
        return create(context, namedGroups, null);
    }

    private static SslContext create(SslContext context, String[] namedGroups, @Nullable Consumer<SSLSession> onHandshakeComplete) {
        Objects.requireNonNull(context, "context");
        if (context instanceof ReferenceCounted) {
            return new ReferenceCountedHandshakeCapturingSslContext(context, namedGroups, onHandshakeComplete);
        }
        return new HandshakeCapturingSslContext(context, namedGroups, onHandshakeComplete);
    }

    /**
     * Wraps a Netty {@link SslContext} so every handler created via {@code newHandler(...)} captures TLS handshake
     * metadata (including PQC key exchange groups) onto its {@link SSLSession}.
     *
     * @see #wrap(SslContext, Consumer)
     */
    public static SslContext wrap(SslContext context) {
        return wrap(context, null);
    }

    /**
     * Wraps a Netty {@link SslContext} so every handler created via {@code newHandler(...)} captures TLS handshake
     * metadata (including PQC key exchange groups) onto its {@link SSLSession} and optionally notifies
     * {@code onHandshakeComplete} when the handshake succeeds. Callers using {@link #newEngine} directly do not
     * receive handshake capture or callbacks.
     * <p>
     * Because Netty's {@link SslContext} does not expose its {@code startTls} setting, this wrapper constructs
     * handlers with {@code startTls = false} (same constraint as {@link io.netty.handler.ssl.DelegatingSslContext}).
     * Re-wrapping an existing {@link HandshakeCapturingSslContext} replaces the inner handler and discards the inner
     * wrapper's callback.
     */
    public static SslContext wrap(SslContext context, @Nullable Consumer<SSLSession> onHandshakeComplete) {
        return create(context, null, onHandshakeComplete);
    }

    @Override
    public boolean isClient() {
        return context.isClient();
    }

    @Override
    public List<String> cipherSuites() {
        return context.cipherSuites();
    }

    @Override
    public long sessionCacheSize() {
        return context.sessionCacheSize();
    }

    @Override
    public long sessionTimeout() {
        return context.sessionTimeout();
    }

    @Override
    public ApplicationProtocolNegotiator applicationProtocolNegotiator() {
        return context.applicationProtocolNegotiator();
    }

    /**
     * Creates a delegate {@link SSLEngine} with configured named groups applied. Does not install handshake capture
     * or invoke {@code onHandshakeComplete}; use {@code newHandler(...)} for Netty pipeline handshake capture.
     */
    @Override
    public SSLEngine newEngine(ByteBufAllocator alloc) {
        return initEngineOrRelease(context.newEngine(alloc));
    }

    /**
     * Creates a delegate {@link SSLEngine} with configured named groups applied. Does not install handshake capture
     * or invoke {@code onHandshakeComplete}; use {@code newHandler(...)} for Netty pipeline handshake capture.
     */
    @Override
    public SSLEngine newEngine(ByteBufAllocator alloc, String peerHost, int peerPort) {
        return initEngineOrRelease(context.newEngine(alloc, peerHost, peerPort));
    }

    @Override
    public SSLSessionContext sessionContext() {
        return context.sessionContext();
    }

    @Override
    protected SslHandler newHandler(ByteBufAllocator alloc, boolean startTls) {
        return capturing(context.newHandler(alloc), startTls, null);
    }

    @Override
    protected SslHandler newHandler(ByteBufAllocator alloc, String peerHost, int peerPort, boolean startTls) {
        return capturing(context.newHandler(alloc, peerHost, peerPort), startTls, null);
    }

    @Override
    protected SslHandler newHandler(ByteBufAllocator alloc, boolean startTls, Executor executor) {
        return capturing(context.newHandler(alloc, executor), startTls, executor);
    }

    @Override
    protected SslHandler newHandler(ByteBufAllocator alloc, String peerHost, int peerPort, boolean startTls, Executor executor) {
        return capturing(context.newHandler(alloc, peerHost, peerPort, executor), startTls, executor);
    }

    private SSLEngine initEngineOrRelease(SSLEngine engine) {
        try {
            initEngine(engine);
            return engine;
        } catch (Throwable t) {
            ReferenceCountUtil.safeRelease(engine);
            throw t;
        }
    }

    private void initEngine(SSLEngine engine) {
        if (namedGroups != null) {
            final SSLParameters parameters = engine.getSSLParameters();
            parameters.setNamedGroups(namedGroups);
            engine.setSSLParameters(parameters);
        }
    }

    private SslHandler capturing(SslHandler built, boolean startTls, Executor executor) {
        final SSLEngine engine = built.engine();
        try {
            initEngine(engine);
            final HandshakeCapturingSslHandler handler = executor != null
                ? new HandshakeCapturingSslHandler(engine, startTls, executor, onHandshakeComplete)
                : new HandshakeCapturingSslHandler(engine, startTls, onHandshakeComplete);
            handler.setHandshakeTimeoutMillis(built.getHandshakeTimeoutMillis());
            handler.setCloseNotifyFlushTimeoutMillis(built.getCloseNotifyFlushTimeoutMillis());
            handler.setCloseNotifyReadTimeoutMillis(built.getCloseNotifyReadTimeoutMillis());
            return handler;
        } catch (Throwable t) {
            ReferenceCountUtil.safeRelease(engine);
            throw t;
        }
    }

    private static final class ReferenceCountedHandshakeCapturingSslContext
        extends HandshakeCapturingSslContext
        implements ReferenceCounted {

        private final ReferenceCounted referenceCounted;

        private ReferenceCountedHandshakeCapturingSslContext(
            SslContext context,
            String[] namedGroups,
            @Nullable Consumer<SSLSession> onHandshakeComplete
        ) {
            super(context, namedGroups, onHandshakeComplete);
            this.referenceCounted = (ReferenceCounted) context;
        }

        @Override
        public int refCnt() {
            return referenceCounted.refCnt();
        }

        @Override
        public ReferenceCounted retain() {
            referenceCounted.retain();
            return this;
        }

        @Override
        public ReferenceCounted retain(int increment) {
            referenceCounted.retain(increment);
            return this;
        }

        @Override
        public ReferenceCounted touch() {
            referenceCounted.touch();
            return this;
        }

        @Override
        public ReferenceCounted touch(Object hint) {
            referenceCounted.touch(hint);
            return this;
        }

        @Override
        public boolean release() {
            return referenceCounted.release();
        }

        @Override
        public boolean release(int decrement) {
            return referenceCounted.release(decrement);
        }
    }
}
