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
package io.gravitee.node.certificates.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class FileChangeWatcherTest {

    private static final Duration SETTLE = Duration.ofMillis(100);
    private static final Duration MAX_DELAY = Duration.ofMillis(500);
    private static final Duration PERIODIC = Duration.ofSeconds(2);
    // Far beyond every deadline: unless a test builds its own watcher, only events can trigger a reload in time.
    private static final Duration NO_PERIODIC_CHECK = Duration.ofSeconds(30);
    private static final List<Duration> RETRIES = List.of(Duration.ofMillis(200), Duration.ofMillis(200));

    @TempDir
    Path dir;

    private FileChangeWatcher watcher;
    private final List<FileChangeWatcher.Registration> registrations = new ArrayList<>();
    private FileChangeWatcher.Registration registration;
    private final AtomicInteger reloads = new AtomicInteger();
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicBoolean failing = new AtomicBoolean();

    @BeforeEach
    void setUp() {
        watcher = new FileChangeWatcher("test-watcher", SETTLE, MAX_DELAY, NO_PERIODIC_CHECK, RETRIES);
    }

    @AfterEach
    void tearDown() {
        registrations.forEach(FileChangeWatcher.Registration::close);
    }

    private void watch(Path watchedDir, Path file) {
        watch(watchedDir, file, Instant.now());
    }

    private void watch(Path watchedDir, Path file, Instant loadStartedAt) {
        registration = watcher.watch(
            "test",
            List.of(watchedDir),
            () -> List.of(file),
            loadStartedAt,
            () -> {
                attempts.incrementAndGet();
                if (failing.get()) {
                    throw new IllegalStateException("invalid content");
                }
                reloads.incrementAndGet();
            }
        );
        registrations.add(registration);
    }

    private static void write(Path file, String content) throws Exception {
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    /** Content written well before the initial load, so that the load surely read it. */
    private static void writeBeforeLoad(Path file, String content) throws Exception {
        write(file, content);
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(Duration.ofMinutes(1))));
    }

    @Test
    void should_reload_when_file_is_written_in_place() throws Exception {
        // Given
        Path file = dir.resolve("tls.crt");
        writeBeforeLoad(file, "v1");
        watch(dir, file);

        // When
        write(file, "v2 changed");

        // Then
        await()
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(reloads).hasValue(1));
    }

    @Test
    void should_reload_when_kubernetes_swaps_the_data_symlink() throws Exception {
        // Given
        K8sVolume volume = new K8sVolume(dir, Map.of("tls.crt", "v1".getBytes(StandardCharsets.UTF_8)));
        watch(dir, dir.resolve("tls.crt"));

        // When
        volume.update(Map.of("tls.crt", "v2".getBytes(StandardCharsets.UTF_8)));

        // Then
        await()
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(reloads).hasValue(1));
    }

    @Test
    void should_not_reload_when_an_unrelated_file_changes() throws Exception {
        // Given
        Path file = dir.resolve("tls.crt");
        writeBeforeLoad(file, "v1");
        watch(dir, file);

        // When
        write(dir.resolve("other.txt"), "noise");

        // Then
        await()
            .during(1, TimeUnit.SECONDS)
            .atMost(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(attempts).hasValue(0));
    }

    @Test
    void should_reload_within_max_delay_when_another_file_is_written_continuously() throws Exception {
        // Given
        Path file = dir.resolve("tls.crt");
        writeBeforeLoad(file, "v1");
        watch(dir, file);
        AtomicBoolean writing = new AtomicBoolean(true);
        Thread noise = new Thread(() -> {
            int i = 0;
            while (writing.get()) {
                try {
                    write(dir.resolve("app.log"), "line " + i++);
                    Thread.sleep(20);
                } catch (Exception e) {
                    return;
                }
            }
        });
        noise.start();
        try {
            // When
            write(file, "v2 changed");

            // Then
            await()
                .atMost(3, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(reloads).hasValue(1));
        } finally {
            writing.set(false);
            noise.join();
        }
    }

    @Test
    void should_retry_a_failed_reload_without_a_new_change() throws Exception {
        // Given
        Path file = dir.resolve("tls.crt");
        writeBeforeLoad(file, "v1");
        watch(dir, file);
        failing.set(true);
        write(file, "partial");
        await()
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(attempts).hasPositiveValue());

        // When
        failing.set(false);

        // Then
        await()
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(reloads).hasValue(1));
    }

    @Test
    void should_stop_retrying_after_the_last_retry_and_reload_on_the_next_change() throws Exception {
        // Given
        Path file = dir.resolve("tls.crt");
        writeBeforeLoad(file, "v1");
        watch(dir, file);
        failing.set(true);

        // When
        write(file, "invalid");

        // Then: first attempt + one per retry delay, then nothing more
        await()
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(attempts).hasValue(1 + RETRIES.size()));
        await()
            .during(1, TimeUnit.SECONDS)
            .atMost(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(attempts).hasValue(1 + RETRIES.size()));
        assertThat(reloads).hasValue(0);

        // When
        failing.set(false);
        write(file, "valid");

        // Then
        await()
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(reloads).hasValue(1));
    }

    @Test
    void should_keep_watching_other_registrations_when_a_reload_throws_an_error() throws Exception {
        // Given
        Path broken = dir.resolve("broken.crt");
        writeBeforeLoad(broken, "v1");
        AtomicInteger brokenAttempts = new AtomicInteger();
        registrations.add(
            watcher.watch(
                "broken",
                List.of(dir),
                () -> List.of(broken),
                Instant.now(),
                () -> {
                    brokenAttempts.incrementAndGet();
                    throw new LinkageError("class not found while reloading");
                }
            )
        );
        Path file = dir.resolve("tls.crt");
        writeBeforeLoad(file, "v1");
        watch(dir, file);

        // When
        write(broken, "v2 changed");
        await()
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(brokenAttempts).hasPositiveValue());
        write(file, "v2 changed");

        // Then: the other registration still reloads, and the failing one is retried
        await()
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                assertThat(reloads).hasValue(1);
                assertThat(brokenAttempts).hasValue(1 + RETRIES.size());
            });
    }

    @Test
    void should_reload_when_a_file_changed_during_the_initial_load() throws Exception {
        // Given: the load started, then the file was written before the watch began
        Instant loadStartedAt = Instant.now().minusSeconds(5);
        Path file = dir.resolve("tls.crt");
        write(file, "v2 written during the load");

        // When
        watch(dir, file, loadStartedAt);

        // Then
        await()
            .atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(reloads).hasValue(1));
    }

    @Test
    void should_detect_a_change_without_event_on_the_periodic_check() throws Exception {
        // Given
        Path file = dir.resolve("tls.crt");
        writeBeforeLoad(file, "v1");
        Path quietDir = Files.createDirectory(dir.resolve("quiet"));
        // Listen to a directory where nothing happens: only the periodic check can see the change.
        watcher = new FileChangeWatcher("test-watcher", SETTLE, MAX_DELAY, PERIODIC, RETRIES);
        watch(quietDir, file);

        // When
        write(file, "v2 changed");

        // Then
        await()
            .atMost(PERIODIC.plusSeconds(3))
            .untilAsserted(() -> assertThat(reloads).hasValue(1));
    }

    @Test
    void should_watch_a_directory_created_after_the_registration() throws Exception {
        // Given: the directory does not exist yet, then appears and is registered by a periodic check. The periodic check is
        // much longer than the 2 s polling of the JDK watch service on macOS, so that only an event can meet the deadline.
        Duration periodic = Duration.ofSeconds(6);
        watcher = new FileChangeWatcher("test-watcher", SETTLE, MAX_DELAY, periodic, RETRIES);
        Path missingDir = dir.resolve("certs");
        Path file = missingDir.resolve("tls.crt");
        watch(missingDir, file);
        Files.createDirectory(missingDir);
        Thread.sleep(periodic.plusMillis(500).toMillis());

        // When
        write(file, "v1");

        // Then: seen through its events, well before the next periodic check
        await()
            .atMost(4, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(reloads).hasValue(1));
    }

    @Test
    void should_not_reload_after_close() throws Exception {
        // Given
        Path file = dir.resolve("tls.crt");
        writeBeforeLoad(file, "v1");
        watch(dir, file);
        registration.close();

        // When
        write(file, "v2 changed");

        // Then
        await()
            .during(1, TimeUnit.SECONDS)
            .atMost(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(attempts).hasValue(0));
    }
}
