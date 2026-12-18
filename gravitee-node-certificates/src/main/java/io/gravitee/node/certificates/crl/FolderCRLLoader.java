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

import io.gravitee.node.api.certificate.CRLLoaderOptions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.cert.CRL;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;

/**
 * CRL loader that monitors a directory containing CRL files for changes. It loads all CRL files
 * from the directory and reloads them when any file in the directory changes.
 *
 * @author Guillaume SALA (guillaume.sala at graviteesource.com)
 * @author GraviteeSource Team
 */
@Slf4j
public class FolderCRLLoader extends AbstractFileCRLLoader {

    /** Files of the folder that held a CRL at the last successful load. */
    private volatile Set<Path> crlFiles = Set.of();

    public FolderCRLLoader(CRLLoaderOptions options) {
        super("folder-crl", options, Paths.get(options.getPath()));
    }

    @Override
    protected boolean validatePath() {
        if (Files.exists(path) && !Files.isDirectory(path)) {
            log.error("CRL path is not a directory: {}", path);
            notifyHandler(Collections.emptyList());
            return false;
        }
        return true;
    }

    @Override
    protected void load() {
        if (!Files.exists(path)) {
            log.warn("CRL directory does not exist: {}", path);
            notifyHandler(Collections.emptyList());
            return;
        }

        List<CRL> crls = loadFromDirectory();
        notifyHandler(crls);
    }

    @Override
    protected void reload() throws Exception {
        if (!Files.isDirectory(path)) {
            throw new NoSuchFileException(path.toString(), null, "CRL directory does not exist");
        }
        List<CRL> crls = new ArrayList<>();
        Set<Path> loadedFiles = new HashSet<>();
        try (Stream<Path> paths = Files.list(path)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                try {
                    crls.add(readCRL(file));
                    loadedFiles.add(file);
                } catch (IOException | GeneralSecurityException e) {
                    if (crlFiles.contains(file)) {
                        // A CRL that can no longer be read: keep the current CRLs rather than drop its revocations.
                        throw e;
                    }
                    log.warn("Skipping {} in the CRL folder, it is not a CRL: {}", file, e.getMessage());
                }
            }
        }
        log.info("CRL loader loaded {} CRL(s)", crls.size());
        crlFiles = Set.copyOf(loadedFiles);
        notifyHandler(crls);
    }

    @Override
    protected Path getWatchDirectory() {
        return path;
    }

    @Override
    protected Collection<Path> watchedFiles() {
        // Every file currently in the folder, so that an added or removed CRL is a change.
        try (Stream<Path> paths = Files.list(path)) {
            return paths.filter(Files::isRegularFile).toList();
        } catch (IOException e) {
            // The folder is missing or unreadable: no file, and its reappearance is a change.
            return List.of();
        }
    }

    private List<CRL> loadFromDirectory() {
        List<CRL> crls = new ArrayList<>();
        Set<Path> loadedFiles = new HashSet<>();

        try (Stream<Path> paths = Files.list(path)) {
            paths
                .filter(Files::isRegularFile)
                .forEach(file -> {
                    CRL crl = loadSingleCRL(file);
                    if (crl != null) {
                        crls.add(crl);
                        loadedFiles.add(file);
                    }
                });
            log.info("CRL loader loaded {} CRL(s)", crls.size());
            crlFiles = Set.copyOf(loadedFiles);
        } catch (IOException e) {
            log.error("CRL loader unable to list CRL files in directory: {}", path, e);
        }

        return crls;
    }
}
