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
package io.gravitee.node.plugin.cache.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.gravitee.node.api.cache.Cache;
import io.gravitee.node.api.cache.CacheConfiguration;
import io.gravitee.node.api.cache.CacheListener;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Behaviour every {@link Cache} implementation must share, whatever its backend.
 * Each implementation runs it against a real server by extending this class.
 *
 * @author GraviteeSource Team
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
public abstract class AbstractCacheContractTest {

    protected static final String KEY = "key";

    /**
     * Create a new, empty cache. Each call must return a cache isolated from the ones created before.
     */
    protected abstract Cache<String, String> createCache(String name, CacheConfiguration configuration);

    protected Cache<String, String> newCache() {
        return newCache(CacheConfiguration.builder().build());
    }

    protected Cache<String, String> newCache(CacheConfiguration configuration) {
        return createCache("contract-" + UUID.randomUUID(), configuration);
    }

    /**
     * Whether the cache supports {@code size}, {@code values} and {@code entrySet}. When it does not, their tests are skipped
     * and the implementation's own tests assert the refusal.
     */
    protected boolean supportsSizeAndValues() {
        return true;
    }

    /**
     * Whether a read in a cache with only a time to idle keeps an entry's own, shorter time to live. When it does not, the
     * test is skipped and the implementation's own tests assert what a read does.
     */
    protected boolean keepsOwnTtlWhenReadInIdleCache() {
        return true;
    }

    @Nested
    class Get {

        @Test
        void should_return_nothing_when_key_is_absent() {
            Cache<String, String> cache = newCache();

            assertThat(cache.get(KEY)).isNull();
            cache.rxGet(KEY).test().awaitDone(5, TimeUnit.SECONDS).assertComplete().assertNoValues();
        }

        @Test
        void should_return_the_stored_value() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a");

            assertThat(cache.get(KEY)).isEqualTo("a");
            cache.rxGet(KEY).test().awaitDone(5, TimeUnit.SECONDS).assertValue("a");
        }

