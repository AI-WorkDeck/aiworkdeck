// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.keep;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 律师点头记下的话里，两种只看字面的写法由程序写对，不靠模型记性（dev-board#2816）：
 * 同一个词用全称还是简称（“贵公司”不用“贵司”），中文日期里数字和年月日之间空不空格。
 *
 * <p>其他的话（首行末行、换一种说法、事实变了）仍由模型照做：换说法要看上下文，程序换会改坏别的词。
 * 引号、书名号、方括号、反引号里的字，引用行（&gt;）、「原文：」后面的字，标签和工具调用里的字都不动。
 */
public final class KeptForms {

    public static final KeptForms NONE = new KeptForms(List.of(), null);
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Word(String from, String to, Pattern at) {}

    private final List<Word> words;
    /** true：数字和年月日之间空一格；false：不空；null：没说。 */
    private final Boolean spaced;

    private KeptForms(List<Word> words, Boolean spaced) {
        this.words = words;
        this.spaced = spaced;
    }

    public boolean isEmpty() {
        return words.isEmpty() && spaced == null;
    }

    // ---- 从记下的话里认出来 ----

    private static final Pattern QUOTED = Pattern.compile("(?<![A-Za-z])[“\"「『‘']([^”\"」』’'“「『‘\\n]{2,24})[”\"」』’']");
    private static final Pattern NOT = Pattern.compile("不|别|勿|避免|禁|而非|去掉|删|\\b(?:not|never|instead of|rather than|avoid|don['’]t|no)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern USE = Pattern.compile("用|写|改|换|称|叫|\\b(?:use|write|say|with|to)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHANGED = Pattern.compile("^\\s*(?:这个词|两个字|一词)?\\s*(?:都|均|要|应|统一|一律|全部)*\\s*(?:改|换|写成|写作|写为|替换)");
    private static final Pattern TAKES = Pattern.compile("(?:把|将)\\s*$");
    private static final Pattern BARE_USE_FIRST = Pattern.compile("(?:用|写|称)(?:成|作|为)?([\\u4e00-\\u9fff]{2,10}?)[，,、；; ]*(?:而)?(?:不|别|勿)(?:要|再|能)?(?:用|写|称|是)(?:成|作|为)?([\\u4e00-\\u9fff]{2,10}?)(?:这|两个字|的|[，,。；;]|$)");
    private static final Pattern BARE_NOT_FIRST = Pattern.compile("(?:不|别|勿)(?:要|再|能)?(?:用|写|称)(?:成|作|为)?([\\u4e00-\\u9fff]{2,10}?)[，,、；; ]*(?:要|都|改|而|应|一律)*(?:用|写|称)(?:成|作|为)?([\\u4e00-\\u9fff]{2,10}?)(?:这|两个字|的|[，,。；;]|$)");
    private static final Pattern BARE_CHANGE = Pattern.compile("(?:把|将)([\\u4e00-\\u9fff]{2,10}?)(?:都|统一|一律|全部)*(?:改|换|写)(?:成|为|作)([\\u4e00-\\u9fff]{2,10}?)(?:这|两个字|的|[，,。；;]|$)");
    /** 只管某一种稿子、某一个人的，程序分不清眼前这份是不是，留给模型。 */
    private static final Pattern ONLY_SOME = Pattern.compile("只在|只有|仅|除了|除非|(?:给|致(?!函|信))(?!对方)[^，。；“\"]{1,16}(?:的|时)|\\b(?:only|except|unless|when|if)\\b", Pattern.CASE_INSENSITIVE);
    /** 话里点了名是哪种稿子的，律师说起那种稿子时才由程序管。 */
    private static final Pattern KIND = Pattern.compile("函|信(?=里|中|件|上)|合同|协议|意见书|邮件|备忘录|报告|纪要|状|\\b(?:letter|e-?mail|memo|contract|agreement|report|opinion|brief)", Pattern.CASE_INSENSITIVE);
    /** 公司名字的一部分：换了就成了另一家。 */
    private static final Pattern IN_NAMES = Pattern.compile("有限公司|股份公司|集团|(?i:\\b(?:ltd|inc|corp|co|llc|plc)\\b)");
    private static final Pattern SPACE = Pattern.compile("空格|空一格|空1格|空一个|空开|\\bspaces?\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern NO_SPACE = Pattern.compile("(?:不|别|勿|无)[^，。；]{0,4}空|(?:去掉|删去|删掉)[^，。；]{0,6}空|\\b(?:no|without|not|remove)\\b[^,.;]{0,20}\\bspaces?\\b", Pattern.CASE_INSENSITIVE);
    /** 要照抄的一轮：什么都不动。 */
    private static final Pattern VERBATIM = Pattern.compile("原文|原样|逐字|摘录|摘抄|照抄|\\b(?:verbatim|word for word|as is)\\b", Pattern.CASE_INSENSITIVE);

    /**
     * @param kept 记下的话，管用的在前
     * @param said 律师在这个对话里说过的话，新的在前：他自己用了那个词、这次另有说法的，听他这次的
     */
    public static KeptForms of(List<String> kept, List<String> said) {
        if (kept == null || kept.isEmpty()) return NONE;
        List<String> recent = said == null ? List.of() : said.stream().filter(java.util.Objects::nonNull).toList();
        if (!recent.isEmpty() && VERBATIM.matcher(recent.get(0)).find()) return NONE;
        List<Word> words = new ArrayList<>();
        Boolean spaced = null;
        for (String line : kept) {
            if (ONLY_SOME.matcher(line).find() || !kindInHand(line, recent)) continue;
            String[] pair = pair(line);
            if (pair != null && words.stream().noneMatch(w -> w.from.equals(pair[0]) || w.from.equals(pair[1]))
                    && !overruled(pair, recent)) {
                words.add(new Word(pair[0], pair[1], at(pair[0])));
            }
            if (spaced == null) spaced = spacing(line);
        }
        if (spaced != null) {
            for (String s : recent) {
                Boolean now = spacing(s);
                if (now != null) {
                    if (!now.equals(spaced)) spaced = null;
                    break;
                }
            }
        }
        return words.isEmpty() && spaced == null ? NONE : new KeptForms(List.copyOf(words), spaced);
    }

    private static boolean kindInHand(String line, List<String> recent) {
        List<String> kinds = KIND.matcher(QUOTED.matcher(line).replaceAll("")).results().map(m -> m.group().toLowerCase(java.util.Locale.ROOT)).toList();
        return kinds.isEmpty() || recent.stream().map(s -> s.toLowerCase(java.util.Locale.ROOT)).anyMatch(s -> kinds.stream().anyMatch(s::contains));
    }

    private static boolean overruled(String[] pair, List<String> recent) {
        for (String s : recent) {
            if (!s.contains(pair[0])) continue;
            String[] now = pair(s);
            return now == null || !now[0].equals(pair[0]);
        }
        return false;
    }

    /** {不用的, 要用的}；认不准、或不是同一个词的长短两种写法，返回 null。 */
    static String[] pair(String line) {
        List<String> no = new ArrayList<>();
        List<String> yes = new ArrayList<>();
        Matcher q = QUOTED.matcher(line);
        int from = 0;
        boolean quoted = false;
        while (q.find()) {
            quoted = true;
            String before = line.substring(from, q.start());
            int cut = Math.max(Math.max(before.lastIndexOf('，'), before.lastIndexOf('。')), Math.max(before.lastIndexOf(','), before.lastIndexOf('；')));
            before = before.substring(cut + 1);
            String term = q.group(1).strip();
            from = q.end();
            if (NOT.matcher(before).find() || TAKES.matcher(before).find() || CHANGED.matcher(line.substring(from)).find()) no.add(term);
            else if (USE.matcher(before).find()) yes.add(term);
        }
        if (!quoted) {
            Matcher m;
            if ((m = BARE_CHANGE.matcher(line)).find() || (m = BARE_NOT_FIRST.matcher(line)).find()) {
                no.add(m.group(1));
                yes.add(m.group(2));
            } else if ((m = BARE_USE_FIRST.matcher(line)).find()) {
                yes.add(m.group(1));
                no.add(m.group(2));
            }
        }
        if (yes.stream().distinct().count() != 1) return null;
        String to = yes.get(0);
        return no.stream().filter(x -> longAndShort(x, to)).findFirst().map(x -> new String[]{x, to}).orElse(null);
    }

    private static boolean longAndShort(String a, String b) {
        String small = a.length() < b.length() ? a : b;
        String big = small == a ? b : a;
        if (small.length() < 2 || small.length() == big.length() || big.contains(small)) return false;
        if (IN_NAMES.matcher(a).find() || IN_NAMES.matcher(b).find()) return false;
        if (Character.toLowerCase(small.charAt(0)) != Character.toLowerCase(big.charAt(0))) return false;
        int i = 0;
        for (int j = 0; j < big.length() && i < small.length(); j++) if (small.charAt(i) == big.charAt(j)) i++;
        return i == small.length();
    }

    static Boolean spacing(String line) {
        boolean dates = (line.contains("日期") || line.toLowerCase(java.util.Locale.ROOT).contains("date"))
                && line.contains("年") && line.contains("月") && line.contains("日");
        if (!dates || !SPACE.matcher(line).find()) return null;
        return !NO_SPACE.matcher(line).find();
    }

    private static Pattern at(String word) {
        String core = Pattern.quote(word);
        // 说的就是这个词本身（“已把贵司改为贵公司”）时不动；“贵司法局”是贵 + 司法局
        String after = word.equals("贵司") ? "(?!法(?:局|厅|所|机关|行政|鉴定))" : "";
        after += "(?!(?:都|均|已|统一|全部|一律)?(?:改|换|替换|写成))";
        return Pattern.compile(Character.isLetter(word.charAt(word.length() - 1)) && word.charAt(word.length() - 1) < 0x250
                ? core + "(?![\\p{L}\\p{N}])" : core + after);
    }

    // ---- 照着写 ----

    /** 整段一次写对；和一个字一个字地过，结果一样。 */
    public String apply(String text) {
        if (isEmpty() || text == null || text.isEmpty()) return text;
        Stream s = stream();
        return s.feed(text) + s.flush();
    }

    public Stream stream() {
        return new Stream();
    }

    private static final Pattern DATE_PART = Pattern.compile("(\\d{1,4})[ \\u00a0\\u3000]{0,2}([年月日])(?:([ \\u00a0\\u3000]{0,2})(?=\\d))?");
    private static final Set<String> NOT_PROSE = Set.of("tool_code", "tool_output", "thinking", "title");
    private static final String OPEN = "“‘「『《〈【[`\"«";
    private static final String CLOSE = "”’」』》〉】]`\"»";
    private static final int TAIL = 12;

    /** 边出字边改。只压住还看不出是什么的最后几个字。 */
    public final class Stream {
        private final StringBuilder pending = new StringBuilder();
        /** 已经放出去的最后几个字。 */
        private final StringBuilder tail = new StringBuilder();
        private final StringBuilder tag = new StringBuilder();
        private boolean inTag;
        private String hidden;
        private char closing;
        private boolean wholeLine;
        private boolean lineStart = true;

        public synchronized String feed(String token) {
            if (token != null) pending.append(token);
            return run(false);
        }

        public synchronized String flush() {
            return run(true);
        }

        private String run(boolean end) {
            StringBuilder out = new StringBuilder();
            int i = 0;
            while (i < pending.length()) {
                if (!inTag && hidden == null && closing == 0 && !wholeLine) {
                    int used = replaceAt(i, end, out);
                    if (used < 0) break;
                    if (used > 0) {
                        i += used;
                        lineStart = false;
                        continue;
                    }
                }
                step(pending.charAt(i++), out);
            }
            pending.delete(0, i);
            return out.toString();
        }

        /** 用掉几个字；0：这里没有要改的；-1：还要再看几个字。 */
        private int replaceAt(int i, boolean end, StringBuilder out) {
            char c = pending.charAt(i);
            char before = tail.isEmpty() ? '\n' : tail.charAt(tail.length() - 1);
            for (Word w : words) {
                if (c != w.from.charAt(0) || c < 0x250 && Character.isLetterOrDigit(before)) continue;
                if (tail.toString().endsWith("不用") || tail.toString().endsWith("避免")) continue;
                // 全称里已经写着的那一段不再换
                Matcher m = w.at.matcher(pending).region(i, pending.length()).useTransparentBounds(true);
                boolean hit = m.lookingAt();
                if (m.hitEnd() && !end) return -1;
                if (hit) {
                    put(w.to, out);
                    return w.from.length();
                }
            }
            if (spaced == null || c < '0' || c > '9' || Character.isDigit(before) || before < 0x250 && (Character.isLetter(before) || ".,_/-".indexOf(before) >= 0)) return 0;
            Matcher m = DATE_PART.matcher(pending).region(i, pending.length());
            boolean hit = m.lookingAt();
            if (m.hitEnd() && !end) return -1;
            if (!hit || !isDate(m.group(1), m.group(2).charAt(0))) return 0;
            String gap = spaced ? " " : "";
            put(m.group(1) + gap + m.group(2) + (m.group(3) != null ? gap : ""), out);
            return m.end() - i;
        }

        /** “3日内”“三年”这样的长短不是日期。 */
        private boolean isDate(String number, char unit) {
            int n = Integer.parseInt(number);
            if (unit == '年') return number.length() == 4;
            if (unit == '月') return n >= 1 && n <= 12;
            String t = tail.toString().stripTrailing();
            return n >= 1 && n <= 31 && (t.endsWith("月") || t.matches("(?s).*日\\s*[至到、和—–~～-]+$"));
        }

        private void step(char c, StringBuilder out) {
            put(String.valueOf(c), out);
            if (c == '\n') {
                closing = 0;
                wholeLine = false;
                lineStart = true;
                inTag = false;
                if (hidden == null) return;
            }
            if (hidden != null) {
                tag.append(c);
                int keep = hidden.length() + 3;
                if (tag.length() > keep) tag.delete(0, tag.length() - keep);
                if (tag.toString().equals("</" + hidden + ">")) hidden = null;
                return;
            }
            if (inTag) {
                if (c == '>') {
                    inTag = false;
                    String name = tag.toString().split("[\\s/>]", 2)[0];
                    if (NOT_PROSE.contains(name) && !tag.toString().endsWith("/")) hidden = name;
                    tag.setLength(0);
                    lineStart = true;
                } else if (tag.isEmpty() && c != '/' && !(c < 0x80 && Character.isLetter(c))) {
                    inTag = false; // 小于号，不是标签
                } else {
                    tag.append(c);
                }
                return;
            }
            if (closing != 0) {
                if (c == closing) closing = 0;
                return;
            }
            if (lineStart && c == '>') wholeLine = true;
            if (c == '<') {
                inTag = true;
                tag.setLength(0);
            } else if ((c == '：' || c == ':') && tail.length() > 2 && tail.substring(0, tail.length() - 1).endsWith("原文")) {
                wholeLine = true;
            } else if (c == '(' && tail.length() > 1 && tail.charAt(tail.length() - 2) == ']') {
                closing = ')';
            } else if (OPEN.indexOf(c) >= 0) {
                closing = CLOSE.charAt(OPEN.indexOf(c));
            }
            if (!Character.isWhitespace(c)) lineStart = false;
        }

        private void put(String s, StringBuilder out) {
            out.append(s);
            tail.append(s);
            if (tail.length() > TAIL) tail.delete(0, tail.length() - TAIL);
        }
    }

    // ---- 写进文档的字 ----

    /** 写文档的工具里，装着新写的字的那几个参数；要去原文里找的字（searchText、findText…）绝不动。 */
    private static final Set<String> NEW_TEXT = Set.of("text", "newText", "replaceText", "replace", "content", "body");
    private static final Set<String> NEW_TEXT_JSON = Set.of("rowsJson", "editsJson");

    /** 表格里的日期要留给表格认，所以电子表格不动。 */
    public String applyToToolArgs(String tool, String argsJson) {
        if (isEmpty() || argsJson == null || tool == null || !writes(tool)) return argsJson;
        try {
            JsonNode args = JSON.readTree(argsJson);
            if (!(args instanceof ObjectNode object)) return argsJson;
            JsonNode before = object.deepCopy();
            rewrite(object);
            for (String key : NEW_TEXT_JSON) {
                JsonNode inner = object.path(key).isTextual() ? JSON.readTree(object.path(key).asText()) : object.path(key);
                if (!(inner instanceof ArrayNode rows)) continue;
                rewriteRows(rows);
                if (object.path(key).isTextual()) object.put(key, JSON.writeValueAsString(rows));
            }
            return object.equals(before) ? argsJson : JSON.writeValueAsString(object);
        } catch (Exception unreadable) {
            return argsJson; // 读不出来的参数交给工具自己报错
        }
    }

    private static boolean writes(String tool) {
        return "write_file".equals(tool)
                || (tool.startsWith("doc_") || tool.startsWith("slide_") || tool.startsWith("text_") || tool.startsWith("office_"))
                && !tool.startsWith("office_excel_") && !tool.contains("comment");
    }

    private void rewrite(ObjectNode object) {
        for (Map.Entry<String, JsonNode> e : object.properties()) {
            if (NEW_TEXT.contains(e.getKey()) && e.getValue().isTextual()) e.setValue(JSON.getNodeFactory().textNode(apply(e.getValue().asText())));
        }
    }

    private void rewriteRows(ArrayNode rows) {
        for (int i = 0; i < rows.size(); i++) {
            JsonNode v = rows.get(i);
            if (v.isTextual()) rows.set(i, JSON.getNodeFactory().textNode(apply(v.asText())));
            else if (v instanceof ArrayNode row) rewriteRows(row);
            else if (v instanceof ObjectNode edit) rewrite(edit);
        }
    }
}
