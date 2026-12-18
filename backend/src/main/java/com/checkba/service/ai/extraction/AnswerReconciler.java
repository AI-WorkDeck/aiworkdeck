// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 解析模型的逐窗口回答、核验引文，并把同一文件同一列的多处候选合成一格（dev-board#2506）。
 *
 * <p>格子的规则（服务端定，不靠模型自觉）：
 * <ul>
 *   <li>basis=clause 至少要有一条核验通过的引文，否则 verified=false，答案照样显示、标出来；</li>
 *   <li>没有候选：整份读完是 silent（文件没有约定），没读完是 not_read；</li>
 *   <li>yes/no 的标题值由宿主按 bool 生成，不用模型的措辞，所以「是」开头、理由却是否定的情况不会出现；</li>
 *   <li>合并只能引用候选里的引文编号，写不进新引文。</li>
 * </ul>
 */
public final class AnswerReconciler {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern DATE = Pattern.compile("\\d{4}(-\\d{2}(-\\d{2})?)?");
    private static final Pattern DECIMAL = Pattern.compile("-?\\d+(\\.\\d+)?");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    static final int MAX_TEXT = 200;
    static final int MAX_REASON = 300;
    static final int MAX_DETAIL = 1200;
    static final int MAX_QUOTES = 3;

    private AnswerReconciler() {
    }

    /** 一条核验过的引文。 */
    public record Quote(String text, String locatorQuote, int occurrence, Integer page, int window, int start) {}

    /** 一个窗口对一列的候选答案。 */
    public record Candidate(String columnId, int window, Map<String, Object> value, List<Quote> quotes, boolean verified,
                            String reason, String detail, boolean amends, Map<String, Object> conflict) {}

    /** 一个窗口一组列的回答：found 的候选与「相关原文」（未找到时模型指的地方）。answered 是模型回了的列。 */
    public record WindowResult(Map<String, Candidate> candidates, Map<String, Quote> related, java.util.Set<String> answered) {}

    // ------------------------------------------------------------------ window answers

    /** 解析一次窗口回答；JSON 不合格返回 null（调用方重试一次）。 */
    public static WindowResult parseWindow(String raw, List<ExtractionColumn> cols, int window, QuoteVerifier verifier,
                                           String language) {
        JsonNode root = parseObject(raw);
        if (root == null || !root.path("answers").isArray()) return null;
        Map<String, ExtractionColumn> byId = new HashMap<>();
        for (ExtractionColumn c : cols) byId.put(c.id(), c);
        Map<String, Candidate> out = new LinkedHashMap<>();
        Map<String, Quote> related = new HashMap<>();
        java.util.Set<String> answered = new java.util.HashSet<>();
        for (JsonNode a : root.path("answers")) {
            ExtractionColumn col = byId.get(a.path("id").asText(""));
            if (col == null || answered.contains(col.id())) continue;
            answered.add(col.id());
            boolean found = bool(a.get("found"));
            if (!found) {
                String rel = a.path("related").asText("");
                if (!rel.isBlank()) {
                    QuoteVerifier.Match m = verifier.verify(rel);
                    if (m != null) related.put(col.id(), quote(m, window));
                }
                continue;
            }
            List<Quote> quotes = new ArrayList<>();
            boolean unverified = false;
            for (JsonNode q : a.path("quotes")) {
                if (quotes.size() >= MAX_QUOTES) break;
                QuoteVerifier.Match m = verifier.verify(q.asText(""));
                if (m == null) unverified = true;
                else if (quotes.stream().noneMatch(x -> x.start() == m.start())) quotes.add(quote(m, window));
            }
            String reason = cap(a.path("reason").asText(""), MAX_REASON);
            Map<String, Object> value = value(col, a.path("value"), reason, language);
            boolean verified = !quotes.isEmpty();
            if (unverified && quotes.isEmpty()) verified = false;
            out.put(col.id(), new Candidate(col.id(), window, value, quotes, verified, reason,
                    cap(a.path("detail").asText(""), MAX_DETAIL), bool(a.get("amends")), conflict(a.get("conflict"))));
        }
        return new WindowResult(out, related, answered);
    }

