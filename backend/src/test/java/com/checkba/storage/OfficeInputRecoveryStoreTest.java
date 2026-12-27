// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class OfficeInputRecoveryStoreTest {
    @TempDir Path root;
    private final String session = UUID.randomUUID().toString(), entry = UUID.randomUUID().toString();
    private OfficeInputRecoveryStore store() { return new OfficeInputRecoveryStore(new RetainedOriginalStore(root, 1024 * 1024)); }
    private OfficeInputRecoveryStore.Input input(long revision, String text) {
        return new OfficeInputRecoveryStore.Input(session, entry, revision, text, "Synthetic.xlsx", "Sheet 甲", "B7", "2026-12-27T17:00:00Z");
    }

    @Test void reopeningRetainsExactConfirmedTextAndItsObservedLocation() throws Exception {
        store().write(3, "file-one", input(1, "已经上屏𠮷🙂\n原文"));
        assertEquals(input(1, "已经上屏𠮷🙂\n原文"), store().list(3, "file-one").get(0));
        assertTrue(store().list(3, "file-two").isEmpty());
        assertTrue(store().list(4, "file-one").isEmpty());
    }

    @Test void successfulSaveClearsOnlyInputCoveredByThatSave() throws Exception {
        store().write(3, "file-one", input(2, "新输入"));
        store().completeThrough(3, "file-one", session, 1);
        assertEquals("新输入", store().list(3, "file-one").get(0).text());
        store().completeThrough(3, "file-one", session, 2);
        assertTrue(store().list(3, "file-one").isEmpty());
        store().write(3, "file-one", input(1, "迟到旧请求"));
        assertTrue(store().list(3, "file-one").isEmpty());
    }

    @Test void escapeOrExplicitDismissalCannotBeUndoneByALateWrite() throws Exception {
        store().write(3, "file-one", input(1, "放弃"));
        store().discard(3, "file-one", session, entry, 2);
        store().write(3, "file-one", input(1, "迟到"));
        assertTrue(store().list(3, "file-one").isEmpty());
        var another = new OfficeInputRecoveryStore.Input(session, UUID.randomUUID().toString(), 3, "下一格", "Synthetic.xlsx", null, null, "2026-12-27T17:00:01Z");
        store().write(3, "file-one", another);
        assertEquals(another, store().list(3, "file-one").get(0));
    }

    @Test void olderOrEqualRevisionsNeverReplaceAcknowledgedText() throws Exception {
        store().write(3, "file-one", input(2, "原文"));
        store().write(3, "file-one", input(1, "旧"));
        store().write(3, "file-one", input(2, "另一段"));
        assertEquals("原文", store().list(3, "file-one").get(0).text());
    }

    @Test void capacityFailureDoesNotDeleteThePreviousRecord() throws Exception {
        store().write(3, "file-one", input(1, "原文"));
        var full = new OfficeInputRecoveryStore(new RetainedOriginalStore(root, 1));
        assertThrows(java.io.IOException.class, () -> full.write(3, "file-one", input(2, "下一段")));
        assertEquals("原文", store().list(3, "file-one").get(0).text());
    }
    @Test void anotherWindowCannotDiscardAnActiveInputButOwnerCan() throws Exception {
        var store = store();
        store.write(3, "file-one", input(1, "still typing"));
        store.lease(3, "file-one", session, System.currentTimeMillis() + 30000);
        assertTrue(store.list(3, "file-one").get(0).active());
        assertThrows(java.io.IOException.class, () -> store.discard(3, "file-one", session, entry, 1));
        assertEquals("still typing", store.list(3, "file-one").get(0).text());
        store.discard(3, "file-one", session, entry, 1, session);
        assertTrue(store.list(3, "file-one").isEmpty());
        store.write(3, "file-one", input(2, "after reopen"));
        store.lease(3, "file-one", session, 0);
        store.discard(3, "file-one", session, entry, 2);
        assertTrue(store.list(3, "file-one").isEmpty());
    }

}
