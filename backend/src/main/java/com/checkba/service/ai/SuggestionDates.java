// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 建议语里不出现日期、星期或「明天」这类词（dev-board#2588）：含有的整条不要。日期对不对从一句建议语里看不出来
 *（真实模型把举证那天说成开庭那天），而说事由就够用（「把开庭要用的材料清单列出来」）。
 */
final class SuggestionDates {

    private static final String ZH_NUMBER = "[一二两兩三四五六七八九十廿几幾]{1,3}";
    /** 后面跟着这些的是份数、条款、金额、编号，不是日期。 */
    private static final String UNIT = "(?! ?(?:[条條款页頁項项章節节份个個人名点點倍%％元万萬亿億审審]|[号號] ?[证證楼樓房案]|版本|percent\\b|per cent\\b|times\\b|million\\b|billion\\b))";
    /** 「3/4表决权」「2/3 majority」：分数。 */
    private static final String FRACTION = "(?! ?(?:的?(?:表决|表決|多数|多數|以上|股|票|门槛|門檻)|(?:super)?majority\\b|votes?\\b|quorum\\b|of\\b))";
    private static final String NOT_A_NUMBERED_THING = "(?<![\\d.,/¥￥$€£第-])(?<!(?:版本|附件|证据|證據) ?)(?<!(?i:\\bv|ver|version|clauses?|sections?|articles?|pages?|paragraphs?|paras?|exhibits?|drafts?|attachments?|items?|steps?|rules?|schedules?|appendix|no|nos|§)\\.? {0,2})";
    private static final String EN_MONTH = "(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)";
    private static final String EN_NUMBER = "(?:\\d{1,3}|an?|one|two|three|four|five|six|seven|eight|nine|ten|fourteen|fifteen|thirty|sixty|ninety|a few|a couple of|several)";
    private static final String EN_SPAN = " (?:business |working |calendar )?(?:hours?|days?|weeks?|months?)";
    /** 「30日内付款条款」说的是条款写的期限。 */
    private static final String IN_A_CLAUSE = "(?![^，。；]{0,10}(?:条款|條款|约定|約定|规定|規定))", IN_AN_EN_CLAUSE = "(?![^.;]{0,20}\\b(?:clauses?|provisions?)\\b)";

    /** 数字写的日期：两头都得落在月、日的范围里。「3.2」是小数或条款号，「12.5开庭」才是日期。 */
    private static final Pattern NUMERIC = Pattern.compile(NOT_A_NUMBERED_THING + "(?!24[-/]7(?!\\d))(?<a>\\d{1,2})(?<sep>[-/.])(?<b>\\d{1,2})(?:\\k<sep>\\d{2,4})?(?![\\d/-]|\\.\\d)" + UNIT + FRACTION
            + "(?<!\\.\\d(?! ?(?:开庭|開庭|到期|[之以]?[前后後]|的?(?:庭|会|會|安排|期限)|hearing|deadline)))");

