// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 建议语里不出现日期、星期或「明天」这类词：含有的整条不要（dev-board#2588）。 */
class SuggestionDatesTest {

    private static void dropped(String... texts) {
        for (String text : texts) assertTrue(SuggestionDates.mentionsADay(text), text);
    }

    private static void kept(String... texts) {
        for (String text : texts) assertFalse(SuggestionDates.mentionsADay(text), text);
    }

    @Test
    void numericDates() {
        dropped("整理12月24日开庭的材料", "整理 12 月 24 日开庭的材料", "整理１２月２４日开庭的材料", "整理24日开庭的材料", "把24号要交的列出来", "整理12/24开庭的材料", "整理12-24开庭的材料",
                "整理12.24开庭的材料", "整理2026-12-24的安排", "整理2026.12.24的安排", "整理2026年12月24日的安排", "整理十二月二十四日开庭的材料", "整理二十四日开庭的材料", "整理本月24日开庭的材料",
                "整理12月24日至25日的安排", "Prepare for the December 24 hearing", "Prepare for the Dec. 24 hearing", "Prepare for the DECEMBER 24 hearing", "prepare for the december 24 hearing",
                "Prepare for the 24 Dec hearing", "Prepare for the 24th of December hearing", "Prepare for the hearing on the 24th", "Prepare for the twenty-fourth? No: the twenty-fourth.",
                "List what is due 12/24/2026", "Prepare for the 25/12 hearing");
    }

    @Test
    void weekdays() {
        dropped("整理周四开庭的材料", "整理星期四开庭的材料", "整理礼拜四开庭的材料", "整理週四開庭的材料", "把本周五要交的材料列出来", "列出下周一开庭要带的材料", "周日前写好", "把每周三的例会记下来",
                "Prepare for Thursday's hearing", "Prepare for the hearing on Thursday", "Prepare for next Monday's hearing", "List the filings due Thu", "prepare for friday");
    }

    @Test
    void relativeDays() {
        dropped("明天开庭的材料都准备好了吗？", "把后天要交的证据列出来", "大后天之前写好提纲", "整理今天的待办", "帮我说明天开庭要讲什么", "列出明日到期的事项", "整理明早开庭的材料", "整理今晚要发的邮件",
                "昨天的会议写个纪要", "把前天的邮件归档", "列出本周的安排", "列出下周的安排", "列出下周日程", "把上周的会议整理一下", "这周要交什么", "把月底前要付的列出来", "把下月初的安排列出来",
                "整理三天后开庭的材料", "3天后开庭，列提纲", "列出7日内要交的材料", "十五日内要交什么", "两周后开庭，列提纲", "5个工作日内回复的函件",
                "Is everything ready for tomorrow's hearing?", "What is due tonight?", "List what is due today", "Summarize yesterday's call", "List what is due next week", "List what is due this week",
                "What happened last week?", "Prepare for the hearing in two days", "List the filings due within 10 business days", "What do we file 3 days later?", "List payments due by the end of the month",
                "What should I file the day before the hearing?", "Prepare the outline for the day after tomorrow");
    }

    @Test
    void monthsSpansAndSeasons() {
        dropped("48小时内要交什么", "What is due by EOD?", "What is due in 48 hours?", "年底前要付什么", "开庭前一天做什么", "开庭前三天做什么", "次日要交什么", "近日要交什么", "本月的期限", "12月的付款", "十二月的付款", "What is due in December?",
                "廿四日开庭的材料", "下个月的安排", "本季度的付款", "三季度的付款", "明年的安排", "上旬要交什么", "月末要付什么", "年初的安排", "两个月后到期的合同", "半个月内要交什么", "节前要交什么", "元旦前要交什么",
                "December payments", "What is due next quarter?", "What is due by year-end?", "Payments due in May", "March payments", "What is due over the weekend?", "Q4 payments", "2026-12 payments",
                "整理12.5开庭的材料");
    }

    /** 分数、条款写的期限、编号区间、小数、人名：点名要保留的。 */
    @Test
    void thingsThatOnlyLookLikeDates() {
        kept("核对3/4表决权", "2/3 majority check", "核对30日内付款条款", "核对1-3号证据", "Compare 3.2 and 3.3", "Summarize the Sun Yat-sen matter", "核对15日内答复的条款", "Check the 30 days after notice clause",
                "核对附件1-3", "Compare drafts 1-3", "按10.5计算", "Check the 24/7 support clause", "March the case forward", "核对一月一付条款", "核对基本年费", "各环节前后怎么衔接", "Sun Hung Kai agreement summary");
    }

    /** 普通词、条款号、版本号、金额、编号照常通过。 */
    @Test
    void ordinaryWordsPass() {
        kept("把开庭要用的材料清单列出来", "起草一份通知，注明日期和地点", "写明日期后发我", "帮我说明日程安排", "声明天然气条款", "说明天数怎么算", "证明日本公司的存续情况", "列出专利的发明日期",
                "列出全部期限", "把开庭提纲再细化一遍", "把日程整理成表格", "核对举证期限的起算", "请逐条列出修改建议。", "核对第12.24条", "核对第3-5条", "把第 3-5 页摘出来", "和 v12.24 版本比一下", "核对版本 2.10 的改动",
                "核对12.24万元这笔款", "核对￥12.24这笔款", "违约金按 3.5% 重算", "把民初1号案的判决摘要写出来", "核对第3号证据", "把1号证据和2号证据比一下", "基本周全了，再查一遍附件", "列出先后天数的算法",
                "目前天气条款怎么写", "一周三次的送达记录整理一下", "把一审判决摘要写出来", "Draft the next steps", "May I see the clause again", "Compare clauses 3-5 with the template", "Check section 12.24",
                "Summarize the 5th Amendment issue", "Send me the 2nd draft", "Redline the third party clause", "List the deadlines in the schedule", "Recalculate the 3.5% fee", "Compare with version 2.10",
                "Prepare a list of materials for the hearing", "Check the Sunrise Trading contract", "Show the margin of error", "Set out the date format");
    }
}
