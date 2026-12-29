// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import java.util.regex.Pattern;

/**
 * 「以后每当某事发生就去做一件事」的说法（dev-board#2509 走查 W1 + Slice 2）：要有一个<b>将来的触发</b>，三类——
 * 新文件 / 材料进来（带「以后 / 每当」或「新合同进来时」这类标记）、按时重复（带一个要做的动作）、
 * 以及日期临近（如「开庭前 7 天备好材料清单」「2027 年 1 月 15 日举证期限前 3 天核查证据」；
 * 复审 R7-2：「提前30天通知」这类日常法律问题仍排除）。只说「以后都用简体回复」这类写法偏好不算。
 * 只认中文和英文；其余 18 种界面语言只靠提示规则（跟进卡）。
 *
 * <p>编排器据此在第一轮给模型贴一条提示（不藏、不撤任何正文），save_memory 据此把当成偏好的交办退回。
 * 判定只是「可能是交办」：最后调不调工具、设不设交办，仍是模型和律师（确认卡）的事。
 */
public final class StandingRequest {
    private StandingRequest() {}

    /** 中文的「将来 / 反复」标记：以后、每当、每次、陆续、再有…… */
    private static final String ZH_FUTURE = "(?:以后|今后|往后|从现在起|从今以后|每当|每次|每逢|只要|陆续|后面|再有|一旦|每(?:发来|收到|有|进来|来))";

    private static final Pattern ZH_FILE = Pattern.compile(
            ZH_FUTURE + "[^。！？!?\\n]{0,24}?(?:新文件|新材料|新合同|新的?(?:文件|材料|证据|文书|合同)|发来|发过来|发材料|发文件|收到[^。！？!?\\n]{0,6}?(?:文件|材料|合同)|传上来|进来|来了)"
                    + "|(?:新文件|新材料|新合同|新的?(?:文件|材料|证据|文书|合同))[^。！？!?\\n]{0,8}?(?:进来时|到达时|收到时|上传后|来了就)");
    /** 按时重复：「每天 / 每周一 / 每月」之后 20 个字内得有一个要做的动作，「我每天都很忙」不算。 */
    private static final Pattern ZH_REPEAT = Pattern.compile(
            "每(?:天|日|晚|早|周[一二三四五六日天]?|星期[一二三四五六日天]|个?礼拜[一二三四五六日天]?|个?月|个?工作日|季度|年)"
                    + "[^。！？!?\\n]{0,20}?(?:出(?![门去来现差])|做一?份|发我|发给|整理|汇总|总结|提醒|生成|列出|列一下|写一?份|起草|检查|核对|过一遍|报告|汇报|标出|修订)");
    /** 日期临近（Slice 2）：开庭 / 举证期限 / 具体日期 + 前 N 天 + 动作，排除日常法律咨询问句。 */
    private static final Pattern ZH_DATE_APPROACHING = Pattern.compile(
            "(?:开庭|庭审|举证(?:期限)?|答辩(?:期|期限)?|上诉(?:期|期限)?|截止(?:日|日期)?|交割|签约|到期|听证|仲裁|会议|\\d{4}\\s*年\\s*\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日?|\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日|\\d{4}-\\d{1,2}-\\d{1,2})"
                    + "[^。！？!?\\n]{0,8}?(?:前|之前)\\s*(?:\\d{1,3}|[一二两三四五六七八九十]+)\\s*天"
                    + "[^。！？!?\\n]{0,16}?(?:提醒我|备好|准备|核查|整理|汇总|总结|列出|列一下|发我|发给|出(?![门去来现差])|起草|检查|核对|生成|梳理|标出|修订)");
    private static final Pattern ZH_QUESTION = Pattern.compile("(?:吗|呢|违法|合法|扣工资|赔吗|怎么算)[？?]?\\s*$");

