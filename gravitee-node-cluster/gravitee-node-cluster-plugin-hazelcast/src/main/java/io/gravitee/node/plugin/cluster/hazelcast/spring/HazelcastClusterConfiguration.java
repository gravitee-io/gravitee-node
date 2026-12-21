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
package io.gravitee.node.plugin.cluster.hazelcast.spring;

import com.hazelcast.config.Config;
import com.hazelcast.config.ConfigAccessor;
import com.hazelcast.config.FileSystemXmlConfig;
import com.hazelcast.config.FileSystemYamlConfig;
import com.hazelcast.config.MemberAttributeConfig;
import com.hazelcast.core.Hazelcast;
import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.instance.BuildInfoProvider;
import com.hazelcast.spi.properties.ClusterProperty;
import com.hazelcast.spi.properties.HazelcastProperties;
import com.hazelcast.version.Version;
import io.gravitee.common.util.KeyStoreUtils;
import io.gravitee.node.api.Node;
import java.io.FileNotFoundException;
import lombok.CustomLog;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * @author David BRASSELY (david.brassely at graviteesource.com)
 * @author GraviteeSource Team
 */
@CustomLog
@Configuration
public class HazelcastClusterConfiguration {

    private static final String CLUSTER_MEMBER_BIND_ANY_WARNING =
        "Hazelcast member [{}] is configured to listen on all network interfaces. Make sure that only the other cluster members can reach its port, for example with firewall rules. Set the Hazelcast property [{}] to false to listen on a single interface.";

    @Value("${cluster.hazelcast.config-path:${gravitee.home}/config/hazelcast-cluster.xml}")
    private String hazelcastConfigFilePath;

    @Value("${cluster.hazelcast.instance-name:gio-cluster-hz-instance}")
    private String hazelcastInstanceName;

    // WARNING: This option was introduced as a temporary fix for upgrading Hazelcast from v5.3 to v5.5.
    // Reference: https://github.com/hazelcast/hazelcast/issues/26486
    //
    // When enabled ('true'), the Hazelcast cluster name is suffixed with '-hzm<major><minor>'
    // (e.g., 'graviteeio-apim-cluster-hz55'). This ensures that clusters remain distinct,
    // preventing an infinite loop where an application embedding Hazelcast v5.5 tries to join a v5.3 cluster.
    //
    // The option is enabled by default but can be disabled if running on node >= 6.4.1,
    // which already includes Hazelcast >= 5.5.
    @Value("${cluster.hazelcast.cluster-name-versioning:true}")
    private boolean hazelcastClusterNameVersioning;

    @Autowired
    private Node node;

    @Bean
    public HazelcastInstance clusterHazelcastInstance() throws FileNotFoundException {
        // Force Hazelcast to use SLF4J before loading any HZ classes
        System.setProperty(ClusterProperty.LOGGING_TYPE.getName(), "slf4j");
        System.setProperty(ClusterProperty.SHUTDOWNHOOK_ENABLED.getName(), "false");
        /*
         * Hazelcast builds the trust store for the Kubernetes API CA with a hardcoded <code>PKCS12</code> default, which a BC-FIPS
         * "approved only" JVM does not provide. A value set by the operator (e.g. through <code>JAVA_OPTS</code>) is kept.
         */
        if (System.getProperty("hazelcast.restclient.ca.storetype") == null) {
            System.setProperty("hazelcast.restclient.ca.storetype", KeyStoreUtils.DEFAULT_KEYSTORE_TYPE);
        }

        Config config = fromFilePath(hazelcastConfigFilePath);
        if (!config.getClusterName().contains("cluster")) {
            config.setClusterName(config.getClusterName() + "-cluster-manager");
        }

        if (hazelcastClusterNameVersioning) {
            Version hzVersion = Version.of(BuildInfoProvider.getBuildInfo().getVersion());
            config.setClusterName(config.getClusterName() + "-hz" + hzVersion.getMajor() + hzVersion.getMinor());
        }

        config.setProperty(ClusterProperty.HEALTH_MONITORING_LEVEL.getName(), "OFF");
        config.setInstanceName(hazelcastInstanceName);

        MemberAttributeConfig memberAttributeConfig = new MemberAttributeConfig();
        memberAttributeConfig.setAttribute("gio_node_id", node.id());
        memberAttributeConfig.setAttribute("gio_node_hostname", node.hostname());
        config.setMemberAttributeConfig(memberAttributeConfig);
        boolean bindAddressFromProvider = ConfigAccessor.getActiveMemberNetworkConfig(config).getMemberAddressProviderConfig().isEnabled();
        if (!bindAddressFromProvider && new HazelcastProperties(config).getBoolean(ClusterProperty.SOCKET_SERVER_BIND_ANY)) {
            log.warn(CLUSTER_MEMBER_BIND_ANY_WARNING, hazelcastInstanceName, ClusterProperty.SOCKET_SERVER_BIND_ANY.getName());
        }

        return Hazelcast.newHazelcastInstance(config);
    }

    private Config fromFilePath(String filePath) throws FileNotFoundException {
        if (filePath.endsWith("xml")) {
            return new FileSystemXmlConfig(hazelcastConfigFilePath);
        } else if (filePath.endsWith("yaml") || filePath.endsWith("yml")) {
            return new FileSystemYamlConfig(hazelcastConfigFilePath);
        }

        throw new IllegalArgumentException("Only xml or yaml file supported for Hazelcast configuration");
    }
}
