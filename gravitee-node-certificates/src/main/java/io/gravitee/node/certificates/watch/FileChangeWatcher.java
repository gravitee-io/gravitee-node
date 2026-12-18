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

import com.sun.nio.file.SensitivityWatchEventModifier;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import lombok.CustomLog;

/**
 * Watches files and reloads their consumer when what they resolve to changes.
 *
 * <p>Directory events only trigger a check: a reload happens when the {@link Fingerprint} of the watched files (real path,
 * size, modification time) differs from the one last loaded. This covers in-place writes as well as the Kubernetes
 * volume update, which swaps the {@code ..data} symlink and never touches the watched files themselves. A periodic check
 * covers file systems that raise no events.
 *
 * <p>A failed reload is retried a few times, then the watcher waits for the files to change again. It never stops
 * because of a failure. All registrations share one {@link WatchService} and one thread.
 */
@CustomLog
public final class FileChangeWatcher {

    static final Duration DEFAULT_SETTLE_DELAY = Duration.ofMillis(300);
    static final Duration DEFAULT_MAX_DELAY = Duration.ofSeconds(2);
    static final Duration DEFAULT_PERIODIC_CHECK = Duration.ofSeconds(60);
    static final List<Duration> DEFAULT_RETRY_DELAYS = List.of(
        Duration.ofSeconds(1),
        Duration.ofSeconds(2),
        Duration.ofSeconds(4),
        Duration.ofSeconds(8)
    );

    private static final long TICK_MS = 200;
    /** File systems and kernels may stamp a write slightly before the clock read just before it, or round it down. */
    private static final long MODIFICATION_TIME_MARGIN_NANOS = Duration.ofSeconds(1).toNanos();
    private static final WatchEvent.Kind<?>[] EVENT_KINDS = {
        StandardWatchEventKinds.ENTRY_CREATE,
        StandardWatchEventKinds.ENTRY_MODIFY,
        StandardWatchEventKinds.ENTRY_DELETE,
    };

    private static final class SharedHolder {

        private static final FileChangeWatcher INSTANCE = new FileChangeWatcher(
            "gio.file-change-watcher",
            DEFAULT_SETTLE_DELAY,
            DEFAULT_MAX_DELAY,
            DEFAULT_PERIODIC_CHECK,
            DEFAULT_RETRY_DELAYS
        );
    }

    /**
     * Action run when the watched files changed. Throwing means the new content could not be loaded: the current one must
     * stay in use, and the action will be retried.
     */
    @FunctionalInterface
    public interface ReloadAction {
        void reload() throws Exception;
    }

    private final String threadName;
    private final long settleDelayNanos;
    private final long maxDelayNanos;
    private final long periodicCheckNanos;
    private final List<Duration> retryDelays;

    private final List<Registration> registrations = new CopyOnWriteArrayList<>();
    private final Map<Path, WatchKey> keys = new HashMap<>();
    private final Set<Path> unwatchableDirectories = new HashSet<>();
    private WatchService watchService;
    private Thread thread;

    FileChangeWatcher(String threadName, Duration settleDelay, Duration maxDelay, Duration periodicCheck, List<Duration> retryDelays) {
        this.threadName = threadName;
        this.settleDelayNanos = settleDelay.toNanos();
        this.maxDelayNanos = maxDelay.toNanos();
        this.periodicCheckNanos = periodicCheck.toNanos();
        this.retryDelays = List.copyOf(retryDelays);
    }

    /**
     * @return the watcher shared by every loader of the node.
     */
    public static FileChangeWatcher shared() {
        return SharedHolder.INSTANCE;
    }

