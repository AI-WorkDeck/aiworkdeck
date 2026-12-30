// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.AppLanguageScope;
import com.checkba.service.assignment.AssignmentConfirmation;
import com.checkba.util.AppLocale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 确认卡上显示的批准按钮，点了就得算批准：20 种界面语言、删除类与交办两种卡（dev-board#2588）。 */
class DestructiveConfirmationTest {

    private static String answer(AskUserQuestion card, int option) {
        return "<ask_user_answer id=\"q1\">\nQuestion: q\nSelected:\n- " + card.options().get(option).label() + "\n</ask_user_answer>";
    }

    @ParameterizedTest
    @EnumSource(AppLocale.class)
    void theApproveButtonShownInEveryLanguageApprovesAndCancelDoesNot(AppLocale locale) {
        AskUserQuestion destructive = AppLanguageScope.call(locale.code(),
                () -> DestructiveConfirmation.question("移入回收站", "{\"fileName\":\"合同.docx\"}", "q1"));
        AskUserQuestion assignment = AppLanguageScope.call(locale.code(), () -> AssignmentConfirmation.question(
                "{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"NEW_FILE\"}", "q1", "$5.00"));
        for (AskUserQuestion card : new AskUserQuestion[]{destructive, assignment}) {
            // 判定不看此刻的语言：卡是一种语言出的，回答可能在换了语言之后才到
            assertTrue(DestructiveConfirmation.isApproval(answer(card, 0)), card.options().get(0).label());
            assertFalse(DestructiveConfirmation.isApproval(answer(card, 1)), card.options().get(1).label());
        }
    }

    @Test
    void aTraditionalChineseApprovalStillHasToBeTheOnlyChoice() {
        assertFalse(DestructiveConfirmation.isApproval("<ask_user_answer id=\"q1\">\nSelected:\n- 執行\n- 取消\n</ask_user_answer>"));
        assertFalse(DestructiveConfirmation.isApproval("<ask_user_answer id=\"q1\">\nSelected:\n- 執行\nOther: 先别删\n</ask_user_answer>"));
        assertFalse(DestructiveConfirmation.isApproval("執行"));
    }

    /** 确认卡写的是要动的文件：名字里恰好有「Matter ID」也一个字不改（dev-board#2588 复核）。 */
    @Test
    void theCardNeverAltersANameThatLooksLikeAMatterId() {
        AskUserQuestion q = DestructiveConfirmation.question("移入回收站", "{\"targetsJson\":\"[12]\"}", "q1", "move_to_trash",
                id -> "Matter ID 1234 engagement.docx");
        org.junit.jupiter.api.Assertions.assertTrue(q.question().contains("Matter ID 1234 engagement.docx"), q.question());
        org.junit.jupiter.api.Assertions.assertTrue(DestructiveConfirmation.question("删除", "{\"matterId\":5,\"taskId\":9}", "q1").question().contains("#5，#9"));
    }

    private static String ask(String locale, String tool, String args) {
        return AppLanguageScope.call(locale, () -> DestructiveConfirmation.question("Delete table rows/columns", args, "q1", tool,
                fileId -> fileId == 5 ? "contract.pdf" : null).question());
    }

