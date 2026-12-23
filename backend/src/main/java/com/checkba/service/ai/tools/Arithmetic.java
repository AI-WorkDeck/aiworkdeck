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
    private static final String EQ_NC = "\\s*(?:=|＝|≈|约等于|等于)\\s*(?:约|大约|≈)?\\s*";
    /** 一段：一个数，或用运算符连起来的几个数。 */
    private static final String TERM = NUMBER + "(?:" + OP + NUMBER + ")*";
    /** 连等式：段 = 段 = … = 段（dev-board#2625：整条一起认，不能把下一段算式的第一个数当成结果）。 */
    private static final Pattern CHAIN = Pattern.compile(TERM + "(?:" + EQ_NC + TERM + ")+");
    private static final Pattern FIRST_TERM = Pattern.compile(TERM);
    private static final Pattern NEXT_TERM = Pattern.compile("\\G" + EQ + "(" + TERM + ")");
    private static final Pattern HAS_OP = Pattern.compile("^" + NUMBER + OP);
    /**
     * 算式左边还连着没认进来的部分，拿不准：紧贴半截数字或右括号（{@code 1.5}、{@code (a + b)}），
     * 或者是「数字 / 右括号 + 运算符」（{@code (a + b) × c = …}、{@code 1,200 元/日 × 20 = …}）。
     * 行首的列表符号（{@code - }、{@code * }、{@code 1. }）不算。
     */
    private static final Pattern CUT_LEFT = Pattern.compile(
            "(?:[0-9.,)）]|[0-9%％‰万亿元日天月年)）]\\s*(?:[×*✕✖÷/+＋−－=＝≈xX\\-]|乘以|除以|加上|减去)\\s*)$");
    /** 结果后面还接着运算（如「1,200 元/日 × 20 日」），说明结果不是整条算式的结果，拿不准。 */
    private static final Pattern CUT_RIGHT = Pattern.compile("^\\s*(?:[0-9×*✕✖÷/+＋−－]|乘以|除以|加上|减去|[xX]\\s)");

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
     * 找出文本里「算式 = 结果」写错的地方。整条连等式一起认（{@code A × b × c = A × b' × c = R}），
     * 最后一段必须是一个数（结果），前面至少一段带运算符。只在下面全部成立时才报：
     * <ul>
     *   <li>算式左右边界完整：前面不紧挨运算符、括号或半截数字，结果后面不再接着运算；</li>
     *   <li>连等式里没有任何一段算出来与结果一致（有一段一致，写出的结果就是对的，中间步骤的笔误不报）；</li>
     *   <li>中间写出的单个数也都与结果一致（否则是分步写法，拿不准）。</li>
     * </ul>
     * 容差取「结果字面最后一位的半个单位」与相对误差（精确 0.5%，写了约 / ≈ 时 3%）中较大者，
     * 正常四舍五入不会误报，数量级错一定抓到。宁可漏报，不许把对的结果「更正」掉（dev-board#2625）。
     */
    public static List<Mismatch> findMismatches(String text) {
        List<Mismatch> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        // 模型常把结果写成 **粗体** 或 `代码`：标记夹在数字两侧会让算式认不出来（2026-12-03 评测实录漏掉一处 10 倍错）
        String plain = text.replace("**", "").replace("__", "").replace("`", "");
        Matcher m = CHAIN.matcher(plain);
        while (m.find()) {
            if (CUT_LEFT.matcher(plain.substring(Math.max(0, m.start() - 8), m.start())).find()) continue;
            if (CUT_RIGHT.matcher(plain.substring(m.end(), Math.min(plain.length(), m.end() + 4))).find()) continue;
            Mismatch wrong = checkChain(m.group());
            if (wrong != null) out.add(wrong);
        }
        return out;
    }

    /** 核一条连等式；没问题或拿不准返回 null。 */
    private static Mismatch checkChain(String chain) {
        List<String> terms = new ArrayList<>();
        Matcher first = FIRST_TERM.matcher(chain);
        if (!first.lookingAt()) return null;
        terms.add(first.group().trim());
        boolean approx = false;
        Matcher next = NEXT_TERM.matcher(chain);
        int pos = first.end();
        while (pos < chain.length() && next.find(pos) && next.start() == pos) {
            approx = "≈".equals(next.group(1)) || "约等于".equals(next.group(1)) || next.group(2) != null;
            terms.add(next.group(3).trim());
            pos = next.end();
        }
        if (pos != chain.length() || terms.size() < 2) return null;
        String resultText = terms.get(terms.size() - 1);
        Num written = parseNumber(resultText);
        if (written == null) return null;
        BigDecimal halfUlp = BigDecimal.ONE.movePointLeft(written.decimals()).multiply(written.scale())
                .multiply(new BigDecimal("0.5"));
        String firstExpression = null;
        BigDecimal firstValue = null;
        for (int i = 0; i < terms.size() - 1; i++) {
            String term = terms.get(i);
            BigDecimal value;
            try {
                value = evaluate(term);
            } catch (IllegalArgumentException e) {
                return null;
            }
            BigDecimal tolerance = halfUlp.max(value.abs().multiply(new BigDecimal(approx ? "0.03" : "0.005")));
            boolean agrees = value.subtract(written.value()).abs().compareTo(tolerance) <= 0;
            if (agrees) return null;
            if (!HAS_OP.matcher(term).find()) return null;
            if (firstExpression == null) {
                firstExpression = term;
                firstValue = value;
            }
        }
        if (firstExpression == null) return null;
        return new Mismatch(firstExpression, resultText, format(firstValue, written.scale(), written.unit()));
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
