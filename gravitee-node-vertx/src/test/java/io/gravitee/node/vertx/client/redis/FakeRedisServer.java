/*
 * Copyright © 2015 The Gravitee team (http://gravitee.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.gravitee.node.vertx.client.redis;

import io.gravitee.plugin.configurations.redis.HostAndPort;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Speaks just enough RESP2 to stand in for a password-protected Redis master or Sentinel: it answers
 * {@code HELLO} as an old server would, so clients authenticate with {@code AUTH}, and it can stop
 * replying to simulate a hung node.
 */
final class FakeRedisServer {

    private final String user;
    private final String password;
    private final AtomicReference<String> masterAddress = new AtomicReference<>();
    private final AtomicBoolean hung = new AtomicBoolean();
    private final AtomicInteger openConnections = new AtomicInteger();
    private final AtomicInteger masterLookups = new AtomicInteger();
    private final Queue<String> authAttempts = new ConcurrentLinkedQueue<>();
    private final AtomicLong masterLookupDelayMillis = new AtomicLong();
    private final Vertx vertx;
    private final NetServer server;

    private FakeRedisServer(Vertx vertx, String user, String password) throws Exception {
        this.vertx = vertx;
        this.user = user;
        this.password = password;
        this.server = vertx
            .createNetServer()
            .connectHandler(this::handle)
            .listen(0, "127.0.0.1")
            .toCompletionStage()
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);
    }

    static FakeRedisServer master(Vertx vertx, String user, String password) throws Exception {
        return new FakeRedisServer(vertx, user, password);
    }

    static FakeRedisServer sentinel(Vertx vertx, String password, FakeRedisServer master) throws Exception {
        FakeRedisServer sentinel = new FakeRedisServer(vertx, "default", password);
        sentinel.masterAddress.set(master.address());
        return sentinel;
    }

    /** Makes this Sentinel answer that it does not monitor the master. */
    void forgetMaster() {
        masterAddress.set(null);
    }

    /** Makes this Sentinel report {@code master} as the current master, as after a failover. */
    void pointTo(FakeRedisServer master) {
        masterAddress.set(master.address());
    }

    void delayMasterLookups(long millis) {
        masterLookupDelayMillis.set(millis);
    }

    void hang(boolean hung) {
        this.hung.set(hung);
    }

    HostAndPort hostAndPort() {
        return HostAndPort.builder().host("127.0.0.1").port(server.actualPort()).build();
    }

    int openConnections() {
        return openConnections.get();
    }

    int masterLookups() {
        return masterLookups.get();
    }

    /** Each {@code AUTH} received, as {@code user:password}. */
    List<String> authAttempts() {
        return List.copyOf(authAttempts);
    }

    private String address() {
        return "127.0.0.1:" + server.actualPort();
    }

    private void handle(NetSocket socket) {
        openConnections.incrementAndGet();
        socket.closeHandler(v -> openConnections.decrementAndGet());
        AtomicBoolean authenticated = new AtomicBoolean();
        StringBuilder pending = new StringBuilder();
        socket.handler(data -> {
            pending.append(data.toString());
            List<String> command;
            while ((command = nextCommand(pending)) != null) {
                if (hung.get()) {
                    continue;
                }
                String reply = reply(command, authenticated);
                long delay = masterLookupDelayMillis.get();
                if (delay > 0 && command.get(0).equalsIgnoreCase("SENTINEL")) {
                    vertx.setTimer(delay, id -> socket.write(reply));
                } else {
                    socket.write(reply);
                }
            }
        });
    }

    private String reply(List<String> command, AtomicBoolean authenticated) {
        String name = command.get(0).toUpperCase();
        if (name.equals("HELLO")) {
            return "-ERR unknown command 'HELLO'\r\n";
        }
        if (name.equals("AUTH")) {
            String attemptUser = command.size() > 2 ? command.get(1) : "default";
            String attemptPassword = command.get(command.size() - 1);
            authAttempts.add(attemptUser + ":" + attemptPassword);
            authenticated.set(user.equals(attemptUser) && password.equals(attemptPassword));
            return authenticated.get() ? "+OK\r\n" : "-WRONGPASS invalid username-password pair or user is disabled.\r\n";
        }
        if (!authenticated.get()) {
            return "-NOAUTH Authentication required.\r\n";
        }
        if (name.equals("PING")) {
            return "+PONG\r\n";
        }
        if (name.equals("SENTINEL") && command.size() == 3 && command.get(1).equalsIgnoreCase("GET-MASTER-ADDR-BY-NAME")) {
            masterLookups.incrementAndGet();
            String address = masterAddress.get();
            if (address == null || !command.get(2).equals("mymaster")) {
                return "*-1\r\n";
            }
            String[] parts = address.split(":");
            return "*2\r\n" + bulk(parts[0]) + bulk(parts[1]);
        }
        if (name.equals("SENTINEL") && command.size() == 3 && List.of("SENTINELS", "SLAVES").contains(command.get(1).toUpperCase())) {
            return "*0\r\n";
        }
        return "-ERR unsupported by this fake\r\n";
    }

    private static String bulk(String value) {
        return "$" + value.length() + "\r\n" + value + "\r\n";
    }

    /** Removes and returns the first complete command, or returns null if none has fully arrived. */
    private static List<String> nextCommand(StringBuilder pending) {
        int lineEnd = pending.indexOf("\r\n");
        if (lineEnd < 0) {
            return null;
        }
        int count = Integer.parseInt(pending.substring(1, lineEnd));
        int position = lineEnd + 2;
        List<String> parts = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int headerEnd = pending.indexOf("\r\n", position);
            if (headerEnd < 0) {
                return null;
            }
            int length = Integer.parseInt(pending.substring(position + 1, headerEnd));
            int valueStart = headerEnd + 2;
            if (pending.length() < valueStart + length + 2) {
                return null;
            }
            parts.add(pending.substring(valueStart, valueStart + length));
            position = valueStart + length + 2;
        }
        pending.delete(0, position);
        return parts;
    }
}