    /**
     * Starts watching, right after the initial load. The fingerprint of the files taken now is considered loaded, unless a
     * file was modified after {@code loadStartedAt}: the initial load may then have read the previous content, and a reload
     * is scheduled.
     *
     * @param name name used in the logs
     * @param directories directories to listen to, usually the parents of the files
     * @param files supplier of the files to fingerprint, called on each check (a folder loader lists its folder)
     * @param loadStartedAt when the initial load started
     * @param action reload to run when the fingerprint changes
     * @return the registration, to close when the consumer stops
     */
    public Registration watch(
        String name,
        Collection<Path> directories,
        Supplier<Collection<Path>> files,
        Instant loadStartedAt,
        ReloadAction action
    ) {
        Registration registration = new Registration(
            name,
            Set.copyOf(directories.stream().map(Path::toAbsolutePath).map(Path::normalize).toList()),
            files,
            action
        );
        Fingerprint current = registration.fingerprint();
        long now = System.nanoTime();
        registration.lastCheckAt = now;
        if (current.modifiedSince(toEpochNanos(loadStartedAt) - MODIFICATION_TIME_MARGIN_NANOS)) {
            log.debug("Files of [{}] may have changed during their initial load, scheduling a reload", name);
            registration.onEvent(now);
        } else {
            registration.loaded = current;
        }

        synchronized (this) {
            ensureStarted();
            registrations.add(registration);
            registration.directories.forEach(this::registerDirectory);
        }
        log.info("Watching files of [{}] in {}", name, registration.directories);
        return registration;
    }

    private static long toEpochNanos(Instant instant) {
        return TimeUnit.SECONDS.toNanos(instant.getEpochSecond()) + instant.getNano();
    }

    private void ensureStarted() {
        if (thread != null) {
            return;
        }
        try {
            watchService = FileSystems.getDefault().newWatchService();
        } catch (IOException e) {
            log.warn("Unable to create a file watch service, files will only be checked every {} s", periodicCheckSeconds(), e);
        }
        thread = new Thread(this::run, threadName);
        thread.setDaemon(true);
        thread.start();
    }

    /** Must be called while holding the lock. */
    private void registerDirectory(Path directory) {
        if (watchService == null || keys.containsKey(directory)) {
            return;
        }
        try {
            keys.put(directory, directory.register(watchService, EVENT_KINDS, SensitivityWatchEventModifier.HIGH));
            if (unwatchableDirectories.remove(directory)) {
                log.info("Watching directory {}", directory);
            }
        } catch (IOException | RuntimeException e) {
            // Retried on each periodic check: warn once per directory.
            if (unwatchableDirectories.add(directory)) {
                log.warn(
                    "Unable to watch directory {}, it will be checked every {} s: {}",
                    directory,
                    periodicCheckSeconds(),
                    e.getMessage()
                );
            } else {
                log.debug("Still unable to watch directory {}: {}", directory, e.getMessage());
            }
        }
    }

    private synchronized void unregister(Registration registration) {
        registrations.remove(registration);
        for (Path directory : registration.directories) {
            boolean stillUsed = registrations.stream().anyMatch(r -> r.directories.contains(directory));
            if (!stillUsed) {
                unwatchableDirectories.remove(directory);
                WatchKey key = keys.remove(directory);
                if (key != null) {
                    key.cancel();
                }
            }
        }
    }

