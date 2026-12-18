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

import io.gravitee.common.util.KeyStoreUtils;
import io.gravitee.node.api.certificate.AbstractStoreLoaderOptions;
import io.gravitee.node.api.certificate.KeyStoreEvent;
import io.gravitee.node.api.certificate.KeyStoreProcessingException;
import io.gravitee.node.certificates.AbstractKeyStoreLoader;
import io.gravitee.node.certificates.watch.FileChangeWatcher;
import java.io.IOException;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.UnrecoverableEntryException;
import java.security.cert.CertificateException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import lombok.CustomLog;

/**
 * @author Benoit BORDIGONI (benoit.bordigoni at graviteesource.com)
 * @author GraviteeSource Team
 */
@CustomLog
public abstract class AbstractFileKeyStoreLoader<O extends AbstractStoreLoaderOptions> extends AbstractKeyStoreLoader<O> {

    private final List<Path> filesToWatch;
    private KeyStore keyStore;
    private FileChangeWatcher.Registration watchRegistration;

    protected record LoadResult(KeyStore keyStore, List<Path> paths) {}

    protected AbstractFileKeyStoreLoader(O options) {
        super(options);
        this.filesToWatch = new ArrayList<>();
    }

    public void start() {
        log.debug("Initializing file keystore certificates.");
        Instant loadStartedAt = Instant.now();
        load();
        if (options.isWatch()) {
            Collection<Path> directories = watchedDirectories();
            if (!directories.isEmpty()) {
                String name = getClass().getSimpleName() + " " + id();
                watchRegistration = FileChangeWatcher.shared().watch(name, directories, this::watchedFiles, loadStartedAt, this::reload);
            }
        }
    }

    public void stop() {
        if (watchRegistration != null) {
            watchRegistration.close();
            watchRegistration = null;
        }
    }

    final void load() {
        load(false);
    }

    private void reload() {
        load(true);
    }

    private void load(boolean reload) {
        if (
            options.getType().equalsIgnoreCase(CERTIFICATE_FORMAT_JKS) ||
            options.getType().equalsIgnoreCase(CERTIFICATE_FORMAT_PKCS12) ||
            options.getType().equalsIgnoreCase(CERTIFICATE_FORMAT_BCFKS)
        ) {
            if (options.getType().equalsIgnoreCase(CERTIFICATE_FORMAT_BCFKS)) {
                requireBouncyCastleProvider();
            }
            LoadResult loadResult = loadFromKeyStore();
            this.keyStore = loadResult.keyStore();
            setFilesToWatch(loadResult.paths());
        } else if (
            options.getType().equalsIgnoreCase(CERTIFICATE_FORMAT_PEM) || options.getType().equalsIgnoreCase(CERTIFICATE_FORMAT_PEM_FOLDER)
        ) {
            LoadResult loadResult = loadFromPems();
            if (reload) {
                requireEntries(loadResult);
            }
            this.keyStore = loadResult.keyStore();
            setFilesToWatch(loadResult.paths());
        }

        if (keyStore != null) {
            String loaderId = id();
            onEvent(new KeyStoreEvent.LoadEvent(loaderId, keyStore, getPassword()));
        }
    }

    /**
     * A PEM file being rewritten, or holding no certificate, loads into an empty keystore without error. Once running,
     * replacing the current keystore with an empty one would refuse every peer: count it as a failed reload instead.
     * A folder emptied of its files is deliberate, and loads an empty keystore.
     */
    private static void requireEntries(LoadResult loadResult) {
        if (loadResult.paths().isEmpty()) {
            return;
        }
        try {
            if (loadResult.keyStore() == null || loadResult.keyStore().size() == 0) {
                throw new KeyStoreProcessingException("No certificate found in " + loadResult.paths() + ", keeping the current keystore");
            }
        } catch (KeyStoreException e) {
            throw new KeyStoreProcessingException("Unable to read the reloaded keystore", e);
        }
    }

