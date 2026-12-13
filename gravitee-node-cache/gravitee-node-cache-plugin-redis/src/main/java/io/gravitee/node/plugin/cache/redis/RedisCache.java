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
package io.gravitee.node.plugin.cache.redis;

import io.gravitee.node.api.cache.Cache;
import io.gravitee.node.api.cache.CacheConfiguration;
import io.gravitee.node.api.cache.CacheException;
import io.gravitee.node.api.cache.CacheListener;
import io.gravitee.node.api.cache.ValueMapper;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.vertx.core.Future;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.ResponseType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import lombok.CustomLog;

/**
 * Listeners are notified asynchronously, so a slow or failing listener never delays or fails the caller. Each cache delivers
 * its events one at a time, in the order Redis answered the writes; concurrent writers on one key may be answered in another
 * order than Redis applied them. A slow listener delays the events of its own cache only, and events beyond
 * {@value #MAX_PENDING_LISTENER_EVENTS} waiting ones are dropped with a warning. Listeners hear of the writes made through this
 * cache instance only, not of those made by other nodes, and are never told of expired entries: Redis does not report them
 * without keyspace notifications.
 *
 * @author Guillaume LAMIRAND (guillaume.lamirand at graviteesource.com)
 * @author GraviteeSource Team
 */
@CustomLog
public class RedisCache<V> implements Cache<String, V> {

    public static final String SEPARATOR = ".";

    static final int MAX_PENDING_LISTENER_EVENTS = 10_000;

