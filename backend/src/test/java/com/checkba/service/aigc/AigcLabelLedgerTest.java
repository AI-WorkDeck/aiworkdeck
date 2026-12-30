// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.checkba.brand.BrandConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;

/** The link between a number and a conversation stays on this computer, and goes when the conversation goes. */
@ExtendWith(OutputCaptureExtension.class)
class AigcLabelLedgerTest {

    @TempDir Path dir;

    @AfterEach void clear() { System.clearProperty("awd.aigcLabels.dir"); }

    private AigcLabelLedger filled() throws Exception {
        AigcLabelLedger ledger = new AigcLabelLedger(dir.resolve("aigc-labels"));
        ledger.add("a", 7L, "conv-1", "write-docx");
        ledger.add("b", 7L, "conv-2", "write-docx");
        ledger.add("c", 8L, null, "meeting-3");
        return ledger;
    }

    @Test
    void deletingAConversationOrAnAccountDeletesItsLines() throws Exception {
        AigcLabelLedger ledger = filled();
        ledger.deleteConversation("conv-1");
        assertNull(ledger.find("a"));
        assertEquals("conv-2", ledger.find("b").conversationId());
        ledger.deleteUser(7L);
        assertNull(ledger.find("b"));
        assertEquals("meeting-3", ledger.find("c").source());
        String left = Files.readString(dir.resolve("aigc-labels/labels.jsonl"));
        assertFalse(left.contains("conv-"), left);
        try (var list = Files.list(dir.resolve("aigc-labels"))) { assertEquals(1, list.count()); }
    }

    @Test
    void aLineCutShortDoesNotTakeTheNextOneWithIt() throws Exception {
        AigcLabelLedger ledger = filled();
        Files.writeString(dir.resolve("aigc-labels/labels.jsonl"), "{\"id\":\"cut", StandardOpenOption.APPEND);
        ledger.add("d", 7L, "conv-1", "write-docx");
        assertNotNull(ledger.find("d"));
        assertNotNull(ledger.find("a"));
    }

    @Test
    void onlyTheOwnerOfTheComputerAccountCanReadIt() throws Exception {
        filled();
        Path file = dir.resolve("aigc-labels/labels.jsonl");
        org.junit.jupiter.api.Assumptions.assumeTrue(file.getFileSystem().supportedFileAttributeViews().contains("posix"));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())));
        new AigcLabelLedger(dir.resolve("aigc-labels")).deleteConversation("conv-1");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @Test
    void aServerKeepsNothing() throws Exception {
        System.setProperty("awd.aigcLabels.dir", dir.resolve("aigc-labels").toString());
        new AigcLabelLedger(false).add("a", 7L, "conv-1", "write-docx");
        assertFalse(Files.exists(dir.resolve("aigc-labels")));
        new AigcLabelLedger(true).add("a", 7L, "conv-1", "write-docx");
        assertTrue(Files.exists(dir.resolve("aigc-labels/labels.jsonl")));
    }

    /** Sync, backup, sharing and version records work on the project folders and the database; feedback sends the log. */
    @Test
    void itIsOutsideEverythingThatLeavesThisComputerAndNotInTheLog(CapturedOutput output) throws Exception {
        Path data = BrandConfig.get().dataDir();
        assertEquals(data.resolve("aigc-labels"), AigcLabelLedger.defaultDir());
        for (String folder : new String[]{"data", "storage", "logs", "vault-sync"}) {
            assertFalse(AigcLabelLedger.defaultDir().startsWith(data.resolve(folder)), folder);
        }
        filled().deleteConversation("conv-1");
        assertFalse(output.getAll().contains("conv-1"), "the log goes out with feedback");
    }
}
