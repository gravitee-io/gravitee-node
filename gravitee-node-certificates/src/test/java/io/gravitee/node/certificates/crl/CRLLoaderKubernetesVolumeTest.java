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
package io.gravitee.node.certificates.crl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.gravitee.node.api.certificate.CRLLoader;
import io.gravitee.node.api.certificate.CRLLoaderOptions;
import io.gravitee.node.certificates.watch.K8sVolume;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CRL;
import java.security.cert.X509CRL;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CRLs mounted from a Kubernetes Secret or ConfigMap: an update swaps the {@code ..data} symlink and never writes the
 * configured file.
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class CRLLoaderKubernetesVolumeTest {

    @TempDir
    Path dir;

    private CRLLoader cut;
    private final List<List<CRL>> events = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        if (cut != null) {
            cut.stop();
        }
    }

    @Test
    void should_reload_crl_file_when_the_volume_is_updated() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "crl.pem", resource("/crls/crl-empty.pem"));
        cut = new FileCRLLoader(CRLLoaderOptions.builder().path(dir.resolve("crl.pem").toString()).watch(true).build());
        start();

        // When
        volume.update("crl.pem", resource("/crls/crl-with-revocations.pem"));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(revokedInLastEvent()).isPositive());
    }

    @Test
    void should_reload_crl_folder_when_the_volume_is_updated() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "crl.pem", resource("/crls/crl-empty.pem"));
        cut = new FolderCRLLoader(CRLLoaderOptions.builder().path(dir.toString()).watch(true).build());
        start();

        // When
        volume.update("crl.pem", resource("/crls/crl-with-revocations.pem"));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(revokedInLastEvent()).isPositive());
    }

    @Test
    void should_keep_the_current_crl_file_when_the_update_is_not_a_crl() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "crl.pem", resource("/crls/crl-with-revocations.pem"));
        cut = new FileCRLLoader(CRLLoaderOptions.builder().path(dir.resolve("crl.pem").toString()).watch(true).build());
        startWithRevocations();

        // When
        volume.update(Map.of("crl.pem", "not a CRL".getBytes()));

        // Then: revocation stays on
        assertNoReload();

        // When
        volume.update("crl.pem", resource("/crls/crl-empty.pem"));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                assertThat(events).hasSize(2);
                assertThat(revokedInLastEvent()).isZero();
            });
    }

    @Test
    void should_keep_the_current_crl_file_when_the_update_removes_it() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "crl.pem", resource("/crls/crl-with-revocations.pem"));
        cut = new FileCRLLoader(CRLLoaderOptions.builder().path(dir.resolve("crl.pem").toString()).watch(true).build());
        startWithRevocations();

        // When: the new volume content no longer holds crl.pem
        volume.update(Map.of("other.pem", "unrelated".getBytes()));

        // Then: revocation stays on
        assertNoReload();
    }

    @Test
    void should_keep_the_current_crl_folder_when_an_updated_file_is_not_a_crl() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "crl.pem", resource("/crls/crl-with-revocations.pem"));
        cut = new FolderCRLLoader(CRLLoaderOptions.builder().path(dir.toString()).watch(true).build());
        startWithRevocations();

        // When
        volume.update(Map.of("crl.pem", "not a CRL".getBytes()));

        // Then: revocation stays on
        assertNoReload();

        // When
        volume.update("crl.pem", resource("/crls/crl-empty.pem"));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                assertThat(events).hasSize(2);
                assertThat(revokedInLastEvent()).isZero();
            });
    }

    @Test
    void should_skip_a_file_that_is_not_a_crl_when_reloading_a_crl_folder() throws Exception {
        // Given: a CA certificate next to the CRL, skipped by the initial load
        K8sVolume volume = new K8sVolume(
            dir,
            Map.of("crl.pem", Files.readAllBytes(resource("/crls/crl-empty.pem")), "ca.crt", Files.readAllBytes(resource("/crls/ca.pem")))
        );
        cut = new FolderCRLLoader(CRLLoaderOptions.builder().path(dir.toString()).watch(true).build());
        start();

        // When
        volume.update(
            Map.of(
                "crl.pem",
                Files.readAllBytes(resource("/crls/crl-with-revocations.pem")),
                "ca.crt",
                Files.readAllBytes(resource("/crls/ca.pem"))
            )
        );

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(revokedInLastEvent()).isPositive());
    }

    @Test
    void should_clear_the_crls_when_the_crl_folder_is_emptied() throws Exception {
        // Given
        K8sVolume volume = K8sVolume.of(dir, "crl.pem", resource("/crls/crl-with-revocations.pem"));
        cut = new FolderCRLLoader(CRLLoaderOptions.builder().path(dir.toString()).watch(true).build());
        startWithRevocations();

        // When: deliberate, the folder no longer holds any file
        volume.update(Map.of());

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                assertThat(events).hasSize(2);
                assertThat(events.get(1)).isEmpty();
            });
    }

    private void start() {
        cut.setEventHandler(events::add);
        cut.start();
        assertThat(events).hasSize(1);
        assertThat(revokedInLastEvent()).isZero();
    }

    private void startWithRevocations() {
        cut.setEventHandler(events::add);
        cut.start();
        assertThat(events).hasSize(1);
        assertThat(revokedInLastEvent()).isPositive();
    }

    private void assertNoReload() {
        await()
            .during(3, TimeUnit.SECONDS)
            .atMost(4, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                assertThat(events).hasSize(1);
                assertThat(revokedInLastEvent()).isPositive();
            });
    }

    private int revokedInLastEvent() {
        return events
            .get(events.size() - 1)
            .stream()
            .map(X509CRL.class::cast)
            .mapToInt(crl -> crl.getRevokedCertificates() == null ? 0 : crl.getRevokedCertificates().size())
            .sum();
    }

    private Path resource(String name) throws Exception {
        return Path.of(getClass().getResource(name).toURI());
    }
}
