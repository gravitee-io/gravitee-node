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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * What a set of files resolves to, without reading their content: for each file, the path after following every
 * symlink, the file key (inode), the size, the modification time and whether it can be read. A Kubernetes volume update
 * changes the real path, a write through a temporary file changes the file key, an in-place write changes the size or the
 * modification time, and a permission fix makes an unreadable file readable.
 */
record Fingerprint(List<Entry> entries) {
    record Entry(Path path, Path realPath, Object fileKey, long size, long modifiedNanos, boolean readable) {
        static Entry of(Path path) {
            try {
                Path realPath = path.toRealPath();
                BasicFileAttributes attributes = Files.readAttributes(realPath, BasicFileAttributes.class);
                return new Entry(
                    path,
                    realPath,
                    attributes.fileKey(),
                    attributes.size(),
                    attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                    Files.isReadable(realPath)
                );
            } catch (IOException e) {
                // Missing or unreadable: recorded as such, so that its (re)appearance is a change.
                return new Entry(path, null, null, -1, -1, false);
            }
        }

        @Override
        public String toString() {
            return realPath == null ? path + " (missing)" : path.equals(realPath) ? path.toString() : path + " -> " + realPath;
        }
    }

    static Fingerprint of(Collection<Path> files) {
        return new Fingerprint(files.stream().sorted(Comparator.comparing(Path::toString)).map(Entry::of).toList());
    }

    /**
     * @param epochNanos a time, in nanoseconds since the epoch
     * @return whether a file was modified at or after that time
     */
    boolean modifiedSince(long epochNanos) {
        return entries.stream().anyMatch(entry -> entry.realPath() != null && entry.modifiedNanos() >= epochNanos);
    }

    @Override
    public String toString() {
        return entries.stream().map(Entry::toString).collect(Collectors.joining(", ", "[", "]"));
    }
}
