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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * A directory laid out and updated the way the kubelet updates a mounted Secret or ConfigMap (AtomicWriter): the files
 * are symlinks to {@code ..data/<name>}, {@code ..data} is a symlink to a timestamped directory, and an update writes a
 * new timestamped directory, points {@code ..data_tmp} to it, renames {@code ..data_tmp} over {@code ..data}, links the
 * new names, unlinks the names that are gone and deletes the previous directory. The visible files are never written.
 *
 * <p>The initial content is dated a minute back, as mounted before the node starts.
 */
public class K8sVolume {

    private final Path dir;
    private Path current;
    private Set<String> names;
    private int generation;

    public K8sVolume(Path dir, Map<String, byte[]> files) throws IOException {
        this.dir = dir;
        this.current = writeGeneration(files);
        this.names = Set.copyOf(files.keySet());
        FileTime mountedAt = FileTime.from(Instant.now().minus(Duration.ofMinutes(1)));
        for (String name : files.keySet()) {
            Files.setLastModifiedTime(current.resolve(name), mountedAt);
        }
        Files.createSymbolicLink(dir.resolve("..data"), current.getFileName());
        for (String name : files.keySet()) {
            Files.createSymbolicLink(dir.resolve(name), Path.of("..data").resolve(name));
        }
    }

    public static K8sVolume of(Path dir, String name, Path content) throws IOException {
        return new K8sVolume(dir, Map.of(name, Files.readAllBytes(content)));
    }

    public void update(String name, Path content) throws IOException {
        update(Map.of(name, Files.readAllBytes(content)));
    }

    public void update(Map<String, byte[]> files) throws IOException {
        Path previous = current;
        current = writeGeneration(files);
        Path tmp = dir.resolve("..data_tmp");
        Files.createSymbolicLink(tmp, current.getFileName());
        Files.move(tmp, dir.resolve("..data"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        for (String name : files.keySet()) {
            if (!names.contains(name)) {
                Files.createSymbolicLink(dir.resolve(name), Path.of("..data").resolve(name));
            }
        }
        for (String name : names) {
            if (!files.containsKey(name)) {
                Files.delete(dir.resolve(name));
            }
        }
        names = Set.copyOf(files.keySet());
        try (Stream<Path> paths = Files.walk(previous)) {
            paths
                .sorted(Comparator.reverseOrder())
                .forEach(p -> {
                    try {
                        Files.delete(p);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
        }
    }

    private Path writeGeneration(Map<String, byte[]> files) throws IOException {
        Path generationDir = dir.resolve("..2026_12_17_10_00_00." + (generation++));
        Files.createDirectory(generationDir);
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            Files.write(generationDir.resolve(file.getKey()), file.getValue());
        }
        return generationDir;
    }
}
