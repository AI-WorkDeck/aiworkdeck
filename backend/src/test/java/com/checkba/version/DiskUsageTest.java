// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.service.optimizer.ProcessRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

class DiskUsageTest {
    private static final Path DU = Path.of("/usr/bin/du");
    @TempDir Path root;
    private final List<List<String>> asked = new ArrayList<>();

    @Test void aFailedOrStoppedCountIsAnErrorAndNeverPartOfANumber() {
        for (var answer : List.of(new ProcessRunner.Result(1, "12\t/x\n", ""), new ProcessRunner.Result(-1, "12\t/x\n", "timeout"),
                new ProcessRunner.Result(0, "", ""), new ProcessRunner.Result(0, "du: /x/y: Permission denied\n12\t/x\n", ""))) {
            assertThrows(IOException.class, () -> new DiskUsage(answering(answer), DU).bytes(root), answer.toString());
        }
    }

    @Test void aFileThatDisappearsDuringASaveOnlyMeansCountingAgain() throws Exception {
        var usage = new DiskUsage(answering(new ProcessRunner.Result(1, "du: gone\n", ""),
                new ProcessRunner.Result(0, "12\t/x\n", "")), DU);
        assertEquals(12 * 1024, usage.bytes(root));
        assertEquals(2, asked.size());
    }

    @Test void theFolderCanNeverBeTakenForAnOption() throws Exception {
        Path odd = Files.createDirectory(root.resolve("-rf 目录\n二"));
        new DiskUsage(answering(new ProcessRunner.Result(0, "0\t/x\n", "")), DU).bytes(odd);
        assertEquals(List.of(DU.toString(), "-skP", "--", odd.toString()), asked.get(0));
        assertTrue(asked.get(0).get(3).startsWith("/"));
        assumeFalse(DiskUsage.SYSTEM.approximate());
        Files.write(odd.resolve("a"), new byte[10_000]);
        assertTrue(DiskUsage.SYSTEM.bytes(odd) >= 10_000);
    }

    @Test void withoutDuEveryFileIsRoundedUp() throws Exception {
        var usage = new DiskUsage(null, null);
        assertTrue(usage.approximate());
        assertFalse(new DiskUsage(null, DU).approximate());
        Files.write(root.resolve("empty"), new byte[0]);
        Files.write(root.resolve("one"), new byte[1]);
        Files.write(root.resolve("exact"), new byte[4096]);
        Files.write(Files.createDirectory(root.resolve("sub")).resolve("more"), new byte[4097]);
        assertEquals(4 * 4096, usage.bytes(root));
    }

    @Test void onlyAFolderThatIsReallyNotThereIsZero() throws Exception {
        Path closed = Files.createDirectory(root.resolve("closed"));
        Files.createDirectory(closed.resolve("inside"));
        Path file = Files.write(root.resolve("file"), new byte[1]);
        for (var usage : List.of(DiskUsage.SYSTEM, new DiskUsage(null, null))) {
            assertEquals(0, usage.bytes(root.resolve("missing")));
            assertThrows(IOException.class, () -> usage.bytes(file));
            try {
                Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"));
                assumeFalse(Files.isReadable(closed));
                assertThrows(IOException.class, () -> usage.bytes(closed));
                assertThrows(IOException.class, () -> usage.bytes(closed.resolve("inside")));
                assertThrows(IOException.class, () -> usage.bytes(root), "a closed folder further down");
            } finally {
                Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
            }
        }
    }

    private ProcessRunner answering(ProcessRunner.Result... answers) {
        var left = new ArrayList<>(List.of(answers));
        return (command, dir, timeout) -> {
            asked.add(command);
            return left.size() > 1 ? left.remove(0) : left.get(0);
        };
    }
}