    private void run() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (watchService != null) {
                    WatchKey key = watchService.poll(TICK_MS, TimeUnit.MILLISECONDS);
                    while (key != null) {
                        onEvents(key);
                        key = watchService.poll();
                    }
                } else {
                    Thread.sleep(TICK_MS);
                }
                long now = System.nanoTime();
                for (Registration registration : registrations) {
                    tick(registration, now);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                log.warn("Unexpected error while watching files", t);
            }
        }
    }

    private static void tick(Registration registration, long now) {
        // One registration must never stop the watch of the others.
        try {
            registration.tick(now);
        } catch (Throwable t) {
            log.warn("Unexpected error while checking the files of [{}]", registration.name, t);
        }
    }

    private void onEvents(WatchKey key) {
        // Any event, OVERFLOW included, only marks the registrations as needing a check.
        key.pollEvents();
        Path directory = (Path) key.watchable();
        long now = System.nanoTime();
        registrations
            .stream()
            .filter(r -> r.directories.contains(directory))
            .forEach(r -> r.onEvent(now));
        if (!key.reset()) {
            synchronized (this) {
                keys.remove(directory, key);
            }
        }
    }

    private void retryMissingDirectories(Registration registration) {
        synchronized (this) {
            if (registrations.contains(registration)) {
                registration.directories.forEach(this::registerDirectory);
            }
        }
    }

    private long periodicCheckSeconds() {
        return TimeUnit.NANOSECONDS.toSeconds(periodicCheckNanos);
    }

    /**
     * A watched set of files. Its state is only read and written by the watcher thread, after creation.
     */
    public final class Registration implements AutoCloseable {

        private final String name;
        private final Set<Path> directories;
        private final Supplier<Collection<Path>> files;
        private final ReloadAction action;

        private Fingerprint loaded;
        private Fingerprint failed;
        private int failures;
        private long nextRetryAt = -1;
        private long firstEventAt = -1;
        private long lastEventAt = -1;
        private long lastCheckAt;
        private volatile boolean closed;

        private Registration(String name, Set<Path> directories, Supplier<Collection<Path>> files, ReloadAction action) {
            this.name = name;
            this.directories = directories;
            this.files = files;
            this.action = Objects.requireNonNull(action);
        }

        private Fingerprint fingerprint() {
            return Fingerprint.of(new LinkedHashSet<>(files.get()));
        }

        private void onEvent(long now) {
            if (firstEventAt < 0) {
                firstEventAt = now;
            }
            lastEventAt = now;
        }

        private void tick(long now) {
            if (closed) {
                return;
            }
            boolean eventDue = firstEventAt >= 0 && (now - lastEventAt >= settleDelayNanos || now - firstEventAt >= maxDelayNanos);
            boolean retryDue = nextRetryAt >= 0 && now >= nextRetryAt;
            boolean periodicDue = now - lastCheckAt >= periodicCheckNanos;
            if (!eventDue && !retryDue && !periodicDue) {
                return;
            }
            if (periodicDue) {
                retryMissingDirectories(this);
            }
            firstEventAt = -1;
            lastEventAt = -1;
            lastCheckAt = now;
            check(now, retryDue);
        }

        private void check(long now, boolean retryDue) {
            Fingerprint current;
            try {
                current = fingerprint();
            } catch (RuntimeException e) {
                log.warn("Unable to check the files of [{}]: {}", name, e.getMessage());
                return;
            }

            if (current.equals(loaded)) {
                // Back to what is loaded: nothing to do, and any pending retry is moot.
                failed = null;
                failures = 0;
                nextRetryAt = -1;
                return;
            }
            if (current.equals(failed) && !retryDue) {
                // Already failed on this content: wait for the scheduled retry, or for the files to change again.
                return;
            }
            if (!current.equals(failed)) {
                failures = 0;
            }

            try {
                action.reload();
                log.info("Reloaded [{}] after a file change: {}", name, current);
                loaded = current;
                failed = null;
                failures = 0;
                nextRetryAt = -1;
            } catch (Throwable t) {
                onFailure(now, current, t);
            }
        }

        private void onFailure(long now, Fingerprint current, Throwable e) {
            failed = current;
            failures++;
            if (failures <= retryDelays.size()) {
                Duration delay = retryDelays.get(failures - 1);
                nextRetryAt = now + delay.toNanos();
                if (failures == 1) {
                    log.warn("Unable to reload [{}] after a file change, retrying in {} ms: {}", name, delay.toMillis(), e.getMessage());
                } else {
                    log.debug("Retry {} to reload [{}] failed: {}", failures - 1, name, e.getMessage());
                }
            } else {
                nextRetryAt = -1;
                log.error(
                    "Unable to reload [{}] after {} attempts, keeping the content loaded before until the files change again",
                    name,
                    failures,
                    e
                );
            }
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                unregister(this);
            }
        }
    }
}