    static Quote quote(QuoteVerifier.Match m, int window) {
        return new Quote(m.text(), m.locatorQuote(), m.occurrence(), m.page(), window, m.start());
    }

    /** 按列类型把模型的 value 收成契约形状（{type, text?, bool?, reason?, date?, amount?, choice?}）。 */
    static Map<String, Object> value(ExtractionColumn col, JsonNode v, String reason, String language) {
        Map<String, Object> m = new LinkedHashMap<>();
        String type = col.type();
        m.put("type", type);
        String text = cap(v.path("text").asText(""), MAX_TEXT);
        switch (type) {
            case "yesno" -> {
                Boolean b = boolOrNull(v.get("bool"));
                if (b == null) b = boolOrNull(v.get("value"));
                if (b == null) {
                    // 没给出 bool：不替模型下结论，当作文字答案显示
                    m.put("type", "text");
                    m.put("text", text.isEmpty() ? cap(reason, MAX_TEXT) : text);
                } else {
                    m.put("bool", b);
                    m.put("text", YesNo.word(b, language));
                }
            }
            case "date" -> {
                String d = v.path("date").asText("").trim();
                if (DATE.matcher(d).matches()) m.put("date", d);
                if (!text.isEmpty()) m.put("text", text);
            }
            case "amount" -> {
                String val = v.path("value").asText("").replace(",", "").replace("_", "").trim();
                if (DECIMAL.matcher(val).matches()) {
                    Map<String, Object> amt = new LinkedHashMap<>();
                    amt.put("value", val);
                    String cur = v.path("currency").isTextual() ? v.path("currency").asText("").trim().toUpperCase() : "";
                    amt.put("currency", CURRENCY.matcher(cur).matches() ? cur : null);
                    m.put("amount", amt);
                }
                if (!text.isEmpty()) m.put("text", text);
            }
            case "choice" -> {
                String c = v.path("choice").asText("").trim();
                String hit = null;
                for (String option : col.choices()) if (option.equalsIgnoreCase(c)) hit = option;
                if (hit != null) {
                    m.put("choice", hit);
                    m.put("text", hit);
                } else if (!c.isEmpty() || !text.isEmpty()) {
                    m.put("text", cap(c.isEmpty() ? text : c, MAX_TEXT));
                }
            }
            case "quote" -> {
                if (!text.isEmpty()) m.put("text", text);
            }
            default -> {
                if (!text.isEmpty()) m.put("text", text);
                else if (v.isTextual()) m.put("text", cap(v.asText(""), MAX_TEXT));
            }
        }
        if (!reason.isEmpty()) m.put("reason", reason);
        return m;
    }

    static Map<String, Object> conflict(JsonNode c) {
        if (c == null || !c.isObject()) return null;
        String kind = c.path("kind").asText("");
        if (!kind.equals("words_vs_figures") && !kind.equals("inconsistent") && !kind.equals("amended")) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        m.put("note", cap(c.path("note").asText(""), MAX_REASON));
        return m;
    }

    // ------------------------------------------------------------------ merging

    /** 同一列的候选是否说的是同一件事（值相同、没有冲突、没有改写）：是就不用再问模型。 */
    public static boolean agree(List<Candidate> cands) {
        if (cands.size() <= 1) return true;
        Candidate first = cands.get(0);
        for (Candidate c : cands) {
            if (c.conflict() != null || c.amends()) return false;
            if (!Objects.equals(key(c.value()), key(first.value()))) return false;
        }
        return true;
    }