    private static final Pattern DAY = Pattern.compile("\\d{4} ?[-/.年] ?\\d{1,2} ?[-/.月] ?\\d{1,2}(?!\\d)|(?<!\\d)20\\d{2}-(?:0[1-9]|1[0-2])(?![\\d-])"
            // 12月24日、12月的付款、十二月的付款；「一月一付」「六月期」不是
            + "|(?<![\\d.])(?:1[0-2]|0?[1-9]) ?月"
            + "|(?:十[一二]?|[一二三四五六七八九])月(?:" + ZH_NUMBER + "[日号號]|初" + ZH_NUMBER + "|[的份底初末中要到前内內付应應开開])|[正腊臘]月|(?<!当|當)初[一二三四五六七八九十](?![审審次步级級稿期])|廿[一二三四五六七八九]?"
            // 24日、24号；「民初1号」「第3号」「1号证据」是编号
            + "|(?<![\\d第字初終终执執刑民行-])\\d{1,2} ?(?:日(?!元|[以之]?[后後内內前])|[号號](?![证證案楼樓房線线机機文院厅廳法令码碼]))"
            + "|(?<![第一二三四五六七八九十])[二三]?十[一二三四五六七八九]?(?:日(?![以之]?[后後内內前])|[号號](?![证證案楼樓]))"
            // 星期
            + "|(?<![一二两兩几幾\\d])(?:周|週)(?:[一二三四五六末内內]|日(?![期程常志誌报報]))|(?:星期|礼拜|禮拜)[一二三四五六日天]"
            // 今天、明天……左右两边先排除「注明日期」「说明日程」「声明天然气」「先后天数」「提前天数」这类碰巧连着的
            + "|今[天日晚早晨夜]|明[早晚晨](?!期)|昨[天日晚夜]|[今明后後昨]儿"
            + "|明天(?!数|數|然(?![后後]))|(?<![注写寫说說声聲证證载載表列标標查阐闡申照鲜鮮透光])明日(?![期程常后後确確显顯白亮晰])"
            + "|(?<!先)[后後]天(?![性数數])|(?<![提目])前天(?![数數气氣])"
            + "|[次翌近当當隔]日(?![期常])|[当當隔改]天|[这這][几幾两兩]?[天日]|近期|最近[一二两兩三几幾\\d]"
            // 本周、下个月、本季度、年底、旬
            + "|(?<!基)[本下上这這][个個]?(?:周|週|星期|礼拜|禮拜)(?![期全密到折边邊围圍转轉详詳知刊])|(?:[本下上这這][個个]?)?月[底初末](?!级)"
            + "|(?<![基版样樣文日以])[本下上这這][个個]?(?:月|季|年)|[去今明来來]年|年[底末初]|岁末|歲末|[一二三四]季度|[上中下]旬"
            + "|元旦|春节|春節|除夕|清明|端午|中秋|国庆|國慶|圣诞|聖誕|劳动节|勞動節|双十[一二]|雙十[一二]|(?<![环章细情关季環細關])[节節][前后後]"
            // 三天后、48小时内、两个月后、前一天
            + "|(?:\\d{1,3}|" + ZH_NUMBER + "|半) ?[个個]?(?:工作|自然)?(?:天|日|周|週|星期|礼拜|禮拜|小时|小時|月) ?[以之]?[后後内內前]" + IN_A_CLAUSE
            + "|前 ?(?:\\d{1,3}|" + ZH_NUMBER + ") ?[个個]?(?:天|日|周|週|小时|小時)" + IN_A_CLAUSE
            + "|过[几两]天|過[幾兩]天"
            // 英文
            + "|(?i:\\b" + EN_MONTH + "\\.? {0,2}\\d{1,2}(?:st|nd|rd|th)?\\b(?!%)|\\b\\d{1,2}(?:st|nd|rd|th)? (?:of )?" + EN_MONTH + "\\b"
            + "|\\b(?:january|february|july|september|october|november|december)\\b"
            + "|\\b(?:in|by|before|after|until|till|since|during|for|from|this|next|last|early|late|mid|end of)[ -](?:march|april|may|june|august)\\b(?! i\\b)"
            + "|\\b(?:march|april|may|june|august)(?:'s)? (?:\\d{4}|payments?|hearings?|deadlines?|filings?|invoices?|schedule)\\b"
            + "|\\bthe (?:\\d{1,2}(?:st|nd|rd|th)|twenty-(?:first|second|third|fourth|fifth|sixth|seventh|eighth|ninth)|thirtieth|thirty-first)\\b"
            + "(?! (?:amendment|circuit|draft|part(?:y|ies)|defendant|plaintiff|respondent|claimant|version|clause|paragraph|section|page|edition|round|item|exhibit|floor|witness|district|claim|count|article|point|issue|request|agreement|schedule|condition|question|option|step)s?\\b)"
            + "|\\b(?:mon|tues|wednes|thurs|fri|satur|sun)days?\\b"
            + "|\\b(?:today|tonight|tomorrow|yesterday|tmrw?|eod|cob|eow|eom)\\b|\\bthis (?:morning|afternoon|evening)\\b"
            + "|\\b(?:this|next|last|coming|following) (?:week|month|quarter|year)\\b|\\bweekends?\\b|\\b(?:christmas|xmas|new year|thanksgiving|easter)\\b"
            + "|\\b(?:in|within) (?:the next )?" + EN_NUMBER + EN_SPAN + "\\b" + IN_AN_EN_CLAUSE
            + "|\\b" + EN_NUMBER + EN_SPAN + " (?:later|from now|ago|before|after)\\b" + IN_AN_EN_CLAUSE
            + "|\\bthe day (?:before|after)\\b|\\bend of (?:the |this |next )?(?:day|week|month|quarter|year)\\b|\\b(?:month|quarter|year)[- ]end\\b)"
            // 「Sun Yat-sen」「Sat down」不是星期
            + "|\\b(?:Tues?|Wed|Thu(?:rs?)?|Fri|(?:Mon|Sat|Sun)(?! (?:down\\b|[A-Z])))\\b|\\b(?:Feb|Aug|Sept?|Oct|Nov|Dec)\\b|\\bQ[1-4]\\b");

    private SuggestionDates() {
    }

    static boolean mentionsADay(String suggestion) {
        String text = Normalizer.normalize(suggestion, Normalizer.Form.NFKC);
        if (DAY.matcher(text).find()) return true;
        for (Matcher m = NUMERIC.matcher(text); m.find(); ) {
            int a = Integer.parseInt(m.group("a")), b = Integer.parseInt(m.group("b"));
            if (a >= 1 && b >= 1 && Math.min(a, b) <= 12 && Math.max(a, b) <= 31) return true;
        }
        return false;
    }
}
