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
            + "[1１][3-9３-９]" + D + "[ \\-－—–]?[0-9０-９*＊]{4}[ \\-－—–]?" + D + "{4}" + NOT_BEFORE);
    private static final Pattern LANDLINE = Pattern.compile(NOT_INSIDE + COUNTRY
            + "(?:[（(]" + GAP + "?[0０]" + D + "{2,3}" + GAP + "?[)）]|[0０]" + D + "{2,3})"
            + GAP + "?" + DASH + "?" + GAP + "?" + D + "{3,4}[ \\-－]?" + D + "{4}"
            + "(?:" + GAP + "?(?:转|" + DASH + ")" + GAP + "?" + D + "{1,6})?" + NOT_BEFORE);
    private static final Pattern SERVICE_LINE = Pattern.compile(
            NOT_INSIDE + "[48４８][0０]{2}(?:" + DASH + "?" + D + "{3,4}" + DASH + "?" + D + "{3,4}"
            + "|" + GAP + D + "{3}" + GAP + D + "{4}|" + GAP + D + "{4}" + GAP + D + "{3})" + NOT_BEFORE);
    /** 前面写明是电话的号码，没有区号也算。 */
    private static final Pattern LABELLED_NUMBER = Pattern.compile(
            "((?:电" + GAP + "{0,4}话|手" + GAP + "{0,4}机|传" + GAP + "{0,4}真|热线|座机|联系方式|号码)"
            + "[：:|\\s]{1,6})[+＋(（]?" + D + "[0-9０-９\\-－()（） ]{5,20}" + D);
    /** 「87651234/87651235」：接在已去掉的号码后面的那几个。 */
    private static final Pattern NUMBER_AFTER_MARK = Pattern.compile(
            MARK + "(?:" + GAP + "?[/／、，,；;]" + GAP + "?" + D + "{3,4}[ \\-－—–]?" + D + "{4}" + NOT_BEFORE + "(?![元万])){1,5}");
    private static final Pattern CHAT_ACCOUNT = Pattern.compile(
            "((?:微信|QQ|qq)(?:号码|号|群)?" + GAP + "?[：:]" + GAP + "?)[A-Za-z0-9_-]{5,30}");

    /** 不是人名：后面接着的下一项、下一段。 */
    private static final String NOT_NAME = "(?!\\p{IsHan}{1,8}[：:]|\\p{IsHan}[ \\t\\u3000\\u00a0]{1,4}\\p{IsHan}[：:]|联系|电话|电子|手机|邮箱|邮编|邮件|邮政|传真|地址|网址|时间|招标|采购|代理|项目|名称|监督"
            + "|开户|附件|投标|供应|详见|见|公告|单位|方式|微信|热线|座机|号码|本|无|及|和|与)";
    private static final String NAME = NOT_NAME + "(?:[\\p{IsHan}·•]{2,8}?|\\p{IsHan}" + GAP + "{1,3}\\p{IsHan}{1,2})"
            + "(?=[^\\p{IsHan}·•]|$|联系|电话|手机|邮箱|传真|地址)";
    /** 常见姓开头的两三个字：标签不一定跟着人名的地方，只有这样才当成人名。 */
    private static final String SURNAMED = NOT_NAME + "(?!文件|安排|任[职命期]|方案|程序|计划|时间|金额|高级|常[驻务])"
            + "(?:欧阳|上官|司马|诸葛|司徒|东方|皇甫|尉迟|公孙|慕容|令狐|夏侯|[赵钱孙李周吴郑王冯陈褚卫蒋沈韩杨朱秦尤许何吕施张孔曹严华金魏陶姜戚谢邹喻"
            + "柏窦章苏潘葛范彭鲁韦马苗凤方俞任袁柳鲍史唐费廉岑薛雷贺倪汤滕殷罗毕郝邬安常乐于傅卞齐康伍余元顾孟黄穆萧尹姚邵汪祁毛狄米"
            + "戴宋庞熊纪舒屈项祝董梁杜阮蓝闵席季贾路娄江童颜郭梅盛林钟徐邱骆高夏蔡田樊胡凌霍虞万柯卢莫房解应丁宣邓郁洪包左石崔吉龚程邢"
            + "裴陆荣翁荀甄曲封储靳段焦巴谷车侯全班秋仲伊宫宁甘厉祖武符刘景詹束龙叶司黎薄白蒲卓池乔谭姬申冉桑桂牛边燕冀温庄晏瞿阎慕连茹"
            + "习艾鱼容向古易廖耿匡欧沃利蔚越隆师巩聂晁敖融冷辛简饶曾沙关相查荆游权盖佟岳帅肖涂覃])"
            + "(?:\\p{IsHan}{1,2}|" + GAP + "{1,3}\\p{IsHan}{1,2})(?=[^\\p{IsHan}·•]|$|联系|电话|手机|邮箱|传真|地址)";
    private static final Pattern WEAK_LABELLED_NAME = Pattern.compile(
            "((?:姓" + GAP + "{0,4}名|(?:采购人|招标人|代理机构)?(?:授权)?代表|负责人)" + GAP + "?[：:]" + GAP + "{0,4})" + SURNAMED);
    private static final Pattern LABELLED_LATIN_NAME = Pattern.compile(
            "((?:联" + GAP + "{0,4}系" + GAP + "{0,4}人员?(?:[（(]?姓名[)）]?)?|姓" + GAP + "{0,4}名|(?i:contact(?: (?:person|name))?))" + GAP + "?[：:]" + GAP + "{0,4})"
            + "[A-Z][A-Za-z.'’-]{0,20}(?:" + GAP + "[A-Z][A-Za-z.'’-]{0,20}){0,3}");
    private static final Pattern LABELLED_NAME = Pattern.compile(
            "((?:联" + GAP + "{0,4}系" + GAP + "{0,4}人员?|经办人|收件人|接收人|联系方式)"
            + "(?:[（(]?姓名[)）]?)?(?:(?:及|和|与|、|/)?(?:联系)?(?:电话|方式|手机))?[：:|\\s]{1,8})"
            + NAME + "(?:" + GAP + "?[、/]" + GAP + "?" + NAME + "|(?:" + GAP + "?[，,；;]" + GAP + "?|" + GAP + "{1,3})" + SURNAMED + "){0,5}");
    /** 紧挨着号码的人名：「张三 138…」「138…（王老师）」「电话：王老师 010-…」。 */
    private static final Pattern NAME_BEFORE_MARK = Pattern.compile(
            "(?<![\\p{IsHan}])(?!\\p{IsHan}{0,4}(?:电|话|手机|传真|方式|热线|邮箱|座机|联系|号|微信))" + "\\p{IsHan}{2,5}"
            + "[ \\t\\u3000：:（(|，,]{0,4}(?=" + MARK + ")"
            + "|\\p{IsHan}(?:先生|女士|老师|经理|主任|律师|小姐|同志)[ \\t\\u3000：:（(|，,]{0,4}(?=" + MARK + ")");
    private static final Pattern NAME_AFTER_MARK = Pattern.compile(
            "(?<=" + MARK + ")" + GAP + "?[（(]" + GAP + "?\\p{IsHan}{2,5}" + GAP + "?[)）]"
            + "|(?<=" + MARK + ")" + GAP + "?\\p{IsHan}{1,3}(?:先生|女士|老师|经理|主任|律师|小姐|同志)");

    private BidLeadContactScrubber() {}

    /** 正文、摘要：姓名、电话、邮箱都去掉。 */
    static String scrub(String text) {
        String mark = Matcher.quoteReplacement(MARK);
        String out = scrubNumbers(text);
        out = CHAT_ACCOUNT.matcher(out).replaceAll("$1" + mark);
        out = LABELLED_NAME.matcher(out).replaceAll("$1" + mark);
        out = WEAK_LABELLED_NAME.matcher(out).replaceAll("$1" + mark);
        out = LABELLED_LATIN_NAME.matcher(out).replaceAll("$1" + mark);
        out = NAME_BEFORE_MARK.matcher(out).replaceAll("");
        out = NAME_AFTER_MARK.matcher(out).replaceAll("");
        return out;
    }

    /** 标题、单位名、附件名：只去电话和邮箱，名称一个字不动。 */
    static String scrubNumbers(String text) {
        if (text == null || text.isEmpty()) return "";
        String mark = Matcher.quoteReplacement(MARK);
        String out = EMAIL.matcher(text).replaceAll(mark);
        out = MOBILE.matcher(out).replaceAll(mark);
        out = LANDLINE.matcher(out).replaceAll(mark);
        out = SERVICE_LINE.matcher(out).replaceAll(mark);
        out = LABELLED_NUMBER.matcher(out).replaceAll("$1" + mark);
        return NUMBER_AFTER_MARK.matcher(out).replaceAll(mark);
    }
}
