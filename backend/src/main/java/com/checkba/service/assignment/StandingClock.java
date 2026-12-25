// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.LangText;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「重复词 + 具体钟点 + 要助理去做」的说法，如「每天 02:56 把这周要办的事列给我」。
 *
 * <p>判法：先把重复词换成 ®、钟点换成 ©，再看句子结构——时间前面只能是「以后 / 请 / 你」这类开场，时间后面紧跟着
 * 对助理的要求（提醒我、把……列给我、send me）。时间修饰的是别人的行为或一个事实（开庭、付款、到岗）、
 * 前面有第三方主语、或整句是在问问题，都不算。拿不准一律不算。
 */
final class StandingClock {
    private StandingClock() {}

    /** 从原话读出的时间。time 为 null = 钟点读不准（如「9 点」没说上午还是下午）。 */
    record Reading(String frequency, Integer dayOfWeek, String time) {}

    // ---- 中文（先去掉空白）

    private static final String ZH_DAYS = "一二三四五六日天";
    private static final Pattern ZH_REPEAT = Pattern.compile("每个?(?:(?<d>天|日(?!常)|(?=[早晚]))"
            + "|(?:周|星期|礼拜)(?<w>[" + ZH_DAYS + "](?:[" + ZH_DAYS + "](?!点))*(?:[和、跟与及到至](?:周|星期|礼拜)?[" + ZH_DAYS + "](?!点))*)"
            + "|(?<o>工作日|月的?(?:\\d{1,2}|[一二三四五六七八九十]{1,3})[号日]))"
            + "|(?<p>工作日)(?=每天|[早晚上下\\d])");
    private static final String ZH_PERIOD = "凌晨|清晨|早上|早晨|上午|中午|下午|傍晚|晚上|夜里|早|晚";
    private static final Pattern ZH_CLOCK = Pattern.compile("(?:(?<p>" + ZH_PERIOD + ")的?)?(?:"
            + "(?<![\\d:.])(?<h>\\d{1,2}):(?<m>[0-5]\\d)(?![\\d:])"
            + "|(?<![\\d:.第])(?<h2>\\d{1,2}|[一二两三四五六七八九十]{1,3})点(?:[钟整]|(?<half>半)|(?<q>[一三])刻"
            + "|(?<m2>[0-5]?\\d)分|(?<m3>[0-5]\\d)(?![\\d个份件条家位名天]))?(?!建议|意见|问题|理由|风险|要求|内容|注意|材料|想法))");

    private static final String ZH_OPEN = "(?:以后|今后|从(?:今天|明天|现在)(?:开始|起)|另外|好的|请|麻烦|帮我|替我|提醒我"
            + "|我?(?:希望|需要|想|要)(?:让)?你|能不能|能否|可不可以|你|可以|能|固定|在|§)*+";
    private static final String ZH_ADV = "(?:请|麻烦|你|就|都|先|再|各|自动|准时|定时|按时|主动)*+";
    private static final String ZH_ME = "(?:提醒|告诉|通知|发给|推给|[给帮替向跟让发])我(?![方司行所国家的]|打电话)";
    private static final String ZH_ASK = "(?:" + ZH_ME
            + "|[把将][^。！？!?；;]{0,100}?(?:" + ZH_ME + "|列|整理|汇总|总结|过一遍)"
            + "|提醒|列出|列一下|整理|汇总|总结|看一[下眼遍]|查一下|过一遍|出一?份|写一?份|(?:检查|核对)一[下遍]|我(?:需要|想要|要)(?:看到|收到)?一?份)";
    private static final String TIME = "(?:®+©|©®)";
    private static final List<Pattern> ZH_REQUEST = List.of(
            // 每天 9:00（，）提醒我……
            Pattern.compile("(?:^|[，,：:、。！!；;])" + ZH_OPEN + TIME + "(?:[和、跟]?©)*(?:之?前|左右)?[，,：:、]?" + ZH_ADV + ZH_ASK),
            // 每天 9:00，所有案件待办汇总给我
            Pattern.compile("(?:^|[，,：:、。！!；;])" + ZH_OPEN + TIME + "[，,](?:(?![他她它]|对方|被告|原告|公司|法院|客户)[^。！？!?；;，,®©]){1,30}?(?:汇总|整理|总结|列|发)好?给我(?!方)"),
            // 提醒我每天 9:00 看期限
            Pattern.compile("^" + ZH_OPEN + "(?<=提醒我)" + TIME + "(?!之?前|[，,的有是付支交到上下打开])"),
            // 每天把待办整理好，9:00 发我
            Pattern.compile("(?:^|[，,：:。])" + ZH_OPEN + "®" + ZH_ADV + ZH_ASK + "[^。！？!?；;®©]{0,80}©(?:之?前|左右)?(?:发|给|[。！!]|$)"),
            // 把待办发我，每天 9:00
            Pattern.compile("^" + ZH_OPEN + "(?:设成|" + ZH_ASK + ")[^。！？!?；;®©]{0,100}[，,](?:以后)?" + TIME + "[。！!]?$"));

