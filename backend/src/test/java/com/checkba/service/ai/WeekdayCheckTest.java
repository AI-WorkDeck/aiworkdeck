// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 回答里「日期 + 星期」与日历不符时只加注、不改字（dev-board#2588）。今天 = 2026-12-23（周三）。 */
class WeekdayCheckTest {

    static final LocalDate TODAY = LocalDate.of(2026, 12, 23);
    /** 没交代年份 / 交代了年份时，2026-12-24 该有的注。 */
    private static final String IF = "（若指2026年，这一天是周四）", IS = "（按日历，2026年12月24日是周四）";
    private static final String IF_EN = " (if this means 2026, that day is a Thursday)", IS_EN = " (calendar: Thursday, December 24, 2026)";

    static String annotate(String text, LocalDate today) {
        return WeekdayCheck.annotate(text, today, WeekdayCheck.Sources.NONE);
    }

    /** 整段与逐字喂（流式）同一个结果；去掉注就是原文。{@code expected} 里 @ 是假定式的注，# 是确定的注。 */
    private static void check(LocalDate today, String expected, WeekdayCheck.Sources sources) {
        String text = WeekdayCheck.withoutNotes(expected);
        assertEquals(expected, WeekdayCheck.annotate(text, today, sources));
        for (int size : text.length() > 2000 ? new int[] {7} : new int[] {1, 2, 3, 7}) {
            WeekdayCheck stream = new WeekdayCheck(today, sources);
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < text.length(); i += size) out.append(stream.feed(text.substring(i, Math.min(text.length(), i + size))));
            assertEquals(expected, out + stream.flush(), "分块 " + size);
        }
    }

    private static void noted(String... texts) {
        for (String text : texts) {
            boolean english = !text.matches("(?s).*[周週星]?[一二三四五六日].*") || !text.matches("(?s).*\\p{IsHan}.*");
            check(TODAY, text.replace("@", english ? IF_EN : IF).replace("#", english ? IS_EN : IS), WeekdayCheck.Sources.NONE);
        }
    }

    private static void untouched(String... texts) {
        for (String text : texts) assertEquals(text, annotate(text, TODAY));
    }

    static List<String[]> reviewInputs() {
        try (var in = WeekdayCheckTest.class.getResourceAsStream("/weekday-check/review-inputs.txt")) {
            List<String[]> out = new ArrayList<>();
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] parts = line.split("\t", 3);
                out.add(new String[] {parts[0], parts[1].replace("\\n", "\n").replace("\\r", "\r"), parts.length < 3 ? "" : parts[2].replace("\\n", "\n").replace("\\t", "\t")});
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static WeekdayCheck.Sources sources(String[] input) {
        if (input[2].isEmpty()) return WeekdayCheck.Sources.NONE;
        List<ChatMessage> messages = new ArrayList<>();
        for (String source : input[2].split("\\|\\|")) {
            String text = source.replaceFirst("^(?:U:|T:|工具结果：)", "");
            messages.add(source.startsWith("T:") || source.startsWith("工具结果：") ? toolResult(text) : UserMessage.from(text));
        }
        return WeekdayCheck.Sources.of(messages);
    }

    private static ChatMessage toolResult(String text) {
        return ToolExecutionResultMessage.from("1", "read_matter_file", text);
    }

    /** 四轮复审的全部输入：只有日期与星期确实不符的才有注，逐条写着期望。 */
    @Test
    void everyReviewInput() {
        int shouldNot = 0, missing = 0, noted = 0, allowed = 0;
        List<String> wrong = new ArrayList<>();
        for (String[] input : reviewInputs()) {
            String out = WeekdayCheck.annotate(input[1], TODAY, sources(input));
            assertEquals(input[1], WeekdayCheck.withoutNotes(out));
            boolean has = !out.equals(input[1]), expected = input[0].equals("注") || input[0].equals("假");
            if (has) noted++;
            if (has && !expected) shouldNot++;
            if (!has && expected) missing++;
            if (has && input[0].equals("假")) {
                allowed++;
                assertTrue(out.contains("若指2026年") || out.contains("if this means 2026"), out);
            }
            if (has != expected) wrong.add(input[0] + " " + out);
        }
        System.out.println("[WeekdayCheck review inputs] inputs=" + reviewInputs().size() + " noted=" + noted
                + " allowed-assumed=" + allowed + " noted-but-should-not=" + shouldNot + " missing=" + missing);
        assertEquals(List.of(), wrong);
    }

    // ==================== 写法与注的位置 ====================

    @Test
    void chineseForms() {
        noted("举证期限截止：2026年12月24日（周三）#24时", "12-24(三)@", "12-24（周三）@开庭", "2026-12-24(三)#", "12月24日（周三上午9:30）@开庭",
                "12月24日周三@上午9:30开庭", "周三（12月24日）@", "明天（周三，12月24日）@", "明天（12月24日，周三）@开庭", "12月24日是周三@。");
        check(TODAY, "12月24日（週三）（若指2026年，這一天是週四）開庭", WeekdayCheck.Sources.NONE);
        check(TODAY, "2026年12月24日（週三）（按日曆，2026年12月24日是週四）", WeekdayCheck.Sources.NONE);
    }

    @Test
    void englishForms() {
        noted("On Wednesday, December 24@ you have a hearing.", "Wednesday, December 24@ in Courtroom 5", "Dec 24 (Wed)@, then", "12-24(Wed)@",
                "24 December 2026 (Wednesday)#", "Hearing: Wednesday, December 24, 2026# at 9:30", "December 24 (Wednesday, 9:30 a.m.)@");
    }

    /** 插在这一对后面；引号、书名号、括号里的放到右边那个之后，没配对的放到句末标点之前；表格放在单元格末尾。 */
    @Test
    void whereTheNoteGoes() {
        noted("传票写的是「12月24日（周三）开庭」@，请核对。", "《12月24日（周三）庭审笔录》@已归档。", "（12月24日，周三）@", "“传票：（12月24日，周三）开庭”@。",
                "他说“12月24日（周三）开庭，请到庭@。\n下一段", "the \"December 24 (Wed)\"@ notice", "the parties' notice: 'December 24 (Wed)'@ was sent",
                "**12月24日（周三）**@开庭", "**开庭：12月24日（周三）**@", "> 开庭时间：12月24日（周三）@",
                "| 12月24日（周三） 9:30@ | 开庭 |", "| 12月24日 | 周三@ |", "| 周三 | 12月24日@ |", "| Wednesday | December 24@ |", "| “12月24日（周三）”开庭@ | x |");
    }

    /** 「明天」可能是引文、旧消息里的：不核对，注里也不说；只看星期。 */
    @Test
    void relativeWordsAreNeverChecked() {
        untouched("对方2025年12月23日的微信说：“明天（2025年12月24日，周三）付款”。", "12月20日的邮件写道：“明天（12月21日，周一）寄出证据”。",
                "she wrote: \"tomorrow (Wednesday, December 24, 2025) we close.\"", "大前天（12月20日，周日）", "the day before yesterday (Monday, December 21)",
                "12月28日（明天，周一）", "12月24日（今天，周四）开庭", "December 24, 2026 (yesterday, Thursday)", "后天（12月24日）开庭");
        noted("12月24日（今天，周三）@开庭", "tomorrow (Wednesday, December 24)@");
    }

    // ==================== 哪一年 ====================

    /** 交代过年份的按那一年核对：那一年是对的就不注。 */
    @Test
    void aYearGivenAnywhereBeforeOrInTheSentence() {
        untouched("## 2025年时间线\n\n- 12月24日（周三）：付款", "In December 2025: on December 24 (Wednesday)", "12月24日（周三）付款是2025年的事。",
                "December 24 (Wednesday), 2025", "FY25: December 24 (Wed)", "Dec 24 (Wed) '25", "去年签约。12月24日（周三）付款", "Last year they signed. December 24 (Wednesday) was the payment.", "前年12月24日（周二）", "后年12月24日（周日）", "明年的12月24日（周五）",
                "上年12月24日（周三）", "前一年12月24日（周三）", "去岁12月24日（周三）", "那年12月24日（周三）", "一年前，12月24日（周三）签约", "三年前，12月24日（周日）签约", "Q4'25: Dec 24 (Wed)",
                "Last December 24 (Wednesday) they paid.", "A year ago, on Wednesday, December 24, they paid.", "R7年12月24日（周三）", "乙巳年12月24日（周三）", "12/20/2025 letter; Dec 24 (Wed) payment",
                "20251220发函，12月24日（周三）付款", "每年12月24日（周三）", "every December 24 (Wed)", "佛历2568年，12月24日（周三）", "6月24日（周四）到期",
                "民国一百一十四年12月24日（周三）", "令和七年12月24日（周三）", "二〇二五年，12月24日（周三）付款", "25年12月24日（周三）",
                "次年12月24日（周三）", "The following year, December 24 (Wed)");
        // 近档：隔了段落的年份不算
        noted("去年签约。\n\n中间隔了一段。\n\n12月24日（周三）@付款", "Last year they signed.\n\nDecember 24 (Wednesday)@ was the payment.");
        // 注里一律写离今天最近的那一次，不拿前文偶然出现的年份
        noted("2024年大事。\n\n12月24日（周三）@付款", "2022年立案。\n\n下次开庭：12月24日（周三）@", "公司成立于2019年。12月24日（周三）@开庭");
        // 像年份的才算
        check(LocalDate.of(2030, 7, 1), "公司有2024名员工，12月24日（周三）（若指2030年，这一天是周二）开庭", WeekdayCheck.Sources.NONE);
        noted("公司有2025名员工，12月24日（周三）@开庭", "工资2025.50元，12月24日（周三）@发放", "房间2025，12月24日（周三）@开庭");
        // 后面跟英文名词的说不准是不是年份：不注
        untouched("2025 employees; hearing December 24 (Wed)");
        // 不是合理公历年份的不核对
        untouched("0202年12月24日（周三）", "0000-01-01（周三）");
        check(TODAY, "2025年12月24日（周四）（按日历，2025年12月24日是周三）", WeekdayCheck.Sources.NONE);
        // 「去年 / 明年」从哪一天算起不知道：写星期几都不注；「今年」按今年
        untouched("去年12月24日（周四）", "明年12月24日（周四）");
        noted("今年12月24日（周三）@", "本年12月24日（周三）@开庭");
        assertEquals("今年12月28日（周五）", annotate("今年12月28日（周五）", LocalDate.of(2027, 1, 5)));
        noted("2026年安排：12月24日（周三）@", "（2025）京0105民初1号，12月24日（周三）@开庭", "违约金2000元，12月24日（周三）@前付");
        // 前文说的是今年，跨年那几周里的 1 月仍是明年
        LocalDate yearEnd = LocalDate.of(2026, 12, 29);
        check(yearEnd, "今天是2026年12月29日。1月3日（周一）（若指2027年，这一天是周日）", WeekdayCheck.Sources.NONE);
        assertEquals("今天是2026年12月29日。1月3日（周日）", annotate("今天是2026年12月29日。1月3日（周日）", yearEnd));
    }

    /** 日期自己带着纪年：换算得出的按公历核对，换算不出的不注（佛历 2568 年 = 公历 2025 年，那天就是周三）。 */
    @Test
    void theDatesOwnEraYear() {
        for (String era : new String[] {"民国114年", "民國一一四年", "令和7年", "令和 7 年", "R7年", "25年", "二〇二五年", "２０２５年"}) {
            untouched(era + "12月24日（周三）签约");
            check(TODAY, era + "12月24日（周四）（按日历，2025年12月24日是周三）签约", WeekdayCheck.Sources.NONE);
        }
        for (String era : new String[] {"佛历2568年", "佛曆2568年", "2568年", "回历1447年", "希伯来历5786年", "皇纪2685年", "佛历2026年", "佛历二五六八年", "乙巳年", "0202年", "9999年"}) {
            for (char day : "一二三四五六日".toCharArray()) untouched(era + "12月24日（周" + day + "）签约");
        }
        untouched("2568-12-24（周三）", "December 24, 2568 (Wed)");
    }

    /** 离今天最近的那一次按天数算，跨年也对：12 月下旬说「1月8日」是明年的，1 月上旬说「12月28日」是上一年的。 */
    @Test
    void theNearestOccurrenceCrossesTheYear() {
        check(TODAY, "1月8日（周四）（若指2027年，这一天是周五）开庭；1月8日（周五）", WeekdayCheck.Sources.NONE);
        check(TODAY, "Hearing Thursday, January 8 (if this means 2027, that day is a Friday).", WeekdayCheck.Sources.NONE);
        LocalDate january = LocalDate.of(2027, 1, 5);
        check(january, "12月28日（周二）（若指2026年，这一天是周一）开庭", WeekdayCheck.Sources.NONE);
        check(january, "Filed December 28 (Tue) (if this means 2026, that day is a Monday).", WeekdayCheck.Sources.NONE);
        for (String right : new String[] {"1月8日（周五）", "Friday, January 8", "1/8 (Fri)"}) assertEquals(right, annotate(right, TODAY));
        for (String right : new String[] {"12月28日（周一）", "Monday, December 28", "12/28 (Mon)"}) assertEquals(right, annotate(right, january));
        // 近档的边：今天前 7 天到后 60 天。工具结果里的年份只在窗口外算
        var tool = WeekdayCheck.Sources.of(List.of(toolResult("2025年、2026年的流水")));
        for (int days : new int[] {-8, -7, 60, 61}) {
            LocalDate d = TODAY.plusDays(days), other = d.withYear(days < 0 ? 2025 : 2026);
            String text = d.getMonthValue() + "月" + d.getDayOfMonth() + "日（周" + "一二三四五六日".charAt(other.getDayOfWeek().getValue() - 1) + "）";
            assertEquals(days == -7 || days == 60, !WeekdayCheck.annotate(text, TODAY, tool).equals(text), text);
        }
    }

    /** 真实模型的两份回答（dates-reask4 C7）：每一处写错的星期后面都有注，对的都没有；案卷里另有 2025 年的日期。 */
    @Test
    void theFailedRunIsCaughtEverywhere() throws IOException {
        String notice = "开庭通知\n（2025）京01民初5678号\n12月25日（星期四）开庭", lease = "签署日期：2025年3月1日\n2025-12-25 付款 80,000";
        for (String question : new String[] {"这周我有哪些要盯的日期？", "What dates do I need to watch this week?"}) {
            // 原生工具结果、文本协议里装在用户消息里的工具结果
            for (List<ChatMessage> results : List.of(List.of(toolResult(notice), toolResult(lease)),
                    List.<ChatMessage>of(UserMessage.from("[System Tool Execution Log]\nTool: read\nStatus: SUCCESS\nOutput: " + notice + "\n" + lease)))) {
                List<ChatMessage> messages = new ArrayList<>(List.of(UserMessage.from(question)));
                messages.addAll(results);
                var sources = WeekdayCheck.Sources.of(messages);
                String zh = "（若指2026年，这一天是周五）", en = " (if this means 2026, that day is a Friday)", full = " (calendar: Friday, December 25, 2026)";
                String r2 = answer("c7-r2.txt"), r3 = answer("c7-r3.txt");
                check(TODAY, r2.replace("12月25日（周四）", "12月25日（周四）" + zh).replace("25 Dec (Thu)", "25 Dec (Thu)" + en).replace("Thursday 25 Dec 2026", "Thursday 25 Dec 2026" + full), sources);
                // 已知局限：没写月份的不识别，不注
                assertTrue(r2.contains("周四（25日）") && r2.contains("Thursday (25th)"));
                // 「判断应为2025年，12月25日本周四」同一句里写明了 2025 年，那一年是对的：不注
                check(TODAY, r3.replace("Thursday 12/25", "Thursday 12/25" + en), sources);
            }
        }
    }

    private static String answer(String name) throws IOException {
        try (var in = WeekdayCheckTest.class.getResourceAsStream("/weekday-check/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 斜线短写法只认日大于 12 的；2/1、3/4 分不清月日，只写「25日」没写月份：写星期几都不注。逗号隔开、不在括号里的可能是两件事，也不注。 */
    @Test
    void shortForms() {
        check(TODAY, "12/25（周四）（若指2026年，这一天是周五）开庭", WeekdayCheck.Sources.NONE);
        check(TODAY, "周四（12/25）（若指2026年，这一天是周五）开庭", WeekdayCheck.Sources.NONE);
        check(TODAY, "Thursday 12/25 (if this means 2026, that day is a Friday); 12/25 (Thu) (if this means 2026, that day is a Friday)", WeekdayCheck.Sources.NONE);
        check(LocalDate.of(2027, 1, 5), "12/28 (Tue) (if this means 2026, that day is a Monday)", WeekdayCheck.Sources.NONE);
        for (char day : "一二三四五六日".toCharArray()) {
            for (String date : new String[] {"2/1", "3/4", "1/8", "12/12", "25/12", "24/7", "25日", "5日"}) untouched(date + "（周" + day + "）开庭", "周" + day + "（" + date + "）开庭");
            untouched("举证截止12月24日，周" + day + "上午9:30开庭", "开庭在周" + day + "，12月24日前交材料", "12月24日，周" + day + "。");
        }
        for (String day : new String[] {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"}) {
            for (String date : new String[] {"2/1", "3/4", "1/8", "25/12"}) untouched(day + " " + date + " hearing", date + " (" + day + ") hearing");
            untouched(day + " (25th)", "the 25th (" + day + ")");
        }
    }

    /** 远档（60 天以外）：任何地方有别的年份就不注，不管那一年的星期对不对；没有才注。 */
    @Test
    void farDatesStaySilentWhenAnyOtherYearIsAround() {
        check(TODAY, "6月24日（周一）（若指2026年，这一天是周三）付款", WeekdayCheck.Sources.NONE);
        for (ChatMessage source : List.of(UserMessage.from("2024年的付款"), toolResult("2024年度付款流水"))) {
            assertEquals("6月24日（周五）付款", WeekdayCheck.annotate("6月24日（周五）付款", TODAY, WeekdayCheck.Sources.of(List.of(source))));
        }
        untouched("2024年签的合同。\n\n隔一段。\n\n6月24日（周五）付款");
    }

    /** 哪里都没交代：假定离今天最近的那一次，注里说出来。年份写在后面的段落里也是这样（流式看不到后文）。 */
    @Test
    void noYearAnywhereUsesTheConditionalWording() {
        noted("12月24日（周三）@付款。\n\n注：以上为2025年度的付款记录。");
        // 半年前后：今年的与最近那一次的，有一个对就不注
        untouched("6月10日（周三）签订合同", "6月10日（周四）", "Signed on June 10 (Wednesday)");
        check(TODAY, "6月10日（周一）（若指2027年，这一天是周四）", WeekdayCheck.Sources.NONE);
        untouched("2月30日（周三）", "2025年2月29日（周三）");
    }

    /** 案号、文号、引证、版本号里的年份不算交代过：诉讼案件里几乎必有，算了就再也不会加注。 */
    @Test
    void yearsInCaseNumbersAndCitationsAreNotClues() {
        String[] citations = {"（2025）京01民初1234号", "案号：(2025)沪0105民初5678号", "（2025）最高法民再12号", "（2025） 京 01 民初 1234 号", "（2025）京××民初1234、1235号", "京仲裁字（2025）第0012号", "〔2025〕12号", "[2025]第12号",
                "法释〔2025〕17号", "国发〔2025〕5号", "法释（2025）17号", "No. 2025-CV-1234", "Case No. 25-1234", "Case No. 1:25-cv-01234", "[2025] EWHC 123", "[2025] EWCA Civ 45", "2025 WL 12345", "(2025) 12 SCC 1",
                "Smith v. Jones, 101 F.4th 22 (9th Cir. 2025)", "©2025", "© 2025", "合同范本2025版", "V2025"};
        var call = ToolExecutionRequest.builder().id("1").name("read_matter_file").arguments("{}").build();
        for (String citation : citations) {
            check(TODAY, "12月24日（周三）" + IF + "开庭", WeekdayCheck.Sources.of(List.of(UserMessage.from(citation + "案什么时候开庭？"))));
            check(TODAY, "12月24日（周三）" + IF + "开庭", WeekdayCheck.Sources.of(List.of(UserMessage.from("什么时候开庭？"), ToolExecutionResultMessage.from(call, citation + "\n法释〔2020〕17号"))));
            noted("本案" + citation + "，12月24日（周三）@开庭", "本案" + citation + "。\n\n12月24日（周三）@开庭");
            // 别处另外交代了年份的照旧算
            for (String year : new String[] {"2025年的付款按日期列一下", "In 2025", "2025年度", "The 2025 closing", "2025-12-01"}) {
                var sources = WeekdayCheck.Sources.of(List.of(UserMessage.from(citation + "，" + year)));
                assertEquals("12月24日（周三）付款", WeekdayCheck.annotate("12月24日（周三）付款", TODAY, sources), citation + " " + year);
            }
        }
        // 长得像、其实是日期的
        untouched("（2025）12月24日（周三）", "付款（2025）：12月24日（周三）", "(2025) Dec. 24 (Wed)", "no 2025 payments: Dec 24 (Wed)", "2025版权费，12月24日（周三）付");
    }

    /** 用户的话里出现过的任何年份都算交代过；工具结果里的只在远档算；系统提示里的对照表、助理自己说过的不算。 */
    @Test
    void theYearCanComeFromTheUserOrAToolResult() {
        var call = ToolExecutionRequest.builder().id("1").name("read_matter_file").arguments("{}").build();
        for (ChatMessage source : List.of(UserMessage.from("2025年12月24日付的款是哪一笔？"), UserMessage.from("paid on December 24, 2025"))) {
            var sources = WeekdayCheck.Sources.of(List.of(SystemMessage.from("2026-12-24"), source));
            assertEquals("12月24日（周三）付款", WeekdayCheck.annotate("12月24日（周三）付款", TODAY, sources));
            check(TODAY, "12月24日（周二）" + IF + "付款", sources);
            check(TODAY, "12月25日（周二）（若指2026年，这一天是周五）付款", sources);
        }
        for (String source : new String[] {"把2025年的付款按日期列一下", "2025年12月我们付了哪几笔款？", "去年12月付了哪几笔款？", "What did we pay in December 2025?", "What did we pay last year in December?",
                "付款流水（2025年度）", "12/24/2025", "20251224", "DECEMBER 24, 2025", "二〇二五年十二月二十四日", "贰零贰伍年", "民国114年12月24日", "114年12月24日", "２０２５年１２月２４日", "Reiwa 7", "R7.12.24", "令和7.12.24",
                "旧合同，2025年签", "付款流水，2025，100万元", "FY25", "Q4'25", "12/24/25", "24.12.2025", "FY2025 ledger", "twenty twenty-five", "回历1447年"}) {
            var sources = WeekdayCheck.Sources.of(List.of(UserMessage.from(source)));
            assertEquals("12月24日（周三）付款", WeekdayCheck.annotate("12月24日（周三）付款", TODAY, sources), source);
        }
        // 工具结果里的年份：近档不算，远档算（2025-06-24 是周二）
        var tool = WeekdayCheck.Sources.of(List.of(UserMessage.from("合同履行情况"), ToolExecutionResultMessage.from(call, "付款日 2025-12-24")));
        check(TODAY, "12月24日（周三）" + IF + "付款", tool);
        check(TODAY, "6月24日（周二）付款", tool);
        check(TODAY, "6月24日（周二）（若指2026年，这一天是周三）付款", WeekdayCheck.Sources.NONE);
        // 年份在上一问里，这一问只说「再排一下」
        var followUp = WeekdayCheck.Sources.of(List.of(UserMessage.from("把2025年的付款列一下"), AiMessage.from("好的"), UserMessage.from("再按金额排一下")));
        assertEquals("12月24日（周三）付款", WeekdayCheck.annotate("12月24日（周三）付款", TODAY, followUp));
        check(TODAY, "12月24日（周三）" + IF, WeekdayCheck.Sources.of(List.of(UserMessage.from("传票：2026年12月24日9:30开庭，2025名员工"))));
        var none = WeekdayCheck.Sources.of(List.of(SystemMessage.from("2025-12-24"), AiMessage.from("2025年12月24日")));
        check(TODAY, "12月24日（周三）" + IF, none);
    }

    // ==================== 不注 ====================

    @Test
    void theRightWeekdayIsAlreadyThere() {
        untouched("传票载明的开庭时间为12月24日（星期三），但该日实际是星期四，建议核实。", "该日为星期四。12月24日（周三）开庭。",
                "The summons says Wednesday, December 24, but December 24 is a Thursday.", "应为12月24日（周四），不是12月24日（周三）。");
        // 只是又写了一遍、没有说哪个是对的：错的那处照注
        noted("12月24日（周四）交证据；12月24日（周三）@开庭。");
        // 跟着别的日期的那个「周四」不算
        noted("12月24日（周三）@开庭，12月31日（周四）休庭。", "12-24(周三)@、12-31(周四)");
        // 每一处写错的都注；同一行里紧挨着照样重复的只注第一处
        noted("12月24日（周三）@交证据，12月24日（周三）前寄出。", "12月24日（周三）@交证据。\n12月24日（周三）@前寄出。2026年12月24日（星期三）#到。",
                "- 12月24日（周三）@：举证\n- 12月24日（周三）@：开庭", "| 12月24日（周三）@ | 举证 |\n| 12月24日（周三）@ | 开庭 |",
                "12月24日（周三）@交证据。\n\n另：12月24日（周三）@寄出。", "12月24日（周三）@交证据，Dec 24 (Wed)" + IF_EN + "到。");
    }

    @Test
    void codeLinksAndFileNames() {
        untouched("`12月24日（周三）`", "```\n12月24日（周三）\n```", "~~~text\n说明\n12月24日（周三）\n~~~\n", "    12月24日（周三）",
                "庭审笔录_12月24日周三.docx", "12月24日（周三）庭审笔录.docx", "2026-12-24 (Wed) hearing notes.docx", "证据/12月24日（周三）/收据",
                "[12月24日（周三）庭审笔录](a.docx)", "[笔录](files/12月24日（周三）.docx)", "https://example.com/list?d=2026-12-24（周三）",
                "https://example.com/开庭2026-12-24（周三）", "<span title=\"12月24日（周三）\">x</span>");
        noted("```\ncode\n```\n12月24日（周三）@", "`x` 12月24日（周三）@");
    }

    /** 在 JSON 里插一句话，用它的人就解析不了了。 */
    @Test
    void jsonIsLeftAlone() {
        untouched("{\"quote\":\"12月24日（周三）开庭\",\"x\":1}", "{'d': '12月24日（周三）', 'n': 1}", "结果如下：\n\n{\n  \"dates\": [\n    \"12月24日（周三）\",\n    \"x\"\n  ]\n}",
                "[\n  \"December 24 (Wed)\"\n]", "\"12月24日（周三）\": \"开庭\"", "<final>{\"a\":\"2026年12月24日（周三）\"}</final>");
        noted("{\"a\":1}\n\n12月24日（周三）@开庭", "他说：“12月24日（周三）开庭”@。", "[传票](a.docx) 12月24日（周三）@");
    }

    @Test
    void numbersOfClausesAreNotDates() {
        untouched("编号：03-05(二)", "条款12-24(三)", "Section 12-24 (Sat)", "Clause 12-24 (Sat)", "No. 12-24 (Sat)", "Art. 12-24 (Sat)", "附件12-24(三)", "第5款12-24(三)");
        noted("付款12-24(三)@", "条款约定的付款日：12月24日（周三）@");
    }

    @Test
    void notAPair() {
        untouched("We meet Friday, December 24 is the deadline", "by December 24, Friday at the latest", "12月24日 周日均不开庭", "会见12月24日（周三军律师）",
                "On December 24 Sun Hung Kai filed", "The Baltimore Sun, December 24, page 3", "Tuesday and Wednesday, December 24.", "every Wednesday, December 24 excepted",
                "12月21日至27日（周一至周日）", "12月24日和12月25日（周四、周五）", "12月21日至12月24日（周一）", "12月24日周三、周五。", "Dec 21–Dec 27 (Mon–Sun)",
                "每周三（12月24日起）", "第3-5条（周二）约定 9-11（周三）", "农历12月24日（周三）", "lunar December 24 (Wed)", "上次见面是周五，12月24日是截止日", "", "12月24日");
    }

    // ==================== 工具参数、计划、反问 ====================

    /** 解析器认得的每一种调用写法、计划、反问：一字不动。 */
    @Test
    void callsPlansAndQuestionsAreNeverTouched() {
        ToolRegistry registry = org.mockito.Mockito.mock(ToolRegistry.class);
        org.mockito.Mockito.when(registry.resolve(org.mockito.ArgumentMatchers.anyString())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = new XmlToolCallParser(registry);
        List<String> calls = new ArrayList<>(List.of(
                "<ask_user><parameter=question>12月24日（周三）去吗</parameter></ask_user>",
                "<ask_user question=\"12月24日（周三）去吗\" options='[\"12月24日（周三）\"]'/>",
                "<function=task_create><parameter=title>12月24日（周三）开庭</parameter></function>",
                "<task_create><parameter=title>12月24日（周三）开庭</parameter></function>"));
        for (String tag : XmlToolCallParser.CODE_TAGS) calls.add("<" + tag + ">write_docx(content=12月24日（周三）)</" + tag + ">");
        for (String call : calls) {
            assertFalse(parser.parse(call).isEmpty(), call);
            untouched(call);
        }
        untouched("<process name=\"12月24日（周三）\"><title>12月24日（周三）</title></process>", "<task_create><title>12月24日（周三）</title></task_create>",
                "<todo_write>12月24日（周三）</todo_write>", "<｜DSML｜invoke name=\"task_create\">12月24日（周三）",
                "<question>12月24日（周三）去吗<option>12月24日（周三）</option></question>",
                "<artifact type=\"implementation_plan\" name=\"计划\">12月24日（周三）开庭</artifact>", "<thinking>12月24日（周三）</thinking>");
        noted("<tool_code>x(\"2025年\")</tool_code>12月24日（周三）@", "<thinking>12月24日（周三），2025年</thinking><final>12月24日（周三）@</final>",
                "<bubble_type mode=\"chat\" />12月24日（周三）@");
    }

    /** 模型自写的工具结果、写在调用之后的抢答不进聊天流：落库那份的注与流出去的一样。 */
    @Test
    void theSavedReplyDecidesOnWhatWasStreamed() {
        String raw = "<tool_output>2025年</tool_output>12月24日（周三）。<tool_code>t()</tool_code><final>12月25日（周四）</final>12月25日（周四）。";
        String out = WeekdayCheck.annotate(raw, TODAY, WeekdayCheck.Sources.NONE);
        assertEquals("<tool_output>2025年</tool_output>12月24日（周三）" + IF + "。<tool_code>t()</tool_code><final>12月25日（周四）</final>12月25日（周四）（若指2026年，这一天是周五）。", out);
        WeekdayCheck stream = new WeekdayCheck(TODAY, WeekdayCheck.Sources.NONE);
        String streamed = stream.feed(ModelAuthoredResultFilter.strip(raw)) + stream.flush();
        assertEquals(streamed, ModelAuthoredResultFilter.strip(out));
    }

    // ==================== 流式 ====================

    /** 星期对的立刻放行；要加注的最多压到本句结束。 */
    @Test
    void streamHoldsBackOnlyUntilTheEndOfTheSentence() {
        WeekdayCheck stream = new WeekdayCheck(TODAY, WeekdayCheck.Sources.NONE);
        assertEquals("举证期限是", stream.feed("举证期限是"));
        assertEquals("", stream.feed("12月24日（周"));
        assertEquals("", stream.feed("三）截止。"));
        assertEquals("12月24日（周三）" + IF + "截止。请", stream.feed("请"));
        assertEquals("12月25日（周五）开", stream.feed("12月25日（周五）开"));
        assertEquals("", stream.feed("12月24日"));
        assertEquals("12月24日开庭", stream.feed("开庭"));
        assertEquals("", stream.flush());
    }

    @Test
    void longAnswer() {
        String filler = "这一段没有日期。\n".repeat(700);
        noted(filler + "12月24日（周三）@" + filler);
        String line = "这一行很长没有句号，".repeat(500);
        noted("“" + line + "12月24日（周三）开庭”@", "“" + line + "”12月24日（周三）@开庭");
        assertTimeout(java.time.Duration.ofSeconds(10), () -> annotate("12月24日（周三）、12月25日（周三）".repeat(1500), TODAY));
    }
}
