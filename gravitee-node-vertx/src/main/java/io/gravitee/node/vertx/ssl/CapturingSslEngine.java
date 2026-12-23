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
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import lombok.CustomLog;

/**
 * A standard JSSE {@link SSLEngine} wrapper that observes plaintext TLS ClientHello and ServerHello records during
 * {@link #wrap} and {@link #unwrap} without mutating buffer positions or limits, attaches {@link TlsHandshakeInfo}
 * to the negotiated {@link SSLSession} under {@link TlsHandshakeInfo#SESSION_KEY}, and optionally invokes a completion
 * listener once per completed handshake.
 * <p>
 * Client/server mode is resolved dynamically from the wrapped engine so frameworks that call
 * {@link #setUseClientMode(boolean)} after engine construction work seamlessly.
 */
@CustomLog
public class CapturingSslEngine extends SSLEngine {

    private static final String INVALID_CIPHER_SUITE = "SSL_NULL_WITH_NULL_NULL";

    private final SSLEngine delegate;
    private final Consumer<SSLSession> onHandshakeComplete;
    private final Object captureLock = new Object();

    private volatile TlsHandshakeCapture capture = new TlsHandshakeCapture();
    private boolean observedBytes;

    public CapturingSslEngine(SSLEngine delegate) {
        this(delegate, null);
    }

    public CapturingSslEngine(SSLEngine delegate, @Nullable Consumer<SSLSession> onHandshakeComplete) {
        super(Objects.requireNonNull(delegate, "delegate must not be null").getPeerHost(), delegate.getPeerPort());
        this.delegate = delegate;
        this.onHandshakeComplete = onHandshakeComplete;
    }

    @Override
    public SSLEngineResult wrap(ByteBuffer src, ByteBuffer dst) throws SSLException {
        final int posBefore = capture != null && dst != null ? dst.position() : 0;
        final SSLEngineResult result = delegate.wrap(src, dst);
        afterWrap(dst, posBefore, result);
        return result;
    }

    @Override
    public SSLEngineResult wrap(ByteBuffer[] srcs, ByteBuffer dst) throws SSLException {
        final int posBefore = capture != null && dst != null ? dst.position() : 0;
        final SSLEngineResult result = delegate.wrap(srcs, dst);
        afterWrap(dst, posBefore, result);
        return result;
    }

    @Override
    public SSLEngineResult wrap(ByteBuffer[] srcs, int offset, int length, ByteBuffer dst) throws SSLException {
        final int posBefore = capture != null && dst != null ? dst.position() : 0;
        final SSLEngineResult result = delegate.wrap(srcs, offset, length, dst);
        afterWrap(dst, posBefore, result);
        return result;
    }