    private static final Pattern EN_FILE = Pattern.compile(
            "\\b(?:from now on|whenever|every time|each time|any time|anytime|going forward)\\b[^.!?\\n]{0,60}?"
                    + "\\b(?:files?|documents?|contracts?|materials?|filings?|submissions?)\\b[^.!?\\n]{0,30}?"
                    + "\\b(?:comes?|arrives?|is sent|are sent|gets? sent|come in|comes in|is uploaded|are uploaded|lands?|received)\\b",
            Pattern.CASE_INSENSITIVE);
    /** 同上：重复时间加一个要做的动作。 */
    private static final Pattern EN_REPEAT = Pattern.compile(
            "\\b(?:(?:every|each)\\s+(?:day|morning|evening|night|week|weekday|month|quarter|year|monday|tuesday|wednesday|thursday|friday|saturday|sunday)|daily|weekly|monthly)\\b"
                    + "[^.!?\\n]{0,60}?\\b(?:send|give|prepare|summari[sz]e|list|report|check|remind|draft|review|brief|update|compile|write|propose|redline)\\b"
                    + "|\\b(?:send|give|prepare|summari[sz]e|list|report|check|remind|draft|review|brief|update|compile|write|propose|redline)\\b[^.!?\\n]{0,60}?"
                    + "\\b(?:(?:every|each)\\s+(?:day|morning|evening|week|weekday|month|quarter|year|monday|tuesday|wednesday|thursday|friday|saturday|sunday)|daily|weekly|monthly)\\b",
            Pattern.CASE_INSENSITIVE);
    /** 英文日期临近（Slice 2）：N days before <hearing/deadline/date> + action，排除一般性法律问句。 */
    private static final Pattern EN_DATE_APPROACHING = Pattern.compile(
            "\\b\\d{1,3}\\s+days?\\s+before\\b[^.!?\\n]{0,60}?\\b(?:hearing|deadline|trial|filing|due\\s+date|closing|signing|\\d{4}-\\d{2}-\\d{2}|(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\s+\\d{1,2})\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EN_DATE_ACTION = Pattern.compile(
            "\\b(?:remind\\s+me|prepare|check|summari[sz]e|list|draft|review|brief|compile|file|verify|propose|redline|send|give)\\b",
            Pattern.CASE_INSENSITIVE);

    /** 这句话是不是「将来某事发生时去做一件事」的请求。 */
    public static boolean matches(String text) {
        if (text == null || text.isBlank()) return false;
        if (ZH_FILE.matcher(text).find() || ZH_REPEAT.matcher(text).find()
                || EN_FILE.matcher(text).find() || EN_REPEAT.matcher(text).find()
                || StandingClock.matches(text)) {
            return true;
        }
        if (ZH_DATE_APPROACHING.matcher(text).find() && !ZH_QUESTION.matcher(text).find()) {
            return true;
        }
        return !text.strip().endsWith("?")
                && EN_DATE_APPROACHING.matcher(text).find()
                && EN_DATE_ACTION.matcher(text).find();
    }

    /** 律师要的频率交办设不了时，贴在交办提示末尾的一段（只给模型看）；其余为空串。 */
    public static String unsupportedNote(String message) {
        return StandingClock.unsupportedNote(message);
    }

    /** 程序从原话读出的频率与时间，单独一条提示（只给模型看）；读不准或设不了时为空串。 */
    public static String scheduleNote(String message) {
        return StandingClock.note(message);
    }

    /** 给了提示却没出确认卡时接在回答末尾的一句（给律师看，中英）；不该加时为空串。 */
    public static String notSetNotice(String message) {
        return StandingClock.notSetNotice(message);
    }

    /** 像定时又有「不要」的字眼、看不出要设还是不要，没出确认卡时接在回答末尾的一句（给律师看，中英）；其余为空串。 */
    public static String unclearNotice(String message) {
        return StandingClock.unclearNotice(message);
    }

    /** 律师自己打的一句话最长多少字（复审 R7-2）：粘贴进来的条款、文书不算。 */
    static final int MAX_TYPED_LENGTH = 200;

    /** 空行 = 分段：任何换行（\n、\r\n、\r、U+2028 等）之后只隔空白又一个换行（复审 8 F8-1）。
     * 换行写成原子组：Java 的 \\R 会回溯，把一个 \r\n 拆成两个换行当空行。 */
    private static final Pattern PARAGRAPH_BREAK = Pattern.compile(
            "(?>\\r\\n|[\\n\\r\\u0085\\u2028\\u2029])[\\h\\x0B\\f]*(?>\\r\\n|[\\n\\r\\u0085\\u2028\\u2029])");

    /**
     * 只认律师自己打的短消息：一段话、不超过 {@link #MAX_TYPED_LENGTH} 字。粘贴的合同条款或文书（长、分段）一概不认，
     * 免得「each time the lessor delivers a new document」这类条款被当成交办。
     */
    public static boolean matchesTypedMessage(String message) {
        if (message == null) return false;
        String t = message.strip();
        if (t.isEmpty() || t.length() > MAX_TYPED_LENGTH || PARAGRAPH_BREAK.matcher(t).find()) return false;
        return matches(t);
    }
}
