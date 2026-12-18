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
package io.gravitee.node.license;

import static io.gravitee.node.api.license.License.REFERENCE_ID_PLATFORM;
import static io.gravitee.node.api.license.License.REFERENCE_TYPE_PLATFORM;
import static io.gravitee.node.license.DefaultLicenseFetcher.GRAVITEE_LICENSE_PROPERTY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.gravitee.node.api.configuration.Configuration;
import io.gravitee.node.api.license.InvalidLicenseException;
import io.gravitee.node.api.license.License;
import io.gravitee.node.api.license.LicenseFactory;
import io.gravitee.node.api.license.LicenseManager;
import io.gravitee.node.management.http.endpoint.ManagementEndpointManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class DefaultLicenseFetcherWatchTest {

    @TempDir
    Path dir;

    private LicenseFactory factory;
    private DefaultLicenseFetcher cut;
    private final Map<String, License> licenses = new ConcurrentHashMap<>();
    private final List<License> received = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        factory = mock(LicenseFactory.class);
        when(factory.create(eq(REFERENCE_TYPE_PLATFORM), eq(REFERENCE_ID_PLATFORM), any(byte[].class))).thenAnswer(invocation -> {
            String content = new String((byte[]) invocation.getArgument(2), StandardCharsets.UTF_8);
            if (content.startsWith("invalid")) {
                throw new InvalidLicenseException("invalid license");
            }
            return licenses.computeIfAbsent(content, c -> mock(License.class));
        });
        cut = new DefaultLicenseFetcher(mock(Configuration.class), factory);
    }

    @AfterEach
    void tearDown() {
        cut.stopWatch();
        System.clearProperty(GRAVITEE_LICENSE_PROPERTY);
    }

    @Test
    void should_reload_license_written_in_place() throws Exception {
        // Given
        Path file = dir.resolve("license.key");
        writeBeforeStart(file, "license-1");
        startWatch(file);

        // When
        Files.writeString(file, "license-2 renewed");

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(received).containsExactly(license("license-2 renewed")));
    }

    @Test
    void should_reload_license_when_the_kubernetes_volume_is_updated() throws Exception {
        // Given
        writeGeneration("..2026_12_17_10_00_00.0", "license-1");
        Files.setLastModifiedTime(dir.resolve("..2026_12_17_10_00_00.0/license.key"), aMinuteAgo());
        Files.createSymbolicLink(dir.resolve("..data"), Path.of("..2026_12_17_10_00_00.0"));
        Files.createSymbolicLink(dir.resolve("license.key"), Path.of("..data/license.key"));
        startWatch(dir.resolve("license.key"));

        // When: kubelet update: new timestamped directory, ..data_tmp renamed over ..data, old directory removed
        writeGeneration("..2026_12_17_10_00_00.1", "license-2");
        Files.createSymbolicLink(dir.resolve("..data_tmp"), Path.of("..2026_12_17_10_00_00.1"));
        Files.move(dir.resolve("..data_tmp"), dir.resolve("..data"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        Files.delete(dir.resolve("..2026_12_17_10_00_00.0/license.key"));
        Files.delete(dir.resolve("..2026_12_17_10_00_00.0"));

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(received).containsExactly(license("license-2")));
    }

    @Test
    void should_keep_watching_after_an_invalid_license() throws Exception {
        // Given
        Path file = dir.resolve("license.key");
        writeBeforeStart(file, "license-1");
        startWatch(file);

        // When
        Files.writeString(file, "invalid license");

        // Then
        await()
            .during(2, TimeUnit.SECONDS)
            .atMost(3, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(received).isEmpty());

        // When
        Files.writeString(file, "license-2");

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(received).containsExactly(license("license-2")));
    }

    @Test
    void should_keep_the_current_license_while_the_file_cannot_be_read() throws Exception {
        // Given
        Path file = dir.resolve("license.key");
        writeBeforeStart(file, "license-1");
        startWatch(file);

        // When: the path exists but cannot be read as a file
        Files.delete(file);
        Files.createDirectory(file);

        // Then: no license is reported, neither a missing one
        await()
            .during(2, TimeUnit.SECONDS)
            .atMost(3, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(received).isEmpty());

        // When
        Files.delete(file);
        Files.writeString(file, "license-2");

        // Then
        await()
            .atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(received).containsExactly(license("license-2")));
    }

    @Test
    void should_keep_the_node_running_with_its_license_when_a_reload_fails() throws Exception {
        // Given
        Path file = dir.resolve("license.key");
        writeBeforeStart(file, "license-1");
        System.setProperty(GRAVITEE_LICENSE_PROPERTY, file.toString());
        LicenseManager licenseManager = mock(LicenseManager.class);
        LicenseLoaderService service = spy(new LicenseLoaderService(licenseManager, cut, mock(ManagementEndpointManager.class)));
        doNothing().when(service).stopNode();
        service.doStart();
        License license1 = license("license-1");
        verify(licenseManager).registerPlatformLicense(same(license1));

        try {
            // When
            Files.writeString(file, "invalid license");

            // Then
            await()
                .atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() ->
                    verify(factory, times(2)).create(eq(REFERENCE_TYPE_PLATFORM), eq(REFERENCE_ID_PLATFORM), any(byte[].class))
                );
            await()
                .during(2, TimeUnit.SECONDS)
                .atMost(3, TimeUnit.SECONDS)
                .untilAsserted(() -> {
                    verify(service, never()).stopNode();
                    verify(licenseManager, times(1)).registerPlatformLicense(any());
                });

            // When
            Files.writeString(file, "license-2");

            // Then
            await()
                .atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> verify(licenseManager).registerPlatformLicense(same(license("license-2"))));
            verify(service, never()).stopNode();
        } finally {
            service.doStop();
        }
    }

    private void startWatch(Path file) throws Exception {
        System.setProperty(GRAVITEE_LICENSE_PROPERTY, file.toString());
        // As the LicenseLoaderService does: the initial fetch, then the watch
        assertThat(cut.fetch()).isNotNull();
        cut.startWatch(received::add);
    }

    private static void writeBeforeStart(Path file, String content) throws Exception {
        Files.writeString(file, content);
        Files.setLastModifiedTime(file, aMinuteAgo());
    }

    private static FileTime aMinuteAgo() {
        return FileTime.from(Instant.now().minus(Duration.ofMinutes(1)));
    }

    private void writeGeneration(String generation, String content) throws Exception {
        Files.createDirectory(dir.resolve(generation));
        Files.writeString(dir.resolve(generation).resolve("license.key"), content);
    }

    private License license(String content) {
        return licenses.get(content);
    }
}
