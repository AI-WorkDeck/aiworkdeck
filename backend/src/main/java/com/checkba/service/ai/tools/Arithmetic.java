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

    /** 一个带单位的数。{@code value} 是基数，{@code scale} 是单位倍数，{@code decimals} 是字面小数位数。 */
    public record Num(BigDecimal value, BigDecimal scale, String unit, int decimals) {
    }

    /** 算式结果与写出来的不一致。{@code tenfold}：恰好差十倍，且附近没有别的 10 能解释。 */
    public record Mismatch(String expression, String written, String recomputed, boolean tenfold) {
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

    /** 算式里的一个数：只认阿拉伯数字，后面至多跟 % / ‰ / 万 / 亿 / 元。 */
    private static final String N = "(?:[0-9]{1,3}(?:,[0-9]{3})++|[0-9]++)(?:\\.[0-9]++)?+(?:[ \\t]*+(?:%|％|‰|万亿|亿|万))?+(?:[ \\t]*+(?:元|人民币))?+";
    private static final Pattern NUM = Pattern.compile(N);
    /** 只认清一色的连乘（末尾可以除一次）或清一色的连加；混合运算、减号、括号要靠读法，一律不认。「/」与 x 两侧要有空格。 */
    private static final String TIMES = "(?:[ \\t]*+[×✕✖*][ \\t]*+|[ \\t]++[xX][ \\t]++)";
    private static final String OVER = "(?:[ \\t]*+÷[ \\t]*+|[ \\t]++/[ \\t]++)";
    private static final String PLAIN = "(?:" + N + "(?:" + TIMES + N + ")++(?:" + OVER + N + ")?+|" + N + OVER + N
            + "|" + N + "(?:[ \\t]*+[+＋][ \\t]*+" + N + ")++)";
    private static final String EQUALS = "[ \\t]*+(?:[=＝≈]|约等于|等于)[ \\t]*+(?:大约|约|≈)?+[ \\t]*+";
    /** 整条连等式：算式 = [算式或数 = …] 数。 */
    private static final Pattern CHAIN = Pattern.compile("(" + PLAIN + "(?:" + EQUALS + "(?:" + PLAIN + "|" + N + "))*?)"
            + "(" + EQUALS + ")(" + N + ")(?![ \\t]*+(?:[×✕✖*÷+＋−=＝≈0-9]|/[ \\t]*+[0-9（(])|[ \\t]++[xX-][ \\t]|[.,]?[0-9])");
    private static final Pattern NEXT_EQUALS = Pattern.compile(EQUALS);

    /** 算式前面只能是文字标签，最后可带一个等号；不许有别的数字、运算符或认不出的符号。 */
    private static final Pattern LABEL_ONLY = Pattern.compile(
            "[\\p{L}\\s，,：:、（）()「」“”\"《》|]*+(?:(?<=[\\p{L}）)]\\s{0,4})[=＝]\\s*+)?+");
    /** 标签里的中文 / 英文数词与运算词：算式前面可能还有一个没写成数字的因数。 */
    private static final Pattern OPERAND_WORD = Pattern.compile("[二三四五六七八九十百千万亿两乘除加减]|每[人名位件份方股户]"
            + "|(?i:\\b(?:two|three|four|five|six|seven|eight|nine|ten|dozen|hundred|thousand|million|times|by|of|plus|minus|over|x)\\b)");
    /** 结果后面只能是这些，再接标点或行尾；别的单位（千元、小时、美元）都会改变结果的意思。 */
    private static final Pattern RESULT_END = Pattern.compile("[ \\t]*+(?:(?i:RMB|CNY)\\b|(?:元[ \\t]*+)?[/每][ \\t]*+[天日月年]|(?i:per[ \\t]++(?:day|month|year)\\b)|[倍周週])?+"
            + "[ \\t]*+(?:$|[|（(）)、：:](?![0-9])|[，,](?![0-9]{3}(?![0-9])))");
    /** 上一行没算完：最后一个数字之后还有运算符。 */
    private static final Pattern OPEN_END = Pattern.compile("(?:[×✕✖*÷/+＋−=＝≈·\\\\-]|乘以?|除以?|加上|减去|(?i:\\b(?:times|by|plus|minus|over)))[^0-9。；;！？]*+$");
    /** 同一句里结果后面还在算（「）× 2」「（= 单价 × 数量）」）。 */
    private static final Pattern GOES_ON = Pattern.compile("[^0-9×✕✖*÷+＋−=＝≈]*+[×✕✖*÷+＋−=＝≈]");
    /** 下一行接着算：以运算符开头、后面跟着数字，或以等号、乘除号开头。 */
    private static final Pattern OPEN_START = Pattern.compile("^\\s*+(?:[=＝≈×✕✖÷/·\\\\]|[*+＋−-]\\s*+[0-9（(]|[xX]\\s|乘|除以)");
    private static final Pattern LIST_MARK = Pattern.compile("^[\\s>#]*+(?:[-*+•][ \\t]++|[0-9]{1,3}(?:[.][ \\t]++|、))?+");
    private static final Pattern RULE_LINE = Pattern.compile("[\\s|:*_=-]*+");

    private static final int MAX_LINE_CHARS = 1_000;
    private static final int MAX_MISMATCHES = 20;
    private static final long TIME_BUDGET_NANOS = 250_000_000L;

    /**
     * 找出文本里「算式 = 结果」写错的地方。只核能整句读全的平铺算式，下面有一条不成立就什么也不说（dev-board#2625）：
     * <ol>
     *   <li>一行之内，清一色连乘（末尾可除一次）或同单位连加，写成连等式时整条一起认；</li>
     *   <li>同一句里，算式前面只有文字标签，结果后面只有标点或认得的单位，上下行不接着算，附近没有 LaTeX；</li>
     *   <li>连等式各段算出来彼此一致，且都与结果不一致。</li>
     * </ol>
     * 超长行不核，每核一句看一次时间（约 250 ms 截止），最多报 20 处，自身出任何错都返回空列表。
     * 要据此去提醒模型更正，用 {@link #findTenfoldSlips}：这里报的不一致，可能是另有一步（人数、折扣、季度、已付）没写进算式。
     */
    public static List<Mismatch> findMismatches(String text) {
        List<Mismatch> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        long deadline = System.nanoTime() + TIME_BUDGET_NANOS;
        try {
            // 模型常把结果写成 **粗体** 或 `代码`：标记夹在数字两侧会让算式认不出来（2026-12-03 评测实录漏掉一处 10 倍错）
            String[] lines = text.replace("**", "").replace("__", "").replace("`", "").replace("\r", "").split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (lines[i].length() > MAX_LINE_CHARS || lines[i].indexOf('=') + lines[i].indexOf('＝')
                        + lines[i].indexOf('≈') + lines[i].indexOf("等于") == -4) continue;
                String line = LIST_MARK.matcher(lines[i]).replaceFirst("");
                for (int from = 0, to; from < line.length(); from = to + 1) {
                    if (System.nanoTime() > deadline || out.size() >= MAX_MISMATCHES) return out;
                    for (to = from; to < line.length() && "。；;！？!?".indexOf(line.charAt(to)) < 0; ) to++;
                    Matcher m = CHAIN.matcher(line).region(from, to);
                    while (m.find() && out.size() < MAX_MISMATCHES) {
                        Mismatch wrong = check(m, line, from, to, lines, i);
                        if (wrong != null) out.add(wrong);
                    }
                }
            }
            return out;
        } catch (RuntimeException | StackOverflowError e) {
            return new ArrayList<>();
        }
    }

    /** 恰好是十或十分之一的写法：附近有它，十倍的差距就可能是没写进算式的因数。 */
    private static final Pattern TEN_WORD = Pattern.compile("(?<![二三四五六七八九百千])十(?![一二三四五六七八九])|[一1][折成]|角|(?i:\\b(?:ten|tenth|tenfold)\\b)");

    /**
     * 只留十倍的笔误（写出的数是复算的 10 倍或 1/10），收尾提醒只用这个。<b>宁可漏报，不许把对的结果「更正」掉</b>：
     * 差两倍、差两成总能有正当来由，差十倍几乎只会是小数点或零写错，实录要抓的也全是它（dev-board#1922）。
     * 附近（本段与上一段）在算式之外若还有 10、10%、「十」，或两个数相乘正好是十（2 人、5 天），也不报。
     */
    public static List<Mismatch> findTenfoldSlips(String text) {
        List<Mismatch> out = new ArrayList<>();
        for (Mismatch m : findMismatches(text)) if (m.tenfold()) out.add(m);
        return out;
    }

    private static boolean tenfold(BigDecimal exact, BigDecimal written, String nearby, List<BigDecimal> own) {
        BigDecimal ratio = written.divide(exact, MC);
        if (!isTen(ratio)) return false;
        if (TEN_WORD.matcher(nearby).find()) return false;
        List<BigDecimal> others = new ArrayList<>(values(nearby));
        own.forEach(others::remove);
        if (others.size() > 100) return false;
        for (int i = 0; i < others.size(); i++) {
            if (isTen(others.get(i))) return false;
            for (int k = 0; k < i; k++) if (isTen(others.get(i).multiply(others.get(k), MC))) return false;
        }
        return true;
    }

    private static boolean isTen(BigDecimal v) {
        return same(v, BigDecimal.TEN) || same(v, new BigDecimal("0.1"));
    }

    /** 核一条连等式；没问题或拿不准返回 null。 */
    private static Mismatch check(Matcher m, String line, int from, int to, String[] lines, int row) {
        String resultText = m.group(3).trim();
        Num written = parseNumber(resultText);
        if (written.value().signum() == 0) return null;
        boolean approx = m.group(2).indexOf('≈') >= 0 || m.group(2).indexOf('约') >= 0;
        BigDecimal first = null;
        String expression = null;
        for (String step : NEXT_EQUALS.split(m.group(1))) {
            step = step.trim();
            BigDecimal value = evaluate(step);
            if (value.signum() == 0 || mixedSum(step) || near(value, written, slack(step, approx))) return null;
            if (first == null) {
                first = value;
                expression = step;
            } else if (first.subtract(value).abs().compareTo(first.abs().multiply(new BigDecimal("0.01"))) > 0) {
                return null;
            }
        }
        String after = line.substring(m.end(), to);
        if (!REMAINDER.matcher(after).lookingAt() && !RESULT_END.matcher(after).lookingAt()) return null;
        if (weekdayStep(expression, written, line, m.start(), m.end())
                || wholeQuotient(expression, written, line.substring(m.end()))) return null;
        String nearby = nearby(lines, row);
        if (nearby == null || nearby.indexOf('\\') >= 0 || !standsAlone(m, line, from, to, lines, row)) return null;
        return new Mismatch(expression, resultText, format(first, written.scale(), written.unit()),
                tenfold(first, written.value(), nearby, values(m.group())));
    }

    /** 连加的各项单位不一样（「3 + 5 万」「1,200 + 10%」）：口语里各有读法，拿不准。 */
    private static boolean mixedSum(String step) {
        if (step.indexOf('+') < 0 && step.indexOf('＋') < 0) return false;
        return NUM.matcher(step).results().map(r -> parseNumber(r.group()).unit()).distinct().count() > 1;
    }

    /** 相对容差：0.5%（约 / ≈ 时 3%），加上算式里每个小数自身四舍五入带来的误差（3.3% 可能是 3.33%）。 */
    private static BigDecimal slack(String step, boolean approx) {
        BigDecimal slack = new BigDecimal(approx ? "0.03" : "0.005");
        Matcher n = NUM.matcher(step);
        while (n.find()) {
            Num v = parseNumber(n.group());
            if (v.decimals() > 0 && v.value().signum() > 0) slack = slack.add(halfUlp(v).divide(v.value(), MC));
        }
        return slack;
    }

    private static BigDecimal halfUlp(Num n) {
        return BigDecimal.ONE.movePointLeft(n.decimals()).multiply(n.scale()).multiply(new BigDecimal("0.5"));
    }

    private static boolean near(BigDecimal value, Num written, BigDecimal slack) {
        return value.subtract(written.value()).abs().compareTo(halfUlp(written).max(value.abs().multiply(slack))) <= 0;
    }

    /** 这条算式是不是整句里唯一的一笔账：前面只有文字标签（可重复算式里的数），上下行不接着算。 */
    private static boolean standsAlone(Matcher m, String line, int from, int to, String[] lines, int row) {
        List<BigDecimal> own = values(m.group());
        String before = NUM.matcher(line.substring(from, m.start()))
                .replaceAll(r -> contains(own, parseNumber(r.group()).value()) ? "" : "0");
        // 紧跟在「）」「的」后面，或贴着字母（B2、Q3）：左边那一截也是算式的一部分
        if (before.matches("(?s).*(?:[）)的]\\s*+|[A-Za-z])")) return false;
        if (!LABEL_ONLY.matcher(before).matches() || OPERAND_WORD.matcher(before).find()) return false;
        if (GOES_ON.matcher(line.substring(m.end(), to)).lookingAt()) return false;
        if (from == 0) {
            int k = row - 1;
            while (k >= 0 && lines[k].isBlank()) k--;
            if (k >= 0 && !RULE_LINE.matcher(lines[k]).matches() && OPEN_END.matcher(lines[k]).find()) return false;
        }
        int k = row + 1;
        while (k < lines.length && lines[k].isBlank()) k++;
        return to < line.length() || k >= lines.length || RULE_LINE.matcher(lines[k]).matches() || !OPEN_START.matcher(lines[k]).find();
    }

    /** 本段与上一段（中间最多隔一处空行），上面最多 40 行、下面最多 10 行；里面有超长行就返回 null，当作拿不准。 */
    private static String nearby(String[] lines, int row) {
        int top = row, bottom = row;
        for (int gaps = 0; top > 0 && row - top < 40; top--) {
            if (lines[top - 1].isBlank() && !lines[top].isBlank() && ++gaps > 1) break;
        }
        while (bottom + 1 < lines.length && bottom - row < 10 && !lines[bottom + 1].isBlank()) bottom++;
        StringBuilder b = new StringBuilder();
        for (int k = top; k <= bottom; k++) {
            if (lines[k].length() > MAX_LINE_CHARS) return null;
            b.append(LIST_MARK.matcher(lines[k]).replaceFirst("")).append('\n');
        }
        return b.toString();
    }

    private static boolean same(BigDecimal a, BigDecimal b) {
        return a.subtract(b).abs().compareTo(b.abs().multiply(new BigDecimal("0.03"))) <= 0;
    }

    private static boolean contains(List<BigDecimal> own, BigDecimal v) {
        return own.stream().anyMatch(o -> o.compareTo(v) == 0);
    }

    private static List<BigDecimal> values(String s) {
        return NUM.matcher(s).results().map(r -> parseNumber(r.group()).value()).toList();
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
