/*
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
package io.gravitee.node.plugin.cluster.hazelcast.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hazelcast.core.HazelcastInstance;
import io.gravitee.common.util.KeyStoreUtils;
import io.gravitee.node.api.Node;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class HazelcastClusterConfigurationTest {

    private static final String REST_CLIENT_CA_STORE_TYPE_PROPERTY = "hazelcast.restclient.ca.storetype";

    private static final String CONFIG_FILE_PATH = "src/test/resources/cluster.xml";
    private static final String BIND_ANY_PROPERTY = "hazelcast.socket.bind.any";

    @TempDir
    Path tempDir;

    private final Logger logger = (Logger) LoggerFactory.getLogger(HazelcastClusterConfiguration.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private HazelcastClusterConfiguration configuration;

    private String previousStoreType;

    @BeforeEach
    void setUp() {
        previousStoreType = System.clearProperty(REST_CLIENT_CA_STORE_TYPE_PROPERTY);

        Node node = mock(Node.class);
        when(node.id()).thenReturn("node-id");
        when(node.hostname()).thenReturn("node-hostname");

        configuration = new HazelcastClusterConfiguration();
        ReflectionTestUtils.setField(configuration, "hazelcastConfigFilePath", CONFIG_FILE_PATH);
        ReflectionTestUtils.setField(configuration, "hazelcastInstanceName", "test-cluster-hz-instance");
        ReflectionTestUtils.setField(configuration, "node", node);

        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        if (previousStoreType == null) {
            System.clearProperty(REST_CLIENT_CA_STORE_TYPE_PROPERTY);
        } else {
            System.setProperty(REST_CLIENT_CA_STORE_TYPE_PROPERTY, previousStoreType);
        }
    }

    @Test
    void should_use_the_default_keystore_type_for_the_rest_client_ca_store() throws Exception {
        HazelcastInstance instance = configuration.clusterHazelcastInstance();
        try {
            assertThat(System.getProperty(REST_CLIENT_CA_STORE_TYPE_PROPERTY)).isEqualTo(KeyStoreUtils.DEFAULT_KEYSTORE_TYPE);
        } finally {
            instance.shutdown();
        }
    }

    @Test
    void should_keep_the_rest_client_ca_store_type_set_by_the_operator() throws Exception {
        System.setProperty(REST_CLIENT_CA_STORE_TYPE_PROPERTY, "JKS");

        HazelcastInstance instance = configuration.clusterHazelcastInstance();
        try {
            assertThat(System.getProperty(REST_CLIENT_CA_STORE_TYPE_PROPERTY)).isEqualTo("JKS");
        } finally {
            instance.shutdown();
        }
    }

    @Test
    void should_warn_once_when_member_binds_on_all_interfaces() throws Exception {
        startAndStopMember();

        assertThat(warnings())
            .singleElement()
            .satisfies(warning ->
                assertThat(warning.getFormattedMessage())
                    .contains("[test-cluster-hz-instance]")
                    .contains("all network interfaces")
                    .contains("Set the Hazelcast property [hazelcast.socket.server.bind.any] to false")
            );
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        textBlock = """
        <network><interfaces enabled="true"><interface>127.0.0.1</interface></interfaces>                                                                              | 1
        <properties><property name="hazelcast.socket.bind.any">false</property><property name="hazelcast.socket.server.bind.any">true</property></properties><network> | 1
        <properties><property name="hazelcast.socket.bind.any">false</property></properties><network>                                                                  | 0
        <properties><property name="hazelcast.socket.server.bind.any">false</property></properties><network>                                                           | 0
        <network><member-address-provider enabled="true"><class-name>io.gravitee.node.plugin.cluster.hazelcast.spring.LoopbackMemberAddressProvider</class-name></member-address-provider> | 0
        """
    )
    void should_warn_only_when_the_configuration_file_binds_the_server_socket_on_all_interfaces(String networkConfig, int expectedWarnings)
        throws Exception {
        String xml = Files.readString(Path.of(CONFIG_FILE_PATH));
        assertThat(xml).contains("<network>");
        Path configFile = Files.writeString(tempDir.resolve("hazelcast.xml"), xml.replace("<network>", networkConfig));
        ReflectionTestUtils.setField(configuration, "hazelcastConfigFilePath", configFile.toString());

        startAndStopMember();

        assertThat(warnings()).hasSize(expectedWarnings);
    }

    @Test
    void should_not_warn_when_bind_any_is_disabled_by_system_property() throws Exception {
        String previousBindAny = System.setProperty(BIND_ANY_PROPERTY, "false");
        try {
            startAndStopMember();
        } finally {
            if (previousBindAny == null) {
                System.clearProperty(BIND_ANY_PROPERTY);
            } else {
                System.setProperty(BIND_ANY_PROPERTY, previousBindAny);
            }
        }

        assertThat(warnings()).isEmpty();
    }

    @Test
    void should_not_warn_when_an_advanced_network_member_address_provider_picks_the_bind_address() throws Exception {
        String advancedNetwork = """
            <advanced-network enabled="true">
                <join>
                    <auto-detection enabled="false"/>
                    <multicast enabled="false"/>
                    <tcp-ip enabled="true"><interface>127.0.0.1</interface></tcp-ip>
                </join>
                <member-address-provider enabled="true">
                    <class-name>io.gravitee.node.plugin.cluster.hazelcast.spring.LoopbackMemberAddressProvider</class-name>
                </member-address-provider>
                <member-server-socket-endpoint-config>
                    <port auto-increment="true">5701</port>
                </member-server-socket-endpoint-config>
            </advanced-network>
            """;
        String xml = Files.readString(Path.of(CONFIG_FILE_PATH)).replaceAll("(?s)<network>.*</network>", advancedNetwork);
        assertThat(xml).contains(advancedNetwork).doesNotContain("<network>");
        Path configFile = Files.writeString(tempDir.resolve("hazelcast.xml"), xml);
        ReflectionTestUtils.setField(configuration, "hazelcastConfigFilePath", configFile.toString());

        startAndStopMember();

        assertThat(warnings()).isEmpty();
    }

    private void startAndStopMember() throws Exception {
        configuration.clusterHazelcastInstance().shutdown();
    }

    private List<ILoggingEvent> warnings() {
        return logs.list
            .stream()
            .filter(event -> event.getLevel() == Level.WARN)
            .toList();
    }
}
