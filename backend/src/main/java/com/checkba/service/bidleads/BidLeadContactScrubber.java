// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把招标公告文字里的联系人姓名、电话、邮箱去掉（dev-board#2934）。公告按发布原样带着这些信息，
 * 而插件会把文字写进项目文件、搜索缓存和 AI 请求，所以在宿主这一处、交出去之前就去掉。
 *
 * <p>宁可多去一点：律师要联系招标方，看原公告。所有量词都有上限，坏文字也不会拖慢。
 */
final class BidLeadContactScrubber {

    /** 留在原处的记号：看得出这里去掉了什么，也不会被当成正文。 */
    static final String MARK = "〔联系方式已略去〕";

    private static final String D = "[0-9０-９]";
    private static final String GAP = "[ \\t\\u3000\\u00a0]";
    private static final String DASH = "[-－—–]";
    /** 不在编号、代码、金额中间。 */
    private static final String NOT_INSIDE = "(?<![0-9０-９A-Za-z.])(?<![0-9０-９A-Za-z]" + DASH + ")(?<!编号[：: 为是]{0,3})";
    private static final String NOT_BEFORE = "(?![0-9０-９A-Za-z]|\\.[0-9])";
    private static final String COUNTRY = "(?:[+＋]?86" + GAP + "?" + DASH + "?)?";

    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9._%+-]{1,64}" + GAP + "?[@＠]" + GAP + "?[A-Za-z0-9-]{1,63}(?:\\.[A-Za-z0-9-]{1,63}){1,5}");
    private static final Pattern MOBILE = Pattern.compile(NOT_INSIDE + COUNTRY
            + "[1１][3-9３-９]" + D + "[ \\-－]?[0-9０-９*＊]{4}[ \\-－]?" + D + "{4}" + NOT_BEFORE);
    private static final Pattern LANDLINE = Pattern.compile(NOT_INSIDE + COUNTRY
            + "(?:[（(]" + GAP + "?[0０]" + D + "{2,3}" + GAP + "?[)）]|[0０]" + D + "{2,3})"
            + GAP + "?" + DASH + "?" + GAP + "?" + D + "{3,4}[ \\-－]?" + D + "{4}"
            + "(?:" + GAP + "?(?:转|" + DASH + ")" + GAP + "?" + D + "{1,6})?" + NOT_BEFORE);
    private static final Pattern SERVICE_LINE = Pattern.compile(
            NOT_INSIDE + "[48４８][0０]{2}" + DASH + "?" + D + "{3,4}" + DASH + "?" + D + "{3,4}" + NOT_BEFORE);
    /** 前面写明是电话的号码，没有区号也算。 */
    private static final Pattern LABELLED_NUMBER = Pattern.compile(
            "((?:电" + GAP + "{0,4}话|手" + GAP + "{0,4}机|传" + GAP + "{0,4}真|热线|座机|联系方式|号码)"
            + "[：:|\\s]{1,6})[+＋(（]?" + D + "[0-9０-９\\-－()（） ]{5,20}" + D);
    private static final Pattern CHAT_ACCOUNT = Pattern.compile(
            "((?:微信|QQ|qq)(?:号码|号|群)?" + GAP + "?[：:]" + GAP + "?)[A-Za-z0-9_-]{5,30}");

    /** 不是人名：后面接着的下一项、下一段。 */
    private static final String NOT_NAME = "(?!联系|电话|电子|手机|邮箱|邮编|邮件|邮政|传真|地址|网址|时间|招标|采购|代理|项目|名称|监督"
            + "|开户|附件|投标|供应|详见|见|公告|单位|方式|微信|热线|座机|号码|本|无|及|和|与)";
    private static final String NAME = NOT_NAME + "(?:[\\p{IsHan}·•]{2,8}?|\\p{IsHan}" + GAP + "{1,3}\\p{IsHan}{1,2})"
            + "(?=[^\\p{IsHan}·•]|$|联系|电话|手机|邮箱|传真|地址)";
    private static final Pattern LABELLED_NAME = Pattern.compile(
            "((?:联" + GAP + "{0,4}系" + GAP + "{0,4}人员?|经办人|收件人|接收人|联系方式)"
            + "(?:[（(]?姓名[)）]?)?(?:(?:及|和|与|、|/)?(?:联系)?(?:电话|方式|手机))?[：:|\\s]{1,8})"
            + NAME + "(?:" + GAP + "?[、/]" + GAP + "?" + NAME + "){0,5}");
    /** 紧挨着号码的人名：「张三 138…」「138…（王老师）」「电话：王老师 010-…」。 */
    private static final Pattern NAME_BEFORE_MARK = Pattern.compile(
            "(?<![\\p{IsHan}])(?!\\p{IsHan}{0,4}(?:电|话|手机|传真|方式|热线|邮箱|座机|联系|号|微信))" + "\\p{IsHan}{2,5}"
            + "[ \\t\\u3000：:（(|，,]{0,4}(?=" + MARK + ")"
            + "|\\p{IsHan}(?:先生|女士|老师|经理|主任|律师|小姐|同志)[ \\t\\u3000：:（(|，,]{0,4}(?=" + MARK + ")");
    private static final Pattern NAME_AFTER_MARK = Pattern.compile(
            "(?<=" + MARK + ")" + GAP + "?[（(]" + GAP + "?\\p{IsHan}{2,5}" + GAP + "?[)）]"
            + "|(?<=" + MARK + ")" + GAP + "?\\p{IsHan}{1,3}(?:先生|女士|老师|经理|主任|律师|小姐|同志)");

    private BidLeadContactScrubber() {}

    static String scrub(String text) {
        if (text == null || text.isEmpty()) return "";
        String mark = Matcher.quoteReplacement(MARK);
        String out = EMAIL.matcher(text).replaceAll(mark);
        out = MOBILE.matcher(out).replaceAll(mark);
        out = LANDLINE.matcher(out).replaceAll(mark);
        out = SERVICE_LINE.matcher(out).replaceAll(mark);
        out = LABELLED_NUMBER.matcher(out).replaceAll("$1" + mark);
        out = CHAT_ACCOUNT.matcher(out).replaceAll("$1" + mark);
        out = LABELLED_NAME.matcher(out).replaceAll("$1" + mark);
        out = NAME_BEFORE_MARK.matcher(out).replaceAll("");
        out = NAME_AFTER_MARK.matcher(out).replaceAll("");
        return out;
    }
}
