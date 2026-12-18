// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import java.util.regex.Pattern;

/**
 * 「以后每当某事发生就去做一件事」的说法（dev-board#2509 走查 W1）：要有一个<b>将来的触发</b>，三类——
 * 新文件 / 材料进来、日期临近、按时重复。只说「以后都用简体回复」这类写法偏好不算。
 * 只认中文和英文；其余 18 种界面语言只靠提示规则（跟进卡）。
 *
 * <p>编排器据此对「本轮该调交办却没调」补一轮隐藏的提醒，save_memory 据此拒绝把交办存成记忆。
 * 判定只是「可能是交办」：最后调不调工具、设不设交办，仍是模型和律师（确认卡）的事。
 */
public final class StandingRequest {
    private StandingRequest() {}

    /** 中文的「将来 / 反复」标记：以后、每当、每次、陆续、再有…… */
    private static final String ZH_FUTURE = "(?:以后|今后|往后|从现在起|从今以后|每当|每次|每逢|只要|陆续|后面|再有|一旦|每(?:发来|收到|有|进来|来))";

    private static final Pattern ZH_FILE = Pattern.compile(
            ZH_FUTURE + "[^。！？!?\\n]{0,24}?(?:新文件|新材料|新的?(?:文件|材料|证据|文书)|发来|发过来|发材料|发文件|收到[^。！？!?\\n]{0,6}?(?:文件|材料)|传上来|进来|来了)");
    private static final Pattern ZH_DATE = Pattern.compile(
            "(?:到期|开庭|截止|期限|届满|举证期)(?:日|时间)?(?:之)?前[^。！？!?\\n]{0,6}?(?:\\d+|[一二三四五六七八九十两]+)\\s*(?:天|日|周)|提前(?:\\d+|[一二三四五六七八九十两]+)\\s*(?:天|日|周)");
    /** 按时重复：「每天 / 每周一 / 每月」之后 20 个字内得有一个要做的动作，「我每天都很忙」不算。 */
    private static final Pattern ZH_REPEAT = Pattern.compile(
            "每(?:天|日|晚|早|周[一二三四五六日天]?|星期[一二三四五六日天]|个?礼拜[一二三四五六日天]?|个?月|个?工作日|季度|年)"
                    + "[^。！？!?\\n]{0,20}?(?:出(?![门去来现差])|做一?份|发我|发给|整理|汇总|总结|提醒|生成|列出|列一下|写一?份|起草|检查|核对|过一遍|报告|汇报)");

    private static final Pattern EN_FILE = Pattern.compile(
            "\\b(?:from now on|whenever|every time|each time|any time|anytime|going forward)\\b[^.!?\\n]{0,60}?"
                    + "\\b(?:files?|documents?|materials?|filings?|submissions?)\\b[^.!?\\n]{0,30}?"
                    + "\\b(?:comes?|arrives?|is sent|are sent|gets? sent|come in|comes in|is uploaded|are uploaded|lands?|received)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EN_DATE = Pattern.compile(
            "\\b(?:\\d+|one|two|three|five|seven|ten)\\s+(?:days?|weeks?)\\s+before\\s+(?:the\\s+|each\\s+|every\\s+)?"
                    + "(?:hearing|deadline|trial|due date|expiry|limitation)",
            Pattern.CASE_INSENSITIVE);
    /** 同上：重复时间加一个要做的动作。 */
    private static final Pattern EN_REPEAT = Pattern.compile(
            "\\b(?:(?:every|each)\\s+(?:day|morning|evening|night|week|weekday|month|quarter|year|monday|tuesday|wednesday|thursday|friday|saturday|sunday)|daily|weekly|monthly)\\b"
                    + "[^.!?\\n]{0,60}?\\b(?:send|give|prepare|summari[sz]e|list|report|check|remind|draft|review|brief|update|compile|write)\\b"
                    + "|\\b(?:send|give|prepare|summari[sz]e|list|report|check|remind|draft|review|brief|update|compile|write)\\b[^.!?\\n]{0,60}?"
                    + "\\b(?:(?:every|each)\\s+(?:day|morning|evening|week|weekday|month|monday|tuesday|wednesday|thursday|friday|saturday|sunday)|daily|weekly|monthly)\\b",
            Pattern.CASE_INSENSITIVE);

    /** 这句话是不是「将来某事发生时去做一件事」的请求。 */
    public static boolean matches(String text) {
        if (text == null || text.isBlank()) return false;
        return ZH_FILE.matcher(text).find() || ZH_DATE.matcher(text).find() || ZH_REPEAT.matcher(text).find()
                || EN_FILE.matcher(text).find() || EN_DATE.matcher(text).find() || EN_REPEAT.matcher(text).find();
    }
}