    private static String key(Map<String, Object> v) {
        if (v == null) return "";
        if (v.containsKey("bool")) return "b:" + v.get("bool");
        if (v.containsKey("date")) return "d:" + v.get("date");
        if (v.containsKey("amount")) return "a:" + v.get("amount");
        if (v.containsKey("choice")) return "c:" + v.get("choice");
        Object t = v.get("text");
        return "t:" + (t == null ? "" : QuoteVerifier.normalize(String.valueOf(t)).text());
    }

    /** 候选一致：取第一条的值，引文按出现位置合并去重（最多 3 条）。 */
    public static Candidate mergeAgreeing(List<Candidate> cands) {
        Candidate first = cands.get(0);
        List<Quote> quotes = new ArrayList<>();
        for (Candidate c : cands) for (Quote q : c.quotes()) {
            if (quotes.stream().noneMatch(x -> x.start() == q.start())) quotes.add(q);
        }
        quotes.sort(Comparator.comparingInt(Quote::start));
        if (quotes.size() > MAX_QUOTES) quotes = new ArrayList<>(quotes.subList(0, MAX_QUOTES));
        boolean verified = cands.stream().anyMatch(Candidate::verified);
        return new Candidate(first.columnId(), first.window(), first.value(), quotes, verified, first.reason(), first.detail(),
                false, null);
    }

