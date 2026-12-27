// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.service.optimizer.ProcessRunner;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Disk space that a folder takes (dev-board#2792). du gives the blocks the system handed out, including resource
 * forks; it counts every clone in full. Without du (Windows) each file is rounded up to 4 KB, which is an estimate.
 * A folder that cannot be read, or a du that fails, is an error and never a smaller number.
 */
final class DiskUsage {

    static final DiskUsage SYSTEM = new DiskUsage(new ProcessRunner.Default(), systemDu());

    private static final long BLOCK = 4096;
    private static final int TIMEOUT_SECONDS = 120;
    private static final Pattern DU_LINE = Pattern.compile("(\\d{1,15})\\s.*", Pattern.DOTALL);

    private final ProcessRunner runner;
    private final Path du;

    /** {@code du} is null where the system has none. */
    DiskUsage(ProcessRunner runner, Path du) {
        this.runner = runner;
        this.du = du;
    }

    boolean approximate() { return du == null; }

    long bytes(Path folder) throws IOException {
        Path dir = folder.toAbsolutePath().normalize();
        try {
            return measure(dir);
        } catch (IOException first) {
            // A save in progress removes its own temporary files, and du reports those as a failure.
            return measure(dir);
        }
    }

    private long measure(Path dir) throws IOException {
        try {
            // Files.isDirectory would also say no to a folder that is there but may not be opened.
            if (!Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory()) {
                throw new IOException("Not a folder: " + dir);
            }
        } catch (NoSuchFileException absent) {
            return 0;
        }
        return du == null ? estimate(dir) : askSystem(dir);
    }

    private long askSystem(Path dir) throws IOException {
        // The path is absolute, so it cannot be taken for an option; "--" says so as well.
        var result = runner.run(List.of(du.toString(), "-skP", "--", dir.toString()), null, TIMEOUT_SECONDS);
        Matcher line = DU_LINE.matcher(result.stdout());
        if (!result.ok() || !line.matches()) throw new IOException("du did not finish: " + result.tail(300));
        return Math.multiplyExact(Long.parseLong(line.group(1)), 1024L);
    }

    private static long estimate(Path dir) throws IOException {
        long[] total = {0};
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile()) total[0] += (attrs.size() + BLOCK - 1) / BLOCK * BLOCK;
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
                if (e instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                throw e;
            }
        });
        return total[0];
    }

    private static Path systemDu() {
        if (System.getProperty("os.name", "").startsWith("Windows")) return null;
        for (String candidate : List.of("/usr/bin/du", "/bin/du")) {
            if (Files.isExecutable(Path.of(candidate))) return Path.of(candidate);
        }
        return null;
    }
}