    private static final Pattern ZH_THIRD = Pattern.compile("[他她它]|对方|被告|原告|[甲乙丙]方|员工|公司|法院|合同|协议|约定|规定|条款|租客|承租|出租|客户|证人|法官|昨天|上周");
    private static final Pattern ZH_NOT = Pattern.compile("取消|停掉|停止|关掉|删掉|暂停|改[成到为]|别再|不用|不要再"
            + "|我(?:发|列|写|出)?的(?:那|这|摘要|邮件|人)|(?:是谁|在哪里?|为什么|怎么[^，,。]{0,6}|多少|违[约法]|合法|算[^，,。]{0,6})[。！!]?$");
    /** 只有列出来的「不用 + 写内容的动词」（别的不用算、不要写结论）不算不要定时（dev-board#2811）；这一小句里再有定时的说法、或以「了」收住，就不在此列。 */
    private static final String ZH_CUT = "，,。；;！!：、（）()";
    private static final Pattern ZH_LIMIT = Pattern.compile("(?<=^|[" + ZH_CUT + "])(?:[^" + ZH_CUT + "每提我后这那\\d]{0,12}(?:的|其他|其它|其余)(?:不用|不要|别)再?(?:算|写|附|列|加|管|引用|分析|解释|说明|总结)"
            + "|(?:也|但|请)?(?:不用|不要|别)再?(?:解释|说明|分析|(?:算|写|附|列|加|引用|总结)(?=[^" + ZH_CUT + "])))"
            + "(?:(?!每|\\d{1,2}[:点]|定时|定期|交办|提醒|推送|自动|任务|日程|日历|给我|取消)[^" + ZH_CUT + "设停发了啦吧它]){0,30}(?=$|[" + ZH_CUT + "])");
    private static final Pattern ZH_POLITE_END = Pattern.compile("[，,]?(?:好吗|可以吗|行吗|好不好|行不行)[？?]?$");
    private static final Pattern ZH_POLITE_START = Pattern.compile("^(?:请?你(?:能不能|能否|可不可以|可以|能)|(?:能不能|能否|可不可以)(?:请|让)?(?:你|帮我))");
    private static final Pattern ZH_QUESTION = Pattern.compile("[？?]|[吗呢][。！!]?$");

    // ---- 英文

