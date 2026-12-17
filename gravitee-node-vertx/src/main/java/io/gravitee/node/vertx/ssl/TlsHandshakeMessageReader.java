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
import java.util.Arrays;

/**
 * Reassembles the plaintext handshake messages one peer sends, across TLS records and reads of any size, and hands
 * each to a listener until the listener has seen enough or the traffic is encrypted.
 * <p>
 * The bytes come from an untrusted peer: every length is bounded, and any malformed input ends the reading instead
 * of failing the caller. The TLS engine validates the same bytes on its own.
 */
final class TlsHandshakeMessageReader {

    @FunctionalInterface
    interface Listener {
        /**
         * @return whether to keep reading the following messages
         */
        boolean onMessage(int type, ByteBuffer body);
    }

    private static final int RECORD_HEADER = 5;
    private static final int MESSAGE_HEADER = 4;
    private static final int CHANGE_CIPHER_SPEC = 20;
    private static final int HANDSHAKE = 22;
    /** RFC 8446 section 5.1, plus the expansion TLS 1.2 allows. */
    private static final int MAX_RECORD = (1 << 14) + 2048;
    /** Enough for a hello and, in TLS 1.2, the certificate chain before the server key exchange. */
    private static final int MAX_BUFFERED = 64 * 1024;

    private final Listener listener;
    private final Bytes records = new Bytes();
    private final Bytes messages = new Bytes();
    private boolean done;

    TlsHandshakeMessageReader(Listener listener) {
        this.listener = listener;
    }

    boolean isDone() {
        return done;
    }

    int remainingCapacity() {
        return done ? 0 : Math.max(0, MAX_BUFFERED - records.size());
    }

    void stop() {
        done = true;
    }

    void read(byte[] bytes) {
        if (done || bytes.length == 0) {
            return;
        }
        if (!records.append(bytes, 0, bytes.length)) {
            done = true;
            return;
        }
        try {
            readRecords();
        } catch (RuntimeException malformed) {
            done = true;
        }
    }

    private void readRecords() {
        while (!done && records.size() >= RECORD_HEADER) {
            final int type = records.u8(0);
            final int length = records.u16(3);
            if (length > MAX_RECORD) {
                done = true;
                return;
            }
            if (records.size() < RECORD_HEADER + length) {
                return;
            }
            if (type == HANDSHAKE) {
                if (!messages.append(records.data, records.start + RECORD_HEADER, length)) {
                    done = true;
                    return;
                }
                records.consume(RECORD_HEADER + length);
                readMessages();
            } else if (type == CHANGE_CIPHER_SPEC) {
                records.consume(RECORD_HEADER + length);
            } else {
                done = true;
            }
        }
    }

    private void readMessages() {
        while (!done && messages.size() >= MESSAGE_HEADER) {
            final int type = messages.u8(0);
            final int length = (messages.u8(1) << 16) | messages.u16(2);
            if (length > MAX_BUFFERED) {
                done = true;
                return;
            }
            if (messages.size() < MESSAGE_HEADER + length) {
                return;
            }
            final ByteBuffer body = ByteBuffer.wrap(messages.data, messages.start + MESSAGE_HEADER, length).slice().asReadOnlyBuffer();
            final boolean more = listener.onMessage(type, body);
            messages.consume(MESSAGE_HEADER + length);
            if (!more) {
                done = true;
            }
        }
    }

    private static final class Bytes {

        private byte[] data = new byte[0];
        private int start;
        private int end;

        int size() {
            return end - start;
        }

        int u8(int index) {
            return data[start + index] & 0xff;
        }

        int u16(int index) {
            return (u8(index) << 8) | u8(index + 1);
        }

        void consume(int length) {
            start += length;
        }

        boolean append(byte[] bytes, int offset, int length) {
            if (size() + length > MAX_BUFFERED) {
                return false;
            }
            if (end + length > data.length) {
                final byte[] grown = Arrays.copyOfRange(data, start, start + Math.max(size() + length, 2 * size()));
                end -= start;
                start = 0;
                data = grown;
            }
            System.arraycopy(bytes, offset, data, end, length);
            end += length;
            return true;
        }
    }
}
