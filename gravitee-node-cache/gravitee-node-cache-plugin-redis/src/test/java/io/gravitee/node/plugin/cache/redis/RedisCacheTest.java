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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.gravitee.node.api.cache.Cache;
import io.gravitee.node.api.cache.CacheConfiguration;
import io.gravitee.node.api.cache.CacheException;
import io.gravitee.node.api.cache.CacheListener;
import io.gravitee.node.api.cache.ValueMapper;
import io.gravitee.node.vertx.client.redis.VertxRedisClientFactory;
import io.gravitee.plugin.configurations.redis.RedisClientOptions;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.observers.TestObserver;
import io.vertx.core.Vertx;
import io.vertx.redis.client.RedisAPI;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import lombok.CustomLog;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import redis.embedded.RedisServer;

/**
 * @author Eric LELEU (eric.leleu at graviteesource.com)
 * @author GraviteeSource Team
 */
@CustomLog
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
public class RedisCacheTest {

    private static RedisServer redisServer;
    private static Cache<String, String> redisCache;
    private static RedisAPI redisAPI;
    private static RedisCacheManager cacheManager;
    private static final ValueMapper<String, String> IDENTITY = new ValueMapper<>() {
        @Override
        public String toCachedValue(String value) {
            return value;
        }

        @Override
        public String toValue(String cachedValue) {
            return cachedValue;
        }
    };

    @BeforeAll
    public static void redisInitialization() throws IOException {
        // A free port, so the tests never reach a Redis already running on this machine
        final int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        redisServer = new RedisServer(port);
        redisServer.start();

        final var options = RedisClientOptions.builder().host("localhost").port(port).build();
        final var vertx = Vertx.vertx();
        final var redisClientFactory = new VertxRedisClientFactory(vertx);
        redisAPI = RedisAPI.api(redisClientFactory.createClient(options));
        cacheManager = new RedisCacheManager(options, redisClientFactory);
        redisCache = cacheManager.getOrCreateCache(
            "test",
            CacheConfiguration.builder().build(),
            new ValueMapper<String, String>() {
                @Override
                public String toCachedValue(String value) {
                    return value;
                }

                @Override
                public String toValue(String cachedValue) {
                    return cachedValue;
                }
            }
        );
    }

    @Test
    void should_store_a_key() throws Exception {
        final var key = UUID.randomUUID().toString();
        TestObserver<String> test = redisCache.rxPut(key, "myvalue1").test();
        test.await();
        test.assertNoValues(); // when key is missing the put return nothing

        test = redisCache.rxGet(key).test();
        test.await();
        test.assertValue("myvalue1");

        test = redisCache.rxPut(key, "myvalue2").test();
        test.await();
        test.assertValue("myvalue1"); // when key is present the put return previous value
    }

