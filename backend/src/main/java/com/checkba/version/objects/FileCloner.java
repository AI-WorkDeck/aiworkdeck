// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.objects;

import com.checkba.service.optimizer.ProcessRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

/**
 * Makes a copy that shares its disk space with the original until one of the two changes (dev-board#2792).
 *
 * <p>The system does it: {@code /bin/cp -c} calls {@code clonefile(2)}. Java 21 has no public call for it, and a
 * library of our own would be one more native file to sign and to load in the packaged app.
 */
interface FileCloner {
    /** @return false when no clone was made; the caller then copies. {@code target} must not exist yet. */
    boolean clone(Path source, Path target) throws IOException;

    /** @return true when files of {@code source} can be cloned into {@code targetDirectory}; both must exist. */
    default boolean canClone(Path source, Path targetDirectory) throws IOException { return true; }

    FileCloner SYSTEM = new FileCloner() {
        @Override public boolean canClone(Path source, Path targetDirectory) throws IOException {
            var volume = Files.getFileStore(source);
            return "apfs".equals(volume.type()) && volume.equals(Files.getFileStore(targetDirectory));
        }

        @Override public boolean clone(Path source, Path target) throws IOException { return cloneFile(source, target); }
    };

    private static boolean cloneFile(Path source, Path target) throws IOException {
        // cp makes a normal full copy when it cannot clone, so only ask where cloning works.
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!SYSTEM.canClone(source, target.getParent())) return false;
        if (!run("/bin/cp", "-c", source.toAbsolutePath().toString(), target.toAbsolutePath().toString())) return false;
        // A clone keeps the read-only mode and the Finder lock of the original; the store must own its file.
        var mode = PosixFilePermissions.fromString("rw-------");
        try {
            Files.setPosixFilePermissions(target, mode);
        } catch (IOException locked) {
            run("/usr/bin/chflags", "nouchg,nouappnd", target.toAbsolutePath().toString());
            Files.setPosixFilePermissions(target, mode);
        }
        return true;
    }

    private static boolean run(String... command) {
        return new ProcessRunner.Default().run(List.of(command), null, 60).exitCode() == 0;
    }
}
