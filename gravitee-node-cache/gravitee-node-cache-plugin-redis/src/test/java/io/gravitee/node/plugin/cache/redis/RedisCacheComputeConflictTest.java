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
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.gravitee.node.api.cache.CacheConfiguration;
import io.gravitee.node.api.cache.CacheException;
import io.gravitee.node.api.cache.CacheListener;
import io.gravitee.node.api.cache.ValueMapper;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.impl.types.BulkType;
import io.vertx.redis.client.impl.types.NumberType;
import io.vertx.redis.client.impl.types.SimpleStringType;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Compute against a Redis whose entry keeps changing between the read and the conditional write, which an embedded server
 * cannot reproduce deterministically.
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class RedisCacheComputeConflictTest {

    private static final int MAX_ATTEMPTS = 16;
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

    private RedisAPI redisAPI;
    private RedisCache<String> cache;

    @BeforeEach
    void beforeEach() {
        redisAPI = mock(RedisAPI.class);
        cache = new RedisCache<>("conflicts", CacheConfiguration.builder().build(), redisAPI, IDENTITY);
        when(redisAPI.get(anyString())).thenReturn(Future.succeededFuture(BulkType.create(Buffer.buffer("current"), false)));
        when(redisAPI.script(anyList())).thenReturn(Future.succeededFuture(SimpleStringType.create("sha")));
    }

    @Test
    void should_retry_while_another_writer_changes_the_entry_then_fail() throws InterruptedException {
        when(redisAPI.evalsha(anyList())).thenReturn(Future.succeededFuture(NumberType.create(0)));
        AtomicInteger applied = new AtomicInteger();
        List<String> events = listen();

        cache
            .rxCompute("key", (k, v) -> {
                applied.incrementAndGet();
                return v + "+1";
            })
            .test()
            .awaitDone(30, TimeUnit.SECONDS)
            .assertError(CacheException.class)
            .assertError(e -> e.getMessage().contains("concurrently modified during " + MAX_ATTEMPTS + " attempts"));

        assertThat(applied).hasValue(MAX_ATTEMPTS);
        verify(redisAPI, times(MAX_ATTEMPTS)).evalsha(anyList());
        Thread.sleep(300);
        assertThat(events).isEmpty();
    }

    @Test
    void should_succeed_once_the_entry_stops_changing() throws InterruptedException {
        List<String> events = listen();
        when(redisAPI.evalsha(anyList()))
            .thenReturn(Future.succeededFuture(NumberType.create(0)))
            .thenReturn(Future.succeededFuture(NumberType.create(0)))
            .thenReturn(Future.succeededFuture(NumberType.create(1)));

        cache
            .rxCompute("key", (k, v) -> v + "+1")
            .test()
            .awaitDone(30, TimeUnit.SECONDS)
            .assertValue("current+1");

        verify(redisAPI, times(3)).evalsha(anyList());
        await()
            .atMost(2, TimeUnit.SECONDS)
            .until(() -> !events.isEmpty());
        Thread.sleep(300);
        assertThat(events).containsExactly("updated:key=current->current+1");
    }

    private List<String> listen() {
        List<String> events = new CopyOnWriteArrayList<>();
        cache.addCacheListener(
            new CacheListener<>() {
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
            }
        );
        return events;
    }

    @Test
    void should_fail_with_a_cache_exception_when_redis_fails() {
        when(redisAPI.evalsha(anyList())).thenReturn(Future.failedFuture(new RuntimeException("connection lost")));

        cache
            .rxCompute("key", (k, v) -> "next")
            .test()
            .awaitDone(5, TimeUnit.SECONDS)
            .assertError(CacheException.class);
    }
}