    @Test
    void should_store_a_key_with_ttl() throws Exception {
        final var key = UUID.randomUUID().toString();
        TestObserver<String> test = redisCache.rxPut(key, "myvalue1", 3, TimeUnit.SECONDS).test();
        test.await();
        test.assertNoValues(); // when key is missing the put return nothing

        test = redisCache.rxGet(key).test();
        test.await();
        test.assertValue("myvalue1");

        Awaitility.await()
            .atLeast(2, TimeUnit.SECONDS)
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                var get = redisCache.rxGet(key).test();
                get.await();
                get.assertNoValues();
            });
    }

    @Test
    void should_store_all_map_entries() throws Exception {
        final var entries = Map.of("key1", UUID.randomUUID().toString(), "key2", UUID.randomUUID().toString());

        var testGet = redisCache.rxGet("key1").test();
        testGet.await();
        testGet.assertNoValues();

        var testPutAll = redisCache.rxPutAll(entries).test();
        testPutAll.await();
        testPutAll.assertNoErrors();

        testGet = redisCache.rxGet("key1").test();
        testGet.await();
        testGet.assertValue(entries.get("key1"));
    }

    @Test
    void should_evict_a_key() throws Exception {
        final var key = UUID.randomUUID().toString();
        TestObserver<String> test = redisCache.rxPut(key, "myvalue1").test();
        test.await();
        test.assertNoValues(); // when key is missing the put return nothing

        test = redisCache.rxGet(key).test();
        test.await();
        test.assertValue("myvalue1");

        test = redisCache.rxEvict(key).test();
        test.await();
        test.assertValue("myvalue1"); // evict provide removed value

        test = redisCache.rxGet(key).test();
        test.await();
        test.assertNoValues();
    }

    @Test
    void should_be_able_to_clear_cache() throws Exception {
        // clear cache to remove all data from previous tests
        var testClear = redisCache.rxClear().test();
        testClear.await();
        testClear.assertNoValues();
        testClear.assertNoErrors();

        // cache should be empty
        var testEmpty = redisCache.rxIsEmpty().test();
        testEmpty.await();
        testEmpty.assertValue(true);

        // insert entry
        final var key = UUID.randomUUID().toString();
        TestObserver<String> test = redisCache.rxPut(key, "myvalue1").test();
        test.await();
        test.assertNoValues(); // when key is missing the put return nothing

        // Now test empty and clear operations
        testEmpty = redisCache.rxIsEmpty().test();
        testEmpty.await();
        testEmpty.assertValue(false);

        testClear = redisCache.rxClear().test();
        testClear.await();
        testClear.assertNoValues();
        testClear.assertNoErrors();

        testEmpty = redisCache.rxIsEmpty().test();
        testEmpty.await();
        testEmpty.assertValue(true);
    }

    @Nested
    class UnreadableValues {

        @Test
        void should_report_redis_error_when_value_cannot_be_read() throws Exception {
            final var key = UUID.randomUUID().toString();
            // A list under the entry key makes GET fail with WRONGTYPE
            final var entryKey = "test" + RedisCache.SEPARATOR + key;
            redisAPI.lpush(List.of(entryKey, "item")).toCompletionStage().toCompletableFuture().get();

            try {
                redisCache
                    .rxGet(key)
                    .test()
                    .awaitDone(5, TimeUnit.SECONDS)
                    .assertError(e -> e instanceof CacheException && "Value cannot be read from cache".equals(e.getMessage()))
                    .assertError(e -> e.getCause() != null && e.getCause().getMessage().startsWith("WRONGTYPE"));
            } finally {
                redisAPI.del(List.of(entryKey)).toCompletionStage().toCompletableFuture().get();
            }
        }

        @Test
        void should_count_a_replaced_value_it_cannot_read_as_absent() throws Exception {
            // A value written by another version, in a format this mapper cannot read
            Cache<String, String> cache = cacheManager.getOrCreateCache(
                "format-change",
                CacheConfiguration.builder().build(),
                new ValueMapper<String, String>() {
                    @Override
                    public String toCachedValue(String value) {
                        return "v2:" + value;
                    }

                    @Override
                    public String toValue(String cachedValue) {
                        if (!cachedValue.startsWith("v2:")) {
                            throw new IllegalStateException("unknown format");
                        }
                        return cachedValue.substring(3);
                    }
                }
            );
            final var key = UUID.randomUUID().toString();
            final var entryKey = "format-change" + RedisCache.SEPARATOR + key;
            List<String> events = new CopyOnWriteArrayList<>();
            cache.addCacheListener(
                new CacheListener<>() {
                    @Override
                    public void onEntryAdded(String k, String v) {
                        events.add("added:" + v);
                    }
                }
            );

            redisAPI.set(List.of(entryKey, "v1:old")).toCompletionStage().toCompletableFuture().get();
            cache.rxPut(key, "new").test().awaitDone(5, TimeUnit.SECONDS).assertNoErrors().assertNoValues();
            assertThat(cache.get(key)).isEqualTo("new");
            // Listeners are notified asynchronously
            Awaitility.await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(events).containsExactly("added:new"));

            redisAPI.set(List.of(entryKey, "v1:old")).toCompletionStage().toCompletableFuture().get();
            cache.rxEvict(key).test().awaitDone(5, TimeUnit.SECONDS).assertNoErrors().assertNoValues();
            assertThat(cache.containsKey(key)).isFalse();
        }

        @Test
        void should_compute_a_value_it_cannot_read_as_absent() throws Exception {
            Cache<String, String> cache = cacheManager.getOrCreateCache(
                "format-change-compute",
                CacheConfiguration.builder().build(),
                new ValueMapper<String, String>() {
                    @Override
                    public String toCachedValue(String value) {
                        return "v2:" + value;
                    }

                    @Override
                    public String toValue(String cachedValue) {
                        if (!cachedValue.startsWith("v2:")) {
                            throw new IllegalStateException("unknown format");
                        }
                        return cachedValue.substring(3);
                    }
                }
            );
            final var entryKey = "format-change-compute" + RedisCache.SEPARATOR;

            redisAPI.set(List.of(entryKey + "compute", "v1:old")).toCompletionStage().toCompletableFuture().get();
            redisAPI.set(List.of(entryKey + "absent", "v1:old")).toCompletionStage().toCompletableFuture().get();
            redisAPI.set(List.of(entryKey + "present", "v1:old")).toCompletionStage().toCompletableFuture().get();

            assertThat(cache.compute("compute", (k, v) -> v == null ? "new" : v + "+1")).isEqualTo("new");
            assertThat(cache.computeIfAbsent("absent", k -> "new")).isEqualTo("new");
            assertThat(cache.computeIfPresent("present", (k, v) -> v + "+1")).isNull();
            assertThat(cache.get("compute")).isEqualTo("new");
            assertThat(cache.get("absent")).isEqualTo("new");
        }
    }

    @Nested
    class Scripts {

        private final RedisCache<String> cas = new RedisCache<>("cas", CacheConfiguration.builder().build(), redisAPI, IDENTITY);

        private boolean compareAndSet(String key, Optional<String> expected, Optional<String> written, long expiryInMs) {
            return cas.compareAndSet(key, expected, written, expiryInMs).blockingGet();
        }

        private String stored(String key) throws Exception {
            var response = redisAPI.get("cas." + key).toCompletionStage().toCompletableFuture().get();
            return response == null ? null : response.toString();
        }

        @Test
        void should_not_write_when_the_entry_read_was_deleted_since() throws Exception {
            assertThat(compareAndSet("deleted", Optional.of("a"), Optional.of("b"), 0)).isFalse();

            assertThat(stored("deleted")).isNull();
        }

        @Test
        void should_not_write_when_the_entry_read_has_expired_since() throws Exception {
            redisAPI.set(List.of("cas.expired", "a", "PX", "50")).toCompletionStage().toCompletableFuture().get();
            Awaitility.await()
                .atMost(2, TimeUnit.SECONDS)
                .until(() -> stored("expired") == null);

            assertThat(compareAndSet("expired", Optional.of("a"), Optional.of("b"), 0)).isFalse();

            assertThat(stored("expired")).isNull();
        }

        @Test
        void should_not_write_when_the_entry_read_was_overwritten_since() throws Exception {
            cas.put("overwritten", "other");

            assertThat(compareAndSet("overwritten", Optional.of("a"), Optional.of("b"), 0)).isFalse();
            assertThat(compareAndSet("overwritten", Optional.of("a"), Optional.empty(), 0)).isFalse();

            assertThat(stored("overwritten")).isEqualTo("other");
        }

        @Test
        void should_not_write_when_an_entry_read_as_absent_was_created_since() throws Exception {
            cas.put("created", "other");

            assertThat(compareAndSet("created", Optional.empty(), Optional.of("b"), 0)).isFalse();

            assertThat(stored("created")).isEqualTo("other");
        }

        @Test
        void should_write_with_its_expiry_when_the_entry_is_still_absent() throws Exception {
            assertThat(compareAndSet("absent", Optional.empty(), Optional.of("b"), 5_000)).isTrue();

            assertThat(stored("absent")).isEqualTo("b");
            assertThat(pttl("cas.absent")).isBetween(3_000L, 5_000L);
        }

        @Test
        void should_write_or_delete_when_the_entry_still_holds_the_value_read() throws Exception {
            cas.put("unchanged", "a");
            cas.put("removed", "a");

            assertThat(compareAndSet("unchanged", Optional.of("a"), Optional.of("b"), 0)).isTrue();
            assertThat(compareAndSet("removed", Optional.of("a"), Optional.empty(), 0)).isTrue();

            assertThat(stored("unchanged")).isEqualTo("b");
            assertThat(pttl("cas.unchanged")).isEqualTo(-1);
            assertThat(stored("removed")).isNull();
        }

        @Test
        void should_send_a_script_source_once_then_run_it_by_its_sha1() throws Exception {
            // An empty script cache, as on a node that never ran the script: the first call gets NOSCRIPT and sends the source
            redisAPI.script(List.of("FLUSH")).toCompletionStage().toCompletableFuture().get();
            redisAPI.config(List.of("RESETSTAT")).toCompletionStage().toCompletableFuture().get();

            for (int i = 0; i < 3; i++) {
                redisCache.put(UUID.randomUUID().toString(), "value-" + i);
            }

            String stats = redisAPI.info(List.of("commandstats")).toCompletionStage().toCompletableFuture().get().toString();
            // The source reaches Redis once: by SCRIPT LOAD if this cache never ran the script, else by EVAL after NOSCRIPT
            assertThat(callsOf(stats, "script") + callsOf(stats, "eval")).as("source sent once").isEqualTo(1);
            assertThat(callsOf(stats, "evalsha")).as("every put by its sha1").isEqualTo(3);
        }
    }

    @Nested
    class Layout {

        @Test
        void should_store_an_entry_under_the_cache_name() throws Exception {
            redisCache.put("layout", "value");

            assertThat(
                redisAPI.get("test" + RedisCache.SEPARATOR + "layout").toCompletionStage().toCompletableFuture().get().toString()
            ).isEqualTo("value");
        }

        @Test
        void should_not_support_size_values_and_entry_set() {
            assertThatThrownBy(redisCache::size).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(redisCache::values).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(redisCache::entrySet).isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Nested
    class Expiry {

        @Test
        void should_write_the_ttl_of_the_cache_to_redis() throws Exception {
            Cache<String, String> cache = cacheManager.getOrCreateCache(
                "cache-ttl",
                CacheConfiguration.builder().timeToLiveInMs(5_000).build(),
                IDENTITY
            );
            cache.put("key", "value");
            cache.put("own-ttl", "value", 2, TimeUnit.SECONDS);

            assertThat(pttl("cache-ttl.key")).isBetween(3_000L, 5_000L);
            assertThat(pttl("cache-ttl.own-ttl")).isBetween(1L, 2_000L);
        }

        @Test
        void should_write_the_idle_time_of_an_idle_only_cache_to_redis() throws Exception {
            Cache<String, String> cache = cacheManager.getOrCreateCache(
                "cache-idle",
                CacheConfiguration.builder().timeToIdleInMs(5_000).build(),
                IDENTITY
            );
            cache.put("key", "value");

            assertThat(pttl("cache-idle.key")).isBetween(3_000L, 5_000L);
        }

        @Test
        void should_write_the_ttl_of_a_computed_entry_to_redis() throws Exception {
            Cache<String, String> cache = cacheManager.getOrCreateCache(
                "compute-ttl",
                CacheConfiguration.builder().timeToLiveInMs(10_000).build(),
                IDENTITY
            );
            cache.compute("own-ttl", (k, v) -> "value", 3, TimeUnit.SECONDS);
            cache.compute("cache-ttl", (k, v) -> "value");

            assertThat(pttl("compute-ttl.own-ttl")).isBetween(1L, 3_000L);
            assertThat(pttl("compute-ttl.cache-ttl")).isBetween(8_000L, 10_000L);
        }

        @Test
        void should_write_the_idle_time_of_an_idle_only_cache_to_a_computed_entry() throws Exception {
            Cache<String, String> cache = cacheManager.getOrCreateCache(
                "compute-idle",
                CacheConfiguration.builder().timeToIdleInMs(5_000).build(),
                IDENTITY
            );
            cache.compute("compute", (k, v) -> "value");
            cache.put("present", "value");
            cache.rxComputeIfPresent("present", (k, v) -> "updated").blockingGet();

            assertThat(pttl("compute-idle.compute")).isBetween(3_000L, 5_000L);
            assertThat(pttl("compute-idle.present")).isBetween(3_000L, 5_000L);
        }

        @Test
        void should_push_the_idle_expiry_back_when_compute_if_absent_finds_the_entry() throws Exception {
            Cache<String, String> cache = cacheManager.getOrCreateCache(
                "compute-idle-read",
                CacheConfiguration.builder().timeToIdleInMs(5_000).build(),
                IDENTITY
            );
            cache.put("present", "value");
            redisAPI.pexpire(List.of("compute-idle-read.present", "1000")).toCompletionStage().toCompletableFuture().get();

            assertThat(cache.computeIfAbsent("present", k -> "other")).isEqualTo("value");

            assertThat(pttl("compute-idle-read.present")).isBetween(3_000L, 5_000L);
        }

        @Test
        void should_push_an_entry_own_ttl_back_to_the_idle_time_when_read_in_an_idle_only_cache() throws Exception {
            Cache<String, String> cache = cacheManager.getOrCreateCache(
                "own-ttl-idle-read",
                CacheConfiguration.builder().timeToIdleInMs(5_000).build(),
                IDENTITY
            );
            cache.compute("key", (k, v) -> "value", 1, TimeUnit.SECONDS);
            assertThat(pttl("own-ttl-idle-read.key")).isBetween(1L, 1_000L);

            cache.get("key");

            assertThat(pttl("own-ttl-idle-read.key")).isBetween(3_000L, 5_000L);
        }

        @Test
        void should_write_no_expiry_to_redis_for_a_cache_built_without_configuration() throws Exception {
            RedisCache<String> cache = new RedisCache<>("legacy", redisAPI, IDENTITY);
            cache.put("key", "value");

            assertThat(pttl("legacy.key")).isEqualTo(-1);
        }
    }

    @Nested
    class Listeners {

        @Test
        void should_not_wait_for_a_slow_listener() {
            Cache<String, String> cache = cacheManager.getOrCreateCache("slow-listener", IDENTITY);
            CountDownLatch released = new CountDownLatch(1);
            List<String> added = new CopyOnWriteArrayList<>();
            cache.addCacheListener(
                new CacheListener<>() {
                    @Override
                    public void onEntryAdded(String key, String value) {
                        try {
                            released.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        added.add(key);
                    }
                }
            );

            Cache<String, String> otherCache = cacheManager.getOrCreateCache("other-listener", IDENTITY);
            List<String> otherAdded = new CopyOnWriteArrayList<>();
            otherCache.addCacheListener(
                new CacheListener<>() {
                    @Override
                    public void onEntryAdded(String key, String value) {
                        otherAdded.add(key);
                    }
                }
            );

            cache.rxPut("key", "value").test().awaitDone(2, TimeUnit.SECONDS).assertComplete();
            otherCache.rxPut("other", "value").test().awaitDone(2, TimeUnit.SECONDS).assertComplete();
            assertThat(added).isEmpty();
            // The slow listener of one cache does not hold back the events of another
            Awaitility.await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(otherAdded).containsExactly("other"));

            released.countDown();
            Awaitility.await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(added).containsExactly("key"));
        }

        @Test
        void should_notify_the_writes_of_one_caller_in_order() {
            Cache<String, String> cache = cacheManager.getOrCreateCache("ordered-listener", IDENTITY);
            List<String> updated = new CopyOnWriteArrayList<>();
            cache.addCacheListener(
                new CacheListener<>() {
                    @Override
                    public void onEntryAdded(String key, String value) {
                        updated.add(value);
                    }

                    @Override
                    public void onEntryUpdated(String key, String oldValue, String value) {
                        updated.add(value);
                    }
                }
            );

            for (int i = 0; i < 200; i++) {
                cache.put("key", String.valueOf(i));
            }

            Awaitility.await()
                .atMost(5, TimeUnit.SECONDS)
                .until(() -> updated.size() == 200);
            assertThat(updated).containsExactlyElementsOf(IntStream.range(0, 200).mapToObj(String::valueOf).toList());
        }

        @Test
        void should_drop_listener_events_beyond_the_backlog_limit() {
            int maxPending = 50;
            Cache<String, String> cache = new RedisCache<>(
                "backlog-listener",
                CacheConfiguration.builder().build(),
                redisAPI,
                IDENTITY,
                maxPending
            );
            CountDownLatch released = new CountDownLatch(1);
            AtomicInteger delivered = new AtomicInteger();
            cache.addCacheListener(
                new CacheListener<>() {
                    @Override
                    public void onEntryAdded(String key, String value) {
                        try {
                            released.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        delivered.incrementAndGet();
                    }
                }
            );
            int writes = maxPending + 100;

            Flowable.range(0, writes)
                .flatMapCompletable(i -> cache.rxPut("key-" + i, "value").ignoreElement(), false, 64)
                .blockingAwait(60, TimeUnit.SECONDS);
            released.countDown();

            Awaitility.await()
                .atMost(30, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(delivered).hasValueBetween(maxPending, maxPending + 1));

            // Once the backlog has drained, events are delivered again
            int beforeRecovery = delivered.get();
            cache.rxPut("after-backlog", "value").test().awaitDone(5, TimeUnit.SECONDS).assertComplete();
            Awaitility.await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(delivered).hasValue(beforeRecovery + 1));
        }

        @Test
        void should_keep_notifying_and_not_fail_the_write_when_a_listener_fails() {
            Cache<String, String> cache = cacheManager.getOrCreateCache("failing-listener", IDENTITY);
            List<String> added = new CopyOnWriteArrayList<>();
            cache.addCacheListener(
                new CacheListener<>() {
                    @Override
                    public void onEntryAdded(String key, String value) {
                        throw new IllegalStateException("listener failure");
                    }
                }
            );
            cache.addCacheListener(
                new CacheListener<>() {
                    @Override
                    public void onEntryAdded(String key, String value) {
                        added.add(key);
                    }
                }
            );

            cache.put("first", "value");
            cache.rxPut("second", "value").test().awaitDone(5, TimeUnit.SECONDS).assertNoErrors();

            Awaitility.await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(added).containsExactly("first", "second"));
        }

        @Test
        void should_keep_notifying_when_a_listener_throws_an_error() {
            Cache<String, String> cache = cacheManager.getOrCreateCache("erroring-listener", IDENTITY);
            List<String> afterError = new CopyOnWriteArrayList<>();
            List<String> added = new CopyOnWriteArrayList<>();
            cache.addCacheListener(
                new CacheListener<>() {
                    private boolean failed;

                    @Override
                    public void onEntryAdded(String key, String value) {
                        if (!failed) {
                            failed = true;
                            // As thrown by a listener whose plugin was reloaded
                            throw new NoClassDefFoundError("listener class unloaded");
                        }
                        afterError.add(key);
                    }
                }
            );
            cache.addCacheListener(
                new CacheListener<>() {
                    @Override
                    public void onEntryAdded(String key, String value) {
                        added.add(key);
                    }
                }
            );

            cache.put("first", "value");
            cache.put("second", "value");

            Awaitility.await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> {
                    assertThat(added).containsExactly("first", "second");
                    assertThat(afterError).containsExactly("second");
                });
        }
    }

    @Nested
    class TypedCache {

        public record Approval(String id, String status, Instant expiresAt, List<String> tags) {}

        @Test
        void should_create_a_cache_storing_values_of_the_given_type_as_json() throws Exception {
            Cache<String, Approval> cache = cacheManager.getOrCreateCache(
                "approvals",
                CacheConfiguration.builder().build(),
                Approval.class
            );
            Approval approval = new Approval("ap_1", "PENDING", Instant.parse("2026-10-20T21:23:24.057819Z"), List.of("a"));

            cache.put("ap_1", approval);

            assertThat(cache.get("ap_1")).isEqualTo(approval);
            String stored = redisAPI.get("approvals.ap_1").toCompletionStage().toCompletableFuture().get().toString();
            assertThat(stored).isEqualTo(
                "{\"id\":\"ap_1\",\"status\":\"PENDING\",\"expiresAt\":\"2026-10-20T21:23:24.057819Z\",\"tags\":[\"a\"]}"
            );
        }

        @Test
        void should_compute_on_a_typed_cache() {
            Cache<String, Approval> cache = cacheManager.getOrCreateCache(
                "typed-compute",
                CacheConfiguration.builder().build(),
                Approval.class
            );
            Approval pending = new Approval("ap_2", "PENDING", Instant.EPOCH, List.of());
            cache.put("ap_2", pending);

            Approval approved = cache.computeIfPresent("ap_2", (k, current) ->
                current.equals(pending) ? new Approval(current.id(), "APPROVED", current.expiresAt(), current.tags()) : current
            );

            assertThat(approved.status()).isEqualTo("APPROVED");
            assertThat(cache.get("ap_2")).isEqualTo(approved);
        }

        @Test
        void should_read_values_written_with_fields_the_type_does_not_know() throws Exception {
            Cache<String, Approval> cache = cacheManager.getOrCreateCache(
                "typed-unknown-fields",
                CacheConfiguration.builder().build(),
                Approval.class
            );
            redisAPI
                .set(List.of("typed-unknown-fields.ap_3", "{\"id\":\"ap_3\",\"status\":\"PENDING\",\"addedByANewerNode\":1}"))
                .toCompletionStage()
                .toCompletableFuture()
                .get();

            assertThat(cache.get("ap_3")).isEqualTo(new Approval("ap_3", "PENDING", null, null));
        }

        @Test
        void should_treat_a_value_that_is_not_json_of_the_type_as_absent() throws Exception {
            Cache<String, Approval> cache = cacheManager.getOrCreateCache(
                "typed-corrupted",
                CacheConfiguration.builder().build(),
                Approval.class
            );
            redisAPI.set(List.of("typed-corrupted.ap_4", "not json")).toCompletionStage().toCompletableFuture().get();
            Approval fresh = new Approval("ap_4", "PENDING", null, null);

            cache.rxGet("ap_4").test().awaitDone(5, TimeUnit.SECONDS).assertNoErrors().assertNoValues();
            assertThat(cache.computeIfAbsent("ap_4", k -> fresh)).isEqualTo(fresh);
            assertThat(cache.get("ap_4")).isEqualTo(fresh);
        }

        @Test
        void should_honour_the_configuration_of_a_typed_cache() throws Exception {
            Cache<String, Approval> cache = cacheManager.getOrCreateCache(
                "typed-ttl",
                CacheConfiguration.builder().timeToLiveInMs(5_000).build(),
                Approval.class
            );
            cache.put("ap_5", new Approval("ap_5", "PENDING", null, null));

            assertThat(pttl("typed-ttl.ap_5")).isBetween(3_000L, 5_000L);
        }

        @Test
        void should_return_the_existing_cache_of_that_name_whatever_the_overload() {
            Cache<String, String> untyped = cacheManager.getOrCreateCache("shared-name", IDENTITY);
            Cache<String, String> typed = cacheManager.getOrCreateCache("shared-name", CacheConfiguration.builder().build(), String.class);

            assertThat(typed).isSameAs(untyped);
        }
    }

    private static int callsOf(String commandStats, String command) {
        var matcher = Pattern.compile("cmdstat_" + command + ":calls=(\\d+)").matcher(commandStats);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    /** The entry's remaining time to live in Redis, in milliseconds: -1 when it has none, -2 when it does not exist. */
    private static long pttl(String redisKey) throws Exception {
        return redisAPI.pttl(redisKey).toCompletionStage().toCompletableFuture().get().toLong();
    }

    @AfterAll
    public static void shutdownRedisServer() {
        if (redisServer != null) {
            try {
                redisServer.stop();
            } catch (IOException e) {
                log.warn("Unable to stop Redis Server: {}", e.getMessage());
            }
        }
    }
}