    /** 合并调用的输入：每列的候选，引文编号 q1.. 在这一调用内全局编号，返回编号表。 */
    public static String reconcileUser(List<ExtractionColumn> cols, Map<String, List<Candidate>> byCol,
                                       Map<Integer, List<String>> headingsByWindow, int windowCount,
                                       Map<String, Quote> quoteIds) {
        StringBuilder sb = new StringBuilder();
        for (ExtractionColumn c : cols) {
            List<Candidate> cands = byCol.get(c.id());
            if (cands == null) continue;
            sb.append("Question ");
            StringBuilder q = new StringBuilder();
            ExtractionPrompts.appendQuestions(q, List.of(c));
            sb.append(q.toString().substring(2));
            int i = 1;
            for (Candidate cand : cands) {
                sb.append("  Candidate ").append(i++).append(" from window ").append(cand.window()).append('/').append(windowCount);
                List<String> h = headingsByWindow.get(cand.window());
                if (h != null && !h.isEmpty()) sb.append(" (headings: ").append(String.join(" | ", h)).append(')');
                sb.append(": value=").append(write(cand.value()));
                if (cand.amends()) sb.append(" [this text amends an earlier provision]");
                if (cand.conflict() != null) sb.append(" conflict=").append(write(cand.conflict()));
                sb.append('\n');
                for (Quote qt : cand.quotes()) {
                    String id = "q" + (quoteIds.size() + 1);
                    quoteIds.put(id, qt);
                    sb.append("    [").append(id).append("] \"").append(qt.text().replace('\n', ' ')).append("\"\n");
                }
                if (cand.quotes().isEmpty()) sb.append("    (no verified quote)\n");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 解析合并回答；某列解析不出来的用一致合并兜底（调用方处理）。 */
    public static Map<String, Candidate> parseReconcile(String raw, List<ExtractionColumn> cols, Map<String, Quote> quoteIds,
                                                        Map<String, List<Candidate>> byCol, String language) {
        JsonNode root = parseObject(raw);
        Map<String, Candidate> out = new HashMap<>();
        if (root == null || !root.path("answers").isArray()) return out;
        Map<String, ExtractionColumn> byId = new HashMap<>();
        for (ExtractionColumn c : cols) byId.put(c.id(), c);
        for (JsonNode a : root.path("answers")) {
            ExtractionColumn col = byId.get(a.path("id").asText(""));
            if (col == null || !byCol.containsKey(col.id()) || out.containsKey(col.id())) continue;
            if (!bool(a.get("found"))) {
                out.put(col.id(), null);
                continue;
            }
            List<Quote> quotes = new ArrayList<>();
            for (JsonNode id : a.path("quoteIds")) {
                Quote q = quoteIds.get(id.asText(""));
                // 只认这一列自己的候选引文
                if (q != null && byCol.get(col.id()).stream().anyMatch(c -> c.quotes().contains(q))
                        && quotes.stream().noneMatch(x -> x.start() == q.start())) quotes.add(q);
                if (quotes.size() >= MAX_QUOTES) break;
            }
            quotes.sort(Comparator.comparingInt(Quote::start));
            String reason = cap(a.path("reason").asText(""), MAX_REASON);
            Map<String, Object> value = value(col, a.path("value"), reason, language);
            Map<String, Object> conflict = conflict(a.get("conflict"));
            int window = quotes.isEmpty() ? byCol.get(col.id()).get(0).window() : quotes.get(quotes.size() - 1).window();
            out.put(col.id(), new Candidate(col.id(), window, value, quotes, !quotes.isEmpty(), reason,
                    cap(a.path("detail").asText(""), MAX_DETAIL), conflict != null && "amended".equals(conflict.get("kind")), conflict));
        }
        return out;
    }

    // ------------------------------------------------------------------ cell assembly

    /** 一格的契约形状（不含 fileId/columnId/seq/status，由服务补）。 */
    public record Cell(String basis, boolean verified, Map<String, Object> value, String detail, List<Map<String, Object>> quotes,
                       Map<String, Object> looked, Map<String, Object> conflict, Map<String, Object> failure) {}

    public static Cell clauseCell(Candidate c, String locatorType, Map<String, Object> looked) {
        List<Map<String, Object>> quotes = new ArrayList<>();
        for (Quote q : c.quotes()) quotes.add(quoteMap(q, locatorType));
        Map<String, Object> conflict = null;
        if (c.conflict() != null) {
            conflict = new LinkedHashMap<>(c.conflict());
        } else if (c.amends()) {
            // 同一窗口里正文与补充协议都在：照样标出「被修改过」
            conflict = new LinkedHashMap<>();
            conflict.put("kind", "amended");
            conflict.put("note", c.reason() == null ? "" : c.reason());
        }
        Map<String, Object> value = c.value();
        if (conflict != null) {
            conflict.put("quotes", quotes);
            // 大小写金额不一致：只报告不裁断，不给出一个看似确定的结构化金额
            if ("words_vs_figures".equals(conflict.get("kind")) && value != null && value.containsKey("amount")) {
                value = new LinkedHashMap<>(value);
                value.remove("amount");
            }
        }
        return new Cell("clause", c.verified() && !c.quotes().isEmpty(), value, emptyToNull(c.detail()), quotes, looked, conflict, null);
    }

    public static Map<String, Object> quoteMap(Quote q, String locatorType) {
        Map<String, Object> loc = new LinkedHashMap<>();
        loc.put("type", locatorType);
        if (q.page() != null) loc.put("page", q.page());
        loc.put("quote", q.locatorQuote());
        loc.put("occurrence", q.occurrence());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("text", q.text());
        m.put("locator", loc);
        m.put("window", q.window());
        return m;
    }

    static String emptyToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    // ------------------------------------------------------------------ json helpers

    static JsonNode parseObject(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            JsonNode n = JSON.readTree(s.substring(start, end + 1));
            return n != null && n.isObject() ? n : null;
        } catch (Exception e) {
            return null;
        }
    }

    static String write(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    static boolean bool(JsonNode n) {
        Boolean b = boolOrNull(n);
        return b != null && b;
    }

    static Boolean boolOrNull(JsonNode n) {
        if (n == null || n.isNull()) return null;
        if (n.isBoolean()) return n.asBoolean();
        if (n.isTextual()) {
            String t = n.asText().trim().toLowerCase();
            if (t.equals("true") || t.equals("yes")) return true;
            if (t.equals("false") || t.equals("no")) return false;
        }
        return null;
    }

    static String cap(String s, int max) {
        String t = s == null ? "" : s.replaceAll("[\\u0000-\\u0008\\u000b-\\u001f]", " ").trim();
        return t.length() <= max ? t : t.substring(0, max);
    }
}
