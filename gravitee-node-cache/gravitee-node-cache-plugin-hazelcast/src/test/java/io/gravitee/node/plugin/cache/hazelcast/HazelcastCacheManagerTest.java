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
package io.gravitee.node.plugin.cache.hazelcast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.hazelcast.config.MapConfig;
import com.hazelcast.core.Hazelcast;
import com.hazelcast.core.HazelcastInstance;
import io.gravitee.node.api.cache.Cache;
import io.gravitee.node.api.cache.CacheConfiguration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * @author Guillaume LAMIRAND (guillaume.lamirand at graviteesource.com)
 * @author GraviteeSource Team
 */
class HazelcastCacheManagerTest {

    private HazelcastCacheManager cut;

    static HazelcastInstance hazelcastInstance;

    @BeforeAll
    public static void beforeAll() {
        hazelcastInstance = Hazelcast.newHazelcastInstance();
    }

    @AfterAll
    public static void afterAll() {
        if (hazelcastInstance != null) {
            hazelcastInstance.shutdown();
        }
    }

    @BeforeEach
    public void beforeEach() {
        cut = new HazelcastCacheManager(hazelcastInstance);
    }

    @Test
    void should_create_new_cache() {
        Cache<String, String> cache = cut.getOrCreateCache("cache");
        assertThat(cache).isNotNull();
    }

    @Test
    void should_not_recreate_new_cache() {
        Cache<String, String> cache = cut.getOrCreateCache("cache");
        assertThat(cache).isNotNull();
        Cache<String, String> cache2 = cut.getOrCreateCache("cache");
        assertThat(cache2).isNotNull();
        assertThat(cache).isSameAs(cache2);
    }

    @Test
    void should_destroy_cache() {
        Cache<String, String> cache = cut.getOrCreateCache("cache");
        assertThat(cache).isNotNull();
        cut.destroy("cache");
        Cache<String, String> cache2 = cut.getOrCreateCache("cache");
        assertThat(cache2).isNotNull();
        assertThat(cache).isNotSameAs(cache2);
    }

    @Test
    void should_round_sub_second_durations_up_to_one_second() {
        cut.getOrCreateCache("sub-second", CacheConfiguration.builder().distributed(true).timeToLiveInMs(500).timeToIdleInMs(1500).build());

        MapConfig mapConfig = hazelcastInstance.getConfig().getMapConfig("sub-second");
        assertThat(mapConfig.getTimeToLiveSeconds()).isEqualTo(1);
        assertThat(mapConfig.getMaxIdleSeconds()).isEqualTo(2);
    }

    @Test
    void should_round_durations_up_to_the_next_second() {
        cut.getOrCreateCache("rounded", CacheConfiguration.builder().distributed(true).timeToLiveInMs(1500).timeToIdleInMs(2001).build());

        MapConfig mapConfig = hazelcastInstance.getConfig().getMapConfig("rounded");
        assertThat(mapConfig.getTimeToLiveSeconds()).isEqualTo(2);
        assertThat(mapConfig.getMaxIdleSeconds()).isEqualTo(3);
    }

    @Test
    void should_expire_entries_of_a_cache_with_a_sub_second_ttl() {
        Cache<String, String> cache = cut.getOrCreateCache(
            "sub-second-expiry",
            CacheConfiguration.builder().distributed(true).timeToLiveInMs(500).build()
        );
        cache.put("sync", "value");
        cache.rxPut("reactive", "value").blockingGet();

        assertThat(cache.get("sync")).isEqualTo("value");
        await()
            .atMost(4, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                assertThat(cache.get("sync")).isNull();
                assertThat(cache.get("reactive")).isNull();
            });
    }

    @Test
    void should_back_a_distributed_cache_with_hazelcast_and_the_others_in_memory() {
        assertThat(
            cut.<String, String>getOrCreateCache("distributed", CacheConfiguration.builder().distributed(true).build())
        ).isInstanceOf(HazelcastCache.class);
        assertThat(cut.<String, String>getOrCreateCache("local", CacheConfiguration.builder().build())).isNotInstanceOf(
            HazelcastCache.class
        );
    }

    @Test
    void should_create_a_typed_cache_as_an_untyped_one() {
        CacheConfiguration configuration = CacheConfiguration.builder().distributed(true).build();
        Cache<String, Integer> typed = cut.getOrCreateCache("typed", configuration, Integer.class);
        typed.put("key", 42);
        assertThat(typed.get("key")).isEqualTo(42);
        assertThat(cut.<String, Integer>getOrCreateCache("typed", configuration)).isSameAs(typed);
    }
}
