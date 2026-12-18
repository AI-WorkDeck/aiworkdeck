// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.service.ai.ConversationIssuanceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 交办（dev-board#2509）的首轮下发：桌面端普通项目对话首轮就有 create_assignment，
 * 不靠关键词碰运气（桌面实测「以后对方每发来新文件…」没命中关键词，被 save_memory 记成了偏好）；
 * ASK / PLAN 与交办自己的运行里没有它。
 */
class AssignmentToolOfferingTest {

    static final String NEW_FILE_ASK = "以后对方每发来新文件，先出摘要和风险清单";
    static final String WEEKLY_ASK = "每周一上午出本案进展";

    private static List<String> firstCallOffered(String mode, String capability, String scope, String input) {
        EvalCase c = new EvalCase();
        c.id = "assignment-offer";
        c.title = "assignment offer";
        c.mode = mode;
        c.clientCapability = capability;
        c.conversationScope = scope;
        c.userInput = input;
        EvalCase.Turn turn = new EvalCase.Turn();
        turn.text = "<final>ok</final>";
        c.turns.add(turn);
        EvalHarness.RunResult r = EvalHarness.run(c);
        for (int i = 0; i < r.toolsOfferedPerLlmCall().size(); i++) {
            if (r.toolsOfferedPerLlmCall().get(i)) return r.toolNamesOfferedPerLlmCall().get(i).stream().sorted().toList();
        }
        return List.of();
    }

    @ParameterizedTest
    @ValueSource(strings = {NEW_FILE_ASK, WEEKLY_ASK})
    @DisplayName("AGENT 首轮：交办工具在下发集合里，save_memory 也在（两者靠描述分工）")
    void offeredOnTheFirstAgentTurn(String input) {
        for (String capability : new String[] {null, "none"}) {
            List<String> offered = firstCallOffered("AGENT", capability, null, input);
            assertTrue(offered.contains("create_assignment"), capability + " / " + input + " → " + offered);
            assertTrue(offered.contains("save_memory"), offered.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ASK", "PLAN"})
    @DisplayName("ASK / PLAN：不下发交办工具")
    void hiddenInAskAndPlan(String mode) {
        assertFalse(firstCallOffered(mode, null, null, NEW_FILE_ASK).contains("create_assignment"));
    }

    @Test
    @DisplayName("交办运行（ASK、无编辑器、assignment 作用域）：能按 id 读文件，不能再建交办，没有 ask_user")
    void assignmentRunSurface() {
        List<String> offered = firstCallOffered("ASK", "none", ConversationIssuanceService.ASSIGNMENT_SCOPE,
                "交办运行：读新文件并出摘要");
        System.out.println("[assignment-run] offered " + offered.size() + ": " + offered);
        assertTrue(offered.contains("extract_file_text"), offered.toString());
        assertTrue(offered.contains("review_files"), offered.toString());
        assertFalse(offered.contains("create_assignment"), offered.toString());
        assertFalse(offered.contains("ask_user"), offered.toString());
    }
}
