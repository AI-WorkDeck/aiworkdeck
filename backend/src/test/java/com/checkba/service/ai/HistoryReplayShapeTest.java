// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HistoryReplayShapeTest {

    @Test
    void plainAnswersAndContractPlaceholdersAreUntouched() {
        String plain = "The term is 12 months.";
        assertSame(plain, HistoryReplayShape.forModel(plain));
        String placeholders = "<甲方> shall pay <Party B> within 10 days.";
        assertEquals(placeholders, HistoryReplayShape.forModel(placeholders));
    }

    @Test
    void escapedTagsInsideAResultDoNotEndTheBlockEarly() {
        String stored = "<process name=\"Read\"><tool_code>doc_read(path=\"a.docx\")</tool_code>"
                + "<tool_output status=\"SUCCESS\">text with &lt;/tool_output> and &lt;tool_code>x()&lt;/tool_code></tool_output></process>\nDone.";
        String replay = HistoryReplayShape.forModel(stored);
        assertEquals("Done.\n\n[Tools run in this earlier reply: doc_read (SUCCESS). Their raw calls and results "
                + "are not repeated here; call a tool again if you need its result now.]", replay);
    }

    @Test
    void streamSnapshotAfterTheLogDoesNotCountCallsTwice() {
        String log = "<process name=\"Read\"><tool_code>doc_read(path=\"a\")</tool_code><tool_output status=\"SUCCESS\">x</tool_output></process>\n";
        // pause/steer save executionLog + the raw model tokens; an XML-calling model's call is in both
        String snapshot = "Answer.<tool_code>doc_read(path=\"a\")</tool_code>";
        String replay = HistoryReplayShape.forModel(log + snapshot);
        assertTrue(replay.startsWith("Answer.\n\n[Tools run in this earlier reply: doc_read (SUCCESS)"), replay);
        assertFalse(replay.contains("doc_read (SUCCESS), doc_read"), replay);
    }

    @Test
    void looseStreamedCallsAreStillNamed() {
        String replay = HistoryReplayShape.forModel("Let me check.<tool_code>law_search(q=\"x\")</tool_code>"
                + "<tool_output status=\"CANCELLED\">stopped</tool_output>");
        assertTrue(replay.startsWith("Let me check.\n\n[Tools run in this earlier reply: law_search (CANCELLED)."), replay);
        assertFalse(replay.contains("<tool"), replay);
    }

    @Test
    void aReplyMadeOnlyOfToolCallsBecomesTheNote() {
        String replay = HistoryReplayShape.forModel("<process name=\"Read\"><tool_code>doc_read()</tool_code></process>");
        assertTrue(replay.startsWith("[Tools run in this earlier reply: doc_read (no result recorded)."), replay);
    }

    @Test
    void toolNamesAreReadBackFromTheReplayNoteAndFromRawMarkup() {
        String stored = "<process name=\"查询日程任务\"><tool_code>task_list({})</tool_code><tool_output status=\"SUCCESS\">共 3 项</tool_output></process>\n"
                + "<process name=\"更新\"><tool_code>todo_write({})</tool_code><tool_output status=\"SUCCESS\">ok</tool_output></process>\n还有三项未完成。";
        assertEquals(java.util.List.of("task_list", "todo_write"), HistoryReplayShape.toolNamesIn(HistoryReplayShape.forModel(stored)));
        assertEquals(java.util.List.of("task_list", "todo_write"), HistoryReplayShape.toolNamesIn(stored));
        assertTrue(HistoryReplayShape.toolNamesIn("The term is 12 months.").isEmpty());
        assertTrue(HistoryReplayShape.toolNamesIn(null).isEmpty());
    }
}
