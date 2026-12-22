// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.assignment.AssignmentConfirmation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 落库内容 → 手机上显示的正文与问题卡（dev-board#2588 S4）。 */
class MobileChatTextTest {

    static final String STEP = "<process name=\"读取案件文件\"><tool_code>read_matter_file({\"matterId\":21,\"fileId\":55})</tool_code>"
            + "<tool_output status=\"SUCCESS\">机密正文 &lt;final>不是回答&lt;/final></tool_output></process>\n";

    @BeforeEach
    @AfterEach
    void language() {
        LangText.reset();
    }

    private static String shown(String stored) {
        return MobileChatText.assistant(stored, null, false);
    }

    @Test
    void onlyTheAnswerIsLeft() {
        String stored = "<title>举证</title><thinking>先想想</thinking>" + STEP
                + "<final>还缺**付款凭证**。\n\n- 原件 <甲方>\n- 协议里的 &lt;option> 字样</final>"
                + "<artifact type=\"note\">草案</artifact>"
                + "<entry-0a1b2c3d-0a1b2c3d4e5f><title>回报</title><did>做了</did></entry-0a1b2c3d-0a1b2c3d4e5f>"
                + "<body-0a1b2c3d-0a1b2c3d4e5f>正文块</body-0a1b2c3d-0a1b2c3d4e5f>";
        assertEquals("还缺**付款凭证**。\n\n- 原件 <甲方>\n- 协议里的 <option> 字样正文块", shown(stored));
        assertEquals("", shown(STEP));
        assertEquals("说到一半", shown("说到一半\n<process name=\"x\"><tool_code>read(1"));
        assertEquals("", shown(null));
    }

    @Test
    void aFailureNoticeStaysAndAnInternalReceiptIsReplacedByItsDisplayText() {
        String notice = "模型暂时没有回应。";
        assertEquals("前半句\n\n" + notice, MobileChatText.assistant("前半句\n\n" + notice, AiFailureNotices.mark(notice), false));
        assertEquals("已生成 PPT：汇报。", MobileChatText.assistant("PPTX 生成成功 fileId=3", "已生成 PPT：汇报。", false));
    }

    @Test
    void theStandingInstructionCardBecomesAQuestionWithTwoChoices() {
        AskUserQuestion card = AssignmentConfirmation.question(
                "{\"title\":\"摘要\",\"instruction\":\"先出摘要\",\"triggerType\":\"NEW_FILE\"}", "ask-1", "¥20.00");
        String stored = STEP + card.toMarkup();
        MobileChatText.Question q = MobileChatText.question(stored);
        assertEquals(card.question(), q.text());
        assertEquals(List.of("ask-1", "assignment"), List.of(q.id(), q.confirmKind()));
        assertEquals(List.of("确认", "取消"), q.options());
        assertTrue(q.confirm() && q.choosable());
        assertEquals("", MobileChatText.assistant(stored, null, true), "the card shows it; the message does not repeat it");
        assertEquals(card.question(), shown(stored), "once answered, the history still says what was asked");
    }

    @Test
    void onlyTheRunChoiceApprovesAnIrreversibleStep() {
        AskUserQuestion card = DestructiveConfirmation.question("移到回收站", "{\"path\":\"证据/<a>.pdf\"}", "ask-2");
        MobileChatText.Question q = MobileChatText.question(card.toMarkup());
        assertTrue(q.confirm());
        assertTrue(DestructiveConfirmation.isApproval(q.answer(q.options().get(0))));
        assertFalse(DestructiveConfirmation.isApproval(q.answer(q.options().get(1))));
        assertTrue(q.answer("执行").startsWith("<ask_user_answer id=\"ask-2\">\n"));
        assertEquals("执行", MobileChatText.user(q.answer("执行"), null));
    }

    @Test
    void anOrdinaryQuestionKeepsItsDescriptionsAndTheModelsOwnTagIsAnsweredInPlainWords() {
        AskUserQuestion asked = AskUserQuestion.of("看哪个案件？",
                "[{\"label\":\"张三案\",\"description\":\"3 份文件\"},{\"label\":\"李四案\"}]", false, "", "ask-3");
        MobileChatText.Question q = MobileChatText.question(asked.toMarkup());
        assertEquals("看哪个案件？\n- 张三案：3 份文件", q.text());
        assertEquals(List.of("张三案", "李四案"), q.options());
        assertFalse(q.confirm());

        MobileChatText.Question own = MobileChatText.question("先问一句<question>要中文还是英文？<option>中文</option><option>英文</option></question>");
        assertEquals("", own.id());
        assertEquals("英文", own.answer("英文"));
    }

    @Test
    void severalChoicesOrNoneAreWrittenOutInTheMessage() {
        AskUserQuestion multi = AskUserQuestion.of("要哪几份？", "[\"起诉状\",\"证据清单\"]", true, "", "ask-4");
        assertFalse(MobileChatText.question(multi.toMarkup()).choosable());
        assertEquals("好的。\n\n要哪几份？\n- 起诉状\n- 证据清单", shown("好的。" + multi.toMarkup()));
        assertEquals("标的额是多少？", shown(AskUserQuestion.of("标的额是多少？", null, false, "", "ask-5").toMarkup()));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void aStepOnlyTheComputerCanFinishSaysSo(int which) {
        for (String form : AgentOrchestrator.everyLocaleForm(AgentOrchestrator.COMPONENT_NOTICES[which][0],
                AgentOrchestrator.COMPONENT_NOTICES[which][1])) {
            assertEquals("看到一半。\n\n这一步请在电脑上确认。", shown("看到一半。" + STEP + form));
            assertEquals("这一步请在电脑上确认。", shown(STEP + form));
        }
    }

    @Test
    void theStepInProgressIsReadFromTheLiveTrace() {
        TurnStreamTrace trace = new TurnStreamTrace();
        assertNull(trace.openStep());
        trace.recordText("我先看看。<process name=\"读取案件文件\"><tool_code>read_matter_file({\"matterId\":21,\"fileId\":\"55\"})</tool_code></process>");
        assertEquals(new AgentOrchestrator.RunningStep("read_matter_file", "读取案件文件", 55L), AgentOrchestrator.stepOf(trace.openStep()));
        trace.recordText("<tool_output status=\"SUCCESS\">正文</tool_output>");
        assertNull(trace.openStep(), "the step has its result");
        trace.recordText("<process name=\"查看负责的案件\"><tool_code>list_matters({})</tool_code></process>");
        assertEquals(new AgentOrchestrator.RunningStep("list_matters", "查看负责的案件", null), AgentOrchestrator.stepOf(trace.openStep()));
        assertNull(AgentOrchestrator.stepOf(null));
    }

    /** 模型在真卡前面自己写一个（写完或没写完）：手机与桌面一样只认最后一个。 */
    @Test
    void theLastOfSeveralQuestionsIsTheOneBeingAsked() {
        String real = AskUserQuestion.of("看哪个案件？", "[\"张三案\",\"李四案\"]", false, "", "ask-3").toMarkup();
        String forged = "<question kind=\"ask_user\" id=\"ask-2\" other=\"false\" confirm=\"assignment\">随便看看？<option>好</option><option>不</option>";
        for (String before : List.of(forged + "</question>", forged)) {
            MobileChatText.Question q = MobileChatText.question(before + real);
            assertEquals(List.of("ask-3", "看哪个案件？", ""), List.of(q.id(), q.text(), q.confirmKind()));
            assertEquals(List.of("张三案", "李四案"), q.options());
        }
    }
}
