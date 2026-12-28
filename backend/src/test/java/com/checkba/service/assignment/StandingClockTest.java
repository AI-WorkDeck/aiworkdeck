// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.service.AppLanguageScope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 重复词 + 具体钟点 + 要助理去做：给提示，并读出频率与时间；问句、事实、别人的行为都不算。 */
class StandingClockTest {

    private static String reading(String text) {
        StandingClock.Reading r = StandingClock.read(text);
        return r == null ? "-" : r.frequency() + (r.dayOfWeek() == null ? "" : r.dayOfWeek()) + " " + (r.time() == null ? "?" : r.time());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "每天 02:56 把〈泊舟建材诉临川置业买卖合同纠纷〉这周要办的事列给我|DAILY 02:56",
            "每天早上 9 点把〈衡川重工〉这周要办的事列给我|DAILY 09:00",
            "以后每天 9:00 提醒我看一下〈衡川重工〉的期限|DAILY 09:00",
            "每周一上午 9 点帮我整理〈泊舟建材〉的进展|WEEKLY1 09:00",
            "帮我定个定时：每天 8:30 把所有案件的待办发我|DAILY 08:30",
            "我想让你每天 9 点自动把今天要做的事列出来|DAILY ?",
            "每个工作日下午 6 点，告诉我三个案件明天有什么安排|-",
            "每月 1 号上午 10 点提醒我核对〈砚川物流〉的租金付款|-",
            "每天 3 点和 5 点各提醒我一次|-",
            "每周一和周四 9:00 给我进展|-",
            "每周一三五 9:00 给我进展|-",
            "每天 9:00 和每周五 17:00 提醒我|-",
            "周一到周五每天 9:00 提醒我看邮件|-",
            "每天 9:00 给我进展，周末除外|-",
            "每晚 10 点提醒我看明天的安排|DAILY 22:00",
            "每天下午 3:30 提醒我看邮件|DAILY 15:30",
            "每天下午三点半提醒我看邮件|DAILY 15:30",
            "每周日晚上八点一刻把下周安排发我|WEEKLY7 20:15",
            "每天中午 12 点提醒我|DAILY 12:00",
            "每天晚上 12 点提醒我|DAILY ?",
            "每天下午把材料整理好，3:00 发我|-",
            "提醒我每天 8:30 看期限|DAILY 08:30",
            "把所有案件的待办发我，每天 8:30|DAILY 08:30",
            "设成交办，每天 02:56 把这周要办的事列给我|DAILY 02:56",
            "你能不能每天 8:30 把待办发我？|DAILY 08:30",
            "每天 8:30 把待办发我，好吗？|DAILY 08:30",
            "Every day at 9:00, list what needs doing this week on Matter A for me|DAILY 09:00",
            "Remind me every Monday at 9 am to review Matter B|WEEKLY1 09:00",
            "Each weekday at 6 pm tell me what is scheduled for tomorrow across my matters|-",
            "Set up a daily task: at 8:30 send me my to-dos|DAILY 08:30",
            "Every evening at 8:00 send me tomorrow's schedule|DAILY 20:00",
            "Every day at 9 remind me to check deadlines|DAILY ?",
            "每天9点我需要一份待办清单|DAILY ?",
            "the same thing every day at 9|DAILY ?",
            "I'd like a briefing every day at 8:00|DAILY 08:00",
            "every day at 9 send me my to-dos|DAILY ?",
            "every morning at 8 send me the docket|DAILY 08:00",
            "Remind me every day at 9 to check deadlines|DAILY ?",
            "每天凌晨1点检查一下有没有新文件|DAILY 01:00",
            "每天9点，所有案件待办汇总给我|DAILY ?",
            "Every day at 9, remind me to check deadlines|DAILY ?",
            "Send me my to-dos every Friday at 5:30 p.m.|WEEKLY5 17:30",
            "Every month on the 5th at 10:00 remind me to check the rent|-"})
    void theScheduleIsReadFromTheLawyersOwnWords(String text, String expected) {
        assertEquals(expected, reading(text), text);
        assertTrue(StandingRequest.matchesTypedMessage(text), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "每天 9 点开庭的案子有哪些",
            "被告每月 5 日 10:00 付款，算一下欠多少",
            "合同约定每月 5 日 10:00 前付款，逾期怎么算",
            "他每天早上 8 点到岗，算加班吗",
            "Which hearings start at 9:00 every day?",
            "The tenant pays every month on the 5th at 10:00; how much is overdue?",
            "对方每天 9 点给我打电话，算骚扰吗",
            "对方很烦，每天晚上 10 点给我打电话",
            "员工每天 9:00 打卡，迟到能扣工资吗",
            "我每天 9 点出门，帮我看看这份合同",
            "每月 5 日 10:00 付款，提醒函怎么写",
            "请问每天 9 点开庭的案子有哪些",
            "把每天 9 点开庭的案子列给我",
            "取消每天 9:00 的提醒",
            "不要再每天 9:00 提醒我了",
            "你每天早上 9 点给我发的摘要在哪",
            "每天给我列两点建议",
            "每天早一点给我发进展",
            "租客每周一 10:00 给我方付款，这周没付",
            "证人说“每天 9:00 给我送货”，这句可信吗",
            "明天 9:00 提醒我开庭",
            "每天早上 8 点上班，晚上 9 点下班，合法吗",
            "The clerk must send us a report every day at 9:00; is that lawful?",
            "The clerk emails us every day at 9:00",
            "Tell me which hearings start at 9:00 every day",
            "Give me advice: every day at 9:00 my landlord knocks",
            "Every day at 9:00 the court opens",
            "Every Monday at 9 am review meetings are held",
            "Stop the reminder every day at 9:00",
            "Remind me tomorrow at 9:00 to call the client",
            "每月 5 日付款，提醒函怎么写",
            "每天 9 点，对方把材料整理给我",
            "Every day at 9 check-in opens"})
    void factsQuestionsAndOtherPeoplesHabitsAreNotRequests(String text) {
        assertFalse(StandingClock.matches(text), text);
        assertNull(StandingClock.read(text), text);
    }

    /** 整条判定也是 false：新规则没有给这些句子带来误判（上面少数几句含「提醒」等词，旧规则本来就会命中）。 */
    @ParameterizedTest
    @ValueSource(strings = {
            "每天 9 点开庭的案子有哪些",
            "被告每月 5 日 10:00 付款，算一下欠多少",
            "合同约定每月 5 日 10:00 前付款，逾期怎么算",
            "他每天早上 8 点到岗，算加班吗",
            "Which hearings start at 9:00 every day?",
            "The tenant pays every month on the 5th at 10:00; how much is overdue?",
            "对方每天 9 点给我打电话，算骚扰吗",
            "员工每天 9:00 打卡，迟到能扣工资吗",
            "请问每天 9 点开庭的案子有哪些",
            "Tell me which hearings start at 9:00 every day",
            "法院一般每周几上午 9 点开庭",
            "〈衡川重工〉的传票写的是几点开庭",
            "〈衡川重工诉沐禾贸易买卖合同纠纷〉的传票写的是几点开庭",
            "合同约定每天9点前送达",
            "他说每天下午3点开会吗？",
            "The court sits every day at 9.",
            "客户每天早上9点来所里",
            "对方要求每周五下午5点前回复",
            "Hearings are scheduled every Monday at 10am",
            "Is it legal to require staff to clock in at 8:30 every weekday?",
            "这周我有哪些要盯的日期？",
            "The hearing is every Monday at 9 am, right?"})
    void questionsStayUnmatchedAsWholeMessages(String text) {
        assertFalse(StandingRequest.matchesTypedMessage(text), text);
    }

    @Test
    @DisplayName("单独的一句（以「如果这一轮要设交办」开头，不催它去设）：读得准写频率和时间，时间读不准只写频率，读不出不写（中英）")
    void theNoteSentence() {
        String zh = StandingRequest.scheduleNote("每周一上午 9 点帮我整理进展");
        assertTrue(zh.contains("如果这一轮要设交办：律师原话的频率是每周一、时间是 09:00") && zh.contains("照这个填，不要改") && zh.contains("dayOfWeek=1"), zh);
        String half = StandingRequest.scheduleNote("每天 9 点提醒我看期限");
        assertTrue(half.contains("频率是每天") && !half.contains("时间是") && !half.contains("timeOfDay"), half);
        assertEquals("", StandingRequest.scheduleNote("以后对方每发来新文件，先出摘要和风险清单"));
        assertEquals("", StandingRequest.scheduleNote(null));
        String en = AppLanguageScope.call("en-US", () -> StandingRequest.scheduleNote("Remind me every Monday at 9 am to review Matter B"));
        assertTrue(en.contains("If you set up a standing instruction in this turn") && en.contains("every Monday and the time is 09:00"), en);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "每个工作日下午 6 点，告诉我三个案件明天有什么安排|最接近的是“每天”，不是每周一",
            "每月 1 号上午 10 点提醒我核对租金付款|没有接近的",
            "每周一和周四 9:00 给我进展|每周只选一天"})
    @DisplayName("交办设不了的频率：先直说只能每天或每周某一天，再请律师选，选定前不出卡")
    void unsupportedSchedulesAskFirst(String text, String offer) {
        assertTrue(StandingRequest.matchesTypedMessage(text), text);
        String note = StandingRequest.unsupportedNote(text);
        assertEquals("", StandingRequest.scheduleNote(text));
        assertTrue(note.contains("只能设“每天”或“每周某一天”") && note.contains(offer) && note.contains("不要调用 create_assignment"), note);
        assertFalse(note.contains("frequency="), note);
        assertTrue(note.indexOf("先用一句话说明这个频率现在设不了") < note.indexOf("再问律师"), "say so first, then ask: " + note);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "以后对方每发来材料，3个工作日内给我出意见",
            "每当有新文件进来，帮我总结要点并在两个工作日内提醒我回复",
            "以后每收到新合同，先出摘要，每月底我再统一看",
            "开庭前7天备好材料清单，我每月都要用",
            "From now on whenever a new contract comes in, summarise it; I review them every month"})
    @DisplayName("设得了的交办里顺带提到「工作日 / 每月」：照常给提示，不说这种频率设不了")
    void aStrayWeekdayOrMonthDoesNotBlockAValidRequest(String text) {
        assertTrue(StandingRequest.matchesTypedMessage(text), text);
        assertEquals("", StandingRequest.scheduleNote(text) + StandingRequest.unsupportedNote(text));
        assertEquals("", AppLanguageScope.call("en-US", () -> StandingRequest.unsupportedNote(text)));
    }

    @Test
    void unsupportedSchedulesAskFirstInEnglish() {
        String day = AppLanguageScope.call("en-US", () -> StandingRequest.unsupportedNote("Each weekday at 6 pm tell me what is scheduled for tomorrow across my matters"));
        assertTrue(day.contains("the closest here is \"every day\", not \"every Monday\""), day);
        String month = AppLanguageScope.call("en-US", () -> StandingRequest.unsupportedNote("Every month on the 5th at 10:00 remind me to check the rent"));
        assertTrue(month.contains("cannot be done as asked"), month);
    }

    @Test
    @DisplayName("没设成的那句话：照它教的说法回一句，下一轮能认出来并读出同样的频率和时间（中英）")
    void theSuggestedReplyIsRecognised() {
        String zh = StandingRequest.notSetNotice("每周一上午 9 点帮我整理进展");
        assertTrue(zh.contains("“设成交办，每周一 09:00”"), zh);
        assertEquals("WEEKLY1 09:00", reading("设成交办，每周一 09:00"));
        assertTrue(StandingRequest.matchesTypedMessage("设成交办，每天 06:56"));
        assertEquals("DAILY 06:56", reading("设成交办，每天 06:56"));
        assertEquals("DAILY 06:56", reading("Make it a standing instruction, every day at 06:56"));
        assertEquals("DAILY 09:00", reading("设成交办，每天上午 9 点"));
        assertTrue(StandingRequest.notSetNotice("每天 06:56 把这周要办的事列给我").contains("“设成交办，每天 06:56”"));
        String en = AppLanguageScope.call("en-US", () -> StandingRequest.notSetNotice("Remind me every Monday at 9 am to review Matter B"));
        assertTrue(en.contains("\"Make it a standing instruction, every Monday at 09:00\""), en);
        assertEquals("WEEKLY1 09:00", reading("Make it a standing instruction, every Monday at 09:00"));
        String noTime = StandingRequest.notSetNotice("每天 9 点提醒我看期限");
        assertTrue(noTime.contains("上午还是下午") && !noTime.matches("(?s).*\\d.*"), "names no clock time: " + noTime);
        for (String text : List.of("每天 06:56 把待办列给我", "每天 9 点提醒我看期限", "每个工作日下午 6 点告诉我明天的安排")) {
            String line = AppLanguageScope.call("en-US", () -> StandingRequest.notSetNotice(text));
            assertTrue(line.startsWith("\n\nNothing was set to repeat this time.") && !line.matches("(?s).*\\p{IsHan}.*"), line);
        }
        assertTrue(StandingRequest.notSetNotice("每个工作日下午 6 点告诉我明天的安排").contains("只能设“每天”或“每周某一天”"));
        assertEquals("", StandingRequest.notSetNotice("合同约定每月提交报告，逾期算违约吗？"));
        for (String text : List.of("每个工作日下午 6 点告诉我明天的安排", "每月 1 号上午 10 点提醒我核对租金付款", "每周一和周四 9:00 给我进展")) {
            String line = StandingRequest.notSetNotice(text);
            assertTrue(line.contains("目前只能设“每天”或“每周某一天”") && !line.contains("工作日") && !line.contains("每月"), line);
        }
        assertEquals("", StandingRequest.notSetNotice("以后对方每发来新文件，先出摘要和风险清单"));
        assertEquals("", StandingRequest.notSetNotice("每周一都给我出一份进展"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "每天 06:56 把待办列给我这个交办已经有了吧",
            "每天 9:00 提醒我的交办，先别发了",
            "每天 06:56 把待办列给我这个已经设过了吧",
            "每天 06:56 把待办列给我那个交办删了吧",
            "每天 9:00 提醒我，这个之前设过了",
            "每天 9:00 提醒我的交办改一下内容",
            "Every day at 9am send me the summary — is that one already set up"})
    @DisplayName("说的是已有的那条交办：不接「没有设成」；给模型看的提示不受影响")
    void aboutAnExistingTaskGetsNoNotSetSentence(String text) {
        assertEquals("", StandingRequest.notSetNotice(text), text);
        assertEquals("", AppLanguageScope.call("en-US", () -> StandingRequest.notSetNotice(text)), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "设成交办，每天 06:56",
            "设个交办，每天 06:56 把待办列给我",
            "设一条交办，每天 06:56 把待办列给我",
            "Make it a standing instruction, every day at 06:56",
            "每天 06:56 把〈泊舟建材诉临川置业买卖合同纠纷〉这周要办的事列给我"})
    void newRequestsStillGetTheNotSetSentence(String text) {
        assertTrue(StandingRequest.notSetNotice(text).contains("这次还没有设成定时。想让我每天 06:56 自动做"), text);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "每天 9:00 把待办列给我，已结案的不用算进去|DAILY 09:00",
            "每天 9:00 把到期款项列给我，不用再算利息|DAILY 09:00",
            "每天 9:00 把待办列给我，不用解释|DAILY 09:00",
            "每天 9:00 把草稿整理给我，不要自动发给客户|DAILY 09:00",
            "每天 9:00 把开庭安排列给我，没有开庭，就别提醒我|DAILY 09:00",
            "每天 9:00 把待辦列給我，已結案的不要算|DAILY 09:00",
            "Every day at 9:00 send me my tasks, don't include closed matters|DAILY 09:00",
            "Every Friday at 17:00 summarize the week for me. Do not write conclusions.|WEEKLY5 17:00",
            "Every day at 9:00 list my deadlines. If nothing is due, no need to remind me.|DAILY 09:00",
            "Could you send me my tasks every day at 9:00? Please don't add commentary.|DAILY 09:00",
            "每天 9:00 提醒我看期限，不要推送到手机|DAILY 09:00",
            "每天 9:00 把回复起草好发给我，先别发|DAILY 09:00",
            "每周五 23:27 把〈汀舟文化商铺租赁〉欠了哪几个月的租金、每月多少、合同约定哪天付，照文件列给我，别的不用算|WEEKLY5 23:27",
            "每周五 23:27 把〈汀舟文化商铺租赁〉欠了哪几个月的租金、每月多少，列给我，不要算违约金|WEEKLY5 23:27",
            "每周五 23:27 把〈汀舟文化商铺租赁〉欠了哪几个月的租金、每月多少、合同约定哪天付，照文件列给我|WEEKLY5 23:27",
            "每天 9:00 把待办列给我，别的不用管|DAILY 09:00",
            "每天 9:00 把待办列给我，不用附原文|DAILY 09:00",
            "每天 9:00 把待办列给我，不用写分析|DAILY 09:00",
            "每天 9:00 把待办列给我，别的不用列|DAILY 09:00",
            "每天 9:00 把租金列给我，不用算利息|DAILY 09:00",
            "每天 9:00 把租金列给我，不要算利息|DAILY 09:00",
            "每天 9:00 把待办列给我，不用加评论|DAILY 09:00",
            "每天 9:00 把待办列给我，不用引用法条|DAILY 09:00",
            "每天 9:00 把待办列给我，不用分析原因|DAILY 09:00",
            "每天 9:00 把待办列给我，不用说明来源|DAILY 09:00",
            "不用写结论，每天 9:00 把待办列给我|DAILY 09:00",
            "每天 9:00 把待办列给我，别再列已经办完的|DAILY 09:00",
            "Every Friday at 9:00 send me the unpaid rent, don't calculate the penalty|WEEKLY5 09:00",
            "Every day at 9:00 send me my tasks. Please don't attach the full text|DAILY 09:00",
            "Every day at 9:00 send me my tasks, don't explain the background|DAILY 09:00",
            "Every day at 9:00 send me my tasks, do not quote the statute|DAILY 09:00",
            "Every day at 9:00 send me my tasks, don't analyse the risks|DAILY 09:00",
            "Every day at 9:00 send me my tasks and don't write conclusions|DAILY 09:00",
            "Every day at 9:00 send me my tasks; don't list finished matters|DAILY 09:00",
            "Every day at 9:00 send me my tasks, don't add comments|DAILY 09:00"})
    @DisplayName("dev-board#2811：列出来的「不用 / 不要 / don't + 写内容的动词」只限内容，照常认；0.98 上认得的限内容说法也都还认（中英）")
    void limitingTheContentIsStillARequest(String text, String expected) {
        assertEquals(expected, reading(text), text);
        assertTrue(StandingRequest.matchesTypedMessage(text), text);
        assertFalse((StandingRequest.notSetNotice(text) + StandingRequest.unclearNotice(text)).isEmpty(), "never silent when no card came out: " + text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "每天 9:00 把待办列给我，这次不用定时",
            "每天 9:00 把待办列给我，还是不用了",
            "每天 9:00 提醒我看期限，不用每天提醒，今天提醒就行",
            "停掉每周五 17:00 的周报",
            "Send me my tasks every day at 9:00. Don't set up a recurring task.",
            "Send me my tasks every day at 9:00. Don't create a standing task.",
            "Send me my tasks every day at 9:00, but do not automate this",
            "Remind me every day at 9:00 to check the docket, please stop that task",
            "每天 9:00 提醒我看期限，请停止",
            "每天 9:00 提醒我看期限，别再发了",
            "每天 9:00 提醒我看期限，案子结了，不用了",
            "每天 9:00 提醒我看期限，案子结了不用提醒了",
            "每天 9:00 提醒我看期限，取消这个提醒",
            "Send me the list every day at 9:00, I don't want this anymore",
            "Send me the list every day at 9:00. Cancel this task.",
            "Every day at 9:00 send me the list. Delete this one.",
            "每天 9:00 把待办列给我，不用列了",
            "每天 9:00 把待办列给我，以后不用列",
            "每天 9:00 把待办列给我，不用管了",
            "每天 9:00 把待办列给我，不用加提醒",
            "每天 9:00 把待办列给我，不用算了",
            "每天 9:00 把待办列给我，不用再写了",
            "每天 9:00 把待办列给我，不用写结论，取消吧",
            "每天 9:00 把待办列给我，别的不用算，也不用每天发了",
            "每天 9:00 把待办列给我，不用列给我了",
            "Every day at 9:00 send me my tasks, don't list them",
            "Every day at 9:00 send me my tasks, don't add this to the schedule",
            "Every day at 9:00 send me my tasks, don't write to me anymore",
            "Every day at 9:00 send me my tasks, don't include closed matters, and cancel this"})
    @DisplayName("dev-board#2811：没列出来的「不要」一律照旧不认——不要定时、停掉、取消（中英）")
    void everyOtherRefusalStaysOut(String text) {
        assertFalse(StandingClock.matches(text), text);
        assertEquals("", StandingRequest.scheduleNote(text) + StandingRequest.notSetNotice(text), text);
        assertTrue(StandingRequest.unclearNotice(text).contains("请到助理的“交办”页操作"), text);
    }

    @Test
    @DisplayName("已知的例外：宾语正是要停的那件事时，字面与「不要写结论」分不开，会当成请求（最后由律师在确认卡上定）")
    void refusingTheReportItselfWithAListedVerbReadsAsARequest() {
        assertEquals("WEEKLY5 17:00", reading("每周五 17:00 把周报发我，不用写周报"));
        assertFalse(StandingClock.matches("每周五 17:00 把周报发我，不用写周报了"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "取消每天 9:00 的提醒", "把每天 9:00 那条交办停掉", "不要每天 9:00 提醒我", "停掉每周五 17:00 的周报",
            "Cancel the daily 9:00 reminder", "Don't remind me every day at 9:00", "Stop sending me the list every day at 9:00"})
    void stoppingAnExistingOneGetsTheUnclearSentence(String text) {
        assertTrue(StandingRequest.unclearNotice(text).startsWith("\n\n这次没有新设定时任务，已有的也没有改动。"), text);
        String en = AppLanguageScope.call("en-US", () -> StandingRequest.unclearNotice(text));
        assertTrue(en.contains("Standing Instructions page") && !en.matches("(?s).*\\p{IsHan}.*"), en);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "每天 9:00 把待办列给我",
            "合同取消后，每月租金还要付吗",
            "把每月租金列出来，不要写结论",
            "合同约定每月 5 日 10:00 前付款，乙方要求取消，帮我写一封回函",
            "写一封函，不要提醒对方诉讼时效",
            "对方每天 9:00 给我打电话，不要理他行吗",
            "这份合同的解除条款不用改",
            "以后回复我都用简体中文，不要用繁体",
            "Summarise the lease, don't include the daily rent",
            "Draft a letter to stop the monthly payments",
            "<ask_user_answer id=\"ask-1\">Question: 每天 9:00 把待办列给我 Selected: - 取消</ask_user_answer>"})
    void ordinaryMessagesGetNoUnclearSentence(String text) {
        assertEquals("", StandingRequest.unclearNotice(text), text);
    }

    @Test
    @DisplayName("对抗输入（每种 200 字）很快返回：没有灾难性回溯")
    void adversarialInputsReturnQuickly() {
        List<String> units = List.of("我要你", "你可以能", "每天", "每周一二三四五", "每天9:00", "每天9点把", "9:00", "帮我把列", "每天9:00你就都先再",
                "以后请你", "每月十", "“", "每天9:00把给", "every day ", "every day at 9:00 ", "please can you ", "send me ", "at 9 ", "set up a daily ", "9:00 am ", "every month on the 5 ", "send every day, ",
                "，不用算", "不用写", "，别的不用算", "取消", "交办", "取消每", "的提醒都", ", don't list ", ", don't add x", "cancel ", "stop daily ");
        // 上限只用来发现指数级回溯（那会跑上几分钟以上），正常是毫秒级
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            for (String u : units) {
                for (String head : List.of("", "每天9:00", "每", "send me ")) {
                    String s = (head + u.repeat(200)).substring(0, 200);
                    StandingRequest.matchesTypedMessage(s);
                    StandingClock.read(s);
                    StandingRequest.unclearNotice(s);
                    StandingClock.read(s.substring(0, 199) + "！");
                }
            }
        });
    }

    /** 走查用：逐句打印是否给提示、读出的频率与时间。 */
    @Test
    void printTheReviewTable() {
        for (String s : REVIEW.split("｜")) {
            boolean hint = StandingRequest.matchesTypedMessage(s);
            System.out.println("[REVIEW] " + hint + " | " + reading(s) + " | " + (hint && !StandingRequest.unsupportedNote(s).isEmpty() ? "ask" : "-") + " | " + s);
        }
    }

    private static final String REVIEW = "每天 02:56 把〈泊舟建材诉临川置业买卖合同纠纷〉这周要办的事列给我｜每天早上 9 点把〈衡川重工〉这周要办的事列给我｜以后每天 9:00 提醒我看一下〈衡川重工〉的期限｜每周一上午 9 点帮我整理〈泊舟建材〉的进展｜每个工作日下午 6 点，告诉我三个案件明天有什么安排｜帮我定个定时：每天 8:30 把所有案件的待办发我｜以后〈衡川重工〉对方每发来材料，先帮我列要点｜每周五下班前给我一份〈砚川物流〉本周小结｜每天早上看一眼有没有新进来的文件，有的话告诉我｜我想让你每天 9 点自动把今天要做的事列出来｜每月 1 号上午 10 点提醒我核对〈砚川物流〉的租金付款｜Every day at 9:00, list what needs doing this week on Matter A for me｜Remind me every Monday at 9 am to review Matter B｜From now on, whenever the other side sends new material on Matter A, summarise the key points first｜Each weekday at 6 pm tell me what is scheduled for tomorrow across my matters｜Set up a daily task: at 8:30 send me my to-dos｜每天 9 点开庭的案子有哪些｜被告每月 5 日 10:00 付款，算一下欠多少｜合同约定每月 5 日 10:00 前付款，逾期怎么算｜他每天早上 8 点到岗，算加班吗｜Which hearings start at 9:00 every day?｜The tenant pays every month on the 5th at 10:00; how much is overdue?｜每天 3 点和 5 点各提醒我一次｜每周一和周四 9:00 给我进展｜每天下午看一下邮件｜每个工作日下午 6 点告诉我明天的安排｜Each weekday at 6 pm tell me tomorrow's schedule｜每天早上 9 点告诉我今天要办的事｜每月 5 号上午 9 点把本月账单整理给我｜Every month on the 1st at 9 am send me a summary";
}
