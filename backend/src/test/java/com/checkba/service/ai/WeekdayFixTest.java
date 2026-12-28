// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 日期后面括号里的星期（dev-board#2662）：日期自己写着四位数年份的才对照日历改对，没写年份的从不碰；逐字流与整段结果相同。 */
class WeekdayFixTest {

    private static final String SUMMONS = "应到时间：2026年12月29日上午9时30分\n本案举证期限至2026年12月28日24时止";

    /** 整段的结果；顺便核对逐字、随机切开喂进去与它相同，再过一遍不再变。 */
    private static String fix(String materials, String text) {
        String whole = WeekdayFix.fix(text, WeekdayFix.Sources.ofTexts(materials));
        Random random = new Random(text.hashCode());
        for (int round = 0; round < 4; round++) {
            WeekdayFix stream = new WeekdayFix(WeekdayFix.Sources.ofTexts(materials));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < text.length(); ) {
                int to = round == 0 ? i + 1 : Math.min(text.length(), i + 1 + random.nextInt(9));
                out.append(stream.feed(text.substring(i, to)));
                assertTrue(text.substring(0, to).length() - out.length() <= WeekdayFix.HOLD + WeekdayFix.LOOK + 8 * count(text), "holds one bracket and the rest of its sentence at most");
                i = to;
            }
            assertEquals(whole, out + stream.flush(), text);
        }
        assertEquals(whole, WeekdayFix.fix(whole, WeekdayFix.Sources.ofTexts(materials)), "twice: " + text);
        return whole;
    }

    private static int count(String text) {
        return text.split("[（(]", -1).length;
    }

    private static void same(String materials, String... texts) {
        for (String text : texts) assertEquals(text, fix(materials, text));
    }

    @Test
    @DisplayName("手机那句：写着年份就改对，有没有材料都一样；没写年份，材料里有这一天也不动")
    void thePhoneSentence() {
        for (String m : new String[] {"", SUMMONS}) {
            assertEquals("举证期限截止 2026 年 12 月 28 日（周一）24 时。", fix(m, "举证期限截止 2026 年 12 月 28 日（本周日）24 时。"));
            same(m, "举证期限截止 12 月 28 日（本周日）24 时。", "举证期限至**2026年12月28日（下周一）24时**", "12 月 28 日（周一）");
        }
    }

    @Test
    @DisplayName("写了年份：中、繁、英各种写法都改对，沿用原来的字样与括号")
    void withAYear() {
        String[][] cases = {
                {"2027年1月5日（下周一）前支付", "2027年1月5日（周二）前支付"},
                {"2027 年 1 月 5 日（周一）", "2027 年 1 月 5 日（周二）"},
                {"2027-01-05（下下周周一）", "2027-01-05（周二）"},
                {"2027/1/5(星期天)", "2027/1/5(星期二)"},
                {"2027年1月5日（下個禮拜一）", "2027年1月5日（禮拜二）"},
                {"2027年1月5日（週一）前", "2027年1月5日（週二）前"},
                {"**2027年1月5日**（礼拜日），", "**2027年1月5日**（礼拜二），"},
                {"2027年1月5日 （这周日）", "2027年1月5日 （周二）"},
                {"January 5, 2027 (Monday)", "January 5, 2027 (Tuesday)"},
                {"due Jan 5, 2027 (Mon).", "due Jan 5, 2027 (Tue)."},
                {"5 January 2027 (next Monday)", "5 January 2027 (Tuesday)"},
                {"5 Jan 2027 (Mon.) at 9:30", "5 Jan 2027 (Tue) at 9:30"},
                {"2028年2月29日（周一）", "2028年2月29日（周二）"},
                {"2027年1月1日（周四）与 2026年12月31日（周五）", "2027年1月1日（周五）与 2026年12月31日（周四）"},
        };
        for (String[] c : cases) assertEquals(c[1], fix("", c[0]));
    }

    @Test
    @DisplayName("没写年份的日期从不碰：各种写法、星期对不对、年份写在别处、材料里有没有这一天的完整日期，都一样；括号也不多压")
    void aDateWithoutItsOwnYearIsNeverTouched() {
        String[] texts = {"1月5日（周三）前付款", "1 月 5 日（下周一）", "**1月5日**（星期一）", "| **1月5日（下下周一）** | 租金", "1月5日（週一）", "1月5日 （禮拜天）", "1月5日(Mon)", "Jan 5 (Mon)", "January 5 (Monday) at 9",
                "January 5th (Mon.)", "5 January (next Monday)", "5 Jan (Wed) — rent due", "2027年的安排：1月5日（周三）", "2027年，1月5日（周三）", "2027年的1月5日（周三）", "2027年付款\n- 1月5日（周三）", "1月5日（周三）付款，2027年的",
                "January 5 (Wed), 2027", "2027年1月5日（周二）、1月6日（周一）", "2027年1月5日至1月8日（周一）", "今年1月5日（周三）", "2月29日（周一）", "13月5日（周一）"};
        for (String m : new String[] {"", "于2027年1月5日前支付", "1月5日", "2026年1月5日\n2027年1月5日\n2027年1月6日\n2027年1月8日"}) same(m, texts);
        for (String text : texts) if (text.endsWith("）")) assertEquals(text.substring(0, text.length() - 1), new WeekdayFix(WeekdayFix.Sources.ofTexts()).feed(text.substring(0, text.length() - 1)), "nothing is held back");
    }

    @Test
    @DisplayName("我们自己附的日期清单、文件的更新日期不是材料：不能拿来证明年份写对了")
    void ourOwnDateListIsNotMaterial() {
        same("付款记录（2025年）\n12月30日 3万\n\n—— 以下由系统按日历算出，供你使用；不是文件原文 ——\n- 2026-12-30 星期三", "2026年12月30日（周二）付款");
        same("合同于2025年12月30日签订\n- fileId=1，传票.docx，更新于 2026-12-30", "2026年12月30日（周二）签订");
    }

    @Test
    @DisplayName("错的可能是日期：这一天材料里没有，差一两天的那一天有、又正好是这个星期 → 什么都不改")
    void theDateMayBeTheWrongOne() {
        String notice = "本案举证期限至2026年12月27日24时止";
        same(notice, "举证期限 12 月 26 日（周日）24 时", "举证期限 2026年12月26日（周日）", "2026年12月25日（本周日）", "2026年12月28日（周日）", "December 26, 2026 (Sunday)");
        same("举证期限12月27日", "2026 年 12 月 26 日（周日）");                                        // 材料没写年份也算
        assertEquals("举证期限截止 2026 年 12 月 28 日（周一）", fix(notice + "\n2026年12月28日核对", "举证期限截止 2026 年 12 月 28 日（本周日）"));
        assertEquals("2026年12月30日（周三）", fix(notice, "2026年12月30日（周日）"));          // 差三天：照改
        assertEquals("2026 年 12 月 26 日（周六）", fix(notice, "2026 年 12 月 26 日（周五）"));  // 差一天，但那天不是周五
    }

    @Test
    @DisplayName("一个字都不动：对的；括号里还有别的话；没有括号；表格；引文；文件原样这么印；别的年份与历法；代码、工具调用、思考")
    void leftAlone() {
        same("", "2026年12月28日（周一）", "2027年1月5日（周一，下周二之后的周一）", "2027年1月5日（下周一后的周二）", "2027年1月5日（周一、周二）", "2027年1月5日（明天，周一）",
                "12月28日周日", "12月28日是周日", "| 12月28日 | 周日 |", "Sunday, December 28", "2026年12月28日（Sun Yat-sen）", "12月（周日）", "第12月28日（周日）");
        same("", "通知写的是2026年12月28日（周日）", "the notice says December 28, 2026 (Sunday)", "「2026年12月28日（周日）」", "“2026年12月28日（周日）”", "《2026年12月28日（周日）会议》", "『2026年12月28日（周日）』", "\"2026年12月28日（周日）\"");
        same("开庭时间：12月27日（星期六）", "- 开庭时间：12月27日（星期六）", "2026年12月27日（星期六）");
        same("开庭时间：12月27日（星期六）", "2026年12月27日（周六）", "December 27, 2026 (Saturday)");            // 换了写法也是照抄
        same("", "2025年付款：12月24日（周三）", "去年 12月24日（周三）", "last year, December 24 (Wednesday)", "农历2026年12月28日（周日）", "佛历2568年12月24日（周三）",
                "2025或2026年12月24日（周三）", "民国115年 2026年12月24日（周三）", "令和8年 2026年12月24日（周三）", "2027年1月5日或2027年1月6日（周一）");
        same("", "`2026年12月28日（周日）`", "```\n2026年12月28日（周日）\n```", "<thinking>2026年12月28日（周日）</thinking>", "<artifact type=\"plan\">\n2026年12月28日（周日）</artifact>",
                "<tool_code>task_create({\"title\":\"2026年12月28日（周日）\"})</tool_code>2026年12月28日（周日）", "<revisions-0123abcd-0123456789ab>2026年12月28日（周日）</revisions-0123abcd-0123456789ab>");
        assertEquals("```\nx\n```\n2026年12月28日（周一）", fix("", "```\nx\n```\n2026年12月28日（周日）"));
        assertEquals("<thinking>x</thinking><final>2026年12月28日（周一）</final>", fix("", "<thinking>x</thinking><final>2026年12月28日（周日）</final>"));
    }

    /** 复审（round 2）F1：附件、打开的文档、选中的文字只在系统消息里；早先读过的文件随历史回放在模型消息里。都是材料，日期表不是。 */
    @Test
    @DisplayName("F1 材料在哪种消息里都一样：文件印错的照抄、日期可能写错的不动；系统消息里的日期表不算材料")
    void materialIsMaterialWhereverItIsCarried() {
        String file = "开庭时间 2026年12月28日（星期二）上午9:30。\n举证期限 12月29日", table = "日期对照：2026-12-28 星期一；2027-01-05 星期二";
        List<dev.langchain4j.data.message.ChatMessage> carriers = List.of(
                dev.langchain4j.data.message.SystemMessage.from(table + "\n<file id=\"1\" name=\"传票.docx\"><![CDATA[\n" + file + "\n]]></file>\n" + table),
                dev.langchain4j.data.message.SystemMessage.from("<file id=\"9\" name=\"空.txt\"><![CDATA[\nx\n]]></file><active_document id=\"1\" name=\"传票.docx\"><![CDATA[\n" + file + "\n]]></active_document>"),
                dev.langchain4j.data.message.SystemMessage.from("<active_selection id=\"1\" name=\"传票.docx\"><![CDATA[\n" + file + "\n]]></active_selection>"),
                dev.langchain4j.data.message.AiMessage.from("看过了。\n\n[Earlier result of extract_file_text]\n" + file + "\n[End of earlier result]"),
                dev.langchain4j.data.message.UserMessage.from(file),
                new dev.langchain4j.data.message.ToolExecutionResultMessage("t", "extract_file_text", file));
        for (var carrier : carriers) {
            for (String text : List.of("开庭时间 2026年12月28日（星期二）上午9:30。", "传票写 2026年12月28日（星期二），但按日历那天是周一，请向法院核实。", "2026年12月28日（周二）")) {
                assertEquals(text, WeekdayFix.fix(text, new WeekdayFix.Sources(List.of(carrier))), carrier.type() + "");
            }
        }
        // 「日期可能写错」：材料里是 12月29日，回答写成 12月28日，星期是唯一的迹象
        var dated = dev.langchain4j.data.message.SystemMessage.from(table + "<file id=\"1\" name=\"a\"><![CDATA[\n举证期限 12月29日\n]]></file>");
        assertEquals("举证期限 2026年12月28日（周二）", WeekdayFix.fix("举证期限 2026年12月28日（周二）", new WeekdayFix.Sources(List.of(dated))));
        // 围栏外面的系统消息、模型自己的话不是材料
        assertEquals("2027年1月5日（周二）前", WeekdayFix.fix("2027年1月5日（周三）前", new WeekdayFix.Sources(List.of(dev.langchain4j.data.message.SystemMessage.from(table),
                dev.langchain4j.data.message.AiMessage.from("2027年1月5日（周三）")))));
    }

    @Test
    @DisplayName("F2 年份：没写年份的不动；写了年份、材料里却只有另一年（或说不准哪一年）的这一天，星期又合那一年，错的可能是年份：不动")
    void aRightWeekdayOfAnotherYearIsNeverTouched() {
        String both = "2025年12月24日付3万，2025年12月30日付3万；期限2026年12月24日、2026年12月30日";
        for (String m : new String[] {"", both, "期限2026年12月24日、2026年12月30日"}) {
            same(m, "### 2025年付款\n- 12月24日（周三）付押金", "2025年的付款如下：\n\n| 日期 | 金额 |\n|---|---|\n| 12月24日（周三） | 3万 |", "去年的几笔：\n- 11月2日付2万\n- 12月30日（周二）付3万",
                    "12月24日（周三）付的押金，那是2025年的事", "12月24日（周三）付款（去年）", "Payments last year:\n- December 24 (Wednesday): 30,000", "December 24 (Wed), 2025");
        }
        same("合同于2026年1月8日签订", "合同1月8日（周四）签订", "Signed on January 8 (Thursday)");
        same("2025年12月30日付款", "12月30日（周二）付款", "2026年12月30日（周二）付款");
        for (String m : new String[] {"去年付款：12月30日 3万", "Payments last year: December 30"}) same(m, "2026年12月30日（周二）付款");   // 说不准是哪一年
        same("付款记录（2025年）\n12月30日 3万", "12月30日（周二）付款", "2026年12月30日（周二）付款");                                   // 材料的标题带着年份
        same("合同于2026年1月8日签订", "合同2027年1月8日（周四）签订");                                    // 年份与星期必有一个写错，说不准是哪个
        // 合「去年」不是理由：材料里就是这一天、或者根本没有这一天，照改
        for (String m : new String[] {"", SUMMONS}) assertEquals("开庭 2026年12月28日（周一）", fix(m, "开庭 2026年12月28日（周日）"));
        // 前面提到过别的年份不要紧，日期自己写着年份
        assertEquals("2025年的付款：\n- 2026年12月24日（周四）付3万", fix(both, "2025年的付款：\n- 2026年12月24日（周一）付3万"));
    }

    @Test
    @DisplayName("F3 文件印错的星期：没有括号、周 / 星期 / 礼拜 / 英文、英文先写星期、表格相邻格，都算照抄；换一天或换一个星期就不算")
    void aMisprintInTheFileIsCopiedInAnyWording() {
        for (String file : new String[] {"2026年12月28日 星期二", "2026年12月28日星期二上午9时", "2026年12月28日（礼拜二）", "2026-12-28 周二", "| 2026年12月28日 | 星期二 |", "Tuesday, December 28, 2026",
                "Tues., 28 December 2026", "December 28, 2026, Tuesday", "二〇二六年十二月二十八日（星期二）", "2026年１２月２８日（星期二）"}) {
            same(file, "2026年12月28日（星期二）", "2026年12月28日（周二）", "12月28日（礼拜二）", "December 28, 2026 (Tuesday)", "28 Dec (Tue)");
            assertEquals("2026年12月28日（周一）", fix(file, "2026年12月28日（周四）"), file);
        }
        assertEquals("2026年12月28日（周一）", fix("2026年12月28日核对。星期二开会", "2026年12月28日（周二）"));   // 隔着句号，不是它的星期
        assertEquals("2026年12月28日（周一）", fix("2025年12月28日 星期二", "2026年12月28日（周二）"));            // 文件写的是另一年
    }

    @Test
    @DisplayName("F4 这句话正在说星期写错了、改过了：不动")
    void sentencesAboutAWrongWeekdayAreLeftAlone() {
        for (String m : new String[] {"", SUMMONS, "2027年1月5日"}) {
            same(m, "已将由2027年1月5日（周一）改为2027年1月5日（周二）", "由2026年12月28日（周二）更正为12月28日（周一）。", "传票上的2026年12月28日（周二）有误，应为12月28日（周一）", "2026年12月28日（周二），应为周一",
                    "The notice gives December 28, 2026 (Tuesday), but that day is a Monday.", "December 28, 2026 (Tuesday) should read Monday", "The weekday in December 28, 2026 (Tuesday) is wrong.",
                    "2026年12月28日（周二）与日历对不上", "changed from December 28, 2026 (Tuesday) to December 28 (Monday)");
        }
        assertEquals("本周三个案件都在2026年12月30日（周三）", fix("", "本周三个案件都在2026年12月30日（周二）"));       // 「周三个」不是星期
        assertEquals("传票有误，已退回。期限2026年12月28日（周一）", fix("", "传票有误，已退回。期限2026年12月28日（周二）"));   // 说的是上一句
    }

    @Test
    @DisplayName("「>」开头的引用行照抄原文：不动；引用之后的正文照常改")
    void aQuoteLineIsLeftAlone() {
        for (String m : new String[] {"", "2027年1月5日"}) {
            same(m, "通知原文如下：\n\n> 2026年12月28日（星期二）上午", ">2026年12月28日（周二）开庭", "  > 开庭时间：2026年12月28日（周二）", "> > December 28, 2026 (Tuesday)");
        }
        assertEquals("> 2026年12月28日（周二）\n\n开庭在2026年12月28日（周一）", fix("", "> 2026年12月28日（周二）\n\n开庭在2026年12月28日（周二）"));
    }

    @Test
    @DisplayName("别处用文字说到年份（今年、去年、the year before……）不相干：日期自己写着年份就照改，没写就不动")
    void aYearInWordsElsewhereDoesNotMatter() {
        for (String year : new String[] {"今年", "去年", "本年度", "三年前", "二〇二五年", "民国一一四年", "this year", "the year before", "FY25"}) {
            assertEquals(year + "的安排：\n2027年1月1日（周五）付款", fix("", year + "的安排：\n2027年1月1日（周三）付款"));
            same("租期自2027年1月1日起", year + "的安排：\n1月1日（周三）付款", year + "，1月1日（周三）付款", "1月1日（周三）付款，" + year + "的");
        }
    }

    @Test
    @DisplayName("一行太长、行首已经看不到：可能是引用，不动；下一行照常改")
    void aLineWhoseStartIsOutOfViewIsLeftAlone() {
        String far = "甲".repeat(450) + "2026年12月28日（周二）";
        same("", "> " + far, "「" + far + "」", "- > " + far, far);
        assertEquals(far + "\n2026年12月28日（周一）", fix("", far + "\n2026年12月28日（周二）"));
    }

    @Test
    @DisplayName("列表里的引用行（- > / * > / + > / 1. > / 1) >，有缩进、套几层）照抄原文：不动；普通列表照常改")
    void aQuoteLineInsideAListIsLeftAlone() {
        for (String mark : new String[] {"- > ", "* > ", "+ > ", "1. > ", "1) > ", "12. >", "  - > ", "\t1. > ", "- - > ", "1. - > > ", "> - ", "<final>> "}) same("", mark + "开庭 2026年12月28日（周二）", "说明\n" + mark + "2026年12月28日（周二）");
        for (String mark : new String[] {"- ", "1. ", "* 金额 > 3万，"}) assertEquals(mark + "2026年12月28日（周一）", fix("", mark + "2026年12月28日（周二）"));
    }

    @Test
    @DisplayName("材料里星期写在日期的下一行，也是写在旁边：照抄不动；属于下一个日期的、隔了一行字的不算")
    void aWeekdayOnTheNextLineOfTheFileIsBesideTheDate() {
        for (String file : new String[] {"2026年12月28日\n星期二", "2026年12月28日\r\n（星期二）", "2026年12月28日 上午\n  周二 9:30", "December 28, 2026\nTuesday", "开庭日期：2026-12-28\n星期：星期二"}) {
            same(file, "2026年12月28日（星期二）", "12月28日（周二）", "December 28, 2026 (Tuesday)");
            assertEquals("2026年12月28日（周一）", fix(file, "2026年12月28日（周四）"), file);
        }
        for (String file : new String[] {"2026年12月28日付款\n2026年12月29日 星期二", "2026年12月28日\n第三法庭\n星期二"}) assertEquals("2026年12月28日（周一）", fix(file, "2026年12月28日（周二）"), file);
    }

    @Test
    @DisplayName("文件名的后半截紧跟着括号：不动")
    void aFileNameIsLeftAlone() {
        same("", "会议纪要2026-12-28（周二）.docx", "见 2026年12月28日（周二）会议纪要.pdf");
    }

    @Test
    @DisplayName("材料里两个日期挨着、后面才是星期：看材料不出错，那个星期算第二个日期的")
    void adjacentIsoDatesDoNotBreakTheMaterialScan() {
        same("2027-01-05, 2027-01-06 (Monday)", "2027年1月6日（周一）");
        assertEquals("2027年1月8日（周五）", fix("2027-01-05, 2027-01-06 (Monday)", "2027年1月8日（周一）"), "the scan went through");
    }

    @Test
    @DisplayName("看材料时出了错：回答原样放出，不抛错；之后也不改")
    void anErrorInTheMaterialNeverFailsTheAnswer() {
        var broken = new dev.langchain4j.data.message.UserMessage("x") {
            @Override public List<dev.langchain4j.data.message.Content> contents() { throw new IllegalStateException("secret"); }
        };
        String text = "2027年1月5日（周一）前付款。\n2027年1月5日（周一）";
        assertEquals(text, WeekdayFix.fix(text, new WeekdayFix.Sources(List.of(broken))));
    }

    @Test
    @DisplayName("引号跨行、嵌套、没合上：里面不动；合上之后照常改；don’t 的撇号不算引号")
    void quotationsReachOverLines() {
        same("", "“会议安排：\n2027年1月5日（周一）。”", "“外层“内层”安排2027年1月5日（周一）。”", "\"Schedule:\nJanuary 5, 2027 (Monday).\"", "“未闭合引文\n2027年1月5日（周一）", "‘January 5, 2027 (Monday)’",
                "‘We don’t meet on January 5, 2027 (Monday)’", "「甲\n『乙』\n2027年1月5日（周一）」", "《甲\n2027年1月5日（周一）》", "附件一”。\n“安排\n2027年1月5日（周一）”");
        for (String before : new String[] {"“会议\n安排”\n", "“外层“内层””\n", "\"Schedule:\nx\"\n", "‘x’ ", "We don’t. ", "the parties’ date: "}) assertEquals(before + "2027年1月5日（周二）", fix("", before + "2027年1月5日（周一）"));
    }

    @Test
    @DisplayName("各种写法的代码里面不动：几个反引号、跨行、~~~ 与 ``` 围栏、缩进四格；代码之后与缩进的列表照常改")
    void everyFormOfCodeIsLeftAlone() {
        String d = "2027年1月5日（周一）", ok = "2027年1月5日（周二）";
        same("", "``" + d + "``", "``a ` b\n" + d + "``", "`a\n" + d + "`", "~~~text\n" + d + "\n~~~", "~~~\n```\n" + d + "\n~~~", "````\n```\n" + d + "\n````", "```java\nx\n" + d + "\n```", "``` \n" + d + "\n```", "- ~~~\n  " + d,
                "    " + d, "说明\n\t" + d);
        for (String before : new String[] {"``a`` ", "~~~text\nx\n~~~\n", "````\n```\n````\n", "```java\n\"\n```\n", "~~删去~~ ", "3~5天，", "    - ", "\t•\t", "    1. ", "   "}) assertEquals(before + ok, fix("", before + d));
    }

    @Test
    @DisplayName("括号后面是文件名的后半截：什么扩展名都不动；一句话完了的点号不算")
    void anyFileExtensionProtects() {
        same("", "打开 2027年1月5日（周一）.csv", "2027年1月5日（周一）.json 已导出", "2027-01-05（周一）庭审记录.html", "2027年1月5日（周一）.7z");
        assertEquals("due January 5, 2027 (Tuesday). Then file it.", fix("", "due January 5, 2027 (Monday). Then file it."));
        assertEquals("due January 5, 2027 (Tuesday).", fix("", "due January 5, 2027 (Monday)."));
    }

    @Test
    @DisplayName("材料太长、没看全：没查到不等于没写，什么都不改；正好看得完就照常")
    void materialThatWasNotReadInFullAllowsNoCorrection() {
        String raw = "2027年1月5日（周一）", filler = "甲".repeat(WeekdayFix.MAX_SOURCES);
        for (var s : List.of(WeekdayFix.Sources.ofTexts(raw, filler), WeekdayFix.Sources.ofTexts(filler + raw), WeekdayFix.Sources.ofTexts("2026年1月5日付款", filler))) assertEquals(raw, WeekdayFix.fix(raw, s));
        assertEquals("2027年1月5日（周二）", WeekdayFix.fix(raw, WeekdayFix.Sources.ofTexts(filler)));
    }

    @Test
    @DisplayName("模型以前的回答：连年份一起写着的星期照旧；没写年份的、这一轮自己刚说的，不算；也不当年份的依据")
    void anEarlierAnswerCountsOnlyWithItsFullYear() {
        var ask = dev.langchain4j.data.message.UserMessage.from("再列一遍");
        String raw = "开庭 2027年1月5日（周一）", ok = "开庭 2027年1月5日（周二）";
        java.util.function.Function<String, dev.langchain4j.data.message.ChatMessage> said = dev.langchain4j.data.message.AiMessage::from;
        assertEquals(raw, WeekdayFix.fix(raw, new WeekdayFix.Sources(List.of(said.apply(raw), ask))));
        assertEquals(ok, WeekdayFix.fix(raw, new WeekdayFix.Sources(List.of(said.apply("开庭 1月5日（周一）"), ask))));
        assertEquals(ok, WeekdayFix.fix(raw, new WeekdayFix.Sources(List.of(ask, said.apply(raw)))));
        assertEquals(ok, WeekdayFix.fix(raw, new WeekdayFix.Sources(List.of(said.apply("2026年1月5日付款；1月4日付款；2027年1月4日付款"), ask))));
    }

    @Test
    @DisplayName("对的、不会改的不多压：括号一写完就放出；要改的等到这句话说完，超过 240 字没完就不改；中断时原样放出")
    void howLongItWaits() {
        WeekdayFix right = new WeekdayFix(WeekdayFix.Sources.ofTexts(SUMMONS));
        assertEquals("2026年12月28日（周一）", right.feed("2026年12月28日（周一）"));
        WeekdayFix wrong = new WeekdayFix(WeekdayFix.Sources.ofTexts(SUMMONS));
        assertEquals("2026年12月28日", wrong.feed("2026年12月28日（周日）前提交"));
        assertEquals("（周一）前提交。", wrong.feed("。"));
        assertEquals("2026年12月28日", wrong.feed("2026年12月28日（周日）前"));
        assertEquals("（周日）前", wrong.abandon());
        String endless = "2026年12月28日（周日）" + "字".repeat(WeekdayFix.LOOK + 5);
        same(SUMMONS, endless);
    }

    @Test
    @DisplayName("括号一直不闭合、在半路结束、换行、嵌套：原样放出，不卡住")
    void aBracketThatNeverCloses() {
        same("", "2026年12月28日（", "2026年12月28日（周", "2026年12月28日（周日", "2026年12月28日 ", "2026年12月28日（周日\n）", "2026年12月28日（（周日）", "2026年12月28日（周日<b>）",
                "2026年12月28日（" + "字".repeat(200) + "）", "2026年12月28日（见附件（一）及全部材料）");
        WeekdayFix stream = new WeekdayFix(WeekdayFix.Sources.ofTexts(""));
        assertEquals("2026年12月28日", stream.feed("2026年12月28日（周"));
        assertTrue(stream.feed("字".repeat(WeekdayFix.HOLD)).startsWith("（周字"), "gives up once it is too long");
    }

    @Test
    @DisplayName("真实回答原句重放：写着年份的改对 9 处，其余一个字不动，没有一个对的星期被改；2027-01-05 那 6 份里 5 份改对，H1-02 括号里有别的话")
    void replayOfRealAnswers() throws Exception {
        Map<String, String> materials = new HashMap<>();
        List<String> rent = new ArrayList<>();
        int corrected = 0, lines = 0;
        for (String row : new String(getClass().getResourceAsStream("/weekday-fix/replay.tsv").readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
            if (row.startsWith("#")) continue;
            String[] f = row.split("\t", -1);
            if (f.length == 2) {
                materials.put(f[0], unescape(f[1]));
                continue;
            }
            String text = unescape(f[3]), want = f[4].equals("=") ? text : unescape(f[4]);
            assertEquals(want, fix(materials.get(f[2]), text), f[0]);
            onlyWrongWeekdaysOfFullDatesChanged(text, want);
            lines++;
            if (!want.equals(text)) corrected++;
            if (f[0].startsWith("film-prep/rc5/res/phone-6") || f[0].contains("lease/")) assertEquals("=", f[4], "nothing was wrong there");
            if (f[0].startsWith("run-notes/") && !want.equals(text)) rent.add(f[0].replaceAll(".*/|\\.json", ""));
        }
        assertEquals(List.of("F1-09", "J2-3", "R1-05", "R1-06", "R1-08"), rent.stream().sorted().toList());
        assertEquals("223 lines, 9 corrected", lines + " lines, " + corrected + " corrected");
    }

    private static final Pattern PAIR = Pattern.compile("(?:(\\d{4})(?: ?年 ?|[-/]))?(\\d{1,2})(?: ?月 ?|[-/])(\\d{1,2}) ?日?(?:\\*\\*)? ?[（(]([^（(）)]*)[）)]");

    /** 不看期望栏，直接对日历：改过的每一处都写着年份，而且原来的星期确实是错的、改成的确实是对的。 */
    private static void onlyWrongWeekdaysOfFullDatesChanged(String before, String after) {
        Matcher a = PAIR.matcher(before), b = PAIR.matcher(after);
        while (a.find()) {
            assertTrue(b.find(), after);
            if (a.group(4).equals(b.group(4))) continue;
            assertTrue(a.group(1) != null, "no year: " + a.group());
            String day = "一二三四五六日".charAt(LocalDate.of(Integer.parseInt(a.group(1)), Integer.parseInt(a.group(2)), Integer.parseInt(a.group(3))).getDayOfWeek().getValue() - 1) + "";
            assertTrue(!a.group(4).endsWith(day) && b.group(4).endsWith(day), a.group() + " -> " + b.group());
        }
    }

    private static String unescape(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') c = s.charAt(++i) == 'n' ? '\n' : s.charAt(i) == 't' ? '\t' : s.charAt(i);
            out.append(c);
        }
        return out.toString();
    }

    @Test
    @DisplayName("过一遍与过两遍相同：右边紧跟着又一个星期的不动；标签两边各算各的；待审修订块不动、也不影响后面")
    void onceIsEnough() {
        same("", "2026年12月28日**2026年12月28日（周二）**(Tue)，", "2026年12月28日（周二）**（周日）", "2027年1月8日（周日）周二", "2027年1月8日(Tue)周一", "日期<b>有误</b>：2026年12月28日（周二）");
        assertEquals("Dec 28, 2026 (Mon) 9:30", fix("", "Dec 28, 2026 (Tue) 9:30"));
        assertEquals("2026年12月28日（周一）9:30", fix("", "2026年12月28日（周二）9:30"));
        assertEquals("2026年12月28日（周一）</final>Dec 28, 2026（周一）", fix("", "2026年12月28日（周二）</final>Dec 28, 2026（周日）"));
        String block = "<revisions-0123abcd-0123456789ab>{\"old\":\"2027年1月5日（周一）\"}</revisions-0123abcd-0123456789ab>\n";
        assertEquals(block + "举证期限 2026年12月28日（周一）", fix(SUMMONS, block + "举证期限 2026年12月28日（周日）"));
    }

    @Test
    @DisplayName("四百年里随便哪一天：改对的一定合日历，除括号外一个字不变")
    void everyCorrectionIsACalendarFact() {
        Random random = new Random(2662);
        for (int i = 0; i < 4_000; i++) {
            LocalDate day = LocalDate.of(1900, 1, 1).plusDays(random.nextInt(73_000));
            int said = random.nextInt(7);
            String head = day.getYear() + "年" + day.getMonthValue() + "月" + day.getDayOfMonth() + "日";
            assertEquals(head + "（周" + "一二三四五六日".charAt(day.getDayOfWeek().getValue() - 1) + "）开庭",
                    WeekdayFix.fix(head + "（周" + "一二三四五六日".charAt(said) + "）开庭", WeekdayFix.Sources.ofTexts("")));
        }
    }

    @Test
    @DisplayName("又长又怪的输入：时间与长度成正比，超过上限的部分原样放过")
    void longInputsStayFast() {
        String[] nasty = {"2026年12月28日（周日）", "2026年12月28日（周", "December 28, 2026 (Sunday) ", "12月28日（周日）", "12月28日（周", "2026年", "<", "《", "\"", "12月28日 ", "December 28 (Sunday) ", "1", "（", "原文 ", " "};
        String big = "2026年12月27日（周日）12月28日".repeat(20_000);
        java.lang.management.ThreadMXBean cpu = java.lang.management.ManagementFactory.getThreadMXBean();   // 处理器时间：机器忙不忙都一样
        long start = cpu.getCurrentThreadCpuTime();
        for (String piece : nasty) {
            String text = piece.repeat(WeekdayFix.MAX_TEXT / piece.length() + 10);
            String out = WeekdayFix.fix(text, WeekdayFix.Sources.ofTexts(big, piece.repeat(100_000 / piece.length())));
            assertTrue(out.endsWith(text.substring(text.length() - piece.length())), piece);
        }
        long ms = (cpu.getCurrentThreadCpuTime() - start) / 1_000_000;
        System.out.println("[WeekdayFix] " + nasty.length + " x " + WeekdayFix.MAX_TEXT + " chars: " + ms + " ms");
        assertTrue(ms < 30_000, ms + " ms");
    }
}
