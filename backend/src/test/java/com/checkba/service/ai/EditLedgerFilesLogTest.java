// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.CapturedLogs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** dev-board#2701 第 4 轮：注销时删账本失败，日志只记异常类名，不写路径。 */
class EditLedgerFilesLogTest {

    @TempDir Path temp;

    @Test
    void deleteUserFailureLogKeepsOnlyExceptionClass() throws Exception {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path dir = temp.resolve("ledger-13800000000");
        EditLedgerFiles files = new EditLedgerFiles(dir);
        files.write(7L, "conv", 1L, "{}".getBytes(StandardCharsets.UTF_8));
        Path conversationDir = files.fileOf(7L, "conv", 1L).getParent();
        Files.setPosixFilePermissions(conversationDir, PosixFilePermissions.fromString("r-x------"));
        try (CapturedLogs logs = new CapturedLogs(EditLedgerFiles.class.getName())) {
            files.deleteUser(7L);
            String out = logs.text();
            assertTrue(out.contains("Exception"), out);
            assertFalse(out.contains("13800000000"), out);
        } finally {
            Files.setPosixFilePermissions(conversationDir, PosixFilePermissions.fromString("rwx------"));
        }
    }
    @Test
    void deleteConversationFailureLogKeepsOnlyExceptionClass() throws Exception {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path dir = temp.resolve("ledger-13800000000");
        EditLedgerFiles files = new EditLedgerFiles(dir);
        files.write(7L, "conv", 1L, "{}".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("-wx------"));
        try (CapturedLogs logs = new CapturedLogs(EditLedgerFiles.class.getName())) {
            files.deleteConversation("conv");
            String out = logs.text();
            assertTrue(out.contains("Exception"), out);
            assertFalse(out.contains("13800000000"), out);
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
    }
}
