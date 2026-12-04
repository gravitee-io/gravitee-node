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
import io.gravitee.plugin.configurations.redis.RedisClientOptions;
import io.gravitee.plugin.configurations.redis.RedisClusterOptions;
import io.gravitee.plugin.configurations.redis.RedisSentinelOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.RedisOptions;
import io.vertx.redis.client.RedisStandaloneConnectOptions;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Redis client for Sentinel deployments whose Sentinel nodes and data nodes use different passwords.
 *
 * <p>The Vert.x Sentinel client authenticates to the master with the credentials of the Sentinel node it
 * discovered the master through (vert-x3/vertx-redis-client#507), so it cannot use two passwords. This client
 * asks each configured Sentinel node for the master over a connection authenticated with the Sentinel
 * password, and sends commands through a standalone client that connects to that master with the data
 * credentials. Sentinel nodes that are not configured are never queried.
 */
final class SplitCredentialsSentinelRedis implements Redis {

    static final long MIN_SENTINEL_LOOKUP_TIMEOUT_MILLIS = 1_000;

    private final MasterResolver resolver;
    private final Redis masterClient;

    private SplitCredentialsSentinelRedis(MasterResolver resolver, Redis masterClient) {
        this.resolver = resolver;
        this.masterClient = masterClient;
    }

    static boolean appliesTo(RedisClientOptions options) {
        RedisSentinelOptions sentinel = options.getSentinel();
        RedisClusterOptions cluster = options.getCluster();
        boolean sentinelMode = sentinel != null && sentinel.isEnabled() && sentinel.getNodes() != null && !sentinel.getNodes().isEmpty();
        boolean clusterMode = cluster != null && cluster.isEnabled() && cluster.getNodes() != null && !cluster.getNodes().isEmpty();
        return (
            sentinelMode &&
            !clusterMode &&
            hasText(options.getPassword()) &&
            hasText(sentinel.getPassword()) &&
            !options.getPassword().equals(sentinel.getPassword())
        );
    }

    static Redis create(Vertx vertx, RedisClientOptions options, Function<RedisClientOptions, RedisOptions> buildRedisOptions) {
        List<Supplier<Redis>> sentinels = options
            .getSentinel()
            .getNodes()
            .stream()
            .<Supplier<Redis>>map(node -> {
                RedisOptions nodeOptions = buildRedisOptions.apply(sentinelNodeOptions(options, node));
                return () -> Redis.createClient(vertx, nodeOptions);
            })
            .toList();

        RedisOptions masterOptions = buildRedisOptions.apply(copy(options).sentinel(null).build());
        MasterResolver resolver = new MasterResolver(
            sentinels,
            options
                .getSentinel()
                .getNodes()
                .stream()
                .map(node -> node.getHost() + ":" + node.getPort())
                .toList(),
            options.getSentinel().getMasterId(),
            masterOptions.getTopologyCacheTTL(),
            Math.max(MIN_SENTINEL_LOOKUP_TIMEOUT_MILLIS, options.getConnectTimeout())
        );
        String endpoint = masterOptions.getEndpoint();
        // Vert.x calls this supplier for every new connection; the resolver cache keeps that to one lookup per TTL.
        Redis masterClient = Redis.createStandaloneClient(vertx, masterOptions, () ->
            resolver
                .resolve()
                .map(master -> new RedisStandaloneConnectOptions(masterOptions).setConnectionString(withHostAndPort(endpoint, master)))
        );
        return new SplitCredentialsSentinelRedis(resolver, masterClient);
    }

    /** Like the Vert.x Sentinel client, Sentinel nodes get the password only, never the data username. */
    private static RedisClientOptions sentinelNodeOptions(RedisClientOptions options, HostAndPort node) {
        return copy(options)
            .host(node.getHost())
            .port(node.getPort())
            .username(null)
            .password(options.getSentinel().getPassword())
            .sentinel(null)
            .build();
    }

    static RedisClientOptions.RedisClientOptionsBuilder copy(RedisClientOptions options) {
        return RedisClientOptions.builder()
            .host(options.getHost())
            .port(options.getPort())
            .username(options.getUsername())
            .password(options.getPassword())
            .useSsl(options.isUseSsl())
            .ssl(options.getSsl())
            .sentinel(options.getSentinel())
            .cluster(options.getCluster())
            .maxPoolSize(options.getMaxPoolSize())
            .maxPoolWaiting(options.getMaxPoolWaiting())
            .poolCleanerInterval(options.getPoolCleanerInterval())
            .poolRecycleTimeout(options.getPoolRecycleTimeout())
            .maxWaitingHandlers(options.getMaxWaitingHandlers())
            .connectTimeout(options.getConnectTimeout())
            .idleTimeout(options.getIdleTimeout());
    }

    static String withHostAndPort(String endpoint, String hostAndPort) {
        int authorityStart = endpoint.indexOf("://") + 3;
        int userinfoEnd = endpoint.lastIndexOf('@');
        String prefix = userinfoEnd >= authorityStart ? endpoint.substring(0, userinfoEnd + 1) : endpoint.substring(0, authorityStart);
        return prefix + hostAndPort;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isEmpty();
    }

    @Override
    public Future<RedisConnection> connect() {
        return masterClient.connect();
    }

    @Override
    public Future<Response> send(Request command) {
        return masterClient.send(command);
    }

    @Override
    public Future<List<Response>> batch(List<Request> commands) {
        return masterClient.batch(commands);
    }

    @Override
    public Future<Void> close() {
        return Future.join(masterClient.close(), resolver.close()).mapEmpty();
    }

    /**
     * Resolves the master address and caches the outcome, success or failure, for the topology cache TTL, as the
     * Vert.x Sentinel client does. Only one lookup runs at a time; callers arriving meanwhile share its result.
     */
    static final class MasterResolver {

        private final List<Supplier<Redis>> sentinelFactories;
        private final List<String> sentinelAddresses;
        private final Redis[] sentinels;
        private final String masterId;
        private final long cacheTtlNanos;
        private final long lookupTimeoutMillis;
        private int preferred;
        private boolean closed;
        private Future<String> lastOutcome;
        private long lastOutcomeAt;
        private Future<String> inFlight;

        MasterResolver(
            List<Supplier<Redis>> sentinelFactories,
            List<String> sentinelAddresses,
            String masterId,
            long cacheTtlMillis,
            long lookupTimeoutMillis
        ) {
            this.sentinelFactories = sentinelFactories;
            this.sentinelAddresses = sentinelAddresses;
            this.sentinels = new Redis[sentinelFactories.size()];
            this.masterId = masterId;
            this.cacheTtlNanos = TimeUnit.MILLISECONDS.toNanos(cacheTtlMillis);
            this.lookupTimeoutMillis = lookupTimeoutMillis;
        }

        Future<String> resolve() {
            Promise<String> promise = Promise.promise();
            int first;
            synchronized (this) {
                if (closed) {
                    return Future.failedFuture("Redis client is closed");
                }
                if (lastOutcome != null && System.nanoTime() - lastOutcomeAt < cacheTtlNanos) {
                    return lastOutcome;
                }
                if (inFlight != null) {
                    return inFlight;
                }
                inFlight = promise.future();
                first = preferred;
            }
            Future.succeededFuture()
                .compose(ignored -> ask(first, 0, new ArrayList<>()))
                .onComplete(outcome -> {
                    synchronized (this) {
                        inFlight = null;
                        lastOutcome = outcome.succeeded() ? Future.succeededFuture(outcome.result()) : Future.failedFuture(outcome.cause());
                        lastOutcomeAt = System.nanoTime();
                    }
                    promise.handle(outcome);
                });
            return promise.future();
        }

        /** Asks the Sentinel at {@code index}, then the next ones in turn until one knows the master. */
        private Future<String> ask(int index, int attempt, List<Throwable> failures) {
            if (attempt == sentinelFactories.size()) {
                return Future.failedFuture(allSentinelsFailed(failures));
            }
            Redis sentinel = sentinelAt(index);
            if (sentinel == null) {
                return Future.failedFuture("Redis client is closed");
            }
            int next = (index + 1) % sentinelFactories.size();
            return sentinel
                .send(Request.cmd(Command.SENTINEL).arg("GET-MASTER-ADDR-BY-NAME").arg(masterId))
                .timeout(lookupTimeoutMillis, TimeUnit.MILLISECONDS)
                .transform(reply -> {
                    if (reply.failed()) {
                        // drop the connection: after a timeout it may still be waiting on a hung node
                        discard(index, sentinel);
                        failures.add(
                            new IllegalStateException(sentinelAddresses.get(index) + ": " + reply.cause().getMessage(), reply.cause())
                        );
                        return ask(next, attempt + 1, failures);
                    }
                    Response address = reply.result();
                    if (address == null || address.size() < 2) {
                        failures.add(new IllegalStateException(sentinelAddresses.get(index) + ": does not know master '" + masterId + "'"));
                        return ask(next, attempt + 1, failures);
                    }
                    prefer(index);
                    return Future.succeededFuture(hostAndPort(address));
                });
        }

        private IllegalStateException allSentinelsFailed(List<Throwable> failures) {
            String causes = failures.stream().map(Throwable::getMessage).collect(Collectors.joining("; "));
            IllegalStateException error = new IllegalStateException(
                "Unable to resolve Redis master '" + masterId + "' from any Sentinel node: " + causes
            );
            failures.forEach(error::addSuppressed);
            return error;
        }

        private static String hostAndPort(Response address) {
            String host = address.get(0).toString();
            return (host.contains(":") ? "[" + host + "]" : host) + ":" + address.get(1).toInteger();
        }

        private synchronized Redis sentinelAt(int index) {
            if (!closed && sentinels[index] == null) {
                sentinels[index] = sentinelFactories.get(index).get();
            }
            return sentinels[index];
        }

        private synchronized void prefer(int index) {
            preferred = index;
        }

        private synchronized void discard(int index, Redis sentinel) {
            if (sentinels[index] == sentinel) {
                sentinels[index] = null;
                sentinel.close();
            }
        }

        synchronized Future<Void> close() {
            closed = true;
            List<Future<Void>> closing = new ArrayList<>();
            for (int i = 0; i < sentinels.length; i++) {
                if (sentinels[i] != null) {
                    closing.add(sentinels[i].close());
                    sentinels[i] = null;
                }
            }
            return Future.join(closing).mapEmpty();
        }
    }
}
