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
package io.gravitee.node.opentelemetry.exporter;

import com.google.common.base.Strings;
import io.gravitee.node.opentelemetry.configuration.OpenTelemetryConfiguration;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.net.KeyCertOptions;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.TrustOptions;
import java.net.URI;
import java.util.function.Consumer;

/**
 * Applies the TLS and proxy settings of the exporters to an HTTP client.
 *
 * @author GraviteeSource Team
 */
record OTelHttpClientOptionsConsumer(OpenTelemetryConfiguration configuration, URI baseUri) implements Consumer<HttpClientOptions> {
    @Override
    public void accept(HttpClientOptions options) {
        if (OTelExporterUtil.isHttps(baseUri)) {
            configureSsl(options);
        }
        if (configuration.isProxyEnabled()) {
            configureProxyOptions(options);
        }
    }

    private void configureSsl(HttpClientOptions options) {
        options.setSsl(true).setUseAlpn(true);

        if (configuration.isTrustAll()) {
            options.setTrustAll(true).setVerifyHost(false);
        } else {
            options.setTrustAll(false).setVerifyHost(configuration.isVerifyHost());
        }

        OTelSslOptionsFactory sslOptionsFactory = new OTelSslOptionsFactory(configuration);

        KeyCertOptions keyCertOptions = sslOptionsFactory.buildKeyCertOptions();
        if (keyCertOptions != null) {
            options.setKeyCertOptions(keyCertOptions);
        }

        TrustOptions trustOptions = sslOptionsFactory.buildTrustOptions();
        if (trustOptions != null) {
            options.setTrustOptions(trustOptions);
        }
    }

    private void configureProxyOptions(HttpClientOptions options) {
        String proxyHost = configuration.getProxyHost();
        if (!Strings.isNullOrEmpty(proxyHost)) {
            ProxyOptions proxyOptions = new ProxyOptions().setHost(proxyHost);
            if (configuration.getProxyPort() != null) {
                proxyOptions.setPort(configuration.getProxyPort());
            }
            if (!Strings.isNullOrEmpty(configuration.getProxyUsername())) {
                proxyOptions.setUsername(configuration.getProxyUsername());
            }
            if (!Strings.isNullOrEmpty(configuration.getProxyPassword())) {
                proxyOptions.setPassword(configuration.getProxyPassword());
            }
            options.setProxyOptions(proxyOptions);
        } else if (configuration.isProxyUseSystemProxy()) {
            configureProxyOptionsFromJDKSysProps(options);
        }
    }

    private void configureProxyOptionsFromJDKSysProps(HttpClientOptions options) {
        String proxyHost = options.isSsl() ? System.getProperty("https.proxyHost", "none") : System.getProperty("http.proxyHost", "none");
        String proxyPortAsString = options.isSsl()
            ? System.getProperty("https.proxyPort", "443")
            : System.getProperty("http.proxyPort", "80");
        int proxyPort = Integer.parseInt(proxyPortAsString);

        if (!"none".equals(proxyHost)) {
            ProxyOptions proxyOptions = new ProxyOptions().setHost(proxyHost).setPort(proxyPort);
            String proxyUser = options.isSsl() ? System.getProperty("https.proxyUser") : System.getProperty("http.proxyUser");
            if (proxyUser != null && !proxyUser.isBlank()) {
                proxyOptions.setUsername(proxyUser);
            }
            String proxyPassword = options.isSsl() ? System.getProperty("https.proxyPassword") : System.getProperty("http.proxyPassword");
            if (proxyPassword != null && !proxyPassword.isBlank()) {
                proxyOptions.setPassword(proxyPassword);
            }
            options.setProxyOptions(proxyOptions);
        }
    }
}