    /** dev-board#3111：桌面端 target 从 1 起、tableIndex 从 0 起；卡上一律从 1 数。 */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{'axis':'row','target':'4','count':1,'tableIndex':0}|删除第 1 个表格的第 4 行？|Delete row 4 from table 1?",
            "{'axis':'row','target':'4','count':2,'tableIndex':0}|删除第 1 个表格第 4 行起的 2 行？|Delete 2 rows starting at row 4 from table 1?",
            "{'axis':'col','target':'2','tableIndex':1}|删除第 2 个表格的第 2 列？|Delete column 2 from table 2?",
            "{'axis':'col','target':'b','count':3,'tableIndex':0}|删除第 1 个表格 B 列起的 3 列？|Delete 3 columns starting at column B from table 1?",
            "{'axis':'col','target':'B'}|删除当前表格的 B 列？|Delete column B from the current table?",
            "{'axis':'row','target':'4'}|删除当前表格的第 4 行？|Delete row 4 from the current table?",
    })
    void desktopTableDeletionIsOneSentence(String args, String zh, String en) {
        String json = args.replace('\'', '"');
        String warning = "\n";
        org.junit.jupiter.api.Assertions.assertEquals(zh, ask("zh-CN", "doc_table_delete", json).split(warning)[0]);
        org.junit.jupiter.api.Assertions.assertEquals(en, ask("en-US", "doc_table_delete", json).split(warning)[0]);
    }

    /** Office 插件的行列号从 0 起，缺省第一张表；表名优先于表号。 */
    @Test
    void officeAndNamedTables() {
        org.junit.jupiter.api.Assertions.assertEquals("Delete row 1 from table 1?\n\nThe content could not be read. Look at this row in the document before you confirm.",
                ask("en-US", "office_table_delete", "{\"axis\":\"row\",\"at\":0}"));
        org.junit.jupiter.api.Assertions.assertEquals("删除第 3 个表格第 2 列起的 2 列？\n\n没能读到内容，请先看一眼这几列再确认。",
                ask("zh-CN", "office_table_delete", "{\"axis\":\"col\",\"at\":1,\"count\":2,\"tableIndex\":2}"));
        assertTrue(ask("en-US", "doc_table_delete", "{\"axis\":\"row\",\"target\":\"2\",\"tableName\":\"Fees\",\"tableIndex\":4}")
                .startsWith("Delete row 2 from table \"Fees\"?"));
    }

    @Test
    void unreadableTableArgumentsShowOnlyTheToolName() {
        for (String args : new String[]{null, "", "not json", "{}", "{\"axis\":\"x\",\"target\":1}",
                "{\"axis\":\"row\",\"target\":\"B\"}", "{\"axis\":\"row\",\"target\":0}",
                "{\"axis\":\"row\",\"target\":1,\"tableIndex\":-1}"}) {
            org.junit.jupiter.api.Assertions.assertEquals("Confirm running \"Delete table rows/columns\"?",
                    ask("en-US", "doc_table_delete", args).split("\n")[0], args);
        }
    }

    @Test
    void theOtherGatedToolsAskInPlainWords() {
        org.junit.jupiter.api.Assertions.assertEquals("Delete slide 3?",
                ask("en-US", "office_ppt_delete_slide", "{\"slideNumber\":3}"));
        org.junit.jupiter.api.Assertions.assertEquals("删除第 3 张幻灯片？",
                ask("zh-CN", "office_ppt_delete_slide", "{\"slideNumber\":3}"));
        org.junit.jupiter.api.Assertions.assertEquals("Restore version 0123abcd?",
                ask("en-US", "version_restore", "{\"ref\":\"0123abcdef0123abcdef0123abcdef0123abcdef\"}"));
        org.junit.jupiter.api.Assertions.assertEquals("Delete the personal memory file \"notes/a.md\"?",
                ask("en-US", "memory_delete", "{\"scope\":\"user\",\"path\":\"notes/a.md\",\"expectedRevision\":7}"));
        org.junit.jupiter.api.Assertions.assertEquals("Discard all changes made in this turn and restore the document? Reason: wrong edit",
                ask("en-US", "doc_restore_checkpoint",
                        "{\"confirmation\":\"discard_current_turn_changes\",\"reason\":\"wrong edit\"}"));
        org.junit.jupiter.api.Assertions.assertEquals(
                "Permanently redact Alice, Bob and 1 more (3 items) in \"contract.pdf\", page 1? This cannot be undone.",
                ask("en-US", "pdf_redact", "{\"fileId\":5,\"textsJson\":\"[\\\"Alice\\\",\\\"Bob\\\",\\\"Eve\\\"]\",\"pageIndex\":0}"));
    }

    /** 没有专属问句的工具（插件等）：只列值，英文卡上没有参数名，也没有中文标点。 */
    @ParameterizedTest
    @EnumSource(AppLocale.class)
    void genericCardsNeverShowArgumentNamesOrMixPunctuation(AppLocale locale) {
        String q = ask(locale.code(), "plugin_delete",
                "{\"axis\":\"row\",\"target\":4,\"tableIndex\":0,\"recordId\":12,\"force\":true,\"names\":[\"a\",\"b\",\"c\"],\"body\":{\"k\":\"v\"}}");
        assertFalse(q.contains("=") || q.contains("tableIndex") || q.contains("recordId") || q.contains("true"), q);
        if (!locale.code().startsWith("zh")) {
            org.junit.jupiter.api.Assertions.assertEquals(
                    "Confirm running \"Delete table rows/columns\": row, 4, 0, #12, a, b and 1 more (3 items), v?", q);
            assertFalse(q.codePoints().anyMatch(c -> c >= 0x3000), q);
        }
    }

    /** textsJson 超过单值显示上限时照样读全：不能退回通用摘要（复核 B1）。 */
    @Test
    void longRedactionTextsKeepTheDedicatedSentence() {
        String asString = "{\"fileId\":5,\"textsJson\":\"[\\\"John Fitzgerald Kennedy\\\",\\\"123-45-6789\\\"]\",\"pageIndex\":0}";
        String asArray = "{\"fileId\":5,\"textsJson\":[\"John Fitzgerald Kennedy\",\"123-45-6789\"],\"pageIndex\":0}";
        for (String args : new String[] {asString, asArray}) {
            org.junit.jupiter.api.Assertions.assertEquals(
                    "Permanently redact John Fitzgerald Kennedy, 123-45-6789 in \"contract.pdf\", page 1? This cannot be undone.",
                    ask("en-US", "pdf_redact", args));
            org.junit.jupiter.api.Assertions.assertEquals(
                    "永久涂黑「contract.pdf」第 1 页中的 John Fitzgerald Kennedy、123-45-6789？此操作无法撤销。",
                    ask("zh-CN", "pdf_redact", args));
        }
    }

    /** 读不出来的脱敏参数只问工具名，不露出从 0 起的页码，也不把非法页码说成全文。 */
    @Test
    void unreadableRedactionArgumentsShowOnlyTheToolName() {
        for (String args : new String[] {
                "{\"fileId\":5,\"textsJson\":\"[\\\"Alice\\\"]\",\"pageIndex\":-1}",
                "{\"fileId\":5,\"textsJson\":\"[\\\"Alice\\\"]\",\"pageIndex\":\"first\"}",
                "{\"fileId\":5,\"textsJson\":\"not a json array, and longer than forty characters\",\"pageIndex\":0}"}) {
            org.junit.jupiter.api.Assertions.assertEquals("Confirm running \"Delete table rows/columns\"?",
                    ask("en-US", "pdf_redact", args));
        }
    }

    /** Office 删表格行列不认 tableName，实际删的是 tableIndex 那张（缺省第一张）。 */
    @Test
    void officeTableDeletionIgnoresTableName() {
        org.junit.jupiter.api.Assertions.assertEquals("Delete row 1 from table 1?\n\nThe content could not be read. Look at this row in the document before you confirm.",
                ask("en-US", "office_table_delete", "{\"axis\":\"row\",\"at\":0,\"tableName\":\"Fees\"}"));
    }

    @Test
    void emptyListItemsLeaveNoStraySeparator() {
        org.junit.jupiter.api.Assertions.assertEquals("Confirm running \"Delete table rows/columns\": Alpha?",
                ask("en-US", "plugin_delete", "{\"items\":[{\"force\":true},\"Alpha\"]}"));
    }
}
