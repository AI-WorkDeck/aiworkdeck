// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 结果里的违约金 / 利息 / 滞纳金金额（dev-board#2810），纯函数：找出来（{@link #find}）、与材料里的数比（{@link #known}）、
 * 点出来（{@link #named}）。只认与这几个词在同一分句或同一表格行 / 列里、写着币种的金额；欠款、总价、已付、基数、比率、天数、期数都不算。
 * 认不准的一律不说。正则没有无界的空隙；一次最多看 {@link #MAX_TEXT} 字。
 */
public final class LateChargeAmounts {
    private LateChargeAmounts() {}

    /** ulp：字面最后一位的大小（概数按末尾的零放宽）；written：原文里的写法（不含「约」）。 */
    public record Amount(BigDecimal value, BigDecimal ulp, String written) {}

    static final int MAX_TEXT = 200_000;
    private static final int MAX_NUMBERS = 300_000;

    private static final String NUM = "(?:\\d{1,3}(?:,\\d{3})++|\\d++)(?:\\.\\d++)?";
    private static final String UNIT = "百万|百萬|千万|千萬|[十拾]万|万|萬|亿|億|千|仟|百|佰|(?i:billion|million|thousand|hundred|bn|mn|mm|[km])(?![A-Za-z])";
    /** 「3万5千」「1亿2000万」「2万零500」「3万5」。 */
    private static final String MIXED = NUM + "(?:\\s?(?:" + UNIT + ")零?" + NUM + "){0,3}(?:\\s?(?:" + UNIT + "))?";
    /** 「22 650」「22.650,00」：空格或点分的千分位，整个数一起认。 */
    private static final String SPACED = "\\d{1,3}(?:[ \\u00A0\\u2009\\u202F]\\d{3})++(?!\\d)(?:\\.\\d++|,\\d{1,2}(?!\\d))?|\\d{1,3}(?:\\.\\d{3})++,\\d{1,2}(?!\\d)";
    /** 「贰万贰仟陆佰伍拾」「三万五千」；「数百万」「3万五千」不在内。 */
    private static final String HAN_AMOUNT = "(?<![\\d零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟数几幾上第.])[一二两三四五六七八九十壹贰叁肆伍陆柒捌玖拾][零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟]{1,24}";
    /** 「3.5e+4」「1.2×10^4」：整个数一起认；后面还跟着数字或单位的不认（由 {@link #partOfANumber} 拦下，一截也不点）。 */
    private static final String POW = NUM + "(?:[eE][+-]?\\d{1,2}|\\s?[×xX*]\\s?10\\s?\\^\\s?[+-]?\\d{1,2})(?!\\d|[.,]\\d|\\s?(?:" + UNIT + "))";
    /** 「4角5分」「肆角伍分」「零5分」；「三角债」「一分不少」不是。 */
    private static final Pattern JIAO = Pattern.compile("(?:([\\d零〇一二两三四五六七八九壹贰叁肆伍陆柒捌玖])\\s?角(?!债)(?:零?([\\d一二三四五六七八九壹贰叁肆伍陆柒捌玖])\\s?分)?|([\\d一二三四五六七八九壹贰叁肆伍陆柒捌玖])\\s?分(?=整|\\s|\\p{P}|[|和及与或]|\\z))");
    private static final String CHARGE_WORDS = "(?:[违違][约約]金|[滞滯][纳納]金|利息|[罚罰]息)(?:[损損]失)?"
            + "|(?i:\\b(?:late (?:charge|fee|payment (?:charge|fee))s?|penalt(?:y|ies)|(?:liquidated|delay) damages|(?<!equity |ownership )interest(?! in\\b))\\b)";
    private static final Pattern CHARGE = Pattern.compile(CHARGE_WORDS);
    /** 后面的钱是别的钱；说的是计算口径（「按欠付金额的万分之五」）时不算。 */
    private static final String OTHER = "(?:[欠剩]|未付|未还|租金|[货貨]款|本金|[价價]款|工程款|[进進]度款|借款|[贷貸]款|保[证證]金|押金|定金|[损損]失|[赔賠][偿償]|[费費]|[税稅]|工[资資]"
            + "|余[额額款]|[余餘]额|尾款|[总總][价價额額款]|[标標]的|已[付还還支]|基[数數]|[扣减減])"
            + "|(?i:\\b(?:rent|principal|arrears|unpaid|outstanding|deposit|price|fees?|costs?|damages|loss(?:es)?|balance|remaining|paid|owes|contract sum)\\b)";
    private static final String OTHER_MONEY = "(?:" + OTHER + ")(?![^，,。；;\\n]{0,8}(?:[万萬千百]分之|\\d%|每日|按日|逐日))";
    private static final String CODE = "(?i:RMB|CNY|USD|HKD|SGD|EUR|GBP)";
    private static final String CURRENCY = CODE + "\\b(?!\\s?\\d)|[人][民][币幣]|[美港欧歐日英][元圆圓镑鎊]|美金|港[币幣]|新加坡元|[元圆圓块塊]|(?i:yuan|(?:US |Singapore |Hong Kong )?dollars?|euros?|pounds?)\\b";
    private static final String MONTH = "\\b(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]{0,6}\\.?";
    /** 「Interest on the unpaid rent: 」「Late fees for overdue rent are 」：on 后面的是计算对象，这一项说的仍是利息。 */
    private static final String CHARGED_ON = "(?i: (?:on|for|against) [a-z' -]{1,40}(?=\\s?[:：(]|, (?!which)| (?:is|are|was|were|totals?|amounts?|comes?)\\b))?";
    private static final Pattern TOKEN = Pattern.compile("(?<charge>(?:" + CHARGE_WORDS + ")" + CHARGED_ON + ")|(?<other>" + OTHER_MONEY + ")"
            + "|(?<stop>[。；;\\n]|(?<!\\b(?i:i\\.e|e\\.g|approx|est|no|sec|art|cl|inc|ltd|co))\\.(?=\\s))"
            + "|(?<comma>，|(?<!" + MONTH + "\\s?\\d{1,2}(?:st|nd|rd|th)?),(?!\\d)|,(?!\\d|\\s?(?:19|20)\\d\\d\\b))|(?<sum>[暂暫累合共总總][计計]|截至|至今|目前|[现現][时時]|即|折合)"
            + "|(?<open>[（(])|(?<close>[）)])|(?<times>×|(?<=[\\d%％天日元)）]\\s?)[xX*](?=\\s?[\\d.(（]))|(?<equals>[=＝≈])"
            + "|(?<about>大?[约約近逾]\\s?|超[过過]\\s?|(?i:\\b(?:about|around|roughly|approximately|approx\\.?|nearly|over|some) ))?"
            + "(?:(?<cur>人民[币幣]\\s?|(?<![A-Za-z])" + CODE + "\\s?|(?:(?<![A-Za-z])(?:US|HK|S|A|C))?\\$\\s?|[¥￥€£]\\s?)|(?<![\\d.,A-Za-z]))"
            + "(?:(?<pow>" + POW + ")|(?<odd>" + SPACED + ")|(?<num>" + MIXED + ")|(?<han>" + HAN_AMOUNT + ")(?=[余多]?\\s?(?:" + CURRENCY + "|整)))(?<more>[余多])?(?<yuan>\\s?(?:" + CURRENCY + ")(?:\\s?零?" + JIAO.pattern() + ")?)?(?<nearly>左右|上下)?");
    /** 过了逗号之后，金额前面只有这些字：说的还是前面那笔（「利息：按年利率 5% 计算 100 天，为 X 元」）。 */
    private static final String LEAD_ZH = "(?:[\\s*：:]|本次|最[终終后後]|[经經]|[据據依按由](?:此|[约約]|合同)|[约約]|故|[则則]|因此|每[日天]|[计計测測核]算(?:[后後出]|所得)?(?:的)?(?:金[额額]|[数數][额額])?|[结結]果|得出?|[共合总總暂暫][计計]?|[应應](?=[为為])|[为為是即]|等[于於]|折合)++";
    private static final String LEAD_EN = "(?i)[\\s*]*(?:(?:and|so|then|thus|therefore|which|that|it|now|currently) )*(?:is|was|are|were|equals?|totals?|totall?ing|amount(?:s|ed|ing)? to|comes? to|came to|works? out (?:to|at)|stands? at"
            + "|i\\.e\\.,?|for a total of|equal to|equivalent to|giving|yielding|resulting in|(?:the )?(?:result|calculation)(?: is| comes to| gives))(?: (?:a total of|currently|now|therefore))?[\\s*]*";
    private static final Pattern LEAD = Pattern.compile(LEAD_ZH + "|" + LEAD_EN);
    private static final Pattern RESULT = Pattern.compile("[计計测測核]算|[结結]果|(?i:result|works? out)");
    /** 一串里的下一笔：金额前面只有月份、期次（「3月8,000元，4月22,650元」）。 */
    private static final Pattern LABEL = Pattern.compile("(?:[\\s*：:为為、]|以?及|和|第?\\s?[\\d一二三四五六七八九十][\\d一二三四五六七八九十至到~–—-]{0,8}\\s?(?:年度?|月份?|期|季度|[个個]月|[笔筆]))*+(?i:(?:and )?(?:for )?(?:" + MONTH + "(?: (?:19|20)\\d\\d)?|Q[1-4])?[\\s:]*)");
    private static final Pattern LIST_END = Pattern.compile("[\\s*]*(?:[，,、。；;)）]|\\.(?:\\s|\\z)|[和及]|(?:and|accrued|are|were|respectively)\\b|\\z)");
    private static final Pattern NO_LABEL = Pattern.compile("(?i)[\\s*、和及以]*(?:and )?");
    /** 「accrues on the unpaid balance」：是计算对象；「, which is $X」说的是它，「, totals $X」说的是利息。 */
    private static final Pattern ON_OBJECT = Pattern.compile("(?i)\\bon (?:(?:the|any|all|unpaid|outstanding|overdue|remaining) )*\\z"), WHICH = Pattern.compile("(?i)\\b(?:which|that|it)\\b");
    /** 紧跟在金额后面的是别的钱：「30,000元租金」「$90,000 in unpaid rent」。 */
    private static final Pattern THEN_OTHER = Pattern.compile("\\s?(?:的|(?i:(?:in|of|as) (?:the )?))?(?:" + OTHER + ")");
    /** 金额前面紧挨着这些：是计算的基数。 */
    private static final Pattern BASE_BEFORE = Pattern.compile("(?:[以按从從就每×]|(?<=[\\d%％天日])\\s?[xX*]|(?i:\\bon|\\bagainst|\\bfrom))\\s?\\z");
    /** 金额后面紧跟这些：是基数、是没付的钱、或只是一个比率。 */
    private static final Pattern BASE_AFTER = Pattern.compile("\\s?(?:[×xX]|\\*(?!\\*)|[为為]?(?:[计計]算)?(?:基[数數]|本金)|起算|[计計]算?[，,]|未|[没沒]|的?\\s?(?:[万萬千百]分之|\\d+(?:\\.\\d+)?\\s?[%％])"
            + "|(?i:(?:is|are|was|were|remains?) (?:still |not )?(?:owed|due|unpaid|outstanding|paid|remaining)|(?:remains?|unpaid|outstanding)\\b))");
    private static final Pattern THEN_CHARGE = Pattern.compile("\\s?(?:的|(?i:in|of|as) (?:accrued |default )?)?(?:逾期|每日)?(?:" + CHARGE_WORDS + ")");
    /** 「每万元每日 5 元」「每 100 元每天 0.05 元」：是比率。 */
    private static final Pattern PER_UNIT = Pattern.compile("每\\s?(?:\\d{1,6}|[百千万萬]){1,2}\\s?元");
    private static final Pattern CELL = Pattern.compile("[\\s*]*(?:[约約]\\s?)?(?:\\d{1,3}(?:,\\d{3})++|\\d{3,12})(?:\\.\\d{1,2})?[\\s*]*|[\\s*]*\\d{1,8}(?:\\.\\d{1,6})?[\\s*]*");
    private static final Pattern NOT_MONEY_HEAD = Pattern.compile("起算|[天倍期次笔筆][数數]|日期|期[间間限]|率|比例|[标標][准準]|[条條]款|依[据據]|[约約]定|序[号號]|(?i:%|\\b(?:days?|date|rate|clause|period|percent)\\b)");
    private static final Pattern MONEY_HEAD = Pattern.compile("金[额額]|(?i:\\bamount\\b)");
    private static final Pattern OTHER_HEAD = Pattern.compile(OTHER);
    private static final Pattern HEAD_UNIT = Pattern.compile("([百千]?[万萬]|[亿億千])\\s?(?:[元圆圓]|[美港欧歐][元圆圓]|[)）])");

    /** 正文里的违约金、利息金额，不管对错、不管出处。 */
    public static List<Amount> find(String text) {
        return find(text, false);
    }

    /** about：这段字说的就是违约金（修订建议的新文字可能只剩一个数，「违约金」三个字在被改的原文里）。 */
    private static List<Amount> find(String text, boolean about) {
        List<Amount> out = new ArrayList<>();
        if (text == null || text.length() > MAX_TEXT) return out;
        String[] head = null;
        for (String line : text.split("\n", -1)) {
            if (line.strip().startsWith("|")) {
                String[] cells = line.split("\\|", -1);
                boolean first = head == null;
                if (first) head = cells;
                // 这一行说的是违约金：有一格短短地写着它（「| 5月 | 违约金 | 4,000 |」）
                boolean row = !first && java.util.Arrays.stream(cells).anyMatch(c -> c.strip().length() <= 24 && CHARGE.matcher(c).find() && !c.contains("元"));
                for (int i = 0; i < cells.length; i++) {
                    String title = i < head.length ? head[i] : "";
                    boolean money = !first && !NOT_MONEY_HEAD.matcher(title.replaceAll("[（(][^）)]{0,20}[）)]", "")).find();
                    boolean column = money && CHARGE.matcher(title).find();
                    Matcher unit = HEAD_UNIT.matcher(title);
                    BigDecimal scale = unit.find() ? scale(unit.group(1)) : BigDecimal.ONE;
                    // 没写币种的格子：像金额（带千分位或三位以上），或表头写着「万元」，才算
                    boolean bare = (column || row && money && MONEY_HEAD.matcher(title).find()) && CELL.matcher(cells[i]).matches() && (scale.compareTo(BigDecimal.ONE) > 0 || cells[i].replaceAll("\\..*|[^\\d]", "").length() >= 3);
                    scan(cells[i], column || row && money && !OTHER_HEAD.matcher(title).find(), bare ? scale : null, out);
                }
            } else {
                head = null;
                scan(line, about, null, out);
            }
        }
        return out;
    }

    private static final Pattern LONE = Pattern.compile("\\s*(?:\\d{1,3}(?:,\\d{3})++|\\d{4,12})(?:\\.\\d{1,2})?\\s*");

    /** 一处修订建议里的金额：新文字与理由。被改的原文与理由也用来看说的是不是违约金；新文字可以只有一个数，「元」留在原文里。 */
    public static List<Amount> inEdit(String find, String replace, String reason) {
        boolean about = java.util.stream.Stream.of(find, reason).anyMatch(s -> s != null && s.length() <= MAX_TEXT && CHARGE.matcher(s).find());
        List<Amount> out = new ArrayList<>();
        if (about && replace != null && LONE.matcher(replace).matches()) scan(replace, true, BigDecimal.ONE, out);
        else out.addAll(find(replace, about));
        out.addAll(find(reason));
        return out;
    }

    /** 括号外面的状态，括号关上时恢复。 */
    private record Outside(boolean on, boolean carry, boolean other, boolean owed, boolean listed, int at) {}

    private static final Pattern LEFT_OUT = Pattern.compile("[含另除加]|包括|(?i:\\b(?:ex|in)clu|\\bplus\\b|\\bwith)");

    /** hot：这一段说的就是违约金（表格里那一行或那一列）；cellUnit：整格就是一个数（不要求写着「元」）时，表头写的单位；别的情形为 null。 */
    private static void scan(String original, boolean hot, BigDecimal cellUnit, List<Amount> out) {
        String s = answer(original);
        // carry：这句前面的分句说过违约金；owed：之后又说起了别的钱（object：只是作为计算对象说起）；listed：刚点过一笔，后面可能是一串；after：上一句说的是违约金
        boolean on = hot, carry = false, other = false, owed = false, listed = false, after = false, times = false, object = false, cell = cellUnit != null;
        int from = 0, equals = -1, charge = -1;   // from：这个分句从哪里开始；equals：算式的等号；charge：最近一个「违约金」到哪里
        ArrayDeque<Outside> outside = new ArrayDeque<>();
        if (PER_UNIT.matcher(s).find()) return;
        Matcher m = TOKEN.matcher(s);
        while (m.find()) {
            if (m.group("charge") != null) {
                on = true;
                other = owed = false;
                charge = m.end();
            } else if (m.group("stop") != null) {
                boolean semicolon = "；;".contains(m.group());
                after = !semicolon && !m.group().equals("\n") && (on || carry) && !owed;
                on = hot;
                carry = other = owed = times = false;
                listed &= semicolon;
                if (!semicolon) outside.clear();
                from = m.end();
            } else if (m.group("comma") != null) {   // 过了逗号就不算同一分句，只有「……违约金，暂计 X 元」「……，为 X 元」这种还算
                carry |= on;
                on = hot;
                other = times = false;
                after &= m.start() - from <= 40 && LEAD.matcher(s.substring(from, m.start())).matches();   // 「……计算。经测算，结果为 X 元」
                from = m.end();
            } else if (m.group("sum") != null) {
                on |= carry;
            } else if (m.group("other") != null) {
                other = true;
                object = (!owed || object) && ON_OBJECT.matcher(s.substring(Math.max(from, m.start() - 40), m.start())).find();
                owed = !m.group().matches("基[数數]");   // 「以欠付租金为基数」说的是怎么算
            } else if (m.group("open") != null) {
                outside.push(new Outside(on, carry, other, owed, listed, m.end()));
            } else if (m.group("close") != null) {
                if (outside.isEmpty()) continue;
                Outside o = outside.pop();
                boolean label = charge == m.start() && !LEFT_OUT.matcher(s.substring(o.at(), m.start())).find();   // 「每日应付（违约金）5,580元」
                on = o.on() || label && !o.other();
                carry = o.carry();
                other = o.other();
                owed = o.owed();
                listed = o.listed();
            } else if (m.group("times") != null) {
                times = true;
            } else if (m.group("equals") != null) {
                if (times) {   // 等号后面是算出来的，不再是前面的基数
                    other = owed = false;
                    equals = m.end();
                }
            } else {
                String pow = m.group("pow"), odd = m.group("odd"), han = m.group("han"), num = m.group("num");
                int end = m.end(pow != null ? "pow" : odd != null ? "odd" : han != null ? "han" : "num");
                if (end - m.start() > 60) continue;
                boolean base = !cell && (BASE_AFTER.matcher(s).region(m.end(), s.length()).lookingAt()
                        || BASE_BEFORE.matcher(s.substring(Math.max(0, m.start() - 8), m.start())).find());
                if (!cell && m.group("cur") == null && m.group("yuan") == null) {   // 没写币种的不说：可能是比率、天数、期数；算式的结果除外
                    boolean result = equals >= 0 && s.substring(equals, m.start()).isBlank() && num != null && num.matches("\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d{4,12}(?:\\.\\d+)?");
                    if (!result || !LIST_END.matcher(s).region(m.end(), s.length()).lookingAt()) {
                        times |= pow != null && pow.contains("^");   // 「90,000 × 10^-2 = 900」：乘号在这个数里面
                        if (OPERAND.matcher(s).region(m.end(), s.length()).lookingAt()) other = owed = false;
                        continue;
                    }
                }
                String lead = m.start() - from > 40 ? "?" : s.substring(from, m.start());
                boolean ends = !cell && THEN_OTHER.matcher(s).region(m.end(), s.length()).lookingAt();
                boolean still = !ends && !other && (!owed || object && !WHICH.matcher(lead).find()) && (carry ? LEAD.matcher(lead).matches() || lead.isBlank() && m.group("about") != null
                        : after && LEAD.matcher(lead).matches() && RESULT.matcher(lead).find());
                boolean next = !ends && listed && !other && LABEL.matcher(lead).matches() && (!NO_LABEL.matcher(lead).matches() || LIST_END.matcher(s).region(m.end(), s.length()).lookingAt());
                boolean named = THEN_CHARGE.matcher(s).region(m.end(), s.length()).lookingAt();
                listed = false;
                if ((on && !other || still || next || named) && !base && !partOfANumber(s, m, end)) {
                    BigDecimal value = pow != null ? pow(pow) : odd != null ? odd(odd) : han != null ? han(han) : mixed(num);
                    BigDecimal ulp = pow != null ? BigDecimal.ONE.scaleByPowerOfTen(-value.scale()) : odd != null ? BigDecimal.ONE.movePointLeft(Math.max(0, value.scale())) : han != null ? BigDecimal.ONE : ulp(num);
                    if (cell) {
                        value = value.multiply(cellUnit);
                        ulp = ulp.multiply(cellUnit);
                    }
                    String tail = m.group("yuan");
                    if (tail != null && (tail.contains("角") || tail.contains("分"))) {
                        value = value.add(jiao(tail));
                        ulp = new BigDecimal("0.01");
                    }
                    if (m.group("about") != null || m.group("more") != null || m.group("nearly") != null)
                        ulp = ulp.max(BigDecimal.ONE.scaleByPowerOfTen(-value.stripTrailingZeros().scale()));
                    if (value.signum() > 0) out.add(new Amount(value, ulp, written(original, m)));
                    listed = true;
                    from = m.end();
                }
                other = owed = false;
            }
        }
    }

    private static final Pattern OPERAND = Pattern.compile("\\s?(?:×|[xX*](?=\\s?\\d))");
    private static final Pattern PART_BEFORE = Pattern.compile("(?:\\d[ \\u00A0\\u2009\\u202F]|(?:\\d[eE]|[\\^＾]\\s?)[+−-]|[\\^＾]\\s?|\\b10\\*\\*)\\z");
    private static final Pattern PART_AFTER = Pattern.compile("[,.']\\d|[eE][+−-]?\\d|[ \\u00A0\\u2009\\u202F]\\d{3}(?!\\d)");

    /** 认到的只是一个更长的数的一截（「1,00,000」「2026 650 元」「1.2×10^4万元」）：点出来就是错的数，不说。 */
    private static boolean partOfANumber(String s, Matcher m, int end) {
        return PART_BEFORE.matcher(s.substring(Math.max(0, m.start() - 5), m.start())).find() || m.group("yuan") == null && PART_AFTER.matcher(s).region(end, s.length()).lookingAt();
    }

    private static String written(String s, Matcher m) {
        int number = m.start(m.group("pow") != null ? "pow" : m.group("odd") != null ? "odd" : m.group("han") != null ? "han" : "num"), end = m.group("nearly") == null ? m.end() : m.start("nearly");
        String all = s.substring(m.group("cur") != null ? m.start("cur") : number, end).replaceAll("\\s+", " ").strip();
        return all.length() <= 20 ? all : s.substring(number, end).replaceAll("\\s+", " ").strip();   // 太长就只留数字与单位
    }

    private static BigDecimal pow(String n) {
        String[] p = n.replaceAll("[\\s,]", "").split("[eE]|[×xX*]10\\^");
        return new BigDecimal(p[0]).scaleByPowerOfTen(Integer.parseInt(p[1]));
    }

    private static BigDecimal odd(String n) {
        String d = n.replaceAll("[ \\u00A0\\u2009\\u202F]", "");
        return new BigDecimal(d.indexOf(',') >= 0 ? d.replace(".", "").replace(',', '.') : d);
    }

    /** 结果里的写法归一，长度不变；全角的「２２，６５０」连逗号一起换。 */
    private static String answer(String text) {
        StringBuilder b = new StringBuilder(plain(text));
        for (int i = 1; i + 3 < b.length(); i++)
            if (b.charAt(i) == '，' && text.substring(i - 1, i + 4).matches("[０-９]，[０-９]{3}")) b.setCharAt(i, ',');
        return b.toString();
    }

    /** 说到违约金、利息、滞纳金没有。 */
    static boolean mentions(String text) {
        return text != null && CHARGE.matcher(text).find();
    }

    /** 提醒里点出的金额：按先后，同一个数只列一次；最多四个，第四个只表示「还有」。 */
    public static List<String> named(java.util.stream.Stream<Amount> amounts) {
        Map<BigDecimal, String> out = new LinkedHashMap<>();
        amounts.forEach(a -> out.putIfAbsent(a.value().stripTrailingZeros(), a.written()));
        return out.values().stream().limit(4).toList();
    }

    /** 材料里有没有这个数。差不到字面最后一位的都算有（3,636.17 写成 3,636）：宁可少说。 */
    public static boolean known(Amount a, NavigableSet<BigDecimal> numbers) {
        return numbers != null && !numbers.subSet(a.value().subtract(a.ulp()), false, a.value().add(a.ulp()), false).isEmpty();
    }

    // ---------------------------------------------------------------- 写法归一

    private static BigDecimal scale(String unit) {
        return new BigDecimal(switch (unit.toLowerCase(Locale.ROOT)) {
            case "百", "佰", "hundred" -> "100";
            case "千", "仟", "thousand", "k" -> "1000";
            case "万", "萬" -> "10000";
            case "十万", "拾万" -> "100000";
            case "百万", "百萬", "million", "m", "mm", "mn" -> "1000000";
            case "千万", "千萬" -> "10000000";
            case "billion", "bn" -> "1000000000";
            default -> "100000000";
        });
    }

    private static final Pattern PART = Pattern.compile("(零)?(" + NUM + ")\\s?(" + UNIT + ")?");

    private static BigDecimal mixed(String text) {
        BigDecimal sum = BigDecimal.ZERO, last = null;
        Matcher m = PART.matcher(text);
        while (m.find()) {
            BigDecimal n = new BigDecimal(m.group(2).replace(",", ""));
            BigDecimal scale = m.group(3) != null ? scale(m.group(3))
                    : last != null && m.group(1) == null && m.group(2).length() == 1 ? last.movePointLeft(1) : BigDecimal.ONE;   // 「3万5」是三万五千
            sum = sum.add(n.multiply(scale));
            last = m.group(3) == null ? null : scale;
        }
        return sum;
    }

    private static BigDecimal ulp(String text) {
        BigDecimal ulp = BigDecimal.ONE;
        Matcher m = PART.matcher(text);
        while (m.find()) ulp = (m.group(3) == null ? BigDecimal.ONE : scale(m.group(3))).movePointLeft(new BigDecimal(m.group(2).replace(",", "")).scale());
        return ulp;
    }

    private static BigDecimal jiao(String tail) {
        Matcher m = JIAO.matcher(tail);
        if (!m.find()) return BigDecimal.ZERO;
        if (m.group(3) != null) return BigDecimal.valueOf(digit(m.group(3).charAt(0)), 2);
        return BigDecimal.valueOf(digit(m.group(1).charAt(0)) * 10L + (m.group(2) == null ? 0 : digit(m.group(2).charAt(0))), 2);
    }

    private static final Pattern FILE_NUM = Pattern.compile("(?<![\\d.,])" + MIXED);
    /** 「30 , 000」「30，000」「30 000」「30'000」「1,00,000」「30.000,00」。 */
    private static final Pattern SPLIT_NUM = Pattern.compile("\\d{1,3}(?:\\s{0,3}[,，']\\s{0,3}\\d{3})++(?:\\s?\\.\\s?\\d++)?|\\d{1,3}(?:[ \\u00A0\\u202F]\\d{3})++(?:\\.\\d{1,2})?|\\d{1,3}(?:\\.\\d{3})++(?:,\\d{1,2})?|\\d{1,2}(?:,\\d{2,3})++");
    /** 被折行或字距拆开的数：「30,0⏎00」「3 0 , 0 0 0」。 */
    private static final Pattern BROKEN_NUM = Pattern.compile("[\\d,]{1,12}\\n\\s{0,8}[\\d,]{1,12}(?:\\.\\d{1,2})?|\\d(?:\\s{1,2}[\\d,.]){3,20}");
    private static final Pattern SCIENTIFIC = Pattern.compile("\\d(?:\\.\\d{1,10})?[eE][+-]?\\d{1,2}(?!\\d)");
    private static final String HAN = "[零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟亿]";
    private static final Pattern HAN_NUM = Pattern.compile("(?<![\\d.])(" + HAN + "(?:\\s?" + HAN + "){0,30})(\\s?(?:" + CURRENCY + ")\\s?零?" + JIAO.pattern() + ")?");
    private static final String WORD = "(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen"
            + "|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred|thousand|million|billion)";
    private static final Pattern WORDS = Pattern.compile("(?i)\\b" + WORD + "(?:[\\s-]{1,3}(?:and\\s{1,3})?" + WORD + "){0,20}\\b");
    /** 表头或说明里的单位：「（万元）」「单位：万」「(RMB thousand)」「RMB'000」「in millions」。 */
    private static final Pattern STATED_UNIT = Pattern.compile("(?:[（(：:]|[（(：:]\\s?(?:人民币|美元|港币|港元|欧元))\\s?([百千]?万|[亿千])(?=[元美港欧圆)）\\s]|$)"
            + "|(?<![\\d零一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟]\\s?)([百千]?万|[亿千])(?:[元圆]|[美港欧]元)|('000)|\\b(?i:(thousand|million)s?)\\b");
    /** 「3×10^4」：照数值收下；认不出的跳过，不影响别的数（dev-board#2810 复核发现 8）。 */
    private static final Pattern POWER = Pattern.compile("(?<![\\d.,])(" + NUM + ")\\s?[*×xX]\\s?10\\s?\\^\\s?([+-]?\\d{1,2})(?!\\d)");

    /** 一段材料里写着的数全部收进 numbers，各种写法都换算成数值；多收无妨。返回 false：不同的数超过 {@link #MAX_NUMBERS} 个，认不全。 */
    public static boolean collect(String text, NavigableSet<BigDecimal> numbers) {
        if (text == null || text.isEmpty()) return true;
        String s = plain(text), accepted = com.checkba.service.DocxPendingRevisionText.stripMarkers(s);   // 修订标记夹在数字中间：「3⟦原:2⟧0,000」
        collectPlain(s, numbers);
        if (!accepted.equals(s)) collectPlain(accepted, numbers);
        return numbers.size() <= MAX_NUMBERS;
    }

    private static void collectPlain(String s, NavigableSet<BigDecimal> numbers) {
        List<BigDecimal> raw = new ArrayList<>();
        Matcher m = FILE_NUM.matcher(s);
        while (m.find()) {
            if (m.end() - m.start() > 60) continue;
            Matcher part = PART.matcher(m.group());
            while (part.find()) raw.add(new BigDecimal(part.group(2).replace(",", "")));
            BigDecimal value = mixed(m.group());
            numbers.add(value);
            Matcher jiao = Pattern.compile("\\s?[元圆]\\s?零?" + JIAO.pattern()).matcher(s).region(m.end(), s.length());
            if (jiao.lookingAt()) numbers.add(value.add(jiao(jiao.group())));
        }
        for (Pattern p : List.of(SPLIT_NUM, BROKEN_NUM)) {
            m = p.matcher(s);
            while (m.find()) {
                String n = m.group().replaceAll("[\\s\\u00A0\\u202F']", "");
                if (n.matches("\\d{1,3}(?:\\.\\d{3})+(?:,\\d{1,2})?")) n = n.replace(".", "").replace(',', '.');
                n = n.replaceAll("[,，]", "");
                if (n.matches("\\d{1,30}(?:\\.\\d{1,10})?")) raw.add(new BigDecimal(n));
            }
        }
        m = POWER.matcher(s);
        while (m.find()) if (m.end() - m.start() <= 60) numbers.add(new BigDecimal(m.group(1).replace(",", "")).scaleByPowerOfTen(Integer.parseInt(m.group(2))));
        m = SCIENTIFIC.matcher(s);
        while (m.find()) numbers.add(new BigDecimal(m.group()));
        m = HAN_NUM.matcher(s);
        while (m.find()) {
            String han = m.group(1).replaceAll("\\s", "");
            BigDecimal v = han(han);
            numbers.add(v);
            if (m.group(2) != null) numbers.add(v.add(jiao(m.group(2))));
            int unit = han.length() < 3 ? -1 : "十百千万亿".indexOf(han.charAt(han.length() - 2));   // 「一万五」是一万五千
            if (unit > 0 && digit(han.charAt(han.length() - 1)) > 0)
                numbers.add(han(han.substring(0, han.length() - 1)).add(scale(han.substring(han.length() - 2, han.length() - 1)).movePointLeft(1).multiply(BigDecimal.valueOf(digit(han.charAt(han.length() - 1))))));
        }
        m = WORDS.matcher(s);
        while (m.find()) numbers.add(words(m.group()));
        Set<BigDecimal> scales = new HashSet<>();
        m = STATED_UNIT.matcher(s);
        while (m.find()) scales.add(m.group(3) != null ? new BigDecimal("1000") : scale(m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(4)));
        numbers.addAll(raw);
        for (BigDecimal scale : scales) for (BigDecimal n : raw) numbers.add(n.multiply(scale));
    }

    /** 长度不变：全角数字与标点、各种撇号、大写与繁体数字换成一种写法。 */
    private static String plain(String text) {
        StringBuilder b = new StringBuilder(text);
        for (int i = 0; i < b.length(); i++) {
            char c = b.charAt(i);
            int at = "．＄’´`兩貳參叄陸億萬圓塊幣歐鎊".indexOf(c);
            if (at >= 0) b.setCharAt(i, ".$'''两贰叁叁陆亿万圆块币欧镑".charAt(at));
            else if (c >= '０' && c <= '９') b.setCharAt(i, (char) (c - '０' + '0'));
        }
        return b.toString();
    }

    private static int digit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        int i = "零一二三四五六七八九".indexOf(c);
        if (i < 0) i = "〇壹贰叁肆伍陆柒捌玖".indexOf(c);
        return i >= 0 ? i : c == '两' ? 2 : -1;
    }

    /** 中文数字，大小写、「零仟零佰」这种票据写法都认；没有单位的（二〇二六）逐位读。 */
    private static BigDecimal han(String s) {
        BigDecimal total = BigDecimal.ZERO, section = BigDecimal.ZERO;
        long digits = -1;
        for (char c : s.toCharArray()) {
            int d = digit(c);
            if (d >= 0) {
                digits = digits < 0 ? d : digits > 100_000_000L ? digits : digits * 10 + d;
                continue;
            }
            BigDecimal unit = c == '十' || c == '拾' ? BigDecimal.TEN : scale(String.valueOf(c));
            if (unit.compareTo(new BigDecimal("10000")) >= 0) {
                section = section.add(BigDecimal.valueOf(Math.max(digits, 0)));
                total = c == '亿' ? total.add(section).multiply(unit) : total.add(section.multiply(unit));
                section = BigDecimal.ZERO;
            } else {
                section = section.add(unit.multiply(BigDecimal.valueOf(digits < 0 ? 1 : digits)));
            }
            digits = -1;
        }
        return total.add(section).add(BigDecimal.valueOf(Math.max(digits, 0)));
    }

    private static final List<String> SMALL = List.of("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve", "thirteen",
            "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen");
    private static final List<String> TENS = List.of("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety");

    private static BigDecimal words(String text) {
        BigDecimal total = BigDecimal.ZERO, section = BigDecimal.ZERO;
        for (String w : text.toLowerCase(Locale.ROOT).split("[\\s-]+")) {
            if (SMALL.contains(w)) section = section.add(BigDecimal.valueOf(SMALL.indexOf(w)));
            else if (TENS.contains(w)) section = section.add(BigDecimal.valueOf(TENS.indexOf(w) * 10L));
            else if (w.equals("hundred")) section = section.max(BigDecimal.ONE).multiply(new BigDecimal("100"));
            else if (!w.equals("and")) {
                total = total.add(section.max(BigDecimal.ONE).multiply(scale(w)));
                section = BigDecimal.ZERO;
            }
        }
        return total.add(section);
    }
}
