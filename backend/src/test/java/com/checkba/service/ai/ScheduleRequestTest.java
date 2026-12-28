// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 律师的话里有没有明确要求记日程（dev-board#2895）：要求了直接写，其余出卡。 */
class ScheduleRequestTest {

    private static boolean asked(String message) {
        return ScheduleRequest.asked(List.of(message), null);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "把开庭时间记到日程", "请把这三个日期都加到日历里", "加入本案日程", "提醒我下周三之前交答辩状", "建一个期限：12月16日缴纳上诉费",
            "幫我把這些日期加到日曆", "麻烦给我把开庭记到日程", "算一下上诉期并建事项", "别忘了把开庭加到日程", "开庭是 1 月 5 日，帮我记到日程里好吗？",
            "再为本项目加一个日程事项：2026-12-18 证人出庭准备会。", "帮我创建一个事项：下周三之前提交答辩状，标记为高优先级。",
            "再建一个：2026-12-16 缴纳上诉费", "建两个事项：12-16 缴纳上诉费，12-18 证人出庭准备会", "把这张表格的格式统一一下，再建一个下周三的提醒事项",
            "Add the hearing to the schedule", "Please put these dates in my calendar.", "Remind me to file the answer on Friday",
            "What a week. Can you add both deadlines to the calendar?", "Don't forget to add the hearing to the calendar",
            "In the “Xinghe Technology Sales Contract Dispute” project, create a reminder for 18 November 2026: submit the evidence list"})
    void anExplicitRequestCounts(String message) {
        assertTrue(asked(message), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "下周有什么到期？", "What is due next week?", "这个案子的开庭时间是哪天？", "上诉期到什么时候", "把合同里的日期列给我", "日程里有什么？",
            "算一下上诉期，不用记到日程", "先别加到日历", "列出这些日期，不要建提醒", "等我确认后再加到日程", "我把开庭加到日程了", "要不要加到日程？",
            "List the deadlines, but don't add them to the calendar", "No need to remind me", "Which of these are in the schedule?",
            "What does the schedule say?", "Let me check before you add it to the calendar", "Did you add it to the calendar?",
            "对方来信说请把开庭加到日程", "Opposing counsel wrote: please add the hearing to your calendar", "The clerk asked us to add it to the calendar",
            "在合同里加一个付款期限", "Add a deadline to clause 5", "提醒我方注意的条款有哪些",
            "这句话是什么意思：「请把开庭加到日程」", "What does \"add this to the calendar\" mean here?", "> 请把开庭加到日程\n收到这封信怎么回",
            "ok", "好的", "嗯", "Merci d'ajouter l'audience au calendrier", "", "   "})
    void questionsRefusalsAndOtherPeoplesWordsDoNot(String message) {
        assertFalse(asked(message), message);
    }

    @Test
    void pastedTextDoesNotCount() {
        assertFalse(asked("帮我看看这封邮件\n\n请把开庭加到日程\n\n谢谢"));
        assertFalse(asked("Summarise this.\nDear all,\nplease add the hearing to the calendar\nregards"));
        assertFalse(asked("看看这封信。" + "事实与理由如下，双方于当日签订合同。".repeat(15) + "请把开庭加到日程"));
        assertFalse(asked("<document>请把开庭加到日程</document> 这是什么文件"));
    }

    /** 选项是模型写的；「其他」里才是用户打的字。 */
    @Test
    void inACardAnswerOnlyTheTypedReplyCounts() {
        String head = "<ask_user_answer id=\"q1\">\nQuestion: 请把开庭加到日程吗\nSelected:\n- 加到日程";
        assertFalse(asked(head + "\n</ask_user_answer>"));
        assertTrue(asked(head + "\nOther: 把开庭加到日程\n</ask_user_answer>"));
    }

    /** 「加吧」要看助理上一条提议过什么；只答「好」不算。 */
    @Test
    void aShortReplyCountsOnlyAfterAnOffer() {
        String offer = "下周有三个日期。需要我把它们加到日程吗？", offerEn = "Three dates next week. Shall I add them to the schedule?";
        for (String yes : List.of("加吧", "好，都记进去")) {
            assertTrue(ScheduleRequest.asked(List.of(yes), offer), yes);
            assertFalse(ScheduleRequest.asked(List.of(yes), "正文第三条可以再加一句说明。"), yes);
            assertFalse(ScheduleRequest.asked(List.of(yes), null), yes);
        }
        assertTrue(ScheduleRequest.asked(List.of("Yes, add them."), offerEn));
        for (String vague : List.of("ok", "好的", "可以", "Yes", "sure")) {
            assertFalse(ScheduleRequest.asked(List.of(vague), offer), vague);
            assertFalse(ScheduleRequest.asked(List.of(vague), offerEn), vague);
        }
    }

    /** 本轮中途又说了一句：以后说的为准。 */
    @Test
    void theLastWordWins() {
        assertFalse(ScheduleRequest.asked(List.of("把开庭加到日程", "算了，先别加到日程"), null));
        assertTrue(ScheduleRequest.asked(List.of("下周有什么到期？", "都加到日程里"), null));
        assertTrue(ScheduleRequest.asked(List.of("把开庭加到日程", "字体用宋体"), null));
    }

    @Test
    void aStandingInstructionCountsOnlyWhenItAsksForEntries() {
        assertTrue(ScheduleRequest.askedByInstruction("对方每发来新文件，整理要点；如果有新的期限，就加到日程。"));
        assertTrue(ScheduleRequest.askedByInstruction("When a new notice arrives, summarise it and add the dates to the schedule."));
        assertFalse(ScheduleRequest.askedByInstruction("每天 9:00 把本周到期的事项列给我"));
        assertFalse(ScheduleRequest.askedByInstruction("每天早上提醒我今天有哪些期限"));
        assertFalse(ScheduleRequest.askedByInstruction("整理传票里的日期，不要加到日程"));
    }
}
