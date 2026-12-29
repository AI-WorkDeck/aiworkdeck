// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.AppLanguageScope;
import com.checkba.service.assignment.AssignmentConfirmation;
import com.checkba.util.AppLocale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
        org.junit.jupiter.api.Assertions.assertTrue(DestructiveConfirmation.question("删除", "{\"matterId\":5,\"taskId\":9}", "q1").question().contains("matterId=5"));
    }
}
