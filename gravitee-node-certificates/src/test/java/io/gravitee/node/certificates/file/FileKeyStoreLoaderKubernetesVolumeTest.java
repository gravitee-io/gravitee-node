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
package io.gravitee.node.certificates.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.gravitee.common.util.KeyStoreUtils;
import io.gravitee.node.api.certificate.CertificateOptions;
import io.gravitee.node.api.certificate.KeyStoreEvent;
import io.gravitee.node.api.certificate.KeyStoreLoader;
import io.gravitee.node.api.certificate.KeyStoreLoaderOptions;
import io.gravitee.node.api.certificate.TrustStoreLoaderOptions;
import io.gravitee.node.certificates.watch.K8sVolume;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/**
 * Keystores and truststores mounted from a Kubernetes Secret or ConfigMap: an update swaps the {@code ..data} symlink
 * and never writes the configured files.
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class FileKeyStoreLoaderKubernetesVolumeTest {

    @TempDir
    Path dir;

    private KeyStoreLoader cut;
    private final List<KeyStoreEvent> events = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        if (cut != null) {
            cut.stop();
        }
    }

    @Test
    void should_reload_pem_keystore_when_the_volume_is_updated() throws Exception {
        // Given
        K8sVolume volume = new K8sVolume(
            dir,
            Map.of("tls.crt", bytes("/keystores/localhost.cer"), "tls.key", bytes("/keystores/localhost.key"))
        );
        cut =
            new FileKeyStoreLoader(
                KeyStoreLoaderOptions
                    .builder()
                    .type(KeyStoreLoader.CERTIFICATE_FORMAT_PEM)
                    .certificates(List.of(new CertificateOptions(dir.resolve("tls.crt").toString(), dir.resolve("tls.key").toString())))
                    .password("secret")
                    .watch(true)
                    .build()
            );
        start();
        assertThat(onlyCertificate(lastKeyStore())).isEqualTo(certificate("/keystores/localhost.cer"));

        // When
        volume.update(Map.of("tls.crt", bytes("/keystores/localhost2.cer"), "tls.key", bytes("/keystores/localhost2.key")));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(onlyCertificate(lastKeyStore())).isEqualTo(certificate("/keystores/localhost2.cer")));
    }

    @Test
    void should_reload_pkcs12_keystore_when_the_volume_is_updated() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "keystore.p12", resource("/keystores/localhost.p12"));
        cut =
            new FileKeyStoreLoader(
                KeyStoreLoaderOptions
                    .builder()
                    .type(KeyStoreLoader.CERTIFICATE_FORMAT_PKCS12)
                    .paths(List.of(dir.resolve("keystore.p12").toString()))
                    .password("secret")
                    .watch(true)
                    .build()
            );
        start();
        assertThat(KeyStoreUtils.getDefaultAlias(lastKeyStore())).isEqualTo("localhost");

        // When
        volume.update("keystore.p12", resource("/keystores/localhost2.p12"));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(KeyStoreUtils.getDefaultAlias(lastKeyStore())).isEqualTo("localhost2"));
    }

    @Test
    void should_reload_pem_truststore_when_the_volume_is_updated() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "ca.crt", resource("/truststores/client1.crt"));
        cut =
            new FileTrustStoreLoader(
                TrustStoreLoaderOptions
                    .builder()
                    .type(KeyStoreLoader.CERTIFICATE_FORMAT_PEM)
                    .paths(List.of(dir.resolve("ca.crt").toString()))
                    .watch(true)
                    .build()
            );
        start();
        assertThat(onlyCertificate(lastKeyStore())).isEqualTo(certificate("/truststores/client1.crt"));

        // When
        volume.update("ca.crt", resource("/truststores/client2.crt"));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(onlyCertificate(lastKeyStore())).isEqualTo(certificate("/truststores/client2.crt")));
    }

    @Test
    void should_reload_pem_folder_truststore_when_the_volume_is_updated() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "ca.crt", resource("/truststores/client1.crt"));
        cut =
            new FolderTrustStoreLoader(
                TrustStoreLoaderOptions
                    .builder()
                    .type(KeyStoreLoader.CERTIFICATE_FORMAT_PEM_FOLDER)
                    .paths(List.of(dir.toString()))
                    .watch(true)
                    .build()
            );
        start();
        assertThat(onlyCertificate(lastKeyStore())).isEqualTo(certificate("/truststores/client1.crt"));

        // When
        volume.update("ca.crt", resource("/truststores/client2.crt"));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(onlyCertificate(lastKeyStore())).isEqualTo(certificate("/truststores/client2.crt")));
    }

    @Test
    void should_keep_the_current_keystore_when_the_update_is_invalid() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "keystore.p12", resource("/keystores/localhost.p12"));
        cut =
            new FileKeyStoreLoader(
                KeyStoreLoaderOptions
                    .builder()
                    .type(KeyStoreLoader.CERTIFICATE_FORMAT_PKCS12)
                    .paths(List.of(dir.resolve("keystore.p12").toString()))
                    .password("secret")
                    .watch(true)
                    .build()
            );
        start();

        // When
        volume.update(Map.of("keystore.p12", "not a keystore".getBytes()));

        // Then
        await().during(3, TimeUnit.SECONDS).atMost(4, TimeUnit.SECONDS).untilAsserted(() -> assertThat(events).hasSize(1));

        // When
        volume.update("keystore.p12", resource("/keystores/localhost2.p12"));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(KeyStoreUtils.getDefaultAlias(lastKeyStore())).isEqualTo("localhost2"));
    }

    @Test
    void should_keep_the_current_truststore_when_the_update_holds_no_certificate() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "ca.crt", resource("/truststores/client1.crt"));
        cut =
            new FileTrustStoreLoader(
                TrustStoreLoaderOptions
                    .builder()
                    .type(KeyStoreLoader.CERTIFICATE_FORMAT_PEM)
                    .paths(List.of(dir.resolve("ca.crt").toString()))
                    .watch(true)
                    .build()
            );
        start();

        // When
        volume.update(Map.of("ca.crt", "no certificate in here".getBytes()));

        // Then
        await().during(3, TimeUnit.SECONDS).atMost(4, TimeUnit.SECONDS).untilAsserted(() -> assertThat(events).hasSize(1));

        // When
        volume.update("ca.crt", resource("/truststores/client2.crt"));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(onlyCertificate(lastKeyStore())).isEqualTo(certificate("/truststores/client2.crt")));
    }

    @Test
    void should_load_an_empty_truststore_when_the_folder_is_emptied() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "ca.crt", resource("/truststores/client1.crt"));
        cut =
            new FolderTrustStoreLoader(
                TrustStoreLoaderOptions
                    .builder()
                    .type(KeyStoreLoader.CERTIFICATE_FORMAT_PEM_FOLDER)
                    .paths(List.of(dir.toString()))
                    .watch(true)
                    .build()
            );
        start();

        // When: deliberate, the folder no longer holds any file
        volume.update(Map.of());

        // Then: the withdrawn CA is no longer trusted
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                assertThat(events).hasSize(2);
                assertThat(lastKeyStore().size()).isZero();
            });
    }

    @Test
    void should_name_a_pem_file_without_certificate_when_reloading_several_files() throws Exception {
        // Given
        K8sVolume volume = new K8sVolume(
            dir,
            Map.of("ca1.crt", bytes("/truststores/client1.crt"), "ca2.crt", bytes("/truststores/client2.crt"))
        );
        cut =
            new FileTrustStoreLoader(
                TrustStoreLoaderOptions
                    .builder()
                    .type(KeyStoreLoader.CERTIFICATE_FORMAT_PEM)
                    .paths(List.of(dir.resolve("ca1.crt").toString(), dir.resolve("ca2.crt").toString()))
                    .watch(true)
                    .build()
            );
        start();
        assertThat(lastKeyStore().size()).isEqualTo(2);
        Logger logger = (Logger) LoggerFactory.getLogger(AbstractFileKeyStoreLoader.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);

        try {
            // When
            volume.update(Map.of("ca1.crt", bytes("/truststores/client1.crt"), "ca2.crt", "no certificate in here".getBytes()));

            // Then: the reload keeps the other CA, and names the file that holds none
            await()
                .atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> {
                    assertThat(lastKeyStore().size()).isEqualTo(1);
                    assertThat(logs.list)
                        .anySatisfy(event -> {
                            assertThat(event.getLevel()).isEqualTo(Level.WARN);
                            assertThat(event.getFormattedMessage()).contains("No certificate found in").contains("ca2.crt");
                        });
                });
        } finally {
            logger.detachAppender(logs);
        }
    }

    private void start() {
        cut.setEventHandler(events::add);
        cut.start();
        assertThat(events).hasSize(1);
    }

    private KeyStore lastKeyStore() {
        return ((KeyStoreEvent.LoadEvent) events.get(events.size() - 1)).keyStore();
    }

    private static Certificate onlyCertificate(KeyStore keyStore) throws Exception {
        List<String> aliases = Collections.list(keyStore.aliases());
        assertThat(aliases).hasSize(1);
        return keyStore.getCertificate(aliases.get(0));
    }

    private Certificate certificate(String resource) throws Exception {
        try (InputStream in = Files.newInputStream(resource(resource))) {
            return CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    private byte[] bytes(String resource) throws Exception {
        return Files.readAllBytes(resource(resource));
    }

    private Path resource(String name) throws Exception {
        return Path.of(getClass().getResource(name).toURI());
    }
}
