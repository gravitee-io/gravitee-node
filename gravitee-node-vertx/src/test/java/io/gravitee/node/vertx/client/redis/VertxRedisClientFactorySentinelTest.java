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
import static org.awaitility.Awaitility.await;

import io.gravitee.plugin.configurations.redis.RedisClientOptions;
import io.gravitee.plugin.configurations.redis.RedisSentinelOptions;
import io.vertx.core.Vertx;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class VertxRedisClientFactorySentinelTest {

    private static final String DATA_PASSWORD = "data-pw";
    private static final String SENTINEL_PASSWORD = "sentinel-pw";

    private Vertx vertx;
    private VertxRedisClientFactory factory;
    private FakeRedisServer master;

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        factory = new VertxRedisClientFactory(vertx);
        master = FakeRedisServer.master(vertx, "default", DATA_PASSWORD);
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Nested
    class DifferentSentinelAndDataPasswords {

        @Test
        void shouldAuthenticateToSentinelAndMasterWithTheirOwnPasswords() throws Exception {
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);

            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, sentinel));

            assertThat(ping(client)).isEqualTo("PONG");
            assertThat(sentinel.authAttempts()).containsOnly("default:" + SENTINEL_PASSWORD);
            assertThat(master.authAttempts()).containsOnly("default:" + DATA_PASSWORD);
        }

        @Test
        void shouldWorkThroughSharedClients() throws Exception {
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);

            Redis client = factory.acquire(options(DATA_PASSWORD, SENTINEL_PASSWORD, sentinel));

            assertThat(ping(client)).isEqualTo("PONG");
        }

        @Test
        void shouldSendTheUsernameToTheMasterOnly() throws Exception {
            FakeRedisServer aclMaster = FakeRedisServer.master(vertx, "gateway", DATA_PASSWORD);
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, aclMaster);
            RedisClientOptions options = options(DATA_PASSWORD, SENTINEL_PASSWORD, sentinel);
            options.setUsername("gateway");

            Redis client = factory.createClient(options);

            assertThat(ping(client)).isEqualTo("PONG");
            assertThat(sentinel.authAttempts()).containsOnly("default:" + SENTINEL_PASSWORD);
            assertThat(aclMaster.authAttempts()).containsOnly("gateway:" + DATA_PASSWORD);
        }

        @Test
        void shouldAskTheNextSentinelWhenOneDoesNotReply() throws Exception {
            FakeRedisServer hung = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            FakeRedisServer healthy = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            hung.hang(true);

            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, hung, healthy));

            assertThat(ping(client)).isEqualTo("PONG");
        }

        @Test
        void shouldCloseTheConnectionToASentinelThatDoesNotReply() throws Exception {
            FakeRedisServer hung = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            FakeRedisServer healthy = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            hung.hang(true);
            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, hung, healthy));

            ping(client);

            await()
                .atMost(Duration.ofSeconds(5))
                .until(() -> hung.openConnections() == 0);
        }

        @Test
        void shouldMoveAwayFromASentinelThatStopsReplying() throws Exception {
            FakeRedisServer first = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            FakeRedisServer second = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, first, second));
            assertThat(ping(client)).isEqualTo("PONG");

            first.hang(true);

            await()
                .atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> {
                    assertThat(ping(client)).isEqualTo("PONG");
                    assertThat(second.masterLookups()).isPositive();
                });
        }

        @Test
        void shouldKeepAskingTheSentinelThatAnsweredFirst() throws Exception {
            FakeRedisServer first = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            FakeRedisServer second = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            first.hang(true);
            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, first, second));
            assertThat(ping(client)).isEqualTo("PONG");

            first.hang(false);

            await()
                .atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> {
                    assertThat(ping(client)).isEqualTo("PONG");
                    assertThat(second.masterLookups()).isGreaterThanOrEqualTo(2);
                });
            assertThat(first.masterLookups()).isZero();
        }

        @Test
        void shouldShareOneLookupBetweenConcurrentConnections() throws Exception {
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            sentinel.delayMasterLookups(300);
            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, sentinel));

            List<CompletableFuture<Response>> pings = IntStream.range(0, 10)
                .mapToObj(i -> client.send(Request.cmd(Command.PING)).toCompletionStage().toCompletableFuture())
                .toList();

            CompletableFuture.allOf(pings.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
            assertThat(sentinel.masterLookups()).isEqualTo(1);
        }

        @Test
        void shouldWaitForASlowSentinelUpToTheConnectTimeout() throws Exception {
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            sentinel.delayMasterLookups(1_500);
            RedisClientOptions options = options(DATA_PASSWORD, SENTINEL_PASSWORD, sentinel);
            options.setConnectTimeout(3_000);

            Redis client = factory.createClient(options);

            assertThat(ping(client)).isEqualTo("PONG");
        }

        @Test
        void shouldFollowTheMasterAfterAFailover() throws Exception {
            FakeRedisServer newMaster = FakeRedisServer.master(vertx, "default", DATA_PASSWORD);
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, sentinel));
            assertThat(ping(client)).isEqualTo("PONG");

            sentinel.pointTo(newMaster);

            await()
                .atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> {
                    assertThat(ping(client)).isEqualTo("PONG");
                    assertThat(newMaster.authAttempts()).containsOnly("default:" + DATA_PASSWORD);
                });
        }

        @Test
        void shouldReportTheFailureOfEverySentinel() throws Exception {
            FakeRedisServer rejecting = FakeRedisServer.sentinel(vertx, "another-pw", master);
            FakeRedisServer hung = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            hung.hang(true);
            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, rejecting, hung));

            assertThatThrownBy(() -> ping(client))
                .hasMessageContaining(rejecting.hostAndPort().getPort() + ": WRONGPASS")
                .hasMessageContaining(hung.hostAndPort().getPort() + ": ")
                .hasMessageNotContaining(DATA_PASSWORD)
                .hasMessageNotContaining(SENTINEL_PASSWORD);
        }

        @Test
        void shouldRecoverWhenTheOnlySentinelRepliesAgain() throws Exception {
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            sentinel.hang(true);
            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, sentinel));
            assertThatThrownBy(() -> ping(client)).isInstanceOf(ExecutionException.class);

            sentinel.hang(false);

            await()
                .atMost(Duration.ofSeconds(10))
                .ignoreExceptions()
                .untilAsserted(() -> assertThat(ping(client)).isEqualTo("PONG"));
        }

        @Test
        void shouldFailWithoutRevealingPasswordsWhenNoSentinelKnowsTheMaster() throws Exception {
            FakeRedisServer first = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            FakeRedisServer second = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            first.forgetMaster();
            second.forgetMaster();
            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, first, second));

            assertThatThrownBy(() -> ping(client))
                .hasMessageContaining("mymaster")
                .hasMessageNotContaining(DATA_PASSWORD)
                .hasMessageNotContaining(SENTINEL_PASSWORD);
            assertThat(first.masterLookups()).isEqualTo(1);
            assertThat(second.masterLookups()).isEqualTo(1);
        }

        @Test
        void shouldFailWithoutRevealingPasswordsWhenTheSentinelPasswordIsWrong() throws Exception {
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            Redis client = factory.createClient(options(DATA_PASSWORD, "wrong-pw", sentinel));

            assertThatThrownBy(() -> ping(client))
                .hasMessageContaining("WRONGPASS")
                .hasMessageNotContaining(DATA_PASSWORD)
                .hasMessageNotContaining("wrong-pw");
        }

        @Test
        void shouldNotQueryTheSentinelsAgainRightAfterAFailedLookup() throws Exception {
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            sentinel.forgetMaster();
            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, sentinel));

            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> ping(client)).isInstanceOf(ExecutionException.class);
            }

            assertThat(sentinel.masterLookups()).isEqualTo(1);
        }

        @Test
        void shouldCloseSentinelConnectionsWhenClosed() throws Exception {
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, SENTINEL_PASSWORD, master);
            Redis client = factory.createClient(options(DATA_PASSWORD, SENTINEL_PASSWORD, sentinel));
            ping(client);

            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

            await()
                .atMost(Duration.ofSeconds(5))
                .until(() -> sentinel.openConnections() == 0 && master.openConnections() == 0);
            assertThatThrownBy(() -> ping(client)).isInstanceOf(ExecutionException.class);
        }
    }

    @Nested
    class SameSentinelAndDataPassword {

        @Test
        void shouldAuthenticateBothWithTheSharedPassword() throws Exception {
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, DATA_PASSWORD, master);

            Redis client = factory.createClient(options(DATA_PASSWORD, DATA_PASSWORD, sentinel));

            assertThat(ping(client)).isEqualTo("PONG");
        }

        @Test
        void shouldUseTheDataPasswordWhenNoSentinelPasswordIsSet() throws Exception {
            FakeRedisServer sentinel = FakeRedisServer.sentinel(vertx, DATA_PASSWORD, master);

            Redis client = factory.createClient(options(DATA_PASSWORD, null, sentinel));

            assertThat(ping(client)).isEqualTo("PONG");
        }
    }

    private static RedisClientOptions options(String dataPassword, String sentinelPassword, FakeRedisServer... sentinels) {
        var nodes = Stream.of(sentinels).map(FakeRedisServer::hostAndPort).toList();
        return RedisClientOptions.builder()
            .password(dataPassword)
            .sentinel(RedisSentinelOptions.builder().masterId("mymaster").password(sentinelPassword).nodes(List.copyOf(nodes)).build())
            .build();
    }

    private static String ping(Redis client) throws Exception {
        return client.send(Request.cmd(Command.PING)).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).toString();
    }
}