    /**
     * Loading several PEM files into one truststore accepts a file that holds no certificate: the CAs it held are silently
     * dropped. Name such files, so that a partial update is visible.
     */
    protected void warnFilesWithoutCertificate(List<Path> files) {
        for (Path file : files) {
            try {
                KeyStore single = KeyStoreUtils.initFromPemCertificateFiles(List.of(file.toString()), getPassword());
                if (single.size() == 0) {
                    log.warn("No certificate found in {}, it adds nothing to the truststore", file);
                }
            } catch (Exception e) {
                log.warn("Unable to read certificates from {}: {}", file, e.getMessage());
            }
        }
    }

    protected String getDefaultAlias() {
        return null;
    }

    protected abstract LoadResult loadFromPems();

    /**
     * BCFKS is only readable through a registered BouncyCastle provider — BCFIPS on the FIPS images, the
     * regular one otherwise. Nothing here registers one, so without this the JVM's generic
     * "BCFKS not found" ends up buried under an "unable to load keystore from path" and sends the operator
     * after a file that is perfectly fine.
     */
    private void requireBouncyCastleProvider() {
        try {
            KeyStore.getInstance(CERTIFICATE_FORMAT_BCFKS);
        } catch (KeyStoreException e) {
            throw new KeyStoreProcessingException(
                "Keystore type BCFKS needs a registered BouncyCastle provider, and this JVM has none. It is registered on the FIPS images; elsewhere the deployment has to add it.",
                e
            );
        }
    }

    protected LoadResult loadFromKeyStore() {
        if (options.getPaths() != null && !options.getPaths().isEmpty()) {
            log.info("loading keystore from locations: {}", options.getPaths());
            List<Path> paths = options.getPaths().stream().map(FileSystems.getDefault()::getPath).toList();
            final List<KeyStore> localKeyStores = paths
                .stream()
                .map(path -> KeyStoreUtils.initFromPath(options.getType(), path.toString(), getPassword()))
                .toList();
            final KeyStore loaded;
            if (paths.size() == 1) {
                loaded = KeyStoreUtils.initFromPath(options.getType(), paths.get(0).toString(), getPassword());
            } else {
                loaded = merge(localKeyStores);
            }
            return new LoadResult(loaded, paths);
        } else {
            throw new KeyStoreProcessingException(getKeyStoreLoadingErrorMessage());
        }
    }

    private KeyStore merge(List<KeyStore> localKeyStores) {
        try {
            char[] password = KeyStoreUtils.passwordToCharArray(getPassword());
            KeyStore.ProtectionParameter protection = new KeyStore.PasswordProtection(password);

            KeyStore result = KeyStore.getInstance(options.getType());
            result.load(null, password);
            for (KeyStore trustStore : localKeyStores) {
                for (String alias : Collections.list(trustStore.aliases())) {
                    if (result.containsAlias(alias)) {
                        throw new IllegalArgumentException("Alias '%s' exists is duplicate in loaded trust stores");
                    }
                    if (trustStore.isCertificateEntry(alias)) {
                        result.setEntry(alias, trustStore.getEntry(alias, null), null);
                    } else {
                        result.setEntry(alias, trustStore.getEntry(alias, protection), protection);
                    }
                }
            }
            return result;
        } catch (KeyStoreException | IOException | NoSuchAlgorithmException | CertificateException | UnrecoverableEntryException e) {
            throw new IllegalArgumentException("cannot merge truststores", e);
        }
    }

    protected abstract String getKeyStoreLoadingErrorMessage();

    /**
     * @return the directories whose events trigger a check of {@link #watchedFiles()}.
     */
    protected Collection<Path> watchedDirectories() {
        return filesToWatch.stream().map(Path::toAbsolutePath).map(Path::getParent).distinct().toList();
    }

    /**
     * @return the files the keystore is loaded from. A change of what they resolve to triggers a reload.
     */
    protected Collection<Path> watchedFiles() {
        return filesToWatch;
    }

    private void setFilesToWatch(List<Path> paths) {
        if (filesToWatch.isEmpty()) {
            filesToWatch.addAll(paths);
        }
    }
}