        @Test
        void should_not_share_entries_between_caches() {
            Cache<String, String> cache = newCache();
            Cache<String, String> other = newCache();
            other.put(KEY, "a");

            assertThat(cache.get(KEY)).isNull();
            assertThat(cache.isEmpty()).isTrue();
        }
    }

    @Nested
    class Put {

        @Test
        void should_return_nothing_when_key_is_absent() {
            Cache<String, String> cache = newCache();

            assertThat(cache.put(KEY, "a")).isNull();
            assertThat(cache.get(KEY)).isEqualTo("a");
        }

        @Test
        void should_replace_existing_value_and_return_previous_one() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a");

            assertThat(cache.put(KEY, "b")).isEqualTo("a");
            assertThat(cache.get(KEY)).isEqualTo("b");
        }

        @Test
        void should_replace_existing_value_and_return_previous_one_reactively() {
            Cache<String, String> cache = newCache();
            cache.rxPut(KEY, "a").test().awaitDone(5, TimeUnit.SECONDS).assertNoErrors().assertNoValues();

            cache.rxPut(KEY, "b").test().awaitDone(5, TimeUnit.SECONDS).assertValue("a");
            cache.rxGet(KEY).test().awaitDone(5, TimeUnit.SECONDS).assertValue("b");
        }

        @Test
        void should_replace_existing_value_and_return_previous_one_with_ttl() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a", 1, TimeUnit.MINUTES);

            assertThat(cache.put(KEY, "b", 1, TimeUnit.MINUTES)).isEqualTo("a");
            assertThat(cache.get(KEY)).isEqualTo("b");
        }

        @Test
        void should_store_all_entries() {
            Cache<String, String> cache = newCache();

            cache.putAll(Map.of("k1", "v1", "k2", "v2"));

            assertThat(cache.get("k1")).isEqualTo("v1");
            assertThat(cache.get("k2")).isEqualTo("v2");
        }

        @Test
        void should_store_all_entries_reactively() {
            Cache<String, String> cache = newCache();

            cache.rxPutAll(Map.of("k1", "v1", "k2", "v2")).test().awaitDone(5, TimeUnit.SECONDS).assertComplete();

            assertThat(cache.get("k1")).isEqualTo("v1");
            assertThat(cache.get("k2")).isEqualTo("v2");
        }

        @Test
        void should_replace_existing_values_when_putting_all() {
            Cache<String, String> cache = newCache();
            cache.put("k1", "a");

            cache.putAll(Map.of("k1", "b", "k2", "v2"));

            assertThat(cache.get("k1")).isEqualTo("b");
            assertThat(cache.get("k2")).isEqualTo("v2");
        }

        @Test
        void should_return_each_previous_value_once_under_concurrent_puts() {
            Cache<String, String> cache = newCache();
            int writers = 20;

            List<String> previousValues = Flowable.range(0, writers)
                .flatMapSingle(i ->
                    Single.fromCallable(() -> Optional.ofNullable(cache.put(KEY, "value-" + i))).subscribeOn(Schedulers.io())
                )
                .map(previous -> previous.orElse("none"))
                .toList()
                .blockingGet();

            // Each value written is either replaced by exactly one put or is the one left in the cache
            List<String> seen = new ArrayList<>(previousValues);
            seen.add(cache.get(KEY));
            List<String> expected = new ArrayList<>(List.of("none"));
            IntStream.range(0, writers).forEach(i -> expected.add("value-" + i));
            assertThat(seen).containsExactlyInAnyOrderElementsOf(expected);
        }
    }

    @Nested
    class ContainsKey {

        @Test
        void should_be_true_when_key_is_present() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a");

            assertThat(cache.containsKey(KEY)).isTrue();
            cache.rxContainsKey(KEY).test().awaitDone(5, TimeUnit.SECONDS).assertValue(true);
        }

        @Test
        void should_be_false_when_key_is_absent() {
            Cache<String, String> cache = newCache();

            assertThat(cache.containsKey(KEY)).isFalse();
        }

        @Test
        void should_be_false_once_key_is_evicted() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a");
            cache.evict(KEY);

            assertThat(cache.containsKey(KEY)).isFalse();
        }
    }

    @Nested
    class Evict {

        @Test
        void should_return_removed_value() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a");

            assertThat(cache.evict(KEY)).isEqualTo("a");
            assertThat(cache.get(KEY)).isNull();
        }

        @Test
        void should_return_nothing_when_key_is_absent() {
            Cache<String, String> cache = newCache();

            cache.rxEvict(KEY).test().awaitDone(5, TimeUnit.SECONDS).assertNoErrors().assertNoValues();
        }

        @Test
        void should_return_removed_value_reactively() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a");

            cache.rxEvict(KEY).test().awaitDone(5, TimeUnit.SECONDS).assertValue("a");
            assertThat(cache.get(KEY)).isNull();
        }

        @Test
        void should_remove_every_entry_on_clear_reactively() {
            Cache<String, String> cache = newCache();
            cache.put("k1", "v1");
            cache.put("k2", "v2");

            cache.rxClear().test().awaitDone(5, TimeUnit.SECONDS).assertComplete();

            assertThat(cache.isEmpty()).isTrue();
        }

        @Test
        void should_remove_every_entry_on_clear() {
            Cache<String, String> cache = newCache();
            cache.put("k1", "v1");
            cache.put("k2", "v2");

            cache.clear();

            assertThat(cache.isEmpty()).isTrue();
            assertThat(cache.get("k1")).isNull();
        }
    }

    @Nested
    class Keys {

        @Test
        void should_list_the_keys() {
            Cache<String, String> cache = newCache();
            cache.put("k1", "v1");
            cache.put("k2", "v2");

            assertThat(cache.keys()).containsExactlyInAnyOrder("k1", "k2");
            assertThat(cache.rxKeys().toList().blockingGet()).containsExactlyInAnyOrder("k1", "k2");
        }

        @Test
        void should_tell_whether_the_cache_is_empty() {
            Cache<String, String> cache = newCache();

            assertThat(cache.isEmpty()).isTrue();
            cache.rxIsEmpty().test().awaitDone(5, TimeUnit.SECONDS).assertValue(true);
            cache.put(KEY, "a");
            assertThat(cache.isEmpty()).isFalse();
            cache.rxIsEmpty().test().awaitDone(5, TimeUnit.SECONDS).assertValue(false);
        }
    }

    @Nested
    class SizeAndValues {

        @Test
        void should_count_the_entries() {
            assumeTrue(supportsSizeAndValues());
            Cache<String, String> cache = newCache();
            cache.put("k1", "v1");
            cache.put("k2", "v2");

            assertThat(cache.size()).isEqualTo(2);
        }

        @Test
        void should_list_the_values_and_entries() {
            assumeTrue(supportsSizeAndValues());
            Cache<String, String> cache = newCache();
            cache.put("k1", "v1");
            cache.put("k2", "v2");

            assertThat(cache.values()).containsExactlyInAnyOrder("v1", "v2");
            assertThat(cache.entrySet()).containsExactlyInAnyOrder(Map.entry("k1", "v1"), Map.entry("k2", "v2"));
        }
    }

    @Nested
    class Subscription {

        @Test
        void should_read_when_subscribed_not_when_built() {
            Cache<String, String> cache = newCache();
            Maybe<String> get = cache.rxGet(KEY);
            Single<Boolean> containsKey = cache.rxContainsKey(KEY);
            Single<List<String>> keys = cache.rxKeys().toList();
            Single<Boolean> isEmpty = cache.rxIsEmpty();

            cache.put(KEY, "a");

            get.test().awaitDone(5, TimeUnit.SECONDS).assertValue("a");
            containsKey.test().awaitDone(5, TimeUnit.SECONDS).assertValue(true);
            keys.test().awaitDone(5, TimeUnit.SECONDS).assertValue(List.of(KEY));
            isEmpty.test().awaitDone(5, TimeUnit.SECONDS).assertValue(false);
        }

        @Test
        void should_list_values_and_entries_when_subscribed_not_when_built() {
            assumeTrue(supportsSizeAndValues());
            Cache<String, String> cache = newCache();
            Single<List<String>> values = cache.rxValues().toList();
            Single<List<Map.Entry<String, String>>> entries = cache.rxEntrySet().toList();
            Single<Integer> size = cache.rxSize();

            cache.put(KEY, "a");

            values.test().awaitDone(5, TimeUnit.SECONDS).assertValue(List.of("a"));
            entries.test().awaitDone(5, TimeUnit.SECONDS).assertValue(List.of(Map.entry(KEY, "a")));
            size.test().awaitDone(5, TimeUnit.SECONDS).assertValue(1);
        }

        @Test
        void should_read_again_on_each_subscription() {
            Cache<String, String> cache = newCache();
            Maybe<String> get = cache.rxGet(KEY);

            cache.put(KEY, "a");
            get.test().awaitDone(5, TimeUnit.SECONDS).assertValue("a");
            cache.put(KEY, "b");
            get.test().awaitDone(5, TimeUnit.SECONDS).assertValue("b");
            cache.evict(KEY);
            get.test().awaitDone(5, TimeUnit.SECONDS).assertComplete().assertNoValues();
        }

        @Test
        void should_write_when_subscribed_not_when_built() throws InterruptedException {
            Cache<String, String> cache = newCache();
            Maybe<String> put = cache.rxPut("k1", "v1");
            Maybe<String> putWithTtl = cache.rxPut("k2", "v2", 10, TimeUnit.SECONDS);
            Completable putAll = cache.rxPutAll(Map.of("k3", "v3"));

            Thread.sleep(300);
            assertThat(cache.isEmpty()).isTrue();

            put.test().awaitDone(5, TimeUnit.SECONDS).assertComplete();
            putWithTtl.test().awaitDone(5, TimeUnit.SECONDS).assertComplete();
            putAll.test().awaitDone(5, TimeUnit.SECONDS).assertComplete();
            assertThat(cache.keys()).containsExactlyInAnyOrder("k1", "k2", "k3");
        }

        @Test
        void should_remove_when_subscribed_not_when_built() throws InterruptedException {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a");
            Maybe<String> evict = cache.rxEvict(KEY);
            Completable clear = cache.rxClear();

            Thread.sleep(300);
            assertThat(cache.get(KEY)).isEqualTo("a");

            evict.test().awaitDone(5, TimeUnit.SECONDS).assertValue("a");
            cache.put("k2", "v2");
            clear.test().awaitDone(5, TimeUnit.SECONDS).assertComplete();
            assertThat(cache.isEmpty()).isTrue();
        }
    }

    @Nested
    class TimeToLive {

        // Hazelcast keeps expiry times in whole seconds, so an entry with a time to live of 1s or less may already be gone
        // when read back right after the write: an entry read back right away gets more than 1s

        @Test
        void should_expire_entry_written_with_its_own_ttl() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a", 1500, TimeUnit.MILLISECONDS);

            assertThat(cache.get(KEY)).isEqualTo("a");
            await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(cache.get(KEY)).isNull());
        }

        @Test
        void should_never_expire_entry_written_with_a_ttl_of_zero() {
            Cache<String, String> cache = newCache();

            cache.put(KEY, "a", 0, TimeUnit.MILLISECONDS);

            assertThat(cache.get(KEY)).isEqualTo("a");
        }

        @Test
        void should_apply_configured_ttl_to_entry_written_with_a_ttl_of_zero() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(2000).build());

            // A ttl of 0 means "no ttl of its own", so the cache's one applies, as for put(key, value)
            cache.put(KEY, "a", 0, TimeUnit.MILLISECONDS);

            assertThat(cache.get(KEY)).isEqualTo("a");
            await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(cache.get(KEY)).isNull());
        }

        @Test
        void should_apply_configured_ttl_to_entry_written_without_one() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(2000).build());
            cache.put(KEY, "a");

            assertThat(cache.get(KEY)).isEqualTo("a");
            await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(cache.get(KEY)).isNull());
        }

        @Test
        void should_apply_configured_ttl_to_entry_written_reactively() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(1000).build());
            cache.rxPut(KEY, "a").test().awaitDone(5, TimeUnit.SECONDS).assertNoErrors();

            await()
                .atMost(4, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(cache.get(KEY)).isNull());
        }

        @Test
        void should_apply_configured_ttl_below_one_second() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(500).build());
            cache.put("sync", "a");
            cache.rxPut("reactive", "a").test().awaitDone(5, TimeUnit.SECONDS).assertNoErrors();

            // Not read back: below 1s, Hazelcast may expire the entries right after writing them
            await()
                .atMost(4, TimeUnit.SECONDS)
                .untilAsserted(() -> {
                    assertThat(cache.get("sync")).isNull();
                    assertThat(cache.get("reactive")).isNull();
                });
        }

        @Test
        void should_reject_a_ttl_bigger_than_the_configured_one() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(1000).build());

            assertThatThrownBy(() -> cache.put(KEY, "a", 1, TimeUnit.MINUTES)).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void should_reject_a_ttl_bigger_than_the_configured_one_without_writing() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(1000).build());

            cache.rxPut(KEY, "a", 1, TimeUnit.MINUTES).test().awaitDone(5, TimeUnit.SECONDS).assertError(IllegalArgumentException.class);
            assertThat(cache.containsKey(KEY)).isFalse();
        }

        @Test
        void should_accept_a_ttl_equal_to_the_configured_one() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(2000).build());

            cache.put(KEY, "a", 2000, TimeUnit.MILLISECONDS);

            assertThat(cache.get(KEY)).isEqualTo("a");
        }

        @Test
        void should_expire_entry_after_its_own_ttl_when_shorter_than_the_configured_one() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(60_000).build());
            cache.put(KEY, "a", 500, TimeUnit.MILLISECONDS);
            cache.rxPut("reactive", "a", 500, TimeUnit.MILLISECONDS).test().awaitDone(5, TimeUnit.SECONDS).assertComplete();

            await()
                .atMost(4, TimeUnit.SECONDS)
                .untilAsserted(() -> {
                    assertThat(cache.get(KEY)).isNull();
                    assertThat(cache.get("reactive")).isNull();
                });
        }

        @Test
        void should_apply_configured_ttl_to_entries_put_all() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(1000).build());
            cache.putAll(Map.of("k1", "v1", "k2", "v2"));

            await()
                .atMost(4, TimeUnit.SECONDS)
                .untilAsserted(() -> {
                    assertThat(cache.get("k1")).isNull();
                    assertThat(cache.get("k2")).isNull();
                });
        }

        @Test
        void should_not_expire_entry_written_without_ttl_in_a_cache_without_ttl() throws InterruptedException {
            Cache<String, String> cache = newCache();
            cache.put("plain", "a");
            cache.put("zero", "a", 0, TimeUnit.MILLISECONDS);

            Thread.sleep(1500);

            assertThat(cache.get("plain")).isEqualTo("a");
            assertThat(cache.get("zero")).isEqualTo("a");
        }
    }

    @Nested
    class TimeToIdle {

        // Hazelcast tracks idle time with a one-second resolution and cannot hold a 1s idle time reliably, so use 2s

        @Test
        void should_expire_entry_not_read_within_the_idle_time() throws InterruptedException {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToIdleInMs(2000).build());
            cache.put(KEY, "a");

            // Polling with get would itself keep the entry alive, so wait without reading
            Thread.sleep(4000);

            assertThat(cache.get(KEY)).isNull();
        }

        @Test
        void should_keep_entry_read_within_the_idle_time() throws InterruptedException {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToIdleInMs(2000).build());
            cache.put(KEY, "a");

            // Read for well over the idle time: every read must push the expiry back
            long until = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < until) {
                assertThat(cache.get(KEY)).isEqualTo("a");
                Thread.sleep(200);
            }
        }
    }

    @Nested
    class Compute {

        @Test
        void should_compute_if_absent_only_when_key_is_absent() {
            Cache<String, String> cache = newCache();

            assertThat(cache.computeIfAbsent(KEY, k -> "a")).isEqualTo("a");
            assertThat(cache.computeIfAbsent(KEY, k -> "b")).isEqualTo("a");
            assertThat(cache.get(KEY)).isEqualTo("a");
        }

        @Test
        void should_write_nothing_when_compute_if_absent_returns_null() {
            Cache<String, String> cache = newCache();

            assertThat(cache.computeIfAbsent(KEY, k -> null)).isNull();
            assertThat(cache.containsKey(KEY)).isFalse();
        }

        @Test
        void should_compute_if_present_only_when_key_is_present() {
            Cache<String, String> cache = newCache();

            assertThat(cache.computeIfPresent(KEY, (k, v) -> "b")).isNull();
            assertThat(cache.containsKey(KEY)).isFalse();

            cache.put(KEY, "a");
            assertThat(cache.computeIfPresent(KEY, (k, v) -> v + "b")).isEqualTo("ab");
            assertThat(cache.get(KEY)).isEqualTo("ab");
        }

        @Test
        void should_remove_entry_when_compute_if_present_returns_null() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a");

            assertThat(cache.computeIfPresent(KEY, (k, v) -> null)).isNull();
            assertThat(cache.containsKey(KEY)).isFalse();
        }

        @Test
        void should_compute_from_the_current_value() {
            Cache<String, String> cache = newCache();

            assertThat(cache.compute(KEY, (k, v) -> v == null ? "a" : v + "b")).isEqualTo("a");
            assertThat(cache.compute(KEY, (k, v) -> v == null ? "a" : v + "b")).isEqualTo("ab");
            assertThat(cache.get(KEY)).isEqualTo("ab");
        }

        @Test
        void should_write_nothing_when_compute_returns_null_for_an_absent_key() {
            Cache<String, String> cache = newCache();

            assertThat(cache.compute(KEY, (k, v) -> null)).isNull();
            assertThat(cache.containsKey(KEY)).isFalse();
        }

        @Test
        void should_remove_entry_when_compute_returns_null() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a");

            assertThat(cache.compute(KEY, (k, v) -> null)).isNull();
            assertThat(cache.containsKey(KEY)).isFalse();
        }

        @Test
        void should_compute_reactively() {
            Cache<String, String> cache = newCache();

            cache
                .rxComputeIfAbsent(KEY, k -> "a")
                .test()
                .awaitDone(5, TimeUnit.SECONDS)
                .assertValue("a");
            cache
                .rxComputeIfPresent(KEY, (k, v) -> v + "b")
                .test()
                .awaitDone(5, TimeUnit.SECONDS)
                .assertValue("ab");
            cache
                .rxCompute(KEY, (k, v) -> v + "c")
                .test()
                .awaitDone(5, TimeUnit.SECONDS)
                .assertValue("abc");
            cache
                .rxComputeIfPresent(KEY, (k, v) -> null)
                .test()
                .awaitDone(5, TimeUnit.SECONDS)
                .assertComplete()
                .assertNoValues();
            assertThat(cache.containsKey(KEY)).isFalse();
        }

        @Test
        void should_compute_when_subscribed_not_when_built() throws InterruptedException {
            Cache<String, String> cache = newCache();
            Maybe<String> compute = cache.rxCompute(KEY, (k, v) -> "a");

            Thread.sleep(300);
            assertThat(cache.containsKey(KEY)).isFalse();
            compute.test().awaitDone(5, TimeUnit.SECONDS).assertValue("a");
        }

        @Test
        void should_compute_again_on_each_subscription() {
            Cache<String, String> cache = newCache();
            Maybe<String> increment = cache.rxCompute(KEY, (k, v) -> String.valueOf(v == null ? 1 : Integer.parseInt(v) + 1));

            increment.test().awaitDone(5, TimeUnit.SECONDS).assertValue("1");
            increment.test().awaitDone(5, TimeUnit.SECONDS).assertValue("2");
            cache.put(KEY, "10");
            increment.test().awaitDone(5, TimeUnit.SECONDS).assertValue("11");
        }

        @Test
        void should_apply_every_concurrent_compute_exactly_once() {
            Cache<String, String> cache = newCache();
            int writers = 8;
            int incrementsPerWriter = 25;

            Flowable.range(0, writers)
                .flatMapCompletable(
                    writer ->
                        Flowable.range(0, incrementsPerWriter)
                            .concatMapCompletable(i ->
                                cache.rxCompute(KEY, (k, v) -> String.valueOf(v == null ? 1 : Integer.parseInt(v) + 1)).ignoreElement()
                            )
                            .subscribeOn(Schedulers.io()),
                    false,
                    writers
                )
                .blockingAwait(60, TimeUnit.SECONDS);

            assertThat(cache.get(KEY)).isEqualTo(String.valueOf(writers * incrementsPerWriter));
        }

        @Test
        void should_keep_a_single_value_when_computing_if_absent_concurrently() {
            Cache<String, String> cache = newCache();

            List<String> results = Flowable.range(0, 8)
                .flatMapMaybe(i -> cache.rxComputeIfAbsent(KEY, k -> "writer-" + i).subscribeOn(Schedulers.io()))
                .toList()
                .blockingGet();

            assertThat(results).hasSize(8).containsOnly(cache.get(KEY));
        }

        @Test
        void should_notify_computed_entries() {
            Cache<String, String> cache = newCache();
            RecordingListener listener = new RecordingListener();
            cache.addCacheListener(listener);

            cache.compute(KEY, (k, v) -> "a");
            await()
                .atMost(3, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(listener.events).containsExactly("added:key=a"));
            cache.compute(KEY, (k, v) -> "b");
            await()
                .atMost(3, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(listener.events).containsExactly("added:key=a", "updated:key=a->b"));
            cache.computeIfPresent(KEY, (k, v) -> null);
            await()
                .atMost(3, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(listener.events).containsExactly("added:key=a", "updated:key=a->b", "evicted:key=b"));
        }

        @Test
        void should_notify_nothing_when_computing_null_for_an_absent_key() {
            Cache<String, String> cache = newCache();
            RecordingListener listener = new RecordingListener();
            cache.addCacheListener(listener);

            cache.compute(KEY, (k, v) -> null);
            cache.computeIfAbsent(KEY, k -> null);
            cache.computeIfPresent(KEY, (k, v) -> null);

            await().during(500, TimeUnit.MILLISECONDS).atMost(2, TimeUnit.SECONDS).until(listener.events::isEmpty);
        }

        @Test
        void should_rethrow_the_exception_of_the_function_unchanged_and_write_nothing() {
            Cache<String, String> cache = newCache();
            cache.put("present", "a");
            IllegalStateException failure = new IllegalStateException("function failure");

            assertThatThrownBy(() ->
                cache.compute(KEY, (k, v) -> {
                    throw failure;
                })
            ).isSameAs(failure);
            assertThatThrownBy(() ->
                cache.computeIfAbsent(KEY, k -> {
                    throw failure;
                })
            ).isSameAs(failure);
            assertThatThrownBy(() ->
                cache.computeIfPresent("present", (k, v) -> {
                    throw failure;
                })
            ).isSameAs(failure);
            assertThatThrownBy(() ->
                cache.compute(
                    KEY,
                    (k, v) -> {
                        throw failure;
                    },
                    10,
                    TimeUnit.SECONDS
                )
            ).isSameAs(failure);
            cache
                .rxCompute(KEY, (k, v) -> {
                    throw failure;
                })
                .test()
                .awaitDone(5, TimeUnit.SECONDS)
                .assertError(failure);
            cache
                .rxComputeIfPresent(
                    "present",
                    (k, v) -> {
                        throw failure;
                    },
                    10,
                    TimeUnit.SECONDS
                )
                .test()
                .awaitDone(5, TimeUnit.SECONDS)
                .assertError(failure);

            assertThat(cache.containsKey(KEY)).isFalse();
            assertThat(cache.get("present")).isEqualTo("a");
        }

        @Test
        void should_apply_every_concurrent_compute_exactly_once_whatever_its_variant() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "0");
            int writers = 8;
            int incrementsPerWriter = 24;

            Flowable.range(0, writers)
                .flatMapCompletable(
                    writer ->
                        Flowable.range(0, incrementsPerWriter)
                            .concatMapCompletable(i -> {
                                BiFunction<String, String, String> increment = (k, v) ->
                                    String.valueOf(v == null ? 1 : Integer.parseInt(v) + 1);
                                return switch (i % 3) {
                                    case 0 -> cache.rxCompute(KEY, increment).ignoreElement();
                                    case 1 -> cache.rxCompute(KEY, increment, 30, TimeUnit.SECONDS).ignoreElement();
                                    default -> cache.rxComputeIfPresent(KEY, increment, 30, TimeUnit.SECONDS).ignoreElement();
                                };
                            })
                            .subscribeOn(Schedulers.io()),
                    false,
                    writers
                )
                .blockingAwait(60, TimeUnit.SECONDS);

            assertThat(cache.get(KEY)).isEqualTo(String.valueOf(writers * incrementsPerWriter));
        }
    }

    @Nested
    class ComputeExpiry {

        @Test
        void should_keep_the_semantics_of_compute_with_a_ttl() {
            Cache<String, String> cache = newCache();
            cache.put(KEY, "a");

            assertThat(cache.computeIfAbsent(KEY, k -> "other", 10, TimeUnit.SECONDS)).isEqualTo("a");
            assertThat(cache.computeIfAbsent("absent", k -> null, 10, TimeUnit.SECONDS)).isNull();
            assertThat(cache.computeIfPresent("absent", (k, v) -> "b", 10, TimeUnit.SECONDS)).isNull();
            assertThat(cache.compute(KEY, (k, v) -> v + "b", 10, TimeUnit.SECONDS)).isEqualTo("ab");
            assertThat(cache.computeIfPresent(KEY, (k, v) -> null, 10, TimeUnit.SECONDS)).isNull();
            assertThat(cache.containsKey(KEY)).isFalse();
            assertThat(cache.containsKey("absent")).isFalse();
        }

        @Test
        void should_not_expire_entry_computed_without_ttl_in_a_cache_without_ttl() throws InterruptedException {
            Cache<String, String> cache = newCache();
            cache.compute("plain", (k, v) -> "a");
            cache.compute("zero", (k, v) -> "a", 0, TimeUnit.MILLISECONDS);

            Thread.sleep(1500);

            assertThat(cache.get("plain")).isEqualTo("a");
            assertThat(cache.get("zero")).isEqualTo("a");
        }

        @Test
        void should_notify_entries_computed_with_a_ttl() {
            Cache<String, String> cache = newCache();
            RecordingListener listener = new RecordingListener();
            cache.addCacheListener(listener);

            cache.compute(KEY, (k, v) -> "a", 10, TimeUnit.SECONDS);
            cache.computeIfPresent(KEY, (k, v) -> "b", 10, TimeUnit.SECONDS);

            await()
                .atMost(3, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(listener.events).containsExactly("added:key=a", "updated:key=a->b"));
        }

        @Test
        void should_apply_every_concurrent_compute_with_a_ttl_exactly_once() {
            Cache<String, String> cache = newCache();
            int writers = 8;
            int incrementsPerWriter = 25;

            Flowable.range(0, writers)
                .flatMapCompletable(
                    writer ->
                        Flowable.range(0, incrementsPerWriter)
                            .concatMapCompletable(i ->
                                cache
                                    .rxCompute(KEY, (k, v) -> String.valueOf(v == null ? 1 : Integer.parseInt(v) + 1), 30, TimeUnit.SECONDS)
                                    .ignoreElement()
                            )
                            .subscribeOn(Schedulers.io()),
                    false,
                    writers
                )
                .blockingAwait(60, TimeUnit.SECONDS);

            assertThat(cache.get(KEY)).isEqualTo(String.valueOf(writers * incrementsPerWriter));
        }

        @Test
        void should_expire_entries_computed_with_their_own_ttl() {
            Cache<String, String> cache = newCache();
            cache.put("present", "a");

            assertThat(cache.computeIfAbsent("absent", k -> "a", 500, TimeUnit.MILLISECONDS)).isEqualTo("a");
            assertThat(cache.computeIfPresent("present", (k, v) -> "b", 500, TimeUnit.MILLISECONDS)).isEqualTo("b");
            cache
                .rxCompute("reactive", (k, v) -> "c", 500, TimeUnit.MILLISECONDS)
                .test()
                .awaitDone(5, TimeUnit.SECONDS)
                .assertValue("c");

            await()
                .atMost(4, TimeUnit.SECONDS)
                .untilAsserted(() -> {
                    assertThat(cache.get("absent")).isNull();
                    assertThat(cache.get("present")).isNull();
                    assertThat(cache.get("reactive")).isNull();
                });
        }

        @Test
        void should_apply_configured_ttl_to_computed_entries() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(2000).build());

            cache.compute("plain", (k, v) -> "a");
            cache.compute("zero", (k, v) -> "a", 0, TimeUnit.MILLISECONDS);
            cache
                .rxComputeIfAbsent("reactive", k -> "a")
                .test()
                .awaitDone(5, TimeUnit.SECONDS)
                .assertValue("a");

            assertThat(cache.get("plain")).isEqualTo("a");
            await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> {
                    assertThat(cache.get("plain")).isNull();
                    assertThat(cache.get("zero")).isNull();
                    assertThat(cache.get("reactive")).isNull();
                });
        }

        @Test
        void should_reject_a_compute_ttl_bigger_than_the_configured_one_without_writing() {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToLiveInMs(1000).build());

            assertThatThrownBy(() -> cache.compute(KEY, (k, v) -> "a", 1, TimeUnit.MINUTES)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> cache.computeIfAbsent(KEY, k -> "a", 1, TimeUnit.MINUTES)).isInstanceOf(
                IllegalArgumentException.class
            );
            cache
                .rxCompute(KEY, (k, v) -> "a", 1, TimeUnit.MINUTES)
                .test()
                .awaitDone(5, TimeUnit.SECONDS)
                .assertError(IllegalArgumentException.class);
            assertThat(cache.containsKey(KEY)).isFalse();
            cache.put("present", "a");
            assertThatThrownBy(() -> cache.computeIfPresent("present", (k, v) -> "b", 1, TimeUnit.MINUTES)).isInstanceOf(
                IllegalArgumentException.class
            );
            assertThat(cache.get("present")).isEqualTo("a");
        }

        // Hazelcast tracks idle time with a one-second resolution and cannot hold a 1s idle time reliably, so use 2s

        @Test
        void should_expire_computed_entry_not_read_within_the_idle_time() throws InterruptedException {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToIdleInMs(2000).build());
            cache.compute("compute", (k, v) -> "a");
            cache.computeIfAbsent("absent", k -> "a");
            cache.put("present", "a");
            cache
                .rxComputeIfPresent("present", (k, v) -> "b")
                .test()
                .awaitDone(5, TimeUnit.SECONDS)
                .assertValue("b");
            // Its own time to live is longer than the idle time, which still applies
            cache.compute("own-ttl", (k, v) -> "a", 1, TimeUnit.MINUTES);

            // Polling with get would itself keep the entries alive, so wait without reading
            Thread.sleep(4000);

            assertThat(cache.get("own-ttl")).isNull();
            assertThat(cache.get("compute")).isNull();
            assertThat(cache.get("absent")).isNull();
            assertThat(cache.get("present")).isNull();
        }

        @Test
        void should_keep_computed_entry_read_within_the_idle_time() throws InterruptedException {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToIdleInMs(2000).build());
            cache.compute(KEY, (k, v) -> "a");

            long until = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < until) {
                assertThat(cache.get(KEY)).isEqualTo("a");
                Thread.sleep(200);
            }
        }

        @Test
        void should_compute_from_nothing_once_an_entry_own_ttl_passed() throws InterruptedException {
            Cache<String, String> cache = newCache();
            cache.computeIfAbsent("absent", k -> "old", 500, TimeUnit.MILLISECONDS);
            cache.compute("compute", (k, v) -> "old", 500, TimeUnit.MILLISECONDS);
            cache.compute("present", (k, v) -> "old", 500, TimeUnit.MILLISECONDS);
            AtomicBoolean appliedOnExpired = new AtomicBoolean();

            // No read in between: the expired entries must be seen as absent by compute itself
            Thread.sleep(1500);

            assertThat(cache.computeIfAbsent("absent", k -> "new")).isEqualTo("new");
            assertThat(cache.compute("compute", (k, v) -> v == null ? "new" : v + "+stale")).isEqualTo("new");
            assertThat(
                cache.computeIfPresent("present", (k, v) -> {
                    appliedOnExpired.set(true);
                    return "stale";
                })
            ).isNull();
            assertThat(appliedOnExpired).isFalse();
            assertThat(cache.containsKey("present")).isFalse();
        }

        @Test
        void should_expire_entry_computed_with_a_ttl_shorter_than_the_idle_time() throws InterruptedException {
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToIdleInMs(10_000).build());
            cache.compute(KEY, (k, v) -> "a", 500, TimeUnit.MILLISECONDS);

            Thread.sleep(1500);

            assertThat(cache.get(KEY)).isNull();
        }

        @Test
        void should_expire_entry_computed_with_a_ttl_shorter_than_the_idle_time_even_when_read() {
            assumeTrue(keepsOwnTtlWhenReadInIdleCache());
            Cache<String, String> cache = newCache(CacheConfiguration.builder().timeToIdleInMs(10_000).build());
            cache.compute(KEY, (k, v) -> "a", 500, TimeUnit.MILLISECONDS);

            assertThat(cache.get(KEY)).isEqualTo("a");
            await()
                .atMost(4, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(cache.get(KEY)).isNull());
        }
    }

    @Nested
    class Listeners {

        @Test
        void should_notify_added_updated_and_evicted_entries() {
            Cache<String, String> cache = newCache();
            RecordingListener listener = new RecordingListener();
            cache.addCacheListener(listener);

            cache.put(KEY, "a");
            await()
                .atMost(3, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(listener.events).containsExactly("added:key=a"));
            cache.put(KEY, "b");
            await()
                .atMost(3, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(listener.events).containsExactly("added:key=a", "updated:key=a->b"));
            cache.evict(KEY);
            await()
                .atMost(3, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(listener.events).containsExactly("added:key=a", "updated:key=a->b", "evicted:key=b"));
        }

        @Test
        void should_notify_each_entry_put_all() {
            Cache<String, String> cache = newCache();
            RecordingListener listener = new RecordingListener();
            cache.addCacheListener(listener);

            cache.putAll(Map.of("k1", "v1", "k2", "v2"));

            await()
                .atMost(3, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(listener.events).containsExactlyInAnyOrder("added:k1=v1", "added:k2=v2"));
        }

        @Test
        void should_stop_notifying_a_removed_listener() {
            Cache<String, String> cache = newCache();
            RecordingListener listener = new RecordingListener();
            String id = cache.addCacheListener(listener);

            assertThat(cache.removeCacheListener(id)).isTrue();
            cache.put(KEY, "a");

            await().during(500, TimeUnit.MILLISECONDS).atMost(2, TimeUnit.SECONDS).until(listener.events::isEmpty);
        }

        @Test
        void should_return_false_when_removing_an_unknown_listener() {
            Cache<String, String> cache = newCache();

            assertThat(cache.removeCacheListener("unknown")).isFalse();
            assertThat(cache.removeCacheListener(UUID.randomUUID().toString())).isFalse();
        }
    }

    protected static class RecordingListener implements CacheListener<String, String> {

        public final List<String> events = new CopyOnWriteArrayList<>();

        @Override
        public void onEntryAdded(String key, String value) {
            events.add("added:" + key + "=" + value);
        }

        @Override
        public void onEntryUpdated(String key, String oldValue, String value) {
            events.add("updated:" + key + "=" + oldValue + "->" + value);
        }

        @Override
        public void onEntryEvicted(String key, String value) {
            events.add("evicted:" + key + "=" + value);
        }

        @Override
        public void onEntryExpired(String key, String value) {
            events.add("expired:" + key + "=" + value);
        }
    }
}
