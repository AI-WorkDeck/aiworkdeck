// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HistoryReplayShapeTest {

    /**
     * QA N19 retest on #2125: the quoted step results carried their guidance for the model ("──给你（AI）── … 用
     * <question>+<option> 原样转述"), DeepSeek copied it into its reply, and the panel showed it as a confirm card
     * ("+" with an option ending "[End of earlier result]", and " you send. Keep every number…"). Only the data is quoted.
     */
    @Test
    void quotedPipelineResultsLeaveTheirGuidanceForTheModelBehind() {
        String[] guidance = {
                "\n\n──给你（AI）──上面若含要问用户的清单，用 &lt;question>+&lt;option> 原样转述后停下等回复；\n「下一步」提示是给你的，按它走。",
                "\n\n\n────────── 以下是给你（AI）的执行指引，不要发给用户 ──────────\n这是时间轴大师管线：句子清单在上面。",
                "\n\n────────── For you (AI) only, do not send this part to the user ──────────\n"
                        + "put them to the user in English, in the &lt;question> you send. Keep every number."};
        for (String g : guidance) {
            String stored = "<process name=\"x\"><tool_code>litigation_timeline_step({})</tool_code>"
                    + "<tool_output status=\"SUCCESS\">请勾选要画的部分：\n1 起诉经过\n2 合同履行" + g + "</tool_output></process>";
            String out = HistoryReplayShape.forModel(stored, HistoryReplayShape.PIPELINE_RESULT_TOOLS::contains);
            assertTrue(out.contains("[Earlier result of litigation_timeline_step, as read then:]\n请勾选要画的部分：\n1 起诉经过\n2 合同履行\n[End of earlier result]"), out);
            assertFalse(out.contains("给你（AI）") || out.contains("For you (AI)") || out.contains("question>") || out.contains("option>"), out);
        }
        // read tools are quoted whole, as before
        String read = "<process name=\"x\"><tool_code>extract_file_text({})</tool_code>"
                + "<tool_output status=\"SUCCESS\">第一条\n──给你（AI）── 不是指引，是原文</tool_output></process>";
        assertTrue(HistoryReplayShape.forModel(read, n -> true).contains("──给你（AI）── 不是指引，是原文"));
    }

    /** QA N19: a cut pipeline result must not tell the model to "re-read": re-running start opens a new chart. */
    @Test
    void cutPipelineResultIsLabelledWithoutAReRead() {
        String stored = "<process name=\"x\"><tool_code>litigation_timeline_start({})</tool_code>"
                + "<tool_output status=\"SUCCESS\">[0] 第一句。...(截断)</tool_output></process>";
        String out = HistoryReplayShape.forModel(stored, HistoryReplayShape.PIPELINE_RESULT_TOOLS::contains);
        assertTrue(out.contains("[Earlier result of litigation_timeline_start, excerpt (cut when it was saved):]\n[0] 第一句。"), out);
        assertFalse(out.contains("re-read the file"), out);
    }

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

    private static final String CONTRACT = "第三条 甲方应在收到货物后 7 日内验收。第四条 任一方违约，应按合同总价的 50% 支付违约金。"
            + "第五条 因本合同引起的争议，提交示范仲裁委员会仲裁。";

    @Test
    void readResultsAreQuotedAsPlainDataWritesStayNameAndStatus() {
        String stored = "<process name=\"读取\"><tool_code>extract_file_text({\"fileId\": 7})</tool_code>"
                + "<tool_output status=\"SUCCESS\">" + CONTRACT + "</tool_output></process>\n"
                + "<process name=\"建事项\"><tool_code>task_create({\"title\": \"验收\"})</tool_code>"
                + "<tool_output status=\"SUCCESS\">已创建事项 id=3</tool_output></process>\n第四条约定的违约金是合同总价的 50%。";
        String replay = HistoryReplayShape.forModel(stored, n -> n.equals("extract_file_text"));
        assertTrue(replay.startsWith("第四条约定的违约金是合同总价的 50%。"), replay);
        assertTrue(replay.contains("[Earlier result of extract_file_text, as read then:]\n" + CONTRACT + "\n[End of earlier result]"), replay);
        assertFalse(replay.contains("已创建事项 id=3"), "write results are not quoted: " + replay);
        assertTrue(replay.contains("task_create (SUCCESS)"), replay);
        assertFalse(replay.contains("<tool_code") || replay.contains("<tool_output") || replay.contains("<process")
                || replay.contains("extract_file_text({"), "no markup or call syntax: " + replay);
        assertEquals(java.util.List.of("extract_file_text", "task_create"), HistoryReplayShape.toolNamesIn(replay),
                "the quoted text does not change which tools the note names");
        // without the predicate (older replies / no registry) nothing is quoted: #1995 behaviour
        assertFalse(HistoryReplayShape.forModel(stored).contains("示范仲裁委员会"));
    }

    @Test
    void failedReadsAreNotQuotedAndLongResultsAreCutWithAnExcerptLabel() {
        String failed = "<process name=\"读取\"><tool_code>extract_file_text({})</tool_code>"
                + "<tool_output status=\"FAILURE\">文件不存在</tool_output></process>\n没找到。";
        assertFalse(HistoryReplayShape.forModel(failed, n -> true).contains("Earlier result of"));

        String big = "甲".repeat(HistoryReplayShape.QUOTE_PER_RESULT + 500);
        String block = "<process name=\"读取\"><tool_code>extract_file_text({})</tool_code><tool_output status=\"SUCCESS\">"
                + big + "</tool_output></process>\n";
        String replay = HistoryReplayShape.forModel(block + block + block + "好的。", n -> true);
        assertTrue(replay.contains("[Earlier result of extract_file_text, excerpt; re-read the file for the rest:]"), replay);
        int quotedChars = replay.length() - replay.replace("甲", "").length();
        assertTrue(quotedChars <= HistoryReplayShape.QUOTE_PER_REPLY, "per-reply cap: " + quotedChars);
        assertTrue(quotedChars >= HistoryReplayShape.QUOTE_PER_RESULT, "at least one full-size excerpt: " + quotedChars);

        String storedCut = "<process name=\"读取\"><tool_code>extract_file_text({})</tool_code><tool_output status=\"SUCCESS\">"
                + CONTRACT + "...(truncated)</tool_output></process>\n好的。";
        assertTrue(HistoryReplayShape.forModel(storedCut, n -> true).contains("excerpt; re-read the file for the rest"),
                "a result already cut when it was stored is labelled an excerpt too");
    }
}
