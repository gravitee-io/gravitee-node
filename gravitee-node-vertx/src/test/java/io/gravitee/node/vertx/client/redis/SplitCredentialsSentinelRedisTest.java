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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.gravitee.plugin.configurations.redis.HostAndPort;
import io.gravitee.plugin.configurations.redis.RedisClientOptions;
import io.gravitee.plugin.configurations.redis.RedisClusterOptions;
import io.gravitee.plugin.configurations.redis.RedisSentinelOptions;
import io.gravitee.plugin.configurations.ssl.SslOptions;
import io.vertx.core.Future;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SplitCredentialsSentinelRedisTest {

    private static final List<HostAndPort> NODES = List.of(HostAndPort.builder().host("sentinel.local").port(26379).build());

    private static RedisClientOptions sentinelOptions(String dataPassword, String sentinelPassword) {
        return RedisClientOptions.builder()
            .password(dataPassword)
            .sentinel(RedisSentinelOptions.builder().masterId("mymaster").password(sentinelPassword).nodes(NODES).build())
            .build();
    }

    @Nested
    class AppliesTo {

        @Test
        void shouldApplyWhenSentinelAndDataPasswordsDiffer() {
            assertThat(SplitCredentialsSentinelRedis.appliesTo(sentinelOptions("data", "sentinel"))).isTrue();
        }

        @ParameterizedTest(name = "data={0} sentinel={1}")
        @CsvSource(value = { "shared,shared", "data,null", "null,sentinel", "null,null", "'',sentinel", "data,''" }, nullValues = "null")
        void shouldKeepTheVertxSentinelClientOtherwise(String dataPassword, String sentinelPassword) {
            assertThat(SplitCredentialsSentinelRedis.appliesTo(sentinelOptions(dataPassword, sentinelPassword))).isFalse();
        }

        @Test
        void shouldNotApplyWhenSentinelIsDisabled() {
            var options = sentinelOptions("data", "sentinel");
            options.getSentinel().setEnabled(false);

            assertThat(SplitCredentialsSentinelRedis.appliesTo(options)).isFalse();
        }

        @Test
        void shouldNotApplyToStandaloneOrCluster() {
            var standalone = RedisClientOptions.builder().password("data").build();
            var cluster = sentinelOptions("data", "sentinel");
            cluster.setCluster(RedisClusterOptions.builder().nodes(NODES).build());
            var clusterWithoutNodes = RedisClientOptions.builder()
                .password("data")
                .cluster(RedisClusterOptions.builder().nodes(null).build())
                .build();

            assertThat(SplitCredentialsSentinelRedis.appliesTo(standalone)).isFalse();
            assertThat(SplitCredentialsSentinelRedis.appliesTo(cluster)).isFalse();
            assertThat(SplitCredentialsSentinelRedis.appliesTo(clusterWithoutNodes)).isFalse();
        }
    }

    @Nested
    class WithHostAndPort {

        @ParameterizedTest(name = "{0} -> {2}")
        @CsvSource(
            {
                "redis://:p%40ss%3Aw@localhost:6379, master:6380, redis://:p%40ss%3Aw@master:6380",
                "rediss://user:pw@localhost:6379, master:6380, rediss://user:pw@master:6380",
                "redis://localhost:6379, master:6380, redis://master:6380",
                "redis://:pw@localhost:6379, [::1]:6380, redis://:pw@[::1]:6380",
            }
        )
        void shouldReplaceOnlyHostAndPort(String endpoint, String hostAndPort, String expected) {
            assertThat(SplitCredentialsSentinelRedis.withHostAndPort(endpoint, hostAndPort)).isEqualTo(expected);
        }
    }

    @Nested
    class Copy {

        @Test
        void shouldKeepEveryOptionField() throws Exception {
            var options = RedisClientOptions.builder()
                .host("redis.local")
                .port(6380)
                .username("user")
                .password("pw")
                .useSsl(true)
                .ssl(new SslOptions())
                .sentinel(RedisSentinelOptions.builder().masterId("mymaster").nodes(NODES).build())
                .cluster(RedisClusterOptions.builder().build())
                .maxPoolSize(11)
                .maxPoolWaiting(12)
                .poolCleanerInterval(13)
                .poolRecycleTimeout(14)
                .maxWaitingHandlers(15)
                .connectTimeout(16)
                .idleTimeout(17)
                .build();

            var copied = SplitCredentialsSentinelRedis.copy(options).build();

            for (Field field : RedisClientOptions.class.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.setAccessible(true);
                assertThat(field.get(copied)).as(field.getName()).isEqualTo(field.get(options));
            }
        }
    }

    @Nested
    class Resolve {

        @Test
        void shouldFailInsteadOfHangingWhenASentinelClientCannotBeCreated() throws Exception {
            var resolver = new SplitCredentialsSentinelRedis.MasterResolver(
                List.of(() -> {
                    throw new IllegalStateException("cannot create client");
                }),
                List.of("sentinel.local:26379"),
                "mymaster",
                0,
                1_000
            );

            Future<String> first = resolver.resolve();
            Future<String> second = resolver.resolve();

            assertThatThrownBy(() -> first.toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS)).hasMessageContaining(
                "cannot create client"
            );
            assertThatThrownBy(() -> second.toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS)).hasMessageContaining(
                "cannot create client"
            );
        }
    }
}
