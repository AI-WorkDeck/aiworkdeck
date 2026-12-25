// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 确定性的小算术（dev-board#1922）：{@code calculate} 工具、股权穿透的估值换算与收尾算式复核共用一套。
 *
 * <p>数字可带中文金额与比例单位：{@code %}（÷100）、{@code ‰}（÷1000）、{@code 万}、{@code 亿}、{@code 万亿}，
 * 可再跟「元 / 人民币」。一律换成基数（{@code 2.7137%} 即 0.027137，{@code 38亿} 即 3,800,000,000）再算，
 * 所以 {@code 38亿 × 0.01082% = 41.1万} 这类混单位算式也能直接核。
 *
 * <p>实录失败（qwen3.8-max，dev-board#1922）：{@code 2.7137% × 0.983%} 写成 {@code 0.00267%}（应 0.02668%），
 * {@code 38亿 × 0.01082%} 写成 {@code 411.2万}（应 41.1万），都是数量级错。{@link #findMismatches} 专门抓这种。
 */
public final class Arithmetic {

    private Arithmetic() {
    }

    static final MathContext MC = MathContext.DECIMAL128;

    /** 数字字面量：千分位或纯数字，可带小数，可带单位与「元」。 */
    static final String NUMBER = "(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]+)?\\s*(?:%|％|‰|万亿|亿|万)?\\s*(?:元|人民币)?";
    private static final Pattern NUMBER_PARTS = Pattern.compile(
            "((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.([0-9]+))?)\\s*(%|％|‰|万亿|亿|万)?\\s*(?:元|人民币)?");

    /** 收尾核对认的运算符：× * ✕ ÷ / + ＋，中文「乘以 / 除以 / 加上 / 减去」，两侧有空格的 x 与 -，以及 −。 */
    private static final String OP = "\\s*(?:[×*✕✖÷/+＋−]|乘以|除以|加上|减去|(?<=\\s)[xX-](?=\\s))\\s*";
    private static final String EQ = "\\s*(=|＝|≈|约等于|等于)\\s*(约|大约|≈)?\\s*";
    private static final Pattern CLAIM = Pattern.compile(
            "(" + NUMBER + "(?:" + OP + NUMBER + ")+)" + EQ + "(" + NUMBER + ")");

    /** 一个带单位的数。{@code value} 是基数，{@code scale} 是单位倍数，{@code decimals} 是字面小数位数。 */
    public record Num(BigDecimal value, BigDecimal scale, String unit, int decimals) {
    }

    /** 算式结果与写出来的不一致。 */
    public record Mismatch(String expression, String written, String recomputed) {
    }

    /** 解析单个数字（可带单位）；不是一个完整数字时返回 null。 */
    public static Num parseNumber(String text) {
        if (text == null) return null;
        Matcher m = NUMBER_PARTS.matcher(text.trim());
        if (!m.matches()) return null;
        BigDecimal raw = new BigDecimal(m.group(1).replace(",", ""));
        String unit = m.group(3) == null ? "" : (m.group(3).equals("％") ? "%" : m.group(3));
        BigDecimal scale = scaleOf(unit);
        return new Num(raw.multiply(scale, MC), scale, unit, m.group(2) == null ? 0 : m.group(2).length());
    }

    private static BigDecimal scaleOf(String unit) {
        return switch (unit) {
            case "%" -> new BigDecimal("0.01");
            case "‰" -> new BigDecimal("0.001");
            case "万" -> new BigDecimal("10000");
            case "亿" -> new BigDecimal("100000000");
            case "万亿" -> new BigDecimal("1000000000000");
            default -> BigDecimal.ONE;
        };
    }

    /**
     * 算一个表达式：+ − × ÷ 与括号，先乘除后加减，数字可带单位。
     *
     * @throws IllegalArgumentException 表达式不合法或除以零
     */
    public static BigDecimal evaluate(String expression) {
        Parser p = new Parser(tokenize(expression));
        BigDecimal v = p.sum();
        if (p.pos != p.tokens.size()) throw new IllegalArgumentException("无法解析：" + p.tokens.get(p.pos));
        return v;
    }

    /** 词法：数字（含单位）作一个记号，运算符统一成 + - * /。 */
    static List<String> tokenize(String expression) {
        if (expression == null || expression.isBlank()) throw new IllegalArgumentException("表达式为空");
        String s = expression.replace("乘以", "*").replace("除以", "/").replace("加上", "+").replace("减去", "-")
                .replace('×', '*').replace('✕', '*').replace('✖', '*').replace('÷', '/').replace('＋', '+')
                .replace('−', '-').replace('－', '-').replace('（', '(').replace('）', ')')
                .replaceAll("(?<=[\\s\\d%％‰万亿元)])[xX](?=[\\s\\d(])", "*");
        List<String> tokens = new ArrayList<>();
        Matcher num = Pattern.compile(NUMBER).matcher(s);
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if ("+-*/()".indexOf(c) >= 0) {
                tokens.add(String.valueOf(c));
                i++;
            } else if (num.find(i) && num.start() == i) {
                tokens.add(num.group().trim());
                i = num.end();
            } else {
                throw new IllegalArgumentException("无法识别的字符：" + c);
            }
        }
        return tokens;
    }

    private static final class Parser {
        final List<String> tokens;
        int pos;

        Parser(List<String> tokens) {
            this.tokens = tokens;
        }

        String peek() {
            return pos < tokens.size() ? tokens.get(pos) : null;
        }

        BigDecimal sum() {
            BigDecimal v = product();
            while ("+".equals(peek()) || "-".equals(peek())) {
                String op = tokens.get(pos++);
                BigDecimal r = product();
                v = op.equals("+") ? v.add(r, MC) : v.subtract(r, MC);
            }
            return v;
        }

        BigDecimal product() {
            BigDecimal v = unary();
            while ("*".equals(peek()) || "/".equals(peek())) {
                String op = tokens.get(pos++);
                BigDecimal r = unary();
                if (op.equals("/")) {
                    if (r.signum() == 0) throw new IllegalArgumentException("除数为零");
                    v = v.divide(r, MC);
                } else {
                    v = v.multiply(r, MC);
                }
            }
            return v;
        }

        BigDecimal unary() {
            if ("-".equals(peek())) {
                pos++;
                return unary().negate();
            }
            if ("(".equals(peek())) {
                pos++;
                BigDecimal v = sum();
                if (!")".equals(peek())) throw new IllegalArgumentException("括号不匹配");
                pos++;
                return v;
            }
            String t = peek();
            Num n = t == null ? null : parseNumber(t);
            if (n == null) throw new IllegalArgumentException(t == null ? "表达式不完整" : "无法解析：" + t);
            pos++;
            return n.value();
        }
    }

    /**
     * 找出文本里「算式 = 结果」写错的地方。只认左边至少一个运算符、右边一个数字的形式；
     * 容差取「右边字面最后一位的半个单位」与相对误差（精确 0.5%，写了约 / ≈ 时 3%）中较大者，
     * 正常四舍五入不会误报，数量级错一定抓到。
     */
    public static List<Mismatch> findMismatches(String text) {
        List<Mismatch> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        // 模型常把结果写成 **粗体** 或 `代码`：标记夹在数字两侧会让算式认不出来（2026-12-03 评测实录漏掉一处 10 倍错）
        String plain = text.replace("**", "").replace("__", "").replace("`", "");
        Matcher m = CLAIM.matcher(plain);
        while (m.find()) {
            String expression = m.group(1).trim();
            Num written = parseNumber(m.group(4));
            BigDecimal exact;
            try {
                exact = evaluate(expression);
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (written == null) continue;
            boolean approx = "≈".equals(m.group(2)) || "约等于".equals(m.group(2)) || m.group(3) != null;
            BigDecimal halfUlp = BigDecimal.ONE.movePointLeft(written.decimals()).multiply(written.scale())
                    .multiply(new BigDecimal("0.5"));
            BigDecimal relative = exact.abs().multiply(new BigDecimal(approx ? "0.03" : "0.005"));
            BigDecimal tolerance = halfUlp.max(relative);
            if (exact.subtract(written.value()).abs().compareTo(tolerance) > 0
                    && !weekdayStep(expression, written, plain, m.start(), m.end())
                    && !wholeQuotient(expression, written, plain.substring(m.end()))) {
                out.add(new Mismatch(expression, m.group(4).trim(), format(exact, written.scale(), written.unit())));
            }
        }
        return out;
    }

    private static final Pattern BY_SEVEN = Pattern.compile("(?:[÷/]|除以)\\s*7\\s*\\z");
    private static final Pattern WEEKDAYS = Pattern.compile("星期|礼拜|禮拜|[周週][几幾一二三四五六日]|\\d ?[个個]?整?[周週]|[余餘] ?\\d+ ?天"
            + "|(?i:\\b(?:weekdays?|weeks?|remainder|(?:mon|tues|wednes|thurs|fri|satur|sun)day)\\b)");
    /** 同一句里带着币种的数，或算式紧前面写着是什么钱。 */
    private static final Pattern MONEY = Pattern.compile("\\d ?[万萬亿億]? ?[元块塊]|[¥￥$€£]|(?i:\\b(?:usd|rmb|cny|hkd|eur|gbp|dollars?|yuan)\\b)");
    private static final Pattern MONEY_BEFORE = Pattern.compile("(?:租金|工资|工資|薪|[单單总總房货貨原售均底]价|价[格款]|價[格款]|[费費](?!截止|期限|日)|金额|金額|货款|貨款|利息|违约金|違約金|赔偿|賠償|营收|收入|成本)[^，。；]{0,10}\\z"
            + "|(?i:\\b(?:fees?|rates?|rents?|prices?|salar(?:y|ies)|wages?|costs?|amounts?|damages|interest|income|revenue)\\b)[^.;]{0,20}\\z");

    /**
     * 推算星期几的「÷ 7」：商取整、进一或直接写余数都有，不拿小数去比（dev-board#2588：对的星期被「更正」成错的）。
     * 说的是钱的不算；写了商和余数的由 {@link #wholeQuotient} 逐个核对。
     */
    private static boolean weekdayStep(String expression, Num written, String text, int start, int end) {
        Matcher d = DIVISION.matcher(expression);
        if (!BY_SEVEN.matcher(expression).find() || !d.matches() || !written.unit().isEmpty() || REMAINDER.matcher(text.substring(end)).lookingAt()) return false;
        BigDecimal days = parseNumber(d.group(1)).value(), seven = new BigDecimal(7), weeks = days.divideToIntegralValue(seven);
        if (List.of(weeks, weeks.add(BigDecimal.ONE), days.remainder(seven)).stream().noneMatch(v -> v.compareTo(written.value()) == 0)) return false;
        int from = start, to = end;
        while (from > 0 && "。！？\n".indexOf(text.charAt(from - 1)) < 0) from--;
        while (to < text.length() && "。！？\n".indexOf(text.charAt(to)) < 0) to++;
        String sentence = text.substring(from, to);
        return WEEKDAYS.matcher(sentence).find() && !MONEY.matcher(sentence).find() && !MONEY_BEFORE.matcher(text.substring(from, start)).find();
    }

    private static final Pattern DIVISION = Pattern.compile("(" + NUMBER + ")\\s*(?:[÷/]|除以)\\s*(" + NUMBER + ")");
    private static final Pattern REMAINDER = Pattern.compile("\\s*(?:[个個]?\\p{IsHan}{0,2}|[A-Za-z]+)[\\s,，;；（(]*(?:[余餘]数?[为是]?|……|\\.{3}|…|(?i:remainder(?: of)?|rem\\.?|r\\.?|and|with))\\s*(\\d+)(?![\\d.%％])");
    private static final Pattern WHOLE = Pattern.compile("[^。！？\\n]{0,8}?(?:取整|整数|整數|向[上下]|(?i:rounded|whole|full\\b))|\\s*[个個]?整?[周週]");

    /** 「a ÷ b = q 余 r」「= q（取整）」：整除商写对了就不算错。「约 q」按舍入容差算，190 ÷ 100 ≈ 1 是错的。 */
    private static boolean wholeQuotient(String expression, Num written, String after) {
        Matcher d = DIVISION.matcher(expression);
        if (!d.matches() || written.decimals() > 0 || !written.unit().isEmpty()) return false;
        BigDecimal a = parseNumber(d.group(1)).value(), b = parseNumber(d.group(2)).value();
        BigDecimal floor = a.divideToIntegralValue(b);
        Matcher r = REMAINDER.matcher(after);
        if (r.lookingAt()) return written.value().compareTo(floor) == 0 && new BigDecimal(r.group(1)).compareTo(a.remainder(b)) == 0;
        return WHOLE.matcher(after).lookingAt()
                && (written.value().compareTo(floor) == 0 || written.value().compareTo(floor.add(BigDecimal.ONE)) == 0);
    }

    /** 按给定单位写出一个基数值，保留 6 位有效数字。 */
    public static String format(BigDecimal base, BigDecimal scale, String unit) {
        BigDecimal v = base.divide(scale, MC).round(new MathContext(6, RoundingMode.HALF_UP)).stripTrailingZeros();
        return v.toPlainString() + unit;
    }

    /** 百分数写法（6 位小数，去尾零）：0.000348 → 0.0348%。 */
    public static String percent(BigDecimal fraction) {
        return fraction.movePointRight(2).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + "%";
    }
}
