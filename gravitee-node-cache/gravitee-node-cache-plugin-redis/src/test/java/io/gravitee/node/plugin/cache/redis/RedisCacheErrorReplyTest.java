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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.gravitee.node.api.cache.CacheConfiguration;
import io.gravitee.node.api.cache.CacheException;
import io.gravitee.node.api.cache.CacheListener;
import io.gravitee.node.api.cache.ValueMapper;
import io.vertx.core.Future;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.impl.types.ErrorType;
import io.vertx.redis.client.impl.types.SimpleStringType;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;

/**
 * A Redis answering with error replies, which an embedded server does not produce on demand. The Vert.x client fails the
 * future of a command answered with an error reply.
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class RedisCacheErrorReplyTest {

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

    private static Future<Response> errorReply() {
        return Future.failedFuture(ErrorType.create("ERR something went wrong"));
    }

    @BeforeEach
    void beforeEach() {
        redisAPI = mock(RedisAPI.class);
        cache = new RedisCache<>("errors", CacheConfiguration.builder().build(), redisAPI, IDENTITY);
        when(redisAPI.script(anyList())).thenReturn(Future.succeededFuture(SimpleStringType.create("sha")));
    }

    @Test
    void should_fail_to_get_on_an_error_reply() {
        when(redisAPI.get(anyString())).thenReturn(errorReply());

        cache
            .rxGet("key")
            .test()
            .awaitDone(5, TimeUnit.SECONDS)
            .assertError(e -> e instanceof CacheException && e.getMessage().equals("Value cannot be read from cache"));
    }

    @Test
    void should_fail_to_list_keys_on_an_error_reply() {
        when(redisAPI.keys(anyString())).thenReturn(errorReply());

        cache.rxKeys().test().awaitDone(5, TimeUnit.SECONDS).assertError(CacheException.class);
    }

    @Test
    void should_fail_to_test_a_key_on_an_error_reply() {
        when(redisAPI.exists(anyList())).thenReturn(errorReply());

        cache.rxContainsKey("key").test().awaitDone(5, TimeUnit.SECONDS).assertError(CacheException.class);
    }

    @Test
    void should_fail_to_put_and_notify_nothing_on_an_error_reply() throws InterruptedException {
        when(redisAPI.evalsha(anyList())).thenReturn(errorReply());
        List<String> events = listen();

        cache.rxPut("key", "value").test().awaitDone(5, TimeUnit.SECONDS).assertError(CacheException.class);

        Thread.sleep(300);
        assertThat(events).isEmpty();
    }

    @Test
    void should_fail_to_evict_and_notify_nothing_on_an_error_reply() throws InterruptedException {
        when(redisAPI.evalsha(anyList())).thenReturn(errorReply());
        List<String> events = listen();

        cache.rxEvict("key").test().awaitDone(5, TimeUnit.SECONDS).assertError(CacheException.class);

        Thread.sleep(300);
        assertThat(events).isEmpty();
    }

    @Test
    void should_fail_to_compute_and_notify_nothing_on_an_error_reply() throws InterruptedException {
        when(redisAPI.get(anyString())).thenReturn(Future.succeededFuture(null));
        when(redisAPI.evalsha(anyList())).thenReturn(errorReply());
        List<String> events = listen();

        cache
            .rxCompute("key", (k, v) -> "value")
            .test()
            .awaitDone(5, TimeUnit.SECONDS)
            .assertError(CacheException.class);

        Thread.sleep(300);
        assertThat(events).isEmpty();
    }

    private List<String> listen() {
        List<String> events = new CopyOnWriteArrayList<>();
        cache.addCacheListener(
            new CacheListener<>() {
                @Override
                public void onEntryAdded(String key, String value) {
                    events.add("added:" + key);
                }

                @Override
                public void onEntryUpdated(String key, String oldValue, String value) {
                    events.add("updated:" + key);
                }

                @Override
                public void onEntryEvicted(String key, String value) {
                    events.add("evicted:" + key);
                }
            }
        );
        return events;
    }
}