    private static final String EN_DAY = "monday|tuesday|wednesday|thursday|friday|saturday|sunday";
    private static final Pattern EN_REPEAT = Pattern.compile("\\b(?:(?:every|each)\\s+(?:(?<d>day)|(?<dp>morning|afternoon|evening|night)"
            + "|(?<w>" + EN_DAY + ")|(?<o>weekday|workday|business day|working day|month(?:\\s+on\\s+the\\s+\\d{1,2}(?:st|nd|rd|th)?)?))"
            + "|(?<d2>daily)|(?:weekly\\s+on|every\\s+week\\s+on)\\s+(?<w2>" + EN_DAY + ")s?|(?<o2>monthly(?:\\s+on\\s+the\\s+\\d{1,2}(?:st|nd|rd|th)?)?))\\b");
    private static final Pattern EN_CLOCK = Pattern.compile("(?:\\b(?:at|by)\\s+)?(?<![\\d:.])(?:(?<h>\\d{1,2})(?::(?<m>[0-5]\\d))?\\s?(?<ap>am|pm)\\b"
            + "|(?<h2>\\d{1,2}):(?<m2>[0-5]\\d)(?![\\d:])|(?<=at )(?<h3>\\d{1,2})\\b(?=\\s*(?:$|[,;.!]|[a-z]))(?!\\s*(?:percent|per|days?|weeks?|months?|hours?|minutes?|[a-z]+\\s+(?:street|road|avenue))\\b)(?:\\s*(?:o'clock|sharp))?)"
            + "(?:\\s+in\\s+the\\s+(?<p>morning|afternoon|evening))?");
    private static final String EN_OPEN = "(?:(?:from now on|going forward|please|okay|ok|also|can you|could you|would you|will you|i want you to"
            + "|i'd like you to|i would like you to|automatically)[\\s,:]*)*+";
    private static final String EN_ASK = "(?:send|give|remind|tell|show|email|list|summari[sz]e|prepare|brief|draft|write|compile|notify|review|check|go through|let me know|make it a standing instruction)"
            + "\\b(?!-|\\s+(?:is|are|was|were|must|shall|has|have|meetings?)\\b)";
    private static final String EN_TIME = "(?:®[\\s,]*©|©[\\s,]*®)";
    private static final String EN_GAP = "(?:(?!\\b(?:that|which|who|whose|when|where|start\\w*|held|begin\\w*|pays?|paid|due|hearings?|payments?|scheduled)\\b)[^®©:]){0,120}";
    private static final List<Pattern> EN_REQUEST = List.of(
            Pattern.compile("^" + EN_OPEN + EN_TIME + "[\\s,:]*" + EN_OPEN + EN_ASK),
            Pattern.compile("^" + EN_OPEN + EN_ASK + EN_GAP + EN_TIME + "(?:\\s*$|[\\s]*,|\\s+(?:to|about|with|of|what|if)\\b)"),
            Pattern.compile("^" + EN_OPEN + "(?:(?:do )?the same(?: thing)?|i(?:'d like| would like| want| need) (?:an?|my|the)\\b" + EN_GAP + ")\\s*" + EN_TIME + "\\s*$"),
            Pattern.compile("^" + EN_OPEN + "®[\\s,]*" + EN_OPEN + EN_ASK + EN_GAP + "©\\s*(?:$|,)"),
            Pattern.compile("^" + EN_OPEN + "(?:set up|create|schedule)\\s+an?\\s+®[^®©]{0,40}[:,]\\s*©[\\s,]*" + EN_ASK));
    private static final Pattern EN_NOT = Pattern.compile("\\b(?:stop|cancel|delete|pause|don't|do not|no longer|instead of)\\b");
    private static final Pattern EN_LIMIT = Pattern.compile("(?<=^|[,.;:!?\\n(]|[,.;:!?\\n(] |and |but )(?:please )?(?:don't|do not) (?:calculate|include|add|list|write|attach|analy[sz]e|explain|quote) "
            + "(?!(?:this|that|them|these|me|my|to)\\b)(?:(?!\\b(?:every|each|daily|weekly|monthly|at \\d|schedul|remind|send|recurring|standing|tasks?\\b|instructions?\\b|calendar|it\\b|any ?more|again|automat|stop|cancel))"
            + "[^,.;:!?\\n]){1,80}(?=$|[,.;:!?\\n])");
    private static final Pattern EN_POLITE_START = Pattern.compile("^(?:can|could|would|will) you\\b");

    /** 说的是已有的那条交办（问状态、要改、要停），不是要新设：没有查改停的工具，模型只能用文字答，不能接「没有设成」。 */
    private static final Pattern EXISTING = Pattern.compile("(?<!设成|设个|设一条)交办|设过|已经设|还在|删|改一下|先别|吧[。！!]?$"
            + "|\\b(?:already|existing|that one|is that)\\b", Pattern.CASE_INSENSITIVE);

    /** 整句里引起来的内容（案件名、引用的话）不参与判断。 */
    private static final Pattern QUOTED = Pattern.compile(
            "[\\u3008\\u300a\\u300c\\u300e\\u201c\"][^\\u3009\\u300b\\u300d\\u300f\\u201d\"]{0,80}[\\u3009\\u300b\\u300d\\u300f\\u201d\"]");