    @Override
    public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer dst) throws SSLException {
        final int posBefore = capture != null && src != null ? src.position() : 0;
        final SSLEngineResult result = delegate.unwrap(src, dst);
        afterUnwrap(src, posBefore, result);
        return result;
    }

    @Override
    public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts) throws SSLException {
        final int posBefore = capture != null && src != null ? src.position() : 0;
        final SSLEngineResult result = delegate.unwrap(src, dsts);
        afterUnwrap(src, posBefore, result);
        return result;
    }

    @Override
    public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length) throws SSLException {
        final int posBefore = capture != null && src != null ? src.position() : 0;
        final SSLEngineResult result = delegate.unwrap(src, dsts, offset, length);
        afterUnwrap(src, posBefore, result);
        return result;
    }

    @Override
    public Runnable getDelegatedTask() {
        final Runnable task = delegate.getDelegatedTask();
        if (task == null || capture == null) {
            return task;
        }
        return () -> {
            task.run();
            maybePublishAfterTask();
        };
    }

    @Override
    public void closeInbound() throws SSLException {
        delegate.closeInbound();
    }

    @Override
    public boolean isInboundDone() {
        return delegate.isInboundDone();
    }

    @Override
    public void closeOutbound() {
        delegate.closeOutbound();
    }

    @Override
    public boolean isOutboundDone() {
        return delegate.isOutboundDone();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public String[] getEnabledCipherSuites() {
        return delegate.getEnabledCipherSuites();
    }

    @Override
    public void setEnabledCipherSuites(String[] suites) {
        delegate.setEnabledCipherSuites(suites);
    }

    @Override
    public String[] getSupportedProtocols() {
        return delegate.getSupportedProtocols();
    }

    @Override
    public String[] getEnabledProtocols() {
        return delegate.getEnabledProtocols();
    }

    @Override
    public void setEnabledProtocols(String[] protocols) {
        delegate.setEnabledProtocols(protocols);
    }

    @Override
    public SSLSession getSession() {
        return delegate.getSession();
    }

    @Override
    public SSLSession getHandshakeSession() {
        return delegate.getHandshakeSession();
    }

    @Override
    public void beginHandshake() throws SSLException {
        delegate.beginHandshake();
    }

    @Override
    public SSLEngineResult.HandshakeStatus getHandshakeStatus() {
        return delegate.getHandshakeStatus();
    }

    @Override
    public void setUseClientMode(boolean mode) {
        delegate.setUseClientMode(mode);
    }

    @Override
    public boolean getUseClientMode() {
        return delegate.getUseClientMode();
    }

    @Override
    public void setNeedClientAuth(boolean need) {
        delegate.setNeedClientAuth(need);
    }

    @Override
    public boolean getNeedClientAuth() {
        return delegate.getNeedClientAuth();
    }

    @Override
    public void setWantClientAuth(boolean want) {
        delegate.setWantClientAuth(want);
    }

    @Override
    public boolean getWantClientAuth() {
        return delegate.getWantClientAuth();
    }

    @Override
    public void setEnableSessionCreation(boolean flag) {
        delegate.setEnableSessionCreation(flag);
    }

    @Override
    public boolean getEnableSessionCreation() {
        return delegate.getEnableSessionCreation();
    }

    @Override
    public SSLParameters getSSLParameters() {
        return delegate.getSSLParameters();
    }

    @Override
    public void setSSLParameters(SSLParameters params) {
        delegate.setSSLParameters(params);
    }

    @Override
    public String getApplicationProtocol() {
        return delegate.getApplicationProtocol();
    }

    @Override
    public String getHandshakeApplicationProtocol() {
        return delegate.getHandshakeApplicationProtocol();
    }

    @Override
    public void setHandshakeApplicationProtocolSelector(BiFunction<SSLEngine, List<String>, String> selector) {
        delegate.setHandshakeApplicationProtocolSelector(selector);
    }

    @Override
    public BiFunction<SSLEngine, List<String>, String> getHandshakeApplicationProtocolSelector() {
        return delegate.getHandshakeApplicationProtocolSelector();
    }

    private void afterWrap(ByteBuffer dst, int posBefore, SSLEngineResult result) {
        if (result == null) {
            return;
        }
        afterOperation(dst, posBefore, result.bytesProduced(), result.getHandshakeStatus(), true);
    }

    private void afterUnwrap(ByteBuffer src, int posBefore, SSLEngineResult result) {
        if (result == null) {
            return;
        }
        afterOperation(src, posBefore, result.bytesConsumed(), result.getHandshakeStatus(), false);
    }

    private void afterOperation(
        ByteBuffer buffer,
        int posBefore,
        int transferred,
        SSLEngineResult.HandshakeStatus status,
        boolean outbound
    ) {
        if (capture == null) {
            return;
        }
        SSLSession completedSession = null;
        try {
            synchronized (captureLock) {
                final TlsHandshakeCapture active = capture;
                if (active == null) {
                    return;
                }
                if (transferred > 0 && buffer != null) {
                    final int length = Math.min(transferred, Math.max(0, buffer.position() - posBefore));
                    if (length > 0) {
                        final boolean fromClient = outbound == delegate.getUseClientMode();
                        observe(active, buffer, posBefore, length, fromClient);
                    }
                }
                if (isHandshakeCompleted(status)) {
                    completedSession = publishLocked(active);
                }
            }
        } catch (Exception e) {
            capture = null;
            log.warn("TLS handshake observation failed{}", peerDescription(), e);
            return;
        }
        notifyListener(completedSession);
    }

    private void maybePublishAfterTask() {
        if (capture == null) {
            return;
        }
        SSLSession completedSession = null;
        try {
            synchronized (captureLock) {
                final TlsHandshakeCapture active = capture;
                if (active == null || !observedBytes) {
                    return;
                }
                if (
                    delegate.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING &&
                    isValidSession(delegate.getSession())
                ) {
                    completedSession = publishLocked(active);
                }
            }
        } catch (Exception e) {
            capture = null;
            log.warn("TLS handshake observation failed after delegated task{}", peerDescription(), e);
            return;
        }
        notifyListener(completedSession);
    }

    private void observe(TlsHandshakeCapture active, ByteBuffer buffer, int index, int length, boolean fromClient) {
        observedBytes = true;
        if (fromClient) {
            active.clientBytes(buffer, index, length);
        } else {
            active.serverBytes(buffer, index, length);
        }
    }

    private boolean isHandshakeCompleted(SSLEngineResult.HandshakeStatus status) {
        if (status == SSLEngineResult.HandshakeStatus.FINISHED) {
            return true;
        }
        return (status == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING && observedBytes && isValidSession(delegate.getSession()));
    }

    private SSLSession publishLocked(TlsHandshakeCapture active) {
        capture = null;
        final SSLSession session = delegate.getSession();
        if (session == null) {
            return null;
        }
        session.putValue(TlsHandshakeInfo.SESSION_KEY, active.info());
        return session;
    }

    private void notifyListener(SSLSession session) {
        if (session == null || onHandshakeComplete == null) {
            return;
        }
        try {
            onHandshakeComplete.accept(session);
        } catch (Exception e) {
            log.warn("TLS handshake completion listener failed{}", peerDescription(), e);
        }
    }

    private String peerDescription() {
        final String host = getPeerHost();
        final int port = getPeerPort();
        if (host == null) {
            return "";
        }
        return port >= 0 ? " for peer " + host + ":" + port : " for peer " + host;
    }

    private static boolean isValidSession(SSLSession session) {
        return session != null && session.isValid() && !INVALID_CIPHER_SUITE.equals(session.getCipherSuite());
    }
}
