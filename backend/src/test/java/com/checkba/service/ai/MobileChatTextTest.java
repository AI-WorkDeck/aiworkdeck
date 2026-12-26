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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    /** 助理没存律师要记的话：手机上也是先读到这一句，再读回答（dev-board#2791）。 */
    @Test
    void theNotSavedSentenceIsReadFirst() {
        String lead = com.checkba.service.assistant.RememberForm.notSaved();
        assertEquals(lead + "\n\n好的，都用邮件。", shown(lead + "\n\n" + STEP + "<final>好的，都用邮件。</final>"));
    }

    /** 走查：停止后的回答在手机上就是「[已中断]」四个字。标记另作字段给，正文里不留。 */
    @Test
    void theMarkerOfAStoppedOrBrokenAnswerIsNotShownAsText() {
        for (String marker : AgentOrchestrator.CANCEL_MARKERS) {
            assertEquals("", shown("\n\n" + marker));
            assertEquals("看到一半", shown(STEP + "看到一半\n\n" + marker));
            assertEquals("看到一半", shown("看到一半\n<process name=\"x\"><tool_code>read(1\n\n" + marker));
            assertTrue(MobileChatText.stopped("看到一半<process name=\"x\">\n\n" + marker) && !MobileChatText.cutByError(marker), marker);
        }
        for (String marker : AgentOrchestrator.INTERRUPTED_MARKERS) {
            assertEquals("看到一半", shown("看到一半\n\n" + marker));
            assertTrue(MobileChatText.cutByError("看到一半\n\n" + marker) && !MobileChatText.stopped(marker), marker);
        }
        for (String quoted : List.of("记录里写着" + AgentOrchestrator.CANCEL_MARKERS.get(0) + "，不是停止。", "记录的最后是" + AgentOrchestrator.CANCEL_MARKERS.get(0))) {
            assertEquals(quoted, shown(quoted));
            assertFalse(MobileChatText.stopped(quoted), quoted);
        }
        assertFalse(MobileChatText.stopped(null) || MobileChatText.cutByError(null));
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

    /** 电脑界面上才有的按钮与位置，手机上一个都不能提。 */
    static final java.util.regex.Pattern ON_SCREEN = java.util.regex.Pattern.compile("点击|點擊|下方|右上角|右下角|按钮|按鈕|Click|below|top right|bottom-right|button");

    @Test
    void aNoteThatPointsAtTheComputersScreenIsSaidInThePhonesOwnWords() {
        Map<String[], String> notes = new LinkedHashMap<>();
        notes.put(new String[]{AgentRunRecoveryService.INTERRUPT_NOTICE_ZH, AgentRunRecoveryService.INTERRUPT_NOTICE_EN}, "这次回答被打断了，请在电脑上继续，或重新问一遍。");
        notes.put(AgentOrchestrator.PAUSED_BY_USER, "已在电脑上暂停。发一句「继续」可以接着做。");
        notes.put(AgentOrchestrator.PAUSED_NO_PROGRESS, "试了几次都没有进展，先停下了。请补充信息，或换个说法再问。");
        notes.put(AgentOrchestrator.PAUSED_STEP_TOO_LONG, "这一步内容太长，没有做完，先停下了。发一句「继续」可以接着做。");
        notes.put(AgentOrchestrator.PAUSED_ANSWER_TOO_LONG, "回答太长，先写到这里。发一句「继续」可以接着写。");
        notes.forEach((stored, phone) -> {
            for (String form : AgentOrchestrator.everyLocaleForm(stored[0], stored[1])) {
                assertEquals("看到一半\n\n" + phone, shown("看到一半" + form));
                assertEquals("看到一半\n\n" + phone, shown("看到一半\n<process name=\"x\"><tool_code>read(1" + form), "a step cut off half way does not swallow it");
                assertEquals(phone, shown(STEP + form));
            }
            assertFalse(ON_SCREEN.matcher(phone).find(), phone);
        });
        String quoted = "记录里有一句" + AgentRunRecoveryService.INTERRUPT_NOTICE_ZH + "\n\n后来又接着写完了。";
        assertEquals(quoted.strip(), shown(quoted), "only at the end");
    }

    @Test
    void aSignInOrFailureNoteDoesNotPointAtTheComputersScreen() {
        for (Map<String, String> message : List.of(PlatformAiChannel.NOT_CONNECTED_MESSAGE, com.checkba.service.account.AccountService.NOT_CONNECTED_MESSAGE)) {
            for (String form : message.values()) {
                assertEquals("电脑上的账户已退出登录。", MobileChatText.assistant(form, AiFailureNotices.mark(form), false));
                assertEquals("电脑上的账户已退出登录。", MobileChatText.assistant(STEP.strip() + form, AiFailureNotices.mark(form), false), "right after the steps");
                assertEquals("电脑上的账户已退出登录。", MobileChatText.notice(form));
                assertTrue(MobileChatText.signedOut(form));
            }
        }
        for (String key : List.of("internalError", "modelUnavailable")) {
            for (String form : AiFailureNotices.everyForm(key)) {
                assertFalse(ON_SCREEN.matcher(MobileChatText.notice(form)).find(), form);
                assertEquals(MobileChatText.notice(form), MobileChatText.assistant(form, AiFailureNotices.mark(form), false));
                assertFalse(MobileChatText.signedOut(form));
            }
        }
        assertEquals("模型暂时没有回应。", MobileChatText.notice("模型暂时没有回应。"));
        assertNull(MobileChatText.notice(null));
        assertFalse(MobileChatText.signedOut(null));
    }
}