    static boolean matches(String text) {
        return scan(text) != null;
    }

    /** 读出的频率与时间；不是这类请求、频率交办工具不支持（工作日、每月）、或有两种说法时返回 null。 */
    static Reading read(String text) {
        Scan s = scan(text);
        if (s == null || s.kinds.size() != 1 || s.times.size() != 1) return null;
        String kind = s.kinds.iterator().next(), time = s.times.iterator().next();
        time = time.startsWith("?") ? null : time;
        if (s.zh ? Pattern.compile("周末|除|节假日|工作日|[周期拜][" + ZH_DAYS + "]").matcher(s.rest).find()
                : Pattern.compile("\\b(?:weekends?|except|weekdays?|holidays?|other|" + EN_DAY + ")\\b").matcher(s.rest).find()) return null;
        if ("D".equals(kind)) return new Reading(AssistantAssignment.DAILY, null, time);
        return kind.matches("[1-7]") ? new Reading(AssistantAssignment.WEEKLY, Integer.valueOf(kind), time) : null;
    }

    /** 要的频率交办设不了（工作日 / 每月 / 一周多天）时贴在交办提示末尾的一段，只给模型看；其余为空串。 */
    static String unsupportedNote(String text) {
        // 只看这句请求自己的重复词：别处的「3 个工作日内」「每月底我再看」不算，那些照常可以设
        Scan s = scan(text);
        String offerZh, offerEn;
        switch (s == null ? "" : s.unsupported()) {
            case "O" -> {
                offerZh = "这里最接近的是“每天”，不是每周一";
                offerEn = "the closest here is \"every day\", not \"every Monday\"";
            }
            case "M" -> {
                offerZh = "律师要的频率没有接近的，说明照原话设不了，可以问要不要改成每周某一天";
                offerEn = "nothing is close to what was asked, so say it cannot be done as asked; one day each week may be offered";
            }
            case "X" -> {
                offerZh = "这里可以每周只选一天，或改成每天";
                offerEn = "here that is one of the days, or every day";
            }
            default -> {
                return "";
            }
        }
        return LangText.of("如果是交办：律师要的频率现在设不了。先用一句话说明这个频率现在设不了、目前只能设“每天”或“每周某一天”，再问律师要哪一种（" + offerZh
                        + "）；用 ask_user 问时，把这句说明写在问题的开头，不要只列选项。律师选定之前不要调用 create_assignment，也不要自己换成别的频率。",
                " If it is a standing instruction: the schedule asked for is not available. First say in one sentence that this schedule cannot be set right now and that only \"every day\" or "
                        + "\"one day each week\" can be; only then ask which the lawyer wants (" + offerEn
                        + "). When you ask with ask_user, put that sentence at the start of the question; do not just list choices. Do not call create_assignment or switch to another frequency until the lawyer has chosen.");
    }

    /** 从原话读出的频率与时间，单独一条、整个回合都留着，只给模型看；读不出时为空串。只说「要设的话照这个填」，不催它去设。 */
    static String note(String text) {
        Reading r = read(text);
        if (r == null) return "";
        int d = r.dayOfWeek() == null ? 0 : r.dayOfWeek();
        String args = "frequency=" + r.frequency() + (d == 0 ? "" : ", dayOfWeek=" + d) + (r.time() == null ? "" : ", timeOfDay=" + r.time());
        String zh = d == 0 ? "每天" : "每周" + ZH_DAYS.charAt(d - 1);
        String en = d == 0 ? "every day" : "every " + capital(EN_DAY.split("\\|")[d - 1]);
        return r.time() == null
                ? LangText.of("[系统提示] 如果这一轮要设交办：律师原话的频率是" + zh + "（" + args + "），照这个填，不要改。",
                        "[System note] If you set up a standing instruction in this turn: in the lawyer's own words the frequency is " + en + " (" + args + "); use exactly this.")
                : LangText.of("[系统提示] 如果这一轮要设交办：律师原话的频率是" + zh + "、时间是 " + r.time() + "（" + args + "），照这个填，不要改。",
                        "[System note] If you set up a standing instruction in this turn: in the lawyer's own words the frequency is " + en + " and the time is " + r.time()
                                + " (" + args + "); use exactly these.");
    }

