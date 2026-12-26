// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NavigableSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 结果里的违约金 / 利息 / 滞纳金金额（dev-board#2810），纯函数：找出来（{@link #find}）、与材料里的数比（{@link #known}）、
 * 换掉（{@link #replace}）、看交办内容有没有要求算（{@link #asked}）。只认金额：比率、天数、条款号、日期、欠付本金都不动。
 * 正则没有无界的空隙；一次最多看 {@link #MAX_TEXT} 字。
 */
public final class LateChargeAmounts {
    private LateChargeAmounts() {}

    /** start / end：在原文里的位置（含「约」与币种）；ulp：字面最后一位的大小，四舍五入过的真实金额按它放宽。 */
    public record Amount(int start, int end, BigDecimal value, BigDecimal ulp) {}

    static final int MAX_TEXT = 200_000;
    private static final int MAX_NUMBERS = 300_000;

    private static final String NUM = "(?:\\d{1,3}(?:,\\d{3})++|\\d++)(?:\\.\\d++)?";
    private static final String UNIT = "百万|百萬|千万|千萬|万|萬|亿|億|千|(?i:million|thousand)";
    private static final String CHARGE_WORDS = "[违違][约約]金|[滞滯][纳納]金|利息|[罚罰]息"
            + "|(?i:\\b(?:late (?:charge|fee|payment (?:charge|fee))s?|penalt(?:y|ies)|liquidated damages|(?<!equity |ownership )interest(?! in\\b))\\b)";
    private static final Pattern CHARGE = Pattern.compile(CHARGE_WORDS);
    /** 后面的钱是别的钱；说的是计算口径（「按欠付金额的万分之五」）时不算。 */
    private static final String OTHER = "(?:欠付|未付|欠款|欠租|租金|[货貨]款|本金|[价價]款|工程款|借款|[贷貸]款|保[证證]金|押金|定金|[损損]失|[赔賠][偿償]|[费費]|[税稅]|工[资資]"
            + "|(?i:\\b(?:rent|principal|arrears|unpaid|outstanding|deposit|price|fees?|costs?|damages|loss(?:es)?)\\b))"
            + "(?![^，,。；;\\n]{0,8}(?:[万萬千百]分之|\\d%|每日|按日|逐日))";
    private static final Pattern TOKEN = Pattern.compile("(?<charge>" + CHARGE_WORDS + ")|(?<other>" + OTHER + ")"
            + "|(?<about>[约約]\\s?|(?i:\\babout |\\bapproximately ))?(?<cur>人民[币幣]\\s?|(?i:\\b(?:RMB|CNY|USD|HKD|US\\$)\\s?)|[¥￥$€£]\\s?)?"
            + "(?<![\\d.,A-Za-z])(?<num>" + NUM + ")(?:\\s?(?<unit>" + UNIT + "))?(?<yuan>\\s?(?:[元圆圓]|(?i:yuan|dollars)\\b))?");
    /** 金额后面紧跟这些：是算式里的基数。 */
    private static final Pattern BASE = Pattern.compile("\\s?(?:[×xX]|\\*(?!\\*)|[为為]?(?:基[数數]|本金)|[计計]算?[，,])");
    private static final Pattern THEN_CHARGE = Pattern.compile("\\s?(?:的|(?i:in|of|as) (?:accrued |default )?)?(?:逾期|每日)?(?:" + CHARGE_WORDS + ")");
    private static final Pattern NOT_AMOUNT = Pattern.compile("\\s?(?:[%％‰天日个個份条條年月]|(?i:days?|months?|years?)\\b)");
    private static final Pattern BARE = Pattern.compile("[\\s*]*(?:[约約]\\s?)?(?:[¥￥$€£]\\s?)?" + NUM + "(?:\\s?(?:" + UNIT + "))?\\s?[元圆圓]?[\\s*]*");
    private static final Pattern HEADING = Pattern.compile("\\s{0,3}(?:#{1,6}\\s.*|\\*\\*[^*]{1,60}\\*\\*\\s*|[一二三四五六七八九十]{1,3}、[^，。；]{1,40})");
    private static final Pattern LISTED = Pattern.compile("\\s*(?:[-*•·]|\\d{1,2}[.、)）]).*|\\s*\\|.*");
    private static final Pattern TOTAL = Pattern.compile("[\\s\\-*•·]*(?:[合共总總小][计計额額]|[暂暫][计計]|(?i:total|subtotal)).*");
    private static final Pattern MONEY_HEAD = Pattern.compile("金[额額]|[合小][计計]|(?i:amount|total)");
    private static final Pattern NOT_MONEY_HEAD = Pattern.compile("起算|天[数數]|日期|期限|利率|比例|[标標][准準]|[条條]款|(?i:days?|date|rate|clause)");
    private static final Pattern HEAD_UNIT = Pattern.compile("(" + UNIT + ")\\s?[元圆圓]");
    private static final Pattern OTHER_HEAD = Pattern.compile(OTHER);

    /** 正文里的违约金、利息金额，不管对错、不管出处。 */
    public static List<Amount> find(String text) {
        List<Amount> out = new ArrayList<>();
        if (text == null || text.length() > MAX_TEXT) return out;
        boolean section = false, list = false, before = false;   // 在违约金那一节 / 那个列表里；上一行有这类金额
        String[] head = null;
        BigDecimal stated = BigDecimal.ONE;   // 表上面写着的「单位：万元」
        int at = 0;
        for (String line : text.split("\n", -1)) {
            int had = out.size();
            boolean charge = CHARGE.matcher(line).find();
            if (line.strip().startsWith("|")) {
                String[] cells = line.split("\\|", -1);
                boolean first = head == null;
                if (first) head = cells;
                boolean row = cells.length > 1 && CHARGE.matcher(cells[1]).find();
                int cellAt = at;
                for (int i = 0; i < cells.length; i++) {
                    String title = i < head.length ? head[i] : "";
                    boolean other = OTHER_HEAD.matcher(title).find() || NOT_MONEY_HEAD.matcher(title).find();
                    boolean column = !first && (CHARGE.matcher(title).find() && !NOT_MONEY_HEAD.matcher(title).find()
                            || (section || list) && MONEY_HEAD.matcher(title).find() && !other);
                    Matcher unit = HEAD_UNIT.matcher(title);
                    scan(cells[i], cellAt, column || row && !other, !column || !BARE.matcher(cells[i]).matches() ? null
                            : unit.find() ? scale(unit.group(1)) : stated, out);
                    cellAt += cells[i].length() + 1;
                }
            } else {
                head = null;
                Matcher unit = HEAD_UNIT.matcher(line);
                if (!line.isBlank()) stated = (line.contains("单位") || line.contains("單位")) && unit.find() ? scale(unit.group(1)) : BigDecimal.ONE;
                if (HEADING.matcher(line).matches()) {
                    section = charge;
                    list = false;
                } else if (!line.isBlank() && !LISTED.matcher(line).matches()) {
                    list = false;
                }
                scan(line, at, section || list || before && TOTAL.matcher(line).matches(), null, out);
                String end = line.replace("*", "").stripTrailing();
                if (charge && (end.endsWith("：") || end.endsWith(":"))) list = true;
            }
            if (!line.isBlank()) before = out.size() > had;
            at += line.length() + 1;
        }
        return out;
    }

    /** hot：这一行说的就是违约金；cellUnit：整格就是一个数（不要求写着「元」）时，表头写的单位；别的情形为 null。 */
    private static void scan(String s, int offset, boolean hot, BigDecimal cellUnit, List<Amount> out) {
        boolean on = hot, other = false, cell = cellUnit != null;
        int from = 0;
        Matcher m = TOKEN.matcher(s);
        while (m.find()) {
            for (int i = from; i < m.start(); i++) {
                if ("。；;".indexOf(s.charAt(i)) >= 0) {
                    on = hot;
                    other = false;
                }
            }
            from = m.end();
            if (m.group("charge") != null) {
                on = true;
                other = false;
            } else if (m.group("other") != null) {
                other = true;
            } else {
                String before = s.substring(Math.max(0, m.start() - 2), m.start()).strip();
                boolean result = !before.isEmpty() && "=＝≈".indexOf(before.charAt(before.length() - 1)) >= 0;
                String unit = m.group("unit");
                boolean money = cell || m.group("cur") != null || m.group("yuan") != null
                        || (result || unit != null && !"千".equals(unit)) && !next(NOT_AMOUNT, s, m.end());   // 「3万份」「= 81 天」不是钱
                if (!money) continue;
                boolean base = !cell && next(BASE, s, m.end()), named = next(THEN_CHARGE, s, m.end());
                if ((on && !other || named) && !base) {
                    BigDecimal n = new BigDecimal(m.group("num").replace(",", "")), scale = cell && unit == null && m.group("yuan") == null ? cellUnit : scale(unit), value = n.multiply(scale);
                    BigDecimal ulp = scale.movePointLeft(n.scale());
                    if (m.group("about") != null && n.scale() == 0) ulp = scale.max(BigDecimal.ONE.scaleByPowerOfTen(-value.stripTrailingZeros().scale()));
                    if (value.signum() > 0) out.add(new Amount(offset + m.start(), offset + m.end(), value, ulp));
                }
                other = false;
            }
        }
    }

    private static boolean next(Pattern p, String s, int at) {
        return p.matcher(s).region(at, s.length()).lookingAt();
    }

    private static BigDecimal scale(String unit) {
        if (unit == null) return BigDecimal.ONE;
        return switch (unit.toLowerCase(java.util.Locale.ROOT)) {
            case "千", "thousand" -> new BigDecimal("1000");
            case "万", "萬" -> new BigDecimal("10000");
            case "百万", "百萬", "million" -> new BigDecimal("1000000");
            case "千万", "千萬" -> new BigDecimal("10000000");
            default -> new BigDecimal("100000000");
        };
    }

    /** 把这些金额换成 marker，其余一字不动。 */
    public static String replace(String text, List<Amount> amounts, String marker) {
        StringBuilder sb = new StringBuilder(text);
        for (int i = amounts.size() - 1; i >= 0; i--) sb.replace(amounts.get(i).start(), amounts.get(i).end(), marker);
        return sb.toString();
    }

    /** 材料里有没有这个数。差不到字面最后一位的都算有（3,636.17 写成 3,636）：宁可少换，不能把真实金额换掉。 */
    public static boolean known(Amount a, NavigableSet<BigDecimal> numbers) {
        return numbers != null && !numbers.subSet(a.value().subtract(a.ulp()), false, a.value().add(a.ulp()), false).isEmpty();
    }

    private static final Pattern FILE_NUM = Pattern.compile("(" + NUM + ")(?:\\s{0,3}(" + UNIT + "))?");
    /** 「30 , 000」「30，000」「30 000」「1,00,000」「30.000,00」。 */
    private static final Pattern SPLIT_NUM = Pattern.compile("\\d{1,3}(?:\\s{0,3}[,，]\\s{0,3}\\d{3})++(?:\\s?\\.\\s?\\d++)?|\\d{1,3}(?:[ \\u00A0\\u202F]\\d{3})++|\\d{1,3}(?:\\.\\d{3})++(?:,\\d{1,2})?|\\d{1,2}(?:,\\d{2,3})++");
    private static final Pattern HAN_NUM = Pattern.compile("(?<![\\d.])(?<![\\d.]\\s)([零〇一二两兩三四五六七八九十百千万萬壹贰貳叁參叄肆伍陆陸柒捌玖拾佰仟亿億]{1,24})\\s{0,3}[元圆圓]");
    /** 只用英文单词写的金额认不出数，按没读全算。 */
    private static final Pattern WORD_MONEY = Pattern.compile("(?i)\\b(?:hundred|thousand|million)\\s{1,3}(?:u\\.?s\\.? )?(?:dollars|yuan|renminbi|pounds|euros)\\b(?!\\s{0,3}[(（])");

    /** 一段材料里写着的数全部收进 numbers。返回 false：里面有认不出的数或乱码，不能说都收全了。 */
    public static boolean collect(String text, NavigableSet<BigDecimal> numbers) {
        if (text == null || text.isEmpty()) return true;
        StringBuilder plain = new StringBuilder(text);
        for (int i = 0; i < plain.length(); i++) {
            char c = plain.charAt(i);
            if (c >= '０' && c <= '９') plain.setCharAt(i, (char) (c - '０' + '0'));
            else if (c == '．') plain.setCharAt(i, '.');
        }
        String s = plain.toString();
        List<BigDecimal> raw = new ArrayList<>();
        Matcher m = FILE_NUM.matcher(s);
        while (m.find()) {
            if (m.end(1) - m.start(1) > 40) continue;
            BigDecimal n = new BigDecimal(m.group(1).replace(",", ""));
            raw.add(n);
            if (m.group(2) != null) numbers.add(n.multiply(scale(m.group(2))));
        }
        m = SPLIT_NUM.matcher(s);
        while (m.find()) {
            String n = m.group().replaceAll("[\\s\\u00A0\\u202F]", "");
            if (n.length() > 40) continue;
            if (n.matches("\\d{1,3}(?:\\.\\d{3})+(?:,\\d{1,2})?")) n = n.replace(".", "").replace(',', '.');
            raw.add(new BigDecimal(n.replaceAll("[,，]", "")));
        }
        boolean sure = s.indexOf('\uFFFD') < 0 && !WORD_MONEY.matcher(s).find();
        java.util.Set<BigDecimal> scales = new java.util.HashSet<>();
        m = HAN_NUM.matcher(s);
        while (m.find()) {
            String han = m.group(1);
            if (han.matches(UNIT)) {   // 「（万元）」「单位：千元」
                scales.add(scale(han));
                continue;
            }
            BigDecimal v = han(han);
            if (v == null) sure = false;
            else numbers.add(v);
        }
        String lower = s.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("in thousands") || s.contains("'000")) scales.add(new BigDecimal("1000"));
        if (lower.contains("in millions")) scales.add(new BigDecimal("1000000"));
        numbers.addAll(raw);
        for (BigDecimal scale : scales) for (BigDecimal n : raw) numbers.add(n.multiply(scale));   // 「单位：万元」的表
        return sure && numbers.size() <= MAX_NUMBERS;
    }

    private static BigDecimal han(String s) {
        String t = s.replace('兩', '两').replace('貳', '贰').replace('參', '叁').replace('叄', '叁').replace('陸', '陆').replace('億', '亿');
        int yi = t.indexOf('亿');
        Long high = yi < 0 ? Long.valueOf(0) : com.checkba.service.legal.cn.ChineseNumerals.parse(t.substring(0, yi));
        String rest = t.substring(yi + 1);
        Long low = rest.isEmpty() ? Long.valueOf(0) : com.checkba.service.legal.cn.ChineseNumerals.parse(rest);
        return high == null || low == null ? null : BigDecimal.valueOf(high * 100_000_000L + low);
    }

    private static final Pattern COMPUTE = Pattern.compile("(?<![起结結预預决決概])算|多少|(?i:\\b(?:calculat\\w{1,5}|comput\\w{1,4}|work out|how much)\\b)");
    /** 问的是条款怎么约定的，不是要一个数。 */
    private static final Pattern TERMS = Pattern.compile("(?:(?:" + CHARGE_WORDS + ")的?)?(?:[计計核]算)?(?:[条條]款|[约約]定|[标標][准準]|比例|利率|[规規]定|方式|方法|依[据據]|口[径徑]|[怎如][么麼何](?:[计計]?算|[约約]定))");
    private static final Pattern REFUSED = Pattern.compile("不用|不要|不必|不需|不算|[无無][需须須]|[别別](?=算|[计計]|管|[写寫])|(?i:\\b(?:without|don't|do not|no need)\\b)");

    /** 交办内容（只看律师的原句）有没有要求算违约金或利息。拿不准按没有。 */
    public static boolean asked(String instruction) {
        if (instruction == null) return false;
        String text = instruction.length() > 4_000 ? instruction.substring(0, 4_000) : instruction;
        return Arrays.stream(text.replace('’', '\'').split("[。；;！!？?\\n]")).anyMatch(sentence -> {
            StringBuilder kept = new StringBuilder();
            for (String clause : sentence.split("[，,]")) if (!REFUSED.matcher(clause).find()) kept.append(clause).append('，');
            String s = TERMS.matcher(kept).replaceAll(" ");
            return CHARGE.matcher(s).find() && COMPUTE.matcher(s).find();
        });
    }
}
