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

import io.gravitee.node.api.certificate.CRLLoader;
import io.gravitee.node.api.certificate.CRLLoaderOptions;
import io.gravitee.node.certificates.watch.FileChangeWatcher;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.cert.CRL;
import java.security.cert.CRLException;
import java.security.cert.CertificateFactory;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import javax.annotation.Nonnull;
import lombok.CustomLog;

/**
 * Abstract base class for file-based CRL loaders providing common functionality for watching and loading CRLs from the filesystem.
 * Subclasses must implement path validation, loading logic, and specify which directory and files are watched.
 *
 * @author Guillaume SALA (guillaume.sala at graviteesource.com)
 * @author GraviteeSource Team
 */
@CustomLog
public abstract class AbstractFileCRLLoader implements CRLLoader {

    protected final String id;
    protected final Path path;
    protected final boolean watch;
    protected volatile Consumer<List<CRL>> handler;
    private FileChangeWatcher.Registration watchRegistration;

    protected AbstractFileCRLLoader(String id, CRLLoaderOptions options, Path path) {
        this.id = id;
        this.path = path;
        this.watch = options.isWatch();
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public void start() {
        if (path == null) {
            log.warn("CRL path is null, skipping CRL loading");
            notifyHandler(Collections.emptyList());
            return;
        }

        log.debug("Initializing CRL loader [{}] for: {}, watch: {}", id, path, watch);
        Instant loadStartedAt = Instant.now();

        if (Files.exists(path) && validatePath()) {
            load();
        } else {
            log.warn("CRL path does not exist yet: {}, will watch for its creation", path);
            notifyHandler(Collections.emptyList());
        }

        if (watch) {
            watchRegistration = FileChangeWatcher.shared().watch(
                id,
                List.of(getWatchDirectory()),
                this::watchedFiles,
                loadStartedAt,
                this::reload
            );
        }
    }

    @Override
    public void stop() {
        if (watchRegistration != null) {
            watchRegistration.close();
            watchRegistration = null;
        }
    }

    @Override
    public void setEventHandler(@Nonnull Consumer<List<CRL>> handler) {
        this.handler = Objects.requireNonNull(handler);
    }

    protected abstract boolean validatePath();

    protected abstract void load();

    /**
     * Loads the CRLs again after a file change. Unlike {@link #load()}, a missing or unreadable CRL throws: the current
     * CRLs stay active and the reload is retried, instead of revocation being turned off.
     */
    protected abstract void reload() throws Exception;

    protected abstract Path getWatchDirectory();

    /**
     * @return the files the CRLs are loaded from. A change of what they resolve to triggers a reload.
     */
    protected abstract Collection<Path> watchedFiles();

    protected CRL loadSingleCRL(Path file) {
        try {
            return readCRL(file);
        } catch (Exception e) {
            log.debug("Unable to load CRL from file: {}, error: {}", file, e.getMessage());
            return null;
        }
    }

    protected CRL readCRL(Path file) throws IOException, GeneralSecurityException {
        try (InputStream in = Files.newInputStream(file)) {
            CRL crl = CertificateFactory.getInstance("X.509").generateCRL(in);
            if (crl == null) {
                throw new CRLException("No CRL found in " + file);
            }
            return crl;
        } catch (CRLException e) {
            throw new CRLException("Invalid CRL in " + file + ": " + e.getMessage(), e);
        }
    }

    protected void notifyHandler(List<CRL> crls) {
        if (handler != null) {
            handler.accept(crls);
        }
    }
}