    private static String capital(String s) {
        return s.substring(0, 1).toUpperCase(Locale.ROOT) + s.substring(1);
    }

    /**
     * 给了交办提示、这一轮却没有出确认卡时，程序接在回答末尾给律师看的一句：没有设成，怎样说就能设。
     * 只管本类认出来的说法；旧规则（新文件、动词式重复、日期临近）给的提示不加，返回空串，免得接在普通法律回答后面。
     */
    static String notSetNotice(String text) {
        Reading r = read(text);
        Scan s = scan(text);
        if (s == null || EXISTING.matcher(QUOTED.matcher(text).replaceAll("").replaceAll("(?<!\\w)\\s+|\\s+(?!\\w)", "")).find()) return "";
        if (r != null) {
            String zh = r.dayOfWeek() == null ? "每天" : "每周" + ZH_DAYS.charAt(r.dayOfWeek() - 1);
            String en = r.dayOfWeek() == null ? "every day" : "every " + capital(EN_DAY.split("\\|")[r.dayOfWeek() - 1]);
            return r.time() == null
                    ? LangText.of("\n\n这次还没有设成定时。想让我" + zh + "自动做，回一句“设成交办，" + zh + "”，再写上几点（上午还是下午）。",
                            "\n\nNothing was set to repeat this time. To have me do it " + en + ", reply \"Make it a standing instruction, " + en + "\" and add the time (am or pm).")
                    : LangText.of("\n\n这次还没有设成定时。想让我" + zh + " " + r.time() + " 自动做，回一句“设成交办，" + zh + " " + r.time() + "”就行。",
                            "\n\nNothing was set to repeat this time. To have me do it " + en + " at " + r.time() + ", reply \"Make it a standing instruction, " + en + " at " + r.time() + "\".");
        }
        return LangText.of("\n\n这次还没有设成定时。目前只能设“每天”或“每周某一天”的一个时间；选好后回一句“设成交办”，写明哪一种、几点。",
                "\n\nNothing was set to repeat this time. Right now only one time every day, or one time on one day each week, can be set; reply \"Make it a standing instruction\" with the one you want and the time.");
    }

    private static final String STOP_ZH = "取消|停掉|停止|关掉|删掉|暂停", NO_ZH = STOP_ZH + "|不用|不要|不必|无需|不需要|别(?![的人处家])", NO_EN = "\\b(?:stop|cancel|delete|pause|don't|do not|no longer|no need)\\b";
    private static final Pattern REFUSAL = Pattern.compile("(?:" + NO_ZH + ")再?算?|" + NO_EN);
    /** 直接说停、说不要某条定时的：取消每天 9:00 的提醒、那条交办停掉、cancel the daily 9:00 reminder。 */
    private static final Pattern STOPS_ONE = Pattern.compile("(?:(?:" + NO_ZH + ")[^" + ZH_CUT + "]{0,12}(?:定时(?:任务)?|交办)|(?:" + STOP_ZH + ")[^" + ZH_CUT + "]{0,12}提醒)(?=$|[了吧" + ZH_CUT + "])"
            + "|(?:" + STOP_ZH + ")[^" + ZH_CUT + "]{0,12}每[^" + ZH_CUT + "]{0,8}\\d{1,2}[:点]|(?:定时(?:任务)?|交办|的提醒)(?:都|也|先|就|帮我){0,2}(?:" + STOP_ZH + "|不用了|不要了)|" + NO_EN
            + "[^,.;!?\\n]{0,40}\\b(?:(?:recurring|scheduled|standing) (?:tasks?|instructions?|reminders?)|(?:daily|weekly|every|each)\\b[^,.;!?\\n]{0,20}\\d)");

