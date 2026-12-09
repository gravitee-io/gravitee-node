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
import io.netty.handler.ssl.DelegatingSslContext;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import java.util.concurrent.Executor;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;

/**
 * Builds {@link HandshakeCapturingSslHandler}s, and restricts their engines to the given key exchange groups.
 * <p>
 * Vert.x creates every server and client handler through the {@code Executor} variants of {@code newHandler}. The
 * engine comes from a handler the wrapped context builds: for OpenSSL, that is the only public way to get the engine
 * Netty tunes for its own handler, which {@link SslContext#newEngine} does not return.
 */
final class HandshakeCapturingSslContext extends DelegatingSslContext {

    private final SslContext context;
    private final String[] namedGroups;

    /**
     * @param namedGroups the groups to restrict the engines to, {@code null} to keep the engine default
     */
    HandshakeCapturingSslContext(SslContext context, String[] namedGroups) {
        super(context);
        this.context = context;
        this.namedGroups = namedGroups;
    }

    @Override
    protected SslHandler newHandler(ByteBufAllocator alloc, boolean startTls, Executor executor) {
        return capturing(context.newHandler(alloc, executor), startTls, executor);
    }

    @Override
    protected SslHandler newHandler(ByteBufAllocator alloc, String peerHost, int peerPort, boolean startTls, Executor executor) {
        return capturing(context.newHandler(alloc, peerHost, peerPort, executor), startTls, executor);
    }

    @Override
    protected void initEngine(SSLEngine engine) {
        if (namedGroups != null) {
            final SSLParameters parameters = engine.getSSLParameters();
            parameters.setNamedGroups(namedGroups);
            engine.setSSLParameters(parameters);
        }
    }

    private SslHandler capturing(SslHandler built, boolean startTls, Executor executor) {
        final SslHandler handler = new HandshakeCapturingSslHandler(built.engine(), startTls, executor);
        initHandler(handler);
        return handler;
    }
}
