// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.storage.ProjectStorageResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

/**
 * dev-board#2189: a project deleted on this desktop must leave the account catalogue. The directory push skips an
 * empty list on purpose (test instances share the relay identity), so deleting the last project never reached the
 * cloud. Deletion writes a durable marker here; the relay client sends a targeted DELETE and clears it on success.
 */
@Component
public class MobileDirectoryPurgeMarkers {
    private final ProjectStorageResolver storage;

    public MobileDirectoryPurgeMarkers(ProjectStorageResolver storage) { this.storage = storage; }

    public void mark(long projectId) throws IOException {
        Path marker = dir().resolve(Long.toString(projectId));
        Files.createDirectories(marker.getParent());
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) Files.createFile(marker);
    }

    public List<Long> pending() throws IOException {
        Path dir = dir();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var paths = Files.list(dir)) {
            return paths.map(p -> p.getFileName().toString()).filter(n -> n.matches("[0-9]{1,18}"))
                    .map(Long::parseLong).sorted().toList();
        }
    }

    public void clear(long projectId) throws IOException {
        Files.deleteIfExists(dir().resolve(Long.toString(projectId)));
    }

    private Path dir() {
        return storage.globalRoot().toAbsolutePath().normalize().resolve(".mobile-directory-purge");
    }
}