    /** 见 {@link StandingRequest#unclearNotice}。粘贴的长文、问句、点确认卡的回答不管。 */
    static String unclearNotice(String text) {
        if (text == null || text.length() > StandingRequest.MAX_TYPED_LENGTH || text.stripLeading().startsWith("<ask_user_answer")) return "";
        String t = QUOTED.matcher(text.toLowerCase(Locale.ROOT).replace('\u2019', '\'')).replaceAll("§"), s = t.replaceAll("(?<!\\w)\\s+|\\s+(?!\\w)", "");
        if (!REFUSAL.matcher(s).find() || ZH_QUESTION.matcher(s).find()
                || !STOPS_ONE.matcher(s).find() && scan(REFUSAL.matcher(t).replaceAll("")) == null) return "";
        return LangText.of("\n\n这次没有新设定时任务，已有的也没有改动。要新设，请换个说法再说一次；要停用已有的，请到助理的“交办”页操作。",
                "\n\nNo scheduled task was set up this time, and existing ones were not changed. To set one up, please say it again in other words; to stop an existing one, go to the assistant's Standing Instructions page.");
    }

    /** kinds：D 每天、1–7 每周几、X 一周多天、O 工作日、M 每月；times：HH:mm，读不准的记 ?钟点；rest：去掉时间之后的原句。 */
    private record Scan(boolean zh, Set<String> kinds, Set<String> times, String rest) {
        /** 交办工具设不了的那种频率（O / M / X）；设得了或说法不止一种时为空串。 */
        String unsupported() {
            Set<String> k = new HashSet<>(kinds);
            if (k.contains("O")) k.remove("D"); // 「工作日每天」
            String only = k.size() == 1 ? k.iterator().next() : "";
            return only.matches("[OMX]") ? only : "";
        }
    }

    private static Scan scan(String text) {
        if (text == null || text.length() > 2000 || text.stripLeading().startsWith("<ask_user_answer")) return null;
        String t = QUOTED.matcher(text.strip().toLowerCase(Locale.ROOT).replace('®', ' ').replace('©', ' ')).replaceAll("§");
        return t.contains("每") ? scanZh(t.replaceAll("\\s+", "").replaceAll("(?<=\\d)：(?=\\d)", ":"))
                : scanEn(t.replace("a.m.", "am").replace("p.m.", "pm").replace('\u2019', '\''));
    }

    private static Scan scanZh(String s) {
        s = ZH_POLITE_END.matcher(s).replaceAll("");
        if (ZH_NOT.matcher(ZH_LIMIT.matcher(s).replaceAll("§")).find() || ZH_QUESTION.matcher(s).find() && !ZH_POLITE_START.matcher(s).find()) return null;
        Set<String> kinds = new HashSet<>(), times = new HashSet<>();
        String marked = ZH_REPEAT.matcher(s).replaceAll(m -> {
            String w = m.group(2);
            kinds.add(m.group(1) != null ? "D" : w != null ? w.length() == 1 ? String.valueOf(Math.min(ZH_DAYS.indexOf(w) + 1, 7)) : "X" : m.group().contains("月") ? "M" : "O");
            return "®";
        });
        String unmarked = ZH_CLOCK.matcher(marked).replaceAll("");
        boolean strayPeriod = Pattern.compile("(?:" + ZH_PERIOD + ")").matcher(unmarked).find();
        Matcher c = ZH_CLOCK.matcher(marked);
        StringBuilder out = new StringBuilder();
        while (c.find()) {
            String p = c.group("p");
            boolean colon = c.group("h") != null;
            int h = colon ? Integer.parseInt(c.group("h")) : number(c.group("h2"));
            if (h < 0 || h > 24 || "一".equals(c.group("h2")) && (p == null || p.length() == 1)) { c.appendReplacement(out, "§"); continue; }
            String m = colon ? c.group("m") : c.group("half") != null ? "30" : c.group("q") != null ? "一".equals(c.group("q")) ? "15" : "45"
                    : c.group("m2") != null ? c.group("m2") : c.group("m3");
            times.add(p == null && (!colon || strayPeriod) ? "?" + h : hhmm(h, m, p));
            c.appendReplacement(out, "©");
        }
        String tokens = c.appendTail(out).toString();
        int first = tokens.indexOf('®');
        if (kinds.isEmpty() || times.isEmpty() || ZH_THIRD.matcher(tokens.substring(0, first)).find()) return null;
        return ZH_REQUEST.stream().anyMatch(q -> q.matcher(tokens).find()) ? new Scan(true, kinds, times, tokens) : null;
    }

