// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.insight;

import com.checkba.service.evidence.EvidenceChecks;
import com.checkba.service.legal.cn.ChineseNumerals;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 对照卷宗核对（dev-board#1891）：当前文书与项目内证据材料之间的<b>确定性</b>要素比对。纯函数，不碰 IO、不调模型。
 *
 * <p>抽五类要素：日期（含「2026年3月5日」「3月5日」「2026-03-15」「20260315」）、金额（含大写）、
 * 主体名（企业全称、带角色标签的自然人）、统一社会信用代码（只认校验位正确的）、银行账号（带账号/卡号标签的）。
 *
 * <p>比对靠<b>上下文</b>而不是「同类值不同就报」：文书按句切、证据按行切（短材料另加整份一段）。
 * 一句文书与一段证据要同时满足两条才算说的是同一件事——
 * ① 至少一个<b>锚点</b>要素逐值相等（同一笔金额、同一个账号、同一主体…）；
 * ② 双方提到的<b>事件类型</b>相交（都是转账/支付，或都是签订…，见 {@link #EVENTS}）。
 * 然后同一类要素两边各剩<b>恰好一个</b>对不上的值才报冲突；剩两个以上（不知道谁对谁）一律不报。
 * 文书里的值在任何一段关联证据里出现过，就算有据，不报。口径与 {@link DocInsightChecks} 相同：宁可漏报不误报。
 */
public final class CaseFileCrossCheck {

    private CaseFileCrossCheck() {
    }

    public enum Kind { DATE, AMOUNT, PARTY, USCC, ACCOUNT }

    /** 一个要素：value 为归一后的值，raw 为原文逐字片段，[start,end) 是在所属段落 text 里的位置。 */
    public record Fact(Kind kind, String value, String raw, int start, int end) {}

    /** 一个比对单元：文书的一句、证据的一行或整份短材料。text 是原文逐字片段。 */
    public record Segment(String text, String locator, List<Fact> facts, Set<String> events) {}

    /** 一份证据材料。 */
    public record Source(Long fileId, String name, List<Segment> segments) {}

    /**
     * 一处冲突。docQuote / evidenceQuote 都是各自原文的逐字片段；docRaw 是 docQuote 的逐字子串。
     * suggestedText 只在能机械换写时给（日期、阿拉伯数字金额、账号、信用代码、主体名），大写金额等为 null。
     */
    public record Conflict(Kind kind, String docRaw, String docQuote, String docLocator,
                           String evidenceRaw, String evidenceQuote, Long evidenceFileId, String evidenceFile,
                           String evidenceLocator, List<String> anchors, String suggestedText) {}

    // ==================== 事件类型 ====================

    /** 事件类型 → 关键词。只用来判断两处说的是不是同一类事，不做语义判断。 */
    static final Map<String, List<String>> EVENTS = new LinkedHashMap<>();

    static {
        EVENTS.put("pay", List.of("转账", "汇款", "汇入", "转入", "转出", "支付", "付款", "打款", "交易", "收款",
                "还款", "存入", "划款", "划转", "入账", "出账", "回单", "流水", "transfer", "payment", "paid", "remit"));
        EVENTS.put("sign", List.of("签订", "签署", "签约", "订立", "签字", "盖章", "signed", "executed"));
        EVENTS.put("deliver", List.of("交付", "交货", "送达", "发货", "收货", "签收", "delivered", "delivery"));
        EVENTS.put("debt", List.of("尚欠", "结欠", "拖欠", "欠款", "未还", "未付", "逾期", "outstanding", "overdue"));
        EVENTS.put("register", List.of("成立", "注册", "登记", "设立", "incorporated", "registered"));
        EVENTS.put("due", List.of("到期", "届满", "期限", "截止", "deadline", "due date"));
    }

    static Set<String> eventsOf(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null || text.isEmpty()) return out;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        for (Map.Entry<String, List<String>> e : EVENTS.entrySet()) {
            for (String k : e.getValue()) {
                if (lower.contains(k)) {
                    out.add(e.getKey());
                    break;
                }
            }
        }
        return out;
    }

    // ==================== 抽取 ====================

    private static final String CN_DIGITS = "零〇壹贰叁肆伍陆柒捌玖一二两三四五六七八九";
    private static final String CN_UNITS = "拾佰仟万亿十百千";

    private static final Pattern ACCOUNT = Pattern.compile(
            "(?:账号|帐号|卡号|账户|帐户|account(?:\\s*no\\.?)?)\\s*[：:]?\\s*((?:\\d[ -]?){11,24}\\d)(?![\\d*])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DATE_CN = Pattern.compile("(\\d{4})\\s*年\\s*(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]");
    private static final Pattern DATE_CN_NUM = Pattern.compile("([〇零一二三四五六七八九]{4})年([一二三四五六七八九十]{1,3})月([一二三四五六七八九十]{1,3})[日号]");
    private static final Pattern DATE_SEP = Pattern.compile("(?<![\\d.])(\\d{4})([-/.])(\\d{1,2})\\2(\\d{1,2})(?![\\d])");
    private static final Pattern DATE_COMPACT = Pattern.compile("(?<![\\d.,])((?:19|20)\\d{2})(\\d{2})(\\d{2})(?![\\d.,])");
    private static final Pattern DATE_MD = Pattern.compile("(?<![\\d年])(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]");
    private static final Pattern AMOUNT_CAPITAL = Pattern.compile(
            "([" + CN_DIGITS + CN_UNITS + "]+)[元圆](?:([" + CN_DIGITS + "])角)?(?:([" + CN_DIGITS + "])分)?(?:整|正)?");
    private static final Pattern AMOUNT_UNIT = Pattern.compile(
            "(?:(?:人民币|RMB|CNY|￥|¥)\\s*)?(?<![\\d.,])(\\d{1,3}(?:,\\d{3})+|\\d+)(\\.\\d+)?\\s*(万元|亿元|元|圆)");
    private static final Pattern AMOUNT_SYMBOL = Pattern.compile(
            "(?:人民币|RMB|CNY|￥|¥)\\s*(\\d{1,3}(?:,\\d{3})+|\\d+)(\\.\\d+)?(?![\\d.,%])");
    private static final Pattern AMOUNT_BARE = Pattern.compile(
            "(?<![\\d.,])(\\d{1,3}(?:,\\d{3})+(?:\\.\\d{1,2})?|\\d+\\.\\d{2})(?![\\d.,%])");
    private static final Pattern COMPANY = Pattern.compile(
            "[\\u4e00-\\u9fa5（）()]{2,30}?(?:有限责任公司|股份有限公司|有限公司|合伙企业|律师事务所|分行|支行)");
    /** 主体名前面常粘着的角色词与连接词：取最后一次出现之后的部分。 */
    private static final Pattern PARTY_PREFIX = Pattern.compile(
            ".*(?:原告|被告|第三人|甲方|乙方|丙方|申请人|上诉人|收款人|付款人|对方户名|户名|名称|与|和|及|向|对|由|经|于)[：:]?");
    private static final Pattern PERSON = Pattern.compile(
            "(?:原告|被告|第三人|申请人|被申请人|借款人|出借人|收款人|付款人|对方户名|户名|收款方|付款方|姓名)[：:\\s]*"
                    + "([\\u4e00-\\u9fa5]{2,3})(?=[，。、；：:,;\\s（()）]|$|于|向|与|和|及|的|在|为|称|系|已|将|通过|共"
                    + "|支付|转账|借款|出借|归还|返还|偿还|签订|签署|出具|收到|确认|承诺|同意)");
    private static final Set<String> PERSON_STOP = Set.of("认为", "诉称", "主张", "请求", "同意", "确认", "承认", "表示",
            "提出", "声称", "辩称", "方面", "双方", "本人", "公司", "应当", "未能", "多次", "一方", "账户", "账号");

    /** 从一段文字里抽全部要素，按位置排序；先抽的类别占住的区间后抽的不再重复占。 */
    public static List<Fact> extract(String text) {
        List<Fact> facts = new ArrayList<>();
        if (text == null || text.isEmpty()) return facts;
        boolean[] taken = new boolean[text.length()];

        Matcher m = EvidenceChecks.usccPattern().matcher(text);
        while (m.find()) {
            if (EvidenceChecks.usccValid(m.group())) add(facts, taken, Kind.USCC, m.group(), m.group(), m.start(), m.end());
        }
        m = ACCOUNT.matcher(text);
        while (m.find()) {
            String digits = m.group(1).replaceAll("[^0-9]", "");
            if (digits.length() >= 12 && digits.length() <= 25) {
                add(facts, taken, Kind.ACCOUNT, digits, m.group(1), m.start(1), m.end(1));
            }
        }
        m = DATE_CN.matcher(text);
        while (m.find()) addDate(facts, taken, m.group(1), m.group(2), m.group(3), m);
        m = DATE_CN_NUM.matcher(text);
        while (m.find()) {
            Long y = ChineseNumerals.parse(m.group(1)), mo = ChineseNumerals.parse(m.group(2)), d = ChineseNumerals.parse(m.group(3));
            if (y != null && mo != null && d != null) addDate(facts, taken, String.valueOf(y), String.valueOf(mo), String.valueOf(d), m);
        }
        m = DATE_SEP.matcher(text);
        while (m.find()) addDate(facts, taken, m.group(1), m.group(3), m.group(4), m);
        m = DATE_COMPACT.matcher(text);
        while (m.find()) addDate(facts, taken, m.group(1), m.group(2), m.group(3), m);
        m = DATE_MD.matcher(text);
        while (m.find()) addDate(facts, taken, null, m.group(1), m.group(2), m);

        m = AMOUNT_CAPITAL.matcher(text);
        while (m.find()) {
            if (!containsAny(m.group(1), CN_DIGITS + CN_UNITS)) continue;
            BigDecimal v = parseCapital(m.group(1), m.group(2), m.group(3));
            if (v != null && v.signum() > 0) add(facts, taken, Kind.AMOUNT, key(v), m.group(), m.start(), m.end());
        }
        m = AMOUNT_UNIT.matcher(text);
        while (m.find()) {
            BigDecimal v = arabic(m.group(1), m.group(2));
            if (v == null) continue;
            String unit = m.group(3);
            if (unit.startsWith("万")) v = v.multiply(BigDecimal.valueOf(10_000));
            else if (unit.startsWith("亿")) v = v.multiply(BigDecimal.valueOf(100_000_000));
            add(facts, taken, Kind.AMOUNT, key(v), m.group(), m.start(), m.end());
        }
        m = AMOUNT_SYMBOL.matcher(text);
        while (m.find()) {
            BigDecimal v = arabic(m.group(1), m.group(2));
            if (v != null) add(facts, taken, Kind.AMOUNT, key(v), m.group(), m.start(), m.end());
        }
        m = AMOUNT_BARE.matcher(text);
        while (m.find()) {
            BigDecimal v = arabic(m.group(1), null);
            if (v != null && v.signum() > 0) add(facts, taken, Kind.AMOUNT, key(v), m.group(), m.start(), m.end());
        }

        m = COMPANY.matcher(text);
        while (m.find()) {
            String raw = m.group();
            Matcher p = PARTY_PREFIX.matcher(raw);
            int cut = p.lookingAt() ? p.end() : 0;
            String name = raw.substring(cut);
            if (name.length() >= 4 && !EvidenceChecks.stripOrgSuffix(name).isEmpty()) {
                add(facts, taken, Kind.PARTY, EvidenceChecks.compact(name), name, m.start() + cut, m.end());
            }
        }
        m = PERSON.matcher(text);
        while (m.find()) {
            String name = m.group(1);
            // 「被告转账支付」里的「转账」不是人名：事件词一律不收
            if (!PERSON_STOP.contains(name) && eventsOf(name).isEmpty()) add(facts, taken, Kind.PARTY, name, name, m.start(1), m.end(1));
        }
        facts.sort(java.util.Comparator.comparingInt(Fact::start));
        return facts;
    }

    private static void addDate(List<Fact> facts, boolean[] taken, String y, String mo, String d, Matcher m) {
        int month = Integer.parseInt(mo), day = Integer.parseInt(d);
        if (month < 1 || month > 12 || day < 1 || day > 31) return;
        if (y != null) {
            int year = Integer.parseInt(y);
            if (year < 1900 || year > 2100) return;
            try {
                java.time.LocalDate.of(year, month, day);
            } catch (java.time.DateTimeException invalid) {
                return;
            }
        }
        String value = (y == null ? "----" : y) + "-" + two(month) + "-" + two(day);
        add(facts, taken, Kind.DATE, value, m.group(), m.start(), m.end());
    }

    private static void add(List<Fact> facts, boolean[] taken, Kind kind, String value, String raw, int start, int end) {
        for (int i = start; i < end; i++) if (taken[i]) return;
        for (int i = start; i < end; i++) taken[i] = true;
        facts.add(new Fact(kind, value, raw, start, end));
    }

    private static boolean containsAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) if (chars.indexOf(s.charAt(i)) >= 0) return true;
        return false;
    }

    private static BigDecimal arabic(String integer, String fraction) {
        try {
            return new BigDecimal(integer.replace(",", "") + (fraction == null ? "" : fraction));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 中文（大写或小写）金额 → 元。认不出返回 null，绝不猜。 */
    static BigDecimal parseCapital(String integer, String jiao, String fen) {
        Long yuan = parseChineseInteger(integer);
        if (yuan == null) return null;
        BigDecimal v = BigDecimal.valueOf(yuan);
        if (jiao != null) v = v.add(BigDecimal.valueOf(digit(jiao.charAt(0))).movePointLeft(1));
        if (fen != null) v = v.add(BigDecimal.valueOf(digit(fen.charAt(0))).movePointLeft(2));
        return v;
    }

    /** 拾佰仟万亿记数法（壹拾贰万叁仟肆佰伍拾陆 → 123456）。字符不认识、次序错乱一律 null。 */
    static Long parseChineseInteger(String s) {
        if (s == null || s.isEmpty()) return null;
        long yi = 0, wan = 0, section = 0, number = 0;
        int lastSmallUnit = Integer.MAX_VALUE;
        boolean any = false, prevDigit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int d = digit(c);
            if (d >= 0) {
                // 无单位连写（二〇二六）不是金额写法；「零」后接数字（壹仟零伍）是
                if (prevDigit && number != 0) return null;
                prevDigit = true;
                number = d;
                any = true;
                continue;
            }
            prevDigit = false;
            int unit = switch (c) {
                case '拾', '十' -> 10;
                case '佰', '百' -> 100;
                case '仟', '千' -> 1000;
                default -> 0;
            };
            if (unit > 0) {
                if (unit >= lastSmallUnit) return null;
                section += (number == 0 ? (unit == 10 ? 1 : 0) : number) * unit;
                if (number == 0 && unit != 10) return null;
                number = 0;
                lastSmallUnit = unit;
                any = true;
            } else if (c == '万') {
                long part = section + number;
                if (part == 0 || wan > 0) return null;
                wan = part * 10_000L;
                section = number = 0;
                lastSmallUnit = Integer.MAX_VALUE;
            } else if (c == '亿') {
                long part = wan + section + number;
                if (part == 0 || yi > 0) return null;
                yi = part * 100_000_000L;
                wan = section = number = 0;
                lastSmallUnit = Integer.MAX_VALUE;
            } else {
                return null;
            }
        }
        return any ? yi + wan + section + number : null;
    }

    private static int digit(char c) {
        return switch (c) {
            case '零', '〇' -> 0;
            case '壹', '一' -> 1;
            case '贰', '二', '两' -> 2;
            case '叁', '三' -> 3;
            case '肆', '四' -> 4;
            case '伍', '五' -> 5;
            case '陆', '六' -> 6;
            case '柒', '七' -> 7;
            case '捌', '八' -> 8;
            case '玖', '九' -> 9;
            default -> -1;
        };
    }

    private static String key(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static String two(int n) {
        return n < 10 ? "0" + n : String.valueOf(n);
    }

    // ==================== 切段 ====================

    private static final Pattern PAGE_MARK = Pattern.compile("^---\\s*第\\s*(\\d+)\\s*页.*---\\s*$");
    /** 整份材料不超过这么长时另加一段「全文」：单据照片的日期、金额、户名常各占一行，按行切就没有锚点。 */
    static final int WHOLE_FILE_MAX_CHARS = 1200;

    /** 文书按句切（。！？；与换行），定位到「第 N 段」。 */
    public static List<Segment> documentSegments(String text) {
        List<Segment> out = new ArrayList<>();
        if (text == null) return out;
        String[] paragraphs = text.split("\n", -1);
        int para = 0;
        for (String p : paragraphs) {
            if (p.isBlank()) continue;
            para++;
            int from = 0;
            for (int i = 0; i <= p.length(); i++) {
                if (i == p.length() || "。！？；!?;".indexOf(p.charAt(i)) >= 0) {
                    int end = Math.min(p.length(), i + 1);
                    addSegment(out, p.substring(from, end).strip(), "第" + para + "段", null);
                    from = end;
                }
            }
        }
        return out;
    }

    /** 证据按行切（定位「第 P 页 第 N 行」），短材料另加整份一段。 */
    public static List<Segment> evidenceSegments(String text) {
        List<Segment> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        Set<String> fileEvents = eventsOf(text);
        String page = null;
        int line = 0;
        for (String l : text.split("\n", -1)) {
            Matcher pm = PAGE_MARK.matcher(l.strip());
            if (pm.matches()) {
                page = pm.group(1);
                line = 0;
                continue;
            }
            line++;
            if (l.isBlank()) continue;
            String loc = (page == null ? "" : "第" + page + "页 ") + "第" + line + "行";
            addSegment(out, l.strip(), loc, fileEvents);
        }
        String whole = text.strip();
        if (whole.length() <= WHOLE_FILE_MAX_CHARS && out.size() > 1) addSegment(out, whole, "全文", fileEvents);
        return out;
    }

    /** fallbackEvents：段内没有事件词时借用整份材料的（流水表头的「交易」二字只出现一次）。 */
    private static void addSegment(List<Segment> out, String text, String locator, Set<String> fallbackEvents) {
        if (text.isEmpty()) return;
        List<Fact> facts = extract(text);
        if (facts.isEmpty()) return;
        Set<String> events = eventsOf(text);
        if (events.isEmpty() && fallbackEvents != null) events = fallbackEvents;
        out.add(new Segment(text, locator, facts, events));
    }

    // ==================== 比对 ====================

    /** 锚点里金额的下限：几块几毛的数字在流水里遍地都是，不能拿来认定是同一笔。 */
    private static final BigDecimal ANCHOR_AMOUNT_FLOOR = new BigDecimal("100");
    private static final int QUOTE_MAX = 160;

    public static List<Conflict> compare(List<Segment> document, List<Source> evidence) {
        List<Fact> allDocFacts = new ArrayList<>();
        for (Segment s : document) allDocFacts.addAll(s.facts());

        List<Conflict> out = new ArrayList<>();
        for (Segment d : document) {
            for (Fact f : d.facts()) {
                Set<String> clauseEvents = eventsOf(clauseOf(d.text(), f));
                Set<String> factEvents = clauseEvents.isEmpty() ? d.events() : clauseEvents;
                if (factEvents.isEmpty()) continue;
                boolean corroborated = false;
                List<Candidate> candidates = new ArrayList<>();
                for (Source src : evidence) {
                    for (Segment e : src.segments()) {
                        List<String> anchors = anchors(d, e, f);
                        if (anchors.isEmpty() || !intersects(factEvents, e.events())) continue;
                        if (e.facts().stream().anyMatch(x -> same(f, x))) {
                            corroborated = true;
                            break;
                        }
                        List<Fact> docLeft = d.facts().stream()
                                .filter(x -> x.kind() == f.kind())
                                .filter(x -> intersects(eventsFor(d, x), e.events()))
                                .filter(x -> e.facts().stream().noneMatch(y -> same(x, y)))
                                .toList();
                        List<Fact> evLeft = e.facts().stream()
                                .filter(y -> y.kind() == f.kind())
                                .filter(y -> allDocFacts.stream().noneMatch(x -> same(x, y)))
                                .toList();
                        if (docLeft.size() != 1 || docLeft.get(0) != f || evLeft.size() != 1) continue;
                        Fact ev = evLeft.get(0);
                        Candidate c = new Candidate(src, e, ev, anchors);
                        int at = -1;
                        for (int i = 0; i < candidates.size(); i++) if (same(candidates.get(i).fact, ev)) at = i;
                        if (at < 0) candidates.add(c);
                        else candidates.set(at, candidates.get(at).better(c));
                    }
                    if (corroborated) break;
                }
                if (corroborated || candidates.size() != 1) continue;
                Candidate c = candidates.get(0);
                out.add(new Conflict(f.kind(), f.raw(), quote(d.text(), f), d.locator(),
                        c.fact.raw(), quote(c.segment.text(), c.fact), c.source.fileId(), c.source.name(),
                        c.segment.locator(), c.anchors, suggest(f, c.fact)));
            }
        }
        return out;
    }

    private record Candidate(Source source, Segment segment, Fact fact, List<String> anchors) {
        /** 锚点多的优先；一样多时取短段（单行比「全文」定位得准）。 */
        Candidate better(Candidate o) {
            if (o.anchors.size() != anchors.size()) return o.anchors.size() > anchors.size() ? o : this;
            return o.segment.text().length() < segment.text().length() ? o : this;
        }
    }

    private static Set<String> eventsFor(Segment d, Fact f) {
        Set<String> clause = eventsOf(clauseOf(d.text(), f));
        return clause.isEmpty() ? d.events() : clause;
    }

    /** 要素所在的分句（逗号之间）：「3月1日签订合同，3月5日转账」里两个日期各属一类事。 */
    private static String clauseOf(String text, Fact f) {
        int from = f.start(), to = f.end();
        while (from > 0 && "，,：:".indexOf(text.charAt(from - 1)) < 0) from--;
        while (to < text.length() && "，,".indexOf(text.charAt(to)) < 0) to++;
        return text.substring(from, to);
    }

    /** 两段之间逐值相等、可当锚点的要素（排除正在比的这一个）。 */
    private static List<String> anchors(Segment d, Segment e, Fact subject) {
        List<String> out = new ArrayList<>();
        for (Fact x : d.facts()) {
            if (x == subject || x.kind() == subject.kind() || !anchorable(x)) continue;
            for (Fact y : e.facts()) {
                if (same(x, y)) {
                    if (!out.contains(x.raw())) out.add(x.raw());
                    break;
                }
            }
        }
        return out;
    }

    private static boolean anchorable(Fact f) {
        if (f.kind() == Kind.AMOUNT) return new BigDecimal(f.value()).compareTo(ANCHOR_AMOUNT_FLOOR) >= 0;
        return true;
    }

    static boolean same(Fact a, Fact b) {
        if (a.kind() != b.kind()) return false;
        return switch (a.kind()) {
            case DATE -> sameDate(a.value(), b.value());
            case AMOUNT -> new BigDecimal(a.value()).compareTo(new BigDecimal(b.value())) == 0;
            case PARTY -> sameParty(a.value(), b.value());
            default -> a.value().equals(b.value());
        };
    }

    /** 缺年份的一侧只比月日：「3月5日」与「2026-03-05」相同，与「2026-03-15」不同。 */
    private static boolean sameDate(String a, String b) {
        if (!a.substring(5).equals(b.substring(5))) return false;
        return a.startsWith("----") || b.startsWith("----") || a.substring(0, 4).equals(b.substring(0, 4));
    }

    private static boolean sameParty(String a, String b) {
        String x = EvidenceChecks.compact(a), y = EvidenceChecks.compact(b);
        if (x.equals(y)) return true;
        String sx = EvidenceChecks.stripOrgSuffix(x), sy = EvidenceChecks.stripOrgSuffix(y);
        if (sx.length() >= 2 && sx.equals(sy)) return true;
        return x.length() >= 4 && y.length() >= 4 && (x.contains(y) || y.contains(x));
    }

    private static boolean intersects(Set<String> a, Set<String> b) {
        for (String s : a) if (b.contains(s)) return true;
        return false;
    }

    /** 原文逐字片段：整句够短就给整句，否则以要素为中心截一段（仍是逐字子串）。 */
    static String quote(String text, Fact f) {
        if (text.length() <= QUOTE_MAX) return text;
        int half = (QUOTE_MAX - (f.end() - f.start())) / 2;
        int from = Math.max(0, f.start() - Math.max(0, half));
        int to = Math.min(text.length(), from + QUOTE_MAX);
        from = Math.max(0, Math.min(from, to - QUOTE_MAX));
        return text.substring(from, to);
    }

    // ==================== 建议改法 ====================

    /** 按文书原来的写法换成证据里的值；换不了（大写金额、中文数字日期）返回 null，交给律师自己写。 */
    static String suggest(Fact doc, Fact ev) {
        return switch (doc.kind()) {
            case DATE -> suggestDate(doc, ev);
            case AMOUNT -> suggestAmount(doc, ev);
            case ACCOUNT -> ev.value();
            case USCC, PARTY -> ev.raw();
        };
    }

    private static String suggestDate(Fact doc, Fact ev) {
        String raw = doc.raw();
        if (!raw.matches(".*\\d.*") || raw.matches(".*[〇零一二三四五六七八九十].*")) return null;
        String[] v = ev.value().split("-", -1);
        String evYear = v[0], month = String.valueOf(Integer.parseInt(v[1])), day = String.valueOf(Integer.parseInt(v[2]));
        String docYear = doc.value().substring(0, 4);
        String year = "----".equals(evYear) ? docYear : evYear;
        Matcher sep = DATE_SEP.matcher(raw);
        if (sep.matches()) {
            if ("----".equals(year)) return null;
            boolean padded = sep.group(3).length() == 2 || sep.group(4).length() == 2;
            String s = sep.group(2);
            return year + s + (padded ? v[1] : month) + s + (padded ? v[2] : day);
        }
        if (DATE_COMPACT.matcher(raw).matches()) {
            return "----".equals(year) ? null : year + v[1] + v[2];
        }
        String suffix = raw.endsWith("号") ? "号" : "日";
        if (raw.contains("年")) {
            return "----".equals(year) ? null : year + "年" + month + "月" + day + suffix;
        }
        return month + "月" + day + suffix;
    }

    private static final Pattern ARABIC_NUMBER = Pattern.compile("\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?");

    private static String suggestAmount(Fact doc, Fact ev) {
        String raw = doc.raw();
        Matcher n = ARABIC_NUMBER.matcher(raw);
        if (!n.find()) return null;
        String number = n.group();
        BigDecimal scale = raw.contains("万") ? BigDecimal.valueOf(10_000)
                : raw.contains("亿") ? BigDecimal.valueOf(100_000_000) : BigDecimal.ONE;
        BigDecimal target = new BigDecimal(ev.value()).divide(scale, 8, RoundingMode.HALF_UP).stripTrailingZeros();
        int decimals = number.contains(".") ? number.length() - number.indexOf('.') - 1 : 0;
        if (target.scale() > decimals) {
            if (scale.equals(BigDecimal.ONE) && target.scale() <= 2) decimals = target.scale();
            else return null;
        }
        target = target.setScale(decimals, RoundingMode.UNNECESSARY);
        String formatted;
        if (number.contains(",")) {
            java.text.DecimalFormat df = new java.text.DecimalFormat(decimals == 0 ? "#,##0" : "#,##0." + "0".repeat(decimals));
            formatted = df.format(target);
        } else {
            formatted = target.toPlainString();
        }
        return raw.substring(0, n.start()) + formatted + raw.substring(n.end());
    }

    /** 冲突类别的稳定名（给模型看的 JSON 用）。 */
    public static String kindName(Kind k) {
        return k.name().toLowerCase(java.util.Locale.ROOT);
    }
}
