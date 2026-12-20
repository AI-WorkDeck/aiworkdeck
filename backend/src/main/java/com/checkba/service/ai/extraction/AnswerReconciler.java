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

    /** 一条核验过的引文。start/end 是原文里的区间；多文件组时另带所属成员文件信息。 */
    public record Quote(String text, String locatorQuote, int occurrence, Integer page, int window, int start, int end,
                        Long fileId, String fileName, String locatorType, String cellAddress, String formula) {
        public Quote(String text, String locatorQuote, int occurrence, Integer page, int window, int start, int end,
                     Long fileId, String fileName, String locatorType) {
            this(text, locatorQuote, occurrence, page, window, start, end, fileId, fileName, locatorType, null, null);
        }
        public Quote(String text, String locatorQuote, int occurrence, Integer page, int window, int start, int end) {
            this(text, locatorQuote, occurrence, page, window, start, end, null, null, null);
        }
    }

    /**
     * 一个窗口对一列的候选答案。originals 是被修改的原条款引文（只在 amends/amended 时有，且已核验为与修改条款不同的另一段原文）；
     * doubtful 是模型自己说引文没有直接写明这个答案（推断、拼合或解释出来的），格子要标「需核对」。
     */
    public record Candidate(String columnId, int window, Map<String, Object> value, List<Quote> quotes, boolean verified,
                            String reason, String detail, boolean amends, Map<String, Object> conflict,
                            List<Quote> originals, boolean doubtful) {}

    /** 一个窗口一组列的回答：found 的候选与「相关原文」（未找到时模型指的地方）。answered 是模型回了的列。 */
    public record WindowResult(Map<String, Candidate> candidates, Map<String, Quote> related, java.util.Set<String> answered) {}

    // ------------------------------------------------------------------ window answers

    /** 解析一次窗口回答；JSON 不合格返回 null（调用方重试一次）。 */
    public static WindowResult parseWindow(String raw, List<ExtractionColumn> cols, int window, QuoteVerifier verifier,
                                           String language) {
        return parseWindow(raw, cols, window, verifier, language, 0, verifier.original().length());
    }

    /** 带窗口字符区间 [winStart, winEnd] 的解析：优先在当前窗口内核验引文，保证多文件组同句归属准确。 */
    public static WindowResult parseWindow(String raw, List<ExtractionColumn> cols, int window, QuoteVerifier verifier,
                                           String language, int winStart, int winEnd) {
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
            String reason = cap(a.path("reason").asText(""), MAX_REASON);
            List<Quote> quotes = new ArrayList<>();
            if (found) {
                for (JsonNode q : quoteList(a)) {
                    if (quotes.size() >= MAX_QUOTES) break;
                    QuoteVerifier.Match m = verifier.verifyInRange(q.asText(""), winStart, winEnd);
                    if (m != null && quotes.stream().noneMatch(x -> x.start() == m.start())) quotes.add(quote(m, window));
                }
                Map<String, Object> value = value(col, a.path("value"), reason, language);
                // 结论是「没有约定」却给了 found:true 和一个标题值（film #20）、或适用法律只引了「根据《民法典》订立」的鉴于条款
                // （film #18）：服务端按未找到处理，引文留作「相关原文」
                if (concludesNotStated(value, reason) || recitalOnlyGoverningLaw(col, quotes) || deemedAssignmentOnly(col, quotes)) {
                    found = false;
                    if (!quotes.isEmpty()) related.put(col.id(), quotes.get(0));
                }
                if (found) {
                    boolean amends = bool(a.get("amends"));
                    List<Quote> originals = List.of();
                    if (amends) {
                        // 原条款也被列进了答案引文：拿掉它们再核对「是不是另一段」，否则原条款与自己重叠、永远不认（review-2409 #3）
                        List<Quote> named = new ArrayList<>();
                        for (JsonNode o : a.path("original")) {
                            QuoteVerifier.Match m = verifier.verify(o.asText(""));
                            if (m != null) named.add(quote(m, window));
                        }
                        originals = originals(a.path("original"), amendingOnly(quotes, named), verifier, window);
                        List<Quote> kept = withoutOriginals(quotes, originals);
                        if (kept != quotes) {
                            quotes.clear();
                            quotes.addAll(kept);
                        }
                    }
                    out.put(col.id(), new Candidate(col.id(), window, value, quotes, !quotes.isEmpty(), reason,
                            cap(a.path("detail").asText(""), MAX_DETAIL), amends, conflict(a.get("conflict")), originals,
                            notDirect(a, col, value, reason, quotes)));
                    continue;
                }
            }
            String rel = a.path("related").asText("");
            if (!rel.isBlank() && !related.containsKey(col.id())) {
                QuoteVerifier.Match m = verifier.verifyInRange(rel, winStart, winEnd);
                if (m != null) related.put(col.id(), quote(m, window));
            }
        }
        return new WindowResult(out, related, answered);
    }

    /**
     * 引文数组。小模型偶尔把键名写错（实测 "queries"）或给成一个字符串：照样收下，否则一个照抄了条款的答案会变成「引文未核验」。
     * 收下的文字仍要逐字核验。
     */
    static List<JsonNode> quoteList(JsonNode a) {
        JsonNode q = a.get("quotes");
        if (q == null || q.isNull()) {
            for (String k : List.of("quote", "queries", "query", "quotations", "citations", "excerpts")) {
                if (a.hasNonNull(k)) {
                    q = a.get(k);
                    break;
                }
            }
        }
        List<JsonNode> out = new ArrayList<>();
        if (q == null || q.isNull()) return out;
        if (q.isTextual()) out.add(q);
        else if (q.isArray()) q.forEach(out::add);
        return out;
    }

    static Quote quote(QuoteVerifier.Match m, int window) {
        return new Quote(m.text(), m.locatorQuote(), m.occurrence(), m.page(), window, m.start(), m.end(),
                m.fileId(), m.fileName(), m.locatorType(), m.cellAddress(), m.formula());
    }

    /**
     * 答案里说某条款「隐含」「实质上」「可能构成」「推定」如何，或者自己补了引文没有的猜测（「通常为」「应为」「根据上下文」）：
     * 引文没有直接写明（film #16 的「否则可能构成违约」，film round 2 #10 的「仲裁地未明确，但通常为……」）。
     */
    private static final Pattern IMPLIED = Pattern.compile("隐含|暗含|实质上|言下之意|可能(构成|视为|被视为|属于|产生|被认定)|(否则|不然)[，,]?[^，。；,;]{0,4}可能承担|或许(?!可)|推定|推测|似乎"
                    + "|通常(为|是|在)|一般(为|是)|(但|则|故|即)应(为|是)|根据上下文|结合上下文|按惯例|依惯例"
                    + "|\\bimpli(ed|es|citly)\\b|\\bin substance\\b|\\bmay\\s+(constitute|amount\\s+to|be\\s+(treated|deemed|considered))\\b"
                    + "|\\blikely\\b|\\bpresumabl|\\b(typically|usually|normally)\\b|\\bfrom (the )?context\\b",
            Pattern.CASE_INSENSITIVE);

    /**
     * 引文没有直接写明这个答案，格子标「需核对」。只在这几种情况（film round 2 #10：以前 43 处里只有 4-5 处真可疑）：
     * <ol>
     *   <li>模型自己标了 support:"inferred"（或 direct:false）；</li>
     *   <li>答案或理由说「隐含」「可能构成」「通常为」之类，而这个词不在核验过的引文里（照抄条款不算推断）；</li>
     *   <li>标题值说这一问本身「未约定」，引文里也一个这一列的字眼都没有：拿来作答的是相邻话题的条款（专利使用范围当转让限制、
     *   只有生效日的条款当合同期限），见 {@link #offTopic}。</li>
     * </ol>
     * 「X；未约定 Y」本身不算：引文写明了 X，补一句没写的子项是如实交代，不是推断。
     */
    static boolean notDirect(JsonNode a, ExtractionColumn col, Map<String, Object> value, String reason, List<Quote> quotes) {
        if ("inferred".equalsIgnoreCase(a.path("support").asText("").trim())) return true;
        Boolean b = boolOrNull(a.get("direct"));
        if (b != null && !b) return true;
        Object text = value == null ? null : value.get("text");
        String t = text == null ? "" : String.valueOf(text);
        java.util.regex.Matcher m = IMPLIED.matcher(t + " " + (reason == null ? "" : reason));
        while (m.find()) {
            String word = m.group().toLowerCase(java.util.Locale.ROOT);
            if (quotes.stream().noneMatch(q -> q.text().toLowerCase(java.util.Locale.ROOT).contains(word))) return true;
        }
        if (quotes.isEmpty() || t.isBlank() || col == null) return false;
        return offTopic(col.title(), t, String.join("\n", quotes.stream().map(Quote::text).toList()));
    }

    private static final Pattern ABSENCE = Pattern.compile("未约定|未规定|未明确|没有约定|未作约定|未提及"
                    + "|\\bnot\\s+(stated|specified|provided|addressed)\\b|\\bdoes\\s+not\\s+(state|specify|provide|address)\\b",
            Pattern.CASE_INSENSITIVE);
    /** 标题值按分句切开，找说「未约定」的那一句。英文句号也切（后面是空白或结尾；1.5% 这样的小数点不切，PR #2416 第二轮复核 #3）。 */
    private static final Pattern CLAUSE_SPLIT = Pattern.compile("[；;。！？!?\\n]|\\.(?=\\s|$)|[，,](?=\\s*(但|且|并|另|亦|也|未|无|没有|but\\b|however\\b))");
    /** 标题里不说明话题的字组：「合同期限」里的「合同」到处都有。 */
    private static final java.util.Set<String> GENERIC = java.util.Set.of("合同", "协议", "约定", "条款", "本合", "同的");
    /** 标题字组的同义说法：答案说「有效期未约定」、引文写「不得由他人承继」，说的都是这一问。 */
    private static final Map<String, List<String>> ZH_SYNONYMS = Map.of(
            "期限", List.of("有效期", "期间", "届满"),
            "转让", List.of("让与", "转移", "承继", "承接"));
    /**
     * 说的是某一方、其他部分或例外没写：当事方/其他/例外紧跟在「未约定」后面（「未约定乙方的转让限制」「未约定其他权利义务的转让」
     * 「未约定例外」）才算子项。「双方未约定合同期限」「自双方签字盖章之日起生效，期限未约定」说的是这一问本身没写（PR #2416 复核 #2）。
     * 英文同理，子项词要在没写的那一项里：写在「is not stated」前面（被动句的主语，「assignment by the Licensor is not addressed」），
     * 或紧跟在「does not address」后面（「does not address any exceptions」）；「The term is not stated in this customer order form」
     * 里的 customer 只是出处，不算（PR #2416 第二轮复核 #3）。
     */
    private static final String EN_SUB_WORDS = "(other|except|exceptions?|carve-?outs?|licensors?|licensees?|buyers?|sellers?|lessors?|lessees?"
            + "|landlords?|tenants?|suppliers?|customers?|affiliates?)";
    private static final Pattern SUB_POINT = Pattern.compile("(未约定|未规定|未明确(约定|规定|写明)?|没有约定|未作约定|未提及)[^，。；,;]{0,6}?"
            + "([甲乙丙丁]方|对方|买方|卖方|供方|需方|出租方|承租方|许可方|被许可方|关联方|客户|其他|其余|例外|除外)"
            + "|\\b" + EN_SUB_WORDS + "\\b.*?\\bnot\\s+(stated|specified|provided|addressed)\\b"
            + "|\\b(not\\s+(stated|specified|provided|addressed)|does\\s+not\\s+(state|specify|provide|address))\\s+((the|any|an?|its|their)\\s+)?"
            + EN_SUB_WORDS + "\\b",
            Pattern.CASE_INSENSITIVE);
    /**
     * 英文合同没有中文字眼可比（PR #2416 复核 #3）：常见话题的标题说法（中文或英文）→ 英文条款里这一问的用词。
     * 标题认不出话题、且不是英文标题时不判断。
     */
    private static final List<Map.Entry<Pattern, Pattern>> EN_TOPICS = List.of(
            Map.entry(Pattern.compile("期限|到期|有效期|\\bterm\\b|duration|expir", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("\\bterm\\b|\\bduration\\b|expir|terminat|\\bvalid(ity)?\\b|\\bperiod\\b|\\brenew", Pattern.CASE_INSENSITIVE)),
            Map.entry(Pattern.compile("转让|assign|transfer", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("assign|transfer|novat", Pattern.CASE_INSENSITIVE)),
            Map.entry(Pattern.compile("违约|liquidated|penalt", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("liquidated|penalt|damages|late payment|\\binterest\\b|breach", Pattern.CASE_INSENSITIVE)),
            Map.entry(Pattern.compile("争议|仲裁|管辖|诉讼|dispute|arbitra|jurisdiction", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("disput|arbitra|jurisdiction|\\bcourts?\\b|litigation", Pattern.CASE_INSENSITIVE)),
            Map.entry(Pattern.compile("适用法律|准据法|法律适用|governing law|applicable law", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("governing law|governed by|\\blaws? of\\b|applicable law", Pattern.CASE_INSENSITIVE)),
            Map.entry(Pattern.compile("控制权|change (of|in) control", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("change (of|in) control|\\bcontrol\\b|merger|acquisition", Pattern.CASE_INSENSITIVE)),
            Map.entry(Pattern.compile("排他|独家|exclusiv", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("exclusiv|\\bsole\\b", Pattern.CASE_INSENSITIVE)),
            Map.entry(Pattern.compile("保密|confidential", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("confidential", Pattern.CASE_INSENSITIVE)));
    /**
     * 期限这一问里「终止」「续期」是子项：「The agreement has a 3-year term. Early termination rights are not specified.」没写的是
     * 提前终止权，不是期限本身。只在「未约定」那一句里剥掉（引文那边 terminat/renew 仍算这一问的字眼）；标题本身问终止或续期时不剥
     * （PR #2416 第二轮复核 #3）。
     */
    private static final Pattern EN_SUB_ASPECT = Pattern.compile("\\b(terminat|renew)\\w*", Pattern.CASE_INSENSITIVE);
    /** 英文标题里不说明话题的词。 */
    private static final java.util.Set<String> EN_GENERIC = java.util.Set.of("and", "the", "for", "with", "from", "any", "contract",
            "agreement", "clause", "party", "parties", "mutual", "one", "way");

    /**
     * 拿相邻话题的条款作答：标题值有一句说这一问本身「未约定」（那句话里有这一问的字眼，例如合同期限列说「未约定终止日期或期限长度」、
     * 转让限制列说「未明确约定权利义务整体转让」），而引文里一个这一问的字眼都没有（只引了「自签字盖章之日起生效」、只引了专利使用范围）。
     * 中文标题按两个字一组切（「转让限制」→ 转让 / 让限 / 限制），「合同」「协议」这类不说明话题的不算，另加同义说法（有效期 ↔ 期限）；
     * 英文引文按 {@link #EN_TOPICS} 的英文用词与英文标题自己的词比。引文的语言没有可比的字眼时不判断。
     * 说某一方、其他部分或例外没写的（「未约定乙方的转让限制」「未约定例外」），是如实交代没写的子项，不算。
     */
    static boolean offTopic(String title, String text, String quoted) {
        if (title == null || quoted == null) return false;
        String tt = title.replaceAll("[^\\p{IsHan}]", "");
        List<String> zh = new ArrayList<>();
        for (int i = 0; i + 2 <= tt.length(); i++) {
            String t = tt.substring(i, i + 2);
            if (GENERIC.contains(t)) continue;
            zh.add(t);
            zh.addAll(ZH_SYNONYMS.getOrDefault(t, List.of()));
        }
        List<Pattern> en = new ArrayList<>();
        for (Map.Entry<Pattern, Pattern> e : EN_TOPICS) if (e.getKey().matcher(title).find()) en.add(e.getValue());
        for (String w : title.toLowerCase(java.util.Locale.ROOT).split("[^a-z]+")) {
            if (w.length() < 3 || EN_GENERIC.contains(w)) continue;
            en.add(Pattern.compile("\\b" + Pattern.quote(w.length() > 6 ? w.substring(0, 6) : w), Pattern.CASE_INSENSITIVE));
        }
        boolean hanQuote = quoted.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
        if (hanQuote ? zh.isEmpty() : en.isEmpty()) return false;
        if (mentions(quoted, zh, en)) return false;
        boolean stripAspect = !EN_SUB_ASPECT.matcher(title).find();
        for (String part : CLAUSE_SPLIT.split(text)) {
            if (!ABSENCE.matcher(part).find() || SUB_POINT.matcher(part).find()) continue;
            if (mentions(stripAspect ? EN_SUB_ASPECT.matcher(part).replaceAll(" ") : part, zh, en)) return true;
        }
        return false;
    }

    private static boolean mentions(String s, List<String> zh, List<Pattern> en) {
        for (String t : zh) if (s.contains(t)) return true;
        for (Pattern p : en) if (p.matcher(s).find()) return true;
        return false;
    }

    /**
     * 被修改的原条款引文：逐条核验，且必须是另一段原文——与任何修改条款的引文区间不重叠、归一后的文字也不相同
     *（film #13：「原条款」与补充协议的引文一字不差，或主合同根本没有这一条）。同一段文字出现多次时找不重叠的那一处。
     */
    static List<Quote> originals(JsonNode arr, List<Quote> amending, QuoteVerifier verifier, int window) {
        List<Quote> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) return out;
        for (JsonNode q : arr) {
            if (out.size() >= MAX_QUOTES) break;
            String text = q.asText("");
            for (int occ = 1; occ <= 20; occ++) {
                QuoteVerifier.Match m = verifier.find(text, occ);
                if (m == null) break;
                Quote cand = quote(m, window);
                if (overlapsAny(cand, amending)) continue;
                if (sameWords(cand, amending) || overlapsAny(cand, out)) break;
                out.add(cand);
                break;
            }
        }
        return out;
    }

    /** 答案引文里不是点名原条款的那些（与点名原条款重叠的拿掉）；全是原条款时原样返回，至少留一条修改条款。 */
    static List<Quote> amendingOnly(List<Quote> quotes, List<Quote> named) {
        List<Quote> out = new ArrayList<>(quotes);
        out.removeIf(q -> overlapsAny(q, named));
        return out.isEmpty() ? quotes : out;
    }

    /** 从答案引文里拿掉已认定的原条款；拿完一条不剩就原样返回。 */
    static List<Quote> withoutOriginals(List<Quote> quotes, List<Quote> originals) {
        if (originals.isEmpty()) return quotes;
        List<Quote> kept = new ArrayList<>(quotes);
        kept.removeIf(q -> overlapsAny(q, originals));
        return kept.isEmpty() ? quotes : kept;
    }

    /** 合并时模型点名的原条款：只认这一列候选里的引文，且不能与修改条款是同一段。 */
    static List<Quote> keepOriginals(List<Quote> named, List<Quote> amending) {
        List<Quote> out = new ArrayList<>();
        for (Quote q : named) {
            if (out.size() >= MAX_QUOTES) break;
            if (overlapsAny(q, amending) || sameWords(q, amending) || overlapsAny(q, out)) continue;
            out.add(q);
        }
        return out;
    }

    static boolean overlapsAny(Quote q, List<Quote> others) {
        for (Quote o : others) if (q.start() < o.end() && o.start() < q.end()) return true;
        return false;
    }

    /** 归一后一样，或一段包含另一段：说的是同一句话。 */
    static boolean sameWords(Quote q, List<Quote> others) {
        String a = QuoteVerifier.normalize(q.text()).text();
        for (Quote o : others) {
            String b = QuoteVerifier.normalize(o.text()).text();
            if (a.isEmpty() || b.isEmpty()) continue;
            if (a.equals(b) || a.contains(b) || b.contains(a)) return true;
        }
        return false;
    }

    /** 「没有约定」类的结论：理由里明说按未约定处理，或标题值本身就是「未约定」。 */
    private static final Pattern NOT_STATED_REASON = Pattern.compile(
            "(按|视为|视作|当作|作为)(本(合同|协议|文件))?(未约定|未提及|没有约定|未作约定)(处理)?|作(未约定|未提及)处理"
                    + "|(故|因此|所以|应)(答|按|视为)?(本(合同|协议|文件))?(未约定|未提及|没有约定|未作约定)(处理)?[。.]?\\s*$"
                    // 「不是合同期限」「非合同条款」「不是本文件（判决书）的条款」：只认句末结论，「非本协议约定的用途」「不属于本合同约定的服务范围」是正面答案
                    + "|(不|并非|(?<!除)非)(视为|属于|是|构成|作为)?(本)?(合同|协议|文件|判决书?|裁定书?|裁决书?|调解书|决定书|起诉状|答辩状|律师函|函件|信函|通知书|证书|会议纪要|邮件)(?:（[^）]{1,16}）|\\([^)]{1,16}\\))?(本身)?(的)?(期限|条款)(?=[，。；,;.\\s]|$)"
                    // 文件只是引用、引述、转述了别的合同的条款（判决书、函件，film #17 / film r3 #4）：不是它自己的约定。
                    // 主语须是判决书、函件这类非合同文件——补充协议、工作说明书援引主合同条款是它自己的约定
                    + "|(判决书?|裁定书?|裁决书?|调解书|决定书|起诉状|答辩状|律师函|函件|信函|通知书|证书|会议纪要|邮件)[^。；;，,]{0,8}"
                    + "(引用|引述|援引|转述|提及|复述|述及)(了)?[^。；;，,]{0,24}(合同|协议)[^。；;，,]{0,16}(条款|约定)"
                    + "|\\b(letter|judge?ment|ruling|award|notice|certificate|e-?mail|memo(randum)?|complaint|pleading|minutes)\\b[^.;]{0,20}"
                    + "\\b(quotes?|quoting|cites?|citing|refers?\\s+to|mentions?)\\s+(the|a|another|an)\\s+[^.;]{0,30}(contract|agreement)('s)?\\s+[^.;]{0,20}(clause|provision)"
                    + "|found\\s*[:=：]\\s*false"
                    + "|\\bnot\\s+(a|the|this)\\s+(contract|agreement|document|judge?ment|ruling|award|letter|notice|certificate|minutes)('s)?\\s+(own\\s+)?(term|provision|clause)"
                    + "|(treat(ed)?|count(ed)?|regard(ed)?|answer(ed)?)\\s+(it\\s+)?as\\s+(not\\s+(stated|specified|provided|addressed)|absent|silent|none)"
                    + "|\\b(so|therefore|hence|thus)\\b[^.;。；]{0,40}\\b(not\\s+(stated|specified|provided|addressed)|no\\s+such\\s+(clause|provision|term))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NOT_STATED_VALUE = Pattern.compile(
            "^(未约定|未提及|没有约定|未作约定|文件中未提及|合同未约定|无相关约定|not\\s+stated|not\\s+specified|not\\s+provided|none\\s+stated|no\\s+(such\\s+)?(clause|provision))[。.]?$",
            Pattern.CASE_INSENSITIVE);

    static boolean concludesNotStated(Map<String, Object> value, String reason) {
        Object text = value == null ? null : value.get("text");
        if (text != null && NOT_STATED_VALUE.matcher(String.valueOf(text).trim()).matches()) return true;
        return reason != null && NOT_STATED_REASON.matcher(reason).find();
    }

    /** 适用法律类的列。 */
    private static final Pattern GOVERNING_LAW_COLUMN = Pattern.compile(
            "适用法律|法律适用|准据法|管辖法律|governing\\s+law|applicable\\s+law|choice\\s+of\\s+law|proper\\s+law", Pattern.CASE_INSENSITIVE);
    /** 引一部法律作为订立依据的鉴于/前言：「根据《中华人民共和国民法典》……的规定，达成如下条款」。 */
    private static final Pattern STATUTE_RECITAL = Pattern.compile(
            "(根据|依据|依照|按照|遵照|遵循|基于)[^。；;]{0,20}《[^》]{1,40}》"
                    + "|(pursuant\\s+to|in\\s+accordance\\s+with|under|according\\s+to)\\s+the\\s+[^.;]{0,60}\\b(Civil\\s+Code|Contract\\s+Law|Company\\s+Law)",
            Pattern.CASE_INSENSITIVE);
    /** 选择适用法律的说法。 */
    private static final Pattern CHOICE_OF_LAW = Pattern.compile(
            "适用[^。；;]{0,30}法|准据法|受[^。；;]{0,30}法[^。；;]{0,6}(管辖|约束)|依[^。；;]{0,30}法律?解释"
                    + "|govern|applicable\\s+law|laws?\\s+of\\s+[^.;]{0,60}\\b(shall\\s+)?apply|construed\\s+in\\s+accordance",
            Pattern.CASE_INSENSITIVE);

    /** 转让限制类的列（不含控制权变更列本身）。 */
    private static final Pattern ASSIGNMENT_COLUMN = Pattern.compile("转让|转移|assign|transfer", Pattern.CASE_INSENSITIVE);
    private static final Pattern COC_COLUMN = Pattern.compile("控制权|实际控制人|控股股东|change\\s+of\\s+control", Pattern.CASE_INSENSITIVE);
    /** 「股东/控制权变更视为转让」：约定的是控制权变更的后果。 */
    private static final Pattern DEEMED_ASSIGNMENT = Pattern.compile(
            "(股东|股权|控制权|实际控制人|控股股东)[^。；;]{0,60}视(为|同)[^。；;]{0,10}转让"
                    + "|(change\\s+(of|in)\\s+(control|shareholding|shareholders?)|acquires\\s+control)[^.;]{0,120}\\bdeemed\\b[^.;]{0,30}\\bassign",
            Pattern.CASE_INSENSITIVE);

    /** 一般的转让限制：「不得转让」「未经……同意……转让」「may not assign」「without … consent」。 */
    private static final Pattern GENERAL_RESTRICTION = Pattern.compile(
            "不得(转让|转移)|未经[^。]{0,20}同意[^。]{0,20}(转让|转移)"
                    + "|\\b(may|shall)\\s+not\\s+assign|without\\s+(the\\s+)?(prior\\s+)?(written\\s+)?consent",
            Pattern.CASE_INSENSITIVE);

    /**
     * 转让限制一列：引文全是「股东或控制权变更视为转让」的条款（film #19）：那是控制权变更，不是一般的转让限制。
     * 同一段引文里除了「视为转让」还有一般的转让限制（「未经同意不得转让……控股股东变更的，视为转让」）就照常作答。
     */
    static boolean deemedAssignmentOnly(ExtractionColumn col, List<Quote> quotes) {
        String q = col.title() + " " + col.prompt();
        if (quotes.isEmpty() || !ASSIGNMENT_COLUMN.matcher(q).find() || COC_COLUMN.matcher(q).find()) return false;
        for (Quote x : quotes) {
            if (!DEEMED_ASSIGNMENT.matcher(x.text()).find()) return false;
            if (GENERAL_RESTRICTION.matcher(DEEMED_ASSIGNMENT.matcher(x.text()).replaceAll(" ")).find()) return false;
        }
        return true;
    }

    /** 适用法律一列：引文全是「根据《某法》订立」的鉴于条款、没有一句是在选择适用法律（film #18）。 */
    static boolean recitalOnlyGoverningLaw(ExtractionColumn col, List<Quote> quotes) {
        if (quotes.isEmpty() || !GOVERNING_LAW_COLUMN.matcher(col.title() + " " + col.prompt()).find()) return false;
        for (Quote q : quotes) {
            if (!STATUTE_RECITAL.matcher(q.text()).find() || CHOICE_OF_LAW.matcher(q.text()).find()) return false;
        }
        return true;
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
                    String colLang = col.outputLanguage();
                    if (colLang != null && !colLang.isBlank()) {
                        String localized = YesNo.wordOrNull(b, colLang);
                        if (localized != null) {
                            m.put("text", localized);
                        } else if (!text.isEmpty() && text.length() <= 40) {
                            m.put("text", text);
                        } else {
                            m.put("text", YesNo.word(b, language));
                        }
                    } else {
                        m.put("text", YesNo.word(b, language));
                    }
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
        boolean doubtful = cands.stream().allMatch(Candidate::doubtful);
        return new Candidate(first.columnId(), first.window(), first.value(), quotes, verified, first.reason(), first.detail(),
                false, null, List.of(), doubtful);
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
                    sb.append("    [").append(id).append("]");
                    if (qt.fileName() != null) sb.append(" (file: ").append(ExtractionPrompts.oneLine(qt.fileName(), 120)).append(')');
                    sb.append(" \"").append(qt.text().replace('\n', ' ')).append("\"\n");
                }
                for (Quote qt : cand.originals()) {
                    String id = "q" + (quoteIds.size() + 1);
                    quoteIds.put(id, qt);
                    sb.append("    [").append(id).append("] (wording before the change");
                    if (qt.fileName() != null) sb.append(", file: ").append(ExtractionPrompts.oneLine(qt.fileName(), 120));
                    sb.append(") \"").append(qt.text().replace('\n', ' ')).append("\"\n");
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
            List<Candidate> own = byCol.get(col.id());
            List<Quote> quotes = citedQuotes(a.path("quoteIds"), quoteIds, own);
            quotes.sort(Comparator.comparingInt(Quote::start));
            String reason = cap(a.path("reason").asText(""), MAX_REASON);
            Map<String, Object> value = value(col, a.path("value"), reason, language);
            // 结论是「没有约定」的不给标题值（film #20），适用法律只引了鉴于条款的不算（film #18）
            if (concludesNotStated(value, reason) || recitalOnlyGoverningLaw(col, quotes) || deemedAssignmentOnly(col, quotes)) {
                out.put(col.id(), null);
                continue;
            }
            Map<String, Object> conflict = conflict(a.get("conflict"));
            boolean amended = conflict != null && "amended".equals(conflict.get("kind"));
            List<Quote> originals = List.of();
            if (amended) {
                List<Quote> named = citedQuotes(a.path("originalQuoteIds"), quoteIds, own);
                // 同一编号既在 quoteIds 又在 originalQuoteIds：核对时不拿它和自己比（review-2409 #3）
                List<Quote> amending = amendingOnly(quotes, named);
                originals = keepOriginals(named, amending);
                if (originals.isEmpty()) {
                    // 没点名原条款：沿用被引候选在窗口里已核验的原条款
                    List<Quote> fromCands = new ArrayList<>();
                    for (Candidate cand : own) {
                        if (cand.quotes().stream().anyMatch(quotes::contains)) fromCands.addAll(cand.originals());
                    }
                    originals = keepOriginals(fromCands, amending);
                }
                // 原条款被当作答案引了：从答案引文里拿掉，只留修改后的
                quotes = withoutOriginals(quotes, originals);
            }
            int window = quotes.isEmpty() ? own.get(0).window() : quotes.get(quotes.size() - 1).window();
            out.put(col.id(), new Candidate(col.id(), window, value, quotes, !quotes.isEmpty(), reason,
                    cap(a.path("detail").asText(""), MAX_DETAIL), amended, conflict, originals, notDirect(a, col, value, reason, quotes)));
        }
        return out;
    }

    /** 模型引用的编号 → 这一列自己候选里的引文（含候选的原条款引文），去重，最多 3 条。 */
    private static List<Quote> citedQuotes(JsonNode ids, Map<String, Quote> quoteIds, List<Candidate> own) {
        List<Quote> out = new ArrayList<>();
        for (JsonNode id : ids) {
            Quote q = quoteIds.get(id.asText(""));
            if (q != null && own.stream().anyMatch(c -> c.quotes().contains(q) || c.originals().contains(q))
                    && out.stream().noneMatch(x -> x.start() == q.start())) out.add(q);
            if (out.size() >= MAX_QUOTES) break;
        }
        return out;
    }

    // ------------------------------------------------------------------ cell assembly

    /** 一格的契约形状（不含 fileId/columnId/seq/status，由服务补）。 */
    public record Cell(String basis, boolean verified, Map<String, Object> value, String detail, List<Map<String, Object>> quotes,
                       Map<String, Object> looked, Map<String, Object> conflict, Map<String, Object> failure) {}

    public static Cell clauseCell(Candidate c, String locatorType, Map<String, Object> looked) {
        return clauseCell(c, locatorType, looked, null);
    }

    /**
     * checkNote 非空且模型说引文没有直接写明答案时，value.check = {note}（格子标「需核对」）。
     * amended 的 conflict.quotes 只放被修改的原条款（与修改条款不同的另一段原文）；没有就是空的，不再把答案引文抄一遍（film #13）。
     */
    public static Cell clauseCell(Candidate c, String locatorType, Map<String, Object> looked, String checkNote) {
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
            if ("amended".equals(conflict.get("kind"))) {
                List<Map<String, Object>> old = new ArrayList<>();
                for (Quote q : keepOriginals(c.originals() == null ? List.of() : c.originals(), c.quotes())) old.add(quoteMap(q, locatorType));
                conflict.put("quotes", old);
            } else {
                conflict.put("quotes", quotes);
            }
            // 大小写金额不一致：只报告不裁断，不给出一个看似确定的结构化金额
            if ("words_vs_figures".equals(conflict.get("kind")) && value != null && value.containsKey("amount")) {
                value = new LinkedHashMap<>(value);
                value.remove("amount");
            }
        }
        if (c.doubtful() && checkNote != null && value != null) {
            value = new LinkedHashMap<>(value);
            value.put("check", Map.of("note", checkNote));
        }
        return new Cell("clause", c.verified() && !c.quotes().isEmpty(), value, emptyToNull(c.detail()), quotes, looked, conflict, null);
    }

    public static Map<String, Object> quoteMap(Quote q, String locatorType) {
        Map<String, Object> loc = new LinkedHashMap<>();
        loc.put("type", q.locatorType() != null ? q.locatorType() : locatorType);
        if (q.page() != null) loc.put("page", q.page());
        if (q.fileId() != null) loc.put("fileId", String.valueOf(q.fileId()));
        if (q.fileName() != null) loc.put("fileName", q.fileName());
        loc.put("quote", q.locatorQuote());
        loc.put("occurrence", q.occurrence());
        if (q.cellAddress() != null) loc.put("cellAddress", q.cellAddress());
        if (q.formula() != null) loc.put("formula", q.formula());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("text", q.text());
        if (q.fileId() != null) m.put("fileId", String.valueOf(q.fileId()));
        if (q.fileName() != null) m.put("fileName", q.fileName());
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