    private static Scan scanEn(String s) {
        if (EN_NOT.matcher(EN_LIMIT.matcher(s).replaceAll("")).find() || s.contains("?") && !EN_POLITE_START.matcher(s).find()) return null;
        for (String sentence : s.split("[;!?\\n]|\\.(?=\\s|$)")) {
            Set<String> kinds = new HashSet<>(), times = new HashSet<>(), dayPart = new HashSet<>();
            String marked = EN_REPEAT.matcher(sentence.strip()).replaceAll(m -> {
                String w = m.group(3) != null ? m.group(3) : m.group(6);
                if (m.group(2) != null) dayPart.add(m.group(2));
                kinds.add(w != null ? String.valueOf(List.of(EN_DAY.split("\\|")).indexOf(w) + 1)
                        : m.group(1) != null || m.group(2) != null || m.group(5) != null ? "D" : m.group().contains("month") ? "M" : "O");
                return "®";
            });
            boolean strayPeriod = Pattern.compile("\\b(?:morning|afternoon|evening|tonight|night|noon)\\b")
                    .matcher(EN_CLOCK.matcher(marked).replaceAll("")).find();
            String tokens = EN_CLOCK.matcher(marked).replaceAll(m -> {
                String h = m.group(1) != null ? m.group(1) : m.group(4) != null ? m.group(4) : m.group(6);
                String p = m.group(3) != null ? m.group(3) : m.group(7) != null ? m.group(7) : dayPart.size() == 1 ? dayPart.iterator().next() : null;
                boolean conflict = m.group(3) != null && !dayPart.isEmpty()
                        && dayPart.contains("morning") == "pm".equals(m.group(3));
                times.add(conflict || p == null && (m.group(4) == null || strayPeriod) ? "?" + h
                        : hhmm(Integer.parseInt(h), m.group(2) != null ? m.group(2) : m.group(5), p));
                return "©";
            });
            if (!kinds.isEmpty() && !times.isEmpty() && EN_REQUEST.stream().anyMatch(q -> q.matcher(tokens).find())) {
                return new Scan(false, kinds, times, tokens);
            }
        }
        return null;
    }

    /** 24 小时制 HH:mm；钟点与时段对不上（如「晚上 2 点」「上午 12 点」）时为 ?钟点。 */
    private static String hhmm(int h, String minute, String period) {
        int v = switch (period == null ? "" : period) {
            case "" -> h;
            case "am" -> h >= 1 && h <= 12 ? h % 12 : -1;
            case "pm" -> h >= 1 && h <= 12 ? h % 12 + 12 : -1;
            case "凌晨" -> h <= 6 ? h : -1;
            case "清晨", "早上", "早晨", "上午", "早", "morning" -> h >= 5 && h <= 11 ? h : -1;
            case "中午" -> h == 11 || h == 12 ? h : h == 1 || h == 2 ? h + 12 : -1;
            case "下午", "afternoon" -> h >= 1 && h <= 7 ? h + 12 : h >= 13 && h <= 19 ? h : -1;
            default -> h >= 5 && h <= 11 ? h + 12 : h >= 17 && h <= 23 ? h : -1;
        };
        return v < 0 || v > 23 ? "?" + h : String.format(Locale.ROOT, "%02d:%02d", v, minute == null ? 0 : Integer.parseInt(minute));
    }

    /** 1–99 的阿拉伯或中文数字；读不出为 -1。 */
    private static int number(String s) {
        if (s.matches("\\d+")) return Integer.parseInt(s);
        String digits = "零一二三四五六七八九";
        s = s.replace('两', '二');
        int ten = s.indexOf('十');
        if (ten < 0) return s.length() == 1 ? digits.indexOf(s) : -1;
        if (ten > 1 || s.length() - ten > 2) return -1;
        int tens = ten == 0 ? 1 : digits.indexOf(s.charAt(0)), ones = ten == s.length() - 1 ? 0 : digits.indexOf(s.charAt(ten + 1));
        return tens < 0 || ones < 0 ? -1 : tens * 10 + ones;
    }
}