    /** Threads shared by every cache; each cache drains its own queue on one of them at a time. */
    private static final ExecutorService LISTENER_THREADS = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "gio-cache-redis-listeners");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Write the value and return the previous one in a single, atomic step.
     * Lua is used rather than {@code SET ... GET} so that Redis versions older than 6.2 keep working.
     * KEYS[1]: entry key, ARGV[1]: value, ARGV[2]: time to live in milliseconds, 0 for none.
     */
    private static final LuaScript PUT_SCRIPT = new LuaScript(
        "local old = redis.call('GET', KEYS[1]) " +
            "if tonumber(ARGV[2]) > 0 then redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2]) " +
            "else redis.call('SET', KEYS[1], ARGV[1]) end " +
            "return old"
    );

    /**
     * Remove the entry and return its value in a single, atomic step (same as {@code GETDEL}, Redis 6.2+).
     * KEYS[1]: entry key.
     */
    private static final LuaScript EVICT_SCRIPT = new LuaScript(
        "local old = redis.call('GET', KEYS[1]) if old then redis.call('DEL', KEYS[1]) end return old"
    );

    /**
     * Read the value and push its expiry back by the idle time, in a single step.
     * KEYS[1]: entry key, ARGV[1]: time to idle in milliseconds.
     */
    private static final LuaScript GET_SCRIPT = new LuaScript(
        "local value = redis.call('GET', KEYS[1]) if value then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end return value"
    );

    /**
     * Write the computed value, or delete the entry when there is none, only if the entry still holds the value read before
     * computing. Returns 1 when applied, 0 when the entry changed in the meantime.
     * KEYS[1]: entry key, ARGV[1]: 1 when a value was read, ARGV[2]: the value read, ARGV[3]: 1 when a value is to be written,
     * ARGV[4]: the value to write, ARGV[5]: time to live in milliseconds, 0 for none.
     */
    private static final LuaScript COMPARE_AND_SET_SCRIPT = new LuaScript(
        "local current = redis.call('GET', KEYS[1]) " +
            "if ARGV[1] == '1' then if current ~= ARGV[2] then return 0 end elseif current then return 0 end " +
            "if ARGV[3] ~= '1' then redis.call('DEL', KEYS[1]) " +
            "elseif tonumber(ARGV[5]) > 0 then redis.call('SET', KEYS[1], ARGV[4], 'PX', ARGV[5]) " +
            "else redis.call('SET', KEYS[1], ARGV[4]) end " +
            "return 1"
    );

    private static final int COMPUTE_MAX_ATTEMPTS = 16;
    private static final int COMPUTE_MAX_BACKOFF_SHIFT = 6;

    private final String name;
    private final CacheConfiguration configuration;
    private final ValueMapper<V, String> valueMapper;
    private final RedisAPI redisAPI;
    private final Map<String, CacheListener<String, V>> cacheListeners = new ConcurrentHashMap<>();
    private final int maxPendingListenerEvents;
    private final Queue<Consumer<CacheListener<String, V>>> listenerEvents = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pendingListenerEvents = new AtomicInteger();
    private final AtomicBoolean drainingListenerEvents = new AtomicBoolean();
    private final AtomicBoolean listenerBacklogReported = new AtomicBoolean();
    private final AtomicBoolean unreadableValueReported = new AtomicBoolean();

    public RedisCache(String name, RedisAPI redisAPI, ValueMapper<V, String> mapper) {
        this(name, new CacheConfiguration(), redisAPI, mapper);
    }

    public RedisCache(String name, CacheConfiguration configuration, RedisAPI redisAPI, ValueMapper<V, String> mapper) {
        this(name, configuration, redisAPI, mapper, MAX_PENDING_LISTENER_EVENTS);
    }

    RedisCache(
        String name,
        CacheConfiguration configuration,
        RedisAPI redisAPI,
        ValueMapper<V, String> mapper,
        int maxPendingListenerEvents
    ) {
        this.maxPendingListenerEvents = maxPendingListenerEvents;
        this.name = name;
        this.configuration = configuration;
        this.redisAPI = redisAPI;
        if (mapper == null) {
            throw new IllegalArgumentException("ValueMapper required for Redis Cache");
        }
        this.valueMapper = mapper;
    }

    @Override
    public String getName() {
        return this.name;
    }

    private String getRedisEntryKey(String key) {
        return this.name + SEPARATOR + key;
    }

    private Single<Response> throwExceptionOnError(Response response) {
        if (ResponseType.ERROR == response.type()) {
            return Single.error(new CacheException("Error during cache operation: " + response.format()));
        }
        return Single.just(response);
    }

    @Override
    public Collection<V> values() {
        throw new UnsupportedOperationException("Redis cache does not support values operation");
    }

    @Override
    public Flowable<String> rxKeys() {
        return Single.defer(() -> Single.fromCompletionStage(this.redisAPI.keys(getRedisEntryKey("*")).toCompletionStage()))
            .flatMap(this::throwExceptionOnError)
            .flattenStreamAsFlowable(Response::stream)
            .map(response -> response.toString(StandardCharsets.UTF_8).replace(getRedisEntryKey(""), ""))
            .onErrorResumeNext(ex -> Flowable.error(new CacheException("Keys cannot be listed from cache", ex)));
    }

    @Override
    public Set<String> keys() {
        return this.rxKeys().collectInto(new HashSet<String>(), HashSet::add).blockingGet();
    }

    @Override
    public Set<Map.Entry<String, V>> entrySet() {
        throw new UnsupportedOperationException("Redis cache does not support entrySet operation");
    }

    @Override
    public int size() {
        throw new UnsupportedOperationException("Redis cache does not support size operation");
    }

    @Override
    public boolean isEmpty() {
        return this.rxIsEmpty().blockingGet();
    }

    @Override
    public Single<Boolean> rxIsEmpty() {
        return this.rxKeys().isEmpty();
    }

    @Override
    public boolean containsKey(String key) {
        return this.rxContainsKey(key).blockingGet();
    }

    @Override
    public Single<Boolean> rxContainsKey(String key) {
        return Single.defer(() -> Single.fromCompletionStage(this.redisAPI.exists(List.of(getRedisEntryKey(key))).toCompletionStage()))
            .flatMap(this::throwExceptionOnError)
            .map(resp -> resp.toInteger() > 0)
            .onErrorResumeNext(ex -> Single.error(new CacheException("Key existence cannot be tested from cache", ex)));
    }

    @Override
    public V get(String key) {
        return this.rxGet(key).blockingGet();
    }

    @Override
    public Maybe<V> rxGet(String key) {
        return Maybe.defer(() -> Maybe.fromCompletionStage(readRequest(key).toCompletionStage()))
            .flatMapSingle(this::throwExceptionOnError)
            .onErrorResumeNext(ex -> Maybe.error(new CacheException("Value cannot be read from cache", ex)))
            .flatMap(response -> Maybe.fromOptional(readableValue(key, asString(response))));
    }

    private Future<Response> readRequest(String key) {
        return refreshesOnRead()
            ? runScript(GET_SCRIPT, getRedisEntryKey(key), Long.toString(configuration.getTimeToIdleInMs()))
            : this.redisAPI.get(getRedisEntryKey(key));
    }

    @Override
    public V put(String key, V value) {
        return this.rxPut(key, value).blockingGet();
    }

    @Override
    public Maybe<V> rxPut(String key, V value) {
        return put(key, value, 0);
    }

    @Override
    public V put(String key, V value, long ttl, TimeUnit ttlUnit) {
        return this.rxPut(key, value, ttl, ttlUnit).blockingGet();
    }

    @Override
    public Maybe<V> rxPut(String key, V value, long ttl, TimeUnit ttlUnit) {
        return put(key, value, ttlUnit.toMillis(ttl));
    }

    private Maybe<V> put(String key, V value, long ttlInMs) {
        final long effectiveTtlInMs;
        try {
            effectiveTtlInMs = expiryOnWrite(effectiveTimeToLive(ttlInMs));
        } catch (IllegalArgumentException e) {
            return Maybe.error(e);
        }
        return Maybe.defer(() ->
            Maybe.fromCompletionStage(
                runScript(
                    PUT_SCRIPT,
                    getRedisEntryKey(key),
                    valueMapper.toCachedValue(value),
                    Long.toString(effectiveTtlInMs)
                ).toCompletionStage()
            )
        )
            .map(response -> readableValue(key, asString(response)))
            .defaultIfEmpty(Optional.empty())
            .flatMapMaybe(oldValue -> {
                notifyListeners(listener ->
                    oldValue.ifPresentOrElse(old -> listener.onEntryUpdated(key, old, value), () -> listener.onEntryAdded(key, value))
                );
                return Maybe.fromOptional(oldValue);
            })
            .onErrorResumeNext(ex -> Maybe.error(new CacheException("Unable to add cache Entry", ex)));
    }

    @Override
    public void putAll(Map<? extends String, ? extends V> m) {
        this.rxPutAll(m).blockingAwait();
    }

    @Override
    public Completable rxPutAll(Map<? extends String, ? extends V> m) {
        return Flowable.fromIterable(m.entrySet()).flatMapCompletable(entry ->
            this.rxPut(entry.getKey(), entry.getValue()).ignoreElement()
        );
    }

    @Override
    public V computeIfAbsent(String key, Function<? super String, ? extends V> remappingFunction) {
        return this.rxComputeIfAbsent(key, remappingFunction).blockingGet();
    }

    @Override
    public Maybe<V> rxComputeIfAbsent(String key, Function<? super String, ? extends V> mappingFunction) {
        return computeEntry(key, (k, current) -> mappingFunction.apply(k), true, false, 0);
    }

    @Override
    public V computeIfAbsent(String key, Function<? super String, ? extends V> mappingFunction, long ttl, TimeUnit ttlUnit) {
        return this.rxComputeIfAbsent(key, mappingFunction, ttl, ttlUnit).blockingGet();
    }

    /**
     * Same as {@link #rxComputeIfAbsent(String, Function)}, the written entry expiring after the given time to live.
     */
    @Override
    public Maybe<V> rxComputeIfAbsent(String key, Function<? super String, ? extends V> mappingFunction, long ttl, TimeUnit ttlUnit) {
        return computeEntry(key, (k, current) -> mappingFunction.apply(k), true, false, ttlUnit.toMillis(ttl));
    }

    @Override
    public V computeIfPresent(String key, BiFunction<? super String, ? super V, ? extends V> remappingFunction) {
        return this.rxComputeIfPresent(key, remappingFunction).blockingGet();
    }

    @Override
    public Maybe<V> rxComputeIfPresent(String key, BiFunction<? super String, ? super V, ? extends V> remappingFunction) {
        return computeEntry(key, remappingFunction, false, true, 0);
    }

    @Override
    public V computeIfPresent(
        String key,
        BiFunction<? super String, ? super V, ? extends V> remappingFunction,
        long ttl,
        TimeUnit ttlUnit
    ) {
        return this.rxComputeIfPresent(key, remappingFunction, ttl, ttlUnit).blockingGet();
    }

    /**
     * Same as {@link #rxComputeIfPresent(String, BiFunction)}, the written entry expiring after the given time to live.
     */
    @Override
    public Maybe<V> rxComputeIfPresent(
        String key,
        BiFunction<? super String, ? super V, ? extends V> remappingFunction,
        long ttl,
        TimeUnit ttlUnit
    ) {
        return computeEntry(key, remappingFunction, false, true, ttlUnit.toMillis(ttl));
    }

    @Override
    public V compute(String key, BiFunction<? super String, ? super V, ? extends V> remappingFunction) {
        return this.rxCompute(key, remappingFunction).blockingGet();
    }

    @Override
    public Maybe<V> rxCompute(String key, BiFunction<? super String, ? super V, ? extends V> remappingFunction) {
        return computeEntry(key, remappingFunction, true, true, 0);
    }

    @Override
    public V compute(String key, BiFunction<? super String, ? super V, ? extends V> remappingFunction, long ttl, TimeUnit ttlUnit) {
        return this.rxCompute(key, remappingFunction, ttl, ttlUnit).blockingGet();
    }

    /**
     * Same as {@link #rxCompute(String, BiFunction)}, the written entry expiring after the given time to live.
     */
    @Override
    public Maybe<V> rxCompute(
        String key,
        BiFunction<? super String, ? super V, ? extends V> remappingFunction,
        long ttl,
        TimeUnit ttlUnit
    ) {
        return computeEntry(key, remappingFunction, true, true, ttlUnit.toMillis(ttl));
    }

    /**
     * Computes the entry as {@link java.util.concurrent.ConcurrentMap#compute} does, with an optimistic compare-and-set: the
     * value is read, the function applied in Java, and the result written only if the entry has not changed in the meantime.
     * On a conflict the whole step runs again, so the function may be applied more than once: it must be free of side effects
     * and must not block, as it runs on the Redis client event loop or the computation scheduler that paces the retries.
     * The value returned is always the one written. After {@value #COMPUTE_MAX_ATTEMPTS} conflicts the call fails with a
     * {@link CacheException}; an exception thrown by the function reaches the caller unchanged. A key written by many callers
     * at once can exhaust the attempts: compute is not meant for hot counters, which need an atomic increment.
     * The written entry gets the same expiry as a put with the same time to live. Each attempt sends the value read back to
     * Redis as the expected value, so its size counts twice in the traffic of a compute.
     */
    private Maybe<V> computeEntry(
        String key,
        BiFunction<? super String, ? super V, ? extends V> remappingFunction,
        boolean computeWhenAbsent,
        boolean computeWhenPresent,
        long ttlInMs
    ) {
        final long expiryInMs;
        try {
            expiryInMs = expiryOnWrite(effectiveTimeToLive(ttlInMs));
        } catch (IllegalArgumentException e) {
            return Maybe.error(e);
        }
        return Maybe.defer(() ->
            computeAttempt(key, remappingFunction, computeWhenAbsent, computeWhenPresent, expiryInMs, 1)
        ).onErrorResumeNext(ex -> {
            if (ex instanceof RemappingFailure failure) {
                return Maybe.error(failure.getCause());
            }
            return Maybe.error(ex instanceof CacheException ? ex : new CacheException("Unable to compute cache Entry", ex));
        });
    }

    private Maybe<V> computeAttempt(
        String key,
        BiFunction<? super String, ? super V, ? extends V> remappingFunction,
        boolean computeWhenAbsent,
        boolean computeWhenPresent,
        long expiryInMs,
        int attempt
    ) {
        if (attempt > COMPUTE_MAX_ATTEMPTS) {
            return Maybe.error(
                new CacheException(
                    "Unable to compute cache entry [" + key + "]: concurrently modified during " + COMPUTE_MAX_ATTEMPTS + " attempts"
                )
            );
        }
        return readCachedValue(key).flatMapMaybe(currentCachedValue -> {
            V current = currentCachedValue.flatMap(cachedValue -> readableValue(key, cachedValue)).orElse(null);
            if (current == null ? !computeWhenAbsent : !computeWhenPresent) {
                return Maybe.fromOptional(Optional.ofNullable(current));
            }
            V computed;
            try {
                computed = remappingFunction.apply(key, current);
            } catch (RuntimeException e) {
                throw new RemappingFailure(e);
            }
            if (current == null && computed == null) {
                return Maybe.empty();
            }
            Optional<String> computedCachedValue = Optional.ofNullable(computed).map(valueMapper::toCachedValue);
            return compareAndSet(key, currentCachedValue, computedCachedValue, expiryInMs).flatMapMaybe(applied -> {
                if (!applied) {
                    // A random pause growing with each attempt spreads the writers of a hot key, which would otherwise keep colliding.
                    long backoffMs = ThreadLocalRandom.current().nextLong(1L << Math.min(attempt, COMPUTE_MAX_BACKOFF_SHIFT));
                    return Maybe.timer(backoffMs, TimeUnit.MILLISECONDS).flatMap(ignore ->
                        computeAttempt(key, remappingFunction, computeWhenAbsent, computeWhenPresent, expiryInMs, attempt + 1)
                    );
                }
                notifyComputed(key, current, computed);
                return Maybe.fromOptional(Optional.ofNullable(computed));
            });
        });
    }

    /**
     * The entry as Redis holds it. In a cache that refreshes on read, reading it counts as an access, as for get: a compute
     * that returns the present value without writing still pushes its expiry back.
     */
    private Single<Optional<String>> readCachedValue(String key) {
        final var request = refreshesOnRead()
            ? runScript(GET_SCRIPT, getRedisEntryKey(key), Long.toString(configuration.getTimeToIdleInMs()))
            : this.redisAPI.get(getRedisEntryKey(key));
        return Maybe.fromCompletionStage(request.toCompletionStage())
            .flatMapSingle(this::throwExceptionOnError)
            .map(response -> Optional.of(asString(response)))
            .defaultIfEmpty(Optional.empty());
    }

    /**
     * A stored value this mapper cannot read (one written in another format, during a rolling upgrade for instance) is
     * absent for every operation: get finds nothing, put and evict return no previous value, and compute writes over it as
     * over an absent entry. Failing instead would leave the entry unusable until it expires. A compare-and-set still
     * expects its cached form, so a compute replaces it only if nobody else changed it in the meantime.
     */
    private Optional<V> readableValue(String key, String cachedValue) {
        try {
            return Optional.ofNullable(valueMapper.toValue(cachedValue));
        } catch (Exception e) {
            // Every read of such an entry fails the same way until it is written again: warn once, not on every read
            if (!unreadableValueReported.getAndSet(true)) {
                log.warn(
                    "Value of cache entry '{}' in cache '{}' cannot be read, treated as absent; further ones are logged at debug level: {}",
                    key,
                    name,
                    e.toString()
                );
            } else {
                log.debug("Value of cache entry '{}' in cache '{}' cannot be read, treated as absent: {}", key, name, e.toString());
            }
            return Optional.empty();
        }
    }

    /** An exception thrown by the caller's function, carried through the reactive chain to reach the caller unchanged. */
    private static final class RemappingFailure extends RuntimeException {

        private RemappingFailure(RuntimeException cause) {
            super(cause);
        }
    }

    /**
     * The comparison is made on the cached form, the only one Redis holds, so it does not rely on the value type implementing
     * {@code equals}.
     */
    private Single<Boolean> compareAndSet(String key, Optional<String> expectedCachedValue, Optional<String> newCachedValue, long expiryInMs) {
        return Single.fromCompletionStage(
            runScript(
                COMPARE_AND_SET_SCRIPT,
                getRedisEntryKey(key),
                expectedCachedValue.isPresent() ? "1" : "0",
                expectedCachedValue.orElse(""),
                newCachedValue.isPresent() ? "1" : "0",
                newCachedValue.orElse(""),
                Long.toString(expiryInMs)
            ).toCompletionStage()
        )
            .flatMap(this::throwExceptionOnError)
            .map(response -> response.toInteger() == 1);
    }

    private void notifyComputed(String key, V oldValue, V newValue) {
        notifyListeners(listener -> {
            if (newValue == null) {
                listener.onEntryEvicted(key, oldValue);
            } else if (oldValue == null) {
                listener.onEntryAdded(key, newValue);
            } else {
                listener.onEntryUpdated(key, oldValue, newValue);
            }
        });
    }

    @Override
    public V evict(String key) {
        return this.rxEvict(key).blockingGet();
    }

    @Override
    public Maybe<V> rxEvict(String key) {
        return Maybe.defer(() -> Maybe.fromCompletionStage(runScript(EVICT_SCRIPT, getRedisEntryKey(key)).toCompletionStage()))
            .flatMap(response -> Maybe.fromOptional(readableValue(key, asString(response))))
            .doOnSuccess(value -> notifyListeners(listener -> listener.onEntryEvicted(key, value)))
            .onErrorResumeNext(ex -> Maybe.error(new CacheException("Unable to remove cache Entry", ex)));
    }

    @Override
    public void clear() {
        this.rxClear().blockingAwait();
    }

    @Override
    public Completable rxClear() {
        return this.rxKeys().flatMapCompletable(key -> rxEvict(key).ignoreElement());
    }

    @Override
    public String addCacheListener(CacheListener<String, V> listener) {
        String listenerCacheId = io.gravitee.common.utils.UUID.random().toString();
        cacheListeners.put(listenerCacheId, listener);

        return listenerCacheId;
    }

    @Override
    public boolean removeCacheListener(String listenerCacheId) {
        return cacheListeners.remove(listenerCacheId) != null;
    }

    /**
     * An entry written without its own time to live gets the one from the configuration, as in the other caches.
     * Its own time to live can't be bigger than the configured one.
     */
    private long effectiveTimeToLive(long ttlInMs) {
        long configuredTtlInMs = configuration.getTimeToLiveInMs();
        if (ttlInMs > 0) {
            if (configuredTtlInMs > 0 && configuredTtlInMs < ttlInMs) {
                throw new IllegalArgumentException("TTL can't be bigger than ttl defined in the cache configuration");
            }
            return ttlInMs;
        }
        return Math.max(configuredTtlInMs, 0);
    }

    /**
     * Redis has no idle expiry, so it is emulated when the cache has a time to idle and no time to live:
     * the entry expires after the idle time, and each read pushes its expiry back by the idle time.
     * When the cache also has a time to live, that time to live alone applies, so a frequently read entry is never
     * dropped before it. An entry written with its own time to live in an idle-only cache expires at the earliest of
     * both, but a read may push it past its own time to live.
     */
    private boolean refreshesOnRead() {
        return configuration.getTimeToIdleInMs() > 0 && configuration.getTimeToLiveInMs() <= 0;
    }

    private long expiryOnWrite(long ttlInMs) {
        if (!refreshesOnRead()) {
            return ttlInMs;
        }
        long idleInMs = configuration.getTimeToIdleInMs();
        return ttlInMs > 0 ? Math.min(ttlInMs, idleInMs) : idleInMs;
    }

    /**
     * Run a script by its SHA-1, so that its source is not sent on every call. The SHA-1 is the one Redis returns when
     * the script is first loaded, so the gateway never hashes anything itself. A node that has not run the script yet
     * (after a restart, or another master of a Redis Cluster) answers {@code NOSCRIPT}: the source is then sent once
     * with {@code EVAL}, which caches it on that node. {@code NOSCRIPT} means the script did not run, so running it
     * again cannot apply it twice.
     */
    private Future<Response> runScript(LuaScript script, String key, String... args) {
        List<String> keyAndArgs = new ArrayList<>(args.length + 2);
        keyAndArgs.add("1");
        keyAndArgs.add(key);
        keyAndArgs.addAll(List.of(args));
        String sha1 = script.sha1;
        Future<String> loaded = sha1 != null
            ? Future.succeededFuture(sha1)
            : this.redisAPI.script(List.of("LOAD", script.source)).map(response -> script.sha1 = response.toString());
        return loaded
            .compose(sha -> this.redisAPI.evalsha(prepend(sha, keyAndArgs)))
            .recover(error -> isNoScript(error) ? this.redisAPI.eval(prepend(script.source, keyAndArgs)) : Future.failedFuture(error));
    }

    private static List<String> prepend(String first, List<String> rest) {
        List<String> all = new ArrayList<>(rest.size() + 1);
        all.add(first);
        all.addAll(rest);
        return all;
    }

    private static boolean isNoScript(Throwable error) {
        String message = error.getMessage();
        return message != null && message.stripLeading().regionMatches(true, 0, "NOSCRIPT", 0, "NOSCRIPT".length());
    }

    /** A Lua script, and the SHA-1 Redis returned when it was first loaded. */
    private static final class LuaScript {

        private final String source;
        private volatile String sha1;

        private LuaScript(String source) {
            this.source = source;
        }
    }

    private void notifyListeners(Consumer<CacheListener<String, V>> event) {
        if (cacheListeners.isEmpty()) {
            return;
        }
        if (pendingListenerEvents.incrementAndGet() > maxPendingListenerEvents) {
            pendingListenerEvents.decrementAndGet();
            if (!listenerBacklogReported.getAndSet(true)) {
                log.warn("Listeners of cache [{}] are too slow: dropping events beyond {} waiting", name, maxPendingListenerEvents);
            }
            return;
        }
        listenerEvents.add(event);
        if (drainingListenerEvents.compareAndSet(false, true)) {
            LISTENER_THREADS.execute(this::drainListenerEvents);
        }
    }

    private void drainListenerEvents() {
        try {
            Consumer<CacheListener<String, V>> event;
            while ((event = listenerEvents.poll()) != null) {
                pendingListenerEvents.decrementAndGet();
                deliver(event);
            }
            listenerBacklogReported.set(false);
        } finally {
            // Cleared even when an error escapes, so that the next write still schedules a drain. An event queued after the last
            // poll but before the flag was cleared, or left by such an error, is drained now rather than at the next write.
            drainingListenerEvents.set(false);
            if (!listenerEvents.isEmpty() && drainingListenerEvents.compareAndSet(false, true)) {
                LISTENER_THREADS.execute(this::drainListenerEvents);
            }
        }
    }

    private void deliver(Consumer<CacheListener<String, V>> event) {
        cacheListeners
            .values()
            .forEach(listener -> {
                try {
                    event.accept(listener);
                } catch (OutOfMemoryError e) {
                    throw e;
                } catch (Throwable e) {
                    // An error from one listener, such as a class missing after its plugin was reloaded, must not stop the others
                    log.warn("A listener of cache [{}] failed", name, e);
                }
            });
    }

    private static String asString(Response response) {
        return response.toString(StandardCharsets.UTF_8);
    }
}
