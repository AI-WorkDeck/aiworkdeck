// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2509 B：交办运行读了哪些文件，按读取工具执行的结果记。 */
class FileReadLedgerTest {

    @Test
    void onlyArmedConversationsAreRecordedAndAReadWinsOverAFailure() {
        FileReadLedger.record("conv-chat", 1L, true);
        assertNull(FileReadLedger.of("conv-chat"), "ordinary chat is never recorded as an assignment run");
        assertFalse(FileReadLedger.armed("conv-chat"), "and must never look like one: the read tools would narrow their range");
        FileReadLedger.record("conv-chat", 2L, FileReadLedger.Outcome.PARTIAL);
        FileReadLedger.record("conv-chat", 3L, false);
        assertEquals(java.util.Set.of(1L, 2L), FileReadLedger.chatReads("conv-chat").read());
        assertEquals(java.util.Set.of(2L), FileReadLedger.chatReads("conv-chat").partial());
        assertEquals(java.util.Set.of(3L), FileReadLedger.chatReads("conv-chat").failed());
        assertTrue(FileReadLedger.chatReads("conv-nobody").read().isEmpty());

        FileReadLedger.arm("conv-run");
        FileReadLedger.record("conv-run", 3L, true);
        FileReadLedger.record("conv-run", 1L, false);
        FileReadLedger.record("conv-run", 2L, true);
        FileReadLedger.record("conv-run", 1L, true);    // read on a second try
        FileReadLedger.record("conv-run", 4L, false);
        FileReadLedger.record("conv-run", 3L, false);   // a later failed page does not undo a read
        FileReadLedger.Reads reads = FileReadLedger.of("conv-run");
        assertEquals(List.of(3L, 2L, 1L), List.copyOf(reads.read()), "in the order first read");
        assertEquals(List.of(4L), List.copyOf(reads.failed()));
        FileReadLedger.forget("conv-run");
        assertNull(FileReadLedger.of("conv-run"));
    }

    @Test
    void partialReadsAreMarkedUntilAReadReachesTheEnd() {
        FileReadLedger.arm("conv-partial");
        FileReadLedger.record("conv-partial", 5L, FileReadLedger.Outcome.PARTIAL);
        FileReadLedger.record("conv-partial", 6L, FileReadLedger.Outcome.READ);
        FileReadLedger.record("conv-partial", 6L, FileReadLedger.Outcome.PARTIAL);   // a later first page does not undo a full read
        FileReadLedger.Reads r = FileReadLedger.of("conv-partial");
        assertEquals(List.of(5L, 6L), List.copyOf(r.read()));
        assertEquals(java.util.Set.of(5L), r.partial());
        FileReadLedger.record("conv-partial", 5L, FileReadLedger.Outcome.READ);   // paged to its end
        assertTrue(FileReadLedger.of("conv-partial").partial().isEmpty());
        assertTrue(FileReadLedger.armed("conv-partial") && !FileReadLedger.armed("conv-never"));
        FileReadLedger.forget("conv-partial");
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("复审 17 跟进 G3：读回来却没交给模型的那份退回读取前的样子")
    void aReadNotGivenToTheModelIsPutBack() {
        FileReadLedger.arm("conv-restore");
        try {
            FileReadLedger.record("conv-restore", 1L, FileReadLedger.Outcome.PARTIAL);
            int before1 = FileReadLedger.stateOf("conv-restore", 1L), before2 = FileReadLedger.stateOf("conv-restore", 2L);
            FileReadLedger.record("conv-restore", 1L, FileReadLedger.Outcome.READ);
            FileReadLedger.record("conv-restore", 2L, FileReadLedger.Outcome.READ);
            FileReadLedger.restore("conv-restore", 1L, before1);
            FileReadLedger.restore("conv-restore", 2L, before2);
            FileReadLedger.Reads reads = FileReadLedger.of("conv-restore");
            org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of(1L), reads.read());
            org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of(1L), reads.partial(), "page one stays a partial read");
        } finally {
            FileReadLedger.forget("conv-restore");
        }
    }
}
